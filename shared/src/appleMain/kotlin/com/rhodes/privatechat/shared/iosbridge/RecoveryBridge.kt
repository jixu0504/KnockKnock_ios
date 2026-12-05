package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.domain.automation.RecoverableTurn
import com.rhodes.privatechat.shared.domain.automation.RecoveryOutcome
import com.rhodes.privatechat.shared.domain.automation.ReplyRecoveryService
import com.rhodes.privatechat.shared.domain.automation.ReplyRecoveryStore
import com.rhodes.privatechat.shared.domain.automation.ReplyRegenerator
import com.rhodes.privatechat.shared.domain.automation.toRecoverableTurn
import com.rhodes.privatechat.shared.domain.chat.ChatEngine
import com.rhodes.privatechat.shared.domain.chat.EmojiCatalog
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch

/**
 * 0.6.0 H5（iOS 接线）—— **回复断点恢复桥**。
 *
 * 职责边界：本类是薄接线，全部判定/状态机在 `shared/domain/automation/ReplyRecoveryService`：
 * - 找可恢复 turn（`pending` / 租约过期 `running`，2h 内，私聊）→ `RecoveryBridge.recoverableCount`
 * - 恢复一条（claim 租约 → 复用既有私聊生成路径 → 落库 ai_json → complete）→ `recoverNext`
 * - 中断/超限消息置 `send_failed`（长按「删除（本地）」/「重试」可见）→ `markInterruptedFailed`
 *
 * **为什么不用独立 DB 连接**：桥只持有 [ChatEngineBridge] 内部的同一份 `ChatRepository` 与
 * `ChatEngine`（见 `ChatEngineBridge.recoveryDeps()`），所以恢复与前台正常发送共用同一个
 * 引擎互斥（`aiMutex`）和消息 id 分配器 —— 不会出现「恢复与用户手动发送同时跑」的双写。
 *
 * 线程：
 * - [recoverableCount] / [markInterruptedFailed] 是 `runBlocking` 同步方法（读 DB），
 *   **调用方必须已在后台队列**（`AutomationBackgroundTasks` 的 Task / BGTask 队列），主线程只调异步形式；
 * - [recoverNext] / [recoverUpTo] 异步：DB/网络在 `workScope`（Default），回调回 Main。
 *
 * Swift 用法见 `ios/KnockKnock/App/AutomationBackgroundTasks.swift`：
 * ```swift
 * let engine = await AppGraphClient.shared.chatEngineBridge
 * let bridge = RecoveryBridge(chatEngineBridge: engine)
 * await bridge.recoverUpTo(nowMs: now, limit: 2) { summary in ... }
 * ```
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "RecoveryBridge")
class RecoveryBridge(chatEngineBridge: ChatEngineBridge) {

    private val deps: RecoveryDeps = chatEngineBridge.recoveryDeps()

    private val service = ReplyRecoveryService(store = ChatRepositoryRecoveryStore(deps.chatRepo))

    /** 生产生成器：复用既有私聊生成路径（ChatEngine.resumePersistedReply → 真实 prompt/记忆/Streaming）。 */
    private val generator: ReplyRegenerator = ChatEngineReplyRegenerator(deps.chatRepo, deps.engine)

    private val workScope: CoroutineScope = deps.workScope
    private val mainScope: CoroutineScope = deps.mainScope

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /**
     * 可恢复 turn 数量（同步读 DB；**调用方须在后台队列**）。0 = 无需恢复。
     *
     * 供 Swift 在启动/回前台时先判断要不要起恢复循环（避免每次冷启动都压一次 DB 查询）。
     */
    fun recoverableCount(nowMs: Long): Int = runBlocking {
        runCatching { service.findRecoverable(nowMs).size }.getOrDefault(0)
    }

    // ------------------------------------------------------------------
    // 恢复
    // ------------------------------------------------------------------

    /**
     * 恢复**一条** turn（异步；回调回 Main）。
     *
     * 回调 [RecoveryOutcomeDto.code] 取值（稳定，供 Swift 决定是否继续下一轮）：
     * - `succeeded`：已补答落库 → 可以继续下一条；
     * - `skipped`：本条没救（时效性 / 过期 / 已删 / surface 不符）→ 可以继续下一条；
     * - `none`：没有候选 → **停止**；
     * - `retry`：本条失败未到上限（租约已归还，下次补算再试）→ **停止**（避免同一轮反复打网络）；
     * - `failed`：连续失败已达上限（消息已置 send_failed）→ **停止**；
     * - `denied`：租约被其它恢复/发送持有 → **停止**；
     * - `error`：桥内部异常 → **停止**（`detail` 为原因）。
     */
    fun recoverNext(nowMs: Long, onDone: (RecoveryOutcomeDto) -> Unit) {
        workScope.launch {
            val dto = try {
                val outcome = service.recoverNext(nowMs, generator)
                if (outcome == null) RecoveryOutcomeDto("none", "", 0L, "没有可恢复的回复") else outcome.toDto()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                RecoveryOutcomeDto("error", "", 0L, e.message?.take(160) ?: (e::class.simpleName ?: "恢复异常"))
            }
            mainScope.launch { onDone(dto) }
        }
    }

    /**
     * 循环恢复最多 [limit] 条（异步；回调回 Main，参数是一次运行的摘要，便于 NSLog/诊断）。
     *
     * 停止条件与 [recoverNext] 的 code 约定一致（`none` / `retry` / `failed` / `denied` / `error`）。
     * `succeeded` 与 `skipped` 会继续，直到凑满 [limit] 或没有候选。
     */
    fun recoverUpTo(nowMs: Long, limit: Int, onDone: (RecoverySummaryDto) -> Unit) {
        workScope.launch {
            var recovered = 0
            var attempted = 0
            var stopped = "none"
            val codes = mutableListOf<String>()
            val detail = StringBuilder()
            val budget = limit.coerceAtLeast(1)
            while (attempted < budget) {
                val outcome = try {
                    service.recoverNext(nowMs, generator)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    stopped = "error"
                    detail.append("error:${e.message?.take(80)};")
                    break
                }
                if (outcome == null) {
                    stopped = "none"
                    break
                }
                attempted++
                codes += outcome.code
                when (outcome) {
                    is RecoveryOutcome.Succeeded -> {
                        recovered++
                        detail.append("ok:${outcome.turnId};")
                        stopped = "succeeded"
                    }
                    is RecoveryOutcome.Skipped -> {
                        detail.append("skip:${outcome.reason};")
                        stopped = "skipped"
                    }
                    is RecoveryOutcome.RetryScheduled -> {
                        detail.append("retry:${outcome.turnId};")
                        stopped = "retry"
                        break
                    }
                    is RecoveryOutcome.Failed -> {
                        detail.append("fail:${outcome.turnId};")
                        stopped = "failed"
                        break
                    }
                    is RecoveryOutcome.LeaseDenied -> {
                        detail.append("denied:${outcome.turnId};")
                        stopped = "denied"
                        break
                    }
                }
            }
            val summary = RecoverySummaryDto(
                recovered = recovered,
                attempted = attempted,
                stopped = stopped,
                codes = codes.joinToString(","),
                detail = detail.toString().take(240),
            )
            mainScope.launch { onDone(summary) }
        }
    }

    /**
     * 把中断 turn 的残留消息置 `send_failed` 并把 turn 打成终止态（同步读 DB；**调用方须在后台队列**）。
     *
     * @return 被改写的 messageId；0 = 没有可标的（turn 不存在 / 无任何消息 id）。
     */
    fun markInterruptedFailed(turnId: String): Long = runBlocking {
        runCatching { service.markInterruptedAsFailed(turnId) }.getOrNull() ?: 0L
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun RecoveryOutcome.toDto(): RecoveryOutcomeDto = RecoveryOutcomeDto(
        code = code,
        turnId = turnId,
        messageId = messageId,
        detail = detail,
    )
}

/** 单条恢复结果（Swift 读 `code` 决定是否继续；`detail` 可直接 NSLog）。 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "RecoveryOutcomeDto")
class RecoveryOutcomeDto(
    val code: String,
    val turnId: String,
    val messageId: Long,
    val detail: String,
) {
    override fun toString(): String = "RecoveryOutcome(code=$code turn=$turnId msg=$messageId detail=$detail)"
}

/** 一轮恢复的摘要（最多 N 条）。 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "RecoverySummaryDto")
class RecoverySummaryDto(
    val recovered: Int,
    val attempted: Int,
    val stopped: String,
    val codes: String,
    val detail: String,
) {
    override fun toString(): String =
        "RecoverySummary(recovered=$recovered attempted=$attempted stopped=$stopped codes=$codes)"
}

/**
 * 恢复桥内部依赖（`internal`：只在 shared module 内可见，**不导出**到 ObjC/Swift）。
 * 由 `ChatEngineBridge.recoveryDeps()` 提供，保证恢复与前台发送共用同一份仓储与引擎。
 */
internal class RecoveryDeps(
    val chatRepo: ChatRepository,
    val engine: ChatEngine,
    val workScope: CoroutineScope,
    val mainScope: CoroutineScope,
)

/** [ReplyRecoveryStore] 的生产适配（`ChatRepository` + `ReplyTurnRepository`，零 schema 变更）。 */
internal class ChatRepositoryRecoveryStore(
    private val repo: ChatRepository,
) : ReplyRecoveryStore {

    override suspend fun candidates(since: Long, now: Long, limit: Int): List<RecoverableTurn> =
        repo.recoverableReplyTurns(since, now, limit.toLong()).map { it.toRecoverableTurn() }

    override suspend fun claim(turnId: String, token: String, now: Long, leaseUntil: Long): RecoverableTurn? =
        repo.claimReplyTurn(turnId, token, now, leaseUntil)?.toRecoverableTurn()

    override suspend fun complete(turnId: String, token: String, now: Long): Boolean =
        repo.completeReplyTurn(turnId, token, now)

    override suspend fun release(turnId: String, token: String, retryAt: Long, now: Long, error: String) {
        repo.releaseReplyTurn(turnId, token, retryAt, now, error)
    }

    /** `cancelled` 是 SQL 终止态：之后 claim / 启动 reconcile / 孤儿清理都不会再碰它。 */
    override suspend fun cancel(turnId: String, error: String, now: Long) {
        repo.cancelReplyTurn(turnId, error)
    }

    override suspend fun get(turnId: String): RecoverableTurn? =
        repo.replyTurns.get(turnId)?.toRecoverableTurn()

    override suspend fun messageExists(messageId: Long): Boolean = repo.getMessageById(messageId) != null

    override suspend fun updateMessageType(messageId: Long, type: String) {
        repo.updateMessageType(messageId, type)
    }
}

/**
 * [ReplyRegenerator] 的生产实现：**复用既有私聊生成路径**（按源消息 type 路由到对应的 resume 入口）。
 *
 * 三条既有 resume 入口都走同一个发送管线（真实 prompt 装配 + 记忆 + StreamingClient +
 * DefaultReplyCodec），并在**同一租约**内 `sendReplyAndCompleteTurn` 落库 ai_json
 * （isMe=false，mode 沿用源消息 / turn 的 mode）：
 * - 文本 / gift：`resumePersistedReply`（把 `send_failed`/`gift_reply_failed` 复位后重发）；
 * - 表情（`chat_messages.type = "emoji"`）：`resumeEmojiReply`（从 JSON 还原语义；**不能**按文本重发，
 *   否则会把 emoji 行改写成 text 并让模型读到 JSON 载荷）；
 * - 图片（`type = "image"`）：`resumeImageReply`（正常情况下走不到，图片 turn 已在时效性分支被跳过，
 *   这里只作防御性兜底）。
 *
 * turn id 约定（`private:<sessionId>:<messageId>`）与三条入口内部推导的 id 一致，
 * 所以租约令牌能正确透传到 `sendReplyAndCompleteTurn`。
 */
internal class ChatEngineReplyRegenerator(
    private val repo: ChatRepository,
    private val engine: ChatEngine,
) : ReplyRegenerator {

    override suspend fun regenerate(turn: RecoverableTurn, leaseToken: String): Boolean {
        val sourceId = turn.sourceMessageId ?: return false
        val message = repo.getMessageById(sourceId)
            ?.takeIf { it.sessionId == turn.sessionId && it.isMe }
            ?: return false
        return when (message.type) {
            EmojiCatalog.MESSAGE_TYPE ->
                engine.resumeEmojiReply(turn.sessionId, sourceId, replyLeaseToken = leaseToken)
            "image" ->
                engine.resumeImageReply(turn.sessionId, sourceId, replyLeaseToken = leaseToken)
            else -> engine.resumePersistedReply(
                sessionId = turn.sessionId,
                messageId = sourceId,
                replyTurnId = turn.turnId,
                replyLeaseToken = leaseToken,
            )
        }
    }
}