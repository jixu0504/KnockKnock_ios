package com.rhodes.privatechat.shared.domain.persona

/**
 * 0.7.1 人格系统 · 情绪状态模型（计划书 §3.2）。
 *
 * 六态枚举、强度阈值、衰减半衰期、升级门槛都集中在这里，方便调参。
 * wire 字段与 SQL / 提示词协议里的字符串一一对应。
 *
 * level 用于升级台阶：CALM=0 / ANNOYED=1 / ARGUING=2 / COLD=3 / BREAKDOWN=4；
 * MENDING 的 level 按 1（“已经降下来的一档”）。
 */
enum class MoodLabel(val wire: String, val level: Int) {
    CALM("calm", 0),
    ANNOYED("annoyed", 1),
    ARGUING("arguing", 2),
    COLD("cold", 3),
    BREAKDOWN("breakdown", 4),
    MENDING("mending", 1);

    companion object {
        fun fromWire(value: String?): MoodLabel? =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() }
    }
}

/** 角色当前情绪状态（operator_state 一行）。 */
data class MoodState(
    val operatorId: String,
    val label: MoodLabel = MoodLabel.CALM,
    val intensity: Int = 0,
    val cause: String = "",
    val setAt: Long = 0L,
    val tab: Boolean = false,
    val escalationCandidate: MoodLabel = MoodLabel.CALM,
    val escalationStreak: Int = 0,
    val updatedAt: Long = 0L,
)

/** 模型每轮只上报这三样；不再上报六态名称。 */
data class MoodReport(
    val intensity: Int,
    val cause: String = "",
    val tab: Boolean = false,
)

/** 状态机一次迁移产生的事件（只写状态与原因，不写正文）。 */
data class MoodEvent(
    val kind: String,
    val fromLabel: MoodLabel,
    val toLabel: MoodLabel,
    val intensity: Int,
    val cause: String,
)

data class MoodTransition(
    val state: MoodState,
    val events: List<MoodEvent> = emptyList(),
)

/** 性格观察（P1 先定义，供 P3 使用）。 */
data class TraitNote(
    val kind: String,
    val situation: String,
    val behavior: String,
    val evidence: String = "",
    val seenCount: Int = 1,
    val lastSeenAt: Long = 0L,
)

/** 阈值与半衰期（可调参；改动只影响后续判定，不做历史回算）。 */
object MoodRules {
    const val MAX_INTENSITY: Int = 9

    /** 升级需要连续达标 2 轮（防一句重话就崩）。 */
    const val ROUNDS_TO_ESCALATE: Int = 2

    /** 各档进入强度门槛（强度 0..9）；MENDING 无阈值。 */
    val threshold: Map<MoodLabel, Int> = mapOf(
        MoodLabel.ANNOYED to 3,
        MoodLabel.ARGUING to 6,
        MoodLabel.COLD to 7,
        MoodLabel.BREAKDOWN to 9,
    )

    /** 各档衰减半衰期（小时）。挂账（tab=true）期间不衰减。 */
    val halfLifeHours: Map<MoodLabel, Double> = mapOf(
        MoodLabel.ANNOYED to 6.0,
        MoodLabel.ARGUING to 12.0,
        MoodLabel.MENDING to 4.0,
        MoodLabel.COLD to 24.0,
        MoodLabel.BREAKDOWN to 48.0,
    )

    fun thresholdOf(label: MoodLabel): Int = threshold[label] ?: 0

    fun halfLifeMs(label: MoodLabel): Long =
        ((halfLifeHours[label] ?: 6.0) * 3_600_000.0).toLong()

    /** 该档是否可作「情绪落点」（CALM 不算情绪）。 */
    fun isMood(label: MoodLabel): Boolean = label != MoodLabel.CALM
}
