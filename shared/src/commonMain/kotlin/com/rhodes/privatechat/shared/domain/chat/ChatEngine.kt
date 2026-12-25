@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.context.DefaultPersonaBehaviorHooks
import com.rhodes.privatechat.shared.domain.persona.context.PersonaBehaviorHooks
import com.rhodes.privatechat.shared.domain.persona.context.PersonaTurnEvent
import com.rhodes.privatechat.shared.domain.plf.PlfFeedbackPort
import com.rhodes.privatechat.shared.domain.plf.PlfSurface
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.OfflineModeResponse
import com.rhodes.privatechat.shared.model.PrivateTurnState
import com.rhodes.privatechat.shared.model.ReplyTurn
import com.rhodes.privatechat.shared.model.ReplyTurnStatus
import com.rhodes.privatechat.shared.model.Segment
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.time.TimeSource

private val engineJson = Json { ignoreUnknownKeys = true }

/**
 * 私聊轮次引擎（规格卡 private-chat-engine-spec.md 20 条行为契约的域实现）。
 *
 * Android oracle：app/.../viewmodel/ChatViewModel.kt（sendMessage:1298 / cancelSessionRequests:1258 /
 * resumePersistedReply:1796 / sendImageMessage:1819 / recallMessage:2083 / retryFailedMessage:2150 /
 * recallMessageSegment:2173 / regenerateAiMessage:2363 / continueAiMessage:2443 / resumeImageReply:2742）。
 *
 * 分层（lead 裁决）：
 * - 内存层：isLoading / sessionGenerations / pendingUserMessageIds / chatAiJobs / retryingMessageIds…（本类）；
 * - 持久化租约层：reply_turns pending→running→succeeded/failed/cancelled（TurnStateMachine + ChatStore）；
 * - 恢复语义：iOS 无 WorkManager——启动 reconcile（onAppStartReconcile）+ 前台补算（resumePersistedReply /
 *   resumeSessionTurns），领域层不依赖 BGTask（规格卡 R1 lead 裁决）；
 * - 流式：只依赖 StreamingClient 抽象，Ktor Darwin 取消语义（T9 验证）留在宿主接线；整包落库（R2 裁决）。
 */
class ChatEngine(
    private val scope: CoroutineScope,
    private val store: ChatStore,
    private val allocator: MessageIdAllocator,
    private val settings: SettingsRepository,
    private val assembler: PromptAssembler,
    private val aiClient: StreamingClient,
    private val codec: ModelOutputCodec = DefaultReplyCodec(),
    private val clock: ChatClock = SystemChatClock(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val config: ChatEngineConfig = ChatEngineConfig(),
    /** T35 D1/D2 对齐模式（默认 = 引擎既有行为，shared 既有测试零改动）。 */
    private val semantics: ChatEngineSemantics = ChatEngineSemantics(),
    private val events: EngineEventSink = EngineEventSink {},
    private val visionConfigured: () -> Boolean = { false },
    private val visionAnalyze: suspend (imageForModel: String) -> String? = { null },
    private val imageForModelResolver: (uri: String) -> String? = { null },
    private val chatConfigError: () -> String? = { null },
    private val promptBuildDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    /** PLF 反馈闭环端口（默认 [PlfFeedbackPort.NONE]：关闭时零行为变化）。 */
    private val plfFeedback: PlfFeedbackPort = PlfFeedbackPort.NONE,
    /**
     * M2-E Behavior pre/post hooks（默认 NONE：零行为变化）。
     * 仅在「用户消息持久化成功并取得租约后」调用 pre；仅在「AI 回复持久化成功」后调用 post；失败不影响聊天。
     */
    private val personaHooks: PersonaBehaviorHooks = PersonaBehaviorHooks.NONE,
    /** M2-E 安全诊断回调（只输出稳定结果码，不含私人内容/异常 message；默认丢弃）。 */
    private val onPersonaDiagnostic: (String) -> Unit = {},
) {
    private val turns = TurnStateMachine(store)

    /**
     * M2-E：调用 Persona pre / post hook。契约：
     * - 不抛出任何异常（除 CancellationException 透传）；失败只记录安全诊断码，不影响消息/回复持久化结果。
     * - persistedMessageId 必须是真实已落库的消息 ID（pre=用户消息；post=AI 回复消息）。
     * - turnId 使用真实 replyTurnId（reply_turns.turnId = TurnStateMachine.turnId(sessionId,msgId)）。
     */
    private suspend fun invokePersonaHook(
        phase: String,
        session: ChatSession,
        turnId: String,
        persistedMessageId: String,
        userText: String,
        assistantText: String,
        mode: String,
        cause: String,
        preBudgetMs: Long? = null,
    ) {
        if (personaHooks === PersonaBehaviorHooks.NONE) return
        if (turnId.isBlank() || persistedMessageId.isBlank()) {
            onPersonaDiagnostic("persona_${phase}_skipped:missing_identity")
            return
        }
        try {
            val event = PersonaTurnEvent(
                characterId = session.operatorId,
                sessionId = session.id,
                turnId = turnId,
                phase = phase,
                nowMs = clock.nowMillis(),
                persistedMessageId = persistedMessageId,
                userText = userText,
                assistantText = assistantText,
                surface = "private",
                mode = mode,
                isAuto = false,
                cause = cause,
                preBudgetMs = preBudgetMs,
            )
            val outcome = if (phase == DecisionPhase.PRE) personaHooks.pre(event) else personaHooks.post(event)
            if (outcome != null) onPersonaDiagnostic("persona_${phase}_${DefaultPersonaBehaviorHooks.describeOutcome(outcome)}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            onPersonaDiagnostic("persona_${phase}_failed:${e::class.simpleName ?: "error"}")
        }
    }

    // === 内存层状态（oracle :182-230）===
    private val stateMutex = Mutex()
    private val _loadingSessions = MutableStateFlow<Set<String>>(emptySet())
    val loadingSessions: StateFlow<Set<String>> = _loadingSessions.asStateFlow()
    private val sessionGenerations = mutableMapOf<String, Long>()
    private val pendingUserMessageIds = mutableMapOf<String, MutableSet<Long>>()
    private val retryingMessageIds = mutableSetOf<Long>()
    private val recalledSourceMessageIds = mutableSetOf<Long>()
    private val chatAiJobs = mutableMapOf<String, Job>()
    private val promptBuildJobs = mutableMapOf<String, Job>()
    private val activeReplySourceIds = mutableMapOf<String, Long>()
    private val activeRequestBySession = mutableMapOf<String, Long>()
    private val chatAiMutexes = mutableMapOf<String, Mutex>()
    private val restartCleanupJobs = mutableMapOf<String, Job>()
    private val sessionOperations = mutableMapOf<String, MutableSet<Job>>()
    private val clearingSessions = mutableSetOf<String>()
    private var requestSequence = 0L
    private var leaseTokenCounter = 0L

    private fun newRequestId(): Long = ++requestSequence
    private fun newLeaseToken(): String =
        "lease-${++leaseTokenCounter}-${clock.nowMillis()}-${Random.nextInt(0xFFFF).toString(16)}"

    private suspend fun <T> withState(block: () -> T): T = stateMutex.withLock { block() }

    /** Also track preparation, before a model job or reply lease has been registered. */
    private fun launchSessionOperation(
        sessionId: String, generation: Long, onRejected: () -> Unit = {}, block: suspend () -> Unit,
    ): Job = scope.launch {
        val accepted = inSessionOperation(sessionId, generation, false) { block(); true }
        if (!accepted) onRejected()
    }

    private suspend fun <T> inSessionOperation(sessionId: String, generation: Long, rejected: T, block: suspend () -> T): T {
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]!!
        val accepted = withState {
            if (sessionId in clearingSessions || generationOf(sessionId) != generation) false
            else { sessionOperations.getOrPut(sessionId) { mutableSetOf() }.add(job); true }
        }
        if (!accepted) return rejected
        try { return block() } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                withState { sessionOperations[sessionId]?.let { it.remove(job); if (it.isEmpty()) sessionOperations.remove(sessionId) } }
            }
        }
    }

    /** Drain old send/image/mutation workers before deleting the conversation. */
    suspend fun clearPrivateHistory(sessionId: String, clear: suspend () -> Unit) {
        val jobs = withState {
            check(clearingSessions.add(sessionId)) { "正在清空，请稍候" }
            sessionGenerations[sessionId] = generationOf(sessionId) + 1L
            (sessionOperations[sessionId].orEmpty() + listOfNotNull(chatAiJobs[sessionId], promptBuildJobs[sessionId]))
                .toSet()
        }
        try {
            jobs.forEach { it.cancel(CancellationException("private chat history cleared")) }
            jobs.forEach { it.join() }
            clear()
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                withState {
                    sessionGenerations[sessionId] = generationOf(sessionId) + 1L
                    clearingSessions.remove(sessionId)
                    pendingUserMessageIds.remove(sessionId)
                    activeReplySourceIds.remove(sessionId)
                    activeRequestBySession.remove(sessionId)
                    _loadingSessions.value = _loadingSessions.value - sessionId
                }
            }
        }
    }

    private fun generationOf(sessionId: String): Long = sessionGenerations[sessionId] ?: 0L

    private suspend fun beginLoading(sessionId: String, requestId: Long) = withState {
        activeRequestBySession[sessionId] = requestId
        _loadingSessions.value = _loadingSessions.value + sessionId
    }

    private suspend fun finishLoading(sessionId: String, requestId: Long) = withState {
        if (activeRequestBySession.remove(sessionId) == requestId) {
            _loadingSessions.value = _loadingSessions.value - sessionId
        }
    }

    private suspend fun aiMutexFor(sessionId: String): Mutex = withState {
        chatAiMutexes.getOrPut(sessionId) { Mutex() }
    }

    /** oracle cancelSessionRequests :1258-1266 —— generation 递增使一切在飞轮次失效。 */
    fun cancelSessionRequests(sessionId: String) {
        scope.launch {
            val (cleanupJob, aiJob, promptJob) = withState {
                sessionGenerations[sessionId] = (sessionGenerations[sessionId] ?: 0L) + 1L
                pendingUserMessageIds.remove(sessionId)
                activeRequestBySession.remove(sessionId)
                _loadingSessions.value = _loadingSessions.value - sessionId
                activeReplySourceIds.remove(sessionId)
                Triple(
                    restartCleanupJobs.remove(sessionId),
                    chatAiJobs.remove(sessionId),
                    promptBuildJobs.remove(sessionId),
                )
            }
            cleanupJob?.cancel()
            aiJob?.cancel()
            promptJob?.cancel()
        }
    }

    /**
     * 时间线失效（oracle sessionGenerations.merge 的独立入口）：会话切换/读档/重启时若不存在
     * 在飞任务（或已在飞任务未被取消），跨代写入由管线内 generation 复核拦截（oracle :1470-1476/:1592）。
     */
    fun invalidateSession(sessionId: String) {
        scope.launch {
            withState { sessionGenerations[sessionId] = (sessionGenerations[sessionId] ?: 0L) + 1L }
        }
    }

    // === 发送主流程（oracle sendMessage :1298-1794）===

    /** 发送用户文本；guard 拒绝返回 null。返回值为 pipeline Job。 */
    fun sendMessage(
        textOverride: String?,
        session: ChatSession,
        mode: String,
        persistedContentOverride: String? = null,
        retryMessageId: Long? = null,
        messageTypeOverride: String? = null,
        replyTurnIdOverride: String? = null,
        replyLeaseTokenOverride: String? = null,
        onResponseComplete: (Boolean) -> Unit = {},
    ): Job? {
        val text = (textOverride ?: "").trim()
        if (text.isEmpty()) return null // oracle :1316
        chatConfigError()?.let { error -> // oracle :1317-1322
            retryMessageId?.let { scope.launch { withState { retryingMessageIds.remove(it) } } }
            events.emit(EngineEvent.Toast(error))
            return null
        }
        val requestId = newRequestId()
        val generation = generationOf(session.id)
        return launchSessionOperation(session.id, generation, { onResponseComplete(false) }) {
            runSendPipeline(
                session = session,
                text = text,
                mode = mode,
                persistedContentOverride = persistedContentOverride,
                retryMessageId = retryMessageId,
                messageTypeOverride = messageTypeOverride,
                replyTurnIdOverride = replyTurnIdOverride,
                replyLeaseTokenOverride = replyLeaseTokenOverride,
                generation = generation,
                requestId = requestId,
                onResponseComplete = onResponseComplete,
            )
        }
    }

    /**
     * 中断恢复（oracle resumePersistedReply :1796-1817）：消息必须是 isMe 且属该会话；
     * type 重置（gift_reply_failed→gift_hidden，其余→text）后走重试分支；租约令牌透传。
     * iOS：由启动 reconcile + 前台补算驱动，无 WorkManager（R1 裁决）。
     */
    suspend fun resumePersistedReply(
        sessionId: String,
        messageId: Long,
        replyTurnId: String? = null,
        replyLeaseToken: String? = null,
    ): Boolean = inSessionOperation(sessionId, withState { generationOf(sessionId) }, false) {
        resumePersistedReplyCurrent(sessionId, messageId, replyTurnId, replyLeaseToken)
    }

    private suspend fun resumePersistedReplyCurrent(
        sessionId: String, messageId: Long, replyTurnId: String?, replyLeaseToken: String?,
    ): Boolean {
        val session = store.getSession(sessionId)
        val message = store.getMessageById(messageId)?.takeIf { it.sessionId == sessionId && it.isMe }
        if (session == null || message == null) return true // oracle :1798-1803
        store.updateMessageType(messageId, if (message.type == "gift_reply_failed") "gift_hidden" else "text")
        val isGift = message.type == "gift_reply_failed" || message.type == "gift_hidden"
        val deferred = CompletableDeferred<Boolean>()
        val job = sendMessage(
            textOverride = if (isGift) PrivateReplyFormat.giftPromptText(message.content) else message.content,
            session = session,
            mode = message.mode,
            retryMessageId = messageId,
            messageTypeOverride = if (isGift) "gift_hidden" else null,
            replyTurnIdOverride = replyTurnId,
            replyLeaseTokenOverride = replyLeaseToken,
            onResponseComplete = { deferred.complete(it) },
        )
        if (job == null) return true
        return deferred.await()
    }

    // === 表情消息（仅线上模式；不进入识图管线）===

    /**
     * 发送表情。
     *
     * 与图片的关键差别：**不做视觉识别**。表情的语义在目录里已经是文字（情绪名 + 画面描述），
     * 落库只保存 [EmojiMessageContract] JSON 供回放渲染，送模型的是一句纯文本
     * `用户发送了一个表情：生气（深红底 + 皱眉）`。因此这里不检查 `visionConfigured()`。
     *
     * 仅线上模式可用：线下/导演模式没有真实模型可理解语义，调用方应提前拦截。
     */
    fun sendEmojiMessage(
        emoji: ChatEmoji,
        session: ChatSession,
        mode: String,
        existingMessageId: Long? = null,
        replyLeaseTokenOverride: String? = null,
        onResponseComplete: (Boolean) -> Unit = {},
    ): Job? {
        if (mode != "online") {
            events.emit(EngineEvent.Toast("表情仅支持线上模式发送"))
            return null
        }
        val payload = EmojiMessageContract.encode(emoji.id, emoji.label, emoji.description)
        return sendMessage(
            textOverride = EmojiCatalog.promptText(emoji),
            session = session,
            mode = mode,
            persistedContentOverride = payload,
            retryMessageId = existingMessageId,
            messageTypeOverride = EmojiCatalog.MESSAGE_TYPE,
            replyLeaseTokenOverride = replyLeaseTokenOverride,
            onResponseComplete = onResponseComplete,
        )
    }

    /** 表情回复恢复：从 JSON 还原语义后重走 [sendEmojiMessage]。 */
    suspend fun resumeEmojiReply(sessionId: String, messageId: Long, replyLeaseToken: String? = null): Boolean =
        inSessionOperation(sessionId, withState { generationOf(sessionId) }, false) {
            resumeEmojiReplyCurrent(sessionId, messageId, replyLeaseToken)
        }

    private suspend fun resumeEmojiReplyCurrent(sessionId: String, messageId: Long, replyLeaseToken: String?): Boolean {
        val session = store.getSession(sessionId) ?: return false
        val message = store.getMessageById(messageId)
            ?.takeIf { it.sessionId == sessionId && it.isMe && it.type == EmojiCatalog.MESSAGE_TYPE }
            ?: return false
        val parsed = EmojiMessageContract.parse(message.content) ?: return false
        val emoji = EmojiCatalog.find(parsed.emojiId) ?: return false
        val deferred = CompletableDeferred<Boolean>()
        val job = sendEmojiMessage(
            emoji = emoji,
            session = session,
            mode = message.mode,
            existingMessageId = messageId,
            replyLeaseTokenOverride = replyLeaseToken,
            onResponseComplete = { deferred.complete(it) },
        )
        if (job == null) return false
        return deferred.await()
    }

    /**
     * 图片回复恢复（oracle resumeImageReply :2742-2756）：从图片 JSON 还原 uri/caption 后
     * 重走 sendImageMessage(existingMessageId=…)。
     */
    suspend fun resumeImageReply(sessionId: String, messageId: Long, replyLeaseToken: String? = null): Boolean =
        inSessionOperation(sessionId, withState { generationOf(sessionId) }, false) {
            resumeImageReplyCurrent(sessionId, messageId, replyLeaseToken)
        }

    private suspend fun resumeImageReplyCurrent(sessionId: String, messageId: Long, replyLeaseToken: String?): Boolean {
        val session = store.getSession(sessionId)
        if (session == null) return false
        val message = store.getMessageById(messageId)?.takeIf { it.sessionId == sessionId && it.isMe && it.type == "image" }
            ?: return false
        val image = ImageMessageContract.parse(message.content) ?: return false
        if (image.imageUri.isBlank()) return false
        val imageForModel = imageForModelResolver(image.imageUri) ?: return false
        val deferred = CompletableDeferred<Boolean>()
        val job = sendImageMessage(
            imageUri = image.imageUri,
            imageForModel = imageForModel,
            caption = image.caption,
            existingMessageId = messageId,
            replyLeaseTokenOverride = replyLeaseToken,
            session = session,
            mode = message.mode,
            onReplyComplete = { deferred.complete(it) },
        )
        if (job == null) return false
        return deferred.await()
    }

    /** 启动 reconcile（R1 裁决）：捞出杀进程遗留的可重试 turn，由前台补算驱动。 */
    suspend fun onAppStartReconcile(): List<String> {
        runCatching { turns.cleanupOrphanedSucceededTurns() }
        return runCatching { turns.retryableIds(since = 0L, now = clock.nowMillis()) }
            .getOrDefault(emptyList())
    }

    /** 前台补算：进入会话时把该会话全部可重试 turn 驱动一遍（resumePersistedReply）。返回成功数。 */
    suspend fun resumeSessionTurns(sessionId: String): Int {
        var resumed = 0
        val ids = turns.retryableIds(since = 0L, now = clock.nowMillis())
        for (id in ids) {
            val turn = store.getTurn(id) ?: continue
            if (turn.sessionId != sessionId || turn.triggerKind != "manual") continue
            val sourceId = turn.sourceMessageId ?: continue
            if (resumePersistedReply(sessionId, sourceId, replyTurnId = id)) resumed++
        }
        return resumed
    }

    /**
     * 核心发送管线（oracle :1329-1794 逐段对应）。
     * 返回 responseStored（可见回复是否落库并完成租约）。
     */
    private suspend fun runSendPipeline(
        session: ChatSession,
        text: String,
        mode: String,
        persistedContentOverride: String?,
        retryMessageId: Long?,
        messageTypeOverride: String?,
        replyTurnIdOverride: String?,
        replyLeaseTokenOverride: String?,
        generation: Long,
        requestId: Long,
        onResponseComplete: (Boolean) -> Unit,
    ): Boolean {
        var msgId = retryMessageId ?: 0L
        var aiMsgId = 0L
        var mutexLocked = false
        var userMessagePersisted = false
        var responseStored = false
        /** D1：本轮是否被宿主取消（legacy 语义下取消路径完全不写 DB）。 */
        var cancelledByHost = false
        var batchIds = emptySet<Long>()
        var pipelineStage = "user_message_prepare"
        var replyTurnId = ""
        var replyLeaseToken = ""
        val turnBudgetMs = config.effectiveTurnBudgetMs // oracle :1344 进轮固化
        val turnStartedAt = timeSource.markNow()

        try {
            // 重启清理等待（oracle :1363-1388）：join ≤10s，超时取消继续发送。
            val restartCleanup = withState { restartCleanupJobs[session.id] }
            if (restartCleanup?.isActive == true) {
                val completed = kotlinx.coroutines.withTimeoutOrNull(config.restartCleanupJoinMillis) {
                    restartCleanup.join()
                    true
                } == true
                if (!completed) {
                    restartCleanup.cancel()
                    restartCleanup.join()
                }
            }
            if (msgId == 0L) {
                pipelineStage = "user_message_id"
                msgId = withTimeout(config.messageWriteBudgetMs) { allocator.allocate() } // oracle :1391
            }
            val hiddenGift = messageTypeOverride == "gift_hidden"
            // 表情：落库保存 JSON 载荷（回放渲染用），送模型的仍是 text（纯文字语义）。
            val isEmojiMessage = messageTypeOverride == EmojiCatalog.MESSAGE_TYPE
            val persistedContent = when {
                isEmojiMessage -> persistedContentOverride ?: text
                hiddenGift -> persistedContentOverride ?: text
                else -> text
            }
            val userMessage = ChatMessage(
                id = msgId, sessionId = session.id,
                senderName = "我", content = persistedContent,
                type = messageTypeOverride ?: "text", mode = mode,
                timestamp = clock.nowMillis(), isMe = true,
            )
            if (retryMessageId == null) {
                pipelineStage = "user_message_write"
                replyTurnId = replyTurnIdOverride ?: TurnStateMachine.turnId(session.id, msgId)
                val now = clock.nowMillis()
                withTimeout(config.messageWriteBudgetMs) { // oracle :1410-1415
                    store.sendMessageAndCreateReplyTurn(
                        session.id, userMessage,
                        ReplyTurn(replyTurnId, session.id, "private", if (hiddenGift) "gift" else "manual", msgId, "", mode, "pending", 0, now, "", 0, null, "", now, now, 0),
                    )
                }
                val persisted = withTimeout(config.messageWriteBudgetMs) { // oracle :1418-1420
                    store.getMessageById(msgId)?.let { it.sessionId == session.id && it.isMe } == true
                }
                check(persisted) { "用户消息写入后无法从数据库读回" }
            } else {
                replyTurnId = replyTurnIdOverride ?: TurnStateMachine.turnId(session.id, msgId)
                if (store.getTurn(replyTurnId) == null) { // oracle :1425-1428
                    val now = clock.nowMillis()
                    store.createTurnIfAbsent(
                        ReplyTurn(replyTurnId, session.id, "private", if (messageTypeOverride == "gift_hidden") "gift" else "manual", msgId, "", mode, "pending", 0, now, "", 0, null, "", now, now, 0),
                    )
                }
                withTimeout(config.messageWriteBudgetMs) { store.updateMessageType(msgId, messageTypeOverride ?: "text") } // oracle :1430
            }
            userMessagePersisted = true
            replyLeaseToken = replyLeaseTokenOverride ?: newLeaseToken()
            // claim 租约（oracle :1446-1455）；iOS 语义：claim 被拒 → 消息已保存，
            // 由启动 reconcile / 前台补算补答（无 WorkManager，R1 裁决）。
            if (replyLeaseTokenOverride == null) {
                val claim = turns.claim(replyTurnId, replyLeaseToken, clock.nowMillis(), clock.nowMillis() + turnBudgetMs)
                if (claim is TurnStateMachine.ClaimResult.Denied) {
                    events.emit(EngineEvent.ClaimDenied(session.id, msgId, replyTurnId))
                    if (retryMessageId == null) events.emit(EngineEvent.Toast("消息已保存，回复稍后自动补上"))
                    return false
                }
            }
            // M2-E：用户消息事务已提交并读回确认（userMessagePersisted=true）且领到回复租约后才执行 Behavior pre。
            // 消息保存失败/claim 被拒时不会到这里（claim 被拒的补答会在 resume 后以同一 turnId 再进入并幂等处理）。
            invokePersonaHook(
                phase = DecisionPhase.PRE, session = session, turnId = replyTurnId,
                persistedMessageId = msgId.toString(), userText = text, assistantText = "",
                mode = mode, cause = "private_send",
                preBudgetMs = minOf(
                    config.personaPreBudgetMs,
                    (turnBudgetMs - turnStartedAt.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L),
                ),
            )
            batchIds = setOf(msgId)
            withState { pendingUserMessageIds.getOrPut(session.id) { mutableSetOf() }.add(msgId) }
            events.emit(EngineEvent.UnhideSession(session.id))
            pipelineStage = "ai_message_id"
            aiMsgId = withTimeout(config.messageWriteBudgetMs) { allocator.allocate() } // oracle :1465
            pipelineStage = "ai_mutex_wait"
            val aiMutex = aiMutexFor(session.id)
            aiMutex.lock()
            mutexLocked = true
            if (generationOf(session.id) != generation) return false // oracle :1470-1476
            val currentJob = kotlinx.coroutines.currentCoroutineContext()[Job]
            withState {
                if (currentJob != null) chatAiJobs[session.id] = currentJob
                activeReplySourceIds[session.id] = msgId
            }
            beginLoading(session.id, requestId)
            // 250ms 防抖 + pendingIds 复核（oracle :1482-1492）。
            delay(config.debounceBeforeAiMillis)
            val pendingIds = withState { pendingUserMessageIds[session.id]?.toSet().orEmpty() }
            if (msgId !in pendingIds) return false // supersede → finally 释放租约，恢复补答
            val candidateIds = listOf(msgId)
            val batchMessages = candidateIds.mapNotNull { store.getMessageById(it)?.takeIf { row -> row.sessionId == session.id } }
                .asSequence()
                .filter { it.id in candidateIds }
                .sortedBy { it.id }
                .fold(mutableListOf<ChatMessage>()) { acc, message ->
                    if (acc.isEmpty() || acc.sumOf { it.content.length } + message.content.length <= config.maxMergedUserChars) acc += message
                    acc
                }
            batchIds = batchMessages.map { it.id }.ifEmpty { listOf(msgId) }.toSet()
            withState { pendingUserMessageIds[session.id]?.removeAll(batchIds.toSet()) }

            var retryCount = 0
            var lastError: Throwable? = null
            var effectiveHistoryMessages = settings.historyMessages
            fun remainingTurnBudget(): Long =
                (turnBudgetMs - turnStartedAt.elapsedNow().inWholeMilliseconds).coerceAtLeast(1L)

            while (retryCount < config.maxRetries) { // oracle :1534-1722
                try {
                    pipelineStage = "prompt_build"
                    val oldPromptJob = withState { promptBuildJobs.remove(session.id) }
                    oldPromptJob?.cancel()
                    val promptBudget = minOf(config.promptBuildBudgetMs, remainingTurnBudget()) // oracle :1546
                    val promptJob = scope.async(promptBuildDispatcher) {
                        assembler.build(
                            PromptBuildRequest(
                                session = session,
                                userContent = text,
                                glossaryUserText = batchMessages.lastOrNull {
                                    it.isMe && it.type == "text" && it.id == msgId
                                }?.content.orEmpty(),
                                historyLimitOverride = effectiveHistoryMessages,
                                excludeMessageIds = batchIds,
                                mode = mode,
                                turnId = replyTurnId,
                            )
                        )
                    }
                    withState { promptBuildJobs[session.id] = promptJob }
                    val apiMessages = try {
                        withChatStageTimeout("private", "prompt_build", promptBudget) { promptJob.await() } // oracle :1547-1552
                    } catch (error: ChatStageTimeoutException) {
                        promptJob.cancel()
                        throw error
                    }
                    withState { if (promptBuildJobs[session.id] === promptJob) promptBuildJobs.remove(session.id) }
                    pipelineStage = "ai_request"
                    val parsed = generateCompleteReply(apiMessages, mode, remainingTurnBudget()) // oracle :1565
                    val protocolComplete = VisibleReplyContract.isCompletePrivateReply(parsed, mode)
                    val sanitizedParsed = VisibleReplyContract.sanitizePrivateResponse(parsed).let { response -> // oracle :1572-1576
                        if (VisibleReplyContract.isCompletePrivateReply(response, mode)) response
                        else response.copy(segments = listOf(Segment(type = "dialogue", content = VisibleReplyContract.replyPreview(response).ifBlank { "模型回复内容格式异常，请重试。" })))
                    }
                    val serializedJson = runCatching { engineJson.encodeToString(OfflineModeResponse.serializer(), sanitizedParsed) }
                        .getOrElse { sanitizedParsed.toString() }
                    val rawJson = codec.cleanJson(serializedJson)
                    val hasVisibleReply = rawJson.isNotBlank() && VisibleReplyContract.isCompletePrivateReply(sanitizedParsed, mode)
                    val aiResponseCount = if (hasVisibleReply) VisibleReplyContract.visiblePrivateSegmentCount(sanitizedParsed, mode) else 0
                    if (hasVisibleReply) {
                        if (generationOf(session.id) != generation) return false // oracle :1592
                        pipelineStage = "ai_reply_write"
                        val nextTurnState = buildNextTurnState(settings.getPrivateTurnState(session.id), sanitizedParsed, clock.nowMillis(), text, mode)
                        try {
                            withChatStageTimeout("private", "ai_reply_write", minOf(config.messageWriteBudgetMs, remainingTurnBudget())) { // oracle :1617-1619
                                check(store.sendReplyAndCompleteTurn(
                                    session.id,
                                    ChatMessage(id = aiMsgId, sessionId = session.id, senderName = session.operatorName, content = rawJson, type = "ai_json", mode = mode, emotion = parsed.emotion, activity = parsed.state, location = parsed.location, isMe = false),
                                    replyTurnId, replyLeaseToken, clock.nowMillis(),
                                )) { "reply turn lease lost" }
                            }
                        } catch (error: Exception) {
                            pipelineStage = "ai_reply_write_failed"
                            throw error
                        }
                        settings.putPrivateTurnState(session.id, nextTurnState)
                        events.emit(EngineEvent.TurnStateUpdated(session.id))
                        responseStored = true
                        val preview = VisibleReplyContract.replyPreview(sanitizedParsed).ifBlank { "发来一条消息" }
                        // T28 步骤 0：宿主诊断快照（B1），随回复落库/结算事件下发。
                        val diagnostics = ReplyDiagnostics(
                            mode = mode,
                            promptMessageCount = apiMessages.size,
                            historyMessageCount = effectiveHistoryMessages,
                            contentRetryCount = retryCount,
                            segmentCount = sanitizedParsed.segments.orEmpty().size,
                            visibleCount = aiResponseCount,
                            protocolComplete = protocolComplete,
                            replyShape = VisibleReplyContract.privateReplyShape(sanitizedParsed, mode),
                        )
                        events.emit(EngineEvent.ReplyStored(session.id, batchIds, aiMsgId, diagnostics))
                        events.emit(EngineEvent.UnhideSession(session.id))
                        // 仅可见回复结算（oracle :1649-1655；亲密/龙门币写入由宿主执行）。
                        val affectionMod = SettlementPolicy.affectionMod(parsed)
                        events.emit(EngineEvent.Settled(session.id, session.operatorId, affectionMod, SettlementPolicy.DAILY_LMB, aiResponseCount, preview, diagnostics))
                        if (ModeTransitionPolicy.isPrivateModeNoticeForMode(
                                settings.getPendingPrivateModeTransition(session.id), mode,
                            ) || !ModeTransitionPolicy.isPrivateModeNotice(settings.getPendingPrivateModeTransition(session.id))) {
                            settings.clearPendingPrivateModeTransition(session.id)
                        }
                        events.emit(EngineEvent.MaintenanceRequested(session.id))
                        events.emit(EngineEvent.UnreadHint(session.id, aiResponseCount))
                        // M2-E：AI 回复已成功落库并完成租约（responseStored=true）之后才执行 Behavior post；
                        // post 失败不会撤销已经保存的回复（invokePersonaHook 吞掉异常并记录诊断）。
                        invokePersonaHook(
                            phase = DecisionPhase.POST, session = session, turnId = replyTurnId,
                            persistedMessageId = aiMsgId.toString(), userText = text, assistantText = preview,
                            mode = mode, cause = "private_reply",
                        )
                        lastError = null
                        break // oracle :1669
                    } else {
                        markPrivateMessagesUndelivered(session.id, batchIds.toSet()) // oracle :1656-1667
                        lastError = null
                        break
                    }
                } catch (e: ChatStageTimeoutException) {
                    // oracle :1670-1684 —— 阶段超时：标记未送达 + Toast。
                    if (generationOf(session.id) != generation) return false
                    markPrivateMessagesUndelivered(session.id, batchIds.toSet())
                    events.emit(EngineEvent.Toast(e.userMessage("私聊")))
                    break
                } catch (e: TimeoutCancellationException) {
                    // oracle :1685-1696 —— 整轮超时（裸 withTimeout 溢出）。
                    if (generationOf(session.id) != generation) return false
                    markPrivateMessagesUndelivered(session.id, batchIds.toSet())
                    events.emit(EngineEvent.Toast("私聊整轮处理超时（预算${turnBudgetMs / 1000}秒），本轮未生成或保存AI回复，请重试"))
                    break
                } catch (e: CancellationException) {
                    throw e // oracle :1697-1699 —— 取消透传，finally 统一处置。
                } catch (e: Exception) {
                    // oracle :1700-1721 —— 400/上下文超限 → 历史轮数减半（min 5）最多 3 次。
                    if (SettlementPolicy.isContextLimitError(e) && retryCount < config.maxRetries - 1 && effectiveHistoryMessages > config.degradedHistoryFloor) {
                        effectiveHistoryMessages = (effectiveHistoryMessages / 2).coerceAtLeast(config.degradedHistoryFloor)
                        retryCount++
                        continue
                    }
                    lastError = e
                    break
                }
            }
            if (lastError != null) { // oracle :1723-1732
                if (generationOf(session.id) != generation) return false
                markPrivateMessagesUndelivered(session.id, batchIds.toSet())
            }
        } catch (e: TimeoutCancellationException) {
            // oracle :1733-1742 —— 写库/外层超时：未持久化回滚（宿主 UI 为 flow 驱动，无乐观行需回滚）。
            if (!userMessagePersisted) {
                events.emit(EngineEvent.Toast("消息保存超时，请稍后重试"))
            } else {
                markPrivateMessagesUndelivered(session.id, batchIds.ifEmpty { setOf(msgId) })
            }
        } catch (e: CancellationException) {
            // oracle :1743-1748 —— 取消：已持久化用户消息置 send_failed（撤回源除外）。
            cancelledByHost = true
            if (!semantics.cancelSkipsDbWrites) {
                val affectedMessageIds = batchIds.ifEmpty { setOf(msgId) } - withState { recalledSourceMessageIds.toSet() }
                if (userMessagePersisted && affectedMessageIds.isNotEmpty()) {
                    markPrivateMessagesUndelivered(session.id, affectedMessageIds)
                }
            }
            throw e
        } catch (e: Exception) {
            // oracle :1749-1761。
            if (!userMessagePersisted) {
                events.emit(EngineEvent.Toast("消息保存失败，请重试"))
            } else {
                markPrivateMessagesUndelivered(session.id, batchIds.ifEmpty { setOf(msgId) })
            }
        } finally {
            finishSendPipeline(
                sessionId = session.id,
                requestId = requestId,
                responseStored = responseStored,
                replyTurnId = replyTurnId,
                replyLeaseToken = replyLeaseToken,
                retryMessageId = retryMessageId,
                mutexLocked = mutexLocked,
                ownJob = kotlinx.coroutines.currentCoroutineContext()[Job],
                cancelledByHost = cancelledByHost,
                onResponseComplete = onResponseComplete,
            )
        }
        return responseStored
    }

    /**
     * 发送管线收尾（oracle :1762-1792）。抽成独立方法：
     * 1) runSendPipeline 已接近 JVM 64KB 方法上限（Kotlin 2.3 + 内联 lambda 膨胀，T11 同类问题）；
     * 2) D1 legacy 语义要求「DB 写入跳过、宿主侧清理必须在 NonCancellable 中完成」，集中在此一处表达。
     */
    private suspend fun finishSendPipeline(
        sessionId: String,
        requestId: Long,
        responseStored: Boolean,
        replyTurnId: String,
        replyLeaseToken: String,
        retryMessageId: Long?,
        mutexLocked: Boolean,
        ownJob: Job?,
        cancelledByHost: Boolean,
        onResponseComplete: (Boolean) -> Unit,
    ) {
        suspend fun releaseTurnIfNeeded() {
            if (!responseStored && replyTurnId.isNotBlank() && replyLeaseToken.isNotBlank()) {
                val now = clock.nowMillis()
                runCatching { turns.release(replyTurnId, replyLeaseToken, now, now, "reply_not_completed") }
            }
        }

        suspend fun cleanupHostSide() {
            retryMessageId?.let { id -> withState { retryingMessageIds.remove(id) } }
            finishLoading(sessionId, requestId)
            withState {
                if (chatAiJobs[sessionId] === ownJob) {
                    chatAiJobs.remove(sessionId)
                    activeReplySourceIds.remove(sessionId)
                }
            }
            if (mutexLocked) aiMutexFor(sessionId).unlock()
        }

        if (semantics.cancelSkipsDbWrites && cancelledByHost) {
            // D1 基线（Android oracle 实测）：取消发生在已取消的协程里，catch/finally 的 DB 写入被跳过，
            // 用户消息保持 text、租约保持 running（不可 reconcile 的「假在飞」）。宿主侧清理不是 DB 写入，
            // 必须在 NonCancellable 中执行，否则 loading/回调会丢失（基线也会正常结束回调 false）。
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                cleanupHostSide()
                onResponseComplete(responseStored)
            }
        } else {
            releaseTurnIfNeeded()
            cleanupHostSide()
            onResponseComplete(responseStored)
        }
    }

    /** oracle :1147-1203 —— 模型请求 + 内容重试 1 次（剩余 <5s 跳过）。 */
    private suspend fun generateCompleteReply(
        messages: List<AiMessage>,
        mode: String,
        turnBudgetMs: Long,
    ): OfflineModeResponse {
        val modelBudgetMs = config.effectiveModelBudgetMs // oracle :1158 进轮固化
        val startedAt = timeSource.markNow()
        fun remainingBudget(maxStepMillis: Long): Long =
            (turnBudgetMs - startedAt.elapsedNow().inWholeMilliseconds).coerceAtMost(maxStepMillis).coerceAtLeast(1L)

        suspend fun request(stage: String, requestMessages: List<AiMessage>): String =
            withChatStageTimeout("private", stage, remainingBudget(modelBudgetMs)) {
                aiClient.complete(requestMessages, stage)
            }

        fun parseVisible(raw: String): OfflineModeResponse? = runCatching {
            VisibleReplyContract.ensureVisiblePrivateReply(codec.normalize(raw), mode)
                .takeIf { VisibleReplyContract.isCompletePrivateReply(it, mode) }
        }.getOrNull()

        val firstRawText = request("model_primary_request", messages)
        // A valid visible reply is accepted in its original structure. Segment preferences must
        // never cause a second generation that invents actions or fragments natural speech.
        parseVisible(firstRawText)?.let { return it }

        // oracle :1186-1189 —— 剩余整轮预算不足 5s 跳过内容重试。
        if (remainingBudget(modelBudgetMs) < config.contentRetryMinRemainingMs) {
            throw InvalidModelResponseException()
        }
        val retryMessages = messages.mapIndexed { index, message -> // oracle :1190-1193
            if (index == 0 && message.role == "system") {
                message.copy(content = message.content + "\n\n【重新生成要求】上一版没有可展示正文。" +
                    if (mode == "online") "请输出非空角色台词，用【台词】标记。" else "请输出符合当前场景的非空正文，用【台词】或【旁白】标记实际内容；顺序和数量自由。")
            } else message
        }
        val retryRawText = request("model_content_retry", retryMessages)
        parseVisible(retryRawText)?.let { return it }
        throw InvalidModelResponseException() // oracle :1202
    }

    /** oracle :1281-1296 —— 未送达标记（内存层由宿主 flow 同步，域层只落库 + 发事件）。 */
    private suspend fun markPrivateMessagesUndelivered(sessionId: String, messageIds: Set<Long>) {
        if (messageIds.isEmpty()) return
        val undeliveredMessages = store.getMessagesSync(sessionId).filter { it.id in messageIds }
        undeliveredMessages.forEach { message ->
            store.updateMessageType(message.id, if (message.type == "gift_hidden") "gift_reply_failed" else "send_failed")
        }
        events.emit(EngineEvent.Undelivered(sessionId, undeliveredMessages.map { it.id }.toSet()))
    }

    /** oracle :1268-1279 —— 失败系统消息（撤回源跳过）。 */
    private suspend fun savePrivateFailure(sessionId: String, messageId: Long, mode: String, error: Throwable? = null) {
        if (messageId <= 0L) return
        if (withState { messageId in recalledSourceMessageIds }) return
        store.sendMessage(
            sessionId,
            ChatMessage(
                id = messageId, sessionId = sessionId, senderName = "系统",
                content = FailureMessages.classify(error), type = "system", mode = mode, isMe = false,
            ),
        )
        events.emit(EngineEvent.FailureMessageStored(sessionId, messageId))
    }

    /** oracle :1593-1613 —— 轮次状态结算（缺失字段沿用上一轮）。 */
    private fun buildNextTurnState(
        previous: PrivateTurnState?,
        parsed: OfflineModeResponse,
        now: Long,
        userText: String = "",
        mode: String = "director",
    ): PrivateTurnState {
        val prev = previous ?: PrivateTurnState()
        val sceneTime = SceneTimePolicy.resolve(previous, userText, mode)
        return PrivateTurnState(
            emotion = parsed.emotion.ifBlank { prev.emotion },
            location = parsed.location.ifBlank { prev.location },
            activity = parsed.state.ifBlank { prev.activity },
            updatedAt = now,
            currentTopic = parsed.continuity.ifBlank { prev.currentTopic },
            unresolvedThread = when (parsed.turnStatus) {
                "已收束", "已转题" -> "无"
                else -> parsed.turnUnresolved.take(160).ifBlank { prev.unresolvedThread }
            },
            pendingAction = when (parsed.turnStatus) {
                "已收束", "已转题" -> "无"
                else -> parsed.turnAdvance.take(160).ifBlank { prev.pendingAction }
            },
            userIntentAnalysis = "",
            userTurnType = parsed.turnUserType.take(16),
            currentAnchor = parsed.turnAnchor.take(160),
            turnAdvance = parsed.turnAdvance.take(160),
            threadStatus = parsed.turnStatus.take(16),
            sceneTime = sceneTime.sceneTime,
            sceneTimeBasis = sceneTime.basis,
        )
    }

    // === 图片消息（oracle sendImageMessage :1819-2006）===

    /** 发送图片消息；guard 拒绝返回 null。 */
    fun sendImageMessage(
        imageUri: String,
        imageForModel: String?,
        caption: String = "",
        existingMessageId: Long? = null,
        replyLeaseTokenOverride: String? = null,
        session: ChatSession,
        mode: String,
        onReplyComplete: (Boolean) -> Unit = {},
    ): Job? {
        if (!visionConfigured()) {
            events.emit(EngineEvent.Toast("图片聊天需要先设置识图模型，请在模型设置中填写识图地址、模型名和密钥。")) // oracle :1832-1835
            return null
        }
        if (imageForModel.isNullOrBlank()) {
            events.emit(EngineEvent.Toast("无法读取这张图片，请重新选择后再试。")) // oracle :1837-1841
            return null
        }
        val requestId = newRequestId()
        val generation = generationOf(session.id)
        return launchSessionOperation(session.id, generation, { onReplyComplete(false) }) {
            runImagePipeline(
                imageUri = imageUri,
                imageForModel = imageForModel,
                caption = caption,
                existingMessageId = existingMessageId,
                replyLeaseTokenOverride = replyLeaseTokenOverride,
                session = session,
                mode = mode,
                generation = generation,
                requestId = requestId,
                onReplyComplete = onReplyComplete,
            )
        }
    }

    private suspend fun runImagePipeline(
        imageUri: String,
        imageForModel: String,
        caption: String,
        existingMessageId: Long?,
        replyLeaseTokenOverride: String?,
        session: ChatSession,
        mode: String,
        generation: Long,
        requestId: Long,
        onReplyComplete: (Boolean) -> Unit,
    ): Boolean {
        var imageMsgId = 0L
        var replyTurnId = ""
        var replyLeaseToken = ""
        var imagePersisted = false
        var mutexLocked = false
        val turnBudgetMs = config.effectiveTurnBudgetMs
        val turnStartedAt = timeSource.markNow()
        try {
            // 1. 占位落库（oracle :1856-1881）。
            imageMsgId = existingMessageId ?: withTimeout(config.messageWriteBudgetMs) { allocator.allocate() }
            val placeholderJson = ImageMessageContract.placeholder(imageUri, caption)
            replyTurnId = TurnStateMachine.turnId(session.id, imageMsgId)
            val turnNow = clock.nowMillis()
            if (existingMessageId == null) {
                withTimeout(config.messageWriteBudgetMs) {
                    store.sendMessageAndCreateReplyTurn(
                        session.id,
                        ChatMessage(id = imageMsgId, sessionId = session.id, senderName = "我", content = placeholderJson, type = "image", mode = mode, timestamp = turnNow, isMe = true),
                        ReplyTurn(replyTurnId, session.id, "private", "image", imageMsgId, "", mode, "pending", 0, turnNow, "", 0, null, "", turnNow, turnNow, 0),
                    )
                }
            } else {
                if (store.getTurn(replyTurnId) == null) {
                    store.createTurnIfAbsent(ReplyTurn(replyTurnId, session.id, "private", "image", imageMsgId, "", mode, "pending", 0, turnNow, "", 0, null, "", turnNow, turnNow, 0))
                }
                withTimeout(config.messageWriteBudgetMs) { store.updateMessageContent(imageMsgId, placeholderJson) }
            }
            imagePersisted = true
            replyLeaseToken = replyLeaseTokenOverride ?: newLeaseToken()
            if (replyLeaseTokenOverride == null) {
                val claim = turns.claim(replyTurnId, replyLeaseToken, clock.nowMillis(), clock.nowMillis() + turnBudgetMs)
                if (claim is TurnStateMachine.ClaimResult.Denied) {
                    events.emit(EngineEvent.ClaimDenied(session.id, imageMsgId, replyTurnId))
                    return false
                }
            }
            events.emit(EngineEvent.UnhideSession(session.id))
            // M2-E：图片占位消息已落库并领到租约后执行 pre（真实 turnId / 真实图片消息 id）。
            invokePersonaHook(
                phase = DecisionPhase.PRE, session = session, turnId = replyTurnId,
                persistedMessageId = imageMsgId.toString(), userText = caption, assistantText = "",
                mode = mode, cause = "private_image_send",
                preBudgetMs = minOf(
                    config.personaPreBudgetMs,
                    (turnBudgetMs - turnStartedAt.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            events.emit(EngineEvent.Toast(if (imagePersisted) "图片已保存，回复暂时失败" else "图片未发送，请重试")) // oracle :1887
            onReplyComplete(false)
            return false
        }
        beginLoading(session.id, requestId)
        try {
            val aiMutex = aiMutexFor(session.id)
            aiMutex.lock()
            mutexLocked = true
            if (generationOf(session.id) != generation) return false
            // 2. 识图（oracle :1899-1933）。
            val visionText = try {
                visionAnalyze(imageForModel)?.take(2000)?.ifBlank { null }
                    ?: throw IllegalStateException("没有识别到图片内容")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generationOf(session.id) != generation) return false
                withTimeout(config.messageWriteBudgetMs) {
                    store.updateMessageContent(imageMsgId, ImageMessageContract.failed(imageUri, caption))
                }
                events.emit(EngineEvent.Toast("图片已保留，但识别失败。请检查识图模型后重新发送。")) // oracle :1929
                onReplyComplete(false)
                return false
            }
            // 3. visionSummary 回填（≤800 字，oracle :1936-1942）。
            withTimeout(config.messageWriteBudgetMs) {
                store.updateMessageContent(imageMsgId, ImageMessageContract.withVisionSummary(imageUri, caption, visionText))
            }
            val cleanText = visionText.trim().removePrefix("```json").removePrefix("```").trim().removeSuffix("```").trim()
            val visionSummary = runCatching {
                (engineJson.parseToJsonElement(cleanText) as? kotlinx.serialization.json.JsonObject)
                    ?.get("visibleSummary") as? kotlinx.serialization.json.JsonPrimitive
            }.getOrNull()?.content?.take(500)
            val userContent = buildString { // oracle :1952-1958
                append("用户发送了一张图片。")
                if (caption.isNotBlank()) append("\n用户附带文字：${caption.trim()}")
                append("\n【用户发送的图片分析】")
                append("\n画面内容：${visionSummary ?: visionText.take(500)}")
                append("\n请你作为当前角色自然回应这张图片和用户的话，不要像识图工具一样机械描述。")
            }
            val apiMessages = assembler.build(
                PromptBuildRequest(session = session, userContent = userContent, historyLimitOverride = settings.historyMessages, mode = mode, turnId = replyTurnId),
            )
            val parsed = generateCompleteReply(apiMessages, mode, turnBudgetMs)
            val rawJson = codec.cleanJson(runCatching { engineJson.encodeToString(OfflineModeResponse.serializer(), parsed) }.getOrElse { parsed.toString() })
            val aiMsgId = withTimeout(config.messageWriteBudgetMs) { allocator.allocate() }
            val hasVisibleReply = rawJson.isNotBlank() && VisibleReplyContract.isCompletePrivateReply(parsed, mode)
            if (hasVisibleReply) {
                if (generationOf(session.id) != generation) return false
                withChatStageTimeout("private", "ai_reply_write", minOf(config.messageWriteBudgetMs, turnBudgetMs)) {
                    check(store.sendReplyAndCompleteTurn(
                        session.id,
                        ChatMessage(id = aiMsgId, sessionId = session.id, senderName = session.operatorName, content = rawJson, type = "ai_json", mode = mode, isMe = false),
                        replyTurnId, replyLeaseToken, clock.nowMillis(),
                    )) { "reply turn lease lost" }
                }
                events.emit(EngineEvent.ReplyStored(
                    session.id, setOf(imageMsgId), aiMsgId,
                    ReplyDiagnostics(
                        mode = mode,
                        promptMessageCount = apiMessages.size,
                        historyMessageCount = settings.historyMessages,
                        contentRetryCount = 0,
                        segmentCount = parsed.segments.orEmpty().size,
                        visibleCount = VisibleReplyContract.visiblePrivateSegmentCount(parsed, mode),
                        protocolComplete = VisibleReplyContract.isCompletePrivateReply(parsed, mode),
                        replyShape = VisibleReplyContract.privateReplyShape(parsed, mode),
                    ),
                ))
                events.emit(EngineEvent.UnhideSession(session.id))
                events.emit(EngineEvent.UnreadHint(session.id, VisibleReplyContract.visiblePrivateSegmentCount(parsed, mode)))
                // M2-E：图片回复已成功落库后执行 post（失败不影响已保存回复）。
                invokePersonaHook(
                    phase = DecisionPhase.POST, session = session, turnId = replyTurnId,
                    persistedMessageId = aiMsgId.toString(), userText = caption, assistantText = "",
                    mode = mode, cause = "private_image_reply",
                )
            } else {
                savePrivateFailure(session.id, aiMsgId, mode)
            }
            onReplyComplete(hasVisibleReply)
            return hasVisibleReply
        } catch (e: CancellationException) {
            // oracle :1980-1990 —— 取消时图片 JSON 置 failed。
            if (imageMsgId != 0L) {
                runCatching { store.updateMessageContent(imageMsgId, ImageMessageContract.failed(imageUri, caption)) }
            }
            throw e
        } catch (e: Exception) {
            // oracle :1991-1996 —— 失败系统消息。
            val errId = runCatching { allocator.allocate() }.getOrDefault(0L)
            if (errId > 0L) savePrivateFailure(session.id, errId, mode, e)
            onReplyComplete(false)
            return false
        } finally {
            if (replyTurnId.isNotBlank() && replyLeaseToken.isNotBlank()) {
                val now = clock.nowMillis()
                runCatching { turns.release(replyTurnId, replyLeaseToken, now, now, "image_reply_not_completed") }
            }
            if (mutexLocked) aiMutexFor(session.id).unlock()
            finishLoading(session.id, requestId)
            val currentJob = kotlinx.coroutines.currentCoroutineContext()[Job]
            withState {
                if (chatAiJobs[session.id] === currentJob) chatAiJobs.remove(session.id)
            }
        }
    }

    // === 撤回 / 重试 / 重新生成 / 续写 ===

    /**
     * oracle retryFailedMessage :2150-2170 —— 仅 send_failed/gift_reply_failed，防抖去重。
     * 域层做成 suspend（iOS facade 直接 await；Android 迁移时映射回 VM 的 fire-and-forget）。
     */
    suspend fun retryFailedMessage(sessionId: String, msgId: Long): Boolean =
        inSessionOperation(sessionId, withState { generationOf(sessionId) }, false) {
            retryFailedMessageCurrent(sessionId, msgId)
        }

    private suspend fun retryFailedMessageCurrent(sessionId: String, msgId: Long): Boolean {
        val acquired = withState {
            if (msgId in retryingMessageIds) false else {
                retryingMessageIds.add(msgId)
                true
            }
        }
        if (!acquired) return false
        try {
            val message = store.getMessageById(msgId)
            val session = store.getSession(sessionId)
            if (message == null || session == null || !message.isMe ||
                (message.type != "send_failed" && message.type != "gift_reply_failed")
            ) {
                withState { retryingMessageIds.remove(msgId) }
                return false
            }
            val isGift = message.type == "gift_reply_failed"
            val deferred = CompletableDeferred<Boolean>()
            val job = sendMessage(
                textOverride = if (isGift) PrivateReplyFormat.giftPromptText(message.content) else message.content,
                session = session,
                mode = message.mode,
                retryMessageId = message.id,
                messageTypeOverride = if (isGift) "gift_hidden" else null,
                onResponseComplete = { deferred.complete(it) },
            )
            if (job == null) {
                withState { retryingMessageIds.remove(msgId) }
                return false
            }
            return deferred.await()
        } catch (e: CancellationException) {
            withState { retryingMessageIds.remove(msgId) }
            throw e
        }
    }

    /** oracle recallMessage :2083-2114 —— 取消在飞 job、turn 终态 cancelled、删行、会话预览更新。 */
    fun recallMessage(sessionId: String, msgId: Long, segmentIndex: Int? = null): Job? = scope.launch {
        val message = store.getMessageById(msgId) ?: return@launch
        withState {
            recalledSourceMessageIds.add(msgId)
            pendingUserMessageIds[sessionId]?.remove(msgId)
            if (activeReplySourceIds[sessionId] == msgId) {
                chatAiJobs.remove(sessionId)?.cancel(CancellationException("source message recalled"))
                promptBuildJobs.remove(sessionId)?.cancel()
                activeRequestBySession.remove(sessionId)
                _loadingSessions.value = _loadingSessions.value - sessionId
            }
        }
        try {
            turns.cancelBySource(sessionId, msgId)
            store.deleteMessage(msgId)
            val latest = store.getRecentMessagesSync(sessionId, 1).firstOrNull()
            store.updateLastMessage(
                sessionId,
                latest?.let { PrivateReplyFormat.messagePreviewForSession(it, codec) }.orEmpty(),
                latest?.timestamp ?: clock.nowMillis(),
            )
        } finally {
            withState { recalledSourceMessageIds.remove(msgId) }
        }
    }

    /** oracle recallMessageSegment :2173-2190 —— 非法参数退化整条撤回。 */
    fun recallMessageSegment(sessionId: String, msgId: Long, segmentIndex: Int): Job? = scope.launch {
        val message = store.getMessageById(msgId)
        if (message == null || message.type != "ai_json" || segmentIndex < 0) {
            recallMessage(sessionId, msgId)?.join() // 非法参数退化整条撤回（同步等待其完成）
            return@launch
        }
        val updated = ReplySegmentMutation.markSegmentRecalled(message.content, segmentIndex)
        if (updated == null) {
            recallMessage(sessionId, msgId)?.join()
            return@launch
        }
        // PLF 反馈：用户撤回某分段 = 对上一版该回复的否定（记 reject；PLF 层累计降权）。
        store.getSession(sessionId)?.operatorId?.let { opId ->
            plfFeedback.onReplyRejected(opId, PlfSurface.PRIVATE, message.content, "")
        }
        store.updateMessageContentAndPreview(sessionId, msgId, updated, message.timestamp)
        store.deleteDisplayEvent(msgId, segmentIndex)
    }

    /** oracle regenerateAiMessage :2363-2421 —— replaceReplyIfUnchanged 乐观锁；失败保留原回复。 */
    fun regenerateAiMessage(sessionId: String, msgId: Long, operationId: String? = null): Job? {
        val opId = operationId ?: MutationTurnIdentity.newOperationId()
        if (!MutationTurnIdentity.isValidOperationId(opId)) return null
        val requestId = newRequestId()
        val generation = generationOf(sessionId)
        return launchSessionOperation(sessionId, generation) { runRegenerateMutation(sessionId, msgId, opId, requestId, generation) }
    }

    /**
     * M2-F-04 继续：独立 mutation turn（triggerKind=private_continue；独立 lease/claim/complete/恢复/post）。
     * 不创建普通用户消息、不执行普通 pre；回复成功落库后 post 仅作用于 mutation turnId（幂等由 Coordinator 保证）。
     */
    fun continueAiMessage(sessionId: String, msgId: Long, operationId: String? = null): Job? {
        val opId = operationId ?: MutationTurnIdentity.newOperationId()
        if (!MutationTurnIdentity.isValidOperationId(opId)) return null
        val requestId = newRequestId()
        val generation = generationOf(sessionId)
        return launchSessionOperation(sessionId, generation) { runContinueMutation(sessionId, msgId, opId, requestId, generation) }
    }

    private fun mutationTurn(
        turnId: String,
        sessionId: String,
        triggerKind: String,
        metadata: String,
        mode: String,
        now: Long,
    ): ReplyTurn = ReplyTurn(
        id = turnId, sessionId = sessionId, surface = "private", triggerKind = triggerKind,
        sourceMessageId = null, autoPlanToken = metadata, mode = mode, status = ReplyTurnStatus.PENDING,
        attemptCount = 0, nextAttemptAt = 0L, leaseToken = "", leaseUntil = 0L, responseMessageId = null,
        lastError = "", createdAt = now, updatedAt = now, completedAt = 0L,
    )

    private suspend fun runRegenerateMutation(sessionId: String, msgId: Long, operationId: String, requestId: Long, generation: Long) {
        val session = store.getSession(sessionId) ?: return
        val originalReply = store.getMessageById(msgId) ?: return
        val mode = originalReply.mode.ifBlank { settings.getString("last_mode_${session.operatorId}", "online") }
        val turnId = MutationTurnIdentity.turnId(sessionId, MutationTurnIdentity.TYPE_REGENERATE, msgId, operationId)
        val metadata = MutationTurnIdentity.encodeMetadata(
            MutationTurnIdentity.Meta(
                operationType = MutationTurnIdentity.TYPE_REGENERATE,
                sourceReplyId = msgId,
                parentTurnId = "",
                sourceReplyHash = MutationTurnIdentity.contentHash(originalReply.content),
            ),
        )
        val existing = store.getTurn(turnId)
        if (existing?.status == ReplyTurnStatus.SUCCEEDED) {
            // 幂等重放：不调用模型、不再次替换回复；post 由 Coordinator 幂等（AlreadyDecided）。
            invokePersonaHook(
                phase = DecisionPhase.POST, session = session, turnId = turnId,
                persistedMessageId = msgId.toString(), userText = originalReply.content.take(600), assistantText = "",
                mode = mode, cause = "private_regenerate_post",
            )
            return
        }
        if (existing != null && !MutationTurnIdentity.isMutationTrigger(existing.triggerKind)) return
        val now = clock.nowMillis()
        val turn = existing ?: store.createTurnIfAbsent(mutationTurn(turnId, sessionId, MutationTurnIdentity.TRIGGER_REGENERATE, metadata, mode, now)) ?: return
        val leaseToken = newLeaseToken()
        if (turns.claim(turnId, leaseToken, now, now + config.effectiveTurnBudgetMs) !is TurnStateMachine.ClaimResult.Claimed) return
        // 仅在本 mutation 成功拿到租约后取消同会话旧发送任务（同一 operation 的并发调用不会互相取消）。
        withState { chatAiJobs.remove(sessionId)?.cancel() }
        plfFeedback.onReplyRejected(session.operatorId, PlfSurface.PRIVATE, originalReply.content, "")
        executeRegenerateMutation(session, originalReply, turnId, leaseToken, mode, generation, requestId, originalReply.content)
    }

    private suspend fun runContinueMutation(sessionId: String, msgId: Long, operationId: String, requestId: Long, generation: Long) {
        val session = store.getSession(sessionId) ?: return
        val target = store.getMessageById(msgId) ?: return
        val mode = target.mode.ifBlank { settings.getString("last_mode_${session.operatorId}", "online") }
        val turnId = MutationTurnIdentity.turnId(sessionId, MutationTurnIdentity.TYPE_CONTINUE, msgId, operationId)
        val metadata = MutationTurnIdentity.encodeMetadata(
            MutationTurnIdentity.Meta(
                operationType = MutationTurnIdentity.TYPE_CONTINUE,
                sourceReplyId = msgId,
                parentTurnId = "",
                sourceReplyHash = MutationTurnIdentity.contentHash(target.content),
            ),
        )
        val existing = store.getTurn(turnId)
        if (existing?.status == ReplyTurnStatus.SUCCEEDED) {
            val rid = existing.responseMessageId
            if (rid != null && store.getMessageById(rid) != null) {
                invokePersonaHook(
                    phase = DecisionPhase.POST, session = session, turnId = turnId,
                    persistedMessageId = rid.toString(), userText = target.content.take(600), assistantText = "",
                    mode = mode, cause = "private_continue_post",
                )
            }
            return
        }
        if (existing != null && !MutationTurnIdentity.isMutationTrigger(existing.triggerKind)) return
        val now = clock.nowMillis()
        val turn = existing ?: store.createTurnIfAbsent(mutationTurn(turnId, sessionId, MutationTurnIdentity.TRIGGER_CONTINUE, metadata, mode, now)) ?: return
        val leaseToken = newLeaseToken()
        if (turns.claim(turnId, leaseToken, now, now + config.effectiveTurnBudgetMs) !is TurnStateMachine.ClaimResult.Claimed) return
        withState { chatAiJobs.remove(sessionId)?.cancel() }
        executeContinueMutation(session, turn, turnId, leaseToken, mode, generation, requestId, target.content)
    }

    private suspend fun executeRegenerateMutation(
        session: ChatSession,
        originalReply: ChatMessage,
        turnId: String,
        leaseToken: String,
        mode: String,
        generation: Long,
        requestId: Long,
        previousReply: String,
    ): Boolean {
        val sessionId = session.id
        var mutexLocked = false
        try {
            beginLoading(sessionId, requestId)
            val aiMutex = aiMutexFor(sessionId)
            aiMutex.lock()
            mutexLocked = true
            if (generationOf(sessionId) != generation) {
                withContext(kotlinx.coroutines.NonCancellable) { turns.release(turnId, leaseToken, clock.nowMillis(), clock.nowMillis(), "superseded") }
                return false
            }
            settings.putPendingPrivateModeTransition(
                sessionId,
                "【重说任务 · 最高优先级】\n用户要求你重新回答上一轮消息。禁止复刻、续写或默认承认上一版回复中的动作、状态、承诺、情绪或剧情结果；必须改变至少两项（回应重点、情绪走向、角色动作、台词信息或场景细节）；不要提到“重说”“上一版”。",
            )
            val apiMessages = assembler.build(
                PromptBuildRequest(
                    session = session,
                    userContent = previousReply,
                    excludeMessageIds = setOf(originalReply.id),
                    historyBeforeMessageId = originalReply.id,
                    mode = mode,
                    turnId = turnId,
                ),
            )
            val parsed = generateCompleteReply(apiMessages, mode, config.effectiveTurnBudgetMs)
            val serializedJson = runCatching { engineJson.encodeToString(OfflineModeResponse.serializer(), parsed) }
                .getOrElse { parsed.toString() }
            val rawJson = codec.cleanJson(serializedJson)
            if (rawJson.isNotBlank() && VisibleReplyContract.isCompletePrivateReply(parsed, mode)) {
                if (generationOf(sessionId) != generation) {
                    withContext(kotlinx.coroutines.NonCancellable) { turns.release(turnId, leaseToken, clock.nowMillis(), clock.nowMillis(), "superseded") }
                    return false
                }
                // oracle :2395 —— 原回复被改/被撤回则不覆盖（并发 regenerate 不会覆盖新结果）。
                check(store.replaceReplyIfUnchanged(originalReply, rawJson)) { "原回复已被修改或撤回，本次重说结果未覆盖记录" }
                store.deleteMessageDisplayEvents(originalReply.id)
                settings.putPrivateTurnState(sessionId, buildNextTurnState(settings.getPrivateTurnState(sessionId), parsed, clock.nowMillis(), mode = mode))
                events.emit(EngineEvent.TurnStateUpdated(sessionId))
                events.emit(EngineEvent.UnreadHint(sessionId, 1))
                val completed = turns.complete(turnId, leaseToken, clock.nowMillis())
                if (completed) {
                    invokePersonaHook(
                        phase = DecisionPhase.POST, session = session, turnId = turnId,
                        persistedMessageId = originalReply.id.toString(), userText = previousReply.take(600),
                        assistantText = parsed.dialogue.take(600), mode = mode, cause = "private_regenerate_post",
                    )
                }
                return completed
            } else {
                savePrivateFailure(sessionId, runCatching { allocator.allocate() }.getOrDefault(0L), mode)
                runCatching { turns.fail(turnId, leaseToken, clock.nowMillis(), "no_visible_reply") }
                return false
            }
        } catch (e: CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { turns.release(turnId, leaseToken, clock.nowMillis(), clock.nowMillis(), "cancelled") }
            }
            throw e
        } catch (e: Exception) {
            savePrivateFailure(sessionId, runCatching { allocator.allocate() }.getOrDefault(0L), mode, e)
            runCatching { turns.fail(turnId, leaseToken, clock.nowMillis(), e::class.simpleName ?: "error") }
            return false
        } finally {
            // A mode bridge must survive a failed/cancelled request so the next retry still
            // receives the scene-continuity handoff.  Other one-turn notices (continue/retry)
            // keep their historical cleanup behavior.
            if (!ModeTransitionPolicy.isPrivateModeNotice(settings.getPendingPrivateModeTransition(sessionId))) {
                settings.clearPendingPrivateModeTransition(sessionId)
            }
            finishLoading(sessionId, requestId)
            if (mutexLocked) aiMutexFor(sessionId).unlock()
        }
    }

    private suspend fun executeContinueMutation(
        session: ChatSession,
        turn: ReplyTurn,
        turnId: String,
        leaseToken: String,
        mode: String,
        generation: Long,
        requestId: Long,
        targetContent: String,
    ): Boolean {
        val sessionId = session.id
        val reservedId = turn.responseMessageId
        val candidateId = reservedId ?: runCatching { allocator.allocate() }.getOrDefault(0L)
        var mutexLocked = false
        try {
            beginLoading(sessionId, requestId)
            val aiMutex = aiMutexFor(sessionId)
            aiMutex.lock()
            mutexLocked = true
            if (generationOf(sessionId) != generation) {
                withContext(kotlinx.coroutines.NonCancellable) { turns.release(turnId, leaseToken, clock.nowMillis(), clock.nowMillis(), "superseded") }
                return false
            }
            settings.putPendingPrivateModeTransition(
                sessionId,
                "【继续指令】只承接紧邻上一条角色回复尚未说完的内容、动作、情绪或问题；不要复述、总结、重新开场或换新话题。若上一条已自然结束，只补充一句与它直接相关的内容。",
            )
            val apiMessages = assembler.build(
                PromptBuildRequest(
                    session = session,
                    userContent = "请自然地继续你上一条未说完的内容，不要重复已经说过的话。",
                    mode = mode,
                    turnId = turnId,
                ),
            )
            val parsed = generateCompleteReply(apiMessages, mode, config.effectiveTurnBudgetMs)
            val sanitizedParsed = VisibleReplyContract.sanitizePrivateResponse(parsed)
            val serializedJson = runCatching { engineJson.encodeToString(OfflineModeResponse.serializer(), sanitizedParsed) }.getOrNull()
            if (serializedJson != null && VisibleReplyContract.isCompletePrivateReply(sanitizedParsed, mode) && candidateId > 0L) {
                if (generationOf(sessionId) != generation) {
                    withContext(kotlinx.coroutines.NonCancellable) { turns.release(turnId, leaseToken, clock.nowMillis(), clock.nowMillis(), "superseded") }
                    return false
                }
                val reserved = reservedId != null || store.reserveTurnResponseId(turnId, leaseToken, candidateId, clock.nowMillis())
                if (!reserved) {
                    runCatching { turns.fail(turnId, leaseToken, clock.nowMillis(), "reserve_response_id_failed") }
                    savePrivateFailure(sessionId, runCatching { allocator.allocate() }.getOrDefault(0L), mode)
                    return false
                }
                val aiMessage = ChatMessage(
                    id = candidateId, sessionId = session.id, senderName = session.operatorName,
                    content = codec.cleanJson(serializedJson), type = "ai_json", mode = mode,
                    emotion = sanitizedParsed.emotion, activity = sanitizedParsed.state, location = sanitizedParsed.location,
                    isMe = false,
                )
                val stored = store.sendReplyAndCompleteTurn(session.id, aiMessage, turnId, leaseToken, clock.nowMillis())
                if (!stored) {
                    runCatching { turns.fail(turnId, leaseToken, clock.nowMillis(), "reply_store_failed") }
                    return false
                }
                settings.putPrivateTurnState(sessionId, buildNextTurnState(settings.getPrivateTurnState(sessionId), sanitizedParsed, clock.nowMillis(), mode = mode))
                events.emit(EngineEvent.TurnStateUpdated(sessionId))
                events.emit(EngineEvent.UnhideSession(sessionId))
                events.emit(EngineEvent.UnreadHint(sessionId, 1))
                invokePersonaHook(
                    phase = DecisionPhase.POST, session = session, turnId = turnId,
                    persistedMessageId = candidateId.toString(), userText = targetContent.take(600),
                    assistantText = sanitizedParsed.dialogue.take(600), mode = mode, cause = "private_continue_post",
                )
                return true
            } else {
                // 失败写入系统消息；若 responseId 已被预占（崩溃恢复场景）则用新 id，避免占用预占槽位。
                val failureId = if (reservedId != null) runCatching { allocator.allocate() }.getOrDefault(0L) else candidateId
                savePrivateFailure(sessionId, failureId, mode)
                runCatching { turns.fail(turnId, leaseToken, clock.nowMillis(), "no_visible_reply") }
                return false
            }
        } catch (e: CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { turns.release(turnId, leaseToken, clock.nowMillis(), clock.nowMillis(), "cancelled") }
            }
            throw e
        } catch (e: Exception) {
            val failureId = if (reservedId != null) runCatching { allocator.allocate() }.getOrDefault(0L) else candidateId
            savePrivateFailure(sessionId, failureId, mode, e)
            runCatching { turns.fail(turnId, leaseToken, clock.nowMillis(), e::class.simpleName ?: "error") }
            return false
        } finally {
            if (!ModeTransitionPolicy.isPrivateModeNotice(settings.getPendingPrivateModeTransition(sessionId))) {
                settings.clearPendingPrivateModeTransition(sessionId)
            }
            finishLoading(sessionId, requestId)
            if (mutexLocked) aiMutexFor(sessionId).unlock()
        }
    }

    /**
     * M2-F-04 进程中断恢复：重新驱动一个 pending/租约过期 running 的 mutation turn。
     * - 已 succeeded 的 turn（例如回复已落库但进程在 post 前中断）只补跑幂等 post，不重复生成/落库；
     * - regenerate 若发现回复内容哈希已不同于初始回复，视为已替换，补齐 complete + post，不重复生成；
     * - continue 复用已预占的 responseMessageId，不重复追加回复；
     * - 幂等：重复调用/与正常流程并发由 reply_turns lease/claim 保护。
     */
    suspend fun resumeMutationTurn(turnId: String): Boolean {
        val sessionId = store.getTurn(turnId)?.sessionId ?: return false
        val generation = withState { generationOf(sessionId) }
        return inSessionOperation(sessionId, generation, false) { resumeMutationTurnCurrent(turnId, generation) }
    }

    private suspend fun resumeMutationTurnCurrent(turnId: String, generation: Long): Boolean {
        // Re-read after registration: the timeline may have been cleared before this worker started.
        val turn = store.getTurn(turnId) ?: return false
        if (!MutationTurnIdentity.isMutationTrigger(turn.triggerKind)) return false
        val meta = MutationTurnIdentity.parseMetadata(turn.autoPlanToken) ?: return false
        val opType = MutationTurnIdentity.operationTypeForTrigger(turn.triggerKind) ?: return false
        if (opType != meta.operationType) return false
        val session = store.getSession(turn.sessionId) ?: return false
        val mode = turn.mode
        val requestId = newRequestId()
        if (turn.status == ReplyTurnStatus.SUCCEEDED) {
            if (opType == MutationTurnIdentity.TYPE_REGENERATE) {
                val reply = store.getMessageById(meta.sourceReplyId) ?: return false
                invokePersonaHook(
                    phase = DecisionPhase.POST, session = session, turnId = turnId,
                    persistedMessageId = meta.sourceReplyId.toString(), userText = reply.content.take(600), assistantText = "",
                    mode = mode, cause = "private_regenerate_post",
                )
                return true
            } else {
                val rid = turn.responseMessageId ?: return false
                val reply = store.getMessageById(rid) ?: return false
                invokePersonaHook(
                    phase = DecisionPhase.POST, session = session, turnId = turnId,
                    persistedMessageId = rid.toString(), userText = reply.content.take(600), assistantText = "",
                    mode = mode, cause = "private_continue_post",
                )
                return true
            }
        }
        if (turn.status == "cancelled" || turn.status == ReplyTurnStatus.FAILED) return false
        val now = clock.nowMillis()
        val leaseToken = newLeaseToken()
        if (turns.claim(turnId, leaseToken, now, now + config.effectiveTurnBudgetMs) !is TurnStateMachine.ClaimResult.Claimed) return false
        return if (opType == MutationTurnIdentity.TYPE_REGENERATE) {
            val reply = store.getMessageById(meta.sourceReplyId)
            if (reply == null) {
                runCatching { turns.fail(turnId, leaseToken, clock.nowMillis(), "source_reply_missing") }
                false
            } else if (meta.sourceReplyHash.isNotBlank() && MutationTurnIdentity.contentHash(reply.content) != meta.sourceReplyHash) {
                // 崩溃发生在 replaceReplyIfUnchanged 之后、complete 之前：已替换，跳过生成，补齐 complete + post。
                val done = turns.complete(turnId, leaseToken, clock.nowMillis())
                if (done) {
                    invokePersonaHook(
                        phase = DecisionPhase.POST, session = session, turnId = turnId,
                        persistedMessageId = meta.sourceReplyId.toString(), userText = reply.content.take(600), assistantText = "",
                        mode = mode, cause = "private_regenerate_post",
                    )
                }
                done
            } else {
                executeRegenerateMutation(session, reply, turnId, leaseToken, mode, generation, requestId, reply.content)
            }
        } else {
            val targetContent = store.getMessageById(meta.sourceReplyId)?.content.orEmpty()
            executeContinueMutation(session, turn, turnId, leaseToken, mode, generation, requestId, targetContent)
        }
    }

    /** 前台/启动恢复：列出并恢复最近的 mutation turn（与 manual turn 补齐流程分离）。 */
    suspend fun recoverableMutationTurns(since: Long, now: Long, limit: Long = 20L): Int {
        val ids = runCatching { store.recoverableMutationTurnIds(since, now, limit) }.getOrDefault(emptyList())
        var ok = 0
        for (id in ids) if (resumeMutationTurn(id)) ok++
        return ok
    }
}

/** ChatRepository → ChatStore 生产适配器（Phase 2 Android 迁移 / iOS 宿主接线用）。 */
class RepositoryChatStore(
    private val repository: ChatRepository,
) : ChatStore {
    override suspend fun getMessageById(id: Long) = repository.getMessageById(id)
    override suspend fun getMessagesSync(sessionId: String) = repository.getMessagesSync(sessionId)
    override suspend fun getRecentMessagesSync(sessionId: String, limit: Long) = repository.getRecentMessagesSync(sessionId, limit)
    override suspend fun getMessagesBefore(sessionId: String, beforeTimestamp: Long, beforeId: Long, limit: Long) =
        repository.getMessagesBefore(sessionId, beforeTimestamp, beforeId, limit)

    override suspend fun sendMessageAndCreateReplyTurn(sessionId: String, message: ChatMessage, turn: ReplyTurn) =
        repository.sendMessageAndCreateReplyTurn(sessionId, message, turn)

    override suspend fun sendMessage(sessionId: String, message: ChatMessage) = repository.sendMessage(sessionId, message)
    override suspend fun sendReplyAndCompleteTurn(sessionId: String, message: ChatMessage, turnId: String, leaseToken: String, now: Long) =
        repository.sendReplyAndCompleteTurn(sessionId, message, turnId, leaseToken, now)

    override suspend fun updateMessageType(id: Long, type: String) {
        repository.updateMessageType(id, type)
    }

    override suspend fun updateMessageContent(id: Long, content: String) {
        repository.updateMessageContent(id, content)
    }

    override suspend fun updateMessageContentAndPreview(sessionId: String, id: Long, content: String, timestamp: Long) {
        repository.updateMessageContentAndPreview(sessionId, id, content, timestamp)
    }

    override suspend fun deleteMessage(id: Long) {
        repository.deleteMessage(id)
    }

    override suspend fun replaceReplyIfUnchanged(original: ChatMessage, replacement: String): Boolean =
        repository.messages.replaceReplyIfUnchanged(original, replacement)

    override suspend fun updateLastMessage(sessionId: String, lastMessage: String, lastTime: Long) {
        repository.updateLastMessage(sessionId, lastMessage, lastTime)
    }

    override suspend fun getDisplayEvents(sessionId: String): List<ChatDisplayEventView> =
        repository.getDisplayEvents(sessionId).map { ChatDisplayEventView(it.messageId, it.segmentIndex, it.revealOrder) }

    override suspend fun deleteDisplayEvent(messageId: Long, segmentIndex: Int) {
        repository.deleteDisplayEvent(messageId, segmentIndex)
    }

    override suspend fun deleteMessageDisplayEvents(messageId: Long) {
        repository.deleteMessageDisplayEvents(messageId)
    }

    override suspend fun getSession(id: String) = repository.getSession(id)
    override suspend fun getOperator(id: String) = repository.getOperator(id)

    override suspend fun getTurn(id: String) = repository.replyTurns.get(id)
    override suspend fun getTurnBySource(sessionId: String, messageId: Long) = repository.replyTurns.getBySource(sessionId, messageId)
    override suspend fun createTurnIfAbsent(turn: ReplyTurn) = repository.replyTurns.createIfAbsent(turn)
    override suspend fun claimTurn(id: String, token: String, now: Long, leaseUntil: Long) = repository.replyTurns.claim(id, token, now, leaseUntil)
    override suspend fun completeTurn(id: String, token: String, now: Long) = repository.replyTurns.complete(id, token, now)
    override suspend fun isTurnOwned(id: String, token: String) = repository.replyTurns.isOwned(id, token)
    override suspend fun reserveTurnResponseId(id: String, token: String, responseMessageId: Long, now: Long): Boolean =
        repository.replyTurns.reserveResponseId(id, token, responseMessageId, now) != null
    override suspend fun recoverableMutationTurnIds(since: Long, now: Long, limit: Long): List<String> =
        repository.replyTurns.recoverableMutationTurnIds(since, now, limit)
    override suspend fun releaseTurn(id: String, token: String, retryAt: Long, now: Long, error: String) {
        repository.replyTurns.release(id, token, retryAt, now, error)
    }

    override suspend fun failTurn(id: String, token: String, now: Long, error: String) {
        repository.replyTurns.fail(id, token, now, error)
    }

    override suspend fun cancelTurn(id: String, error: String, now: Long) {
        repository.replyTurns.cancel(id, error, now)
    }

    override suspend fun cancelTurnBySource(sessionId: String, messageId: Long, error: String) {
        repository.replyTurns.cancelBySourceMessage(sessionId, messageId, error)
    }

    override suspend fun retryableTurnIds(since: Long, now: Long, limit: Long) =
        repository.replyTurns.retryableTurnIds(since, now, limit)

    override suspend fun cleanupOrphanedSucceededTurns(): Long =
        repository.replyTurns.cleanupOrphanedSucceededTurns()
}
