package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.ingest
import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 样本入库：来源闸门（AI 未确认禁止入库）、去重、原样保留、内置预置样本、删除。
 */
class PlfIngestionTest {

    private fun env(): Pair<PlfMemoryStore, PlfProfileService> {
        val store = PlfMemoryStore()
        return store to service(store)
    }

    @Test
    fun unconfirmedAiOutputIsRejected() {
        val (store, plf) = env()
        val result = plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = listOf("这是 AI 生成的一句", "这也是"),
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = false,
            nowMs = PlfTestSupport.NOW,
        )
        assertEquals(0, result.inserted)
        assertEquals(2, result.rejected)
        assertTrue(result.reasons.any { it.contains("未确认") })
        assertEquals(0, store.samples(PlfTestSupport.OP).size)
        assertEquals(0, plf.rebuild(PlfTestSupport.OP, PlfTestSupport.NOW).featureCount)
    }

    @Test
    fun aiUnconfirmedProvenanceIsRejectedEvenIfConfirmedFlagIsTrue() {
        val (store, plf) = env()
        val result = plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = listOf("模型输出"),
            provenance = PlfProvenance.AI_UNCONFIRMED.key,
            confirmed = true,
            nowMs = PlfTestSupport.NOW,
        )
        assertEquals(0, result.inserted)
        assertEquals(1, result.rejected)
        assertEquals(0, store.samples(PlfTestSupport.OP).size)
    }

    @Test
    fun unknownProvenanceIsRejected() {
        val (store, plf) = env()
        val result = plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = listOf("来历不明"),
            provenance = "crawled_from_somewhere",
            confirmed = true,
            nowMs = PlfTestSupport.NOW,
        )
        assertEquals(0, result.inserted)
        assertEquals(1, result.rejected)
        assertEquals(0, store.samples(PlfTestSupport.OP).size)
    }

    @Test
    fun duplicatesAreSkippedWithinBatchAndAcrossCalls() {
        val (store, plf) = env()
        val first = plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = listOf("咖啡还是那家", "咖啡还是那家", "今天下雨", ""),
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = true,
            nowMs = PlfTestSupport.NOW,
        )
        assertEquals(2, first.inserted)
        assertEquals(1, first.skippedDuplicate)
        assertEquals(1, first.rejected) // 空行

        val second = plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = listOf("咖啡还是那家"),
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = true,
            nowMs = PlfTestSupport.NOW,
        )
        assertEquals(0, second.inserted)
        assertEquals(1, second.skippedDuplicate)
        assertEquals(2, store.samples(PlfTestSupport.OP).size)
    }

    @Test
    fun rawTextIsStoredWithoutNormalization() {
        val (store, plf) = env()
        val raw = "第一行：烦，不想动😩\n第二行！！！ 就这样吧~"
        plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = listOf(raw),
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = true,
            nowMs = PlfTestSupport.NOW,
        )
        val stored = store.samples(PlfTestSupport.OP).single()
        assertEquals(raw, stored.text, "标点 / emoji / 换行不得规范化")
        assertTrue(stored.contexts.isNotEmpty(), "入库即写情境标签")
        assertEquals(PlfProvenance.USER_IMPORT.key, stored.provenance)
        assertTrue(stored.confirmed)
    }

    @Test
    fun pastedTextIsImportedLineByLine() {
        val (store, plf) = env()
        val block = "今天走了两公里\n\n  有点累  \n明天再说吧\n"
        val result = plf.importPasted(PlfTestSupport.OP, block, nowMs = PlfTestSupport.NOW)
        assertEquals(3, result.inserted)
        val texts = store.samples(PlfTestSupport.OP).map { it.text }
        assertEquals(listOf("今天走了两公里", "有点累", "明天再说吧"), texts)
        assertNotNull(result.rebuild)
        assertTrue(result.rebuild!!.featureCount > 0)
    }

    @Test
    fun builtinSamplesAreIngestedWithBuiltinProvenance() {
        val (store, plf) = env()
        val json = """
            {
              "version": 1,
              "bundles": [
                {"operatorId": "zzz001", "source": "official_dialog", "texts": ["今天的委托收工了 回去睡一会儿", "雨停了啊 那出门转转吧", "嗯 就这样"]},
                {"operatorId": "zzz002", "source": "voice", "texts": ["肚子有点饿了 先找点吃的", "这条路我熟 跟我走", "别担心 有我在"]}
              ]
            }
        """.trimIndent()
        val loader = PlfResourceLoader { name -> if (name == PlfBuiltinSamples.RESOURCE_NAME) json else null }
        val results = plf.importBuiltin(loader, nowMs = PlfTestSupport.NOW)
        assertEquals(2, results.size)
        assertEquals(3, results[0].inserted)
        assertEquals(3, results[1].inserted)

        val stored = store.samples("zzz001")
        assertEquals(3, stored.size)
        assertTrue(stored.all { it.provenance == PlfProvenance.BUILTIN.key })
        assertTrue(stored.all { it.confirmed }, "官方素材 confirmed=true")
    }

    @Test
    fun missingOrBrokenBuiltinResourceSilentlyYieldsEmpty() {
        val (store, plf) = env()
        assertEquals(0, plf.importBuiltin(null, nowMs = PlfTestSupport.NOW).size)
        assertEquals(0, PlfBuiltinSamples.parse(null).size)
        assertEquals(0, PlfBuiltinSamples.parse("{ not json").size)
        assertEquals(0, PlfBuiltinSamples.parse("""{"bundles": [{"operatorId": ""}]}""").size)
        val loader = PlfResourceLoader { _ -> "{ broken" }
        assertEquals(0, plf.importBuiltin(loader, nowMs = PlfTestSupport.NOW).size)
        assertEquals(0, store.samples(PlfTestSupport.OP).size)
    }

    @Test
    fun builtinResourceContractIsTwoOperatorsThreeLinesEach() {
        // 内置资源文件的契约：2 个角色 × 3 句占位示例（真实台词由用户提供后替换）。
        val raw = """
            {
              "version": 1,
              "bundles": [
                {"operatorId": "zzz001", "source": "official_dialog", "texts": ["a1", "a2", "a3"]},
                {"operatorId": "zzz002", "source": "voice", "texts": ["b1", "b2", "b3"]}
              ]
            }
        """.trimIndent()
        val parsed = PlfBuiltinSamples.parse(raw)
        assertEquals(2, parsed.size)
        assertTrue(parsed.all { it.texts.size == 3 })
        assertEquals(setOf("zzz001", "zzz002"), parsed.map { it.operatorId }.toSet())

        // 根数组形式也接受
        val arrayRoot = """[{"operatorId": "zzz003", "source": "story", "texts": ["x"]}]"""
        assertEquals(1, PlfBuiltinSamples.parse(arrayRoot).size)
    }

    @Test
    fun deletingSampleSoftDeletesAndRebuilds() {
        val (store, plf) = env()
        val importResult = plf.ingest("今天走了两公里", "咖啡还是那家 有点苦", "明天再说吧")
        assertEquals(3, importResult.inserted)
        val target = store.samples(PlfTestSupport.OP).first()
        val rebuilt = plf.deleteSample(PlfTestSupport.OP, target.id, PlfTestSupport.NOW)
        assertNotNull(rebuilt)
        assertEquals(2, rebuilt!!.sampleCount)
        // 软删除：行还在，但 samples() 不再返回
        assertEquals(2, store.samples(PlfTestSupport.OP).size)
        assertFalse(store.samples(PlfTestSupport.OP).any { it.id == target.id })
    }
}