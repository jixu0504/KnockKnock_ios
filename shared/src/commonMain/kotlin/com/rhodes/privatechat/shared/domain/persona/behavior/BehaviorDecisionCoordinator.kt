package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.definition.ResolvedPersonaSource
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateEvent
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateEventCodec
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.EventSource
import com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest
import com.rhodes.privatechat.shared.domain.persona.state.StateTxSummary

/**
 * M2-D · BehaviorDecisionCoordinator：pre / post 两阶段生命周期、完整重算与跨表原子性。
 *
 * 设计依据：M2 总体设计 §6.2 / §7.3；M2-D 设计 §8/§9；M2-D-Review-01（完整重算与双 Scope 一致性）。
 *
 * 生命周期（调用方必须保证的前置条件，通过 [Request.persistedMessageId] 显式表达）：
 * - pre：仅当用户消息已成功持久化后调用；post：仅当模型回复已成功持久化后调用；
 * - persistedMessageId 为空/空白（消息未落库、模型失败、解析失败）→ [Outcome.Skipped]，**不写任何表**。
 *
 * **完整重算（M2-D-Review-01 核心）**：
 * - 每一轮尝试都：重新读取最新 Global/Session Runtime（readGlobal/readSession）→ 重新执行 BehaviorEngine
 *   （规则基于最新状态重新求值）→ 重新执行 StateUpdater（范围/步长/情绪合并/dry-run 基于最新 base 重算）→
 *   再尝试原子提交。
 * - 提交调用 CharacterStateRepository 时显式传 `maxAttempts = 1`：禁止 Repository 用旧请求内部重试。
 *   状态 CAS 冲突（Conflict）或 SQLite BUSY（DatabaseBusy，含 BUSY_SNAPSHOT）会立即返回给 Coordinator；
 *   若本次尝试尚无任何 scope 提交成功、也无并发复用，则丢弃旧 Draft，进入下一轮完整重算
 *   （最多 [MAX_DECISION_ATTEMPTS] = 2 轮）。
 * - 同一 Logical Decision 的幂等身份在重算间保持不变（decisionId 按 scope 稳定复用：第一个 scope = requestedDecisionId 或首次生成，
 *   其它 scope = 首次生成后复用）；重算不写 proposed、不提前写 rejected 终态、不重复应用成功事件。
 * - decision.input_revision 记录「最终成功（或最终失败）尝试读取到的该 scope snapshot revision」；
 *   实际应用 revision 见事件 snapshot_rev（= 应用前 revision + 1，可通过 applied_event_ids 追踪）。
 * - 语义层/规则输入（原始信号、turnId、phase、nowMs、Definition、关系）在重算间保持一致，只有 Runtime 状态被重新读取。
 *
 * 原子性（裁决 D-3）：
 * - 一个 BehaviorDecision 只对应一个 (scope, state 行)。一次调用若同时产出 global + session 请求，按 scope 拆成
 *   两个独立决策行，各自在自己的 db.transaction 内完成「状态写入 + 事件写入 + 条件插入终态决策」（txFinalizer 钩子）；
 *   任一环节异常 → 该 scope 事务整体回滚。
 * - 幂等：每轮尝试重新查询 (character, session, turn, phase, scope) 既有决策；已成功的 scope 不重复应用（跳过并复用），
 *   并发的唯一键冲突（决策插入钩子 0 行）→ 回滚状态事务 → 复用既有决策 → 若本轮无任何新提交则返回 AlreadyDecided。
 * - **Global / Session 独立提交与部分成功**：
 *   · 同一轮尝试中两个 scope 顺序提交。若某 scope 失败而本轮已有另一 scope 提交成功（或之前已有 applied 决策），
 *     不再整体重算（避免重复应用已成功 scope），失败 scope 记录为 rejected 终态决策（failure_reason 保留根因），
 *     返回 [Outcome.PartiallyCompleted]（不谎称两个 scope 都成功）。
 *   · 单 scope 失败且无成功 scope：CAS Conflict / BUSY 触发重算直到预算耗尽；耗尽后按失败类型返回
 *     Rejected(state_conflict) / DatabaseBusy / DatabaseLocked / DatabaseError，并写入 rejected 终态决策（applied_event_ids=[]）。
 *   · 同一 turn/phase 再次执行：已成功 scope 返回既有决策、不重复应用；已记录 rejected 的 scope 为终态（按 D-4 不可重开），
 *     如需重新驱动该 scope 必须使用新 turnId（M2-E 约束）；若某 scope 尚未写入任何决策行（例如进程在 scope 间中断），
 *     再次执行只补做该 scope，不影响已成功 scope。
 */
class BehaviorDecisionCoordinator(
    private val db: RhodesDatabase,
    private val stateRepository: CharacterStateRepository,
    private val decisionRepository: BehaviorDecisionRepository,
    private val engine: BehaviorEngine = BehaviorEngine(),
    private val resolver: CharacterDefinitionResolver = CharacterDefinitionResolver(db),
    private val decisionIdGenerator: () -> String = { BehaviorDecisionRepository.defaultDecisionId() },
    private val semanticLayerStatusValidator: (String) -> Boolean = { it in SemanticLayerStatus.ALL },
    /** 正式版 V2：是否附加每轮对话的基础精力/社交电量消耗（默认 false，历史/单测行为零变化）。 */
    private val applyChatStateDynamics: Boolean = false,
) {

    data class Request(
        val characterId: String,
        val turnId: String,
        val phase: String,
        val nowMs: Long,
        /** 已持久化的消息 ID（pre=用户消息；post=模型回复）；空或空白 = 未持久化 → Skipped。 */
        val persistedMessageId: String,
        val sessionId: String? = null,
        val rawSignals: List<BehaviorSignal> = emptyList(),
        val semanticLayerStatus: String = SemanticLayerStatus.OK,
        /** 幂等/测试用：显式指定 decisionId（第一个 scope 使用；重算间保持稳定）。 */
        val requestedDecisionId: String? = null,
        val cause: String = "",
        /**
         * M2-F-03：true = 仅 session scope（临时群 session-only）。
         * 要求 sessionId 非空；只评估/应用 tension/temp_emotion 提案到 character_session_state，
         * 不写 character_state（global 快照）、不写 global 决策/事件；global 提案不进入 validation/proposals 记录。
         * 需要完整 global+session 的普通私聊/群聊保持默认 false（零行为变化）。
         */
        val sessionOnly: Boolean = false,
        /** 额外审计 notes（会写入 decision.validation.notes；如 retry_of/retry_attempt）；默认空，不影响既有行为。 */
        val auditNotes: List<String> = emptyList(),
        /**
         * M2-F-05：pre 阶段剩余预算（毫秒）回调；默认无限。
         * 只在安全边界检查（开始状态事务前 / 开始新一轮重算前）；不中断已开始的单 scope 事务，避免半写。
         */
        val remainingBudgetMs: () -> Long = { Long.MAX_VALUE },
        /** 正式版 V2：hooks 根据消息长度/时段/休息语义计算的本轮具体精力/社交电量变化；null 使用固定回退值。 */
        val ambientEnergyDelta: Double? = null,
        val ambientSocialDelta: Double? = null,
        val ambientReason: String = "chat_turn_cost",
    )

    /** 单个 scope 的失败信息（用于 PartiallyCompleted 汇总）。 */
    data class ScopeFailure(
        val scope: String,
        val status: String,
        val failureReason: String,
        val decisionId: String,
    )

    sealed interface Outcome {
        /** 本次调用的所有待办 scope 均成功（含无状态变化的 applied/fallback/rejected-proposals 决策）。 */
        data class Completed(
            val overallStatus: String,
            val decisions: List<BehaviorDecisionRecord>,
            val events: List<CharacterStateEvent>,
            val validation: DecisionValidationSummary,
        ) : Outcome

        /** 部分成功：至少一个 scope 已提交成功且至少一个 scope 失败（失败 scope 已记录 rejected 终态决策）。 */
        data class PartiallyCompleted(
            val overallStatus: String,
            val decisions: List<BehaviorDecisionRecord>,
            val events: List<CharacterStateEvent>,
            val validation: DecisionValidationSummary,
            val failures: List<ScopeFailure>,
        ) : Outcome

        /** 幂等：相同 decisionId 或 (character, session, turn, phase) 已存在决策（含已成功 scope 与并发竞争失败方）。未写状态/事件。 */
        data class AlreadyDecided(val decisions: List<BehaviorDecisionRecord>) : Outcome

        /** 前置条件不满足（消息未持久化 / 模型或解析失败）——不写任何表。 */
        data class Skipped(val reason: String) : Outcome

        data class InvalidRequest(val code: String, val detail: String) : Outcome

        /** 单 scope（或无成功 scope）且重算耗尽于 CAS 冲突：决策 rejected(state_conflict)，状态无部分写入。 */
        data class Rejected(val decisions: List<BehaviorDecisionRecord>, val reason: String) : Outcome

        data class DatabaseBusy(val cause: Throwable, val decisions: List<BehaviorDecisionRecord> = emptyList()) : Outcome
        data class DatabaseLocked(val cause: Throwable, val decisions: List<BehaviorDecisionRecord> = emptyList()) : Outcome
        data class DatabaseError(val cause: Throwable, val decisions: List<BehaviorDecisionRecord> = emptyList()) : Outcome
    }

    private data class ScopePlan(
        val scope: String,
        val requests: List<StateChangeRequest>,
        val inputRevision: Long,
    )

    private data class ScopeSuccess(
        val record: BehaviorDecisionRecord,
        val events: List<CharacterStateEvent>,
    )

    private data class ScopeFailurePending(
        val scope: String,
        val retryable: Boolean,
        val reason: String,
        val cause: Throwable?,
        val baseRecord: BehaviorDecisionRecord,
    )

    fun decide(request: Request): Outcome {
        // ---- 1) 请求合法性 ----
        if (request.characterId.isBlank()) return Outcome.InvalidRequest("INVALID_CHARACTER", "characterId is blank")
        if (request.turnId.isBlank()) return Outcome.InvalidRequest("INVALID_TURN", "turnId is blank")
        if (request.phase !in DecisionPhase.ALL) return Outcome.InvalidRequest("INVALID_PHASE", "phase=${request.phase}")
        if (!semanticLayerStatusValidator(request.semanticLayerStatus)) {
            return Outcome.InvalidRequest("INVALID_SEMANTIC_LAYER_STATUS", request.semanticLayerStatus)
        }

        // ---- 2) 生命周期前置条件：消息必须已持久化（pre=用户消息；post=模型回复）----
        if (request.persistedMessageId.isBlank()) {
            return Outcome.Skipped(
                if (request.phase == DecisionPhase.PRE) "user_message_not_persisted" else "reply_not_persisted",
            )
        }

        val sessionId = request.sessionId?.takeIf { it.isNotBlank() } ?: ""
        if (request.sessionOnly && sessionId.isBlank()) {
            return Outcome.InvalidRequest("SESSION_REQUIRED_FOR_SESSION_ONLY", "sessionOnly request requires sessionId")
        }
        val semanticLayerFailed = request.semanticLayerStatus == SemanticLayerStatus.FAILED ||
            request.semanticLayerStatus == SemanticLayerStatus.INVALID

        // ---- 3) 静态输入（Definition / 关系）在一次 decide 调用内不随 Runtime 变化，可在重算间复用 ----
        val profile: CharacterDefinitionProfile?
        val definitionFallbackReason: String?
        when (val resolved = resolver.resolve(request.characterId)) {
            is ResolvedPersonaSource.Structured -> {
                profile = resolved.profile
                definitionFallbackReason = null
            }
            is ResolvedPersonaSource.LegacyFallback -> {
                profile = null
                definitionFallbackReason = resolved.reason
            }
        }
        val relationship: UserRelationshipView? = db.operatorsQueries.getOperator(request.characterId).executeAsOneOrNull()?.let {
            UserRelationshipView(userRelation = it.userRelation, intimacy = it.intimacy)
        }

        // 同一 Logical Decision 的幂等身份：每个 scope 的 decisionId 在重算间保持稳定
        val scopeDecisionIds = LinkedHashMap<String, String>()
        fun decisionIdFor(scope: String): String = scopeDecisionIds.getOrPut(scope) {
            if (scopeDecisionIds.isEmpty() && request.requestedDecisionId != null) request.requestedDecisionId
            else decisionIdGenerator()
        }

        var attempt = 0
        while (attempt < MAX_DECISION_ATTEMPTS) {
            attempt++
            // ---- 4) 每轮尝试重新读取最新 Runtime（Global / Session）----
            val globalView = stateRepository.readGlobal(request.characterId, request.nowMs)
            val sessionView = if (sessionId.isNotBlank()) stateRepository.readSession(request.characterId, sessionId, request.nowMs) else null

            // ---- 5) 重新执行 BehaviorEngine（基于最新状态）----
            val engineInput = BehaviorEngineInput(
                characterId = request.characterId,
                sessionId = sessionId.ifBlank { null },
                turnId = request.turnId,
                phase = request.phase,
                nowMs = request.nowMs,
                definition = profile,
                definitionFallbackReason = definitionFallbackReason,
                relationship = relationship,
                rawSignals = request.rawSignals,
                semanticLayerStatus = request.semanticLayerStatus,
                globalState = globalView.decayed,
                globalRevision = globalView.snapshot.revision,
                sessionState = sessionView?.decayed,
                sessionRevision = sessionView?.snapshot?.revision,
            )
            val engineOutput = engine.decide(engineInput)
            val draft = engineOutput.draft

            // M2-F-03：session-only 模式下仅保留 session scope 提案；global 提案不评估/不记录/不应用。
            val baseProposals = if (request.sessionOnly) {
                draft.proposals.filter { ProposalFacets.scopeOf(it.facet) == com.rhodes.privatechat.shared.domain.persona.state.StateScope.SESSION }
            } else draft.proposals
            // 正式版 V2：附加每轮聊天基础消耗（仅在非 session-only/global 状态路径；Legacy 不受影响）。
            val effectiveProposals = if (applyChatStateDynamics && !request.sessionOnly) {
                val dynamic = if (request.ambientEnergyDelta != null || request.ambientSocialDelta != null) {
                    ChatStateDynamics.proposals(
                        request.phase, request.ambientEnergyDelta, request.ambientSocialDelta, request.ambientReason,
                    )
                } else ChatStateDynamics.baselineProposals(request.phase)
                baseProposals + dynamic
            } else baseProposals

            // ---- 6) 重新执行 StateUpdater（基于最新 base 重新校验/合并/换算 delta/dry-run）----
            val updaterOutcome = StateUpdater.validate(
                proposals = effectiveProposals,
                phase = request.phase,
                globalBase = CharacterStateEventCodec.facetsOfGlobal(globalView.decayed),
                sessionBase = sessionView?.let { CharacterStateEventCodec.facetsOfSession(it.decayed) },
                sessionAvailable = sessionView != null,
                nowMs = request.nowMs,
            )
            val rawSummary = updaterOutcome.summary()
            val extraNotes = buildList {
                if (request.sessionOnly) add("session_only")
                addAll(request.auditNotes)
            }
            val summary = if (extraNotes.isNotEmpty()) rawSummary.copy(notes = (rawSummary.notes + extraNotes).distinct()) else rawSummary
            val partialOverall = updaterOutcome.rejected.isNotEmpty() || updaterOutcome.conflicts.isNotEmpty()

            // ---- 7) 每轮重新查询既有决策（已成功/已终态 scope 不重复应用；并发窗口内出现的决策在此被发现）----
            val existingGlobal = if (request.sessionOnly) null else decisionRepository.getByTurnPhaseScope(
                request.characterId, sessionId, request.turnId, request.phase, DecisionScope.GLOBAL,
            )
            val existingSession = if (sessionId.isNotBlank()) {
                decisionRepository.getByTurnPhaseScope(request.characterId, sessionId, request.turnId, request.phase, DecisionScope.SESSION)
            } else {
                null
            }
            val existingAll = listOfNotNull(existingGlobal, existingSession)

            val plans = ArrayList<ScopePlan>()
            if (!request.sessionOnly && updaterOutcome.globalRequests.isNotEmpty()) {
                plans.add(ScopePlan(DecisionScope.GLOBAL, updaterOutcome.globalRequests, globalView.snapshot.revision))
            }
            if (updaterOutcome.sessionRequests.isNotEmpty()) {
                plans.add(ScopePlan(DecisionScope.SESSION, updaterOutcome.sessionRequests, sessionView!!.snapshot.revision))
            }

            // ---- 8) 无任何状态请求：不写状态/事件；决策行记录 applied / fallback / rejected ----
            if (plans.isEmpty()) {
                if (existingAll.isNotEmpty()) return Outcome.AlreadyDecided(existingAll)
                val status = when {
                    updaterOutcome.statusHint == UpdaterStatusHint.REJECTED -> DecisionStatus.REJECTED
                    semanticLayerFailed -> DecisionStatus.FALLBACK
                    else -> DecisionStatus.APPLIED
                }
                val decisionId = request.requestedDecisionId ?: decisionIdGenerator()
                val noStateScope = if (request.sessionOnly) DecisionScope.SESSION else DecisionScope.GLOBAL
                val noStateRevision = if (request.sessionOnly) {
                    sessionView?.snapshot?.revision ?: 0L
                } else {
                    globalView.snapshot.revision
                }
                val record = template(
                    decisionId = decisionId, request = request, sessionId = sessionId, scope = noStateScope,
                    origin = draft.origin, content = draft.content, confidence = draft.confidence,
                    ruleHits = draft.ruleHits, proposals = effectiveProposals, validation = summary,
                    inputRevision = noStateRevision, fallbackReason = draft.fallbackReason,
                )
                val noStateFailureReason = when (status) {
                    DecisionStatus.REJECTED -> "proposals_rejected"
                    DecisionStatus.FALLBACK -> "semantic_layer_fallback_no_proposal"
                    else -> draft.fallbackReason
                }
                return when (val persisted = persistTerminalDecision(record, status, emptyList(), noStateFailureReason)) {
                    is PersistedOutcome.Ok -> Outcome.Completed(status, listOf(persisted.record), emptyList(), summary)
                    is PersistedOutcome.Duplicate -> Outcome.AlreadyDecided(listOf(persisted.existing))
                    is PersistedOutcome.Error -> persisted.outcome
                }
            }

            // ---- 9) 跳过已存在的 scope；全部已存在 → AlreadyDecided ----
            val pendingPlans = plans.filter { p ->
                if (p.scope == DecisionScope.GLOBAL) existingGlobal == null else existingSession == null
            }
            if (pendingPlans.isEmpty()) return Outcome.AlreadyDecided(existingAll)

            // M2-F-05：预算在状态事务开始前耗尽 → 不启动任何写入，安全降级为 Skipped。
            if (request.remainingBudgetMs() <= 0L) {
                return Outcome.Skipped("pre_budget_exhausted")
            }

            // ---- 10) 逐 scope 尝试原子提交（Repository maxAttempts=1：禁止用旧请求内部重试）----
            val successes = ArrayList<ScopeSuccess>()
            val committedDecisions = ArrayList<BehaviorDecisionRecord>() // 本轮事务内已持久化决策（含 rejected 结果）
            val duplicateReused = ArrayList<BehaviorDecisionRecord>()
            val failures = ArrayList<ScopeFailurePending>()
            // 可重试失败（CAS Conflict / BUSY）且本轮尚无 scope 提交成功 → 立即中止本轮剩余 scope，
            // 丢弃本轮所有基于旧状态的 Draft，进入下一轮完整重算（不得用旧状态继续处理后续 scope）
            var abortAttemptForRecompute = false

            for (plan in pendingPlans) {
                val decisionId = decisionIdFor(plan.scope)
                val baseRecord = template(
                    decisionId = decisionId, request = request, sessionId = sessionId, scope = plan.scope,
                    origin = draft.origin, content = draft.content, confidence = draft.confidence,
                    ruleHits = draft.ruleHits, proposals = effectiveProposals, validation = summary,
                    inputRevision = plan.inputRevision, fallbackReason = draft.fallbackReason,
                )
                val finalizer: (StateTxSummary) -> Unit = { tx ->
                    val status: String
                    val failureReason: String
                    val appliedIds: List<String>
                    when (tx.outcome) {
                        StateTxSummary.APPLIED -> {
                            status = if (partialOverall) DecisionStatus.PARTIALLY_APPLIED else DecisionStatus.APPLIED
                            failureReason = draft.fallbackReason
                            appliedIds = tx.eventIds
                        }
                        StateTxSummary.ALREADY_APPLIED -> {
                            status = DecisionStatus.APPLIED
                            failureReason = "already_applied"
                            appliedIds = tx.eventIds
                        }
                        StateTxSummary.PARTIAL_DUPLICATE -> {
                            status = DecisionStatus.REJECTED
                            failureReason = "partial_duplicate:${tx.missingKinds.joinToString(",")}"
                            appliedIds = emptyList()
                        }
                        StateTxSummary.INVALID_REQUEST -> {
                            status = DecisionStatus.REJECTED
                            failureReason = "invalid_request:${tx.invalidCode}"
                            appliedIds = emptyList()
                        }
                        else -> {
                            status = DecisionStatus.REJECTED
                            failureReason = "unknown_tx_outcome:${tx.outcome}"
                            appliedIds = emptyList()
                        }
                    }
                    // 不变式：状态事务的 applied/partially_applied 必须至少有一个事件（AlreadyApplicable 复用既有事件 ID）
                    if ((status == DecisionStatus.APPLIED || status == DecisionStatus.PARTIALLY_APPLIED) && appliedIds.isEmpty()) {
                        throw BehaviorInvariantException("applied decision without events for scope=${plan.scope} decision=$decisionId")
                    }
                    val record = baseRecord.copy(
                        status = status,
                        validation = summary,
                        appliedEventIds = appliedIds,
                        failureReason = failureReason,
                        createdAt = request.nowMs,
                        updatedAt = request.nowMs,
                    )
                    val inserted = decisionRepository.insertDecisionInTx(record)
                    if (!inserted) {
                        throw DecisionDuplicateAbortException(
                            decisionId,
                            "decision already exists (decisionId=$decisionId, turn=${request.turnId}, phase=${request.phase}, scope=${plan.scope})",
                        )
                    }
                }
                val cause = request.cause.ifBlank { "behavior:${draft.ruleHits.firstOrNull()?.ruleId ?: "rule"}" }.take(80)
                val eventSource = EventSource.RULE

                fun handleStateFailure(causeOrNull: Throwable?, kind: String) {
                    val retryable = kind == "state_conflict" || kind == "database_busy"
                    failures.add(
                        ScopeFailurePending(
                            scope = plan.scope, retryable = retryable,
                            reason = kind, cause = causeOrNull, baseRecord = baseRecord,
                        ),
                    )
                    if (retryable && committedDecisions.isEmpty()) abortAttemptForRecompute = true
                }

                if (plan.scope == DecisionScope.GLOBAL) {
                    val res = stateRepository.applyGlobal(
                        characterId = request.characterId, requests = plan.requests, nowMs = request.nowMs,
                        phase = request.phase, turnId = request.turnId, source = eventSource,
                        decisionId = decisionId, cause = cause, txFinalizer = finalizer, maxAttempts = 1,
                    )
                    when (res) {
                        is CharacterStateRepository.ApplyStateResult.Applied -> {
                            val rec = decisionRepository.getByDecisionId(decisionId)
                                ?: throw BehaviorInvariantException("decision row missing after apply (decisionId=$decisionId)")
                            successes.add(ScopeSuccess(rec, res.events))
                            committedDecisions.add(rec)
                        }
                        is CharacterStateRepository.ApplyStateResult.AlreadyApplied,
                        is CharacterStateRepository.ApplyStateResult.PartialDuplicate,
                        is CharacterStateRepository.ApplyStateResult.InvalidRequest,
                        -> committedDecisions.add(
                            decisionRepository.getByDecisionId(decisionId)
                                ?: throw BehaviorInvariantException("decision row missing after non-applied outcome (decisionId=$decisionId)"),
                        )
                        is CharacterStateRepository.ApplyStateResult.Conflict -> handleStateFailure(null, "state_conflict")
                        is CharacterStateRepository.ApplyStateResult.DatabaseBusy -> handleStateFailure(res.cause, "database_busy")
                        is CharacterStateRepository.ApplyStateResult.DatabaseLocked -> handleStateFailure(res.cause, "database_locked")
                        is CharacterStateRepository.ApplyStateResult.DatabaseError -> {
                            if (res.cause is DecisionDuplicateAbortException) {
                                val dup = decisionRepository.getByDecisionId(decisionId)
                                    ?: decisionRepository.getByTurnPhaseScope(request.characterId, sessionId, request.turnId, request.phase, plan.scope)
                                if (dup != null) duplicateReused.add(dup) else handleStateFailure(res.cause, "database_error")
                            } else {
                                handleStateFailure(res.cause, "database_error")
                            }
                        }
                        is CharacterStateRepository.ApplyStateResult.NotInitialized -> handleStateFailure(null, "database_error")
                    }
                } else {
                    val res = stateRepository.applySession(
                        characterId = request.characterId, sessionId = sessionId, requests = plan.requests, nowMs = request.nowMs,
                        phase = request.phase, turnId = request.turnId, source = eventSource,
                        decisionId = decisionId, cause = cause, txFinalizer = finalizer, maxAttempts = 1,
                    )
                    when (res) {
                        is CharacterStateRepository.SessionApplyStateResult.Applied -> {
                            val rec = decisionRepository.getByDecisionId(decisionId)
                                ?: throw BehaviorInvariantException("decision row missing after session apply (decisionId=$decisionId)")
                            successes.add(ScopeSuccess(rec, res.events))
                            committedDecisions.add(rec)
                        }
                        is CharacterStateRepository.SessionApplyStateResult.AlreadyApplied,
                        is CharacterStateRepository.SessionApplyStateResult.PartialDuplicate,
                        is CharacterStateRepository.SessionApplyStateResult.InvalidRequest,
                        -> committedDecisions.add(
                            decisionRepository.getByDecisionId(decisionId)
                                ?: throw BehaviorInvariantException("decision row missing after session non-applied outcome (decisionId=$decisionId)"),
                        )
                        is CharacterStateRepository.SessionApplyStateResult.Conflict -> handleStateFailure(null, "state_conflict")
                        is CharacterStateRepository.SessionApplyStateResult.DatabaseBusy -> handleStateFailure(res.cause, "database_busy")
                        is CharacterStateRepository.SessionApplyStateResult.DatabaseLocked -> handleStateFailure(res.cause, "database_locked")
                        is CharacterStateRepository.SessionApplyStateResult.DatabaseError -> {
                            if (res.cause is DecisionDuplicateAbortException) {
                                val dup = decisionRepository.getByDecisionId(decisionId)
                                    ?: decisionRepository.getByTurnPhaseScope(request.characterId, sessionId, request.turnId, request.phase, plan.scope)
                                if (dup != null) duplicateReused.add(dup) else handleStateFailure(res.cause, "database_error")
                            } else {
                                handleStateFailure(res.cause, "database_error")
                            }
                        }
                        is CharacterStateRepository.SessionApplyStateResult.NotInitialized -> handleStateFailure(null, "database_error")
                    }
                }
                if (abortAttemptForRecompute) break
            }

            // ---- 11) 完整重算判定：有可重试失败（CAS Conflict / BUSY）、本轮尚无任何 scope 提交成功、
            //          且仍有重算预算 → 丢弃旧 Draft，进入下一轮（重新读 Runtime → 重新 BehaviorEngine → 重新 StateUpdater）----
            val anyCommitted = committedDecisions.isNotEmpty()
            val retryableFailures = failures.filter { it.retryable }
            // M2-F-05：预算耗尽时不再启动新一轮完整重算（当前尝试的失败已完整回滚，进入 rejected 定稿）。
            if (retryableFailures.isNotEmpty() && !anyCommitted && duplicateReused.isEmpty() && attempt < MAX_DECISION_ATTEMPTS &&
                request.remainingBudgetMs() > 0L
            ) {
                continue
            }

            // ---- 12) 定稿失败 scope：写 rejected 终态决策（独立小事务；失败根因保留在 failure_reason）----
            val rejectedRecords = ArrayList<BehaviorDecisionRecord>()
            var recordError: Outcome? = null
            for (f in failures) {
                val decId = decisionIdFor(f.scope)
                val persisted = recordRejectedAfterStateFailure(f.baseRecord, decId, f.reason, request.nowMs)
                when (persisted) {
                    is PersistedOutcome.Ok -> rejectedRecords.add(persisted.record)
                    is PersistedOutcome.Duplicate -> rejectedRecords.add(persisted.existing)
                    is PersistedOutcome.Error -> if (recordError == null) recordError = persisted.outcome
                }
            }
            recordError?.let { return it.withDecisions(committedDecisions + rejectedRecords + duplicateReused + existingAll) }

            val allDecisions = mergeDecisions(existingAll, duplicateReused, committedDecisions, rejectedRecords)
            val allEvents = successes.flatMap { it.events }

            // ---- 13) 结果语义 ----
            if (failures.isEmpty()) {
                if (committedDecisions.isEmpty() && duplicateReused.isNotEmpty()) {
                    // 并发竞争中失败方：状态事务已回滚，复用既有决策
                    return Outcome.AlreadyDecided(mergeDecisions(existingAll, duplicateReused, emptyList(), emptyList()))
                }
                val overall = combineStatuses(committedDecisions.ifEmpty { existingAll }.map { it.status })
                return Outcome.Completed(overall, allDecisions, allEvents, summary)
            }

            val hasSuccessOrAppliedExisting = (committedDecisions + duplicateReused + existingAll).any {
                it.status == DecisionStatus.APPLIED || it.status == DecisionStatus.PARTIALLY_APPLIED
            }

            if (!hasSuccessOrAppliedExisting && committedDecisions.isEmpty() && duplicateReused.isEmpty()) {
                // 单 scope（或无成功 scope）失败：保持既有强类型失败返回（并附带 rejected 决策记录）
                val locked = failures.firstOrNull { it.reason == "database_locked" }
                if (locked != null) return Outcome.DatabaseLocked(locked.cause ?: BehaviorInvariantException("locked"), allDecisions)
                if (failures.all { it.reason == "state_conflict" }) {
                    return Outcome.Rejected(allDecisions, "state_conflict")
                }
                val busy = failures.firstOrNull { it.reason == "database_busy" }
                if (busy != null) return Outcome.DatabaseBusy(busy.cause ?: BehaviorInvariantException("busy"), allDecisions)
                val err = failures.firstNotNullOfOrNull { it.cause }
                return Outcome.DatabaseError(err ?: BehaviorInvariantException("state_failure"), allDecisions)
            }

            // 至少一个 scope 已成功 + 至少一个 scope 失败：明确表达部分成功（不谎称全部成功）
            val failuresSummary = failures.map {
                ScopeFailure(scope = it.scope, status = DecisionStatus.REJECTED, failureReason = it.reason, decisionId = decisionIdFor(it.scope))
            }
            val overall = if (allDecisions.any { it.status == DecisionStatus.REJECTED }) DecisionStatus.PARTIALLY_APPLIED
            else combineStatuses(allDecisions.map { it.status })
            return Outcome.PartiallyCompleted(overall, allDecisions, allEvents, summary, failuresSummary)
        }
        throw BehaviorInvariantException("decision recompute loop exited unexpectedly")
    }

    /**
     * M2-F-04 · rejected 决策独立重试身份：
     * - 只允许重试已 rejected 且 applied_event_ids 为空的终态决策（任何其它状态返回 InvalidRequest）；
     * - retryTurnId 必须是新的 turn 身份（不得复用原 turnId）；每次重试写入新 turnId 的决策行；
     * - 原 rejected 行永不修改/不 reopen；新决策在 validation.notes 记录 retry_of / retry_attempt / retry_token；
     * - 重新读取最新状态与 Definition、重新执行 BehaviorEngine/StateUpdater，不使用旧 Proposal/旧 revision；
     * - 若原决策是 session_only（临时群）则重试仍 sessionOnly；否则走普通 Coordinator 路径。
     */
    fun retryRejected(
        originalDecisionId: String,
        retryTurnId: String,
        nowMs: Long,
        persistedMessageId: String,
        rawSignals: List<BehaviorSignal> = emptyList(),
        semanticLayerStatus: String = SemanticLayerStatus.OK,
        cause: String = "",
    ): Outcome {
        if (originalDecisionId.isBlank()) return Outcome.InvalidRequest("INVALID_ORIGINAL_DECISION", "originalDecisionId is blank")
        if (retryTurnId.isBlank()) return Outcome.InvalidRequest("INVALID_RETRY_TURN", "retryTurnId is blank")
        val original = decisionRepository.getByDecisionId(originalDecisionId)
            ?: return Outcome.InvalidRequest("ORIGINAL_DECISION_NOT_FOUND", "decision not found")
        if (original.status != DecisionStatus.REJECTED) {
            return Outcome.InvalidRequest("ORIGINAL_DECISION_NOT_REJECTED", "status=${original.status}")
        }
        if (retryTurnId == original.turnId) {
            return Outcome.InvalidRequest("RETRY_REUSES_ORIGINAL_TURN", "retryTurnId must differ from original turnId")
        }
        val priorAttempts = decisionRepository.listByCharacter(original.characterId).count { d ->
            d.scope == original.scope && d.phase == original.phase &&
                d.validation.notes.any { it == "retry_of:${original.decisionId}" }
        }
        val attempt = priorAttempts + 1
        val retryToken = "retry:${original.decisionId}:$retryTurnId"
        val sessionOnly = original.validation.notes.contains("session_only")
        return decide(
            Request(
                characterId = original.characterId,
                turnId = retryTurnId,
                phase = original.phase,
                nowMs = nowMs,
                persistedMessageId = persistedMessageId,
                sessionId = original.sessionId.ifBlank { null },
                rawSignals = rawSignals,
                semanticLayerStatus = semanticLayerStatus,
                cause = cause.ifBlank { "retry_rejected:${original.decisionId}" }.take(80),
                sessionOnly = sessionOnly,
                auditNotes = listOf(
                    "retry_of:${original.decisionId}",
                    "retry_attempt:$attempt",
                    "retry_token:$retryToken",
                ),
            ),
        )
    }

    /** 程序中断遗留 proposed 恢复（直通 BehaviorDecisionRepository；终态 rejected / abandoned_stale_proposed）。 */
    fun recoverStaleProposed(createdBeforeMs: Long, nowMs: Long): BehaviorDecisionRepository.StaleRecoveryResult =
        decisionRepository.recoverStaleProposed(createdBeforeMs, nowMs)

    // ---------- 内部辅助 ----------

    private fun mergeDecisions(vararg groups: List<BehaviorDecisionRecord>): List<BehaviorDecisionRecord> {
        val out = ArrayList<BehaviorDecisionRecord>()
        val seen = HashSet<String>()
        for (g in groups) for (d in g) if (seen.add(d.decisionId)) out.add(d)
        return out
    }

    private fun combineStatuses(statuses: List<String>): String {
        if (statuses.isEmpty()) return DecisionStatus.REJECTED
        if (statuses.any { it == DecisionStatus.REJECTED } && statuses.any { it == DecisionStatus.APPLIED || it == DecisionStatus.PARTIALLY_APPLIED }) {
            return DecisionStatus.PARTIALLY_APPLIED
        }
        if (statuses.any { it == DecisionStatus.REJECTED }) return DecisionStatus.REJECTED
        if (statuses.any { it == DecisionStatus.PARTIALLY_APPLIED }) return DecisionStatus.PARTIALLY_APPLIED
        if (statuses.any { it == DecisionStatus.FALLBACK }) return DecisionStatus.FALLBACK
        if (statuses.any { it == DecisionStatus.APPLIED }) return DecisionStatus.APPLIED
        return statuses.first()
    }

    private fun template(
        decisionId: String,
        request: Request,
        sessionId: String,
        scope: String,
        origin: String,
        content: BehaviorDecisionContent,
        confidence: Double,
        ruleHits: List<RuleHit>,
        proposals: List<StateProposal>,
        validation: DecisionValidationSummary,
        inputRevision: Long,
        fallbackReason: String,
    ): BehaviorDecisionRecord = BehaviorDecisionRecord(
        decisionId = decisionId,
        characterId = request.characterId,
        sessionId = sessionId,
        turnId = request.turnId,
        phase = request.phase,
        scope = scope,
        origin = origin,
        status = DecisionStatus.PROPOSED,
        inputRevision = inputRevision,
        content = content,
        confidence = confidence,
        ruleHits = ruleHits,
        proposals = proposals,
        validation = validation,
        appliedEventIds = emptyList(),
        failureReason = fallbackReason,
        createdAt = request.nowMs,
        updatedAt = request.nowMs,
    )

    private sealed interface PersistedOutcome {
        data class Ok(val record: BehaviorDecisionRecord) : PersistedOutcome
        data class Duplicate(val existing: BehaviorDecisionRecord) : PersistedOutcome
        data class Error(val outcome: Outcome) : PersistedOutcome
    }

    private fun Outcome.withDecisions(extra: List<BehaviorDecisionRecord>): Outcome = when (this) {
        is Outcome.DatabaseBusy -> copy(decisions = mergeDecisions(decisions, extra))
        is Outcome.DatabaseLocked -> copy(decisions = mergeDecisions(decisions, extra))
        is Outcome.DatabaseError -> copy(decisions = mergeDecisions(decisions, extra))
        else -> this
    }

    /** 独立小事务：记录一条终态决策（proposed → final）。重复键 → Duplicate。 */
    private fun persistTerminalDecision(
        record: BehaviorDecisionRecord,
        status: String,
        appliedEventIds: List<String>,
        failureReason: String,
    ): PersistedOutcome {
        val proposed = record.copy(status = DecisionStatus.PROPOSED, appliedEventIds = emptyList(), failureReason = "", updatedAt = record.createdAt)
        when (val ins = decisionRepository.createProposed(proposed)) {
            is BehaviorDecisionRepository.InsertResult.Duplicate -> return PersistedOutcome.Duplicate(ins.existing)
            is BehaviorDecisionRepository.InsertResult.Inserted -> Unit
            is BehaviorDecisionRepository.InsertResult.DatabaseBusy -> return PersistedOutcome.Error(Outcome.DatabaseBusy(ins.cause))
            is BehaviorDecisionRepository.InsertResult.DatabaseLocked -> return PersistedOutcome.Error(Outcome.DatabaseLocked(ins.cause))
            is BehaviorDecisionRepository.InsertResult.DatabaseError -> return PersistedOutcome.Error(Outcome.DatabaseError(ins.cause))
        }
        return when (val fin = decisionRepository.finalizeProposed(record.decisionId, status, record.validation, appliedEventIds, failureReason, record.updatedAt)) {
            is BehaviorDecisionRepository.FinalizeResult.Finalized -> PersistedOutcome.Ok(fin.record)
            is BehaviorDecisionRepository.FinalizeResult.Conflict -> PersistedOutcome.Error(Outcome.DatabaseError(BehaviorInvariantException("finalize conflict for ${record.decisionId}")))
            is BehaviorDecisionRepository.FinalizeResult.InvalidTransition -> PersistedOutcome.Error(Outcome.DatabaseError(BehaviorInvariantException("finalize invalid transition: ${fin.detail}")))
            BehaviorDecisionRepository.FinalizeResult.NotFound -> PersistedOutcome.Error(Outcome.DatabaseError(BehaviorInvariantException("decision disappeared: ${record.decisionId}")))
            is BehaviorDecisionRepository.FinalizeResult.DatabaseBusy -> PersistedOutcome.Error(Outcome.DatabaseBusy(fin.cause))
            is BehaviorDecisionRepository.FinalizeResult.DatabaseLocked -> PersistedOutcome.Error(Outcome.DatabaseLocked(fin.cause))
            is BehaviorDecisionRepository.FinalizeResult.DatabaseError -> PersistedOutcome.Error(Outcome.DatabaseError(fin.cause))
        }
    }

    private fun recordRejectedAfterStateFailure(
        baseRecord: BehaviorDecisionRecord,
        decisionId: String,
        reason: String,
        nowMs: Long,
    ): PersistedOutcome {
        val existing = decisionRepository.getByDecisionId(decisionId) ?: decisionRepository.getByTurnPhaseScope(
            baseRecord.characterId, baseRecord.sessionId, baseRecord.turnId, baseRecord.phase, baseRecord.scope,
        )
        if (existing != null) return PersistedOutcome.Duplicate(existing)
        return persistTerminalDecision(
            record = baseRecord.copy(decisionId = decisionId, status = DecisionStatus.REJECTED, appliedEventIds = emptyList(), failureReason = reason, createdAt = nowMs, updatedAt = nowMs),
            status = DecisionStatus.REJECTED, appliedEventIds = emptyList(), failureReason = reason,
        )
    }

    companion object {
        /** 完整决策（读状态 → Engine → StateUpdater → 原子提交）最大尝试轮数：首次 + 最多 1 次完整重算。 */
        const val MAX_DECISION_ATTEMPTS: Int = 2
    }
}
