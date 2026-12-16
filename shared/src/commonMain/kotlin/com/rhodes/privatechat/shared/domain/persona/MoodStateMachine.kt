package com.rhodes.privatechat.shared.domain.persona

import kotlin.math.floor
import kotlin.math.pow

/**
 * 0.7.1 人格系统 · 情绪状态机（计划书 §3.2，纯函数，无 I/O）。
 *
 * 核心规则：
 *  1. 衰减按真实时间（半衰期见 [MoodRules.halfLifeHours]），不按对话轮数；
 *  2. 挂账（tab）期间不衰减——挂在账上的事不会自己消失；
 *  3. 升级要连续 2 轮达标，且单轮最多升一档；
 *  4. 挂账只在 report.tab == true 时置 true；当应用后的 label 是 CALM 或 MENDING
 *     时自动 tab=false 并发 tab_clear 事件。
 *
 * 模型只上报 `【情绪】`（强度/起因/挂账）；是否采纳、升不升档、降不降档全在这里判。
 */
object MoodStateMachine {

    /** 档位对应的「降一档」。 */
    private fun downFrom(label: MoodLabel): MoodLabel = when (label) {
        MoodLabel.BREAKDOWN -> MoodLabel.COLD
        MoodLabel.COLD -> MoodLabel.MENDING
        MoodLabel.ARGUING -> MoodLabel.MENDING
        MoodLabel.MENDING -> MoodLabel.CALM
        MoodLabel.ANNOYED -> MoodLabel.CALM
        MoodLabel.CALM -> MoodLabel.CALM
    }

    /** 强度对应的目标档位（0..4）。 */
    private fun levelForIntensity(intensity: Int): Int = when {
        intensity >= 9 -> 4
        intensity >= 7 -> 3
        intensity >= 6 -> 2
        intensity >= 3 -> 1
        else -> 0
    }

    private fun labelForLevel(level: Int): MoodLabel = when {
        level <= 0 -> MoodLabel.CALM
        level == 1 -> MoodLabel.ANNOYED
        level == 2 -> MoodLabel.ARGUING
        level == 3 -> MoodLabel.COLD
        else -> MoodLabel.BREAKDOWN
    }

    private fun clampIntensity(value: Int): Int = value.coerceIn(0, MoodRules.MAX_INTENSITY)

    private fun cleanCause(value: String): String = value.trim().take(40)

    /**
     * 纯时间衰减：按 `now - setAt` 折算强度，掉到当前档门槛之下就降一档。
     * CALM / 强度<=0 / 挂账 → 原样返回。
     */
    fun tick(state: MoodState, now: Long): MoodTransition {
        if (state.label == MoodLabel.CALM || state.intensity <= 0) return MoodTransition(state)
        if (state.tab) return MoodTransition(state)
        if (state.setAt <= 0L || now <= state.setAt) return MoodTransition(state)

        val halfLife = MoodRules.halfLifeMs(state.label)
        if (halfLife <= 0L) return MoodTransition(state)

        val elapsed = (now - state.setAt).toDouble()
        val factor = 2.0.pow(-(elapsed / halfLife.toDouble()))
        val newIntensity = floor(state.intensity.toDouble() * factor).toInt().coerceAtLeast(0)

        val threshold = MoodRules.thresholdOf(state.label)
        if (newIntensity < threshold) {
            val to = downFrom(state.label)
            val next = state.copy(
                label = to,
                intensity = newIntensity,
                setAt = now,
                escalationCandidate = MoodLabel.CALM,
                escalationStreak = 0,
                updatedAt = now,
            )
            return MoodTransition(
                state = next,
                events = listOf(
                    MoodEvent("decay", state.label, to, newIntensity, state.cause),
                ),
            )
        }
        return MoodTransition(state.copy(intensity = newIntensity, updatedAt = now))
    }

    /**
     * 采纳模型上报的 `【情绪】` delta（规则见计划书 §3.2，确定性）。
     *
     * @param state 当前状态（调用方应先 [tick]）
     */
    fun applyReport(state: MoodState, report: MoodReport, now: Long): MoodTransition {
        val events = mutableListOf<MoodEvent>()
        val intensity = clampIntensity(report.intensity)
        val cause = cleanCause(report.cause)

        // 挂账：report.tab == true 才置 true（原来是 false 则发 tab_set）
        var tab = state.tab
        if (report.tab && !tab) {
            events += MoodEvent("tab_set", state.label, state.label, intensity, cause)
            tab = true
        }

        var next = when {
            intensity <= 2 -> applyLowIntensity(state, intensity, cause, tab, now, events)
            else -> {
                val targetLevel = levelForIntensity(intensity)
                when {
                    targetLevel > state.label.level ->
                        applyEscalation(state, intensity, cause, tab, now, events)
                    targetLevel == state.label.level ->
                        applySameLevel(state, targetLevel, intensity, cause, tab, now, events)
                    else ->
                        applyDeescalation(state, intensity, cause, tab, now, events)
                }
            }
        }

        // 从「有情绪」降回 CALM / MENDING 时自动清挂账（还在累计升级候选、仍停留在 CALM 时不清——
        // 否则第一轮冒犯置上的挂账会被立刻抹掉）
        val descendedToCalm = (next.label == MoodLabel.CALM || next.label == MoodLabel.MENDING) &&
            state.label != MoodLabel.CALM && state.label != MoodLabel.MENDING
        if (descendedToCalm && next.tab) {
            next = next.copy(tab = false)
            events += MoodEvent("tab_clear", next.label, next.label, intensity, cause)
        }
        return MoodTransition(next, events)
    }

    /** 规则 1：强度 <= 2（含 0）。 */
    private fun applyLowIntensity(
        state: MoodState,
        intensity: Int,
        cause: String,
        tab: Boolean,
        now: Long,
        events: MutableList<MoodEvent>,
    ): MoodState {
        if (state.label == MoodLabel.CALM) {
            return state.copy(intensity = 0, tab = tab, updatedAt = now)
        }
        val to = downFrom(state.label)
        events += MoodEvent("deescalate", state.label, to, intensity, cause)
        return state.copy(
            label = to,
            intensity = 0,
            cause = cause.ifEmpty { state.cause },
            setAt = now,
            tab = tab,
            escalationCandidate = MoodLabel.CALM,
            escalationStreak = 0,
            updatedAt = now,
        )
    }

    /** 规则 2：目标档高于当前档（限一档 + 连续两轮达标）。 */
    private fun applyEscalation(
        state: MoodState,
        intensity: Int,
        cause: String,
        tab: Boolean,
        now: Long,
        events: MutableList<MoodEvent>,
    ): MoodState {
        val target = labelForLevel(state.label.level + 1)
        val threshold = MoodRules.thresholdOf(target)
        if (intensity >= threshold) {
            val streak = if (state.escalationCandidate == target) state.escalationStreak + 1 else 1
            if (streak >= MoodRules.ROUNDS_TO_ESCALATE) {
                events += MoodEvent("escalate", state.label, target, intensity, cause)
                return state.copy(
                    label = target,
                    intensity = intensity,
                    cause = cause.ifEmpty { state.cause },
                    setAt = now,
                    tab = tab,
                    escalationCandidate = MoodLabel.CALM,
                    escalationStreak = 0,
                    updatedAt = now,
                )
            }
            // 第一轮达标：只记候选，不升档
            return state.copy(
                intensity = maxOf(state.intensity, intensity),
                cause = cause.ifEmpty { state.cause },
                tab = tab,
                escalationCandidate = target,
                escalationStreak = streak,
                updatedAt = now,
            )
        }
        // 没到门槛：label 不变，清候选
        return state.copy(
            intensity = maxOf(state.intensity, intensity),
            cause = cause.ifEmpty { state.cause },
            tab = tab,
            escalationCandidate = MoodLabel.CALM,
            escalationStreak = 0,
            updatedAt = now,
        )
    }

    /** 规则 3：目标档等于当前档。 */
    private fun applySameLevel(
        state: MoodState,
        targetLevel: Int,
        intensity: Int,
        cause: String,
        tab: Boolean,
        now: Long,
        events: MutableList<MoodEvent>,
    ): MoodState {
        // 若当前是 MENDING（level 1）且 targetLevel == 1 → labelForLevel(1) = ANNOYED
        val target = labelForLevel(targetLevel)
        val changed = target != state.label
        if (changed) {
            events += MoodEvent("enter", state.label, target, intensity, cause)
        }
        return state.copy(
            label = target,
            intensity = intensity,
            cause = cause.ifEmpty { state.cause },
            setAt = if (changed || intensity != state.intensity) now else state.setAt,
            tab = tab,
            escalationCandidate = MoodLabel.CALM,
            escalationStreak = 0,
            updatedAt = now,
        )
    }

    /** 规则 4：目标档低于当前档。 */
    private fun applyDeescalation(
        state: MoodState,
        intensity: Int,
        cause: String,
        tab: Boolean,
        now: Long,
        events: MutableList<MoodEvent>,
    ): MoodState {
        if (intensity < MoodRules.thresholdOf(state.label)) {
            val to = downFrom(state.label)
            events += MoodEvent("deescalate", state.label, to, intensity, cause)
            return state.copy(
                label = to,
                intensity = intensity,
                cause = cause.ifEmpty { state.cause },
                setAt = now,
                tab = tab,
                escalationCandidate = MoodLabel.CALM,
                escalationStreak = 0,
                updatedAt = now,
            )
        }
        return state.copy(
            intensity = intensity,
            cause = cause.ifEmpty { state.cause },
            tab = tab,
            escalationCandidate = MoodLabel.CALM,
            escalationStreak = 0,
            updatedAt = now,
        )
    }

    /**
     * 修复事件（用户做了对的事）：降强度；若把强度降到门槛以下则降一档；可显式清挂账。
     * `kind` 只用于流水记录（repair / promote 等）。
     */
    fun repair(
        state: MoodState,
        now: Long,
        reduceTo: Int? = null,
        clearTab: Boolean = true,
        kind: String = "repair",
    ): MoodTransition {
        if (state.label == MoodLabel.CALM && !state.tab) return MoodTransition(state)
        val target = (reduceTo ?: (state.intensity / 2)).coerceIn(0, MoodRules.MAX_INTENSITY)
        val threshold = MoodRules.thresholdOf(state.label)
        val to = if (target < threshold) downFrom(state.label) else state.label
        var next = state.copy(
            label = to,
            intensity = target,
            setAt = now,
            tab = if (clearTab) false else state.tab,
            escalationCandidate = MoodLabel.CALM,
            escalationStreak = 0,
            updatedAt = now,
        )
        val events = mutableListOf(
            MoodEvent(kind, state.label, to, target, state.cause),
        )
        if (clearTab && state.tab) {
            events += MoodEvent("tab_clear", to, to, target, state.cause)
        }
        // 降回 CALM / MENDING 时挂账自动清除（即使 clearTab=false）
        if ((to == MoodLabel.CALM || to == MoodLabel.MENDING) && next.tab) {
            next = next.copy(tab = false)
            events += MoodEvent("tab_clear", to, to, target, state.cause)
        }
        return MoodTransition(next, events)
    }
}
