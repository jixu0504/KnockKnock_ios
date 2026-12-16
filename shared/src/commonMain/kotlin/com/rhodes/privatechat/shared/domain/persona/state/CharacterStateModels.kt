package com.rhodes.privatechat.shared.domain.persona.state

import kotlinx.serialization.Serializable

/**
 * M2-B-01 · Character Runtime / State Persistence 基础设施数据模型。
 *
 * 设计依据：docs/敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md §5（状态模型）、§6.1（表结构）、
 * §6.4（事件 delta 与 revision 级回放）、R1.2-02 / R1.3.2（时间异常保护、事务并发）。
 * 本阶段只建立存储/Repository/衰减/回放基础设施，**不接入**任何聊天的生产链路，不含 BehaviorEngine /
 * PersonaContextBuilder / Prompt Segment / LLM 调用。
 */

// ---------------- 情绪条目与状态快照 ----------------

@Serializable
data class EmotionEntry(
    val type: String,
    val intensity: Double,
    val startedAt: Long,
    val cause: String = "",
    val source: String = "",
    val confidence: Double? = null,
)

/** 角色全局动态状态（character_state 一行）。 */
data class CharacterState(
    val characterId: String,
    val schemaVersion: Long = 1L,
    val emotion: List<EmotionEntry> = emptyList(),
    val energy: Double = CharacterStateDefaults.ENERGY_BASELINE,
    val socialBattery: Double = CharacterStateDefaults.INITIAL_SOCIAL_BATTERY,
    val updatedAt: Long = 0L,
    val lastDecayAt: Long = 0L,
    val revision: Long = 0L,
    /** 0=normal，1=protected（时间保护态）。 */
    val timeAnomaly: Int = 0,
    val anomalyAnchorAt: Long = 0L,
    val anomalyDetectedAt: Long = 0L,
    val anomalyDiscardedMs: Long = 0L,
) {
    val isProtected: Boolean get() = timeAnomaly == 1
}

/** 会话级状态（character_session_state 一行：tension / temp_emotion；独立 revision）。 */
data class CharacterSessionState(
    val characterId: String,
    val sessionId: String,
    val tension: Double = CharacterStateDefaults.TENSION_DEFAULT,
    val tempEmotion: List<EmotionEntry> = emptyList(),
    val revision: Long = 0L,
    val updatedAt: Long = 0L,
    val lastDecayAt: Long = 0L,
    val timeAnomaly: Int = 0,
    val anomalyAnchorAt: Long = 0L,
    val anomalyDetectedAt: Long = 0L,
    val anomalyDiscardedMs: Long = 0L,
) {
    val isProtected: Boolean get() = timeAnomaly == 1
}

/** 初始值/基准常量（与设计文档 §5.1/§6.1 一致；不得在此新增设计外参数）。 */
object CharacterStateDefaults {
    const val ENERGY_BASELINE: Double = 0.8
    const val SOCIAL_BATTERY_BASELINE: Double = 0.85
    const val INITIAL_ENERGY: Double = 0.8
    const val INITIAL_SOCIAL_BATTERY: Double = 0.8
    const val TENSION_DEFAULT: Double = 0.0
    const val INITIAL_TIME_ANOMALY: Int = 0
    const val NORMAL: Int = 0
    const val PROTECTED: Int = 1
}

// ---------------- 事件模型 ----------------

/** 作用域（事件/快照）。 */
object StateScope {
    const val GLOBAL = "global"
    const val SESSION = "session"
    val ALL: Set<String> = setOf(GLOBAL, SESSION)
}

/** 事件阶段（两阶段生命周期）。 */
object EventPhase {
    const val PRE = "pre"
    const val POST = "post"
    const val SYSTEM = "system"
    val ALL: Set<String> = setOf(PRE, POST, SYSTEM)
}

object EventSource {
    const val RULE = "rule"
    const val MODEL = "model"
    const val MANUAL = "manual"
    const val SYSTEM = "system"
    val ALL: Set<String> = setOf(RULE, MODEL, MANUAL, SYSTEM)
}

/** 事件 kind 白名单与 facet 白名单（§6.4 A）。 */
object EventKinds {
    const val INIT = "init"
    const val EMOTION_CHANGE = "emotion_change"
    const val ENERGY_CHANGE = "energy_change"
    const val SOCIAL_BATTERY_CHANGE = "social_battery_change"
    const val ENERGY_AND_BATTERY_CHANGE = "energy_and_battery_change"
    const val TENSION_CHANGE = "tension_change"
    const val TEMP_EMOTION_CHANGE = "temp_emotion_change"
    const val RESET = "reset"

    val ALL: Set<String> = setOf(
        INIT, EMOTION_CHANGE, ENERGY_CHANGE, SOCIAL_BATTERY_CHANGE,
        ENERGY_AND_BATTERY_CHANGE, TENSION_CHANGE, TEMP_EMOTION_CHANGE, RESET,
    )

    val GLOBAL_FACETS: List<String> = listOf(Facets.EMOTION, Facets.ENERGY, Facets.SOCIAL_BATTERY)
    val SESSION_FACETS: List<String> = listOf(Facets.TENSION, Facets.TEMP_EMOTION)

    /** kind → 允许的 facet 集合（reset/init 为 scope 全 facet，用特殊标记表示）。 */
    fun facetsOf(kind: String, scope: String): Set<String>? {
        val all = if (scope == StateScope.SESSION) SESSION_FACETS.toSet() else GLOBAL_FACETS.toSet()
        return when (kind) {
            INIT, RESET -> all
            EMOTION_CHANGE -> setOf(Facets.EMOTION).takeIf { scope == StateScope.GLOBAL }
            ENERGY_CHANGE -> setOf(Facets.ENERGY).takeIf { scope == StateScope.GLOBAL }
            SOCIAL_BATTERY_CHANGE -> setOf(Facets.SOCIAL_BATTERY).takeIf { scope == StateScope.GLOBAL }
            ENERGY_AND_BATTERY_CHANGE -> setOf(Facets.ENERGY, Facets.SOCIAL_BATTERY).takeIf { scope == StateScope.GLOBAL }
            TENSION_CHANGE -> setOf(Facets.TENSION).takeIf { scope == StateScope.SESSION }
            TEMP_EMOTION_CHANGE -> setOf(Facets.TEMP_EMOTION).takeIf { scope == StateScope.SESSION }
            else -> null
        }
    }
}

/** facet 键名（事件 before_json/after_json 的 key）。 */
object Facets {
    const val EMOTION = "emotion"
    const val ENERGY = "energy"
    const val SOCIAL_BATTERY = "social_battery"
    const val TENSION = "tension"
    const val TEMP_EMOTION = "temp_emotion"
}

/** character_state_events 行。 */
data class CharacterStateEvent(
    val id: Long,
    val eventId: String,
    val dedupeKey: String?,
    val characterId: String,
    val sessionId: String,
    val scope: String,
    val turnId: String,
    val phase: String,
    val kind: String,
    val source: String,
    val decisionId: String,
    val cause: String,
    val beforeJson: String,
    val afterJson: String,
    val snapshotRev: Long,
    val decaySpanMs: Long,
    val confidence: Double?,
    val createdAt: Long,
)

// ---------------- 变更请求（供 Repository.apply 使用；不含业务决策） ----------------

/** 单个情绪条目的增量变更：intensity' = clamp(old + delta)；同类合并，<0.05 剪除。 */
data class EmotionDelta(
    val type: String,
    val delta: Double,
    val cause: String = "",
    val source: String = "",
    val confidence: Double? = null,
)

/**
 * 一次状态变更请求（delta 语义，不是绝对 after 值——这样冲突重试时可基于最新状态重新应用）。
 * kind 决定允许哪些字段（见 [EventKinds.facetsOf]）。
 */
data class StateChangeRequest(
    val kind: String,
    val emotionDeltas: List<EmotionDelta> = emptyList(),
    val energyDelta: Double? = null,
    val socialBatteryDelta: Double? = null,
    val tensionDelta: Double? = null,
    val tempEmotionDeltas: List<EmotionDelta> = emptyList(),
    val resetToDefaults: Boolean = false,
    val confidence: Double? = null,
    val cause: String = "",
)

// ---------------- 回放相关 ----------------

enum class ReplayErrorCode {
    EMPTY_EVENTS,
    INIT_MISSING,
    INIT_INVALID,
    REVISION_GAP,
    DECAY_SPAN_MISMATCH,
    INVALID_FACETS,
    DUPLICATE_FACET,
    BEFORE_MISMATCH,
    REV_MISMATCH,
    SNAPSHOT_MISMATCH,
    JSON_INVALID,
}

data class ReplayError(
    val code: ReplayErrorCode,
    val detail: String,
    val revision: Long? = null,
    val eventId: String? = null,
    val facet: String? = null,
)

/** 回放结果（T = CharacterState（全局）或 CharacterSessionState（会话））。 */
sealed interface ReplayOutcome<out T> {
    /** 回放成功：baseline = 事件重建的未衰减基线；current = 对 baseline 应用 effective_elapsed 衰减后的当前值。 */
    data class Ok<T>(
        val baseline: T,
        val current: T,
        val lastRevision: Long,
    ) : ReplayOutcome<T>

    data class Failed(val error: ReplayError) : ReplayOutcome<Nothing>
}
