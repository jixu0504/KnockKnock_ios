package com.rhodes.privatechat.shared.domain.chat.group

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.model.ChatSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * M2-F-03 · 临时群生命周期与应用层策略（统一入口，替代分散的 `startsWith("tmpgroup_")` 判断与裸清理）。
 *
 * 设计依据：M2-F-01 技术债审计 P3-03（临时群 session-only 状态与隐私隔离）。
 *
 * 当前不新增 Schema/Migration：
 * - 识别：`tmpgroup_` 前缀（与既有 [TempGroupIds] 同源；`group_`/`session_` 永不命中）。
 * - 生命周期：会话行存在即未结束；`lastTime` 作为最后活跃时间；`nowMs - lastTime > ttlMs` 视为过期。
 *   会话行删除（既有 deleteTempGroup 语义）= 已结束（ENDED）。`lastTime <= 0` 视为无时间信息、按活跃处理（兼容旧数据）。
 * - 策略：临时群 Persona 只有 session-only：仅允许写 `character_session_state` 与 session scope 的
 *   BehaviorDecision/Session 事件；不写 `character_state`（global 快照）；不注入私聊可选来源。
 * - 清理：只清除该临时群 sessionId 精确匹配的 session state / session events / session decisions；
 *   支持 dry-run、单 session 事务原子、幂等重复执行、过期批量扫描；绝不触碰 global 状态/事件/决策/Definition/私聊记忆。
 *
 * 未来若需要持久 TTL/owner/visibility/endedAt 审计或跨设备恢复，需另立 Migration 评审（见 M2-F-01 §14）。
 */
object TempGroupLifecycle {

    /** 默认 TTL：以最后活跃时间为基准 24 小时。可由调用方显式覆盖（测试/产品配置）。 */
    const val DEFAULT_TTL_MS: Long = 86_400_000L

    const val STATE_NOT_TEMP_GROUP: String = "not_temp_group"
    const val STATE_ACTIVE: String = "active"
    const val STATE_EXPIRED: String = "expired"
    const val STATE_ENDED: String = "ended"

    /** 临时群 Persona 写入策略（不可变；始终 session-only，禁止写 global）。 */
    data class PersonaPolicy(
        val sessionOnly: Boolean = true,
        val writesGlobalState: Boolean = false,
        val allowPrivateOptionalSources: Boolean = false,
    )

    data class Status(
        val sessionId: String,
        val isTempGroup: Boolean,
        val state: String,
        val sessionExists: Boolean,
        val lastActivityAt: Long,
        val ttlMs: Long,
        val ageMs: Long?,
        val policy: PersonaPolicy = PersonaPolicy(),
    ) {
        val isActive: Boolean get() = state == STATE_ACTIVE
    }

    fun isTempGroup(sessionId: String): Boolean = TempGroupIds.isTempGroup(sessionId)

    fun status(
        sessionId: String,
        session: ChatSession?,
        nowMs: Long,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): Status = status(
        sessionId = sessionId,
        sessionExists = session != null && session.id == sessionId,
        lastActivityAt = session?.lastTime ?: 0L,
        nowMs = nowMs,
        ttlMs = ttlMs,
    )

    fun status(
        sessionId: String,
        sessionExists: Boolean,
        lastActivityAt: Long,
        nowMs: Long,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): Status {
        if (!isTempGroup(sessionId)) {
            return Status(sessionId, isTempGroup = false, state = STATE_NOT_TEMP_GROUP, sessionExists, lastActivityAt, ttlMs, null)
        }
        if (!sessionExists) {
            return Status(sessionId, isTempGroup = true, state = STATE_ENDED, sessionExists = false, lastActivityAt, ttlMs, null)
        }
        val age = if (lastActivityAt > 0L) (nowMs - lastActivityAt).coerceAtLeast(0L) else null
        val expired = age != null && age > ttlMs
        return Status(
            sessionId = sessionId,
            isTempGroup = true,
            state = if (expired) STATE_EXPIRED else STATE_ACTIVE,
            sessionExists = true,
            lastActivityAt = lastActivityAt,
            ttlMs = ttlMs,
            ageMs = age,
        )
    }

    fun allowsPersonaHooks(status: Status): Boolean = status.isTempGroup && status.isActive

    fun policyFor(status: Status): PersonaPolicy = status.policy
}

/** 单次临时群 session-only 清理报告（安全审计字段；不含 Prompt/私人内容/异常 message）。 */
data class TempGroupCleanupReport(
    val sessionId: String,
    val state: String,
    val dryRun: Boolean,
    val eligible: Boolean,
    val reason: String,
    val countedStateRows: Long,
    val countedEventRows: Long,
    val countedDecisionRows: Long,
    val deletedStateRows: Long,
    val deletedEventRows: Long,
    val deletedDecisionRows: Long,
) {
    val hadData: Boolean get() = countedStateRows > 0 || countedEventRows > 0 || countedDecisionRows > 0
    val deletedAny: Boolean get() = deletedStateRows > 0 || deletedEventRows > 0 || deletedDecisionRows > 0
    val globalRowsTouched: Boolean get() = false

    fun auditLine(): String =
        "temp_group_cleanup session=$sessionId state=$state dryRun=$dryRun eligible=$eligible reason=$reason " +
            "counted(state=$countedStateRows,events=$countedEventRows,decisions=$countedDecisionRows) " +
            "deleted(state=$deletedStateRows,events=$deletedEventRows,decisions=$deletedDecisionRows)"
}

data class TempGroupSweepReport(
    val nowMs: Long,
    val ttlMs: Long,
    val dryRun: Boolean,
    val cleaned: List<TempGroupCleanupReport>,
    val skippedActive: List<String>,
    val skippedNotTemp: List<String>,
) {
    val totalCountedStateRows: Long get() = cleaned.sumOf { it.countedStateRows }
    val totalCountedEventRows: Long get() = cleaned.sumOf { it.countedEventRows }
    val totalCountedDecisionRows: Long get() = cleaned.sumOf { it.countedDecisionRows }
    val totalDeletedRows: Long get() = cleaned.sumOf { it.deletedStateRows + it.deletedEventRows + it.deletedDecisionRows }
}

/**
 * 临时群生命周期清理服务（真实 SQLDelight 数据库；只读状态 + 受控清理）。
 * 不写任何 global/private 数据；不修改 chat_sessions 行（会话结束由既有删除流程负责）。
 */
class TempGroupLifecycleService(
    private val db: RhodesDatabase,
    private val ttlMs: Long = TempGroupLifecycle.DEFAULT_TTL_MS,
) {
    private val queries get() = db.tempGroupCleanupQueries

    /** 读取会话存在性与 lastTime（只读）。 */
    fun sessionStatus(sessionId: String, nowMs: Long): TempGroupLifecycle.Status = withMeta(sessionId) { exists, lastTime ->
        TempGroupLifecycle.status(sessionId, exists, lastTime, nowMs, ttlMs)
    }

    private inline fun withMeta(sessionId: String, block: (Boolean, Long) -> TempGroupLifecycle.Status): TempGroupLifecycle.Status {
        val lastTime = queries.getTempGroupSessionMeta(sessionId).executeAsOneOrNull()
        return block(lastTime != null, lastTime ?: 0L)
    }

    /**
     * 清理一个临时群的 session-only Persona 数据。
     * 仅当状态为 ENDED（会话行不存在）或 EXPIRED（超过 TTL）时可清理；ACTIVE 默认拒绝（forceActive=true 可显式覆盖）。
     * dryRun=true 只统计不删除。删除在单事务内完成：任一步失败全部回滚；重复执行幂等返回 0 删除。
     */
    suspend fun purgeSessionOnlyData(
        sessionId: String,
        nowMs: Long,
        dryRun: Boolean = false,
        forceActive: Boolean = false,
    ): TempGroupCleanupReport = withContext(Dispatchers.Default) {
        if (!TempGroupLifecycle.isTempGroup(sessionId)) {
            return@withContext TempGroupCleanupReport(
                sessionId = sessionId,
                state = TempGroupLifecycle.STATE_NOT_TEMP_GROUP,
                dryRun = dryRun,
                eligible = false,
                reason = "not_temp_group",
                countedStateRows = 0, countedEventRows = 0, countedDecisionRows = 0,
                deletedStateRows = 0, deletedEventRows = 0, deletedDecisionRows = 0,
            )
        }
        val status = sessionStatus(sessionId, nowMs)
        val eligible = forceActive || status.state == TempGroupLifecycle.STATE_ENDED || status.state == TempGroupLifecycle.STATE_EXPIRED
        if (!eligible) {
            return@withContext TempGroupCleanupReport(
                sessionId = sessionId,
                state = status.state,
                dryRun = dryRun,
                eligible = false,
                reason = "session_active",
                countedStateRows = 0, countedEventRows = 0, countedDecisionRows = 0,
                deletedStateRows = 0, deletedEventRows = 0, deletedDecisionRows = 0,
            )
        }
        db.transactionWithResult {
            val stateCount = queries.countTempGroupSessionState(sessionId).executeAsOne()
            val eventCount = queries.countTempGroupSessionEvents(sessionId).executeAsOne()
            val decisionCount = queries.countTempGroupSessionDecisions(sessionId).executeAsOne()
            if (!dryRun) {
                queries.deleteTempGroupSessionState(sessionId)
                queries.deleteTempGroupSessionEvents(sessionId)
                queries.deleteTempGroupSessionDecisions(sessionId)
            }
            TempGroupCleanupReport(
                sessionId = sessionId,
                state = status.state,
                dryRun = dryRun,
                eligible = true,
                reason = if (status.state == TempGroupLifecycle.STATE_ENDED) "ended" else "expired",
                countedStateRows = stateCount,
                countedEventRows = eventCount,
                countedDecisionRows = decisionCount,
                deletedStateRows = if (dryRun) 0 else stateCount,
                deletedEventRows = if (dryRun) 0 else eventCount,
                deletedDecisionRows = if (dryRun) 0 else decisionCount,
            )
        }
    }

    /**
     * 扫描全部带 tmpgroup_ 前缀的 session-only Persona 数据，只清理已结束或已过期会话的数据。
     * 活跃临时群与普通会话（group_/session_）一律跳过；逐 session 独立事务；重复执行幂等。
     */
    suspend fun sweepExpired(nowMs: Long, dryRun: Boolean = false): TempGroupSweepReport = withContext(Dispatchers.Default) {
        val candidates = buildSet {
            addAll(queries.selectTempGroupStateSessions().executeAsList())
            addAll(queries.selectTempGroupEventSessions().executeAsList())
            addAll(queries.selectTempGroupDecisionSessions().executeAsList())
        }.sorted()
        val cleaned = ArrayList<TempGroupCleanupReport>()
        val skippedActive = ArrayList<String>()
        val skippedNotTemp = ArrayList<String>()
        for (sid in candidates) {
            if (!TempGroupLifecycle.isTempGroup(sid)) {
                skippedNotTemp += sid
                continue
            }
            val status = sessionStatus(sid, nowMs)
            if (status.state == TempGroupLifecycle.STATE_ACTIVE) {
                skippedActive += sid
                continue
            }
            if (status.state == TempGroupLifecycle.STATE_ENDED || status.state == TempGroupLifecycle.STATE_EXPIRED) {
                cleaned += purgeSessionOnlyData(sid, nowMs, dryRun = dryRun)
            } else {
                skippedNotTemp += sid
            }
        }
        TempGroupSweepReport(nowMs, ttlMs, dryRun, cleaned, skippedActive, skippedNotTemp)
    }
}
