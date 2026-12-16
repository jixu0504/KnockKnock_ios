package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 0.7.1 · 好感度随互动增减（本地规则）。
 * 冒犯扣分（按强度 1~3）；道歉/示好 +2；普通 +1；每日净增封顶 10；夹在 0..100。
 */
class IntimacyRuleTest {

    private fun hostile(intensity: Int) = MoodImpulse(intensity = intensity, cause = "被说「没用」", tab = true, kind = MoodImpulse.Kind.HOSTILE)
    private fun soothe() = MoodImpulse(intensity = 2, cause = "对方道歉/示好", tab = false, kind = MoodImpulse.Kind.SOOTHING)

    @Test
    fun deltaFollowsImpulseKindAndIntensity() {
        assertEquals(-1, IntimacyRule.delta(hostile(3)))
        assertEquals(-2, IntimacyRule.delta(hostile(6)))
        assertEquals(-3, IntimacyRule.delta(hostile(9)))
        assertEquals(2, IntimacyRule.delta(soothe()))
        assertEquals(1, IntimacyRule.delta(null))
    }

    @Test
    fun applyClampsToZeroAndHundred() {
        val (low, dLow, _) = IntimacyRule.apply(current = 1, impulse = hostile(9), dailyGain = 0)
        assertEquals(0, low); assertEquals(-1, dLow)
        val (high, dHigh, _) = IntimacyRule.apply(current = 100, impulse = null, dailyGain = 0)
        assertEquals(100, high); assertEquals(0, dHigh)
    }

    @Test
    fun dailyGainCapStopsPositiveGrowth() {
        val (v1, d1, g1) = IntimacyRule.apply(current = 50, impulse = null, dailyGain = 9)
        assertEquals(51, v1); assertEquals(1, d1); assertEquals(10, g1)
        val (v2, d2, g2) = IntimacyRule.apply(current = v1, impulse = soothe(), dailyGain = g1)
        assertEquals(51, v2); assertEquals(0, d2); assertEquals(10, g2)
        // 扣分不受日上限影响
        val (v3, d3, g3) = IntimacyRule.apply(current = v2, impulse = hostile(6), dailyGain = g2)
        assertEquals(49, v3); assertEquals(-2, d3); assertTrue(g3 <= 10)
    }

    @Test
    fun soothingAndNeutralConversationGrowIntimacy() {
        val (v1, d1, g1) = IntimacyRule.apply(current = 30, impulse = soothe(), dailyGain = 0)
        assertEquals(32, v1); assertEquals(2, d1); assertEquals(2, g1)
        val (v2, d2, g2) = IntimacyRule.apply(current = v1, impulse = null, dailyGain = g1)
        assertEquals(33, v2); assertEquals(1, d2); assertEquals(3, g2)
    }
}
