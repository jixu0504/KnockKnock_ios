package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorSignal
import com.rhodes.privatechat.shared.domain.persona.behavior.ChatStateDynamics
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.SemanticLayerStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/**
 * M2-E · 真实聊天链路 ↔ Persona Runtime 的桥接端口与默认实现。
 *
 * 职责分离：
 * - [PersonaBehaviorHooks]：ChatEngine / GroupChatEngine 在「用户消息持久化成功后」「AI 回复持久化成功后」调用；
 *   内部只做 Coordinator.decide(pre/post) 与结果汇总，不修改消息、不抛异常影响聊天。
 * - [PersonaPromptContextProvider] / [GroupPersonaPromptContextProvider]：Prompt 组装器（仅 V2 分支）调用，
 *   只返回结构化 [PersonaContext]（由 Builder 读取已持久化数据），Renderer 负责文本化；Legacy 分支不调用。
 * - [PersonaSignalProvider]：可选语义信号端口（默认 NONE：不接真实 LLM；未来由语义层适配器提供受约束信号）。
 */

/** 一次 pre / post 生命周期事件（由引擎在持久化确认点构造）。 */
data class PersonaTurnEvent(
    val characterId: String,
    /** 私聊 = chat session id；群聊 = 群 ID。 */
    val sessionId: String,
    val turnId: String,
    val phase: String,
    val nowMs: Long,
    /** 已持久化的消息 ID 字符串（pre=用户消息/群触发记录；post=AI 回复消息 ID）；必须是真实持久化值。 */
    val persistedMessageId: String,
    val userText: String = "",
    val assistantText: String = "",
    val surface: String = PersonaContextRequest.SURFACE_PRIVATE,
    val mode: String = "",
    val isAuto: Boolean = false,
    val cause: String = "",
    /** M2-F-05：引擎计算的本轮 pre 可用预算（= min(配置 pre 上限, 剩余整轮预算)）；null 表示未提供（按策略默认上限）。 */
    val preBudgetMs: Long? = null,
)

/** 语义信号端口（可选；默认不产生任何信号，不接真实 LLM）。 */
fun interface PersonaSignalProvider {
    suspend fun signals(event: PersonaTurnEvent): List<BehaviorSignal>

    companion object {
        val NONE: PersonaSignalProvider = PersonaSignalProvider { emptyList() }
    }
}

/**
 * 行为生命周期端口。实现必须遵守：不抛异常（除 CancellationException）、不因失败影响聊天主流程。
 * [PersonaBehaviorHooks.NONE] 表示未接线（零行为变化）。
 */
interface PersonaBehaviorHooks {
    suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome?
    suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome?

    companion object {
        val NONE: PersonaBehaviorHooks = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? = null
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? = null
        }
    }
}

/**
 * 默认行为 hooks：直接调用 M2-D [BehaviorDecisionCoordinator.decide]。
 * - 幂等身份：turnId/phase 来自引擎真实 turnId（private=reply_turns.turnId；group=群 reply turn id / auto:<group>:<token>）；
 *   decisionId 由 Coordinator 生成并持久化；重复调用同一 turn/phase 返回 AlreadyDecided。
 * - 失败隔离：Coordinator 的 DatabaseBusy/DatabaseLocked/DatabaseError/Rejected/InvalidRequest 以 Outcome 返回（不抛）；
 *   本类仍捕获任何 Throwable（非取消）转为 null + 诊断回调，聊天主流程不受影响。
 * - 语义信号：仅 pre 阶段调用 [signalProvider]（post 不重复注入用户信号）；默认 NONE。
 */
class DefaultPersonaBehaviorHooks(
    private val coordinator: BehaviorDecisionCoordinator,
    private val signalProvider: PersonaSignalProvider = PersonaSignalProvider.NONE,
    private val onDiagnostic: (String) -> Unit = {},
    private val preBudgetPolicy: PersonaPreBudgetPolicy = PersonaPreBudgetPolicy(),
) : PersonaBehaviorHooks {

    override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? =
        runPhase(event.copy(phase = DecisionPhase.PRE))

    override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? =
        runPhase(event.copy(phase = DecisionPhase.POST))

    private suspend fun runPhase(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
        if (event.characterId.isBlank() || event.turnId.isBlank() || event.persistedMessageId.isBlank()) {
            onDiagnostic("persona_${event.phase}_skipped:missing_identity")
            return null
        }
        return try {
            var preMark: TimeSource.Monotonic.ValueTimeMark? = null
            var effectivePreBudget = 0L
            var semanticStatus = SemanticLayerStatus.OK
            var signals: List<BehaviorSignal> = emptyList()
            if (event.phase == DecisionPhase.PRE) {
                val configured = preBudgetPolicy.maxPreBudgetMs.coerceAtLeast(0L)
                val engineBudget = event.preBudgetMs
                effectivePreBudget = if (engineBudget == null) configured
                else PersonaPreBudget.effectiveBudget(configured, engineBudget)
                if (effectivePreBudget < preBudgetPolicy.minStartThresholdMs) {
                    onDiagnostic("persona_pre_skipped:budget_exhausted")
                    return BehaviorDecisionCoordinator.Outcome.Skipped("pre_budget_exhausted")
                }
                preMark = TimeSource.Monotonic.markNow()
                val budgetMark = preMark
                val signalBudget = PersonaPreBudget.effectiveSignalBudget(preBudgetPolicy, effectivePreBudget)
                if (signalProvider === PersonaSignalProvider.NONE) {
                    signals = emptyList()
                } else if (signalBudget < 1L) {
                    onDiagnostic("persona_pre_signal_fallback:budget")
                    signals = emptyList()
                    semanticStatus = SemanticLayerStatus.FAILED
                } else {
                    try {
                        val sig = withTimeoutOrNull(signalBudget) { signalProvider.signals(event) }
                        if (sig == null) {
                            onDiagnostic("persona_pre_signal_fallback:timeout")
                            signals = emptyList()
                            semanticStatus = SemanticLayerStatus.FAILED
                        } else {
                            signals = sig
                        }
                    } catch (e: CancellationException) {
                        // 仅当整个 pre 被外部取消时向上传播；withTimeoutOrNull 自身超时已在上面转为 null。
                        throw e
                    } catch (e: Throwable) {
                        onDiagnostic("persona_pre_signal_fallback:${e::class.simpleName ?: "error"}")
                        signals = emptyList()
                        semanticStatus = SemanticLayerStatus.FAILED
                    }
                }
                // 信号阶段后再次检查总预算；耗尽则跳过 pre（不启动 Coordinator 任何表写入/重算）。
                val remainingAfterSignals = effectivePreBudget - budgetMark.elapsedNow().inWholeMilliseconds
                if (remainingAfterSignals <= 0L) {
                    onDiagnostic("persona_pre_skipped:budget_exhausted")
                    return BehaviorDecisionCoordinator.Outcome.Skipped("pre_budget_exhausted")
                }
            } else {
                signals = emptyList()
            }
            val cost = if (event.phase == DecisionPhase.PRE) {
                ChatStateDynamics.preCost(event.userText, event.nowMs)
            } else {
                ChatStateDynamics.postCost(event.userText, event.assistantText, event.nowMs)
            }
            val outcome = coordinator.decide(
                BehaviorDecisionCoordinator.Request(
                    characterId = event.characterId,
                    turnId = event.turnId,
                    phase = event.phase,
                    nowMs = event.nowMs,
                    persistedMessageId = event.persistedMessageId,
                    sessionId = event.sessionId.ifBlank { null },
                    rawSignals = signals,
                    semanticLayerStatus = semanticStatus,
                    cause = (event.cause.ifBlank { if (event.isAuto) "chat_auto" else "chat_${event.surface}" }).take(80),
                    sessionOnly = event.surface == PersonaContextRequest.SURFACE_TEMPORARY_GROUP,
                    remainingBudgetMs = {
                        preMark?.let { effectivePreBudget - it.elapsedNow().inWholeMilliseconds } ?: Long.MAX_VALUE
                    },
                    ambientEnergyDelta = cost.energyDelta,
                    ambientSocialDelta = cost.socialDelta,
                    ambientReason = cost.reason,
                ),
            )
            if (outcome is BehaviorDecisionCoordinator.Outcome.Skipped && outcome.reason == "pre_budget_exhausted") {
                onDiagnostic("persona_pre_skipped:budget_exhausted")
            } else {
                onDiagnostic("persona_${event.phase}_${describeOutcome(outcome)}")
            }
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            onDiagnostic("persona_${event.phase}_failed:${e::class.simpleName ?: "error"}")
            null
        }
    }

    companion object {
        /** 仅输出稳定的结果摘要码（不含 exception message / 私人内容），可安全记录日志。 */
        fun describeOutcome(outcome: BehaviorDecisionCoordinator.Outcome): String = when (outcome) {
            is BehaviorDecisionCoordinator.Outcome.Completed -> "completed:${outcome.overallStatus}"
            is BehaviorDecisionCoordinator.Outcome.PartiallyCompleted -> "partially_completed:${outcome.failures.joinToString(",") { it.scope }}"
            is BehaviorDecisionCoordinator.Outcome.AlreadyDecided -> "already_decided"
            is BehaviorDecisionCoordinator.Outcome.Skipped -> "skipped:${outcome.reason}"
            is BehaviorDecisionCoordinator.Outcome.InvalidRequest -> "invalid:${outcome.code}"
            is BehaviorDecisionCoordinator.Outcome.Rejected -> "rejected:${outcome.reason}"
            is BehaviorDecisionCoordinator.Outcome.DatabaseBusy -> "database_busy"
            is BehaviorDecisionCoordinator.Outcome.DatabaseLocked -> "database_locked"
            is BehaviorDecisionCoordinator.Outcome.DatabaseError -> "database_error"
        }
    }
}

/** 私聊 Prompt 上下文提供者端口（默认 NONE → 不调用 Builder、不新增段）。 */
fun interface PersonaPromptContextProvider {
    suspend fun build(request: PersonaContextRequest): PersonaContext?

    companion object {
        val NONE: PersonaPromptContextProvider = PersonaPromptContextProvider { null }
    }
}

/** 私聊适配器：把私聊会话/轮次映射为 PersonaContextRequest，委托共享 Builder。 */
class PrivatePersonaContextAdapter(
    private val builder: PersonaContextBuilder,
) : PersonaPromptContextProvider {
    override suspend fun build(request: PersonaContextRequest): PersonaContext? = try {
        builder.build(request)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        null
    }
}

/** 群聊 Prompt 上下文请求。 */
data class GroupPersonaPromptRequest(
    val groupId: String,
    val turnId: String,
    val phase: String,
    val nowMs: Long,
    val mode: String,
    val isAuto: Boolean,
    val isTempGroup: Boolean,
    val members: List<GroupPersonaMember>,
    val userText: String,
)

data class GroupPersonaMember(val operatorId: String, val name: String)

data class GroupPersonaPromptResult(
    val contexts: List<PersonaContext>,
    val diagnostics: List<String> = emptyList(),
)

fun interface GroupPersonaPromptContextProvider {
    suspend fun build(request: GroupPersonaPromptRequest): GroupPersonaPromptResult

    companion object {
        val NONE: GroupPersonaPromptContextProvider = GroupPersonaPromptContextProvider { GroupPersonaPromptResult(emptyList()) }
    }
}

/**
 * 群聊适配器：把群成员列表映射为每成员独立的 PersonaContext（characterId=成员 operatorId；sessionId=群 ID；turnId=群 turn）。
 * - 成员按 operatorId 去重并稳定排序；每个成员单独调用共享 Builder，绝不把成员 A 的状态/记忆写给成员 B。
 * - 临时群：本阶段只为 Prompt 提供只读人格上下文（不写状态，见 GroupChatEngine 的 temp group 生命周期限制）。
 * - 单成员构建失败只记录诊断并跳过该成员，不影响其他成员。
 */
class GroupPersonaContextAdapter(
    private val builder: PersonaContextBuilder,
) {
    suspend fun build(request: GroupPersonaPromptRequest): GroupPersonaPromptResult {
        val diagnostics = ArrayList<String>()
        if (request.members.isEmpty()) return GroupPersonaPromptResult(emptyList(), listOf("group_no_members"))
        val ordered = request.members
            .filter { it.operatorId.isNotBlank() }
            .distinctBy { it.operatorId }
            .sortedBy { it.operatorId }
        val contexts = ArrayList<PersonaContext>()
        for (member in ordered) {
            try {
                val ctx = builder.build(
                    PersonaContextRequest(
                        characterId = member.operatorId,
                        sessionId = request.groupId,
                        turnId = request.turnId,
                        phase = request.phase,
                        nowMs = request.nowMs,
                        queryText = request.userText,
                        surface = if (request.isTempGroup) PersonaContextRequest.SURFACE_TEMPORARY_GROUP else PersonaContextRequest.SURFACE_GROUP,
                        mode = request.mode,
                        groupMemberIds = ordered.map { it.operatorId }.toSet(),
                    ),
                )
                contexts += ctx
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                diagnostics += "member_context_failed:${member.operatorId.take(24)}:${e::class.simpleName ?: "error"}"
            }
        }
        return GroupPersonaPromptResult(contexts, diagnostics)
    }

    fun asProvider(): GroupPersonaPromptContextProvider = GroupPersonaPromptContextProvider { req -> build(req) }
}
