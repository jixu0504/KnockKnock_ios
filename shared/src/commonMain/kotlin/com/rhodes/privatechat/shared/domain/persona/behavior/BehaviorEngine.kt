package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.state.CharacterSessionState
import com.rhodes.privatechat.shared.domain.persona.state.CharacterState

/**
 * M2-D · BehaviorEngine（纯函数确定性行为决策引擎）。
 *
 * 约束（设计 §7.1 / M2-D 设计 §2、§7）：
 * - 无 UI / 网络 / LLM 调用 / 数据库 / 全局可变状态；时间由输入显式传入（nowMs）。
 * - 输入确定 ⇒ 输出确定（信号经门限过滤后按固定键排序，规则按 (priority desc, id asc) 求值）。
 * - LLM 只提供语义信号；引擎不读任何「模型直接给出的最终状态」字段（模型无法表达），
 *   所有状态变化只能是注册规则产出的 StateProposal，且仍需 StateUpdater + Repository 校验落库。
 * - 行为枚举字段合并：按规则优先级取第一个非空值（同优先级不同值 → 确定性保留排序靠前者并记录 conflict）；
 *   合并后做白名单 + 跨字段一致性 + canon 约束校验，不合法则回退中性决策（NEUTRAL）。
 */

data class BehaviorEngineInput(
    val characterId: String,
    val sessionId: String? = null,
    val turnId: String,
    val phase: String,
    val nowMs: Long,
    val definition: CharacterDefinitionProfile? = null,
    val definitionFallbackReason: String? = null,
    val relationship: UserRelationshipView? = null,
    /** 原始语义信号（含可能非法/低置信度/来自失败语义层的项）；引擎内部走门限过滤。 */
    val rawSignals: List<BehaviorSignal> = emptyList(),
    val semanticLayerStatus: String = SemanticLayerStatus.OK,
    /** 读时衰减后的全局当前状态（不写库）。 */
    val globalState: CharacterState,
    val globalRevision: Long,
    /** 读时衰减后的会话当前状态（sessionId 为空时可为 null）。 */
    val sessionState: CharacterSessionState? = null,
    val sessionRevision: Long? = null,
) {
    val sessionAvailable: Boolean get() = !sessionId.isNullOrBlank() && sessionState != null
}

/** 同优先级规则对同一字段给出不同值时的确定性冲突记录。 */
data class ContentConflict(
    val field: String,
    val chosenRuleId: String,
    val chosenValue: String,
    val otherRuleId: String,
    val otherValue: String,
)

data class BehaviorEngineOutput(
    val draft: BehaviorDecisionDraft,
    val acceptedSignals: List<BehaviorSignal>,
    val rejectedSignals: List<RejectedSignal>,
    val matches: List<RuleMatch>,
    val contentConflicts: List<ContentConflict>,
    val definitionFallbackReason: String?,
    /** 合并后的决策内容是否回退到中性（白名单/一致性/canon 校验失败）。 */
    val contentFellBackToNeutral: Boolean,
)

class BehaviorEngine(private val registry: BehaviorRuleRegistry = BehaviorRuleRegistry.builtIn()) {

    fun decide(input: BehaviorEngineInput): BehaviorEngineOutput {
        if (input.phase !in DecisionPhase.ALL) {
            throw BehaviorInvariantException("engine phase must be pre/post, got ${input.phase}")
        }
        val gate = BehaviorSignalGate.filter(input.rawSignals, input.nowMs, input.semanticLayerStatus)
        val ruleInput = BehaviorRuleInput(
            characterId = input.characterId,
            sessionId = input.sessionId,
            turnId = input.turnId,
            phase = input.phase,
            nowMs = input.nowMs,
            definition = input.definition,
            definitionFallbackReason = input.definitionFallbackReason,
            relationship = input.relationship,
            acceptedSignals = gate.accepted,
            semanticLayerStatus = input.semanticLayerStatus,
            globalState = input.globalState,
            globalRevision = input.globalRevision,
            // 防御：没有有效 sessionId 时，规则不得读取任何 session 状态（Global/Session 严格隔离）
            sessionState = if (input.sessionAvailable) input.sessionState else null,
            sessionRevision = if (input.sessionAvailable) input.sessionRevision else null,
        )
        val matches = registry.evaluate(ruleInput)

        // ---- 行为字段合并：优先级高者先，同优先级冲突保留排序靠前者（确定性） ----
        val chosen = LinkedHashMap<String, Pair<String, RuleMatch>>() // field -> value to owner
        val conflicts = ArrayList<ContentConflict>()
        for (m in matches) {
            for ((field, value) in m.content.fields()) {
                if (value == null) continue
                val prev = chosen[field]
                if (prev == null) {
                    chosen[field] = value to m
                } else {
                    val (prevValue, prevOwner) = prev
                    if (prevValue != value) {
                        if (m.priority == prevOwner.priority && m.ruleId != prevOwner.ruleId) {
                            conflicts.add(
                                ContentConflict(
                                    field = field, chosenRuleId = prevOwner.ruleId, chosenValue = prevValue,
                                    otherRuleId = m.ruleId, otherValue = value,
                                ),
                            )
                        } else if (m.priority > prevOwner.priority) {
                            // 理论上不会发生（matches 已按 priority 降序），保险起见按高优先级覆盖
                            chosen[field] = value to m
                        }
                    }
                }
            }
        }
        var merged = BehaviorWhitelist.NEUTRAL
        merged = merged
            .with(
                intent = chosen["intent"]?.first,
                interactionStyle = chosen["interactionStyle"]?.first,
                initiative = chosen["initiative"]?.first,
                emotionalExpression = chosen["emotionalExpression"]?.first,
                conflictStrategy = chosen["conflictStrategy"]?.first,
                socialBoundary = chosen["socialBoundary"]?.first,
            )

        // ---- 白名单 + 一致性 + canon 约束校验；失败回退中性 ----
        val fallbackReasons = ArrayList<String>()
        var fellBack = false
        val canon = input.definition?.canonConstraints ?: emptyList()
        when (val v = BehaviorDecisionRules.validateContent(merged, canon)) {
            ContentValidation.Valid -> Unit
            is ContentValidation.Invalid -> {
                fellBack = true
                fallbackReasons.add("content_invalid:${v.code}")
                merged = BehaviorWhitelist.NEUTRAL
                val nv = BehaviorDecisionRules.validateContent(merged, canon)
                if (nv is ContentValidation.Invalid) {
                    fallbackReasons.add("neutral_violates_canon:${nv.code}")
                }
            }
        }
        if (input.semanticLayerStatus != SemanticLayerStatus.OK) {
            fallbackReasons.add("semantic_layer_${input.semanticLayerStatus}")
        }
        if (input.definition == null) {
            fallbackReasons.add("definition_legacy_fallback")
        }

        val proposals = matches.flatMap { it.proposals }
        val origin = if (input.semanticLayerStatus == SemanticLayerStatus.OK && gate.accepted.any { it.source == SignalSources.LLM }) {
            DecisionOrigin.HYBRID
        } else {
            DecisionOrigin.RULE
        }
        val confidence = (matches.maxOfOrNull { it.confidence } ?: 0.0).coerceIn(0.0, 1.0)
        val draft = BehaviorDecisionDraft(
            phase = input.phase,
            origin = origin,
            content = merged,
            confidence = confidence,
            ruleHits = matches.map { it.toHit() },
            proposals = proposals,
            fallbackReason = fallbackReasons.joinToString(";"),
        )
        return BehaviorEngineOutput(
            draft = draft,
            acceptedSignals = gate.accepted,
            rejectedSignals = gate.rejected,
            matches = matches,
            contentConflicts = conflicts,
            definitionFallbackReason = input.definitionFallbackReason,
            contentFellBackToNeutral = fellBack,
        )
    }
}
