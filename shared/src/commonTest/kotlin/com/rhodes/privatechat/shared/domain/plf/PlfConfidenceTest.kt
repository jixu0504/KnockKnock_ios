package com.rhodes.privatechat.shared.domain.plf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 置信度 / 状态流转 / 时间衰减 / 明确要求优先（设计文档 §2.3 + 任务书 §5）。
 */
class PlfConfidenceTest {

    private val now = PlfTestSupport.NOW
    private val day = PlfTestSupport.DAY_MS

    private fun evaluate(
        occurrence: Int,
        samples: Int,
        origin: PlfOrigin = PlfOrigin.OBSERVED,
        lastObservedAt: Long = now,
        config: PlfConfig = PlfConfig(),
        previous: PlfStatus? = null,
    ): PlfConfidence.Result = PlfConfidence(config).evaluate(
        occurrenceCount = occurrence,
        sampleCount = samples,
        contexts = setOf(PlfContexts12.DAILY_LIFE),
        lastObservedAt = lastObservedAt,
        nowMs = now,
        origin = origin,
        previousStatus = previous,
    )

    @Test
    fun thresholdStateTransitions() {
        // 1 次观察 → observed
        assertEquals(PlfStatus.OBSERVED, evaluate(1, 1).status)
        // 2 次（observeMin）→ 仍是 observed
        assertEquals(PlfStatus.OBSERVED, evaluate(2, 2).status)
        // 3 次（trendMin）→ trend
        assertEquals(PlfStatus.TREND, evaluate(3, 3).status)
        // 4 次 → 仍 trend（stableMin 默认 5）
        assertEquals(PlfStatus.TREND, evaluate(4, 4).status)
        // 5 次且 3 个以上独立样本 → stable
        assertEquals(PlfStatus.STABLE, evaluate(5, 5).status)
    }

    @Test
    fun customThresholdsAreConfigurable() {
        val config = PlfConfig(observeMin = 1, trendMin = 2, stableMin = 3)
        assertEquals(PlfStatus.OBSERVED, evaluate(1, 1, config = config).status)
        assertEquals(PlfStatus.TREND, evaluate(2, 2, config = config).status)
        assertEquals(PlfStatus.STABLE, evaluate(3, 3, config = config).status)
    }

    @Test
    fun confidenceFormulaUsesOccurrenceOverSamples() {
        // occurrence / max(4, sampleCount)：occ=2、samples=4 → 0.5
        PlfTestSupport.assertClose(0.5, evaluate(2, 4).confidence)
        // occ=10、samples=3 → min(1, 10/4) = 1.0
        PlfTestSupport.assertClose(1.0, evaluate(10, 3).confidence)
        // 单次观察 → 1/4
        PlfTestSupport.assertClose(0.25, evaluate(1, 1).confidence)
    }

    @Test
    fun timeDecayHalvesAtNinetyDays() {
        val old = evaluate(4, 4, lastObservedAt = now - 90 * day)
        PlfTestSupport.assertClose(0.5, old.confidence)
        // 180 天 → 0.25
        PlfTestSupport.assertClose(0.25, evaluate(4, 4, lastObservedAt = now - 180 * day).confidence)
        // 当前时间不衰减
        PlfTestSupport.assertClose(1.0, evaluate(4, 4).confidence)
    }

    @Test
    fun decayModesThirtyNinetyOffAndCustomOverride() {
        // 30d：30 天 → 0.5
        PlfTestSupport.assertClose(
            0.5,
            evaluate(4, 4, lastObservedAt = now - 30 * day, config = PlfConfig(decayMode = "30d")).confidence,
        )
        // off：永不衰减（2 年后仍是满值）
        PlfTestSupport.assertClose(
            1.0,
            evaluate(4, 4, lastObservedAt = now - 730 * day, config = PlfConfig(decayMode = "off")).confidence,
        )
        // 自定义半衰期覆盖（120 天）：120 天 → 0.5
        PlfTestSupport.assertClose(
            0.5,
            evaluate(
                4, 4,
                lastObservedAt = now - 120 * day,
                config = PlfConfig(decayMode = "90d", decayHalfLifeDaysOverride = 120),
            ).confidence,
        )
        assertEquals(30.0, PlfConfig(decayMode = "30d").halfLifeDays())
        assertEquals(90.0, PlfConfig(decayMode = "90d").halfLifeDays())
        assertEquals(null, PlfConfig(decayMode = "off").halfLifeDays())
    }

    @Test
    fun explicitUserIsStableAndNeverDecays() {
        val result = evaluate(
            occurrence = 0,
            samples = 0,
            origin = PlfOrigin.EXPLICIT_USER,
            lastObservedAt = now - 3650 * day,
        )
        assertEquals(PlfStatus.STABLE, result.status)
        assertEquals(1.0, result.confidence)
    }

    @Test
    fun rejectedDecisionIsNotOverturnedByRebuild() {
        val result = evaluate(10, 10, previous = PlfStatus.REJECTED)
        assertEquals(PlfStatus.REJECTED, result.status)
        assertEquals(0.0, result.confidence)
    }

    @Test
    fun decayNeverDeletesLongTermStableStatus() {
        // 衰减只降 confidence，状态仍是 stable（任务书 §5）
        val result = evaluate(10, 10, lastObservedAt = now - 900 * day)
        assertEquals(PlfStatus.STABLE, result.status)
        assertTrue(result.confidence < 0.5)
        assertTrue(result.confidence > 0.0)
    }
}