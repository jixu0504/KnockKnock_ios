package com.rhodes.privatechat.shared.domain.persona.behavior

import kotlinx.serialization.Serializable

/**
 * M2-D · BehaviorDecision 模型：行为决策内容、白名单、一致性约束、状态流转与持久化记录。
 *
 * 设计依据：docs/敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md §7（Behavior Engine）、§6.1（behavior_decisions）；
 * docs/敲敲-M2-D-Design-01-Behavior-Engine行为引擎设计.md §3–§6。
 */

object DecisionPhase {
    const val PRE = "pre"
    const val POST = "post"
    val ALL: Set<String> = setOf(PRE, POST)
}

object DecisionScope {
    const val GLOBAL = "global"
    const val SESSION = "session"
    val ALL: Set<String> = setOf(GLOBAL, SESSION)
}

object DecisionOrigin {
    /** 纯规则层。 */
    const val RULE = "rule"
    /** 规则 + 通过门限校验并实际参与了的 LLM 语义信号。 */
    const val HYBRID = "hybrid"
    /** 保留值（M2-D 不产生；无真实模型调用）。 */
    const val MODEL = "model"
    val ALL: Set<String> = setOf(RULE, HYBRID, MODEL)
}

/** 语义层（未来 LLM）状态：FAILED/INVALID 时规则层独立兜底，绝不虚构状态变化。 */
object SemanticLayerStatus {
    const val OK = "ok"
    const val DISABLED = "disabled"
    const val FAILED = "failed"
    const val INVALID = "invalid"
    val ALL: Set<String> = setOf(OK, DISABLED, FAILED, INVALID)
}

/** behavior_decisions.status（设计 §7.3）。 */
object DecisionStatus {
    const val PROPOSED = "proposed"
    const val APPLIED = "applied"
    const val PARTIALLY_APPLIED = "partially_applied"
    const val REJECTED = "rejected"
    const val FALLBACK = "fallback"
    val ALL: Set<String> = setOf(PROPOSED, APPLIED, PARTIALLY_APPLIED, REJECTED, FALLBACK)
}

/**
 * 决策状态流转（设计 §7.3 + M2-D 裁决 D-4）：
 * - proposed 是唯一非终态，只允许迁移到 applied / partially_applied / rejected / fallback；
 * - applied / partially_applied / rejected / fallback 均为终态：终态不允许修改（不可重新打开）；
 * - pre 与 post 为独立决策行（phase 区分），post 不修改 pre 行；需要合并视角时按 turn 查询两行。
 */
object DecisionStatusRules {
    private val allowed: Map<String, Set<String>> = mapOf(
        DecisionStatus.PROPOSED to setOf(
            DecisionStatus.APPLIED, DecisionStatus.PARTIALLY_APPLIED, DecisionStatus.REJECTED, DecisionStatus.FALLBACK,
        ),
        DecisionStatus.APPLIED to emptySet(),
        DecisionStatus.PARTIALLY_APPLIED to emptySet(),
        DecisionStatus.REJECTED to emptySet(),
        DecisionStatus.FALLBACK to emptySet(),
    )

    fun isTerminal(status: String): Boolean = when (status) {
        DecisionStatus.PROPOSED -> false
        DecisionStatus.APPLIED, DecisionStatus.PARTIALLY_APPLIED, DecisionStatus.REJECTED, DecisionStatus.FALLBACK -> true
        else -> false
    }

    fun isValid(status: String): Boolean = status in DecisionStatus.ALL

    fun canTransition(from: String, to: String): Boolean = allowed[from]?.contains(to) == true
}

/** 行为枚举白名单与跨字段一致性约束（设计 §7.4）。 */
object BehaviorWhitelist {
    val INTENTS: Set<String> = setOf("respond", "refuse", "boundary", "share_initiative", "stay_silent")
    val INTERACTION_STYLES: Set<String> = setOf("warm", "playful_defensive", "guarded", "cold", "formal")
    val INITIATIVE: Set<String> = setOf("none", "low", "high")
    val EMOTIONAL_EXPRESSION: Set<String> = setOf("expressive", "restrained", "flat")
    val CONFLICT_STRATEGY: Set<String> = setOf("none", "defend_position", "deescalate", "set_boundary")
    val SOCIAL_BOUNDARY: Set<String> = setOf("open", "cautious", "closed")

    /** 中性兜底决策（respond/warm/low/none/open；设计 §7.5 降级策略）。 */
    val NEUTRAL: BehaviorDecisionContent = BehaviorDecisionContent(
        intent = "respond",
        interactionStyle = "warm",
        initiative = "low",
        emotionalExpression = "restrained",
        conflictStrategy = "none",
        socialBoundary = "open",
    )
}

@Serializable
data class BehaviorDecisionContent(
    val intent: String,
    val interactionStyle: String,
    val initiative: String,
    val emotionalExpression: String,
    val conflictStrategy: String,
    val socialBoundary: String,
) {
    fun with(
        intent: String? = null,
        interactionStyle: String? = null,
        initiative: String? = null,
        emotionalExpression: String? = null,
        conflictStrategy: String? = null,
        socialBoundary: String? = null,
    ): BehaviorDecisionContent = BehaviorDecisionContent(
        intent = intent ?: this.intent,
        interactionStyle = interactionStyle ?: this.interactionStyle,
        initiative = initiative ?: this.initiative,
        emotionalExpression = emotionalExpression ?: this.emotionalExpression,
        conflictStrategy = conflictStrategy ?: this.conflictStrategy,
        socialBoundary = socialBoundary ?: this.socialBoundary,
    )

    fun toNeutral(): BehaviorDecisionContent = BehaviorWhitelist.NEUTRAL
}

/** 规则依据的 partial content（null = 该规则未指定该字段）。 */
data class PartialDecisionContent(
    val intent: String? = null,
    val interactionStyle: String? = null,
    val initiative: String? = null,
    val emotionalExpression: String? = null,
    val conflictStrategy: String? = null,
    val socialBoundary: String? = null,
) {
    val isEmpty: Boolean
        get() = intent == null && interactionStyle == null && initiative == null &&
            emotionalExpression == null && conflictStrategy == null && socialBoundary == null

    fun fields(): Map<String, String?> = linkedMapOf(
        "intent" to intent,
        "interactionStyle" to interactionStyle,
        "initiative" to initiative,
        "emotionalExpression" to emotionalExpression,
        "conflictStrategy" to conflictStrategy,
        "socialBoundary" to socialBoundary,
    )

    fun applyTo(base: BehaviorDecisionContent): BehaviorDecisionContent = base.with(
        intent = intent, interactionStyle = interactionStyle, initiative = initiative,
        emotionalExpression = emotionalExpression, conflictStrategy = conflictStrategy, socialBoundary = socialBoundary,
    )
}

/** 决策一致性校验结果（白名单 + 跨字段约束 + canon 标记）。 */
sealed interface ContentValidation {
    data object Valid : ContentValidation
    data class Invalid(val code: String, val detail: String) : ContentValidation
}

object BehaviorDecisionRules {

    /** 校验白名单与跨字段一致性（设计 §7.4）。 */
    fun validateContent(content: BehaviorDecisionContent, canonConstraints: List<String> = emptyList()): ContentValidation {
        if (content.intent !in BehaviorWhitelist.INTENTS) return ContentValidation.Invalid("intent_not_in_whitelist", content.intent)
        if (content.interactionStyle !in BehaviorWhitelist.INTERACTION_STYLES) return ContentValidation.Invalid("interaction_style_not_in_whitelist", content.interactionStyle)
        if (content.initiative !in BehaviorWhitelist.INITIATIVE) return ContentValidation.Invalid("initiative_not_in_whitelist", content.initiative)
        if (content.emotionalExpression !in BehaviorWhitelist.EMOTIONAL_EXPRESSION) return ContentValidation.Invalid("emotional_expression_not_in_whitelist", content.emotionalExpression)
        if (content.conflictStrategy !in BehaviorWhitelist.CONFLICT_STRATEGY) return ContentValidation.Invalid("conflict_strategy_not_in_whitelist", content.conflictStrategy)
        if (content.socialBoundary !in BehaviorWhitelist.SOCIAL_BOUNDARY) return ContentValidation.Invalid("social_boundary_not_in_whitelist", content.socialBoundary)

        // 一致性 1：intent=stay_silent ⇒ initiative=none
        if (content.intent == "stay_silent" && content.initiative != "none") {
            return ContentValidation.Invalid("stay_silent_requires_initiative_none", "initiative=${content.initiative}")
        }
        // 一致性 2：conflict_strategy=set_boundary ⇒ interaction_style ∈ {guarded, cold, formal}
        if (content.conflictStrategy == "set_boundary" && content.interactionStyle !in setOf("guarded", "cold", "formal")) {
            return ContentValidation.Invalid("set_boundary_forbids_warm_style", "style=${content.interactionStyle}")
        }
        // 一致性 3：intent=refuse ⇒ emotional_expression ∈ {restrained, flat}
        if (content.intent == "refuse" && content.emotionalExpression !in setOf("restrained", "flat")) {
            return ContentValidation.Invalid("refuse_requires_restrained_expression", "expression=${content.emotionalExpression}")
        }
        // canon_constraints 结构化标记：forbid_<field>=<value>（设计 §7.4 canon 约束硬检查；未识别文本忽略）
        for (raw in canonConstraints) {
            val c = raw.trim()
            val m = Regex("^forbid_([a-z_]+)=([a-z_]+)$").find(c) ?: continue
            val field = m.groupValues[1]
            val value = m.groupValues[2]
            val actual = when (field) {
                "intent" -> content.intent
                "interaction_style" -> content.interactionStyle
                "initiative" -> content.initiative
                "emotional_expression" -> content.emotionalExpression
                "conflict_strategy" -> content.conflictStrategy
                "social_boundary" -> content.socialBoundary
                else -> null
            } ?: continue
            if (actual == value) {
                return ContentValidation.Invalid("canon_constraint_violated", "$c (actual=$actual)")
            }
        }
        return ContentValidation.Valid
    }

    /** 解析 canon_constraints 中的 forbid_* 标记（供 engine 提前规避；非法 token 忽略）。 */
    fun canonForbids(canonConstraints: List<String>): Map<String, Set<String>> {
        val out = LinkedHashMap<String, MutableSet<String>>()
        for (raw in canonConstraints) {
            val m = Regex("^forbid_([a-z_]+)=([a-z_]+)$").find(raw.trim()) ?: continue
            out.getOrPut(m.groupValues[1]) { LinkedHashSet() }.add(m.groupValues[2])
        }
        return out
    }
}

@Serializable
data class RuleHit(
    val ruleId: String,
    val ruleVersion: Int,
    val priority: Int,
    val reason: String = "",
    val confidence: Double = 0.0,
)

/** Behavior Engine 输出（未持久化；decisionId/status 等由 Coordinator/Repository 填充）。 */
data class BehaviorDecisionDraft(
    val phase: String,
    val origin: String,
    val content: BehaviorDecisionContent,
    val confidence: Double,
    val ruleHits: List<RuleHit>,
    val proposals: List<StateProposal>,
    /** 模型/语义层失败或一致性回退等诊断（空=正常）。 */
    val fallbackReason: String = "",
)

/** behavior_decisions 一行（持久化记录）。 */
data class BehaviorDecisionRecord(
    val id: Long = 0L,
    val decisionId: String,
    val characterId: String,
    val sessionId: String,
    val turnId: String,
    val phase: String,
    val scope: String,
    val origin: String,
    val status: String,
    val inputRevision: Long,
    val content: BehaviorDecisionContent,
    val confidence: Double?,
    val ruleHits: List<RuleHit>,
    val proposals: List<StateProposal>,
    val validation: DecisionValidationSummary,
    val appliedEventIds: List<String>,
    val failureReason: String,
    val createdAt: Long,
    val updatedAt: Long,
)
