package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.ReplyTurn
import com.rhodes.privatechat.shared.model.ReplyTurnStatus
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Clock
import kotlin.random.Random

/**
 * 0.6.0 H5 —— **回复断点恢复**（iOS 没有 WorkManager 的等价物）。
 *
 * Android oracle：`app/.../automation/ManualReplyWorker.kt` + `ManualReplyScheduler.kt`
 * - 一次性延迟任务（5min）→ `reply_turns.claim(turnId, token, lease)` → 生成 → `complete` / `release`；
 * - **时效性 turn（图片 / 触屏 BodyTouch）永不重放**：直接 `cancel` + 把源消息置 `send_failed`
 *   （用户想再要可以自己长按「重试」）；
 * - 异常路径必须归还租约，否则 turn 卡在 running 直到租约过期。
 *
 * 敲敲移植口径（与 oracle 的差异都写在这里，避免后来人误读）：
 * 1. **驱动方**：iOS 无 WorkManager → 由「App 启动 / 回前台」的前台补算驱动
 *    （`AutomationBackgroundTasks` + `KnockKnockApp` 的 `.active` 分支），BGTask 只是机会型补充；
 * 2. **生成**：复用既有私聊生成路径（`ChatEngine.resumePersistedReply` →
 *    `StreamingClient` + `DefaultReplyCodec` + 真实提示词/记忆装配 → `sendReplyAndCompleteTurn`
 *    在**同一租约**内落库 ai_json 并 complete）。本类只依赖 [ReplyRegenerator] 端口，
 *    单测注入假实现即可验证状态机而不碰网络；
 * 3. **落库**：不新增 schema、不自己插消息行 —— 生成器内部沿用既有 `ChatRepository.sendMessage` /
 *    `sendReplyAndCompleteTurn`（type=ai_json / isMe=false / mode 沿用 turn 的 mode）；
 * 4. **重试上限**：第 1 次失败 `release`（`nextAttemptAt = now + 60s`，租约归还、attemptCount 已在
 *    claim 时 +1）；**attemptCount ≥ [MAX_ATTEMPTS] 时终止**：把残留消息置 `send_failed`（长按可删）
 *    并把 turn 打成 `cancelled` 终止态（`failed` 仍会被 `retryableTurnIds` 再次捞起，等于没有上限）。
 *
 * 状态机（含恢复路径）：
 * ```
 * pending ──claim──▶ running ──complete──▶ succeeded（终态）
 *    ▲                 │
 *    │                 ├─ release(now+60s) ─▶ pending（等待下一次前台补算）
 *    │                 ├─ fail ─────────────▶ failed（= 可再 claim，故恢复上限不用它）
 *    └─────────────────┴─ cancel ───────────▶ cancelled（终态：超过重试上限 / 时效性 / 源消息没了）
 * ```
 */
class ReplyRecoveryService(
    private val store: ReplyRecoveryStore,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val random: Random = Random.Default,
) {

    /**
     * 找出可恢复的 turn（候选来自 [ReplyRecoveryStore.candidates]，SQL 见 `ReplyTurns.sq`
     * `selectRecoverableReplyTurns`）。筛选条件：
     * - `status ∈ {pending, running}`（succeeded / failed 之外只认这两个；cancelled 自然被排除）
     * - `leaseUntil <= now`（租约未过期的 running = 别人还在跑，不抢）
     * - `createdAt >= now - 2h`（过期不救：不复活很早以前的会话）
     * - `surface ∈ {private}`（群聊 / moment_comment 各有自己的驱动链路，不在此重复作答）
     * - `sourceMessageId` 必须有（没有源消息就无从 resume）
     */
    suspend fun findRecoverable(nowMs: Long, limit: Int = DEFAULT_LIMIT): List<RecoverableTurn> {
        if (limit <= 0) return emptyList()
        val since = nowMs - RECOVER_WINDOW_MS
        // 候选多捞一些：SQL 的排序/limit 不参与「时效性 / surface」过滤，过滤后还要凑够 limit。
        val rawLimit = (limit * CANDIDATE_OVERSCAN).coerceAtLeast(limit)
        val candidates = runCatching { store.candidates(since, nowMs, rawLimit) }
            .getOrDefault(emptyList())
        return candidates.asSequence()
            .filter { it.surface in REPLAYABLE_SURFACES }
            .filter { it.status == ReplyTurnStatus.PENDING || it.status == ReplyTurnStatus.RUNNING }
            .filter { it.leaseUntil <= nowMs }
            .filter { it.nextAttemptAt <= nowMs } // 退避未到期（release 后 60s）不算可恢复
            .filter { it.createdAt > since && it.createdAt <= nowMs }
            .filter { (it.sourceMessageId ?: 0L) > 0L }
            .take(limit)
            .toList()
    }

    /** 便捷入口：找一条并恢复（前台补算一轮调用一次，避免长任务被系统杀）。无可恢复 → null。 */
    suspend fun recoverNext(
        nowMs: Long,
        generator: ReplyRegenerator,
        limit: Int = DEFAULT_LIMIT,
    ): RecoveryOutcome? {
        val turn = findRecoverable(nowMs, limit).firstOrNull() ?: return null
        return recover(turn, nowMs, generator)
    }

    /**
     * 恢复一条 turn：claim → 生成（带租约）→ complete；失败按上限 release / 终止。
     *
     * 注意：不抛异常（除协程取消）——恢复是**尽力而为**的后台补算，任何失败都折叠成
     * [RecoveryOutcome]，由调用方决定是否继续下一条。
     */
    suspend fun recover(
        turn: RecoverableTurn,
        nowMs: Long,
        generator: ReplyRegenerator,
    ): RecoveryOutcome {
        // 1) 结构性拒绝（不碰 DB）。
        if (turn.surface !in REPLAYABLE_SURFACES) {
            return RecoveryOutcome.Skipped(turn.turnId, "surface:${turn.surface}")
        }
        if (turn.isTimeSensitive) {
            // 时效性（图片 / 触屏）：分钟后再重放只会说出「过期的话」，直接标记为可删的失败态。
            val marked = markInterruptedAsFailed(turn.turnId, nowMs, "time_sensitive_${turn.triggerKind}".take(120))
            return RecoveryOutcome.Skipped(
                turnId = turn.turnId,
                reason = "time_sensitive:${turn.triggerKind}",
                markedMessageId = marked,
            )
        }
        if (turn.status != ReplyTurnStatus.PENDING && turn.status != ReplyTurnStatus.RUNNING) {
            return RecoveryOutcome.Skipped(turn.turnId, "terminal:${turn.status}")
        }
        if (turn.createdAt > 0L && nowMs - turn.createdAt >= RECOVER_WINDOW_MS) {
            // 过期不救：留着不动（下次同样会被跳过），也不改写用户可见状态。
            return RecoveryOutcome.Skipped(turn.turnId, "expired")
        }
        if (turn.status == ReplyTurnStatus.RUNNING && turn.leaseUntil > nowMs) {
            return RecoveryOutcome.Skipped(turn.turnId, "leased")
        }
        if (turn.nextAttemptAt > nowMs) {
            // release 后的退避窗（60s）内不重试：抢也抢不到，直接跳过，别浪费一次候选位。
            return RecoveryOutcome.Skipped(turn.turnId, "backoff")
        }
        val source = turn.sourceMessageId ?: 0L
        if (source <= 0L) return RecoveryOutcome.Skipped(turn.turnId, "no_source")

        // 2) 用户已把中断的半截回复删掉 → 这条 turn 不该再补答（否则删了又来一条）。
        val responseId = turn.responseMessageId
        if (responseId != null && responseId > 0L) {
            val alive = runCatching { store.messageExists(responseId) }.getOrDefault(false)
            if (!alive) {
                runCatching { store.cancel(turn.turnId, "response_message_deleted", nowMs) }
                return RecoveryOutcome.Skipped(turn.turnId, "response_deleted", responseId)
            }
        }

        // 3) 抢租约（CAS：被别的进程/协程抢走就放弃）。
        val token = newLeaseToken(turn.turnId, nowMs)
        val claimed = runCatching {
            store.claim(turn.turnId, token, nowMs, nowMs + LEASE_MS)
        }.getOrNull() ?: return RecoveryOutcome.LeaseDenied(turn.turnId)
        val attempt = claimed.attemptCount

        // 4) 生成（生成的可见回复由生成器在租约内落库为 ai_json，并 complete 该 turn）。
        val generated = try {
            generator.regenerate(claimed, token)
        } catch (e: CancellationException) {
            // 被系统回收（BGTask 过期 / App 进后台）：必须归还租约，下次前台还能救。
            runCatching {
                store.release(claimed.turnId, token, nowMs + RETRY_DELAY_MS, nowMs, "recovery_cancelled")
            }
            throw e
        } catch (e: Throwable) {
            false
        }

        if (generated) {
            // 生成器内部通常已经 complete；这里再 complete 一次是幂等的（token 已不匹配时返回 false）。
            runCatching { store.complete(claimed.turnId, token, clock()) }
            val after = runCatching { store.get(claimed.turnId) }.getOrNull()
            return RecoveryOutcome.Succeeded(
                turnId = claimed.turnId,
                messageId = (after?.responseMessageId ?: claimed.responseMessageId) ?: 0L,
            )
        }

        // 5) 失败：未到上限 → 归还租约稍后重试；到上限 → 终止 + 消息置 send_failed（可删）。
        val reason = "recovery_generation_failed"
        if (attempt >= MAX_ATTEMPTS) {
            val marked = markInterruptedAsFailed(claimed.turnId, nowMs, "recovery_attempts_exhausted")
            return RecoveryOutcome.Failed(claimed.turnId, attempt, marked ?: 0L)
        }
        runCatching { store.release(claimed.turnId, token, nowMs + RETRY_DELAY_MS, nowMs, reason) }
        return RecoveryOutcome.RetryScheduled(claimed.turnId, nowMs + RETRY_DELAY_MS, attempt)
    }

    /**
     * 把「中断的 turn」对应消息置 `send_failed`（这样长按菜单里的「删除（本地）」才可用），
     * 并把 turn 打成 `cancelled` 终止态，避免下一轮补算又把它捞起来。
     *
     * 目标消息选择（与 Android oracle `ManualReplyWorker` 的触屏分支同序）：
     * 1. [RecoverableTurn.responseMessageId] —— 半截/已落库的 AI 回复（首选）；
     * 2. [RecoverableTurn.sourceMessageId] —— 连 AI 行都没建立时，把用户那条置失败（可重试/可删）。
     *
     * @return 被改写的 messageId；turn 不存在或两个 id 都没有 → null。
     */
    suspend fun markInterruptedAsFailed(
        turnId: String,
        nowMs: Long = clock(),
        reason: String = "interrupted_marked_failed",
    ): Long? {
        val turn = runCatching { store.get(turnId) }.getOrNull() ?: return null
        val target = listOf(turn.responseMessageId ?: 0L, turn.sourceMessageId ?: 0L)
            .firstOrNull { it > 0L }
        if (target != null) {
            runCatching { store.updateMessageType(target, SEND_FAILED_TYPE) }
        }
        runCatching { store.cancel(turnId, reason.take(240), nowMs) }
        return target
    }

    /** 租约令牌：唯一即可（含 turnId 便于日志关联；同毫秒并发也有随机后缀）。 */
    private fun newLeaseToken(turnId: String, nowMs: Long): String =
        "rec-$nowMs-${turnId.hashCode().toUInt().toString(16)}-${random.nextInt().toUInt().toString(16)}"

    companion object {
        /** 生成失败重试上限（第 N 次 claim 后仍失败即终止）。 */
        const val MAX_ATTEMPTS = 2
        /** 只救 2h 内创建的 turn；更早的视为过期（与 oracle「只救最近」同口径）。 */
        const val RECOVER_WINDOW_MS = 2L * 60L * 60L * 1000L
        /** 一次恢复的租约时长（oracle `ManualReplyWorker` 用 180s）。 */
        const val LEASE_MS = 180_000L
        /** 失败后下一次可尝试的间隔（oracle `release(... now + 60_000)`）。 */
        const val RETRY_DELAY_MS = 60_000L
        /** 单次扫描默认上限（前台一轮最多 2~3 条）。 */
        const val DEFAULT_LIMIT = 3
        /** 候选超采倍数（SQL 只按时间/租约排序，surface/时效性过滤在 Kotlin 侧）。 */
        const val CANDIDATE_OVERSCAN = 4

        /** 中断/失败消息的 type（长按菜单据此显示「删除（本地）」+「重试」）。 */
        const val SEND_FAILED_TYPE = "send_failed"

        /**
         * 时效性 triggerKind：**永不重放**（参考实现里 BodyTouch 分支）。
         * 敲敲侧目前只有 `image`（触屏 BodyTouch 未移植，留着 `touch` 兜底）。
         */
        val NON_REPLAYABLE_TRIGGER_KINDS = setOf("image", "touch")

        /** 本服务只驱动私聊；群聊 `group` 与 `moment_comment` 有各自的驱动链路。 */
        val REPLAYABLE_SURFACES = setOf("private")
    }
}

/**
 * 可恢复 turn 的快照（只含恢复判定 + 生成所需字段）。
 *
 * 生产适配见 `shared/src/appleMain/.../iosbridge/RecoveryBridge.kt` 的
 * `ChatRepositoryRecoveryStore`；单测用内存假实现。
 */
data class RecoverableTurn(
    val turnId: String,
    val sessionId: String,
    /** `reply_turns.surface`：private / group / moment_comment。 */
    val surface: String,
    /** `reply_turns.triggerKind`：manual / image / gift / moment_comment / group_auto … */
    val triggerKind: String,
    /** 沿用 turn 的 mode（online / offline / director），生成器按它选模板。 */
    val mode: String,
    val sourceMessageId: Long?,
    val responseMessageId: Long?,
    val status: String,
    val attemptCount: Int,
    val leaseUntil: Long,
    /** release 后的下次可尝试时刻（0 = 立即可试）。 */
    val nextAttemptAt: Long,
    val createdAt: Long,
) {
    /** 时效性 turn（图片 / 触屏）：不重放，直接标失败。 */
    val isTimeSensitive: Boolean
        get() = triggerKind in ReplyRecoveryService.NON_REPLAYABLE_TRIGGER_KINDS
}

/** `reply_turns` 行 → 恢复快照（生产适配用；字段一一对应，不做任何推断）。 */
fun ReplyTurn.toRecoverableTurn(): RecoverableTurn = RecoverableTurn(
    turnId = id,
    sessionId = sessionId,
    surface = surface,
    triggerKind = triggerKind,
    mode = mode,
    sourceMessageId = sourceMessageId,
    responseMessageId = responseMessageId,
    status = status,
    attemptCount = attemptCount,
    leaseUntil = leaseUntil,
    nextAttemptAt = nextAttemptAt,
    createdAt = createdAt,
)

/**
 * **生成端口**（依赖倒置，单测可注入假实现）。
 *
 * 约定：调用时租约已在本 turn 上（[leaseToken] 有效）。实现必须
 * - 用既有私聊生成路径产出**可见回复**并落库（`type=ai_json` / `isMe=false` / mode 沿用 turn）；
 * - 把 [leaseToken] 透传给落库/结算环节，让 `sendReplyAndCompleteTurn` 在同一租约内 complete；
 * - 返回 `true` = 可见回复已落库；`false` = 没产出（网络/协议/空回复）。
 *
 * 生产实现：`ChatEngineReplyRegenerator`（`ChatEngine.resumePersistedReply`）。
 */
fun interface ReplyRegenerator {
    suspend fun regenerate(turn: RecoverableTurn, leaseToken: String): Boolean
}

/**
 * 恢复所需的仓储端口（生产 = `ChatRepositoryRecoveryStore`；单测 = 内存假实现）。
 *
 * 刻意只暴露恢复必需的 8 个操作：不新增 schema、不改既有仓储签名。
 */
interface ReplyRecoveryStore {
    /** 候选 turn（SQL：status ∈ {pending,running} ∧ createdAt ≥ since ∧ leaseUntil ≤ now）。 */
    suspend fun candidates(since: Long, now: Long, limit: Int): List<RecoverableTurn>

    /** 抢租约（CAS）。返回 null/非 running = 被他人持有。 */
    suspend fun claim(turnId: String, token: String, now: Long, leaseUntil: Long): RecoverableTurn?

    /** running + token → succeeded（幂等）。 */
    suspend fun complete(turnId: String, token: String, now: Long): Boolean

    /** running + token → pending（nextAttemptAt = retryAt）。 */
    suspend fun release(turnId: String, token: String, retryAt: Long, now: Long, error: String)

    /** 任意状态 → cancelled（终态，永不再被 claim / 扫描）。 */
    suspend fun cancel(turnId: String, error: String, now: Long)

    suspend fun get(turnId: String): RecoverableTurn?

    /** 消息行是否还在（用户手动删掉半截回复后，对应的 turn 不该再补答）。 */
    suspend fun messageExists(messageId: Long): Boolean

    /** 改消息 type（`send_failed` = 长按菜单「删除（本地）」+「重试」可见）。 */
    suspend fun updateMessageType(messageId: Long, type: String)
}

/**
 * 恢复结果（状态机出口）。`code` 供 iOS 侧日志/诊断用，稳定不改。
 *
 * - [Succeeded]：可见回复已落库（`messageId` = 落库回复 id，取不到则 0）。
 * - [RetryScheduled]：本次失败但未到上限，租约已归还，等下一次前台补算。
 * - [Failed]：到重试上限，消息已置 `send_failed`（`messageId` 可删）、turn 已终结。
 * - [Skipped]：不救（时效性 / 过期 / 租约在他人手上 / 用户已删残留 / surface 不符 / 源消息缺失）。
 * - [LeaseDenied]：claim 被拒（并发恢复抢走了）。
 */
sealed interface RecoveryOutcome {
    val turnId: String
    val code: String
    val messageId: Long
    val detail: String

    data class Succeeded(
        override val turnId: String,
        override val messageId: Long = 0L,
    ) : RecoveryOutcome {
        override val code: String get() = "succeeded"
        override val detail: String get() = "已补答并落库"
    }

    data class RetryScheduled(
        override val turnId: String,
        val retryAt: Long,
        val attemptCount: Int,
    ) : RecoveryOutcome {
        override val code: String get() = "retry"
        override val messageId: Long get() = 0L
        override val detail: String get() = "第 $attemptCount 次失败，$retryAt 后可重试"
    }

    data class Failed(
        override val turnId: String,
        val attemptCount: Int,
        override val messageId: Long = 0L,
    ) : RecoveryOutcome {
        override val code: String get() = "failed"
        override val detail: String get() = "连续 $attemptCount 次失败，已标记可删除"
    }

    data class Skipped(
        override val turnId: String,
        val reason: String,
        val markedMessageId: Long? = null,
    ) : RecoveryOutcome {
        override val code: String get() = "skipped"
        override val messageId: Long get() = markedMessageId ?: 0L
        override val detail: String get() = reason
    }

    data class LeaseDenied(override val turnId: String) : RecoveryOutcome {
        override val code: String get() = "denied"
        override val messageId: Long get() = 0L
        override val detail: String get() = "租约被其它恢复持有"
    }
}