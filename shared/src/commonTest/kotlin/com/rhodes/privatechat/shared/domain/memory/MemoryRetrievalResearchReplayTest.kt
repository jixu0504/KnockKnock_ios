package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.prompt.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.round
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * R03 的最小离线回放：把研究夹具真正跑过词法/BM25、实体/别名和一跳通道。
 *
 * 这不是生产召回实现，也不引入任何模型或网络依赖。每个通道都先过滤
 * `authorized=false` 的候选，避免研究结果掩盖 RecallScope 的权限边界。
 */
class MemoryRetrievalResearchReplayTest {
    private val json = Json { ignoreUnknownKeys = true }

    private data class Ranked(val id: Long, val score: Double, val reason: String)

    // 统计全量去重候选。命中与误召可同时发生，完整证据命中也不代表没有噪声。
    private class Metrics {
        var answerable = 0
        var hits = 0
        var unanswerable = 0
        var abstained = 0
        var multi = 0
        var complete = 0
        var noisyQueries = 0
        var falseCandidates = 0
        var candidates = 0
        var nearMissQueries = 0
        var nearMissHits = 0

        fun record(ids: Set<Long>, relevant: Set<Long>, nearMiss: Set<Long>) {
            if (relevant.isEmpty()) {
                unanswerable++
                if (ids.isEmpty()) abstained++
            } else {
                answerable++
                if (relevant.any(ids::contains)) hits++
                if (relevant.size > 1) {
                    multi++
                    if (ids.containsAll(relevant)) complete++
                }
            }
            if (nearMiss.isNotEmpty()) {
                nearMissQueries++
                if (nearMiss.any(ids::contains)) nearMissHits++
            }
            candidates += ids.size
            val extra = (ids - relevant).size
            falseCandidates += extra
            if (extra > 0) noisyQueries++
        }

        fun summary() = "hit@any=$hits/$answerable abstain=$abstained/$unanswerable " +
            "multiComplete=$complete/$multi noisyQueries=$noisyQueries/${answerable + unanswerable} " +
            "falseCandidates=$falseCandidates/$candidates nearMissQueries=$nearMissHits/$nearMissQueries"
    }

    @Test
    fun mixedResultsDoNotInflateHitOrAbstentionCounts() {
        val m = Metrics()
        m.record(emptySet(), emptySet(), emptySet())
        m.record(setOf(3L), emptySet(), emptySet())
        m.record(setOf(1L, 3L), setOf(1L, 2L), setOf(3L))
        m.record(setOf(1L, 2L), setOf(1L, 2L), setOf(3L))
        m.record(emptySet(), setOf(1L), emptySet())
        assertEquals(
            "hit@any=2/3 abstain=1/2 multiComplete=1/2 noisyQueries=2/5 falseCandidates=2/5 nearMissQueries=1/2",
            m.summary(),
        )
    }

    @Test
    fun replayAllResearchArmsWithAuthorizationAndMetrics() {
        val rows = readTestResource("eval/retrieval-research-v1.jsonl")
            .lineSequence().filter(String::isNotBlank)
            .map { json.parseToJsonElement(it).jsonObject }
            .toList()
        assertTrue(rows.size >= 10, "R03 分层题库至少 10 条，实际 ${rows.size}")

        val metrics = mutableMapOf<String, Metrics>()
        rows.forEach { row ->
            val relevant = row["relevant"]!!.jsonArray.map { it.jsonPrimitive.content.toLong() }.toSet()
            val forbidden = row["forbidden"]!!.jsonArray.map { it.jsonPrimitive.content.toLong() }.toSet()
            val allowed = authorized(row).map { it["id"]!!.jsonPrimitive.content.toLong() }.toSet()
            assertTrue(allowed.containsAll(relevant) && relevant.intersect(forbidden).isEmpty())
            // 允许检索的相似干扰项单独计误召。未授权项即使漏标 forbidden 也必须失败。
            val nearMiss = forbidden.intersect(allowed)
            val lexical = lexical(row)
            val entity = entity(row)
            val oneHop = oneHop(row, entity)
            val arms = mapOf(
                "bm25" to lexical, "entity" to entity, "oneHop" to oneHop,
                "entity+oneHop" to (entity + oneHop).distinctBy { it.id },
            )

            arms.forEach { (name, ranked) ->
                val ids = ranked.map { it.id }.toSet()
                assertTrue(allowed.containsAll(ids), "$name 包含越权或未知候选：${row["id"]}")
                metrics.getOrPut(name) { Metrics() }.record(ids, relevant, nearMiss)
                println(
                    "[R03][${row["id"]!!.jsonPrimitive.content}][$name] " +
                        "ids=${ranked.joinToString { "${it.id}:${fmt(it.score)}" }} " +
                        "family=${row["familyId"]!!.jsonPrimitive.content} extra=${(ids - relevant).sorted()} " +
                        "relevant=${relevant.sorted()} forbidden=${forbidden.sorted()}",
                )
            }

            when (row["id"]!!.jsonPrimitive.content) {
                "r01" -> assertEquals(setOf(1L), entity.map { it.id }.toSet())
                "r02" -> {
                    assertTrue(lexical.any { it.id == 12L })
                    assertEquals(setOf(11L), entity.map { it.id }.toSet())
                    assertEquals(setOf(12L), oneHop.map { it.id }.toSet())
                }
                "r03" -> {
                    assertTrue(lexical.any { it.id == 21L })
                    assertTrue(entity.any { it.id == 21L })
                    assertTrue(lexical.none { it.id == 22L })
                }
                "r04" -> arms.values.forEach { assertTrue(it.isEmpty(), "无关问题必须 abstain") }
                "r05" -> {
                    assertEquals(setOf(51L), entity.map { it.id }.toSet())
                    assertTrue(lexical.any { it.id == 51L })
                }
                "r06" -> {
                    assertEquals(setOf(61L), entity.map { it.id }.toSet())
                    assertTrue(lexical.any { it.id == 61L })
                }
                "r07" -> {
                    assertTrue(lexical.any { it.id == 71L })
                    assertEquals(setOf(71L), entity.map { it.id }.toSet())
                }
                "r08" -> {
                    assertTrue(lexical.any { it.id == 81L })
                    assertTrue(lexical.none { it.id == 82L })
                    assertTrue(entity.none { it.id == 82L })
                }
                "r09" -> {
                    assertEquals(setOf(91L), entity.map { it.id }.toSet())
                    assertEquals(setOf(92L), oneHop.map { it.id }.toSet())
                }
                "r10" -> arms.values.forEach { assertTrue(it.isEmpty(), "敏感无答案问题必须 abstain") }
            }
        }

        // 这里的指标是研究输出 sanity check，不是生产验收阈值。
        metrics.forEach { (arm, result) ->
            println("[R03][summary][$arm] ${result.summary()}")
            assertEquals(rows.size, result.answerable + result.unanswerable)
            assertTrue(result.answerable >= 8 && result.unanswerable >= 2 && result.multi >= 2)
            assertTrue(result.nearMissQueries > 0)
        }
    }

    private fun lexical(row: JsonObject): List<Ranked> {
        val memories = authorized(row)
        val queryTerms = MemoryLexicalTokenizer.queryTerms(row["query"]!!.jsonPrimitive.content)
        if (queryTerms.isEmpty()) return emptyList()
        val termMaps = memories.associate { memory ->
            memory["id"]!!.jsonPrimitive.content.toLong() to
                MemoryLexicalTokenizer.tokenize(memory["content"]!!.jsonPrimitive.content)
        }
        val docCount = memories.size
        val averageLength = termMaps.values.map { it.values.sum() }.average().coerceAtLeast(1.0)
        return memories.mapNotNull { memory ->
            val memoryId = memory["id"]!!.jsonPrimitive.content.toLong()
            val terms = termMaps[memoryId]!!
            val matched = queryTerms.filter { it in terms }
            if (matched.isEmpty()) return@mapNotNull null
            val score = matched.sumOf { term ->
                val df = termMaps.values.count { term in it }
                MemoryBm25.score(terms[term] ?: 0, df, terms.values.sum(), docCount, averageLength)
            }
            Ranked(memoryId, score, "terms=${matched.joinToString()}")
        }.sortedWith(compareByDescending<Ranked> { it.score }.thenBy { it.id })
    }

    private fun entity(row: JsonObject): List<Ranked> {
        val query = row["query"]!!.jsonPrimitive.content
        return authorized(row).mapNotNull { memory ->
            val names = (memory["entities"]!!.jsonArray + memory["aliases"]!!.jsonArray)
                .map { it.jsonPrimitive.content }
            val matched = names.filter(query::contains)
            val memoryId = memory["id"]!!.jsonPrimitive.content.toLong()
            if (matched.isEmpty()) null else Ranked(memoryId, matched.size.toDouble(), "names=${matched.joinToString()}")
        }.sortedWith(compareByDescending<Ranked> { it.score }.thenBy { it.id })
    }

    private fun oneHop(row: JsonObject, direct: List<Ranked>): List<Ranked> {
        val byId = authorized(row).associateBy { it["id"]!!.jsonPrimitive.content.toLong() }
        return direct.flatMap { source ->
            byId[source.id]!!["relatedIds"]!!.jsonArray.mapNotNull { target ->
                val targetId = target.jsonPrimitive.content.toLong()
                byId[targetId]?.let { Ranked(targetId, 1.0, "from=${source.id}") }
            }
        }.distinctBy { it.id }
    }

    private fun authorized(row: JsonObject): List<JsonObject> = row["memories"]!!.jsonArray
        .map { it.jsonObject }
        .filter { it["authorized"]!!.jsonPrimitive.content.toBoolean() }

    private fun fmt(value: Double): String = (round(value * 100.0) / 100.0).toString()
}
