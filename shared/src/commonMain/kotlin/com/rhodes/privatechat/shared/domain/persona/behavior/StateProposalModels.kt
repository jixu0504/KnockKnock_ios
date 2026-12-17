package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.state.Facets
import com.rhodes.privatechat.shared.domain.persona.state.StateScope
import kotlinx.serialization.Serializable

/**
 * M2-D · StateProposal（状态变化建议）数据模型。
 *
 * 设计依据：docs/敲敲-M2-D-Design-01-Behavior-Engine行为引擎设计.md §4（StateProposal / 冲突解决）。
 *
 * 语义：
 * - Proposal 是「建议」，不是已发生的状态变化；必须经过 StateUpdater 校验并由 State Repository 持久化后才生效。
 * - [ProposalModes.NONE] 明确表示「未提出变化」，**不等同于** [ProposalModes.ABSOLUTE] 0 或 DELTA 0。
 * - 数值 facet（energy / social_battery / tension）：DELTA（增量）或 ABSOLUTE（设置目标值）。
 * - 情绪 facet（emotion / temp_emotion）：ABSOLUTE 为「提高到目标值」的 max(old, target) 语义（设计 §19.2 行为层合并口径）；
 *   DELTA 为增减量（允许表达下降/抵消）。
 * - 范围与步长限制复用 M2-B 常量（[com.rhodes.privatechat.shared.domain.persona.state.CharacterStateDecay.MAX_STEP_DELTA] 等），
 *   不维护第二套取值范围。
 */

object ProposalFacets {
    val GLOBAL: List<String> = listOf(Facets.EMOTION, Facets.ENERGY, Facets.SOCIAL_BATTERY)
    val SESSION: List<String> = listOf(Facets.TENSION, Facets.TEMP_EMOTION)
    val ALL: Set<String> = (GLOBAL + SESSION).toSet()

    fun scopeOf(facet: String): String? = when (facet) {
        Facets.EMOTION, Facets.ENERGY, Facets.SOCIAL_BATTERY -> StateScope.GLOBAL
        Facets.TENSION, Facets.TEMP_EMOTION -> StateScope.SESSION
        else -> null
    }

    fun isEmotionFacet(facet: String): Boolean = facet == Facets.EMOTION || facet == Facets.TEMP_EMOTION
}

object ProposalModes {
    const val DELTA = "delta"
    const val ABSOLUTE = "absolute"
    const val NONE = "none"
    val ALL: Set<String> = setOf(DELTA, ABSOLUTE, NONE)
}

/** 校验/合并过程中的错误码（稳定字符串，可进日志与 decision 审计 JSON）。 */
object ProposalErrorCodes {
    const val INVALID_MODE = "invalid_mode"
    const val UNKNOWN_FACET = "unknown_facet"
    const val FACET_TYPE_MISMATCH = "facet_type_mismatch"
    const val MISSING_VALUE = "missing_value"
    const val UNEXPECTED_VALUE = "unexpected_value"
    const val VALUE_NOT_FINITE = "value_not_finite"
    const val TARGET_OUT_OF_RANGE = "target_out_of_range"
    const val UNKNOWN_PHASE = "unknown_phase"
    const val PHASE_MISMATCH = "phase_mismatch"
    const val CONFIDENCE_OUT_OF_RANGE = "confidence_out_of_range"
    const val BLANK_RULE_ID = "blank_rule_id"
    const val SESSION_SCOPE_UNAVAILABLE = "session_scope_unavailable"
    const val SAME_TIER_ABS_DELTA_CONFLICT = "same_tier_absolute_delta_conflict"
    const val EQUAL_PRIORITY_TARGET_CONFLICT = "equal_priority_target_conflict"
    const val DELTA_CLAMPED = "delta_clamped"
    const val EMOTION_STEP_CLAMPED = "emotion_step_clamped"
    const val DRY_RUN_INVALID = "dry_run_invalid"
}

@Serializable
data class StateProposal(
    /** Facets.* 白名单：emotion / energy / social_battery / tension / temp_emotion。 */
    val facet: String,
    /** ProposalModes.*：none / delta / absolute。 */
    val mode: String = ProposalModes.NONE,
    val delta: Double? = null,
    val absolute: Double? = null,
    /** 仅 emotion / temp_emotion 使用（情绪类型，如 joy / anger）；数值 facet 必须为空串。 */
    val emotionType: String = "",
    /** pre / post（必须与所属决策阶段一致）。 */
    val phase: String = DecisionPhase.PRE,
    val confidence: Double = 0.0,
    val reason: String = "",
    val ruleId: String = "",
    val ruleVersion: Int = 0,
    val priority: Int = 0,
) {
    val isNoOp: Boolean get() = mode == ProposalModes.NONE

    /** 结构合法性（不检查数值范围；范围由 StateUpdater 校验）。返回 null=合法，否则错误码。 */
    fun shapeError(): String? {
        if (mode !in ProposalModes.ALL) return ProposalErrorCodes.INVALID_MODE
        if (facet !in ProposalFacets.ALL) return ProposalErrorCodes.UNKNOWN_FACET
        if (phase !in DecisionPhase.ALL) return ProposalErrorCodes.UNKNOWN_PHASE
        if (ruleId.isBlank()) return ProposalErrorCodes.BLANK_RULE_ID
        if (confidence.isNaN() || confidence < 0.0 || confidence > 1.0) return ProposalErrorCodes.CONFIDENCE_OUT_OF_RANGE
        val emotionFacet = ProposalFacets.isEmotionFacet(facet)
        if (emotionFacet && emotionType.isBlank()) return ProposalErrorCodes.FACET_TYPE_MISMATCH
        if (!emotionFacet && emotionType.isNotBlank()) return ProposalErrorCodes.FACET_TYPE_MISMATCH
        return when (mode) {
            ProposalModes.NONE -> if (delta != null || absolute != null) ProposalErrorCodes.UNEXPECTED_VALUE else null
            ProposalModes.DELTA -> when {
                delta == null -> ProposalErrorCodes.MISSING_VALUE
                absolute != null -> ProposalErrorCodes.UNEXPECTED_VALUE
                else -> null
            }
            ProposalModes.ABSOLUTE -> when {
                absolute == null -> ProposalErrorCodes.MISSING_VALUE
                delta != null -> ProposalErrorCodes.UNEXPECTED_VALUE
                else -> null
            }
            else -> ProposalErrorCodes.INVALID_MODE
        }
    }
}

/** 校验后被接受的单条变化（facet/情绪类型级）。 */
data class AcceptedProposal(
    val facet: String,
    val emotionType: String,
    val from: Double,
    val to: Double,
    val appliedDelta: Double,
    val ruleId: String,
    val mode: String,
)

/** 被裁剪（超步长/越界 clamp）的提案；仍被应用，但记录实际与请求的差异。 */
data class TrimmedProposal(
    val proposal: StateProposal,
    val code: String,
    val detail: String,
    val requestedDelta: Double,
    val appliedDelta: Double,
)

/** 被拒绝的提案（不进入任何请求）。 */
data class RejectedProposal(
    val proposal: StateProposal,
    val code: String,
    val detail: String,
)

/** 冲突（同优先级相反建议 / 同层 absolute 与 delta 冲突等）；冲突的 facet 整体不应用。 */
data class ProposalConflict(
    val facet: String,
    val emotionType: String,
    val code: String,
    val detail: String,
    val ruleIds: List<String>,
)

/** 可序列化校验摘要（写入 behavior_decisions.validation_json；不存完整提案列表）。 */
@Serializable
data class DecisionValidationSummary(
    val totalProposals: Int = 0,
    val acceptedCount: Int = 0,
    val trimmedCount: Int = 0,
    val rejectedCount: Int = 0,
    val conflictCount: Int = 0,
    val overriddenCount: Int = 0,
    val globalRequestCount: Int = 0,
    val sessionRequestCount: Int = 0,
    val dryRunOk: Boolean = true,
    val dryRunError: String = "",
    val statusHint: String = "",
    val notes: List<String> = emptyList(),
)

/** StateUpdater 输出：分离后的 Global / Session 请求 + 审计信息。 */
data class UpdaterOutcome(
    val globalRequests: List<com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest>,
    val sessionRequests: List<com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest>,
    val accepted: List<AcceptedProposal>,
    val trimmed: List<TrimmedProposal>,
    val rejected: List<RejectedProposal>,
    val conflicts: List<ProposalConflict>,
    val overridden: List<StateProposal>,
    val dryRunOk: Boolean,
    val dryRunError: String,
    val effectiveProposalCount: Int,
    val statusHint: String,
) {
    fun summary(): DecisionValidationSummary = DecisionValidationSummary(
        totalProposals = effectiveProposalCount,
        acceptedCount = accepted.size,
        trimmedCount = trimmed.size,
        rejectedCount = rejected.size,
        conflictCount = conflicts.size,
        overriddenCount = overridden.size,
        globalRequestCount = globalRequests.size,
        sessionRequestCount = sessionRequests.size,
        dryRunOk = dryRunOk,
        dryRunError = dryRunError,
        statusHint = statusHint,
        notes = (trimmed.map { "trimmed:${it.code}" } + rejected.map { "rejected:${it.code}" } + conflicts.map { "conflict:${it.code}" }).distinct(),
    )
}

/** Updater 状态提示（用于映射到 decision.status）。 */
object UpdaterStatusHint {
    const val NO_OP = "no_op"
    const val APPLIED = "applied"
    const val PARTIALLY_APPLIED = "partially_applied"
    const val REJECTED = "rejected"
    val ALL: Set<String> = setOf(NO_OP, APPLIED, PARTIALLY_APPLIED, REJECTED)
}
