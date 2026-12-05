package com.rhodes.privatechat.shared.domain.plf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 反馈闭环：同一特征累计 2 次 reject → confidence × 0.6；explicit_user / rejected 不降权。 */
class PlfFeedbackLoopTest {

    private fun feature(key: String, confidence: Double = 0.8, origin: PlfOrigin = PlfOrigin.OBSERVED, status: PlfStatus = PlfStatus.STABLE): PlfFeatureRecord =
        PlfFeatureRecord(
            id = 0,
            ownerId = "op1",
            featureKey = key,
            category = PlfCategory.SYNTACTIC,
            name = "平均长度（字）",
            value = PlfFeatureValue(12.0, count = 4, samples = 4),
            occurrenceCount = 4,
            sampleCount = 4,
            contexts = emptySet(),
            origin = origin,
            confidence = confidence,
            status = status,
            firstSeenAt = 1L,
            lastObservedAt = 1L,
            updatedAt = 1L,
        )

    @Test
    fun secondRejectDowngradesConfidenceByPointSix() {
        val store = PlfMemoryStore()
        val key = PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN
        store.upsertFeature(feature(key))
        val loop = PlfFeedbackLoop(store)

        val first = loop.recordReject("op1", PlfSurface.PRIVATE, "上一版", "", listOf(key), 10L)
        assertEquals(0, first.downgradedFeatureKeys.size, "第 1 次不应降权")
        PlfTestSupport.assertClose(0.8, store.featureByKey("op1", key)!!.confidence)

        val second = loop.recordReject("op1", PlfSurface.PRIVATE, "上一版", "", listOf(key), 20L)
        assertEquals(listOf(key), second.downgradedFeatureKeys)
        PlfTestSupport.assertClose(0.48, store.featureByKey("op1", key)!!.confidence, message = "0.8 × 0.6 = 0.48")

        // 第 3 次不降，第 4 次再降一档
        loop.recordReject("op1", PlfSurface.PRIVATE, "上一版", "", listOf(key), 30L)
        PlfTestSupport.assertClose(0.48, store.featureByKey("op1", key)!!.confidence)
        loop.recordReject("op1", PlfSurface.PRIVATE, "上一版", "", listOf(key), 40L)
        PlfTestSupport.assertClose(0.288, store.featureByKey("op1", key)!!.confidence, message = "0.48 × 0.6")
    }

    @Test
    fun explicitUserFeatureIsNeverDowngraded() {
        val store = PlfMemoryStore()
        val key = PlfFeatureKeys.explicitNegative("尬聊")
        store.upsertFeature(feature(key, confidence = 1.0, origin = PlfOrigin.EXPLICIT_USER))
        val loop = PlfFeedbackLoop(store)
        repeat(4) { loop.recordReject("op1", PlfSurface.PRIVATE, "上一版", "", listOf(key), 10L) }
        assertEquals(1.0, store.featureByKey("op1", key)!!.confidence, 0.0001)
    }

    @Test
    fun feedbackRowsCarrySurfaceAndKind() {
        val store = PlfMemoryStore()
        val loop = PlfFeedbackLoop(store)
        val outcome = loop.recordReject("op1", PlfSurface.MOMENT, "上一版", "", emptyList(), 10L)
        assertEquals(1, outcome.recorded)
        val rows = store.feedback("op1")
        assertTrue(rows.isNotEmpty())
        assertEquals("reject", rows.first().kind)
        assertEquals("moment", rows.first().surface)
    }

    @Test
    fun runtimeRecordsEvaluationFindings() {
        val store = PlfMemoryStore()
        val src = PlfMapSettingsSource()
        val runtime = PlfRuntime(store, src)
        val evaluation = runtime.evaluate("最近真累。这个月第二十七碗了。回去再说吧。")
        val outcome = runtime.recordEvaluation("op1", PlfSurface.MOMENT, "x", "", evaluation, 10L)
        assertEquals(evaluation.allKeys.distinct().size, outcome.recorded)
        assertTrue(store.feedback("op1").any { it.featureKey == PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY })
    }
}
