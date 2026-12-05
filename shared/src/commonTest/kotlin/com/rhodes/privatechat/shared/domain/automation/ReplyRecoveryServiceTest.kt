package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.ReplyTurnStatus
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * H5 单测：回复断点恢复状态机（[ReplyRecoveryService]）。
 *
 * 全部用内存假仓储（[FakeRecoveryStore]）+ 假生成器，不碰 SQLDelight / 网络：
 * SQL 侧「候选查询」由 `ReplyTurns.sq: selectRecoverableReplyTurns` 承担，
 * 此处验证的是「该不该救」与「救失败后怎么落状态」的判定。
 */
class ReplyRecoveryServiceTest {

    // 取真实量级的时间戳（2h 窗口的减法不会变成负数）
    private val now = 10_000_000_000L
    private val hour = 60L * 60L * 1000L

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private fun turn(
        id: String,
        status: String = ReplyTurnStatus.PENDING,
        surface: String = "private",
        triggerKind: String = "manual",
        sourceMessageId: Long? = 11L,
        responseMessageId: Long? = null,
        attemptCount: Int = 0,
        leaseUntil: Long = 0L,
        nextAttemptAt: Long = 0L,
        createdAt: Long = now - 10_000L,
        sessionId: String = "s1",
        mode: String = "online",
    ) = RecoverableTurn(
        turnId = id, sessionId = sessionId, surface = surface, triggerKind = triggerKind,
        mode = mode, sourceMessageId = sourceMessageId, responseMessageId = responseMessageId,
        status = status, attemptCount = attemptCount, leaseUntil = leaseUntil,
        nextAttemptAt = nextAttemptAt, createdAt = createdAt,
    )

    private fun env(vararg seed: RecoverableTurn): Pair<FakeRecoveryStore, ReplyRecoveryService> {
        val store = FakeRecoveryStore()
        seed.forEach { store.seed(it) }
        return store to ReplyRecoveryService(store, clock = { now })
    }

    // ------------------------------------------------------------------
    // 交付 A-1：可恢复筛选
    // ------------------------------------------------------------------

    @Test
    fun findRecoverableOnlyWhenLeaseExpiredAndWithinTwoHours() = runBlocking {
        val (store, service) = env(
            turn("t-pending"),
            turn("t-lease-expired", status = ReplyTurnStatus.RUNNING, leaseUntil = now - 1L),
            turn("t-lease-live", status = ReplyTurnStatus.RUNNING, leaseUntil = now + 60_000L),
            turn("t-too-old", createdAt = now - 2L * hour - 1L),
            turn("t-exactly-2h", createdAt = now - 2L * hour),
            turn("t-succeeded", status = ReplyTurnStatus.SUCCEEDED),
            turn("t-failed-status", status = ReplyTurnStatus.FAILED),
            turn("t-cancelled", status = "cancelled"),
            turn("t-backoff", nextAttemptAt = now + 5_000L),
        )
        store.seedMessage(11L)

        val ids = service.findRecoverable(now).map { it.turnId }
        assertEquals(listOf("t-pending", "t-lease-expired"), ids)
    }

    @Test
    fun findRecoverableSkipsForeignSurfacesAndMissingSource() = runBlocking {
        val (_, service) = env(
            turn("t-private"),
            turn("t-group", surface = "group"),
            turn("t-moment", surface = "moment_comment", triggerKind = "moment_comment"),
            turn("t-no-source", sourceMessageId = null),
        )
        assertEquals(listOf("t-private"), service.findRecoverable(now).map { it.turnId })
    }

    @Test
    fun findRecoverableRespectsLimit() = runBlocking {
        val (_, service) = env(
            turn("t1", createdAt = now - 3_000L),
            turn("t2", createdAt = now - 2_000L),
            turn("t3", createdAt = now - 1_000L),
        )
        assertEquals(listOf("t1", "t2"), service.findRecoverable(now, limit = 2).map { it.turnId })
        assertTrue(service.findRecoverable(now, limit = 0).isEmpty(), "limit<=0 不应触发任何扫描")
    }

    // ------------------------------------------------------------------
    // 交付 A-2：恢复成功 / 失败重试 / 上限终止
    // ------------------------------------------------------------------

    @Test
    fun recoverSuccessClaimsGeneratesWithLeaseAndCompletes() = runBlocking {
        val (store, service) = env(turn("t1"))
        val generator = FakeRegenerator(result = true)

        val outcome = service.recover(store.get("t1")!!, now, generator)

        assertTrue(outcome is RecoveryOutcome.Succeeded, "outcome=$outcome")
        assertEquals(1, generator.calls.size)
        val (seenTurn, seenToken) = generator.calls.single()
        assertEquals("t1", seenTurn.turnId)
        assertTrue(seenToken.startsWith("rec-"), "租约令牌必须透传给生成器：$seenToken")
        // claim 已把 attemptCount +1，complete 后为终态 succeeded（清租约）。
        val after = store.get("t1")!!
        assertEquals(ReplyTurnStatus.SUCCEEDED, after.status)
        assertEquals(1, after.attemptCount)
        assertEquals(0L, after.leaseUntil)
    }

    @Test
    fun recoverFailureReleasesWithRetryAtUnderCap() = runBlocking {
        val (store, service) = env(turn("t1"))
        val outcome = service.recover(store.get("t1")!!, now, FakeRegenerator(result = false))

        assertTrue(outcome is RecoveryOutcome.RetryScheduled, "outcome=$outcome")
        assertEquals(now + ReplyRecoveryService.RETRY_DELAY_MS, (outcome as RecoveryOutcome.RetryScheduled).retryAt)
        val after = store.get("t1")!!
        assertEquals(ReplyTurnStatus.PENDING, after.status, "失败未到上限 → 归还租约回 pending")
        assertEquals(now + ReplyRecoveryService.RETRY_DELAY_MS, after.nextAttemptAt)
        assertEquals(0L, after.leaseUntil)
        assertTrue(store.typeUpdates.isEmpty(), "未到上限不得把消息标 send_failed")
        assertTrue(store.cancelled.isEmpty())
    }

    @Test
    fun recoverFailureAtAttemptCapMarksSendFailedAndTerminates() = runBlocking {
        val (store, service) = env(turn("t1", attemptCount = ReplyRecoveryService.MAX_ATTEMPTS - 1))
        store.seedMessage(11L)

        val outcome = service.recover(store.get("t1")!!, now, FakeRegenerator(result = false))

        assertTrue(outcome is RecoveryOutcome.Failed, "outcome=$outcome")
        assertEquals(11L, (outcome as RecoveryOutcome.Failed).messageId)
        assertEquals(ReplyRecoveryService.SEND_FAILED_TYPE, store.typeUpdates[11L], "中断消息必须可删（send_failed）")
        assertEquals("cancelled", store.get("t1")!!.status, "终态：failed 仍会被 retryableTurnIds 捞起，必须 cancelled")
        // 终止后不再可恢复。
        assertTrue(service.findRecoverable(now).isEmpty())
    }

    @Test
    fun recoverFailureAtCapPrefersResponseMessageForMarking() = runBlocking {
        val (store, service) = env(
            turn("t1", attemptCount = ReplyRecoveryService.MAX_ATTEMPTS - 1, responseMessageId = 99L),
        )
        store.seedMessage(11L)
        store.seedMessage(99L)

        service.recover(store.get("t1")!!, now, FakeRegenerator(result = false))

        assertEquals(ReplyRecoveryService.SEND_FAILED_TYPE, store.typeUpdates[99L], "残留 AI 行优先置 send_failed")
        assertNull(store.typeUpdates[11L], "用户消息不该被误标")
    }

    @Test
    fun recoverGeneratorExceptionIsTreatedAsFailure() = runBlocking {
        val (store, service) = env(turn("t1"))
        val outcome = service.recover(store.get("t1")!!, now, FakeRegenerator(throwOnCall = true))
        assertTrue(outcome is RecoveryOutcome.RetryScheduled, "outcome=$outcome")
        assertEquals(ReplyTurnStatus.PENDING, store.get("t1")!!.status, "异常也必须归还租约")
    }

    // ------------------------------------------------------------------
    // 交付 A-3：时效性 turn 不重放
    // ------------------------------------------------------------------

    @Test
    fun imageTurnIsNeverReplayedAndMessageBecomesSendFailed() = runBlocking {
        val (store, service) = env(turn("t-img", triggerKind = "image"))
        store.seedMessage(11L)
        val generator = FakeRegenerator(result = true)

        val outcome = service.recover(store.get("t-img")!!, now, generator)

        assertTrue(outcome is RecoveryOutcome.Skipped, "outcome=$outcome")
        assertEquals("time_sensitive:image", (outcome as RecoveryOutcome.Skipped).reason)
        assertTrue(generator.calls.isEmpty(), "图片 turn 不得重放")
        assertEquals(ReplyRecoveryService.SEND_FAILED_TYPE, store.typeUpdates[11L])
        assertEquals("cancelled", store.get("t-img")!!.status)
    }

    @Test
    fun touchTurnIsNeverReplayed() = runBlocking {
        val (store, service) = env(turn("t-touch", triggerKind = "touch"))
        store.seedMessage(11L)
        val generator = FakeRegenerator(result = true)

        val outcome = service.recover(store.get("t-touch")!!, now, generator)

        assertTrue(outcome is RecoveryOutcome.Skipped)
        assertTrue(generator.calls.isEmpty())
        assertEquals(ReplyRecoveryService.SEND_FAILED_TYPE, store.typeUpdates[11L])
    }

    // ------------------------------------------------------------------
    // 交付 A-4：其它拒绝路径
    // ------------------------------------------------------------------

    @Test
    fun liveLeaseIsSkippedNotStolen() = runBlocking {
        val (store, service) = env(
            turn("t1", status = ReplyTurnStatus.RUNNING, leaseUntil = now + 1_000L),
        )
        val generator = FakeRegenerator(result = true)
        val outcome = service.recover(store.get("t1")!!, now, generator)

        assertTrue(outcome is RecoveryOutcome.Skipped)
        assertEquals("leased", (outcome as RecoveryOutcome.Skipped).reason)
        assertTrue(generator.calls.isEmpty())
        assertEquals(ReplyTurnStatus.RUNNING, store.get("t1")!!.status, "别人的租约不得被抢")
    }

    @Test
    fun pendingTurnInsideBackoffWindowIsSkipped() = runBlocking {
        val (store, service) = env(turn("t1", nextAttemptAt = now + 30_000L))
        val outcome = service.recover(store.get("t1")!!, now, FakeRegenerator(result = true))
        assertTrue(outcome is RecoveryOutcome.Skipped, "outcome=$outcome")
        assertEquals("backoff", (outcome as RecoveryOutcome.Skipped).reason)
    }

    @Test
    fun expiredTurnIsSkippedWithoutTouchingIt() = runBlocking {
        val (store, service) = env(turn("t1", createdAt = now - 2L * hour - 1L))
        val outcome = service.recover(store.get("t1")!!, now, FakeRegenerator(result = true))

        assertTrue(outcome is RecoveryOutcome.Skipped)
        assertEquals("expired", (outcome as RecoveryOutcome.Skipped).reason)
        assertTrue(store.typeUpdates.isEmpty())
        assertEquals(ReplyTurnStatus.PENDING, store.get("t1")!!.status, "过期只跳过，不改写用户可见状态")
    }

    @Test
    fun claimDeniedWhenAnotherRecoveryWonTheLease() = runBlocking {
        val (store, service) = env(turn("t1"))
        store.denyClaim = true
        val outcome = service.recover(store.get("t1")!!, now, FakeRegenerator(result = true))
        assertTrue(outcome is RecoveryOutcome.LeaseDenied, "outcome=$outcome")
    }

    @Test
    fun deletedResponseMessageCancelsTurnInsteadOfAnsweringAgain() = runBlocking {
        val (store, service) = env(turn("t1", responseMessageId = 99L))
        store.seedMessage(11L) // 残留 AI 行（99）已被用户删掉
        val generator = FakeRegenerator(result = true)

        val outcome = service.recover(store.get("t1")!!, now, generator)

        assertTrue(outcome is RecoveryOutcome.Skipped)
        assertEquals("response_deleted", (outcome as RecoveryOutcome.Skipped).reason)
        assertTrue(generator.calls.isEmpty(), "用户删了半截回复，不能再补一条")
        assertEquals("cancelled", store.get("t1")!!.status)
    }

    // ------------------------------------------------------------------
    // 交付 A-5：markInterruptedAsFailed
    // ------------------------------------------------------------------

    @Test
    fun markInterruptedAsFailedPrefersResponseThenSource() = runBlocking {
        val (store, service) = env(
            turn("t-resp", responseMessageId = 99L),
            turn("t-src"),
        )
        store.seedMessage(11L)
        store.seedMessage(99L)

        assertEquals(99L, service.markInterruptedAsFailed("t-resp"))
        assertEquals(ReplyRecoveryService.SEND_FAILED_TYPE, store.typeUpdates[99L])
        assertEquals("cancelled", store.get("t-resp")!!.status)

        assertEquals(11L, service.markInterruptedAsFailed("t-src", reason = "interrupted"))
        assertEquals(ReplyRecoveryService.SEND_FAILED_TYPE, store.typeUpdates[11L])
        assertEquals("interrupted", store.cancelled.last())
        assertEquals("interrupted_marked_failed", store.cancelled.first())
    }

    @Test
    fun markInterruptedAsFailedOnUnknownTurnReturnsNull() = runBlocking {
        val (_, service) = env()
        assertNull(service.markInterruptedAsFailed("nope"))
    }

    @Test
    fun markInterruptedAsFailedWithoutAnyMessageStillTerminatesTurn() = runBlocking {
        val (store, service) = env(turn("t1", sourceMessageId = null))
        assertNull(service.markInterruptedAsFailed("t1"))
        assertEquals("cancelled", store.get("t1")!!.status)
    }

    // ------------------------------------------------------------------
    // 交付 A-6：recoverNext（前台一轮一条）
    // ------------------------------------------------------------------

    @Test
    fun recoverNextPicksOldestAndReportsNothingWhenEmpty() = runBlocking {
        val (store, service) = env(
            turn("t-new", createdAt = now - 1_000L),
            turn("t-old", createdAt = now - 5_000L),
        )
        val generator = FakeRegenerator(result = true)

        val first = service.recoverNext(now, generator)
        assertTrue(first is RecoveryOutcome.Succeeded)
        assertEquals("t-old", first.turnId)
        assertEquals(1, generator.calls.size)

        val (empty, emptyService) = env()
        assertNull(emptyService.recoverNext(now, generator), "没有候选 → null（iOS 循环据此停下）")
        assertTrue(empty.candidatesCalls.isNotEmpty(), "空仓储也必须走过一次候选查询")
    }

    @Test
    fun findRecoverableFiltersTimeSensitiveOnlyAtRecoverStage() = runBlocking {
        // 图片 turn 会出现在候选里（SQL 不看 triggerKind），但 recover 一律跳过并标失败。
        val (store, service) = env(turn("t-img", triggerKind = "image"))
        assertEquals(listOf("t-img"), service.findRecoverable(now).map { it.turnId })
        assertTrue(store.get("t-img")!!.isTimeSensitive)
    }
}

// ----------------------------------------------------------------------
// 假实现（内存；只模拟 SQL 的 claim / release / complete / cancel 语义）
// ----------------------------------------------------------------------

private class FakeRegenerator(
    private val result: Boolean = true,
    private val throwOnCall: Boolean = false,
) : ReplyRegenerator {
    val calls = mutableListOf<Pair<RecoverableTurn, String>>()

    override suspend fun regenerate(turn: RecoverableTurn, leaseToken: String): Boolean {
        calls += turn to leaseToken
        if (throwOnCall) error("网络异常（假）")
        return result
    }
}

private class FakeRecoveryStore : ReplyRecoveryStore {
    private val turns = linkedMapOf<String, RecoverableTurn>()
    private val nextAttemptAt = mutableMapOf<String, Long>()
    private val lastErrors = mutableMapOf<String, String>()
    private val messages = mutableSetOf<Long>()

    val typeUpdates = mutableMapOf<Long, String>()
    val cancelled = mutableListOf<String>()
    val candidatesCalls = mutableListOf<Pair<Long, Long>>()
    var denyClaim = false

    fun seed(turn: RecoverableTurn) {
        turns[turn.turnId] = turn
        nextAttemptAt[turn.turnId] = 0L
    }

    fun nextAttemptAtOf(turnId: String): Long = nextAttemptAt[turnId] ?: 0L

    fun seedMessage(id: Long) {
        messages += id
    }

    override suspend fun candidates(since: Long, now: Long, limit: Int): List<RecoverableTurn> {
        candidatesCalls += since to now
        return turns.values
            .filter { it.status == ReplyTurnStatus.PENDING || it.status == ReplyTurnStatus.RUNNING }
            .filter { it.createdAt >= since }
            .filter { it.leaseUntil <= now }
            .sortedBy { it.createdAt }
            .take(limit)
    }

    override suspend fun claim(turnId: String, token: String, now: Long, leaseUntil: Long): RecoverableTurn? {
        if (denyClaim) return null
        val current = turns[turnId] ?: return null
        if (current.status != ReplyTurnStatus.PENDING && current.status != ReplyTurnStatus.RUNNING) return null
        if ((nextAttemptAt[turnId] ?: 0L) > now) return null
        if (current.status == ReplyTurnStatus.RUNNING && current.leaseUntil > now) return null
        val claimed = current.copy(
            status = ReplyTurnStatus.RUNNING,
            attemptCount = current.attemptCount + 1,
            leaseUntil = leaseUntil,
            nextAttemptAt = nextAttemptAt[turnId] ?: 0L,
        )
        turns[turnId] = claimed
        return claimed
    }

    override suspend fun complete(turnId: String, token: String, now: Long): Boolean {
        val current = turns[turnId] ?: return false
        if (current.status != ReplyTurnStatus.RUNNING) return false
        turns[turnId] = current.copy(status = ReplyTurnStatus.SUCCEEDED, leaseUntil = 0L)
        return true
    }

    override suspend fun release(turnId: String, token: String, retryAt: Long, now: Long, error: String) {
        val current = turns[turnId] ?: return
        turns[turnId] = current.copy(status = ReplyTurnStatus.PENDING, leaseUntil = 0L, nextAttemptAt = retryAt)
        lastErrors[turnId] = error
        nextAttemptAt[turnId] = retryAt
    }

    override suspend fun cancel(turnId: String, error: String, now: Long) {
        val current = turns[turnId] ?: return
        turns[turnId] = current.copy(status = "cancelled", leaseUntil = 0L)
        lastErrors[turnId] = error
        cancelled += error
    }

    override suspend fun get(turnId: String): RecoverableTurn? = turns[turnId]

    override suspend fun messageExists(messageId: Long): Boolean = messageId in messages

    override suspend fun updateMessageType(messageId: Long, type: String) {
        typeUpdates[messageId] = type
    }
}