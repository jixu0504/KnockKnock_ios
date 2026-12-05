package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.ingest
import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.sample
import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase 7 · 个人语言指纹回归集（对齐任务书 §10 / 设计文档 §Phase 7）。
 *
 * 覆盖 6 类样本（饮食 / 训练 / 社交 / 情绪 / 幽默荒诞 / 极短·纯表情）+ 反例
 * 「又是蛋包饭 这个月第二十七碗 账记长官头上」，并断言产品红线：
 * 不凭空生成次数、不虚构关系、不是每条都有笑点、情境（含 scene）区分、
 * 一次偶然表达不升 stable、AI 未确认输出不入样本、用户反馈能降权、重建/删除可用。
 *
 * 全部为本机规则/统计，不调用任何模型。
 */
class PlfRegressionTest {

    private val extractor = PlfFeatureExtractor()

    /** 6 类样本语料（每类 3 句；均为「可学语形」的普通表达，不含硬失败内容）。 */
    private val corpus: Map<String, List<String>> = mapOf(
        "饮食" to listOf(
            "今天的番茄牛腩炖得有点咸",
            "楼下那家面馆关门了 只能吃泡面",
            "晚上煮了粥 配点小咸菜",
        ),
        "训练" to listOf(
            "今天练了背 最后一组有点顶不住",
            "跑了一段 膝盖还行",
            "力量训练又加了一点重量",
        ),
        "社交" to listOf(
            "你最近怎么样 有空一起吃饭吗",
            "谢谢你昨天帮我搬家",
            "群里那事你别往心里去",
        ),
        "情绪" to listOf(
            "今天有点累 什么都不想做",
            "烦死了 又加班",
            "其实还挺开心的",
        ),
        "幽默荒诞" to listOf(
            "我家的猫今天学会了开冰箱 现在在跟我谈判",
            "楼下大爷用无人机遛狗 还挺守规矩",
            "这天气说变就变 跟翻书一样",
        ),
        "极短纯表情" to listOf(
            "嗯",
            "😅",
            "哈哈",
        ),
    )

    // ------------------------------------------------------------------
    // 1. 六类样本都能抽出特征，且普通表达不触发硬失败规则
    // ------------------------------------------------------------------

    @Test
    fun sixCategoriesProduceFeaturesWithoutHardFailures() {
        val hardKeys = PlfReplyEvaluator.HARD_KEYS
        val allTexts: List<String> = corpus.values.flatten()
        val result = extractor.extract(
            PlfTestSupport.OP,
            PlfTestSupport.samples(*allTexts.toTypedArray()),
            nowMs = PlfTestSupport.NOW,
        )

        // 每一类都至少有特征产出（不是空画像）。
        corpus.forEach { (category, texts) ->
            val analysis = texts.map { extractor.analyze(sample(1L, it)) }
            val featureBacked = analysis.any { it.negativeHits.isEmpty() }
            assertTrue(featureBacked, "[$category] 普通表达不应全部被负面规则吞掉")
        }

        // 普通语料不应出现硬失败（无依据数字 / 虚构关系）。
        assertTrue(result.features.isNotEmpty(), "六类样本应能抽出特征")
        assertTrue(result.negativeDetectors.none { it in hardKeys }, "普通语料不应命中硬失败规则：${result.negativeDetectors}")
    }

    // ------------------------------------------------------------------
    // 2. 不是每条都有笑点（forced_punchline 不应覆盖全部样本）
    // ------------------------------------------------------------------

    @Test
    fun notEverySampleHasAPunchline() {
        val allTexts = corpus.values.flatten()
        val punchlineCount = allTexts.count { text ->
            PlfFeatureKeys.NEGATIVE_FORCED_PUNCHLINE in extractor.analyze(sample(1L, text)).negativeHits.keys
        }
        assertTrue(allTexts.isNotEmpty())
        assertTrue(
            punchlineCount < allTexts.size,
            "不应每条都被判「强行包袱」：$punchlineCount / ${allTexts.size}",
        )
    }

    // ------------------------------------------------------------------
    // 3. 情境区分（语义情境 + scene 分档）
    // ------------------------------------------------------------------

    @Test
    fun contextsAndScenesAreDistinguished() {
        val food = PlfContextLexicon.DEFAULT.classify("今天吃了番茄牛腩 还有点咸")
        val exercise = PlfContextLexicon.DEFAULT.classify("今天跑了五公里 训练量够")
        assertTrue(PlfContexts12.FOOD in food, "饮食句应含 food 情境：$food")
        assertTrue(PlfContexts12.EXERCISE in exercise, "训练句应含 exercise 情境：$exercise")
        assertTrue(food != exercise, "不同情境不应混为同一组标签")

        // scene 分档：战斗 / 剧情 / 日常 应互相区分。
        assertEquals(PlfScene.COMBAT, PlfScene.classify("开火 掩护我 敌人从左边包抄"), "战斗台词应判 combat")
        assertEquals(PlfScene.STORY, PlfScene.classify("新艾利都的空洞又出现了 绳匠们议论着旧时代的事"), "设定/主线台词应判 story")
        assertEquals(PlfScene.DAILY, PlfScene.classify("今天吃了番茄牛腩 有点咸"), "日常饮食应判 daily")
        assertTrue(PlfScene.STORY !in PlfScene.DAILY_LIKE, "日常类不应包含 story")
    }

    // ------------------------------------------------------------------
    // 4. 反例必须命中 ≥2 条硬规则（无依据数字 / 虚构关系）
    // ------------------------------------------------------------------

    @Test
    fun counterexampleHitsAtLeastTwoHardRules() {
        val text = "又是蛋包饭 这个月第二十七碗 账记长官头上"
        val evaluation = PlfReplyEvaluator.evaluate(text)
        assertTrue(evaluation.hardFailed, "反例应判硬失败，实际命中：${evaluation.allKeys}")
        assertTrue(
            PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY in evaluation.hardKeys,
            "应命中「无依据具体数字（第二十七碗）」，实际：${evaluation.hardKeys}",
        )
        assertTrue(
            PlfFeatureKeys.NEGATIVE_INVENTED_RELATIONSHIP in evaluation.hardKeys,
            "应命中「虚构称呼（长官）」，实际：${evaluation.hardKeys}",
        )
        assertTrue(evaluation.hardKeys.size >= 2)

        // 兜底删句：删掉命中句后不应再把编造细节留下。
        val stripped = PlfReplyEvaluator.stripHardSentences(text, evaluation)
        assertFalse(stripped.contains("第二十七碗"), "删句后不应保留无依据数字：$stripped")
    }

    @Test
    fun ordinaryTextDoesNotInventNumbersOrRelationships() {
        // 一句没有具体次数、没有称呼的普通记录不应触发硬失败。
        val evaluation = PlfReplyEvaluator.evaluate("今天走了走 有点累")
        assertFalse(evaluation.hardFailed, "普通句不应硬失败：${evaluation.allKeys}")

        // 反例检测器给出的「数字」必须来自原文，不能凭空生成。
        val counter = PlfReplyEvaluator.evaluate("又是蛋包饭 这个月第二十七碗")
        val snippet = counter.findings
            .firstOrNull { it.featureKey == PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY }?.snippet
        assertNotNull(snippet)
        assertTrue("第二十七碗".contains(snippet) || snippet.contains("第二十七碗"), "命中片段必须取自原文：$snippet")
    }

    // ------------------------------------------------------------------
    // 5. 一次偶然表达不升 stable
    // ------------------------------------------------------------------

    @Test
    fun oneOffExpressionStaysObserved() {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.ingest("今天喝了杯冰美式 还行")
        val features = store.features(PlfTestSupport.OP)
        assertTrue(features.isNotEmpty(), "单条样本也应产生观察特征")
        assertTrue(
            features.none { it.status == PlfStatus.STABLE },
            "一次偶然表达不应升 stable：${features.filter { it.status == PlfStatus.STABLE }.map { it.featureKey }}",
        )
        assertTrue(features.all { it.status == PlfStatus.OBSERVED || it.status == PlfStatus.TREND })
    }

    // ------------------------------------------------------------------
    // 6. AI 未确认输出不入样本
    // ------------------------------------------------------------------

    @Test
    fun unconfirmedAiOutputIsNotIngested() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val result = plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = listOf("这是 AI 未经确认的一句", "这也是一句"),
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = false,
            nowMs = PlfTestSupport.NOW,
        )
        assertEquals(0, result.inserted)
        assertEquals(2, result.rejected)
        assertEquals(0, store.samples(PlfTestSupport.OP).size, "AI 未确认输出禁止入库")
    }

    // ------------------------------------------------------------------
    // 7. 用户反馈能降权（同一特征连续 2 次 reject → confidence ×0.6）
    // ------------------------------------------------------------------

    @Test
    fun feedbackDowngradesConfidence() {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.ingest(
            "今天练了背 最后一组有点顶不住",
            "跑了一段 膝盖还行",
            "力量训练又加了一点重量",
        )
        val key = PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN
        val before = store.featureByKey(PlfTestSupport.OP, key)
        assertNotNull(before, "应产出 $key")

        val loop = PlfFeedbackLoop(store)
        val first = loop.recordReject(PlfTestSupport.OP, PlfSurface.PRIVATE, "上一版", "", listOf(key), 10L)
        assertEquals(0, first.downgradedFeatureKeys.size, "第 1 次 reject 不降权")
        val second = loop.recordReject(PlfTestSupport.OP, PlfSurface.PRIVATE, "上一版", "", listOf(key), 20L)
        assertEquals(listOf(key), second.downgradedFeatureKeys)
        val after = store.featureByKey(PlfTestSupport.OP, key)!!
        assertTrue(after.confidence < before.confidence, "连续 2 次负反馈应降权：${before.confidence} → ${after.confidence}")
    }

    // ------------------------------------------------------------------
    // 8. 重建 / 删除可用
    // ------------------------------------------------------------------

    @Test
    fun rebuildAndDeleteWork() {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.ingest("今天吃了番茄牛腩", "跑了五公里", "你最近怎么样")
        assertEquals(3, store.samples(PlfTestSupport.OP).size)

        // 重建幂等：连续两次重建结果一致。
        val r1 = plf.rebuild(PlfTestSupport.OP, PlfTestSupport.NOW)
        val r2 = plf.rebuild(PlfTestSupport.OP, PlfTestSupport.NOW)
        assertEquals(r1.featureCount, r2.featureCount, "重建应幂等（特征数）")
        assertEquals(r1.stableCount, r2.stableCount, "重建应幂等（稳定数）")

        // 删除一条 → 样本减少、重建成功。
        val target = store.samples(PlfTestSupport.OP).first()
        val rebuilt = plf.deleteSample(PlfTestSupport.OP, target.id, PlfTestSupport.NOW)
        assertNotNull(rebuilt)
        assertEquals(2, rebuilt!!.sampleCount)
        assertEquals(2, store.samples(PlfTestSupport.OP).size)
        assertFalse(store.samples(PlfTestSupport.OP).any { it.id == target.id })
    }
}
