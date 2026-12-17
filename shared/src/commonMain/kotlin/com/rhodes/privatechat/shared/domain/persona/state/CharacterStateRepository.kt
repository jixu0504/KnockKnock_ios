package com.rhodes.privatechat.shared.domain.persona.state

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.db.SqliteErrorClassifier
import com.rhodes.privatechat.shared.db.SqliteLockKind
import com.rhodes.privatechat.shared.db.platformSqliteErrorClassifier
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * M2-B-01 · Character State Repository（character_state / character_session_state / character_state_events）。
 *
 * 职责：状态初始化（状态 + init 事件同事务原子）、只读读取（读时衰减只在内存计算，不写库）、
 * 状态变更写入（物化衰减 + 应用 delta + 写快照 + 写事件，同事务）、事件历史读取、
 * 时间异常保护元数据操作（自动解除在写事务内完成；用户确认解除为纯元数据事务，不推进 revision）。
 *
 * 不包含：业务决策（BehaviorDecision/BehaviorEngine）、Prompt 构建、LLM 调用、任何生产链路接入。
 *
 * 并发/事务（R1.3.2 / §6.2）：
 * - 普通状态写入：单事务；读取快照 → 重新计算 span 衰减、delta、保护状态 → **条件 UPDATE 同时校验
 *   `revision` 与本次计算依赖的元数据（`time_anomaly` / `last_decay_at` / `anomaly_anchor_at`）** →
 *   受影响行数必须 == 1（0 行即冲突，抛出 [StateConflictException] 使整个事务回滚）→ 写事件 → 提交。
 * - 冲突重试：最多 [MAX_ATTEMPTS] = 2 次（首次 + 1 次重试）；每次重试都**重新进入事务、重新读取行、
 *   重新计算衰减跨度/delta/保护状态**（不复用旧计算结果）；耗尽返回 [ApplyStateResult.Conflict] /
 *   [SessionApplyStateResult.Conflict] / [ConfirmAnomalyExitResult.Conflict]，无部分提交。
 * - 用户确认解除（路径 2）：条件 UPDATE（`character_id + revision + time_anomaly=1 + last_decay_at`），
 *   只改 time_anomaly/anomaly_anchor_at/anomaly_detected_at/anomaly_discarded_ms/last_decay_at；
 *   **不改 facet、不写事件、不推进 revision、不改 updated_at**；`now < last_decay_at` 拒绝（[ConfirmAnomalyExitResult.RefusedClockBehind]）。
 * - 自动解除（路径 1，仅在普通写事务内）：`time_anomaly=1 && now >= anchor && now - anchor <= ANOMALY_GAP(72h)`
 *   → 清保护列并按 normal 物化 `span = min(now - last_decay_at, 24h)`。
 * - 异常语义（沿用 M2-A 验收的 Final-Semantics）：只重试 [StateConflictException]（我们自己显式抛出的行数冲突）；
 *   [StateInvariantException] / CancellationException / Error 原样抛出；其余 Throwable 保留 cause 包装为
 *   `DatabaseError(cause)`（不严格等于数据库故障：可能是驱动异常，也可能是意外运行时异常）。
 * - **M2-C（SQLite 并发验证，见 docs/敲敲-M2-C-Design-01-SQLite并发与持久化验证方案.md）**：
 *   - 事务机制【源码+实验】：SQLDelight `db.transaction{}` → sqliter `BEGIN;`（DEFERRED）/ `COMMIT;` / `ROLLBACK;`，
 *     默认 WAL、busy_timeout=5000；读快照过期后的写升级立即抛 SQLITE_BUSY_SNAPSHOT(517)。
 *   - 锁错误分类：[SqliteErrorClassifier]（Apple actual = `AppleSqliteErrorClassifier`，用 sqliter
 *     `SQLiteExceptionErrorCode.errorType`，BUSY_SNAPSHOT 低位 5 → BUSY；不使用 message 匹配）。
 *   - 恢复策略：BUSY → 退出事务（SQLDelight 回滚）→ **重新读取最新行 → 重新计算 → 重试（同一个 MAX_ATTEMPTS 预算）**
 *     → 耗尽返回 `DatabaseBusy(cause)`；LOCKED 不重试 → `DatabaseLocked(cause)`；其余 → `DatabaseError(cause)`。
 *   - 已用真实多连接（两个 NativeSqliteDriver 同文件）验证 Global / Session / 时间异常 / reset / dedupe /
 *     bootstrap 并发不变量（macosArm64，Apple 驱动）；**Android / JVM / iOS Simulator 运行未验证**（本地无
 *     target 或无可用 runtime）；COMMIT 阶段锁失败未构造（WAL 单写者下未观测到）。
 *
 * M2-B-Fix-01 修订（R1.4 设计裁决，见设计文档 §19）：
 * - Fix-02 读口径：readGlobal/readSession 快照缺失 → 默认内存态（revision=0、last_decay_at=now，不写库）；
 *   normal → 按完整 elapsed=max(0, now-last_decay_at) 全量衰减（无 24h 上限、不因 >30d 冻结）；protected →
 *   effective_elapsed=0 冻结返回存值（不提前解除；30d 保护转换 / 72h 自动解除只发生在写事务）。
 * - Fix-03 dedupe：一次 apply 的全部 key 命中 → AlreadyApplied；全部未命中 → 正常写；部分命中 →
 *   PartialDuplicate(existingEventIds, missingKinds)，不写任何状态/事件、不推进 revision。
 * - Fix-04 reset 元数据：kind=reset 强制 phase='system'、source='manual'、dedupe_key=NULL、turn_id=''、decision_id=''
 *   （规则层 CharacterStateRules.effectivePhase/effectiveSource/effectiveDedupeKey/effectiveTurnId/effectiveDecisionId 定义，Repository 层调用；不依赖调用方传参）；reset 仍推进 revision 并写 before/after 全 facet。
 * - Decision-01 自动 bootstrap：applyGlobal/applySession 遇到快照缺失时，同一事务内先建默认快照（revision=1）+ init
 *   事件（snapshot_rev=1），再应用本次请求（revision=2）；无效首次写整体回滚（不留 init 行/事件）并返回 InvalidRequest。
 */
/**
 * M2-D 衔接（同一 db.transaction 内执行的事务收尾摘要，供 BehaviorDecision 原子写入使用）：
 * Repository 在状态写入事务内、写入事件之后、事务返回之前调用 `txFinalizer`；钩子抛出的任何异常都会让
 * 整个事务 ROLLBACK（状态/事件/决策同生共死）。`outcome` ∈ applied / already_applied / partial_duplicate /
 * invalid_request；仅在这些非异常路径调用（bootstrap 无效回滚、CAS 冲突、BUSY 重试等异常路径不调用）。
 */
data class StateTxSummary(
    val scope: String,
    val outcome: String,
    val eventIds: List<String>,
    val invalidCode: String = "",
    val invalidDetail: String = "",
    val missingKinds: List<String> = emptyList(),
) {
    companion object {
        const val APPLIED = "applied"
        const val ALREADY_APPLIED = "already_applied"
        const val PARTIAL_DUPLICATE = "partial_duplicate"
        const val INVALID_REQUEST = "invalid_request"
    }
}

class CharacterStateRepository(
    private val db: RhodesDatabase,
    private val sqliteErrorClassifier: SqliteErrorClassifier = platformSqliteErrorClassifier(),
    private val eventIdGenerator: () -> String = { defaultEventId() },
) {
    private val q get() = db.characterStateQueries
    private val eq get() = db.characterStateEventsQueries
    private val sq get() = db.characterSessionStateQueries

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val emotionListSerializer = ListSerializer(EmotionEntry.serializer())

    // ---------- 行映射 ----------

    private val stateMapper:
        (String, Long, String, Double, Double, Long, Long, Long, Long, Long, Long, Long) -> CharacterState =
        { characterId, schemaVersion, emotionJson, energy, socialBattery, updatedAt, lastDecayAt, revision,
          timeAnomaly, anomalyAnchorAt, anomalyDetectedAt, anomalyDiscardedMs ->
            CharacterState(
                characterId = characterId,
                schemaVersion = schemaVersion,
                emotion = decodeEmotions(emotionJson, "character_state.emotion_json"),
                energy = energy,
                socialBattery = socialBattery,
                updatedAt = updatedAt,
                lastDecayAt = lastDecayAt,
                revision = revision,
                timeAnomaly = timeAnomaly.toInt(),
                anomalyAnchorAt = anomalyAnchorAt,
                anomalyDetectedAt = anomalyDetectedAt,
                anomalyDiscardedMs = anomalyDiscardedMs,
            )
        }

    private val sessionMapper:
        (String, String, Double, String, Long, Long, Long, Long, Long, Long, Long) -> CharacterSessionState =
        { characterId, sessionId, tension, tempEmotionJson, revision, updatedAt, lastDecayAt,
          timeAnomaly, anomalyAnchorAt, anomalyDetectedAt, anomalyDiscardedMs ->
            CharacterSessionState(
                characterId = characterId,
                sessionId = sessionId,
                tension = tension,
                tempEmotion = decodeEmotions(tempEmotionJson, "character_session_state.temp_emotion_json"),
                revision = revision,
                updatedAt = updatedAt,
                lastDecayAt = lastDecayAt,
                timeAnomaly = timeAnomaly.toInt(),
                anomalyAnchorAt = anomalyAnchorAt,
                anomalyDetectedAt = anomalyDetectedAt,
                anomalyDiscardedMs = anomalyDiscardedMs,
            )
        }

    private val eventMapper:
        (Long, String, String?, String, String, String, String, String, String, String, String, String, String, String, Long, Long, Double?, Long) -> CharacterStateEvent =
        { id, eventId, dedupeKey, characterId, sessionId, scope, turnId, phase, kind, source, decisionId, cause,
          beforeJson, afterJson, snapshotRev, decaySpanMs, confidence, createdAt ->
            CharacterStateEvent(
                id = id,
                eventId = eventId,
                dedupeKey = dedupeKey,
                characterId = characterId,
                sessionId = sessionId,
                scope = scope,
                turnId = turnId,
                phase = phase,
                kind = kind,
                source = source,
                decisionId = decisionId,
                cause = cause,
                beforeJson = beforeJson,
                afterJson = afterJson,
                snapshotRev = snapshotRev,
                decaySpanMs = decaySpanMs,
                confidence = confidence,
                createdAt = createdAt,
            )
        }

    private fun decodeEmotions(jsonText: String, field: String): List<EmotionEntry> = try {
        json.decodeFromString(emotionListSerializer, jsonText)
    } catch (t: Throwable) {
        throw StateInvariantException("corrupt $field: ${t.message}")
    }

    private fun encodeEmotions(list: List<EmotionEntry>): String = json.encodeToString(emotionListSerializer, list)

    // ---------- 结果类型 ----------

    sealed interface InitStateResult {
        data class Initialized(val state: CharacterState, val event: CharacterStateEvent) : InitStateResult
        data class AlreadyInitialized(val state: CharacterState) : InitStateResult
        data class DatabaseError(val cause: Throwable) : InitStateResult
        /** SQLite BUSY（含 BUSY_SNAPSHOT）：已做有限重试（最多 MAX_ATTEMPTS 次尝试），重试耗尽后返回；保留原始 cause。 */
        data class DatabaseBusy(val cause: Throwable) : InitStateResult
        /** SQLite LOCKED：不重试（单连接事务模型下属误用/不可恢复），保留原始 cause。 */
        data class DatabaseLocked(val cause: Throwable) : InitStateResult
    }

    sealed interface InitSessionResult {
        data class Initialized(val state: CharacterSessionState, val event: CharacterStateEvent) : InitSessionResult
        data class AlreadyInitialized(val state: CharacterSessionState) : InitSessionResult
        data class DatabaseError(val cause: Throwable) : InitSessionResult
        /** SQLite BUSY（含 BUSY_SNAPSHOT）：已做有限重试（最多 MAX_ATTEMPTS 次尝试），重试耗尽后返回；保留原始 cause。 */
        data class DatabaseBusy(val cause: Throwable) : InitSessionResult
        /** SQLite LOCKED：不重试（单连接事务模型下属误用/不可恢复），保留原始 cause。 */
        data class DatabaseLocked(val cause: Throwable) : InitSessionResult
    }

    data class GlobalStateView(
        val snapshot: CharacterState,
        /** 读时衰减后的内存视图（不写库）。 */
        val decayed: CharacterState,
        val effectiveElapsedMs: Long,
        /** 读时判定：是否处于 protected（含「若此刻写入会进入保护」的判定见 [wouldEnterProtection]）。 */
        val wouldEnterProtection: Boolean,
    )

    data class SessionStateView(
        val snapshot: CharacterSessionState,
        val decayed: CharacterSessionState,
        val effectiveElapsedMs: Long,
        val wouldEnterProtection: Boolean,
    )

    sealed interface ApplyStateResult {
        data class Applied(
            val state: CharacterState,
            val events: List<CharacterStateEvent>,
            val decaySpanMs: Long,
            val enteredProtection: Boolean,
            val autoExitedProtection: Boolean,
            /** Decision-01：本次写入触发了「首次写自动 bootstrap」（同事务建默认快照 + init 事件）。 */
            val bootstrapped: Boolean = false,
        ) : ApplyStateResult

        data class InvalidRequest(val code: String, val detail: String) : ApplyStateResult
        /** 开启自动 bootstrap 后不再返回（保留以兼容未来策略切换）。 */
        data object NotInitialized : ApplyStateResult
        data class AlreadyApplied(val eventIds: List<String>) : ApplyStateResult
        /**
         * Fix-03：部分重复——同一次 apply 的部分 kind dedupe_key 命中、部分未命中。
         * 不写任何状态/事件、不推进 revision；调用方需自行处理（本轮不实现部分补写）。
         */
        data class PartialDuplicate(
            val existingEventIds: List<String>,
            val missingKinds: List<String>,
        ) : ApplyStateResult
        data object Conflict : ApplyStateResult
        data class DatabaseError(val cause: Throwable) : ApplyStateResult
        /** SQLite BUSY（含 BUSY_SNAPSHOT）：已做有限重试（最多 MAX_ATTEMPTS 次尝试），重试耗尽后返回；保留原始 cause。 */
        data class DatabaseBusy(val cause: Throwable) : ApplyStateResult
        /** SQLite LOCKED：不重试（单连接事务模型下属误用/不可恢复），保留原始 cause。 */
        data class DatabaseLocked(val cause: Throwable) : ApplyStateResult
    }

    sealed interface SessionApplyStateResult {
        data class Applied(
            val state: CharacterSessionState,
            val events: List<CharacterStateEvent>,
            val decaySpanMs: Long,
            val enteredProtection: Boolean,
            val autoExitedProtection: Boolean,
            /** Decision-01：本次写入触发了「首次写自动 bootstrap」。 */
            val bootstrapped: Boolean = false,
        ) : SessionApplyStateResult

        data class InvalidRequest(val code: String, val detail: String) : SessionApplyStateResult
        /** 开启自动 bootstrap 后不再返回（保留以兼容未来策略切换）。 */
        data object NotInitialized : SessionApplyStateResult
        data class AlreadyApplied(val eventIds: List<String>) : SessionApplyStateResult
        /** Fix-03：部分重复——不写任何状态/事件、不推进 revision。 */
        data class PartialDuplicate(
            val existingEventIds: List<String>,
            val missingKinds: List<String>,
        ) : SessionApplyStateResult
        data object Conflict : SessionApplyStateResult
        data class DatabaseError(val cause: Throwable) : SessionApplyStateResult
        /** SQLite BUSY（含 BUSY_SNAPSHOT）：已做有限重试（最多 MAX_ATTEMPTS 次尝试），重试耗尽后返回；保留原始 cause。 */
        data class DatabaseBusy(val cause: Throwable) : SessionApplyStateResult
        /** SQLite LOCKED：不重试（单连接事务模型下属误用/不可恢复），保留原始 cause。 */
        data class DatabaseLocked(val cause: Throwable) : SessionApplyStateResult
    }

    sealed interface ConfirmAnomalyExitResult {
        data class Confirmed(
            val discardedDeltaMs: Long,
            val lastDecayAtAfter: Long,
            val anomalyDiscardedMsTotal: Long,
        ) : ConfirmAnomalyExitResult

        data object AlreadyNormal : ConfirmAnomalyExitResult
        data object RefusedClockBehind : ConfirmAnomalyExitResult
        data object NotFound : ConfirmAnomalyExitResult
        data object Conflict : ConfirmAnomalyExitResult
        data class DatabaseError(val cause: Throwable) : ConfirmAnomalyExitResult
        /** SQLite BUSY（含 BUSY_SNAPSHOT）：已做有限重试（最多 MAX_ATTEMPTS 次尝试），重试耗尽后返回；保留原始 cause。 */
        data class DatabaseBusy(val cause: Throwable) : ConfirmAnomalyExitResult
        /** SQLite LOCKED：不重试（单连接事务模型下属误用/不可恢复），保留原始 cause。 */
        data class DatabaseLocked(val cause: Throwable) : ConfirmAnomalyExitResult
    }

    // ---------- 读取（绝不写库） ----------

    fun getStateRow(characterId: String): CharacterState? =
        q.getCharacterState(characterId, stateMapper).executeAsOneOrNull()

    fun getSessionStateRow(characterId: String, sessionId: String): CharacterSessionState? =
        sq.getCharacterSessionState(characterId, sessionId, sessionMapper).executeAsOneOrNull()

    /**
     * 只读读取全局状态 + 内存衰减视图（Fix-02；设计 R1.3.2 §6.3）：
     * - 快照不存在 → 返回默认内存状态（emotion=[]、energy=0.8、social_battery=0.8、revision=0、last_decay_at=now），不写库（Decision-01）；
     * - normal → effective_elapsed = max(0, now - last_decay_at)，**全量**衰减（不使用 24h 物化上限；不因 >30d 冻结）；
     * - protected → effective_elapsed = 0（冻结，返回存值；不提前解除保护——30d 保护转换与 72h 自动解除只发生在写事务）。
     * wouldEnterProtection 仅为诊断（normal 且 elapsed > 30d 时为 true），不影响计算结果。绝不写数据库。
     */
    fun readGlobal(characterId: String, nowMs: Long): GlobalStateView {
        val row = getStateRow(characterId)
        if (row == null) {
            val default = CharacterState(characterId = characterId, updatedAt = nowMs, lastDecayAt = nowMs, revision = 0L)
            return GlobalStateView(snapshot = default, decayed = default, effectiveElapsedMs = 0L, wouldEnterProtection = false)
        }
        if (row.isProtected) {
            return GlobalStateView(snapshot = row, decayed = row, effectiveElapsedMs = 0L, wouldEnterProtection = false)
        }
        val elapsed = CharacterStateDecay.effectiveElapsedMs(nowMs, row.lastDecayAt)
        val would = elapsed > CharacterStateDecay.MAX_PLAUSIBLE_GAP_MS
        return GlobalStateView(
            snapshot = row,
            decayed = CharacterStateDecay.decayGlobal(row, elapsed),
            effectiveElapsedMs = elapsed,
            wouldEnterProtection = would,
        )
    }

    /** 只读读取会话状态 + 内存衰减视图；口径同 [readGlobal]（Fix-02；快照不存在 → 默认内存状态，不写库）。 */
    fun readSession(characterId: String, sessionId: String, nowMs: Long): SessionStateView {
        val row = getSessionStateRow(characterId, sessionId)
        if (row == null) {
            val default = CharacterSessionState(
                characterId = characterId, sessionId = sessionId, updatedAt = nowMs, lastDecayAt = nowMs, revision = 0L,
            )
            return SessionStateView(snapshot = default, decayed = default, effectiveElapsedMs = 0L, wouldEnterProtection = false)
        }
        if (row.isProtected) {
            return SessionStateView(snapshot = row, decayed = row, effectiveElapsedMs = 0L, wouldEnterProtection = false)
        }
        val elapsed = CharacterStateDecay.effectiveElapsedMs(nowMs, row.lastDecayAt)
        val would = elapsed > CharacterStateDecay.MAX_PLAUSIBLE_GAP_MS
        return SessionStateView(
            snapshot = row,
            decayed = CharacterStateDecay.decaySession(row, elapsed),
            effectiveElapsedMs = elapsed,
            wouldEnterProtection = would,
        )
    }

    // ---------- 事件读取 ----------

    fun getEvents(characterId: String, scope: String, sessionId: String = ""): List<CharacterStateEvent> =
        eq.getEventsForScope(characterId, scope, sessionId, eventMapper).executeAsList()

    fun getEventsForRevision(characterId: String, scope: String, sessionId: String, snapshotRev: Long): List<CharacterStateEvent> =
        eq.getEventsForRevision(characterId, scope, sessionId, snapshotRev, eventMapper).executeAsList()

    fun findEventByDedupeKey(dedupeKey: String): CharacterStateEvent? =
        eq.findEventByDedupeKey(dedupeKey, eventMapper).executeAsOneOrNull()

    fun countEvents(characterId: String, scope: String, sessionId: String = ""): Long =
        eq.countEventsForScope(characterId, scope, sessionId).executeAsOne()

    /** 只读一致性检查：快照 vs 事件回放（全局）；未初始化返回 null。 */
    fun verifyGlobalConsistency(characterId: String, nowMs: Long): ReplayOutcome<CharacterState>? {
        val row = getStateRow(characterId) ?: return null
        return CharacterStateReplay.replayGlobal(row, getEvents(characterId, StateScope.GLOBAL), nowMs)
    }

    /** 只读一致性检查：快照 vs 事件回放（会话）；未初始化返回 null。 */
    fun verifySessionConsistency(characterId: String, sessionId: String, nowMs: Long): ReplayOutcome<CharacterSessionState>? {
        val row = getSessionStateRow(characterId, sessionId) ?: return null
        return CharacterStateReplay.replaySession(row, getEvents(characterId, StateScope.SESSION, sessionId), nowMs)
    }

    // ---------- 初始化（状态 + init 事件同一事务原子） ----------

    fun initialize(characterId: String, nowMs: Long): InitStateResult {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            var outcome: InitStateResult? = null
            try {
            db.transaction {
                val inserted = q.insertCharacterStateIfAbsent(
                    characterId, 1L, "[]",
                    CharacterStateDefaults.INITIAL_ENERGY, CharacterStateDefaults.INITIAL_SOCIAL_BATTERY,
                    nowMs, nowMs, 1L, 0L, 0L, 0L, 0L,
                    characterId,
                ).value
                if (inserted != 1L) {
                    val existing = q.getCharacterState(characterId, stateMapper).executeAsOneOrNull()
                        ?: throw StateInvariantException("character_state missing after failed init insert")
                    outcome = InitStateResult.AlreadyInitialized(existing)
                    return@transaction
                }
                val defaults = CharacterStateRules.defaultGlobalFacets()
                val after = CharacterStateEventCodec.encode(defaults, EventKinds.GLOBAL_FACETS.toSet())
                eq.insertStateEvent(
                    eventIdGenerator(), null, characterId, "", StateScope.GLOBAL, "", EventPhase.SYSTEM,
                    EventKinds.INIT, EventSource.SYSTEM, "", "", "{}", after, 1L, 0L, null, nowMs,
                )
                val state = q.getCharacterState(characterId, stateMapper).executeAsOneOrNull()
                    ?: throw StateInvariantException("character_state missing after init insert")
                val event = eq.getEventsForRevision(characterId, StateScope.GLOBAL, "", 1L, eventMapper).executeAsList()
                    .firstOrNull { it.kind == EventKinds.INIT }
                    ?: throw StateInvariantException("init event missing after insert")
                outcome = InitStateResult.Initialized(state, event)
            }
            } catch (e: StateConflictException) {
                // initialize 不使用冲突重试路径（条件 INSERT 冲突意味着已初始化，走 AlreadyInitialized）
                return InitStateResult.DatabaseError(e)
            } catch (e: StateInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                when (sqliteErrorClassifier.classify(e)) {
                    SqliteLockKind.BUSY -> if (attempt < MAX_ATTEMPTS) continue else return InitStateResult.DatabaseBusy(e)
                    SqliteLockKind.LOCKED -> return InitStateResult.DatabaseLocked(e)
                    SqliteLockKind.NONE -> return InitStateResult.DatabaseError(e)
                }
            }
            return outcome ?: throw StateInvariantException("initialize finished without outcome")
        }
        throw StateInvariantException("initialize retry loop exited unexpectedly")
    }

    fun initializeSession(characterId: String, sessionId: String, nowMs: Long): InitSessionResult {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            var outcome: InitSessionResult? = null
            try {
            db.transaction {
                val inserted = sq.insertCharacterSessionStateIfAbsent(
                    characterId, sessionId, CharacterStateDefaults.TENSION_DEFAULT, "[]",
                    1L, nowMs, nowMs, 0L, 0L, 0L, 0L,
                    characterId, sessionId,
                ).value
                if (inserted != 1L) {
                    val existing = sq.getCharacterSessionState(characterId, sessionId, sessionMapper).executeAsOneOrNull()
                        ?: throw StateInvariantException("character_session_state missing after failed init insert")
                    outcome = InitSessionResult.AlreadyInitialized(existing)
                    return@transaction
                }
                val defaults = CharacterStateRules.defaultSessionFacets()
                val after = CharacterStateEventCodec.encode(defaults, EventKinds.SESSION_FACETS.toSet())
                eq.insertStateEvent(
                    eventIdGenerator(), null, characterId, sessionId, StateScope.SESSION, "", EventPhase.SYSTEM,
                    EventKinds.INIT, EventSource.SYSTEM, "", "", "{}", after, 1L, 0L, null, nowMs,
                )
                val state = sq.getCharacterSessionState(characterId, sessionId, sessionMapper).executeAsOneOrNull()
                    ?: throw StateInvariantException("character_session_state missing after init insert")
                val event = eq.getEventsForRevision(characterId, StateScope.SESSION, sessionId, 1L, eventMapper).executeAsList()
                    .firstOrNull { it.kind == EventKinds.INIT }
                    ?: throw StateInvariantException("session init event missing after insert")
                outcome = InitSessionResult.Initialized(state, event)
            }
            } catch (e: StateInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                when (sqliteErrorClassifier.classify(e)) {
                    SqliteLockKind.BUSY -> if (attempt < MAX_ATTEMPTS) continue else return InitSessionResult.DatabaseBusy(e)
                    SqliteLockKind.LOCKED -> return InitSessionResult.DatabaseLocked(e)
                    SqliteLockKind.NONE -> return InitSessionResult.DatabaseError(e)
                }
            }
            return outcome ?: throw StateInvariantException("initializeSession finished without outcome")
        }
        throw StateInvariantException("initializeSession retry loop exited unexpectedly")
    }

    // ---------- 全局状态写入 ----------

    private fun isResetOnly(requests: List<StateChangeRequest>): Boolean {
        val merged = CharacterStateRules.mergeRequests(requests)
        return merged.size == 1 && merged[0].kind == EventKinds.RESET
    }

    /**
     * 写全局状态变更（delta 语义）：物化衰减 + 应用 delta + 写快照 + 写事件，同事务。
     *
     * - Decision-01（自动 bootstrap）：快照不存在时，在**同一事务**先建默认快照（revision=1、last_decay_at=now）并写
     *   `kind='init'` 事件（snapshot_rev=1），再应用本次请求（revision=2、写事件）。无效请求抛出内部
     *   [StateBootstrapInvalidException] 使整个事务回滚（不留下 init 行/事件），外层转成 InvalidRequest。
     * - Fix-03（dedupe）：全部 key 命中 → AlreadyApplied；全部未命中 → 正常写；**部分命中** →
     *   [ApplyStateResult.PartialDuplicate]（不写任何状态/事件、不推进 revision）。
     * - Fix-04（reset 元数据）：kind=reset 时强制 phase='system'、source='manual'（归一化，不依赖调用方传参）、
     *   dedupe_key 恒为 NULL（不参与 turn 去重）；reset 仍推进 revision、仍写 before/after 全 facet。
     * - 条件 UPDATE 校验 revision + time_anomaly + last_decay_at + anomaly_anchor_at；0 行 → 回滚重读重算，最多 2 次尝试；
     *   耗尽 → [ApplyStateResult.Conflict]；其它异常保留 cause 返回 [ApplyStateResult.DatabaseError]。
     */
    fun applyGlobal(
        characterId: String,
        requests: List<StateChangeRequest>,
        nowMs: Long,
        phase: String = EventPhase.PRE,
        turnId: String = "",
        source: String = EventSource.RULE,
        decisionId: String = "",
        cause: String = "",
        /** M2-D：与本次状态写入同一事务执行的收尾钩子（null=旧行为不变）；异常→整事务回滚。 */
        txFinalizer: ((StateTxSummary) -> Unit)? = null,
        /**
         * M2-D-Review-01：本次调用的最大尝试次数（默认 [MAX_ATTEMPTS]=2，保持 M2-B/M2-C 既有行为）。
         * Coordinator 传入 1：禁止 Repository 用旧请求内部重试，冲突/BUSY 立即返回给 Coordinator，
         * 由 Coordinator 重新读取最新状态、重新执行 BehaviorEngine + StateUpdater 后再试。
         */
        maxAttempts: Int = MAX_ATTEMPTS,
    ): ApplyStateResult {
        if (maxAttempts < 1) throw StateInvariantException("maxAttempts must be >= 1, got $maxAttempts")
        if (phase !in EventPhase.ALL) return ApplyStateResult.InvalidRequest("INVALID_PHASE", "phase=$phase")
        if (source !in EventSource.ALL) return ApplyStateResult.InvalidRequest("INVALID_SOURCE", "source=$source")
        val resetOnly = isResetOnly(requests)
        val effPhase = if (resetOnly) EventPhase.SYSTEM else phase
        val effSource = if (resetOnly) EventSource.MANUAL else source
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            var outcome: ApplyStateResult? = null
            try {
                db.transaction {
                    var row = q.getCharacterState(characterId, stateMapper).executeAsOneOrNull()
                    var bootstrapped = false
                    // Decision-01：首次写自动 bootstrap（默认快照 revision=1 + init 事件，同事务）
                    if (row == null) {
                        val inserted = q.insertCharacterStateIfAbsent(
                            characterId, 1L, "[]",
                            CharacterStateDefaults.INITIAL_ENERGY, CharacterStateDefaults.INITIAL_SOCIAL_BATTERY,
                            nowMs, nowMs, 1L, 0L, 0L, 0L, 0L,
                            characterId,
                        ).value
                        if (inserted == 1L) {
                            eq.insertStateEvent(
                                eventIdGenerator(), null, characterId, "", StateScope.GLOBAL, "", EventPhase.SYSTEM,
                                EventKinds.INIT, EventSource.SYSTEM, "", "", "{}",
                                CharacterStateEventCodec.encode(CharacterStateRules.defaultGlobalFacets(), EventKinds.GLOBAL_FACETS.toSet()),
                                1L, 0L, null, nowMs,
                            )
                            bootstrapped = true
                        }
                        row = q.getCharacterState(characterId, stateMapper).executeAsOneOrNull()
                            ?: throw StateInvariantException("character_state missing after bootstrap insert")
                    }
                    // ---- dedupe（Fix-03：区分全部命中 / 全部未命中 / 部分命中；reset 的 dedupe_key 恒 NULL）----
                    val mergedKinds = CharacterStateRules.mergeRequests(requests).map { it.kind }
                    val existingIds = ArrayList<String>()
                    val missingKinds = ArrayList<String>()
                    for (kind in mergedKinds) {
                        val key = CharacterStateRules.effectiveDedupeKey(StateScope.GLOBAL, characterId, "", turnId, phase, kind)
                        val ev = key?.let { eq.findEventByDedupeKey(it, eventMapper).executeAsOneOrNull() }
                        if (ev != null) existingIds.add(ev.eventId) else missingKinds.add(kind)
                    }
                    if (bootstrapped && existingIds.isNotEmpty()) {
                        throw StateInvariantException("dedupe hit while character_state row was missing (events without snapshot)")
                    }
                    if (existingIds.isNotEmpty() && missingKinds.isEmpty()) {
                        outcome = ApplyStateResult.AlreadyApplied(existingIds)
                        txFinalizer?.invoke(StateTxSummary(StateScope.GLOBAL, StateTxSummary.ALREADY_APPLIED, existingIds))
                        return@transaction
                    }
                    if (existingIds.isNotEmpty()) {
                        outcome = ApplyStateResult.PartialDuplicate(existingEventIds = existingIds, missingKinds = missingKinds)
                        txFinalizer?.invoke(StateTxSummary(StateScope.GLOBAL, StateTxSummary.PARTIAL_DUPLICATE, existingIds, missingKinds = missingKinds))
                        return@transaction
                    }
                    // ---- 时间与保护判定（全部基于本次事务内读取的最新 row 重新计算） ----
                    val wasProtected = row.isProtected
                    var base = row
                    var span = 0L
                    var entered = false
                    var autoExited = false
                    if (wasProtected) {
                        val anchor = row.anomalyAnchorAt
                        if (nowMs >= anchor && nowMs - anchor <= CharacterStateDecay.ANOMALY_GAP_MS) {
                            autoExited = true
                            base = row.copy(timeAnomaly = 0, anomalyAnchorAt = 0, anomalyDetectedAt = 0)
                            val elapsed = CharacterStateDecay.effectiveElapsedMs(nowMs, base.lastDecayAt)
                            span = minOf(elapsed, CharacterStateDecay.DECAY_STEP_MS)
                        }
                    } else {
                        val elapsed = CharacterStateDecay.effectiveElapsedMs(nowMs, row.lastDecayAt)
                        if (elapsed > CharacterStateDecay.MAX_PLAUSIBLE_GAP_MS) {
                            entered = true
                            span = 0L
                        } else {
                            span = minOf(elapsed, CharacterStateDecay.DECAY_STEP_MS)
                        }
                    }
                    val decayed = CharacterStateDecay.decayGlobal(base, span)
                    val plan = CharacterStateRules.planGlobal(CharacterStateEventCodec.facetsOfGlobal(decayed), requests, nowMs)
                    if (plan is CharacterStateRules.PlanResult.Invalid) {
                        // 首次写（bootstrap）无效：抛异常回滚刚写入的 init 行/事件，外层转 InvalidRequest
                        if (bootstrapped) throw StateBootstrapInvalidException(plan.code, plan.detail)
                        outcome = ApplyStateResult.InvalidRequest(plan.code, plan.detail)
                        txFinalizer?.invoke(StateTxSummary(StateScope.GLOBAL, StateTxSummary.INVALID_REQUEST, emptyList(), plan.code, plan.detail))
                        return@transaction
                    }
                    plan as CharacterStateRules.PlanResult.Ok
                    val afterFacets = plan.facetsAfter
                    val newRevision = row.revision + 1L
                    val newLastDecayAt = when {
                        entered -> row.lastDecayAt
                        wasProtected && !autoExited -> row.lastDecayAt
                        else -> base.lastDecayAt + span
                    }
                    val newState = decayed.copy(
                        emotion = (afterFacets.getValue(Facets.EMOTION) as FacetValue.EmotionList).entries,
                        energy = (afterFacets.getValue(Facets.ENERGY) as FacetValue.Num).value,
                        socialBattery = (afterFacets.getValue(Facets.SOCIAL_BATTERY) as FacetValue.Num).value,
                        updatedAt = nowMs,
                        lastDecayAt = newLastDecayAt,
                        revision = newRevision,
                        timeAnomaly = when {
                            entered -> CharacterStateDefaults.PROTECTED
                            wasProtected && !autoExited -> CharacterStateDefaults.PROTECTED
                            else -> CharacterStateDefaults.NORMAL
                        },
                        anomalyAnchorAt = when {
                            entered -> row.lastDecayAt
                            wasProtected && !autoExited -> row.anomalyAnchorAt
                            else -> 0L
                        },
                        anomalyDetectedAt = when {
                            entered -> nowMs
                            wasProtected && !autoExited -> row.anomalyDetectedAt
                            else -> 0L
                        },
                        anomalyDiscardedMs = row.anomalyDiscardedMs,
                    )
                    val updated = q.updateCharacterStateGuarded(
                        encodeEmotions(newState.emotion),
                        newState.energy,
                        newState.socialBattery,
                        newState.updatedAt,
                        newState.lastDecayAt,
                        newState.revision,
                        newState.timeAnomaly.toLong(),
                        newState.anomalyAnchorAt,
                        newState.anomalyDetectedAt,
                        newState.anomalyDiscardedMs,
                        characterId,
                        row.revision,
                        row.timeAnomaly.toLong(),
                        row.lastDecayAt,
                        row.anomalyAnchorAt,
                    ).value
                    if (updated != 1L) throw StateConflictException("updateCharacterStateGuarded: rows=$updated, want 1")
                    for (ev in plan.events) {
                        val keys = ev.after.keys
                        eq.insertStateEvent(
                            eventIdGenerator(),
                            CharacterStateRules.effectiveDedupeKey(StateScope.GLOBAL, characterId, "", CharacterStateRules.effectiveTurnId(ev.kind, turnId), effPhase, ev.kind),
                            characterId, "", StateScope.GLOBAL, CharacterStateRules.effectiveTurnId(ev.kind, turnId),
                            CharacterStateRules.effectivePhase(ev.kind, effPhase), ev.kind,
                            CharacterStateRules.effectiveSource(ev.kind, effSource),
                            CharacterStateRules.effectiveDecisionId(ev.kind, decisionId),
                            ev.cause.ifBlank { cause },
                            CharacterStateEventCodec.encode(ev.before, keys),
                            CharacterStateEventCodec.encode(ev.after, keys),
                            newRevision, span, ev.confidence, nowMs,
                        )
                    }
                    val appliedEvents = eq.getEventsForRevision(characterId, StateScope.GLOBAL, "", newRevision, eventMapper).executeAsList()
                    outcome = ApplyStateResult.Applied(
                        newState,
                        appliedEvents,
                        span, entered, autoExited, bootstrapped,
                    )
                    txFinalizer?.invoke(StateTxSummary(StateScope.GLOBAL, StateTxSummary.APPLIED, appliedEvents.map { it.eventId }))
                }
            } catch (e: StateBootstrapInvalidException) {
                // init 行/事件已随事务回滚；无效请求不留下任何数据
                return ApplyStateResult.InvalidRequest(e.code, e.detail)
            } catch (e: StateConflictException) {
                if (attempt < maxAttempts) continue else return ApplyStateResult.Conflict
            } catch (e: StateInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                when (sqliteErrorClassifier.classify(e)) {
                    SqliteLockKind.BUSY -> if (attempt < maxAttempts) continue else return ApplyStateResult.DatabaseBusy(e)
                    SqliteLockKind.LOCKED -> return ApplyStateResult.DatabaseLocked(e)
                    SqliteLockKind.NONE -> return ApplyStateResult.DatabaseError(e)
                }
            }
            return outcome ?: throw StateInvariantException("applyGlobal finished without outcome")
        }
        return ApplyStateResult.Conflict
    }

    // ---------- 会话状态写入 ----------

    /**
     * 写会话状态变更（delta 语义）：同 [applyGlobal] 的事务/条件更新/重试/bootstrap/dedupe/reset 规则（scope=session）。
     */
    fun applySession(
        characterId: String,
        sessionId: String,
        requests: List<StateChangeRequest>,
        nowMs: Long,
        phase: String = EventPhase.PRE,
        turnId: String = "",
        source: String = EventSource.RULE,
        decisionId: String = "",
        cause: String = "",
        /** M2-D：与本次状态写入同一事务执行的收尾钩子（null=旧行为不变）；异常→整事务回滚。 */
        txFinalizer: ((StateTxSummary) -> Unit)? = null,
        /** M2-D-Review-01：最大尝试次数（默认 [MAX_ATTEMPTS]=2）；Coordinator 传 1，禁止旧请求内部重试。 */
        maxAttempts: Int = MAX_ATTEMPTS,
    ): SessionApplyStateResult {
        if (maxAttempts < 1) throw StateInvariantException("maxAttempts must be >= 1, got $maxAttempts")
        if (sessionId.isBlank()) return SessionApplyStateResult.InvalidRequest("INVALID_SESSION", "sessionId is blank")
        if (phase !in EventPhase.ALL) return SessionApplyStateResult.InvalidRequest("INVALID_PHASE", "phase=$phase")
        if (source !in EventSource.ALL) return SessionApplyStateResult.InvalidRequest("INVALID_SOURCE", "source=$source")
        val resetOnly = isResetOnly(requests)
        val effPhase = if (resetOnly) EventPhase.SYSTEM else phase
        val effSource = if (resetOnly) EventSource.MANUAL else source
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            var outcome: SessionApplyStateResult? = null
            try {
                db.transaction {
                    var row = sq.getCharacterSessionState(characterId, sessionId, sessionMapper).executeAsOneOrNull()
                    var bootstrapped = false
                    if (row == null) {
                        val inserted = sq.insertCharacterSessionStateIfAbsent(
                            characterId, sessionId, CharacterStateDefaults.TENSION_DEFAULT, "[]",
                            1L, nowMs, nowMs, 0L, 0L, 0L, 0L,
                            characterId, sessionId,
                        ).value
                        if (inserted == 1L) {
                            eq.insertStateEvent(
                                eventIdGenerator(), null, characterId, sessionId, StateScope.SESSION, "", EventPhase.SYSTEM,
                                EventKinds.INIT, EventSource.SYSTEM, "", "", "{}",
                                CharacterStateEventCodec.encode(CharacterStateRules.defaultSessionFacets(), EventKinds.SESSION_FACETS.toSet()),
                                1L, 0L, null, nowMs,
                            )
                            bootstrapped = true
                        }
                        row = sq.getCharacterSessionState(characterId, sessionId, sessionMapper).executeAsOneOrNull()
                            ?: throw StateInvariantException("character_session_state missing after bootstrap insert")
                    }
                    val mergedKinds = CharacterStateRules.mergeRequests(requests).map { it.kind }
                    val existingIds = ArrayList<String>()
                    val missingKinds = ArrayList<String>()
                    for (kind in mergedKinds) {
                        val key = CharacterStateRules.effectiveDedupeKey(StateScope.SESSION, characterId, sessionId, turnId, phase, kind)
                        val ev = key?.let { eq.findEventByDedupeKey(it, eventMapper).executeAsOneOrNull() }
                        if (ev != null) existingIds.add(ev.eventId) else missingKinds.add(kind)
                    }
                    if (bootstrapped && existingIds.isNotEmpty()) {
                        throw StateInvariantException("dedupe hit while character_session_state row was missing")
                    }
                    if (existingIds.isNotEmpty() && missingKinds.isEmpty()) {
                        outcome = SessionApplyStateResult.AlreadyApplied(existingIds)
                        txFinalizer?.invoke(StateTxSummary(StateScope.SESSION, StateTxSummary.ALREADY_APPLIED, existingIds))
                        return@transaction
                    }
                    if (existingIds.isNotEmpty()) {
                        outcome = SessionApplyStateResult.PartialDuplicate(existingEventIds = existingIds, missingKinds = missingKinds)
                        txFinalizer?.invoke(StateTxSummary(StateScope.SESSION, StateTxSummary.PARTIAL_DUPLICATE, existingIds, missingKinds = missingKinds))
                        return@transaction
                    }
                    val wasProtected = row.isProtected
                    var base = row
                    var span = 0L
                    var entered = false
                    var autoExited = false
                    if (wasProtected) {
                        val anchor = row.anomalyAnchorAt
                        if (nowMs >= anchor && nowMs - anchor <= CharacterStateDecay.ANOMALY_GAP_MS) {
                            autoExited = true
                            base = row.copy(timeAnomaly = 0, anomalyAnchorAt = 0, anomalyDetectedAt = 0)
                            val elapsed = CharacterStateDecay.effectiveElapsedMs(nowMs, base.lastDecayAt)
                            span = minOf(elapsed, CharacterStateDecay.DECAY_STEP_MS)
                        }
                    } else {
                        val elapsed = CharacterStateDecay.effectiveElapsedMs(nowMs, row.lastDecayAt)
                        if (elapsed > CharacterStateDecay.MAX_PLAUSIBLE_GAP_MS) {
                            entered = true
                            span = 0L
                        } else {
                            span = minOf(elapsed, CharacterStateDecay.DECAY_STEP_MS)
                        }
                    }
                    val decayed = CharacterStateDecay.decaySession(base, span)
                    val plan = CharacterStateRules.planSession(CharacterStateEventCodec.facetsOfSession(decayed), requests, nowMs)
                    if (plan is CharacterStateRules.PlanResult.Invalid) {
                        if (bootstrapped) throw StateBootstrapInvalidException(plan.code, plan.detail)
                        outcome = SessionApplyStateResult.InvalidRequest(plan.code, plan.detail)
                        txFinalizer?.invoke(StateTxSummary(StateScope.SESSION, StateTxSummary.INVALID_REQUEST, emptyList(), plan.code, plan.detail))
                        return@transaction
                    }
                    plan as CharacterStateRules.PlanResult.Ok
                    val afterFacets = plan.facetsAfter
                    val newRevision = row.revision + 1L
                    val newLastDecayAt = when {
                        entered -> row.lastDecayAt
                        wasProtected && !autoExited -> row.lastDecayAt
                        else -> base.lastDecayAt + span
                    }
                    val newState = decayed.copy(
                        tension = (afterFacets.getValue(Facets.TENSION) as FacetValue.Num).value,
                        tempEmotion = (afterFacets.getValue(Facets.TEMP_EMOTION) as FacetValue.EmotionList).entries,
                        revision = newRevision,
                        updatedAt = nowMs,
                        lastDecayAt = newLastDecayAt,
                        timeAnomaly = when {
                            entered -> CharacterStateDefaults.PROTECTED
                            wasProtected && !autoExited -> CharacterStateDefaults.PROTECTED
                            else -> CharacterStateDefaults.NORMAL
                        },
                        anomalyAnchorAt = when {
                            entered -> row.lastDecayAt
                            wasProtected && !autoExited -> row.anomalyAnchorAt
                            else -> 0L
                        },
                        anomalyDetectedAt = when {
                            entered -> nowMs
                            wasProtected && !autoExited -> row.anomalyDetectedAt
                            else -> 0L
                        },
                        anomalyDiscardedMs = row.anomalyDiscardedMs,
                    )
                    val updated = sq.updateCharacterSessionStateGuarded(
                        newState.tension,
                        encodeEmotions(newState.tempEmotion),
                        newState.revision,
                        newState.updatedAt,
                        newState.lastDecayAt,
                        newState.timeAnomaly.toLong(),
                        newState.anomalyAnchorAt,
                        newState.anomalyDetectedAt,
                        newState.anomalyDiscardedMs,
                        characterId,
                        sessionId,
                        row.revision,
                        row.timeAnomaly.toLong(),
                        row.lastDecayAt,
                        row.anomalyAnchorAt,
                    ).value
                    if (updated != 1L) throw StateConflictException("updateCharacterSessionStateGuarded: rows=$updated, want 1")
                    for (ev in plan.events) {
                        val keys = ev.after.keys
                        eq.insertStateEvent(
                            eventIdGenerator(),
                            CharacterStateRules.effectiveDedupeKey(StateScope.SESSION, characterId, sessionId, CharacterStateRules.effectiveTurnId(ev.kind, turnId), effPhase, ev.kind),
                            characterId, sessionId, StateScope.SESSION, CharacterStateRules.effectiveTurnId(ev.kind, turnId),
                            CharacterStateRules.effectivePhase(ev.kind, effPhase), ev.kind,
                            CharacterStateRules.effectiveSource(ev.kind, effSource),
                            CharacterStateRules.effectiveDecisionId(ev.kind, decisionId),
                            ev.cause.ifBlank { cause },
                            CharacterStateEventCodec.encode(ev.before, keys),
                            CharacterStateEventCodec.encode(ev.after, keys),
                            newRevision, span, ev.confidence, nowMs,
                        )
                    }
                    val appliedEvents = eq.getEventsForRevision(characterId, StateScope.SESSION, sessionId, newRevision, eventMapper).executeAsList()
                    outcome = SessionApplyStateResult.Applied(
                        newState,
                        appliedEvents,
                        span, entered, autoExited, bootstrapped,
                    )
                    txFinalizer?.invoke(StateTxSummary(StateScope.SESSION, StateTxSummary.APPLIED, appliedEvents.map { it.eventId }))
                }
            } catch (e: StateBootstrapInvalidException) {
                return SessionApplyStateResult.InvalidRequest(e.code, e.detail)
            } catch (e: StateConflictException) {
                if (attempt < maxAttempts) continue else return SessionApplyStateResult.Conflict
            } catch (e: StateInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                when (sqliteErrorClassifier.classify(e)) {
                    SqliteLockKind.BUSY -> if (attempt < maxAttempts) continue else return SessionApplyStateResult.DatabaseBusy(e)
                    SqliteLockKind.LOCKED -> return SessionApplyStateResult.DatabaseLocked(e)
                    SqliteLockKind.NONE -> return SessionApplyStateResult.DatabaseError(e)
                }
            }
            return outcome ?: throw StateInvariantException("applySession finished without outcome")
        }
        return SessionApplyStateResult.Conflict
    }

    // ---------- 时间异常保护：用户确认解除（路径 2，纯元数据） ----------

    /**
     * 用户确认解除时间异常保护（路径 2）。sessionId == null 表示全局 character_state，否则会话级。
     * 规则（R1.3.1 / R1.3.2）：
     * - `time_anomaly != 1` → AlreadyNormal（no-op）；
     * - `now < last_decay_at` → RefusedClockBehind（拒绝，所有字段不变；禁止 max() 绕过）；
     * - 否则：清 time_anomaly/anomaly_anchor_at/anomaly_detected_at；`anomaly_discarded_ms += now - last_decay_at`；
     *   `last_decay_at = now`；**不推进 revision、不写事件、不改 facet、不改 updated_at**；
     * - 条件 UPDATE（含 revision/time_anomaly=1/last_decay_at 原值）；0 行 → 回滚重试（最多 2 次尝试），耗尽 → Conflict；
     *   重复确认 → AlreadyNormal（幂等，不重复累计 discarded）。
     */
    fun confirmTimeAnomalyExit(characterId: String, sessionId: String? = null, nowMs: Long): ConfirmAnomalyExitResult {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            var outcome: ConfirmAnomalyExitResult? = null
            try {
                db.transaction {
                    if (sessionId == null) {
                        val row = q.getCharacterState(characterId, stateMapper).executeAsOneOrNull()
                        if (row == null) {
                            outcome = ConfirmAnomalyExitResult.NotFound
                            return@transaction
                        }
                        if (!row.isProtected) {
                            outcome = ConfirmAnomalyExitResult.AlreadyNormal
                            return@transaction
                        }
                        if (nowMs < row.lastDecayAt) {
                            outcome = ConfirmAnomalyExitResult.RefusedClockBehind
                            return@transaction
                        }
                        val delta = nowMs - row.lastDecayAt
                        val rows = q.confirmCharacterTimeAnomalyExit(delta, nowMs, characterId, row.revision, row.lastDecayAt).value
                        if (rows != 1L) throw StateConflictException("confirmCharacterTimeAnomalyExit: rows=$rows, want 1")
                        outcome = ConfirmAnomalyExitResult.Confirmed(
                            discardedDeltaMs = delta,
                            lastDecayAtAfter = nowMs,
                            anomalyDiscardedMsTotal = row.anomalyDiscardedMs + delta,
                        )
                    } else {
                        val row = sq.getCharacterSessionState(characterId, sessionId, sessionMapper).executeAsOneOrNull()
                        if (row == null) {
                            outcome = ConfirmAnomalyExitResult.NotFound
                            return@transaction
                        }
                        if (!row.isProtected) {
                            outcome = ConfirmAnomalyExitResult.AlreadyNormal
                            return@transaction
                        }
                        if (nowMs < row.lastDecayAt) {
                            outcome = ConfirmAnomalyExitResult.RefusedClockBehind
                            return@transaction
                        }
                        val delta = nowMs - row.lastDecayAt
                        val rows = sq.confirmCharacterSessionTimeAnomalyExit(
                            delta, nowMs, characterId, sessionId, row.revision, row.lastDecayAt,
                        ).value
                        if (rows != 1L) throw StateConflictException("confirmCharacterSessionTimeAnomalyExit: rows=$rows, want 1")
                        outcome = ConfirmAnomalyExitResult.Confirmed(
                            discardedDeltaMs = delta,
                            lastDecayAtAfter = nowMs,
                            anomalyDiscardedMsTotal = row.anomalyDiscardedMs + delta,
                        )
                    }
                }
            } catch (e: StateConflictException) {
                if (attempt < MAX_ATTEMPTS) continue else return ConfirmAnomalyExitResult.Conflict
            } catch (e: StateInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                when (sqliteErrorClassifier.classify(e)) {
                    SqliteLockKind.BUSY -> if (attempt < MAX_ATTEMPTS) continue else return ConfirmAnomalyExitResult.DatabaseBusy(e)
                    SqliteLockKind.LOCKED -> return ConfirmAnomalyExitResult.DatabaseLocked(e)
                    SqliteLockKind.NONE -> return ConfirmAnomalyExitResult.DatabaseError(e)
                }
            }
            return outcome ?: throw StateInvariantException("confirmTimeAnomalyExit finished without outcome")
        }
        return ConfirmAnomalyExitResult.Conflict
    }

    companion object {
        /** 总尝试次数上限 = 2（首次 + 最多 1 次重试）；仅 [StateConflictException] 消耗重试。 */
        const val MAX_ATTEMPTS: Int = 2

        private const val HEX = "0123456789abcdef"

        /** 事件 ID（evt_ + 24 hex；使用 kotlin.random + 时间；测试可注入 eventIdGenerator 覆盖）。 */
        fun defaultEventId(): String {
            val bytes = Random.nextBytes(12)
            val sb = StringBuilder("evt_")
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
            return sb.toString()
        }
    }
}

/** 可识别、可重试的冲突（条件 UPDATE 受影响行数不符 → 事务回滚重读重算）。 */
internal class StateConflictException(message: String) : Exception(message)

/** 首次写 bootstrap 时请求非法：抛出以回滚刚建立的 init 行/事件（不可重试，不吞）。 */
internal class StateBootstrapInvalidException(val code: String, val detail: String) : Exception("$code: $detail")

/** 不变量违背（如插入后读不到行、存储 JSON 损坏）：不重试、不吞，原样向上抛出。 */
internal class StateInvariantException(message: String) : IllegalStateException(message)
