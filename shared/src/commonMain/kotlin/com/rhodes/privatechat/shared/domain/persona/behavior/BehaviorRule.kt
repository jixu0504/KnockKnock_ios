package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.state.CharacterSessionState
import com.rhodes.privatechat.shared.domain.persona.state.CharacterState

/**
 * M2-D · 确定性 BehaviorRule 协议与注册表。
 *
 * 规则必须是纯函数：输入确定 → 输出确定（不读系统时钟、不读全局变量、不做 IO/LLM/DB）。
 * 每条规则由 Registry 强制补齐 ruleId / ruleVersion / priority / phase 元数据，规则自身不能伪造；
 * Registry 还会按 [BehaviorRule.allowedFacets] 过滤规则越权提出的 facet。
 */

/** 用户关系只读快照（来源 operators.userRelation / operators.intimacy；M2-D 只读、不写入）。 */
data class UserRelationshipView(
    val userRelation: String,
    val intimacy: Long,
)

/** 规则输入：全部来自 BehaviorEngineInput 的确定性投影。 */
data class BehaviorRuleInput(
    val characterId: String,
    val sessionId: String?,
    val turnId: String,
    val phase: String,
    val nowMs: Long,
    val definition: CharacterDefinitionProfile?,
    val definitionFallbackReason: String?,
    val relationship: UserRelationshipView?,
    /** 通过门限校验后被接受的语义信号（已过滤低置信度/非法项）。 */
    val acceptedSignals: List<BehaviorSignal>,
    val semanticLayerStatus: String,
    /** 读时衰减后的全局当前状态。 */
    val globalState: CharacterState,
    val globalRevision: Long,
    /** 读时衰减后的会话当前状态（无 session 时为 null）。 */
    val sessionState: CharacterSessionState?,
    val sessionRevision: Long?,
) {
    val sessionAvailable: Boolean get() = !sessionId.isNullOrBlank() && sessionState != null

    fun hasSignal(type: String): Boolean = acceptedSignals.any { it.type == type }

    fun signalConfidence(type: String): Double = acceptedSignals.filter { it.type == type }.maxOfOrNull { it.confidence } ?: 0.0
}

sealed interface RuleEvaluation {
    data object NotMatched : RuleEvaluation
    data class Matched(
        val content: PartialDecisionContent = PartialDecisionContent(),
        val proposals: List<StateProposal> = emptyList(),
        val confidence: Double = 0.0,
        val reason: String = "",
    ) : RuleEvaluation
}

interface BehaviorRule {
    /** 全局唯一规则 ID。 */
    val id: String
    /** 规则版本（语义/优先级变化时递增）。 */
    val version: Int
    /** 优先级：数值越大越优先。 */
    val priority: Int
    /** 是否启用（禁用规则不参与求值）。 */
    val enabled: Boolean get() = true
    /** 规则允许提出的 facet（越权 facet 会被 Registry 过滤）。 */
    val allowedFacets: Set<String> get() = ProposalFacets.ALL

    fun evaluate(input: BehaviorRuleInput): RuleEvaluation
}

/** 规则命中记录（经 Registry 规范化元数据后）。 */
data class RuleMatch(
    val ruleId: String,
    val ruleVersion: Int,
    val priority: Int,
    val confidence: Double,
    val reason: String,
    val content: PartialDecisionContent,
    val proposals: List<StateProposal>,
) {
    fun toHit(): RuleHit = RuleHit(ruleId = ruleId, ruleVersion = ruleVersion, priority = priority, reason = reason, confidence = confidence)
}

class BehaviorRuleRegistry(rules: List<BehaviorRule>) {
    /** 原始注册表（含禁用的），构造时校验 ID 唯一性。 */
    val registered: List<BehaviorRule>

    init {
        val ids = HashSet<String>()
        for (r in rules) {
            if (r.id.isBlank()) throw BehaviorInvariantException("rule id must not be blank")
            if (!ids.add(r.id)) throw BehaviorInvariantException("duplicate rule id: ${r.id}")
            if (r.version < 1) throw BehaviorInvariantException("rule ${r.id} version must be >= 1")
        }
        registered = rules.toList()
    }

    /** 启用的规则，按 (priority 降序, id 升序) 固定排序 → 求值顺序确定。 */
    val enabledRules: List<BehaviorRule> =
        registered.filter { it.enabled }.sortedWith(compareByDescending<BehaviorRule> { it.priority }.thenBy { it.id })

    fun findRule(id: String): BehaviorRule? = registered.firstOrNull { it.id == id }

    fun evaluate(input: BehaviorRuleInput): List<RuleMatch> {
        val out = ArrayList<RuleMatch>()
        for (rule in enabledRules) {
            val ev = rule.evaluate(input)
            if (ev is RuleEvaluation.Matched) {
                val rewritten = ev.proposals
                    .filter { it.facet in rule.allowedFacets }
                    .map {
                        it.copy(
                            ruleId = rule.id,
                            ruleVersion = rule.version,
                            priority = rule.priority,
                            phase = input.phase,
                        )
                    }
                out.add(
                    RuleMatch(
                        ruleId = rule.id,
                        ruleVersion = rule.version,
                        priority = rule.priority,
                        confidence = ev.confidence,
                        reason = ev.reason,
                        content = ev.content,
                        proposals = rewritten,
                    ),
                )
            }
        }
        return out
    }

    companion object {
        /** 默认内置规则表（M2-D 首版）。 */
        fun builtIn(): BehaviorRuleRegistry = BehaviorRuleRegistry(BuiltInBehaviorRules.all())
    }
}

/** 编程/不变量错误（不吞、不重试、原样向上抛出）。 */
class BehaviorInvariantException(message: String) : IllegalStateException(message)
