package com.rhodes.privatechat.shared.domain.persona.state

import kotlin.math.pow

/**
 * M2-B-01 · 时间衰减与时间异常参数（纯函数，无副作用；读取纯内存计算、写入时物化）。
 *
 * 参数依据：docs/敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md §5.1 / §5.3-B / §6.3 / R1.2-02 / R1.3.2：
 * - 正常路径：elapsed = max(0, now - last_decay_at)；elapsed ≤ 30d 时 span = min(elapsed, 24h)；
 *   时间回拨（now < last_decay_at）→ elapsed = 0。
 * - 超过 30 天 → 该次写入进入 protected（span = 0，冻结衰减）。
 * - 自动解除（仅写事务内）：time_anomaly=1 && now ≥ anchor && now - anchor ≤ 72h → 清保护列并按 normal 物化
 *   span = min(now - last_decay_at, 24h)。
 * - 用户确认解除（路径 2）：now ≥ last_decay_at 才允许；不推进 revision、不衰减、不写事件、不改 updated_at；
 *   anomaly_discarded_ms += now - last_decay_at；last_decay_at = now；now < last_decay_at 拒绝。
 * - 半衰期/基准/阈值均为设计给定候选值（设计 §17 未决 12：具体数值 M2-C 可配置；本阶段按设计取值固化在常量）。
 */
object CharacterStateDecay {

    const val HOUR_MS: Long = 3_600_000L
    const val MINUTE_MS: Long = 60_000L

    /** 单次物化跨度上限 24h。 */
    const val DECAY_STEP_MS: Long = 24 * HOUR_MS

    /** 自动解除阈值：protected 持续 ≤ 72h 且 now ≥ anchor。 */
    const val ANOMALY_GAP_MS: Long = 72 * HOUR_MS

    /** 超过 30 天视为时间异常 → 进入 protected。 */
    const val MAX_PLAUSIBLE_GAP_MS: Long = 30 * 24 * HOUR_MS

    /** 情绪剪除阈值（<0.05 剪除）、条目上限、单事件单 facet 步长上限。 */
    const val EMOTION_PRUNE_THRESHOLD: Double = 0.05
    const val MAX_EMOTIONS: Int = 4
    const val MAX_STEP_DELTA: Double = 0.35

    /** 精力：回归基准 0.8，半衰期 8h。 */
    const val ENERGY_BASELINE: Double = 0.8
    const val ENERGY_HALF_LIFE_MS: Long = 8 * HOUR_MS

    /** 社交电量：回归基准 0.85，半衰期 2h。 */
    const val SOCIAL_BATTERY_BASELINE: Double = 0.85
    const val SOCIAL_BATTERY_HALF_LIFE_MS: Long = 2 * HOUR_MS

    /** 会话 tension 半衰期 30min；temp_emotion 半衰期 30min（设计候选 15–30min，取 30min）。 */
    const val TENSION_HALF_LIFE_MS: Long = 30 * MINUTE_MS
    const val TEMP_EMOTION_HALF_LIFE_MS: Long = 30 * MINUTE_MS

    /** 情绪半衰期（设计 §5.1 候选表；未列出类型用默认值）。 */
    val EMOTION_HALF_LIFE_MS: Map<String, Long> = mapOf(
        "joy" to 4 * HOUR_MS,
        "sadness" to 8 * HOUR_MS,
        "anger" to 2 * HOUR_MS,
        "anxiety" to 6 * HOUR_MS,
        "curiosity" to 1 * HOUR_MS,
        "embarrassment" to 4 * HOUR_MS,
        "frustration" to 4 * HOUR_MS,
        "calm" to 6 * HOUR_MS,
        "loneliness" to 6 * HOUR_MS,
        "excitement" to 4 * HOUR_MS,
    )
    const val DEFAULT_EMOTION_HALF_LIFE_MS: Long = 6 * HOUR_MS

    fun halfLifeOf(type: String): Long = EMOTION_HALF_LIFE_MS[type] ?: DEFAULT_EMOTION_HALF_LIFE_MS

    fun clamp01(v: Double): Double = if (v.isNaN()) 0.0 else v.coerceIn(0.0, 1.0)

    /** 指数衰减因子 2^(-elapsed/halfLife)。 */
    fun factor(elapsedMs: Long, halfLifeMs: Long): Double =
        if (elapsedMs <= 0L) 1.0 else 2.0.pow(-elapsedMs.toDouble() / halfLifeMs.toDouble())

    /** 纯函数：有效已流逝跨度（时间回拨 → 0）。 */
    fun effectiveElapsedMs(nowMs: Long, lastDecayAt: Long): Long =
        if (nowMs > lastDecayAt) nowMs - lastDecayAt else 0L

    // ---------- facet 级衰减 ----------

    fun decayEmotionEntries(entries: List<EmotionEntry>, elapsedMs: Long, halfLife: (String) -> Long): List<EmotionEntry> {
        if (elapsedMs <= 0L) return entries
        val out = ArrayList<EmotionEntry>(entries.size)
        for (e in entries) {
            val i = clamp01(e.intensity * factor(elapsedMs, halfLife(e.type)))
            if (i >= EMOTION_PRUNE_THRESHOLD) out.add(e.copy(intensity = i))
        }
        return out
    }

    fun decayEnergy(energy: Double, elapsedMs: Long): Double {
        if (elapsedMs <= 0L) return clamp01(energy)
        return clamp01(ENERGY_BASELINE + (energy - ENERGY_BASELINE) * factor(elapsedMs, ENERGY_HALF_LIFE_MS))
    }

    fun decaySocialBattery(battery: Double, elapsedMs: Long): Double {
        if (elapsedMs <= 0L) return clamp01(battery)
        return clamp01(SOCIAL_BATTERY_BASELINE + (battery - SOCIAL_BATTERY_BASELINE) * factor(elapsedMs, SOCIAL_BATTERY_HALF_LIFE_MS))
    }

    fun decayTension(tension: Double, elapsedMs: Long): Double {
        if (elapsedMs <= 0L) return clamp01(tension)
        return clamp01(tension * factor(elapsedMs, TENSION_HALF_LIFE_MS))
    }

    fun decayTempEmotionEntries(entries: List<EmotionEntry>, elapsedMs: Long): List<EmotionEntry> =
        decayEmotionEntries(entries, elapsedMs) { TEMP_EMOTION_HALF_LIFE_MS }

    /** 对全局状态 facet 应用一段衰减（只改 facet，不改元数据）。 */
    fun decayGlobal(state: CharacterState, elapsedMs: Long): CharacterState {
        if (elapsedMs <= 0L) return state
        return state.copy(
            emotion = decayEmotionEntries(state.emotion, elapsedMs, ::halfLifeOf),
            energy = decayEnergy(state.energy, elapsedMs),
            socialBattery = decaySocialBattery(state.socialBattery, elapsedMs),
        )
    }

    /** 对会话状态 facet 应用一段衰减（只改 facet，不改元数据）。 */
    fun decaySession(state: CharacterSessionState, elapsedMs: Long): CharacterSessionState {
        if (elapsedMs <= 0L) return state
        return state.copy(
            tension = decayTension(state.tension, elapsedMs),
            tempEmotion = decayTempEmotionEntries(state.tempEmotion, elapsedMs),
        )
    }
}
