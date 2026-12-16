package com.rhodes.privatechat.shared.domain.persona

/**
 * 0.7.1 · 好感度随互动增减（本地规则；纯函数，无 I/O）。
 *
 * 每条成功回复后，按本轮「本地情绪触发」[UserEmotionTrigger.judge] 的判定给好感加减：
 *  - 冒犯/贬低（HOSTILE）：按强度扣 1~3（强度 >=9 扣 3，>=6 扣 2，否则扣 1）
 *  - 道歉/示好（SOOTHING）：+2
 *  - 普通对话：+1
 *
 * 每天净增上限 [DAILY_GAIN_CAP]（只对增加生效，扣分不受限）；结果夹在 0..[MAX]。
 * 好感仍然只是展示——**不注入提示词**（沿用 0.6.0 的决定）。
 */
object IntimacyRule {

    const val MAX: Int = 100
    const val DAILY_GAIN_CAP: Int = 10

    /** 单轮好感增量（未过日上限）。 */
    fun delta(impulse: MoodImpulse?): Int = when (impulse?.kind) {
        MoodImpulse.Kind.HOSTILE -> when {
            impulse.intensity >= 9 -> -3
            impulse.intensity >= 6 -> -2
            else -> -1
        }
        MoodImpulse.Kind.SOOTHING -> 2
        null -> 1
    }

    /**
     * 应用一次互动。
     * @param current 当前好感（0..100）
     * @param dailyGain 今日已净增（只累计增加的部分）
     * @return (新好感, 实际变化量, 新的今日净增)
     */
    fun apply(current: Int, impulse: MoodImpulse?, dailyGain: Int): Triple<Int, Int, Int> {
        var d = delta(impulse)
        if (d > 0) {
            val room = (DAILY_GAIN_CAP - dailyGain.coerceAtLeast(0)).coerceAtLeast(0)
            d = minOf(d, room)
        }
        val next = (current + d).coerceIn(0, MAX)
        val actual = next - current
        val nextDaily = if (actual > 0) dailyGain.coerceAtLeast(0) + actual else dailyGain.coerceAtLeast(0)
        return Triple(next, actual, nextDaily)
    }
}
