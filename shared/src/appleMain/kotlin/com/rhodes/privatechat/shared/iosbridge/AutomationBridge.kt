package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.domain.automation.AutomationDiagnostics
import com.rhodes.privatechat.shared.domain.automation.DailyContentPlanner
import com.rhodes.privatechat.shared.domain.automation.DailyContentPlanner.DailyPlanSettings
import com.rhodes.privatechat.shared.domain.automation.DeliveryOutcome
import com.rhodes.privatechat.shared.domain.automation.ProactiveDeliveryService
import com.rhodes.privatechat.shared.domain.automation.ProactiveDeliveryStore
import com.rhodes.privatechat.shared.domain.automation.ProactiveGenerationInput
import com.rhodes.privatechat.shared.domain.automation.ProactiveGenerationResult
import com.rhodes.privatechat.shared.domain.automation.ProactiveMessageComposer
import com.rhodes.privatechat.shared.domain.automation.ProactiveMomentPublisher
import com.rhodes.privatechat.shared.domain.automation.ProactiveReplyGenerator
import com.rhodes.privatechat.shared.domain.plf.PlfPromptRequest
import com.rhodes.privatechat.shared.domain.plf.PlfReplyEvaluation
import com.rhodes.privatechat.shared.domain.plf.PlfReplyEvaluator
import com.rhodes.privatechat.shared.domain.plf.PlfRuntime
import com.rhodes.privatechat.shared.domain.plf.PlfSurface
import com.rhodes.privatechat.shared.prompt.PromptClock
import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import com.rhodes.privatechat.shared.domain.chat.StreamingClient
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.OfflineModeResponse
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.model.Segment
import com.rhodes.privatechat.shared.network.ProviderConfigResolver
import com.rhodes.privatechat.shared.network.RealProviderStreamingClient
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import com.rhodes.privatechat.shared.domain.automation.AutomationTiming
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * H4-A1：自动内容计划 + 主动消息投递的 iOS 桥（Objective-C/Swift 可见）。
 *
 * 职责边界：本类是**薄接线**，全部算法在 `shared/domain/automation`（纯 Kotlin、可单测）：
 * - [DailyContentPlanner]：确定性计划（budget 收缩 / 第二句 / 补句 / 免打扰 / 跨天）。
 * - [ProactiveDeliveryService]：策略校验 + 生成 + 落库 + 标记。
 * - [AutomationDiagnostics]：计划诊断快照。
 *
 * Swift 侧建议用法（详见交付报告的「iOS 接线 API」）：
 * - 启动/回前台：`planIfNeeded(nowMs:)` → 摘要 JSON（首次建计划，幂等）。
 * - BGAppRefresh / 定时器：`dueCount(nowMs:)` 判断是否有到期项，再循环 `deliverNext(nowMs:onDone:)`。
 * - 设置页「计划诊断」：`diagnosticsJson()`。
 * - 用户保存自动内容设置：`rebuildPlan(nowMs:)`。
 * - 设置页总开关：`enable()` / `disable()`。
 *
 * 注意：`planIfNeeded` / `diagnosticsJson` 为同步返回（读 settings / 一次 DB 汇总），
 * 请在**非主线程**（如 BGTask 队列或 `DispatchQueue.global`）调用；主线程只调 `deliverNext` 的异步回调形式。
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "AutomationBridge")
class AutomationBridge internal constructor(
    private val chatRepo: ChatRepository,
    private val settings: SettingsRepository,
    private val workScope: CoroutineScope,
    private val mainScope: CoroutineScope,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val generator: ProactiveReplyGenerator? = null,
    private val timeZone: String = "Asia/Shanghai",
    /** PLF（个人语言指纹）运行时：注入 + 反 AI 味评估 + 投递失败反馈；null = 未接线（零行为变化）。 */
    private val plf: PlfRuntime? = null,
    /** 每日固定动态发布端口（生成并写入「动态广场」）；null = 未接线。 */
    private val momentPublisher: ProactiveMomentPublisher? = null,
    private val activityDb: com.rhodes.privatechat.shared.db.RhodesDatabase? = null,
) {
    private val store: ProactiveDeliveryStore = ChatRepositoryProactiveStore(chatRepo)
    /** 采样/诊断用：生产生成器（未注入时按 provider 配置现建一个）。 */
    private val effectiveGenerator: ProactiveReplyGenerator by lazy {
        generator ?: IosProactiveReplyGenerator(ProviderConfigResolver(settings), plf = plf)
    }
    private val life = activityDb?.let {
        com.rhodes.privatechat.shared.domain.automation.LifeCoordinator(it,chatRepo.memoryV2)
    }
    /**
     * 私聊标题栏的「地点 · 活动」状态行。
     *
     * 纯只读查询（[ActivityReader.header] 不落库、不生成提示词、不调用模型），因此**不再受
     * prompt_engine_v2_enabled 开关约束**：0.7.1 验收口径是「无活动依据时显示状态未知」，
     * 若仍按 V2 开关短路，旧库/关闭 V2 的用户会整行消失（0.7.1(32) 实机即此现象）。
     * 群聊与非会话仍返回 null，由调用方不渲染。
     */
    fun chatActivity(sessionId: String, onDone: (String?, Long) -> Unit) {
        workScope.launch {
            val status = try {
                activityDb?.let {
                    com.rhodes.privatechat.shared.domain.automation.ActivityReader(it)
                        .header(sessionId,clock(),settings.getSessionRestartAt(sessionId))
                }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { null }
            mainScope.launch { onDone(status?.first,status?.second ?: 0L) }
        }
    }

    /** Standalone view of stored solo plans; opening the view never creates or settles them. */
    fun todayAgenda(onDone: (com.rhodes.privatechat.shared.domain.automation.TodayAgendaDto?) -> Unit) {
        workScope.launch {
            val result = try {
                activityDb?.let { db ->
                    val enabled = settings.independentLifeEnabled && settings.promptEngineV2Enabled
                    val operators = if (enabled) chatRepo.getAllOperatorsSync() else emptyList()
                    com.rhodes.privatechat.shared.domain.automation.TodayAgenda(db).snapshot(clock(),enabled,operators)
                }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { null }
            mainScope.launch { onDone(result) }
        }
    }

    private fun advanceLife(op: Operator, now: Long, dispatched: Boolean = false, independent: Boolean = false): String? {
        if (life == null || !settings.promptEngineV2Enabled) return null
        if (independent) {
            if (!settings.independentLifeEnabled) return null
        } else if (!settings.autoAiEnabled || !settings.idleProactiveChatEnabled ||
            !settings.getOperatorMsgPermission(op.id) ||
            (settings.autoContentTargetMode == "selected" && op.id !in settings.autoContentTargetOperators)) return null
        return try {
            life.advance(op,now,settings.memoryV2Enabled && settings.diaryMemoryGenerationEnabled,dispatched)
                ?.takeIf { settings.isMemoryInjectionAllowed("private_chat","SELF_ACTIVITY") }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    private suspend fun advanceIndependentLife(operators: List<Operator>, nowMs: Long) {
        if (!settings.independentLifeEnabled || !settings.promptEngineV2Enabled || life == null) return
        val dispatched=chatRepo.getActiveDispatches()
            .flatMap { it.operatorIds.split(",") }
            .map(String::trim)
            .filter(String::isNotBlank)
            .toSet()
        operators.forEach { advanceLife(it,nowMs,it.id in dispatched,independent=true) }
    }

    private val deliveryMutex = kotlinx.coroutines.sync.Mutex()

    fun reminderTimes(nowMs: Long): String = try {
        activityDb?.let { AutomationTiming.reminders(it,settings,nowMs).joinToString(",") }.orEmpty()
    } catch (_: Exception) { "" }

    fun earlyPreparationEnabled(): Boolean = settings.autoAiEnabled && settings.idleProactiveChatEnabled &&
        settings.getBoolean("proactive_prepare_early",false)

    fun prepareUpcoming(onDone: () -> Unit) {
        workScope.launch {
            try {
                if (earlyPreparationEnabled() && deliveryMutex.tryLock()) {
                    try {
                        val now = clock()
                        val cycle = DailyContentPlanner.cycleId(now,timeZone)
                        val plan = DailyContentPlanner.loadPlan(settings,cycle) ?: return@launch
                        if (DailyContentPlanner.dueEntries(plan,now).isNotEmpty()) return@launch
                        val next = DailyContentPlanner.upcoming(plan,now,300000L).firstOrNull() ?: return@launch
                        kotlinx.coroutines.withTimeoutOrNull(12000L) { deliveryService.prepare(next,cycle,now) }
                    } finally { deliveryMutex.unlock() }
                }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { /* due-time generation remains available */ }
            finally { mainScope.launch { onDone() } }
        }
    }

    fun privateNotificationAllowed(): Boolean = settings.autoAiEnabled && settings.getBoolean("notify_private_reply",true)

    private val deliveryService = ProactiveDeliveryService(
        store = store,
        settings = settings,
        generator = generator ?: IosProactiveReplyGenerator(ProviderConfigResolver(settings), plf = plf),
        timeZone = timeZone,
        momentPublisher = momentPublisher,
        deliveryClock = clock,
        agendaVersion = { id, now ->
            val db = activityDb
            if (db == null) null else {
                // 已发生的对话活动与 V2 开关无关：角色正与用户共处时，任何情况下都不该安排
                // 主动消息去打断或自相矛盾（原先 V2 关闭时整段短路，observed 活动被忽略）。
                if (com.rhodes.privatechat.shared.domain.automation.ActivityReader(db).occupied(id,now)) "busy"
                else if (!settings.promptEngineV2Enabled) null
                else {
                    val day = com.rhodes.privatechat.shared.domain.automation.NewEriduAgenda(db).day(now)
                    val row = db.characterStateEventsQueries.latestOuting(id,day.toString()).executeAsOneOrNull()
                    val at = row?.decision_id?.toLongOrNull()
                    if (at != null && now in (at-10*AutomationTiming.MIN) until (at+120*AutomationTiming.MIN)) "busy"
                    else row?.let { it.created_at.toString() + "|" + it.decision_id + "|" + it.cause }
                }
            }
        },
        recentSoloActivity = { op, now -> advanceLife(op,now) },
    )

    // ------------------------------------------------------------------
    // 计划
    // ------------------------------------------------------------------

    /**
     * 生成当天计划（幂等）。返回计划摘要 JSON；总开关关闭或无需生成时返回空串。
     * 同步实现：Swift 请在后台队列调用。
     */
    /** 分发对象模式：all / selected。 */
    fun targetMode(): String = settings.autoContentTargetMode

    /** 指定分发的代理人 id（CSV）。 */
    fun targetOperatorsCsv(): String = settings.autoContentTargetOperators.joinToString(",")

    /** 保存分发对象：mode=all/selected，csv=逗号分隔角色 id。 */
    fun saveTargetSelection(mode: String, csv: String) {
        settings.autoContentTargetMode = mode
        settings.autoContentTargetOperators = csv.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /** 每日固定动态的分发对象模式：all / selected。 */
    fun momentTargetMode(): String = settings.momentTargetMode

    /** 每日固定动态的指定角色 id（CSV）。 */
    fun momentTargetOperatorsCsv(): String = settings.momentTargetOperators.joinToString(",")

    /** 保存每日固定动态的分发对象。 */
    fun saveMomentTargetSelection(mode: String, csv: String) {
        settings.momentTargetMode = mode
        settings.momentTargetOperators = csv.split(',')
            .map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /** 动态文风键（A/B/C）。 */
    fun momentStyle(): String = settings.getString("moment_style", "B").ifBlank { "B" }

    /** 主动消息文风键（A/B/C）。 */
    fun proactiveStyle(): String = settings.getString("proactive_style", "B").ifBlank { "B" }

    fun saveStyles(momentStyle: String, proactiveStyle: String) {
        settings.putString("moment_style", momentStyle.uppercase().takeIf { it in setOf("A", "B", "C") } ?: "B")
        settings.putString("proactive_style", proactiveStyle.uppercase().takeIf { it in setOf("A", "B", "C") } ?: "B")
    }

    /**
     * 诊断/取样：用指定文风生成一条**主动消息**（不落库），回调文本（失败给 null）。
     * 供设置页「文风示例」与验收使用。
     */
    fun generateProactiveSample(operatorId: String, styleKey: String, onDone: (String?) -> Unit) {
        workScope.launch {
            val text: String? = try {
                val op = chatRepo.getOperator(operatorId)
                if (op == null) { mainScope.launch { onDone("ERR:no_operator") }; return@launch }
                val session = chatRepo.getSessionByOperator(operatorId)
                val messages = session?.let { chatRepo.getMessagesSync(it.id) }.orEmpty()
                val input = ProactiveGenerationInput(
                    operator = op,
                    recentMessages = messages.takeLast(ProactiveMessageComposer.MAX_RECENT_MESSAGES),
                    shortTermSummary = session?.let { chatRepo.getShortTermMemory(it.id)?.content },
                    longTermImpression = chatRepo.getLongTermImpression(operatorId)?.content,
                    relationshipLabel = "",
                    userName = settings.userName,
                    nowLabel = PromptClock.beijingPromptTime(timestamp = Clock.System.now()),
                    kind = ProactiveMessageComposer.KIND_PRIVATE,
                    styleKey = styleKey,
                )
                when (val result = effectiveGenerator.generate(input)) {
                    is ProactiveGenerationResult.Success -> result.preview
                    is ProactiveGenerationResult.Fatal -> "FATAL:" + result.reason
                    is ProactiveGenerationResult.Retryable -> "RETRY:" + result.reason
                    else -> "ERR:unknown_result"
                }
            } catch (t: Throwable) {
                "EX:" + (t.message ?: t::class.simpleName ?: "unknown")
            }
            mainScope.launch { onDone(text) }
        }
    }

    fun planIfNeeded(nowMs: Long): String = runBlocking {
        val operators = chatRepo.getAllOperatorsSync()
        advanceIndependentLife(operators,nowMs)
        if (!settings.autoAiEnabled) return@runBlocking ""
        val planSettings = buildPlanSettings()
        if (life != null && planSettings.idleProactiveChatEnabled && settings.promptEngineV2Enabled) {
            val active = planSettings.contextOperatorIds.orEmpty()
            operators.filter { it.id in active && planSettings.operatorMsgPermission(it.id) &&
                (planSettings.targetMode != "selected" || it.id in planSettings.targetOperatorIds) }
                .sortedBy { DailyContentPlanner.stableHash("${(nowMs + 8 * 3600000L) / 86400000L}|${it.id}") }
                .take(8).forEach { advanceLife(it,nowMs,it.id in planSettings.dispatchedOperatorIds) }
        }
        val plan = DailyContentPlanner.planIfNeeded(nowMs, operators, settings, planSettings, timeZone)
            ?: return@runBlocking ""
        AutomationDiagnostics.summaryJson(plan)
    }

    /** 有到期未投条目的数量（同步；只读 settings）。 */
    fun dueCount(nowMs: Long): Int {
        if (!settings.autoAiEnabled) return 0
        val cycle = DailyContentPlanner.cycleId(nowMs, timeZone)
        val plan = DailyContentPlanner.loadPlan(settings, cycle) ?: return 0
        return DailyContentPlanner.dueEntries(plan, nowMs).size
    }

    /** 下一个到期时刻（毫秒）；没有 pending 条目返回 0。供 Swift 计算 BGTask 触发时机。 */
    fun nextDueAt(nowMs: Long): Long {
        if (!settings.autoAiEnabled) return 0L
        val cycle = DailyContentPlanner.cycleId(nowMs, timeZone)
        val plan = DailyContentPlanner.loadPlan(settings, cycle) ?: return 0L
        return plan.entries.mapNotNull(DailyContentPlanner::nextAttemptAt).minOrNull() ?: 0L
    }

    /**
     * 投递**一条**到期项（一次一条，避免长任务被系统杀）。完成后回主线程：
     * - null：成功投递或按策略跳过；
     * - 非空：需要重试/失败的诊断文案。
     */
    fun deliverNext(nowMs: Long, onDone: (String?) -> Unit) {
        workScope.launch {
            val error = try {
                deliveryMutex.withLock { deliverNextInternal(maxOf(nowMs,clock())) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                "投递异常：${e.message?.take(120) ?: (e::class.simpleName ?: "未知")}"
            }
            mainScope.launch { onDone(error) }
        }
    }

    private suspend fun deliverNextInternal(nowMs: Long): String? {
        if (!settings.autoAiEnabled) return null
        val cycle = DailyContentPlanner.cycleId(nowMs, timeZone)
        val plan = DailyContentPlanner.loadPlan(settings, cycle) ?: return null
        val entry = DailyContentPlanner.dueEntries(plan, nowMs).firstOrNull() ?: return null

        // 先标记 running，避免同一条被并发重复投递。
        val recoverable = entry.kind != DailyContentPlanner.KIND_MOMENT
        DailyContentPlanner.markEntry(
            settings, cycle, entry.id,
            if (recoverable) DailyContentPlanner.STATUS_RECOVERABLE_RUNNING else DailyContentPlanner.STATUS_RUNNING,
            if (recoverable) nowMs.toString() else "",
        )
        val outcome = try {
            deliveryService.deliver(entry.copy(status = DailyContentPlanner.STATUS_PENDING), cycle, nowMs)
        } catch (e: CancellationException) {
            if (!recoverable) DailyContentPlanner.markEntry(
                settings, cycle, entry.id, DailyContentPlanner.STATUS_PENDING, "任务被取消",
            )
            throw e
        } catch (e: Throwable) {
            if (!recoverable) DailyContentPlanner.markEntry(
                settings, cycle, entry.id, DailyContentPlanner.STATUS_PENDING,
                "投递异常：${e.message?.take(80) ?: (e::class.simpleName ?: "未知")}",
            )
            return "投递异常：${e.message?.take(120) ?: (e::class.simpleName ?: "未知")}"
        }

        when (outcome) {
            is DeliveryOutcome.Delivered ->
                DailyContentPlanner.markEntry(
                    settings, cycle, entry.id, DailyContentPlanner.STATUS_SUCCEEDED,
                    outcome.preview.take(60),
                )
            is DeliveryOutcome.Skipped ->
                DailyContentPlanner.markEntry(
                    settings, cycle, entry.id, DailyContentPlanner.STATUS_SKIPPED,
                    "${outcome.code}:${outcome.reason}".take(120),
                )
            is DeliveryOutcome.Retryable ->
                DailyContentPlanner.markEntry(
                    settings, cycle, entry.id, DailyContentPlanner.STATUS_PENDING,
                    "retryable:${outcome.reason}".take(120),
                ).also { reportDeliveryFailure(entry, outcome.diagnostic) }
            is DeliveryOutcome.Fatal ->
                DailyContentPlanner.markEntry(
                    settings, cycle, entry.id, DailyContentPlanner.STATUS_FAILED,
                    "fatal:${outcome.reason}".take(120),
                ).also { reportDeliveryFailure(entry, outcome.diagnostic) }
        }

        return when (outcome) {
            is DeliveryOutcome.Delivered, is DeliveryOutcome.Skipped -> null
            is DeliveryOutcome.Retryable -> outcome.diagnostic
            is DeliveryOutcome.Fatal -> outcome.diagnostic
        }
    }

    /** 用户保存自动内容设置后重建当天计划（异步；不阻塞 UI）。 */    fun rebuildPlan(nowMs: Long) {
        workScope.launch {
            runCatching {
                val operators = chatRepo.getAllOperatorsSync()
                advanceIndependentLife(operators,nowMs)
                if (!settings.autoAiEnabled) {
                    postScheduleChange()
                    return@launch
                }
                val planSettings = buildPlanSettings()
                DailyContentPlanner.rebuildTodayPlan(nowMs, operators, settings, planSettings, timeZone)
                postScheduleChange()
            }
        }
    }

    /** 计划诊断 JSON（供设置页「计划诊断」子页；同步只读 settings）。 */
    fun diagnosticsJson(): String = AutomationDiagnostics.toJson(settings, clock(), timeZone)

    // ------------------------------------------------------------------
    // 开关
    // ------------------------------------------------------------------

    fun isEnabled(): Boolean = settings.autoAiEnabled || (settings.promptEngineV2Enabled && settings.independentLifeEnabled)

    fun enable() {
        settings.autoAiEnabled = true
        postScheduleChange()
    }

    fun disable() {
        settings.autoAiEnabled = false
        postScheduleChange()
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** PLF 反馈：主动消息投递失败 = 对上一版（本条生成）的否定；只记录，不阻断投递状态机。 */
    private fun reportDeliveryFailure(entry: DailyContentPlanner.DailyPlanEntry, diagnostic: String) {
        val runtime = plf ?: return
        if (!runtime.isEnabled(PlfSurface.PROACTIVE)) return
        runCatching { runtime.onReplyRejected(entry.operatorId, PlfSurface.PROACTIVE, diagnostic, "") }
    }

    private suspend fun buildPlanSettings(): DailyPlanSettings {        val dispatched = chatRepo.getActiveDispatches()
            .flatMap { it.operatorIds.split(",") }
            .map(String::trim)
            .filter(String::isNotBlank)
            .toSet()
        val contextOperatorIds = chatRepo.getAllSessionsSync().map { it.operatorId }.toSet()
        return DailyPlanSettings.fromSettings(settings, dispatched, contextOperatorIds)
    }
}

/**
 * [ProactiveDeliveryStore] 的 ChatRepository 适配（生产）。
 */
internal class ChatRepositoryProactiveStore(
    private val repo: ChatRepository,
) : ProactiveDeliveryStore {

    override suspend fun getOperator(operatorId: String): Operator? = repo.getOperator(operatorId)

    override suspend fun getSession(operatorId: String): ChatSession? = repo.getSessionByOperator(operatorId)

    override suspend fun getMessages(sessionId: String): List<ChatMessage> = repo.getRecentMessagesSync(sessionId,64L).asReversed()

    override suspend fun getLastUserMessageAt(sessionId: String): Long? = repo.getLastUserMessageTime(sessionId)

    override suspend fun getShortTermSummary(sessionId: String): String? =
        repo.getShortTermMemory(sessionId)?.content

    override suspend fun getLongTermImpression(operatorId: String): String? =
        repo.getLongTermImpression(operatorId)?.content

    override suspend fun getActiveDispatchOperatorIds(): Set<String> =
        repo.getActiveDispatches()
            .flatMap { it.operatorIds.split(",") }
            .map(String::trim)
            .filter(String::isNotBlank)
            .toSet()

    override suspend fun hasCommittedPrivateDelivery(cycle: String, operatorId: String): Boolean =
        repo.hasCommittedPrivateDelivery(cycle, operatorId)

    override suspend fun committedPrivateCounts(cycle: String, operatorId: String): Pair<Int, Int> =
        repo.committedPrivateCounts(cycle, operatorId)

    override suspend fun commitAiJsonDelivery(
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
    ): Long {
        val messageId = repo.getNextMessageId()
        repo.commitProactiveMessage(
            deliveryId,
            claimedAt,
            sessionId,
            ChatMessage(
                id = messageId,
                sessionId = sessionId,
                senderName = senderName,
                content = json,
                type = "ai_json",
                mode = mode,
                emotion = emotion,
                activity = state,
                location = location,
                timestamp = timestamp,
                isMe = false,
            ),
        )
        return messageId
    }

    override suspend fun claimDelivery(deliveryId: String, now: Long): Boolean =
        repo.claimDailyDelivery(deliveryId, now)

    override suspend fun completeDelivery(deliveryId: String, now: Long) {
        repo.completeDailyDelivery(deliveryId, now)
    }

    override suspend fun releaseDelivery(deliveryId: String, now: Long) {
        repo.releaseDailyDelivery(deliveryId, now)
    }
}

/**
 * [ProactiveReplyGenerator] 的生产实现：复用既有 [DefaultReplyCodec] + `OfflineModeResponse` JSON 编码，
 * 模型调用走 [StreamingClient]（真实 provider）。
 */
internal class IosProactiveReplyGenerator(
    private val resolver: ProviderConfigResolver,
    private val client: StreamingClient = RealProviderStreamingClient(resolver),
    private val codec: DefaultReplyCodec = DefaultReplyCodec(),
    private val plf: PlfRuntime? = null,
) : ProactiveReplyGenerator {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    override suspend fun generate(input: ProactiveGenerationInput): ProactiveGenerationResult {
        val config = resolver.resolve()
        if (!config.isConfigured) return ProactiveGenerationResult.Fatal("模型未配置：${config.missingReason}")

        val operatorId = input.operator.id
        val runtime = plf?.takeIf { it.isEnabled(PlfSurface.PROACTIVE) }
        val plfSuffix = runtime?.systemSuffix(
            PlfPromptRequest(
                operatorId = operatorId,
                motive = "",
                text = input.shortTermSummary.orEmpty(),
                persona = input.operator.privatePrompt.ifBlank { input.operator.description },
                surface = PlfSurface.PROACTIVE,
                factsPresent = input.recentMessages.isNotEmpty() || !input.shortTermSummary.isNullOrBlank(),
            ),
        ).orEmpty()
        val prompt = ProactiveMessageComposer.compose(
            ProactiveMessageComposer.Input(
                operator = input.operator,
                recentMessages = input.recentMessages,
                shortTermSummary = input.shortTermSummary,
                longTermImpression = input.longTermImpression,
                relationshipLabel = input.relationshipLabel,
                userName = input.userName,
                nowLabel = input.nowLabel,
                kind = input.kind,
                previousProactiveText = input.previousProactiveText,
                soloActivity = input.soloActivity,
                styleKey = input.styleKey,
            ),
            plfSuffix = plfSuffix,
        )
        val baseMessages = listOf(
            AiMessage(role = "system", content = prompt.system),
            AiMessage(role = "user", content = prompt.user),
        )

        var lastDialogue: String? = null
        var lastEvaluation: PlfReplyEvaluation? = null
        var lastNormalized: OfflineModeResponse? = null
        repeat(2) { attempt ->
            val messages = if (attempt == 0) {
                baseMessages
            } else {
                baseMessages + AiMessage(role = "user", content = PlfReplyEvaluator.retryHint(lastEvaluation!!))
            }
            val raw = try {
                client.complete(messages, if (attempt == 0) "ProactivePrivate" else "ProactivePrivatePlfRetry")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (attempt == 0 && lastEvaluation?.hardFailed == true) {
                    return@repeat // 硬失败重试的网络错误：交给下一轮或末尾删句兜底
                }
                return ProactiveGenerationResult.Retryable(e.message?.take(160) ?: (e::class.simpleName ?: "网络错误"))
            }
            val normalized = codec.normalize(raw)
            val dialogue = (
                normalized.segments.orEmpty().firstOrNull { it.type.equals("dialogue", true) && it.content.isNotBlank() }?.content
                    ?: normalized.dialogue.takeIf { it.isNotBlank() }
                )?.trim().orEmpty()
            if (dialogue.isBlank()) {
                if (attempt == 0) return@repeat
                return ProactiveGenerationResult.Retryable("模型未返回可用的台词")
            }
            if (runtime == null) return buildSuccess(dialogue, normalized)
            val evaluation = runtime.evaluateAndRecord(operatorId, PlfSurface.PROACTIVE, dialogue)
            lastDialogue = dialogue
            lastNormalized = normalized
            lastEvaluation = evaluation
            if (!evaluation.hardFailed) return buildSuccess(dialogue, normalized)
        }

        // 重生成后仍命中硬规则 → 按句删除命中片段（不替换修辞）；删到空则视为失败。
        val dialogue = lastDialogue
        val evaluation = lastEvaluation
        val normalized = lastNormalized
        if (runtime != null && dialogue != null && evaluation != null && normalized != null && evaluation.hardFailed) {
            val cleaned = PlfReplyEvaluator.stripHardSentences(dialogue, evaluation)
            if (cleaned.isNotBlank()) return buildSuccess(cleaned, normalized)
        }
        return ProactiveGenerationResult.Retryable("模型未返回可用的台词")
    }

    private fun buildSuccess(
        dialogue: String,
        normalized: OfflineModeResponse,
    ): ProactiveGenerationResult {
        val response = OfflineModeResponse(
            emotion = normalized.emotion,
            state = normalized.state,
            location = normalized.location,
            segments = listOf(Segment(type = "dialogue", content = dialogue)),
        )
        val content = json.encodeToString(OfflineModeResponse.serializer(), response)
        return ProactiveGenerationResult.Success(
            json = content,
            preview = dialogue,
            emotion = response.emotion,
            state = response.state,
            location = response.location,
        )
    }
}


internal fun postScheduleChange() {
    platform.Foundation.NSNotificationCenter.defaultCenter.postNotificationName(
        aName = "knockknock.schedule.changed", `object` = null, userInfo = null)
}
