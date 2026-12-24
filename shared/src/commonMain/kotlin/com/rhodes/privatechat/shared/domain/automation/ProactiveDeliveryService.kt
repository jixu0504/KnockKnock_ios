package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptClock
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Instant

/**
 * 主动私聊一条消息的**生成器端口**（依赖倒置）。
 *
 * 域层（[ProactiveDeliveryService]）只依赖本接口；生产实现由 iOS 桥接层注入
 * （`IosProactiveReplyGenerator` 内部走 [com.rhodes.privatechat.shared.domain.chat.StreamingClient]），
 * 单测注入假实现即可验证投递流程与失败分类，不碰网络。
 */
fun interface ProactiveReplyGenerator {
    suspend fun generate(input: ProactiveGenerationInput): ProactiveGenerationResult
}

/** 生成器输入：角色 + 最近对话 + 记忆/关系 + 上下文。 */
data class ProactiveGenerationInput(
    val operator: Operator,
    val recentMessages: List<ChatMessage>,
    val shortTermSummary: String?,
    val longTermImpression: String?,
    val relationshipLabel: String,
    val userName: String,
    val nowLabel: String,
    val kind: String,
    val previousProactiveText: String = "",
    /** 文风键 A/B/C（0.6.0）。 */
    val styleKey: String = "A",
    val soloActivity: String? = null,
)

/** 生成结果：成功（落库所需 JSON + 预览）或可重试 / 致命失败。 */
sealed interface ProactiveGenerationResult {
    data class Success(
        /** 写入 `chat_messages.content` 的 ai_json（OfflineModeResponse JSON）。 */
        val json: String,
        /** 可读预览（通知/会话列表用）。 */
        val preview: String,
        val emotion: String = "",
        val state: String = "",
        val location: String = "",
    ) : ProactiveGenerationResult

    data class Retryable(val reason: String) : ProactiveGenerationResult

    data class Fatal(val reason: String) : ProactiveGenerationResult
}

/**
 * 投递结果（状态机）：
 * - [Delivered]：落库成功（计划标记 succeeded）。
 * - [Skipped]：策略不允许（计划标记 skipped，reason 供诊断页展示）。
 * - [Retryable]：生成/网络失败（计划保持 pending，稍后重试）。
 * - [Fatal]：不可恢复失败（计划标记 failed）。
 */
sealed interface DeliveryOutcome {
    val code: String
    val diagnostic: String

    data class Delivered(val messageId: Long, val preview: String) : DeliveryOutcome {
        override val code: String get() = "delivered"
        override val diagnostic: String get() = "已发送"
    }

    data class Skipped(override val code: String, val reason: String) : DeliveryOutcome {
        override val diagnostic: String get() = "未发送：$reason"
    }

    data class Retryable(val reason: String) : DeliveryOutcome {
        override val code: String get() = "retryable"
        override val diagnostic: String get() = "生成失败，稍后重试：$reason"
    }

    data class Fatal(val reason: String) : DeliveryOutcome {
        override val code: String get() = "fatal"
        override val diagnostic: String get() = "失败：$reason"
    }
}

/**
 * 投递所需的仓储端口（生产由 `ChatRepositoryProactiveStore` 适配 [com.rhodes.privatechat.shared.data.ChatRepository]）。
 * 抽成接口是为了单测能用内存假实现，无需真实 SQLDelight。
 */
interface ProactiveDeliveryStore {
    suspend fun getOperator(operatorId: String): Operator?
    suspend fun getSession(operatorId: String): ChatSession?
    suspend fun getMessages(sessionId: String): List<ChatMessage>
    suspend fun getLastUserMessageAt(sessionId: String): Long?
    suspend fun getShortTermSummary(sessionId: String): String?
    suspend fun getLongTermImpression(operatorId: String): String?
    suspend fun getActiveDispatchOperatorIds(): Set<String>
    suspend fun hasCommittedPrivateDelivery(cycle: String, operatorId: String): Boolean
    /** Daily total and role total of committed messages, including legacy count baselines. */
    suspend fun committedPrivateCounts(cycle: String, operatorId: String): Pair<Int, Int>
    /** Writes the message, unread count, quota and delivery receipt in one transaction. */
    suspend fun commitAiJsonDelivery(
        deliveryId: String,
        claimedAt: Long,
        sessionId: String,
        senderName: String,
        mode: String,
        json: String,
        emotion: String,
        state: String,
        location: String,
        timestamp: Long,
    ): Long
    suspend fun claimDelivery(deliveryId: String, now: Long): Boolean
    suspend fun completeDelivery(deliveryId: String, now: Long)
    suspend fun releaseDelivery(deliveryId: String, now: Long)
}

/**
 * 主动消息投递执行器（H4-A1）。
 *
 * 流程（计划书 §3.3）：策略校验 → 生成（注入 [ProactiveReplyGenerator]）→ 落库 `chat_messages`
 * （type=ai_json / isMe=false / mode=online）→ 会话预览（由 ChatRepository.sendMessage 自动更新）+ 未读 +1
 * → 标记 `daily_deliveries` 与计划条目的状态。
 *
 * **不写记忆管线**，避免主动消息污染记忆/关系抽取；后续可由 A7 维护链路另行接管。
 * 不直接发通知——通知由 iOS 层（B1）根据投递结果与会话未读自行推送。
 */
class ProactiveDeliveryService(
    private val store: ProactiveDeliveryStore,
    private val settings: SettingsRepository,
    private val generator: ProactiveReplyGenerator,
    private val timeZone: String = "Asia/Shanghai",
    /** 每日固定动态发布端口；null = 未接线（动态条目会记为失败，便于诊断页暴露）。 */
    private val momentPublisher: ProactiveMomentPublisher? = null,
    private val deliveryClock: (() -> Long)? = null,
    private val agendaVersion: ((String, Long) -> String?)? = null,
    private val recentSoloActivity: ((Operator, Long) -> String?)? = null,
) {

    // Single volatile draft, serialized by AutomationBridge. No generated content in settings or notification payloads.
    private data class Draft(val entry: DailyContentPlanner.DailyPlanEntry, val input: ProactiveGenerationInput,
        val session: String, val agenda: String?, val timelineEpoch: Long, val result: ProactiveGenerationResult.Success)
    private var draft: Draft? = null
    private var attempted: Pair<String,Long>? = null

    internal suspend fun prepare(entry: DailyContentPlanner.DailyPlanEntry, cycle: String, nowMs: Long) {
        if (!settings.getBoolean("proactive_prepare_early",false)) { draft = null; return }
        if (entry.kind != DailyContentPlanner.KIND_PRIVATE || entry.at-nowMs !in 30000L..300000L ||
            DailyContentPlanner.cycleId(entry.at,timeZone) != cycle ||
            DailyContentPlanner.isQuietHour(entry.at,quietSettings(),timeZone) ||
            attempted == (entry.id to entry.at)) return
        process(entry,cycle,nowMs,true)
    }

    suspend fun deliver(entry: DailyContentPlanner.DailyPlanEntry, cycle: String, nowMs: Long): DeliveryOutcome =
        process(entry,cycle,nowMs,false)

    private suspend fun process(entry: DailyContentPlanner.DailyPlanEntry, cycle: String, nowMs: Long, preparing:Boolean): DeliveryOutcome {
        // 1) 总开关
        if (!settings.autoAiEnabled) return DeliveryOutcome.Skipped("disabled", "自动内容总开关关闭")
        if (!preparing && AutomationTiming.stale(entry, nowMs)) return DeliveryOutcome.Skipped("expired", "已超出发送窗口")
        // 1b) 每日固定动态走独立分支（不依赖私聊会话/主动私聊开关/额度/免打扰）
        if (entry.kind == DailyContentPlanner.KIND_MOMENT) {
            return deliverMoment(entry, cycle, nowMs)
        }
        if (!settings.idleProactiveChatEnabled) return DeliveryOutcome.Skipped("disabled", "主动私聊开关关闭")
        // 2) 跨天丢弃
        if (cycle != DailyContentPlanner.cycleId(nowMs, timeZone)) {
            return DeliveryOutcome.Skipped("cross_day", "已跨天，丢弃")
        }
        if (entry.status != DailyContentPlanner.STATUS_PENDING) {
            return DeliveryOutcome.Skipped("already", "计划条目已处理（${entry.status}）")
        }

        // 3) 角色 / 权限 / 会话
        val op = store.getOperator(entry.operatorId)
            ?: return DeliveryOutcome.Skipped("no_operator", "角色不存在")
        if (!settings.getOperatorMsgPermission(op.id)) {
            return DeliveryOutcome.Skipped("permission", "该角色未开启主动消息权限")
        }
        val session = store.getSession(op.id)
            ?: return DeliveryOutcome.Skipped("no_session", "没有会话")
        val timelineEpoch = settings.getMemoryTimelineEpoch(session.id)
        val agenda = agendaVersion?.invoke(op.id,nowMs)
        if (agenda == "busy") return DeliveryOutcome.Skipped("busy","约定期间不打扰")
        val messages = store.getMessages(session.id).filter { it.type != "system" }
        val last = messages.lastOrNull()

        val isFollowUp = entry.kind == DailyContentPlanner.KIND_FOLLOW_UP
        suspend fun effectiveCounts(): Pair<Int, Int> {
            val (total, role) = store.committedPrivateCounts(cycle, op.id)
            return maxOf(total, DailyContentPlanner.sentToday(settings, cycle)) to
                maxOf(role, DailyContentPlanner.perOperatorSentToday(settings, cycle, op.id))
        }
        val (sentToday, roleSentToday) = effectiveCounts()

        if (isFollowUp) {
            // 补一句：用户一旦回复就作废；且只在原消息 30 分钟窗口内有效。
            if (last == null) return DeliveryOutcome.Skipped("no_context", "没有可承接的消息")
            if (last.isMe || last.type != "ai_json") {
                return DeliveryOutcome.Skipped("user_replied", "你已经回复了，取消补句")
            }
            if (nowMs - last.timestamp > DailyContentPlanner.FOLLOW_UP_WINDOW_MS) {
                return DeliveryOutcome.Skipped("followup_window", "超过补句时间窗口")
            }
        } else {
            // 4) 免打扰
            if (DailyContentPlanner.isQuietHour(nowMs, quietSettings(), timeZone)) {
                return DeliveryOutcome.Skipped("quiet_hours", "处于免打扰时段")
            }
            // 5) 距上次互动的最小间隔（任意一方最后一条）
            val lastInteractionAt = last?.timestamp ?: 0L
            val minGap = settings.proactiveMinGapMinutes.toLong() * 60_000L
            if (minGap > 0L && lastInteractionAt > 0L && nowMs - lastInteractionAt < minGap) {
                return DeliveryOutcome.Skipped("min_gap", "距上次对话不足${settings.proactiveMinGapMinutes}分钟")
            }
            // 6) 用户刚说过话的静默期
            val lastUserAt = store.getLastUserMessageAt(session.id) ?: 0L
            val quietAfterUser = settings.proactiveQuietAfterUserMinutes.toLong() * 60_000L
            if (quietAfterUser > 0L && lastUserAt > 0L && nowMs - lastUserAt < quietAfterUser) {
                return DeliveryOutcome.Skipped("quiet_after_user", "你刚发过消息，静默${settings.proactiveQuietAfterUserMinutes}分钟内不打扰")
            }
            // 7) 派遣中
            if (op.id in store.getActiveDispatchOperatorIds()) {
                return DeliveryOutcome.Skipped("dispatched", "角色正在派遣中")
            }
            // 8) 单角色当日额度
            if (roleSentToday >= settings.proactivePerOperatorDailyMax
            ) {
                return DeliveryOutcome.Skipped("per_operator_quota", "该角色今日已达上限")
            }
        }

        // 9) 当日总量额度（补句也计入总量）
        if (sentToday >= settings.dailyProactiveMax) {
            return DeliveryOutcome.Skipped("daily_quota", "已达当日上限")
        }

        if (isFollowUp && DailyContentPlanner.isQuietHour(nowMs,quietSettings(),timeZone))
            return DeliveryOutcome.Skipped("quiet_hours","补句遵守免打扰")
        if (settings.autoContentTargetMode == "selected" && op.id !in settings.autoContentTargetOperators)
            return DeliveryOutcome.Skipped("target","不在主动联系范围")
        // 10) 跨进程去重（daily_deliveries）
        val deliveryId = "$cycle:${entry.id}"
        if (!preparing && !store.claimDelivery(deliveryId, nowMs)) {
            return DeliveryOutcome.Skipped("duplicate", "该条已投递过")
        }

        var startedWrite = false
        try {
            // 11) 生成
            val previousProactiveText = if (isFollowUp) ProactiveMessageComposer.visibleText(last?.content.orEmpty()).trim() else ""
            val input = ProactiveGenerationInput(
                operator = op,
                recentMessages = messages.takeLast(ProactiveMessageComposer.MAX_RECENT_MESSAGES),
                shortTermSummary = store.getShortTermSummary(session.id),
                longTermImpression = store.getLongTermImpression(op.id),
                relationshipLabel = relationshipLabel(op),
                userName = settings.userName,
                nowLabel = PromptClock.beijingPromptTime(timestamp = Instant.fromEpochMilliseconds(if (preparing) entry.at else nowMs)),
                kind = if (isFollowUp) ProactiveMessageComposer.KIND_FOLLOW_UP else ProactiveMessageComposer.KIND_PRIVATE,
                previousProactiveText = previousProactiveText,
                soloActivity = if (!isFollowUp && roleSentToday == 0 &&
                    !store.hasCommittedPrivateDelivery(cycle,op.id))
                    recentSoloActivity?.invoke(op,nowMs) else null,
                styleKey = com.rhodes.privatechat.shared.prompt.AutoContentStyles.proactiveStyleKey(settings),
            )

            if (preparing) {
                if (agendaVersion?.invoke(op.id,entry.at) == "busy" || !settings.getBoolean("proactive_prepare_early",false))
                    return DeliveryOutcome.Skipped("busy","不提前准备")
                attempted = entry.id to entry.at
                draft = null
                val output = generator.generate(input)
                if (output is ProactiveGenerationResult.Success && output.json.length <= 32768 &&
                    settings.autoAiEnabled && settings.getBoolean("proactive_prepare_early",false) &&
                    settings.getMemoryTimelineEpoch(session.id) == timelineEpoch) {
                    draft = Draft(entry,input,session.id,agenda,timelineEpoch,output)
                }
                return DeliveryOutcome.Skipped("draft","仅准备，不投递")
            }

            val cached = draft?.takeIf { it.entry == entry }
            if (cached != null || (draft?.entry?.at ?: Long.MAX_VALUE) < nowMs-300000L) draft = null
            val reuse = cached?.takeIf {
                nowMs-entry.at in 0..300000L && it.session == session.id && it.agenda == agenda && it.timelineEpoch == timelineEpoch &&
                    settings.getBoolean("proactive_prepare_early",false) && it.input.copy(nowLabel=input.nowLabel) == input
            }
            val generated = try {
                reuse?.result ?: generator.generate(input)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                ProactiveGenerationResult.Retryable(e.message?.take(160) ?: (e::class.simpleName ?: "生成异常"))
            }

            return when (generated) {
                is ProactiveGenerationResult.Success -> com.rhodes.privatechat.shared.domain.chat.ConversationTimeline.edit(session.id) {
                    val finished = deliveryClock?.invoke() ?: nowMs
                    val (finalTotal, finalRole) = effectiveCounts()
                    if (settings.getMemoryTimelineEpoch(session.id) != timelineEpoch ||
                        finished < nowMs || AutomationTiming.stale(entry,finished) ||
                        DailyContentPlanner.cycleId(finished,timeZone) != cycle ||
                        !settings.autoAiEnabled || !settings.idleProactiveChatEnabled ||
                        !settings.getOperatorMsgPermission(op.id) ||
                        (settings.autoContentTargetMode == "selected" && op.id !in settings.autoContentTargetOperators) ||
                        DailyContentPlanner.isQuietHour(finished,quietSettings(),timeZone) ||
                        finalTotal >= settings.dailyProactiveMax ||
                        (!isFollowUp && finalRole >= settings.proactivePerOperatorDailyMax) ||
                        (isFollowUp && last != null && finished-last.timestamp >= DailyContentPlanner.FOLLOW_UP_WINDOW_MS) ||
                        store.getSession(op.id)?.id != session.id || store.getOperator(op.id) != op ||
                        op.id in store.getActiveDispatchOperatorIds() ||
                        store.getMessages(session.id).lastOrNull { it.type != "system" } != last ||
                        agendaVersion?.invoke(op.id,finished) != agenda) {
                        store.completeDelivery(deliveryId,finished)
                        return@edit DeliveryOutcome.Skipped("changed","会话、日程或发送条件已变化")
                    }
                    startedWrite = true
                    val messageId = store.commitAiJsonDelivery(
                        deliveryId = deliveryId,
                        claimedAt = nowMs,
                        sessionId = session.id,
                        senderName = op.name,
                        mode = "online",
                        json = generated.json,
                        emotion = generated.emotion,
                        state = generated.state,
                        location = generated.location,
                        timestamp = finished,
                    )
                    // The database transaction is authoritative. The compatibility mirror must
                    // not turn a committed message into a failed delivery.
                    try {
                        settings.putInt(DailyContentPlanner.sentCountKey(cycle), finalTotal + 1)
                        settings.putInt(DailyContentPlanner.perOperatorSentKey(cycle, op.id), finalRole + 1)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Future sends still read the committed SQLite quota.
                    }
                    DeliveryOutcome.Delivered(messageId, ProactiveMessageComposer.visibleText(generated.json).take(120))
                }
                is ProactiveGenerationResult.Retryable -> {
                    store.releaseDelivery(deliveryId, nowMs)
                    DeliveryOutcome.Retryable(generated.reason)
                }
                is ProactiveGenerationResult.Fatal -> {
                    store.completeDelivery(deliveryId, nowMs)
                    DeliveryOutcome.Fatal(generated.reason)
                }
            }
        } catch (failure: Throwable) {
            if (!preparing && !startedWrite) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                store.releaseDelivery(deliveryId,nowMs)
            }
            throw failure
        }
    }

    /**
     * 每日固定动态：校验开关/权限/跨天 → 去重 → 生成并发布 → 标记完成。
     * 不写会话、不加未读、不发通知；动态在「动态广场」里出现。
     */
    private suspend fun deliverMoment(
        entry: DailyContentPlanner.DailyPlanEntry,
        cycle: String,
        nowMs: Long,
    ): DeliveryOutcome {
        if (!settings.dailyAutoMomentEnabled) {
            return DeliveryOutcome.Skipped("moment_disabled", "每日固定动态开关关闭")
        }
        if (cycle != DailyContentPlanner.cycleId(nowMs, timeZone)) {
            return DeliveryOutcome.Skipped("cross_day", "已跨天，丢弃")
        }
        if (entry.status != DailyContentPlanner.STATUS_PENDING) {
            return DeliveryOutcome.Skipped("already", "计划条目已处理（${entry.status}）")
        }
        val op = store.getOperator(entry.operatorId)
            ?: return DeliveryOutcome.Skipped("no_operator", "角色不存在")
        if (!settings.getOperatorDynPermission(op.id)) {
            return DeliveryOutcome.Skipped("permission", "该角色未开启动态权限")
        }
        val publisher = momentPublisher
            ?: return DeliveryOutcome.Fatal("动态发布未接线")
        val deliveryId = "$cycle:${entry.id}"
        if (!store.claimDelivery(deliveryId, nowMs)) {
            return DeliveryOutcome.Skipped("duplicate", "该条已投递过")
        }
        return try {
            val momentId = publisher.publish(op.id, nowMs)
            if (momentId <= 0L) {
                store.releaseDelivery(deliveryId, nowMs)
                DeliveryOutcome.Retryable("动态发布失败（未返回 id）")
            } else {
                store.completeDelivery(deliveryId, nowMs)
                DeliveryOutcome.Delivered(momentId, "已发布动态")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            store.releaseDelivery(deliveryId, nowMs)
            DeliveryOutcome.Retryable("动态生成失败：${e.message?.take(140) ?: (e::class.simpleName ?: "未知")}")
        }
    }

    private fun quietSettings(): DailyContentPlanner.DailyPlanSettings =
        DailyContentPlanner.DailyPlanSettings(
            quietHoursEnabled = settings.quietHoursEnabled,
            quietHoursStart = settings.quietHoursStart,
            quietHoursEnd = settings.quietHoursEnd,
        )

    private fun relationshipLabel(op: Operator): String =
        op.userRelation.trim().ifBlank {
            when {
                op.intimacy >= 80 -> "很亲近，什么都能聊"
                op.intimacy >= 40 -> "已经熟络起来"
                op.intimacy > 0 -> "正在慢慢熟悉"
                else -> "还不太熟"
            }
        }
}
