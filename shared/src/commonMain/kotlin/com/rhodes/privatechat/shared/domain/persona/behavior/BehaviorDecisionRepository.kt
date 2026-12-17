package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.db.SqliteErrorClassifier
import com.rhodes.privatechat.shared.db.SqliteLockKind
import com.rhodes.privatechat.shared.db.platformSqliteErrorClassifier
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * M2-D · BehaviorDecisionRepository（behavior_decisions 持久化）。
 *
 * 设计依据：M2-D 设计 §6（Schema 39 / 幂等 / 状态流转 / 事务边界）。
 *
 * 语义：
 * - 只保存决策摘要与审计元数据（不含 Character Runtime 完整快照；状态唯一真相仍是 character_state / character_session_state）。
 * - 唯一键：decision_id UNIQUE；`(character_id, session_id, turn_id, phase, scope)`（turn_id ≠ ''）部分唯一索引。
 *   重复 decision_id 或同 turn/phase/scope 重复提交 → 返回 Duplicate(existing)，不覆盖、不修改。
 * - 状态流转只能 proposed → applied / partially_applied / rejected / fallback；终态不可修改
 *   （条件 UPDATE ... WHERE decision_id=? AND status='proposed'，0 行后重读区分 NotFound / InvalidTransition）。
 * - [insertDecisionInTx] / [finalizeDecisionInTx] 是给 Coordinator 的「同一事务内」原语：不做自己的事务、不重试，
 *   由外层 db.transaction（CharacterStateRepository 写事务）统一提交/回滚，保证 Decision + State + Event 原子。
 * - Database BUSY 最多 2 次尝试（复用 M2-C 分类器，不重新发明分类）；LOCKED/其他错误保留 cause 返回。
 */
class BehaviorDecisionRepository(
    private val db: RhodesDatabase,
    private val sqliteErrorClassifier: SqliteErrorClassifier = platformSqliteErrorClassifier(),
) {
    private val q get() = db.behaviorDecisionsQueries
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val ruleHitsSerializer = ListSerializer(RuleHit.serializer())
    private val proposalsSerializer = ListSerializer(StateProposal.serializer())
    private val stringsSerializer = ListSerializer(String.serializer())

    private val mapper:
        (Long, String, String, String, String, String, String, String, String, Long, String, String, String, String, String, String, Double?, String, String, String, String, String, Long, Long) -> BehaviorDecisionRecord =
        { id, decisionId, characterId, sessionId, turnId, phase, scope, origin, status, inputRevision,
          intent, interactionStyle, initiative, emotionalExpression, conflictStrategy, socialBoundary,
          confidence, ruleHitsJson, stateProposalJson, validationJson, appliedEventIds, failureReason, createdAt, updatedAt ->
            BehaviorDecisionRecord(
                id = id,
                decisionId = decisionId,
                characterId = characterId,
                sessionId = sessionId,
                turnId = turnId,
                phase = phase,
                scope = scope,
                origin = origin,
                status = status,
                inputRevision = inputRevision,
                content = BehaviorDecisionContent(
                    intent = intent, interactionStyle = interactionStyle, initiative = initiative,
                    emotionalExpression = emotionalExpression, conflictStrategy = conflictStrategy, socialBoundary = socialBoundary,
                ),
                confidence = confidence,
                ruleHits = decodeRuleHits(ruleHitsJson),
                proposals = decodeProposals(stateProposalJson),
                validation = decodeValidation(validationJson),
                appliedEventIds = decodeStrings(appliedEventIds),
                failureReason = failureReason,
                createdAt = createdAt,
                updatedAt = updatedAt,
            )
        }

    private fun decodeRuleHits(text: String): List<RuleHit> = try {
        json.decodeFromString(ruleHitsSerializer, text)
    } catch (t: Throwable) {
        throw BehaviorInvariantException("corrupt behavior_decisions.rule_hits_json: ${t.message}")
    }

    private fun decodeProposals(text: String): List<StateProposal> = try {
        json.decodeFromString(proposalsSerializer, text)
    } catch (t: Throwable) {
        throw BehaviorInvariantException("corrupt behavior_decisions.state_proposal_json: ${t.message}")
    }

    private fun decodeValidation(text: String): DecisionValidationSummary = try {
        json.decodeFromString(DecisionValidationSummary.serializer(), text)
    } catch (t: Throwable) {
        // 空串/旧数据容错为空摘要（不算损坏）；非空非法 JSON 才是不变量违背
        if (text.isBlank()) DecisionValidationSummary() else throw BehaviorInvariantException("corrupt behavior_decisions.validation_json: ${t.message}")
    }

    private fun decodeStrings(text: String): List<String> = if (text.isBlank()) emptyList() else try {
        json.decodeFromString(stringsSerializer, text)
    } catch (t: Throwable) {
        throw BehaviorInvariantException("corrupt behavior_decisions.applied_event_ids: ${t.message}")
    }

    // ---------- 结果类型 ----------

    sealed interface InsertResult {
        data class Inserted(val record: BehaviorDecisionRecord) : InsertResult
        /** 同 decision_id 或同 turn/phase/scope 已存在（幂等/竞争失败方）；不修改既有行。 */
        data class Duplicate(val existing: BehaviorDecisionRecord) : InsertResult
        data class DatabaseError(val cause: Throwable) : InsertResult
        data class DatabaseBusy(val cause: Throwable) : InsertResult
        data class DatabaseLocked(val cause: Throwable) : InsertResult
    }

    sealed interface FinalizeResult {
        data class Finalized(val record: BehaviorDecisionRecord) : FinalizeResult
        data object NotFound : FinalizeResult
        /** 非法状态流转（如终态再次修改、未知状态值）。 */
        data class InvalidTransition(val current: BehaviorDecisionRecord, val detail: String) : FinalizeResult
        data class Conflict(val current: BehaviorDecisionRecord?) : FinalizeResult
        data class DatabaseError(val cause: Throwable) : FinalizeResult
        data class DatabaseBusy(val cause: Throwable) : FinalizeResult
        data class DatabaseLocked(val cause: Throwable) : FinalizeResult
    }

    sealed interface StaleRecoveryResult {
        data class Recovered(val count: Long) : StaleRecoveryResult
        data class DatabaseError(val cause: Throwable) : StaleRecoveryResult
        data class DatabaseBusy(val cause: Throwable) : StaleRecoveryResult
        data class DatabaseLocked(val cause: Throwable) : StaleRecoveryResult
    }

    // ---------- 查询（只读） ----------

    fun getByDecisionId(decisionId: String): BehaviorDecisionRecord? =
        q.getDecisionByDecisionId(decisionId, mapper).executeAsOneOrNull()

    fun getByTurnPhaseScope(characterId: String, sessionId: String, turnId: String, phase: String, scope: String): BehaviorDecisionRecord? =
        q.getDecisionByTurnPhaseScope(characterId, sessionId, turnId, phase, scope, mapper).executeAsOneOrNull()

    fun listByCharacter(characterId: String): List<BehaviorDecisionRecord> =
        q.listDecisionsByCharacter(characterId, mapper).executeAsList()

    fun listByTurn(characterId: String, sessionId: String, turnId: String): List<BehaviorDecisionRecord> =
        q.listDecisionsByTurn(characterId, sessionId, turnId, mapper).executeAsList()

    fun listBySession(characterId: String, sessionId: String): List<BehaviorDecisionRecord> =
        q.listDecisionsBySession(characterId, sessionId, mapper).executeAsList()

    fun listByStatus(characterId: String, status: String): List<BehaviorDecisionRecord> =
        q.listDecisionsByStatus(characterId, status, mapper).executeAsList()

    fun listProposedOlderThan(createdBeforeMs: Long): List<BehaviorDecisionRecord> =
        q.listProposedOlderThan(createdBeforeMs, mapper).executeAsList()

    fun countForCharacter(characterId: String): Long = q.countDecisionsForCharacter(characterId).executeAsOne()

    // ---------- 事务内原语（仅允许在 db.transaction {} 内调用；不做自己的事务/重试） ----------

    /**
     * 条件插入决策行（INSERT ... SELECT ... WHERE NOT EXISTS）；返回 true=插入成功，false=已存在（未修改）。
     * internal：只允许同模块的 Coordinator 在调用方开启的 db.transaction 内使用。
     */
    internal fun insertDecisionInTx(record: BehaviorDecisionRecord): Boolean {
        val inserted = q.insertDecisionIfAbsent(
            decisionId = record.decisionId,
            characterId = record.characterId,
            sessionId = record.sessionId,
            turnId = record.turnId,
            phase = record.phase,
            scope = record.scope,
            origin = record.origin,
            status = record.status,
            inputRevision = record.inputRevision,
            intent = record.content.intent,
            interactionStyle = record.content.interactionStyle,
            initiative = record.content.initiative,
            emotionalExpression = record.content.emotionalExpression,
            conflictStrategy = record.content.conflictStrategy,
            socialBoundary = record.content.socialBoundary,
            confidence = record.confidence,
            ruleHitsJson = json.encodeToString(ruleHitsSerializer, record.ruleHits),
            stateProposalJson = json.encodeToString(proposalsSerializer, record.proposals),
            validationJson = json.encodeToString(DecisionValidationSummary.serializer(), record.validation),
            appliedEventIds = json.encodeToString(stringsSerializer, record.appliedEventIds),
            failureReason = record.failureReason,
            createdAt = record.createdAt,
            updatedAt = record.updatedAt,
        ).value
        return inserted == 1L
    }

    /**
     * 条件把 proposed 决策定稿（WHERE decision_id=? AND status='proposed'）。返回受影响行数（0/1）。
     * internal：只允许同模块 Coordinator 在调用方开启的 db.transaction 内使用；非法目标状态抛 BehaviorInvariantException。
     */
    internal fun finalizeDecisionInTx(
        decisionId: String,
        newStatus: String,
        validation: DecisionValidationSummary,
        appliedEventIds: List<String>,
        failureReason: String,
        updatedAtMs: Long,
    ): Long {
        // M2-D-Review-01：原语自身也强制合法流转（proposed → applied/partially_applied/rejected/fallback），
        // 防止未来调用方绕过 finalizeProposed 写入非法状态；条件 UPDATE 另行保证只能从 proposed 迁移。
        if (!DecisionStatusRules.isValid(newStatus) || !DecisionStatusRules.canTransition(DecisionStatus.PROPOSED, newStatus)) {
            throw BehaviorInvariantException("finalizeDecisionInTx: illegal target status '$newStatus' from proposed")
        }
        return q.finalizeProposedDecision(
            status = newStatus,
            validationJson = json.encodeToString(DecisionValidationSummary.serializer(), validation),
            appliedEventIds = json.encodeToString(stringsSerializer, appliedEventIds),
            failureReason = failureReason,
            updatedAt = updatedAtMs,
            decisionId = decisionId,
        ).value
    }

    // ---------- 独立事务 API（自带事务 + 有限 BUSY 重试） ----------

    /** 创建 proposed 决策（幂等：重复 decision_id / turn+phase+scope 返回 Duplicate(existing)）。 */
    fun createProposed(record: BehaviorDecisionRecord): InsertResult {
        if (record.status != DecisionStatus.PROPOSED) {
            throw BehaviorInvariantException("createProposed requires status=proposed, got ${record.status}")
        }
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            try {
                var inserted = false
                db.transaction { inserted = insertDecisionInTx(record) }
                if (inserted) {
                    return InsertResult.Inserted(getByDecisionId(record.decisionId)!!)
                }
                val existing = findExisting(record)
                    ?: throw BehaviorInvariantException("insertDecisionIfAbsent returned 0 rows but no existing row found")
                return InsertResult.Duplicate(existing)
            } catch (e: BehaviorInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                when (sqliteErrorClassifier.classify(e)) {
                    SqliteLockKind.BUSY -> if (attempt < MAX_ATTEMPTS) continue else return InsertResult.DatabaseBusy(e)
                    SqliteLockKind.LOCKED -> return InsertResult.DatabaseLocked(e)
                    SqliteLockKind.NONE -> return InsertResult.DatabaseError(e)
                }
            }
        }
        return InsertResult.DatabaseBusy(BehaviorInvariantException("createProposed retry loop exited"))
    }

    private fun findExisting(record: BehaviorDecisionRecord): BehaviorDecisionRecord? =
        getByDecisionId(record.decisionId)
            ?: if (record.turnId.isNotEmpty()) {
                getByTurnPhaseScope(record.characterId, record.sessionId, record.turnId, record.phase, record.scope)
            } else {
                null
            }

    /**
     * 定稿 proposed 决策（proposed → applied / partially_applied / rejected / fallback）。
     * 终态不可修改：目标状态非法或当前非 proposed → InvalidTransition；重复定稿同状态也视为非法流转（终态不可修改）。
     */
    fun finalizeProposed(
        decisionId: String,
        newStatus: String,
        validation: DecisionValidationSummary,
        appliedEventIds: List<String>,
        failureReason: String,
        updatedAtMs: Long,
    ): FinalizeResult {
        if (!DecisionStatusRules.isValid(newStatus) || !DecisionStatusRules.canTransition(DecisionStatus.PROPOSED, newStatus)) {
            val current = getByDecisionId(decisionId)
            return if (current == null) FinalizeResult.NotFound
            else FinalizeResult.InvalidTransition(current, "illegal target status $newStatus")
        }
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            try {
                var rows = 0L
                db.transaction { rows = finalizeDecisionInTx(decisionId, newStatus, validation, appliedEventIds, failureReason, updatedAtMs) }
                val after = getByDecisionId(decisionId) ?: return FinalizeResult.NotFound
                if (rows == 1L) return FinalizeResult.Finalized(after)
                return if (after.status == DecisionStatus.PROPOSED) {
                    FinalizeResult.Conflict(after)
                } else {
                    FinalizeResult.InvalidTransition(after, "decision already in terminal status ${after.status}")
                }
            } catch (e: BehaviorInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                when (sqliteErrorClassifier.classify(e)) {
                    SqliteLockKind.BUSY -> if (attempt < MAX_ATTEMPTS) continue else return FinalizeResult.DatabaseBusy(e)
                    SqliteLockKind.LOCKED -> return FinalizeResult.DatabaseLocked(e)
                    SqliteLockKind.NONE -> return FinalizeResult.DatabaseError(e)
                }
            }
        }
        return FinalizeResult.DatabaseBusy(BehaviorInvariantException("finalizeProposed retry loop exited"))
    }

    /**
     * 程序中断遗留的 proposed 决策恢复：把 created_at < createdBeforeMs 的 proposed 行标为 rejected
     * （failure_reason='abandoned_stale_proposed'，终态不可再修改）。返回受影响行数。
     * 说明：Coordinator 的真实链路「决策插入 + 状态 + 事件 + 定稿」在同一事务提交，正常崩溃不会留下已提交的
     * proposed 行；本方法用于外部显式 createProposed 或未来两阶段模式遗留的 proposed。
     */
    fun recoverStaleProposed(createdBeforeMs: Long, nowMs: Long): StaleRecoveryResult {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            try {
                var rows = 0L
                db.transaction { rows = q.markStaleProposed(updatedAt = nowMs, createdBefore = createdBeforeMs).value }
                return StaleRecoveryResult.Recovered(rows)
            } catch (e: BehaviorInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                when (sqliteErrorClassifier.classify(e)) {
                    SqliteLockKind.BUSY -> if (attempt < MAX_ATTEMPTS) continue else return StaleRecoveryResult.DatabaseBusy(e)
                    SqliteLockKind.LOCKED -> return StaleRecoveryResult.DatabaseLocked(e)
                    SqliteLockKind.NONE -> return StaleRecoveryResult.DatabaseError(e)
                }
            }
        }
        return StaleRecoveryResult.DatabaseBusy(BehaviorInvariantException("recoverStaleProposed retry loop exited"))
    }

    companion object {
        const val MAX_ATTEMPTS: Int = 2
        private const val HEX = "0123456789abcdef"

        fun defaultDecisionId(): String {
            val bytes = Random.nextBytes(12)
            val sb = StringBuilder("dec_")
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
            return sb.toString()
        }
    }
}

/**
 * Coordinator 的决策行插入钩子检测到唯一键冲突（同 decision_id 或同 turn/phase/scope 已存在）时抛出，
 * 让外层状态写入事务整体回滚（不写状态/事件）；Coordinator 捕获后转 AlreadyDecided。
 */
internal class DecisionDuplicateAbortException(val conflictingDecisionId: String, message: String) : Exception(message)
