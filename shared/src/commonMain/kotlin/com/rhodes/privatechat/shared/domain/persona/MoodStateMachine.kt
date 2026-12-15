package com.rhodes.privatechat.shared.domain.persona

/**
 * 0.7.0 人格系统 v1 · 情绪状态机（§1.3，纯函数，无 I/O）。
 *
 * 三条不可违反的规则：
 *  1. **衰减按真实时间**（半衰期见 [MoodRules.halfLifeHours]），不按对话轮数；
 *  2. **挂账（tab）期间不衰减**——挂在账上的事不会自己消失（不做定时复原）；
 *  3. **升级要连续 2 轮达标**，且单轮最多升一档（防一句重话就崩）。
 *
 * 模型只上报 `【情绪】` delta；是否采纳、升不升档、降不降档全在这里判。
 */
object MoodStateMachine {

    /** 档位对应的「上一档」。 */
    private fun downFrom(label: MoodLabel): MoodLabel = when (label) {
        MoodLabel.BREAKDOWN -> MoodLabel.MENDING
        MoodLabel.COLD -> MoodLabel.MENDING
        MoodLabel.MENDING -> MoodLabel.CALM
        MoodLabel.ARGUING -> MoodLabel.ANNOYED
        MoodLabel.ANNOYED -> MoodLabel.CALM
        MoodLabel.CALM -> MoodLabel.CALM
    }

    /** 当前档「再气一档」是哪一档（强度够高时按它累计）。 */
    private fun nextEscalation(label: MoodLabel): MoodLabel = when (label) {
        MoodLabel.CALM -> MoodLabel.ANNOYED
        MoodLabel.ANNOYED -> MoodLabel.ARGUING
        MoodLabel.ARGUING -> MoodLabel.COLD
        MoodLabel.COLD -> MoodLabel.BREAKDOWN
        MoodLabel.MENDING -> MoodLabel.ARGUING
        MoodLabel.BREAKDOWN -> MoodLabel.BREAKDOWN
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
     * 纯时间衰减：按 `now - setAt` 折算强度，掉到下一档门槛之下就降一档。
     * 挂账期间直接返回原状态（不改 setAt）。
     */
    fun tick(state: MoodState, now: Long): MoodTransition {
        if (state.label == MoodLabel.CALM || state.intensity <= 0) return MoodTransition(state)
        if (state.tab) return MoodTransition(state)
        if (state.setAt <= 0L || now <= state.setAt) return MoodTransition(state)

        val halfLife = MoodRules.halfLifeMs(state.label)
        val elapsed = now - state.setAt
        val factor = pow2(-(elapsed.toDouble() / halfLife.toDouble()))
        val decayed = state.intensity.toDouble() * factor
        val newIntensity = decayed.toInt().coerceAtLeast(0)

        // 是否掉出当前档门槛
        val threshold = MoodRules.thresholdOf(state.label)
        if (newIntensity < threshold || newIntensity <= 0) {
            val to = downFrom(state.label)
            val next = state.copy(
                label = to,
                intensity = clampIntensity(newIntensity),
                escalationCandidate = MoodLabel.CALM,
                escalationStreak = 0,
                updatedAt = now,
            )
            return MoodTransition(
                state = next,
                events = listOf(
                    MoodEvent("decay", state.label, to, newIntensity, state.cause)
                ),
            )
        }
        return MoodTransition(state.copy(intensity = newIntensity, updatedAt = now))
    }

    /**
     * 采纳模型上报的 `【情绪】` delta。
     *
     * @param state 当前状态（调用方应先 [tick]）
     * @param report 模型解析结果；`label == null || intensity <= 0` 视为「情绪回落」
     */
    fun applyReport(state: MoodState, report: MoodReport, now: Long): MoodTransition {
        val events = mutableListOf<MoodEvent>()
        val intensity = clampIntensity(report.intensity)
        val cause = cleanCause(report.cause)

        // 挂账：一旦挂上就保持，直到修复事件清除
        var tab = state.tab
        if (report.tab) {
            if (!tab) events += MoodEvent("tab_set", state.label, state.label, intensity, cause)
            tab = true
        }

        val candidate = report.label

        // ---- 上报为空 / 强度归零：视为情绪回落（逐档降） ----
        if (candidate == null || candidate == MoodLabel.CALM || intensity <= 0) {
            if (state.label == MoodLabel.CALM) {
                return MoodTransition(state.copy(tab = tab, updatedAt = now), events)
            }
            val to = downFrom(state.label)
            val next = state.copy(
                label = to,
                intensity = clampIntensity(intensity),
                cause = cause.ifEmpty { state.cause },
                tab = tab,
                escalationCandidate = MoodLabel.CALM,
                escalationStreak = 0,
                updatedAt = now,
            )
            events += MoodEvent("deescalate", state.label, to, intensity, cause)
            return MoodTransition(next, events)
        }

        // ---- 候选档不高于当前档：可以直接采纳 / 向下 ----
        if (candidate.level <= state.label.level) {
            // 0.7.x：模型常一直写「不悦」但强度已经很高（比如 6、7）。
            // 同档重报且强度已达「下一档门槛」→ 按想升一档累计（仍要连续 2 轮）。
            val nextEsc = nextEscalation(state.label)
            if (nextEsc != state.label && intensity >= MoodRules.thresholdOf(nextEsc)) {
                val streak = if (state.escalationCandidate == nextEsc) state.escalationStreak + 1 else 1
                if (streak >= MoodRules.ROUNDS_TO_ESCALATE) {
                    val next = state.copy(
                        label = nextEsc,
                        intensity = intensity,
                        cause = cause.ifEmpty { state.cause },
                        setAt = now,
                        tab = tab,
                        escalationCandidate = MoodLabel.CALM,
                        escalationStreak = 0,
                        updatedAt = now,
                    )
                    events += MoodEvent("escalate", state.label, nextEsc, intensity, cause)
                    return MoodTransition(next, events)
                }
                val next = state.copy(
                    intensity = maxOf(state.intensity, intensity),
                    cause = cause.ifEmpty { state.cause },
                    setAt = now,
                    tab = tab,
                    escalationCandidate = nextEsc,
                    escalationStreak = streak,
                    updatedAt = now,
                )
                return MoodTransition(next, events)
            }

            // 同档两义（ARGUING / MENDING 同为 2 级）：只在「确实是那一个」时换标签
            val target = if (candidate.level == state.label.level) candidate else candidate
            val labelChanged = target != state.label
            val next = state.copy(
                label = target,
                intensity = intensity,
                cause = cause.ifEmpty { state.cause },
                setAt = if (labelChanged || intensity != state.intensity) now else state.setAt,
                tab = tab,
                escalationCandidate = MoodLabel.CALM,
                escalationStreak = 0,
                updatedAt = now,
            )
            if (labelChanged) {
                events += MoodEvent(
                    if (target.level < state.label.level) "deescalate" else "enter",
                    state.label, target, intensity, cause,
                )
            }
            return MoodTransition(next, events)
        }

        // ---- 候选档高于当前档：限一档 + 连续两轮达标 ----
        var target = candidate
        if (candidate.level > state.label.level + 1) {
            target = labelForLevel(state.label.level + 1)
        }
        val threshold = MoodRules.thresholdOf(target)
        // 候选档自身的门槛也要够——否则「报了 COLD 但只有 5 分」会被降级成 annoyed 门槛而误升
        val candidateThreshold = MoodRules.thresholdOf(candidate)
        if (intensity >= threshold && intensity >= candidateThreshold) {
            val streak = if (state.escalationCandidate == target) state.escalationStreak + 1 else 1
            if (streak >= MoodRules.ROUNDS_TO_ESCALATE) {
                val next = state.copy(
                    label = target,
                    intensity = intensity,
                    cause = cause.ifEmpty { state.cause },
                    setAt = now,
                    tab = tab,
                    escalationCandidate = MoodLabel.CALM,
                    escalationStreak = 0,
                    updatedAt = now,
                )
                events += MoodEvent("escalate", state.label, target, intensity, cause)
                return MoodTransition(next, events)
            }
            // 第一轮达标：先记下候选，不升档
            val next = state.copy(
                intensity = maxOf(state.intensity, intensity),
                cause = cause.ifEmpty { state.cause },
                setAt = now,
                tab = tab,
                escalationCandidate = target,
                escalationStreak = streak,
                updatedAt = now,
            )
            return MoodTransition(next, events)
        }

        // 没到门槛：不升档，记一下强度和候选清零
        val next = state.copy(
            intensity = maxOf(state.intensity, intensity),
            cause = cause.ifEmpty { state.cause },
            setAt = if (intensity != state.intensity) now else state.setAt,
            tab = tab,
            escalationCandidate = MoodLabel.CALM,
            escalationStreak = 0,
            updatedAt = now,
        )
        return MoodTransition(next, events)
    }

    /**
     * 修复事件（用户做了对的事）：降强度；若把强度降到门槛以下则降一档；清挂账。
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
        val next = state.copy(
            label = to,
            intensity = target,
            setAt = now,
            tab = if (clearTab) false else state.tab,
            escalationCandidate = MoodLabel.CALM,
            escalationStreak = 0,
            updatedAt = now,
        )
        val events = mutableListOf(
            MoodEvent(kind, state.label, to, target, state.cause)
        )
        if (clearTab && state.tab) events += MoodEvent("tab_clear", to, to, target, state.cause)
        return MoodTransition(next, events)
    }
}

/** 2^x（Kotlin common 没有 pow，自己写一个够用的）。 */
private fun pow2(x: Double): Double {
    // exp(x * ln2)
    var e = 1.0
    var term = 1.0
    val k = x * 0.6931471805599453
    var n = 1
    while (n <= 30) {
        term *= k / n
        e += term
        n++
    }
    return e
}
