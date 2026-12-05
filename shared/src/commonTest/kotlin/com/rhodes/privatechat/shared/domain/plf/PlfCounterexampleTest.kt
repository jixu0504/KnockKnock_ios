package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.byKey
import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.sample
import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.samples
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 任务书 §10 反例回归：
 * 「又是蛋包饭 这个月第二十七碗 账记长官头上」
 * 预期命中：强行包袱 / 无依据具体数字 / 虚构人物关系（至少 2 项硬规则）。
 * 且必须能被提取器写成 negative 维度的特征 + 证据，供后续评估器（Phase B）使用。
 */
class PlfCounterexampleTest {

    private val extractor = PlfFeatureExtractor()
    private val counterexample = "又是蛋包饭 这个月第二十七碗 账记长官头上"

    @Test
    fun counterexampleHitsAtLeastTwoHardNegativeDetectors() {
        val analysis = extractor.analyze(sample(1L, counterexample))
        val hits = analysis.negativeHits.keys

        assertTrue(
            PlfFeatureKeys.NEGATIVE_FORCED_PUNCHLINE in hits,
            "应命中强行包袱（三段式 + 「又是」起头），实际：$hits",
        )
        assertTrue(
            PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY in hits,
            "应命中无依据具体次数「第二十七碗」，实际：$hits",
        )
        assertTrue(
            PlfFeatureKeys.NEGATIVE_INVENTED_RELATIONSHIP in hits,
            "应命中虚构称呼「长官」，实际：$hits",
        )
        assertEquals("第二十七碗", analysis.negativeHits[PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY])
        assertTrue(hits.size >= 2)
    }

    @Test
    fun counterexampleBecomesNegativeFeaturesWithEvidence() {
        val result = extractor.extract(PlfTestSupport.OP, samples(counterexample), nowMs = PlfTestSupport.NOW)
        val byKey = result.byKey()
        assertTrue(PlfFeatureKeys.NEGATIVE_FORCED_PUNCHLINE in byKey)
        assertTrue(PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY in byKey)
        assertTrue(PlfFeatureKeys.NEGATIVE_INVENTED_RELATIONSHIP in byKey)
        assertTrue(byKey.keys.count { it.startsWith("negative.") } >= 2)
        assertTrue(result.negativeDetectors.size >= 2)

        val unsupported = byKey.getValue(PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY)
        assertEquals(1, unsupported.sampleCount)
        assertEquals(PlfCategory.NEGATIVE, unsupported.category)
        assertEquals(PlfOrigin.INFERRED, unsupported.origin)
        assertTrue(unsupported.evidence.isNotEmpty())
        assertTrue(unsupported.evidence.first().excerpt.length <= PLF_EXCERPT_MAX)
    }

    @Test
    fun ordinarySentenceDoesNotTriggerHardNegativeRules() {
        // 正常一句日常记录：没有三段式、没有次数、没有称呼
        val analysis = extractor.analyze(sample(1L, "今天走了两公里 有点累"))
        assertTrue(PlfFeatureKeys.NEGATIVE_FORCED_PUNCHLINE !in analysis.negativeHits)
        assertTrue(PlfFeatureKeys.NEGATIVE_INVENTED_RELATIONSHIP !in analysis.negativeHits)
        // 「今天」是眼前事实，两公里不算无依据
        assertTrue(PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY !in analysis.negativeHits)
    }
}