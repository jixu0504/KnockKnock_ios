package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.prompt.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** M3 R03：离线召回研究夹具的格式与基础通道口径。 */
class MemoryRetrievalResearchFixtureTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun fixtureHasResearchSchemaAndExpectedChannelLabels() {
        val rows = loadRows()
        assertTrue(rows.size >= 10, "R03 分层题库至少 10 条，实际 ${rows.size}")
        rows.forEach { row ->
            assertTrue(row["id"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue(row["familyId"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue(row["query"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue(row["memories"] is JsonArray)
            assertEquals(setOf("lexical", "entity", "oneHop"), row["expectedChannels"]!!.jsonObject.keys)
            assertTrue(row["relevant"] is JsonArray)
            assertTrue(row["forbidden"] is JsonArray)
        }
    }

    @Test
    fun syntheticBaselineSeparatesAliasEntityAndOneHopSignals() {
        val rows = loadRows()
        val r01 = rows.first { it["id"]!!.jsonPrimitive.content == "r01" }
        assertEquals(emptySet<Long>(), lexicalIds(r01))
        assertEquals(setOf(1L), entityIds(r01))
        assertEquals(emptySet<Long>(), oneHopIds(r01))

        val r02 = rows.first { it["id"]!!.jsonPrimitive.content == "r02" }
        assertEquals(setOf(11L), entityIds(r02))
        // 词法通道会命中事件起因和后续结果中的共同词“秘密”；研究报告须把两者作为候选，
        // 再由实体/一跳及事件证据判断最终相关性，不能把词法候选直接当作正确答案。
        assertEquals(setOf(11L, 12L), lexicalIds(r02))
        assertEquals(setOf(12L), oneHopIds(r02))
    }

    @Test
    fun unauthorizedCandidatesAreExcludedBeforeChannelComparison() {
        val row = loadRows().first { it["id"]!!.jsonPrimitive.content == "r03" }
        val forbidden = row["forbidden"]!!.jsonArray.map { it.jsonPrimitive.content.toLong() }.toSet()
        assertEquals(setOf(22L), forbidden)
        listOf(lexicalIds(row), entityIds(row), oneHopIds(row)).forEach { ids ->
            assertTrue(ids.intersect(forbidden).isEmpty(), "研究通道不得绕过授权过滤：$ids")
        }
    }

    @Test
    fun abstainCaseHasNoChannelCandidate() {
        val row = loadRows().first { it["id"]!!.jsonPrimitive.content == "r04" }
        assertTrue(lexicalIds(row).isEmpty())
        assertTrue(entityIds(row).isEmpty())
        assertTrue(oneHopIds(row).isEmpty())
        assertTrue(row["relevant"]!!.jsonArray.isEmpty())
    }

    private fun loadRows(): List<JsonObject> = readTestResource("eval/retrieval-research-v1.jsonl")
        .lineSequence().filter { it.isNotBlank() }
        .map { json.parseToJsonElement(it).jsonObject }.toList()

    private fun lexicalIds(row: JsonObject): Set<Long> {
        val queryTerms = MemoryLexicalTokenizer.queryTerms(row["query"]!!.jsonPrimitive.content).toSet()
        return memories(row).filter { memory ->
            val textTerms = MemoryLexicalTokenizer.tokenize(memory["content"]!!.jsonPrimitive.content).keys
            memory["authorized"]!!.jsonPrimitive.content.toBoolean() && queryTerms.any { it in textTerms }
        }.map { it["id"]!!.jsonPrimitive.content.toLong() }.toSet()
    }

    private fun entityIds(row: JsonObject): Set<Long> {
        val query = row["query"]!!.jsonPrimitive.content
        return memories(row).filter { memory ->
            memory["authorized"]!!.jsonPrimitive.content.toBoolean() &&
                (memory["entities"]!!.jsonArray + memory["aliases"]!!.jsonArray)
                    .any { query.contains(it.jsonPrimitive.content) }
        }.map { it["id"]!!.jsonPrimitive.content.toLong() }.toSet()
    }

    private fun oneHopIds(row: JsonObject): Set<Long> {
        val direct = entityIds(row)
        return memories(row).filter { it["id"]!!.jsonPrimitive.content.toLong() in direct }
            .flatMap { it["relatedIds"]!!.jsonArray.map { id -> id.jsonPrimitive.content.toLong() } }
            .filter { id -> memories(row).any { it["id"]!!.jsonPrimitive.content.toLong() == id && it["authorized"]!!.jsonPrimitive.content.toBoolean() } }
            .toSet()
    }

    private fun memories(row: JsonObject): List<JsonObject> = row["memories"]!!.jsonArray.map { it.jsonObject }
}
