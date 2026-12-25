package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.domain.chat.RepositoryChatStore
import com.rhodes.privatechat.shared.domain.chat.StreamingClient
import com.rhodes.privatechat.shared.domain.chat.ModeTransitionPolicy
import com.rhodes.privatechat.shared.domain.chat.group.DefaultGroupPromptAssembler
import com.rhodes.privatechat.shared.domain.chat.group.GroupChatEngine
import com.rhodes.privatechat.shared.domain.chat.group.GroupChatEngineConfig
import com.rhodes.privatechat.shared.domain.chat.group.GroupEngineEvent
import com.rhodes.privatechat.shared.domain.chat.group.GroupImageJsonContract
import com.rhodes.privatechat.shared.domain.chat.group.GroupReplyParser
import com.rhodes.privatechat.shared.domain.chat.group.RepositoryGroupChatExtras
import com.rhodes.privatechat.shared.domain.chat.group.SettingsGroupPromptSource
import com.rhodes.privatechat.shared.domain.chat.group.TempGroupIds
import com.rhodes.privatechat.shared.domain.chat.group.TempGroupLifecycleService
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReportStore
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblySink
import com.rhodes.privatechat.shared.domain.data.DatabaseMessageMaxIdSource
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.plf.PlfPromptPort
import com.rhodes.privatechat.shared.domain.plf.PlfRuntime
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.GroupMsgResult
import com.rhodes.privatechat.shared.network.ProviderConfigResolver
import com.rhodes.privatechat.shared.network.RealProviderStreamingClient
import com.rhodes.privatechat.shared.platformSynchronized
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/** 群会话 id 前缀（Android 原版：`chat_sessions.operatorId/id` 均以 `group_` 开头）。 */
private const val GROUP_ID_PREFIX = "group_"

/**
 * 0.4.3 R4：临时群聊（偶遇）会话 id 前缀，与 [TempGroupIds.PREFIX] 同源。
 * `tmpgroup_*` 复用群聊引擎/消息协议，但**不**进既有 `group_*` 群列表，也不注入既有群聊提示词。
 */
private const val TEMP_GROUP_ID_PREFIX = TempGroupIds.PREFIX

/**
 * 群聊语义的会话判据（0.4.3 起同时放行临时群聊）：
 * `group_*`（既有群）与 `tmpgroup_*`（临时群）。私聊 `session_*` 恒返回 false。
 */
private fun isGroupLikeSession(sessionId: String): Boolean =
    sessionId.startsWith(GROUP_ID_PREFIX) || sessionId.startsWith(TEMP_GROUP_ID_PREFIX)

/**
 * 临时群聊固定模式 = `director`（需求方 0.4.3 修正 1）：
 * 用户是场外导演，只下场景/指令；成员在场景内彼此相遇，用户不作为角色出场。
 */
private const val TEMP_GROUP_MODE = "director"

/** 临时群聊模式切换被拒时的错误文案（UI 直接展示）。 */
private const val TEMP_GROUP_MODE_LOCKED_MESSAGE = "临时群聊固定为导演模式"


/** 线上模式撤回后的墓碑文案（system 行，居中灰字展示）。 */
private const val RECALL_TOMBSTONE_TEXT: String = "你撤回了一条消息"
/**
 * 群聊桥（T43）：真实 [GroupChatEngine] + 真实 DB + 真实模型/演示回退。
 *
 * 与私聊桥（[ChatEngineBridge]）的分工完全一致：
 * - 引擎负责群聊轮次状态机、租约、成员权限、提示词组装、解析与落库（`ai_json` 整包）；
 * - 桥负责把回调式 API 暴露给 Swift（onDelta 为落库成功后对可见文本的打字机模拟；
 *   引擎不产生 token 流），并负责群列表/群详情/成员/群消息分页的只读投影；
 * - AI 通道：已配置真实供应商走 [RealProviderStreamingClient]（Ktor Darwin SSE，surface="group"），
 *   否则回退本地确定性演示通道（输出符合群聊 tagged 协议的回复）并以 demo 标记。
 *
 * 群会话语义（Android 原版）：`chat_sessions.operatorId LIKE 'group_%'`，`members` 逗号分隔
 * operatorId，`mutedMembers` 逗号分隔 id 或名字，`rules` 为群规则；群消息 `type=ai_json`
 * 内容为 `List<GroupMsgResult>` JSON（多发言人 + 旁白 + 心情）。
 *
 * 线程：查询/发送在 [workScope]（Default），回调一律在 [mainScope]（Main）。
 * 不导出 Flow/StateFlow/suspend。
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "GroupChatBridge")
class GroupChatBridge internal constructor(
    private val chatRepo: ChatRepository,
    private val dbWrapper: DatabaseWrapper,
    private val settingsRepo: SettingsRepository,
    private val workScope: CoroutineScope,
    private val mainScope: CoroutineScope,
    private val sessionProvider: SessionListBridge,
    /** PLF（个人语言指纹）运行时：提示词注入（surface=GROUP）；null = 未接线（零行为变化）。 */
    private val plf: PlfRuntime? = null,
    /** R1-02：生产稳定报告消费者（默认内存在界 store；普通/自动群聊共用同一实例，按 correlation 关联；异常不阻断）。 */
    private val promptAssemblySink: PromptAssemblySink = PromptAssemblyReportStore(),
) {
    val promptAssemblyReports: PromptAssemblySink = promptAssemblySink

    /** R2：Beta 诊断用脱敏 PromptAssemblyReport JSON（群聊/自动群聊生产 sink；无正文/完整标识）。 */
    fun promptAssemblyDiagnosticsJson(): String =
        (promptAssemblySink as? PromptAssemblyReportStore)?.diagnosticsJson() ?: "[]"

    fun promptPerfDiagnosticsJson(): String = com.rhodes.privatechat.shared.prompt.engine.PromptPerfTrace.diagnosticsJson()

    fun clearPromptPerfTrace() {
        com.rhodes.privatechat.shared.prompt.engine.PromptPerfTrace.clear()
    }

    fun clearPromptAssemblyReports() {
        (promptAssemblySink as? PromptAssemblyReportStore)?.clear()
    }
    private val lock = Any()

    private val store = RepositoryChatStore(chatRepo)
    private val extras = RepositoryGroupChatExtras(chatRepo)
    private val config = GroupChatEngineConfig().apply {
        deepseekThinkingActive = isDeepseekThinking()
    }

    private val providerResolver = ProviderConfigResolver(settingsRepo)
    private val realProviderClient = RealProviderStreamingClient(providerResolver, surface = "group")
    private val aiRouter = GroupRoutingStreamingClient(
        resolver = providerResolver,
        demo = DemoGroupStreamingClient(),
        real = realProviderClient,
    )

    /**
     * M2-E：群聊 Persona Runtime 接线（复用 M2-D Coordinator / M2-E Builder；成员各自独立 characterId）。
     * 可选来源的群记忆及知识由 GroupRecallSource 装配，避免重复注入。
     */
    private val groupPersonaWiring: PersonaRuntimeWiring? = runCatching {
        PersonaRuntimeWiring(
            db = dbWrapper.database,
            optionalSources = com.rhodes.privatechat.shared.domain.persona.context.PersonaOptionalSources(
                impressions = operaImpressionsSource(dbWrapper.database),
            ),
            signalProvider = com.rhodes.privatechat.shared.domain.persona.context.ConversationSignalProvider(),
        )
    }.getOrNull()

    private val groupRecall = GroupRecallSource(chatRepo, dbWrapper, settingsRepo)
    internal val promptAssembler = DefaultGroupPromptAssembler(
        store = store,
        extras = extras,
        contextSource = groupRecall,
        promptSource = SettingsGroupPromptSource(settingsRepo),
        settings = settingsRepo,
        config = config,
        plf = plf ?: PlfPromptPort.NONE,
        personaContextProvider = groupPersonaWiring?.groupPromptProvider
            ?: com.rhodes.privatechat.shared.domain.persona.context.GroupPersonaPromptContextProvider.NONE,
        assemblySink = promptAssemblySink,
    )

    fun loadGroupKnowledge(sessionId: String, onDone: (List<String>?, String?) -> Unit) {
        workScope.launch {
            try {
                val ids = groupRecall.bookIds(sessionId)
                mainScope.launch { onDone(ids, null) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mainScope.launch { onDone(null, "无法读取群知识授权") }
            }
        }
    }

    fun saveGroupKnowledge(sessionId: String, bookIds: List<String>, onDone: (String?) -> Unit) = runOperation(onDone) {
        if (groupRecall.saveBooks(sessionId, bookIds)) null else "无法保存群知识授权，请检查群聊和所选资料"
    }

    private val engine = GroupChatEngine(
        scope = workScope,
        store = store,
        extras = extras,
        allocator = MessageIdAllocator(DatabaseMessageMaxIdSource(dbWrapper.database), settingsRepo),
        settings = settingsRepo,
        assembler = promptAssembler,
        aiClient = aiRouter,
        config = config,
        events = { event -> onEngineEvent(event) },
        personaHooks = groupPersonaWiring?.hooks
            ?: com.rhodes.privatechat.shared.domain.persona.context.PersonaBehaviorHooks.NONE,
        onPersonaDiagnostic = { },
    )

    // MARK: - T56 A7 自动化接线钩子（计划状态 → DelayTaskLayer；默认 no-op，不改变既有行为）

    /**
     * 群自动互动计划变化监听（T56）：A7Glue 设置后，引擎每次 `AutoPlanChanged` 都会回调
     * `(groupId, plan)`，宿主据此重排 `DelayedTaskLayer`。
     * 计划取消时 plan 可能为 null（`state == "cancelled"` 时仍带 plan，由 A7Glue 统一判空）。
     */
    internal var autoPlanListener: ((String, SettingsRepository.GroupAutoChatPlan?) -> Unit)? = null

    internal fun setAutoPlanListener(listener: ((String, SettingsRepository.GroupAutoChatPlan?) -> Unit)?) {
        autoPlanListener = listener
    }

    /** 供 A7Glue 直接驱动自动轮次（到期执行体）/计划重建的唯一入口。 */
    internal fun domainEngine(): GroupChatEngine = engine

    // MARK: - 发送捕获状态（与 ChatEngineBridge 同款单飞语义）

    private var activeJob: Job? = null
    private var activeSessionId: String = ""
    private var activeViewingGroup: String = ""
    private var capturedReplyId: Long = 0L
    private var capturedUserIds: Set<Long> = emptySet()
    private var capturedError: String = ""

    /** 群聊回复落库后的维护触发（T62：群聊摘要/记忆维护此前无调用点）。 */
    private var replyMaintenanceHook: ((String) -> Unit)? = null

    internal fun setReplyMaintenanceHook(hook: ((String) -> Unit)?) {
        replyMaintenanceHook = hook
    }
    private var capturedSpeakers: List<String> = emptyList()
    private var capturedNarrationCount: Int = 0

    // ==================================================================
    // 群列表 / 群详情 / 成员（只读，真实 DB）
    // ==================================================================

    /**
     * 群列表：`chat_sessions` 过滤 `operatorId LIKE 'group_%'`，含群名 / 成员数 / 禁言数 /
     * 最后消息 / 未读 / 置顶 / 自动互动开关状态。
     *
     * 首次调用若一个群都没有，会幂等播种预设角色 + 预设阵营群（`group_f01`~`group_f21`，Android
     * SessionRepository.initPresetGroups 等价语义），保证全新安装也能进入群聊。
     */
    fun listGroups(onResult: (List<GroupSummaryDto>, String?) -> Unit) {
        workScope.launch {
            try {
                ensureGroupsSeeded()
                val operators = chatRepo.getAllOperatorsSync().associateBy { it.id }
                val groups = chatRepo.getAllSessionsSync()
                    .filter { it.operatorId.startsWith("group_") || it.id.startsWith("group_") }
                    .map { it.toSummaryDto(operators) }
                mainScope.launch { onResult(groups, null) }
            } catch (t: Throwable) {
                mainScope.launch { onResult(emptyList(), t.message ?: "读取群列表失败") }
            }
        }
    }

    /** 群详情 + 成员名册（成员 / 禁言 / 权限 / 自动互动状态）。 */
    fun groupDetail(sessionId: String, onResult: (GroupDetailDto?, String?) -> Unit) {
        workScope.launch {
            try {
                val session = chatRepo.getSession(sessionId)
                    ?: throw IllegalStateException("群聊不存在：$sessionId")
                val operators = chatRepo.getAllOperatorsSync().associateBy { it.id }
                val dto = session.toDetailDto(operators)
                mainScope.launch { onResult(dto, null) }
            } catch (t: Throwable) {
                mainScope.launch { onResult(null, t.message ?: "读取群详情失败") }
            }
        }
    }

    // ==================================================================
    // 群消息分页（复用 MessageHistoryBridge 的游标语义，群聊专属解析）
    // ==================================================================

    /**
     * 分页查询群消息。`beforeId <= 0` 取首屏；否则传上一页 `nextBeforeId`。
     * items 按 id 倒序（最新在前）。AI 行被拆成多发言人 segments（speakerName/emotion/旁白/撤回）。
     */
    fun page(sessionId: String, beforeId: Long, limit: Int, onResult: (GroupMessagePageDto, String?) -> Unit) {
        val safeLimit = if (limit <= 0) 50 else limit.coerceAtMost(200)
        workScope.launch {
            try {
                val page = loadPage(sessionId, beforeId, safeLimit)
                mainScope.launch { onResult(page, null) }
            } catch (t: Throwable) {
                mainScope.launch {
                    onResult(GroupMessagePageDto(emptyList(), false, 0L, 0), t.message ?: "读取群消息失败")
                }
            }
        }
    }

    private suspend fun loadPage(sessionId: String, beforeId: Long, limit: Int): GroupMessagePageDto {
        val session = chatRepo.getSession(sessionId)
            ?: throw IllegalStateException("群聊不存在：$sessionId")
        val operators = chatRepo.getAllOperatorsSync().associateBy { it.id }
        val fetch = limit + 1
        val rows: List<ChatMessage> = if (beforeId <= 0L) {
            chatRepo.messages.getRecentMessagesSync(sessionId, fetch.toLong())
        } else {
            val anchorTimestamp = chatRepo.messages.getMessageById(beforeId)?.timestamp
            if (anchorTimestamp != null) {
                chatRepo.messages.getMessagesBefore(sessionId, anchorTimestamp, beforeId, fetch.toLong())
            } else {
                chatRepo.messages.getRecentMessagesSync(sessionId, fetch.toLong())
            }
        }
        val hasMore = rows.size > limit
        val pageRows = if (hasMore) rows.subList(0, limit) else rows
        val items = pageRows.map { it.toGroupMessageDto(session, operators) }
        val totalCount = runCatching { chatRepo.messages.countMessages(sessionId).toInt() }.getOrDefault(0)
        return GroupMessagePageDto(
            items = items,
            hasMore = hasMore,
            nextBeforeId = items.lastOrNull()?.id ?: 0L,
            totalCount = totalCount,
        )
    }

    // ==================================================================
    // 发送（真实 GroupChatEngine）
    // ==================================================================

    /**
     * 发送一条群消息并返回取消句柄。
     *
     * - 引擎在请求模型前同步落库用户消息（`type=text`）+ reply_turn（surface="group"）；
     * - onDelta 在 AI 回复整包落库后按 4 字/25ms 分片回调（可见文本为「成员名：台词」逐行）；
     * - onDone 在整轮结束后回调一次（成功/失败均回调，error 非空表示失败）。
     */
    fun send(
        sessionId: String,
        text: String,
        onDelta: (String) -> Unit,
        onDone: (GroupSendResultDto) -> Unit,
    ): IosCancellable {
        val cancellable = IosCancellable { cancelActive() }
        val job = workScope.launch {
            try {
                val session = chatRepo.getSession(sessionId)
                    ?: throw IllegalStateException("群聊不存在：$sessionId")
                platformSynchronized(lock) {
                    activeSessionId = session.id
                    capturedReplyId = 0L
                    capturedUserIds = emptySet()
                    capturedError = ""
                    capturedSpeakers = emptyList()
                    capturedNarrationCount = 0
                }
                val engineJob = engine.sendGroupMessage(
                    groupId = session.id,
                    groupName = session.operatorName,
                    text = text,
                    mode = session.mode,
                    onResponseComplete = { stored -> completeSend(session, stored, onDelta, onDone) },
                )
                if (engineJob == null) {
                    val reason = platformSynchronized(lock) { capturedError }
                        .ifBlank { "群消息未发送（引擎拒绝）" }
                    mainScope.launch {
                        onDone(GroupSendResultDto(false, 0L, 0L, "", "", 0, reason, aiRouter.lastWasDemo))
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                mainScope.launch {
                    onDone(GroupSendResultDto(false, 0L, 0L, "", "", 0, t.message ?: "群消息发送失败", aiRouter.lastWasDemo))
                }
            }
        }
        val previous = platformSynchronized(lock) {
            val old = activeJob
            activeJob = job
            old
        }
        previous?.cancel()
        return cancellable
    }

    /** 取消在飞群聊轮次（引擎 generation 失效 + job 取消），幂等。 */
    fun cancel() = cancelActive()

    /** 当前查看的群（未读自增排除当前群；Swift 进入/退出群聊页时更新）。 */
    fun setActiveGroup(sessionId: String) {
        platformSynchronized(lock) { activeViewingGroup = sessionId }
    }

    // ==================================================================
    // 群操作：自动互动开关 / 分段撤回 / 重试 / 新建群聊
    // ==================================================================

    /** 自动互动开关（Android GroupChatViewModel.setAutoGroupChatEnabled 等价）。回调 (状态文案, 错误)。 */
    /**
     * 切换群聊模式（online / offline / director）→ 写 `chat_sessions.mode`，并让引擎失效该群缓存，
     * 使下一轮 [send] 按新模式的群回复规则（线上纯文字 / 线下·导演带【旁白】）组装提示词。
     *
     * 与私聊 [SessionListBridge.updateMode] 的差异：群聊不写 `settings.last_mode_<operatorId>`
     * （该键只用于私聊恢复上次模式，写成 last_mode_group_xx 是无意义的脏数据）。
     */
    /**
     * 撤回自己发的群消息（0.4.2 语义修正）。
     *
     * - **线上模式**：留**墓碑占位**——消息行保留，`type` 改为 `system`、正文改为
     *   「你撤回了一条消息」；同时清掉该消息触发的回复轮次并让引擎缓存失效。
     *   UI 侧 system 行天然渲染为居中灰字，与微信观感一致。
     * - **线下 / 导演模式**：不适用于「撤回」语境（用户在场、消息就是现实），
     *   退化为本地删除 = [removeGroupMessage]（与 0.4.1 行为一致）。
     *
     * 两种模式都**不动任何记忆表**（记忆与撤回/删除解耦，见 0.4.2 计划书）。
     */
    fun recallGroupMessage(sessionId: String, messageId: Long, onDone: (String?) -> Unit) =
        runOperation(onDone) { recallGroupMessageImpl(sessionId, messageId) }

    /** 撤回实现：线上模式写墓碑，其它模式走删除。 */
    private suspend fun recallGroupMessageImpl(sessionId: String, messageId: Long): String? {
        if (!isGroupLikeSession(sessionId)) return "仅支持撤回群聊消息"
        val message = chatRepo.getMessageById(messageId) ?: return null // 已不存在视作成功
        if (message.sessionId != sessionId) return "消息不属于该群"
        val mode = runCatching { chatRepo.getSession(sessionId)?.mode }.getOrNull().orEmpty()
        if (!mode.equals("online", ignoreCase = true)) {
            return removeGroupMessage(sessionId, messageId)
        }
        // 线上：清回复轮次（这条被撤回的话引发的回复不该再挂着）
        runCatching { chatRepo.deleteReplyTurnsBySourceMessage(messageId) }
        runCatching { chatRepo.deleteMessageDisplayEvents(messageId) }
        chatRepo.updateMessageContent(messageId, RECALL_TOMBSTONE_TEXT)
        chatRepo.updateMessageType(messageId, "system")
        refreshGroupPreview(sessionId)
        engine.invalidateGroup(sessionId)
        val after = chatRepo.getMessageById(messageId)
            ?: return "撤回失败（消息行不见了）"
        return if (after.type == "system" && after.content == RECALL_TOMBSTONE_TEXT) null else "撤回未生效（墓碑未写入）"
    }

    /** 本地删除群消息（不撤回语义；仅删本机 DB 行并重算会话预览）。 */
    fun deleteGroupMessage(sessionId: String, messageId: Long, onDone: (String?) -> Unit) =
        runOperation(onDone) { removeGroupMessage(sessionId, messageId) }

    /**
     * 0.4.2：任意发送者的群消息本地删除（我 / 角色 / 旁白行都可删）。
     *
     * 语义与 [deleteGroupMessage] 一致（内部复用 [removeGroupMessage]），额外做两重保护：
     * 1) 只接受 `group_` 前缀的群会话，私聊 id 直接拒绝 → 私聊删除语义完全不变；
     * 2) 消息必须属于该群，避免把别的会话的 messageId 按群路径删掉。
     *
     * 删除范围仅消息域（消息行 + 展示事件 + 回复轮次 + 重算预览），**绝不触碰任何记忆表**。
     */
    fun deleteGroupMessageAny(sessionId: String, messageId: Long, onDone: (String?) -> Unit) =
        runOperation(onDone) {
            if (!isGroupLikeSession(sessionId)) return@runOperation "仅支持删除群聊消息"
            val message = chatRepo.getMessageById(messageId)
            if (message != null && message.sessionId != sessionId) {
                return@runOperation "删除失败（消息不属于该群聊）"
            }
            removeGroupMessage(sessionId, messageId)
        }

    /**
     * 0.4.2：清空某群聊的聊天记录（群设置「清空聊天记录」入口）。
     *
     * 执行顺序：
     * 1) 强校验 `group_` 前缀，私聊 id 直接拒绝并**零删除**（防止误清私聊）；
     * 2) 单事务删除 `chat_display_events` / `reply_turns` / `chat_messages`（按 sessionId）；
     * 3) 重算会话预览：已无消息 → `lastMessage` 置空、`lastTime` 归零；
     * 4) [GroupChatEngine.invalidateGroup] 丢弃在飞 turn，防止旧上下文回写已清空的时间线；
     * 5) 校验剩余条数为 0，否则返回错误。
     *
     * **记忆保留**：`memories`（按 sessionId 的短期/日摘要）、`memory_items`（sourceKind=GROUP_CHAT）、
     * `memory_source_queue`（自带 contentText 副本）与 `chat_messages` 无外键无级联，也不在本方法
     * 的删除范围内。本方法**不调用** `deleteShortTermMemory` / `clearGroupRestartMemory`（那是
     * 「重启群聊」路径，语义完全不同），也不执行 `DELETE FROM memory_items WHERE sessionId = ?`。
     */
    fun clearGroupMessages(sessionId: String, onDone: (String?) -> Unit) =
        runOperation(onDone) { clearGroupMessagesInternal(sessionId) }

    private suspend fun clearGroupMessagesInternal(sessionId: String): String? {
        if (!isGroupLikeSession(sessionId)) return "仅支持清空群聊记录"
        chatRepo.clearSessionMessageRows(sessionId)
        clearGroupPreview(sessionId)
        engine.invalidateGroup(sessionId)
        val remaining = chatRepo.countMessages(sessionId)
        return if (remaining == 0L) null else "清空失败（仍有 $remaining 条消息）"
    }

    /** 撤回/删除共用实现：删消息行 → 清理关联回复轮次 → 重算会话预览 → 校验是否真的没了。 */
    private suspend fun removeGroupMessage(sessionId: String, messageId: Long): String? {
        val message = chatRepo.getMessageById(messageId) ?: return null // 已不存在视作成功
        chatRepo.deleteMessage(messageId)
        runCatching { chatRepo.deleteReplyTurnsBySourceMessage(messageId) }
        runCatching { chatRepo.deleteMessageDisplayEvents(messageId) }
        refreshGroupPreview(sessionId)
        engine.invalidateGroup(sessionId)
        return if (chatRepo.getMessageById(messageId) != null) "删除失败（消息仍在）" else null
    }

    /** 删消息后重算会话预览（把最后一条消息的文案/时间写回 chat_sessions）。 */
    private suspend fun refreshGroupPreview(sessionId: String) {
        val latest = chatRepo.getRecentMessagesSync(sessionId, 1).firstOrNull()
        chatRepo.updateLastMessage(
            sessionId,
            latest?.let { groupPreviewText(it) }.orEmpty(),
            latest?.timestamp ?: Clock.System.now().toEpochMilliseconds(),
        )
    }

    /**
     * 清空后的会话预览：已无消息 → `lastMessage` 置空、`lastTime` 归零（群列表显示空会话，而不是
     * 伪造一个「刚刚」的时间）；若仍有残留则按最新一条重算（理论上不应发生，仅作兜底）。
     */
    private suspend fun clearGroupPreview(sessionId: String) {
        val latest = chatRepo.getRecentMessagesSync(sessionId, 1).firstOrNull()
        chatRepo.updateLastMessage(
            sessionId,
            latest?.let { groupPreviewText(it) }.orEmpty(),
            latest?.timestamp ?: 0L,
        )
    }

    /** 群会话预览文案：图片/礼物/系统/ai_json 分别取合适的摘要。 */
    private fun groupPreviewText(message: ChatMessage): String = when {
        message.type == "image" -> "[图片]"
        message.type == "gift_hidden" || message.type == "gift_reply_failed" -> "[礼物]"
        message.type == "system" -> ""
        message.type == "ai_json" -> stripAiJsonForPreview(message.content).take(50)
        else -> message.content.take(50)
    }

    /**
     * ai_json 内容的可读摘要：按行扫描取出 `"speech": "..."` 的台词，去掉【标签】与转义换行。
     * 不用正则、不用 JSON 解析器（预览文案只需粗略可读，避免引入依赖与转义风险）。
     */
    private fun stripAiJsonForPreview(raw: String): String {
        val speeches = mutableListOf<String>()
        for (rawLine in raw.split('\n')) {
            val line = rawLine.trim()
            val keyIndex = line.indexOf("\"speech\"")
            if (keyIndex < 0) continue
            val colon = line.indexOf(':', keyIndex + 8)
            if (colon < 0) continue
            var value = line.substring(colon + 1).trim()
            if (!value.startsWith("\"")) continue
            value = value.removePrefix("\"")
            val close = value.indexOf("\"")
            if (close >= 0) value = value.take(close)
            value = value.replace("\\n", " ").replace("\\\"", "\"").trim()
            if (value.isNotEmpty()) speeches.add(value)
        }
        val text = if (speeches.isNotEmpty()) speeches.joinToString(" ") else raw
        val sb = StringBuilder()
        var depth = 0
        for (ch in text) {
            when (ch) {
                '【' -> depth++
                '】' -> if (depth > 0) depth-- else sb.append(ch)
                else -> if (depth == 0) sb.append(ch)
            }
        }
        return sb.toString().replace("\\n", " ").trim()
    }

    fun setGroupMode(sessionId: String, mode: String, onDone: (String?) -> Unit) = runOperation(onDone) {
        // 0.4.3 R4：临时群聊固定为导演模式（场景由导演场外指导），不允许切换。
        if (TempGroupIds.isTempGroup(sessionId)) return@runOperation TEMP_GROUP_MODE_LOCKED_MESSAGE
        val normalized = mode.trim().lowercase()
        require(normalized in CHAT_MODES) { "不支持的群聊模式：$mode" }
        val session = chatRepo.getSession(sessionId)
            ?: throw IllegalStateException("群聊不存在：$sessionId")
        if (session.mode != normalized) {
            settingsRepo.putPendingGroupModeTransition(
                sessionId,
                ModeTransitionPolicy.groupNotice(
                    fromMode = session.mode,
                    toMode = normalized,
                    state = settingsRepo.getGroupTurnState(sessionId),
                ),
            )
            chatRepo.sessions.updateSessionMode(sessionId, normalized)
        }
        engine.invalidateGroup(sessionId)
        null
    }

    fun setAutoGroupChatEnabled(sessionId: String, enabled: Boolean, onDone: (String?, String?) -> Unit) {
        workScope.launch {
            try {
                engine.setAutoGroupChatEnabled(sessionId, enabled)
                val status = engine.autoGroupChatStatus(sessionId)
                mainScope.launch { onDone(status, null) }
            } catch (t: Throwable) {
                mainScope.launch { onDone(null, t.message ?: "切换自动互动失败") }
            }
        }
    }

    /** 自动互动状态文案（同步读 settings；"本群已关闭" / "等待下一轮自动聊天（约N秒）" 等）。 */
    fun autoGroupChatStatus(sessionId: String): String = engine.autoGroupChatStatus(sessionId)

    /** 撤回 AI 消息的单个分段（群聊独有；全段撤回 → 引擎删整条，与 oracle 一致）。 */
    fun recallSegment(sessionId: String, messageId: Long, segmentIndex: Int, onDone: (String?) -> Unit) =
        runOperation(onDone) {
            val before = chatRepo.messages.getMessageById(messageId) ?: return@runOperation "消息不存在"
            engine.recallMessageSegment(sessionId, messageId, segmentIndex)?.join()
            val after = chatRepo.messages.getMessageById(messageId)
            when {
                after == null -> null // 全部段已撤回 → 引擎删整条
                after.content != before.content -> null
                else -> "该分段撤回未生效"
            }
        }

    /** 重试未送达群消息（引擎仅接受 send_failed / gift_reply_failed）。 */
    fun retryMessage(sessionId: String, messageId: Long, onDone: (String?) -> Unit) =
        runOperation(onDone) {
            if (engine.retryFailedMessage(sessionId, messageId)) null else "该消息当前不可重试（仅「未送达」消息可重试）"
        }

    /**
     * 新建群聊（Android NewGroup 的最小可用等价：写 `chat_sessions` 一行，id=operatorId=`group_<hex>`）。
     * 成员只能选真实存在的 operator；成功后回调 (新群 chatId, 错误)。
     */
    fun createGroup(name: String, memberIds: List<String>, onDone: (String?, String?) -> Unit) {
        workScope.launch {
            try {
                val groupName = name.trim()
                if (groupName.isEmpty()) throw IllegalArgumentException("群名不能为空")
                val operators = chatRepo.getAllOperatorsSync()
                val validIds = memberIds.map(String::trim).filter(String::isNotBlank).distinct()
                    .filter { id -> operators.any { it.id == id } }
                if (validIds.size < 2) throw IllegalArgumentException("至少选择 2 位群成员")
                val now = Clock.System.now().toEpochMilliseconds()
                val groupId = "group_" + now.toString(16) + Random.nextInt(0x1000, 0xFFFF).toString(16)
                chatRepo.insertSession(
                    ChatSession(
                        id = groupId,
                        operatorId = groupId,
                        operatorName = groupName,
                        lastMessage = "",
                        lastTime = now,
                        mode = "online",
                        members = validIds.joinToString(","),
                        rules = "",
                    ),
                )
                mainScope.launch { onDone(groupId, null) }
            } catch (t: Throwable) {
                mainScope.launch { onDone(null, t.message ?: "新建群聊失败") }
            }
        }
    }

    /**
     * 0.4.3 R1：**移除群成员**（修「群聊内角色信息无法删除」缺陷）。
     *
     * 语义（计划书 §2.2）：
     * 1) 强校验 `group_` / `tmpgroup_` 前缀与会话存在，私聊 id 零副作用拒绝；
     * 2) 成员必须确实在 `chat_sessions.members`（逗号分隔；兼容按 id 或名字存储的历史群）；
     * 3) **至少保留 1 名成员**，否则「至少要保留一位成员」；
     * 4) 只更新 `chat_sessions.members`（顺带清掉该成员在 `mutedMembers` 里的残留）；
     * 5) **历史消息全部保留**（成员已发过的发言属群历史，不删）；
     * 6) [GroupChatEngine.invalidateGroup] 丢弃旧成员上下文缓存；
     * 7) **不动 memories / memory_items / memory_source_queue / impressions / relationships**。
     *
     * 返回 null = 成功；非空 = 可直接展示的错误文案。
     */
    fun removeGroupMember(sessionId: String, memberOperatorId: String, onDone: (String?) -> Unit) =
        runOperation(onDone) { removeGroupMemberInternal(sessionId, memberOperatorId) }

    private suspend fun removeGroupMemberInternal(sessionId: String, memberOperatorId: String): String? {
        if (!isGroupLikeSession(sessionId)) return "仅支持移除群聊成员"
        val session = chatRepo.getSession(sessionId) ?: return "群聊不存在：$sessionId"
        val target = memberOperatorId.trim()
        if (target.isEmpty()) return "成员标识不能为空"
        val stored = session.members.split(',').map { it.trim() }.filter { it.isNotBlank() }
        if (stored.isEmpty()) return "该群没有可移除的成员"
        // 成员列可能存 operatorId 或角色名（历史群/演示群）：两种形态都认，避免「看得见删不掉」。
        val operator = runCatching { chatRepo.getOperator(target) }.getOrNull()
            ?: runCatching { chatRepo.getAllOperatorsSync().firstOrNull { it.id == target || it.name == target } }.getOrNull()
        val removableKeys = buildSet {
            add(target)
            operator?.let { add(it.id); add(it.name) }
        }.filter { it.isNotBlank() }.toSet()
        val matched = stored.filter { it in removableKeys }
        if (matched.isEmpty()) return "该成员不在群里：$target"
        val remaining = stored.filterNot { it in removableKeys }
        if (remaining.isEmpty()) return "至少要保留一位成员"
        val remainingCsv = remaining.joinToString(",")
        val mutedAfter = session.mutedMembers.split(',').map { it.trim() }
            .filter { it.isNotBlank() && it !in removableKeys }
            .joinToString(",")
        chatRepo.insertSession(session.copy(members = remainingCsv, mutedMembers = mutedAfter))
        engine.invalidateGroup(sessionId)
        val after = chatRepo.getSession(sessionId)?.members.orEmpty().split(',').map { it.trim() }
        if (after.any { it in removableKeys }) return "移除失败（成员仍在群里）"
        if (after.count { it.isNotBlank() } < 1) return "至少要保留一位成员"
        return null
    }

    /**
     * 0.4.3 R4：**创建临时群聊（偶遇 / 相遇场景）**。
     *
     * - 会话 id = `tmpgroup_<uuid>`（与 `group_*` / `session_*` 互不重叠，**零 schema 变更**）；
     * - [anchorOperatorId] = 同行角色（用户当前与之在一起），落库时提到 `members` 首位（提示词据此标注「与你同行」）；
     * - 其余 [memberOperatorIds] = 偶遇角色；**至少 2 名成员（含锚点）**；
     * - [sceneText] 写入 `chat_sessions.rules`（相遇场景，供提示词规则 3 与 UI 卡片展示）；
     * - `mode` **固定 `director`**（用户是场外导演，按需求方 0.4.3 修正 1）；
     * - 成功后回调 (新会话 id, null)；失败回调 (null, 错误文案)，不落任何行。
     */
    fun createTempGroup(
        memberOperatorIds: List<String>,
        anchorOperatorId: String,
        sceneText: String,
        onDone: (String?, String?) -> Unit,
    ) {
        workScope.launch {
            try {
                val anchors = TempGroupIds.orderedMemberIds(anchorOperatorId, memberOperatorIds)
                val anchor = anchorOperatorId.trim()
                if (anchor.isEmpty()) throw IllegalArgumentException("请选择同行角色")
                if (anchors.size < 2) throw IllegalArgumentException("至少选择 2 位成员（含同行角色）")
                val operators = chatRepo.getAllOperatorsSync()
                fun resolve(key: String): String? = operators.firstOrNull { it.id == key }?.id
                    ?: operators.firstOrNull { it.name == key }?.id
                    ?: operators.firstOrNull { it.id == key || it.name == key }?.id
                val resolvedAnchor = resolve(anchor)
                    ?: throw IllegalArgumentException("同行角色不存在：$anchor")
                val resolvedMembers = anchors.mapNotNull { resolve(it) }.distinct()
                if (resolvedAnchor !in resolvedMembers) {
                    throw IllegalArgumentException("同行角色不存在：$anchor")
                }
                if (resolvedMembers.size < 2) throw IllegalArgumentException("至少选择 2 位成员（含同行角色）")
                val anchorOperator = operators.first { it.id == resolvedAnchor }
                val now = Clock.System.now().toEpochMilliseconds()
                val sessionId = TempGroupIds.newSessionId()
                chatRepo.insertSession(
                    ChatSession(
                        id = sessionId,
                        operatorId = sessionId,
                        operatorName = "偶遇 · ${anchorOperator.name}",
                        lastMessage = "",
                        lastTime = now,
                        mode = TEMP_GROUP_MODE,
                        members = TempGroupIds.orderedMemberIds(resolvedAnchor, resolvedMembers).joinToString(","),
                        rules = sceneText.trim(),
                    ),
                )
                mainScope.launch { onDone(sessionId, null) }
            } catch (t: Throwable) {
                mainScope.launch { onDone(null, t.message ?: "创建临时群聊失败") }
            }
        }
    }

    /**
     * 0.4.3 R4：临时群聊列表（`operatorId LIKE 'tmpgroup_%'`，按最后活跃倒序）。
     * 与 [listGroups]（仅 `group_%`）完全分离：临时群不进既有群列表，既有群列表行为不变。
     */
    /**
     * 诊断（仅 0.4.3 验收用）：返回最近一次**临时群回合实际注入**的「成员私聊背景」原文。
     * 用于向用户/验收证明「临时群里的角色确实读到了对应私聊消息与记忆」。
     * 非临时群会话恒为空串。
     */
    fun debugLastTempGroupPrivateContext(): String =
        runCatching { engine.lastTempGroupPrivateContext() }.getOrDefault("")

    fun listTempGroups(onResult: (List<TempGroupSummaryDto>, String?) -> Unit) {
        workScope.launch {
            try {
                val operators = chatRepo.getAllOperatorsSync().associateBy { it.id }
                val groups = chatRepo.getAllSessionsSync()
                    .filter { TempGroupIds.isTempGroup(it.id) || TempGroupIds.isTempGroup(it.operatorId) }
                    .sortedByDescending { it.lastTime }
                    .map { it.toTempSummaryDto(operators) }
                mainScope.launch { onResult(groups, null) }
            } catch (t: Throwable) {
                mainScope.launch { onResult(emptyList(), t.message ?: "读取临时群聊失败") }
            }
        }
    }

    /** 0.4.3 R4：清空临时群聊消息（复用 0.4.2 的清空语义；记忆表一行不删）。 */
    fun clearTempGroupMessages(sessionId: String, onDone: (String?) -> Unit) =
        runOperation(onDone) {
            if (!TempGroupIds.isTempGroup(sessionId)) return@runOperation "仅支持清空临时群聊记录"
            clearGroupMessagesInternal(sessionId)
        }

    /** 0.4.3 R4：删除临时群聊单条消息（任意发送者；复用 0.4.2 的删除语义）。 */
    fun deleteTempGroupMessage(sessionId: String, messageId: Long, onDone: (String?) -> Unit) =
        runOperation(onDone) {
            if (!TempGroupIds.isTempGroup(sessionId)) return@runOperation "仅支持删除临时群聊消息"
            val message = chatRepo.getMessageById(messageId)
            if (message != null && message.sessionId != sessionId) {
                return@runOperation "删除失败（消息不属于该临时群聊）"
            }
            removeGroupMessage(sessionId, messageId)
        }

    /**
     * 0.4.3 R4：删除临时群聊（场景结束后的「归档/删除」）。
     *
     * 只删会话行 + 该会话的消息域三类行；**刻意不走** `chatRepo.deleteSession`
     * （它会 `purgeSessionData` 连带删 memories/memory_items/memory_source_queue 等记忆派生行）。
     * 记忆表一行不删是 0.4.2 起就定下的红线，临时群同样适用。
     */
    fun deleteTempGroup(sessionId: String, onDone: (String?) -> Unit) =
        runOperation(onDone) {
            if (!TempGroupIds.isTempGroup(sessionId)) return@runOperation "仅支持删除临时群聊"
            chatRepo.getSession(sessionId) ?: return@runOperation "临时群聊不存在：$sessionId"
            chatRepo.clearSessionMessageRows(sessionId)
            chatRepo.sessions.deleteSession(sessionId)
            engine.invalidateGroup(sessionId)
            if (chatRepo.getSession(sessionId) != null) return@runOperation "删除失败（会话仍在）"
            // M2-F-03：会话行删除后清理该临时群 session-only Persona 数据（只清 tmp sessionId 的 session state/events/decisions；
            // 不触碰 global/private 数据；失败可重试且清理幂等）。
            val cleanup = runCatching {
                TempGroupLifecycleService(dbWrapper.database).purgeSessionOnlyData(
                    sessionId = sessionId,
                    nowMs = Clock.System.now().toEpochMilliseconds(),
                )
            }
            cleanup.exceptionOrNull()?.let { e ->
                return@runOperation "临时群已删除，但临时 Persona 数据清理失败（可重试）: ${e::class.simpleName ?: "error"}"
            }
            null
        }

    /** 群聊当前是否演示通道（未配置模型供应商/无 Key）；UI 用于「演示」标记。 */
    fun isDemoMode(): Boolean = !providerResolver.resolve().isConfigured

    /** 媒体 ID → 本机绝对路径（群图片消息渲染用；与私聊桥同语义）。 */
    fun imagePath(imageId: String): String {
        if (imageId.isBlank()) return ""
        if (imageId.startsWith("http://") || imageId.startsWith("https://") || imageId.startsWith("data:")) return imageId
        val direct = imageId.removePrefix("file://")
        if (direct.startsWith("/") && com.rhodes.privatechat.shared.files.FileIo.exists(direct)) return direct
        return ""
    }

    // ==================================================================
    // 内部：分组捕获 / 回包 / 事件
    // ==================================================================

    private fun cancelActive() {
        val sessionId = platformSynchronized(lock) { activeSessionId }
        if (sessionId.isNotEmpty()) engine.cancelGroupRequests(sessionId)
        platformSynchronized(lock) { activeJob }?.cancel()
    }

    private fun runOperation(onDone: (String?) -> Unit, block: suspend () -> String?) {
        workScope.launch {
            val outcome = try {
                block()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                t.message ?: "操作失败"
            }
            mainScope.launch { onDone(outcome) }
        }
    }

    private fun onEngineEvent(event: GroupEngineEvent) {
        when (event) {
            is GroupEngineEvent.ReplyStored -> {
                platformSynchronized(lock) {
                    if (activeSessionId.isEmpty() || event.groupId == activeSessionId) {
                        capturedReplyId = event.aiMessageId
                        capturedUserIds = event.userMessageIds
                        capturedSpeakers = event.speakers
                        capturedNarrationCount = event.narrationCount
                    }
                }
                // T62：群聊回复后触发上下文维护（摘要/记忆重试）。
                // 0.4.3 R4：临时群聊不参与既有「摘要/长期记忆写入」群路径（计划书 §4.5：避免污染群记忆）。
                if (!TempGroupIds.isTempGroup(event.groupId)) {
                    runCatching { replyMaintenanceHook?.invoke(event.groupId) }
                }
            }
            is GroupEngineEvent.Toast -> platformSynchronized(lock) {
                if (capturedError.isEmpty()) capturedError = event.message
            }
            is GroupEngineEvent.Undelivered -> platformSynchronized(lock) {
                if (capturedError.isEmpty()) capturedError = "本轮未生成可见回复"
            }
            is GroupEngineEvent.AutoPlanChanged -> {
                val plan = if (event.state == "cancelled") null else runCatching {
                    runCatching { settingsRepo.getGroupAutoChatPlan(event.groupId) }.getOrNull()
                }.getOrNull()
                autoPlanListener?.invoke(event.groupId, plan)
            }
            is GroupEngineEvent.UnhideSession -> sessionProvider.unhide(event.groupId)
            is GroupEngineEvent.UnreadHint -> {
                val viewing = platformSynchronized(lock) { activeViewingGroup }
                if (event.groupId != viewing) {
                    workScope.launch { runCatching { chatRepo.incrementUnread(event.groupId, event.count) } }
                }
            }
            else -> Unit
        }
    }

    private fun completeSend(
        session: ChatSession,
        stored: Boolean,
        onDelta: (String) -> Unit,
        onDone: (GroupSendResultDto) -> Unit,
    ) {
        val (replyId, userIds, speakers, narrationCount, captured) = platformSynchronized(lock) {
            CapturedSend(capturedReplyId, capturedUserIds, capturedSpeakers, capturedNarrationCount, capturedError)
        }
        val demoRound = aiRouter.lastWasDemo
        val providerFailure = realProviderClient.lastError
        mainScope.launch {
            val message = if (replyId > 0L) runCatching { chatRepo.messages.getMessageById(replyId) }.getOrNull() else null
            val segments = message?.let { parseSegments(it) }.orEmpty()
            val text = segments.filter { it.text.isNotBlank() }
                .joinToString("\n") { "${it.speakerName}：${it.text}" }
            if (text.isNotEmpty()) {
                var index = 0
                while (index < text.length) {
                    val end = minOf(index + 4, text.length)
                    runCatching { onDelta(text.substring(index, end)) }
                    index = end
                    delay(25)
                }
            }
            var error = when {
                captured.isNotEmpty() -> captured
                stored && text.isNotEmpty() -> ""
                else -> "本轮未生成可见回复"
            }
            if (error.isNotEmpty() && providerFailure.isNotEmpty()) error = providerFailure
            runCatching {
                onDone(
                    GroupSendResultDto(
                        ok = stored && text.isNotEmpty(),
                        userMessageId = userIds.maxOrNull() ?: 0L,
                        aiMessageId = replyId,
                        text = text,
                        speakersCsv = speakers.joinToString("、"),
                        narrationCount = narrationCount,
                        error = error,
                        demo = demoRound,
                    ),
                )
            }
        }
    }

    private data class CapturedSend(
        val replyId: Long,
        val userIds: Set<Long>,
        val speakers: List<String>,
        val narrationCount: Int,
        val error: String,
    )

    // ==================================================================
    // 内部：DTO 映射
    // ==================================================================

    private suspend fun ensureGroupsSeeded() {
        chatRepo.ensurePresetOperators()
        if (chatRepo.getGroupCount() == 0) {
            chatRepo.initPresetGroups()
        }
    }

    private fun ChatSession.toSummaryDto(operators: Map<String, com.rhodes.privatechat.shared.model.Operator>): GroupSummaryDto {
        val memberIds = members.split(',').map(String::trim).filter(String::isNotBlank)
        val mutedIds = mutedMembers.split(',').map(String::trim).filter(String::isNotBlank)
        return GroupSummaryDto(
            sessionId = id,
            name = operatorName.ifBlank { operatorId },
            memberCount = memberIds.size,
            mutedCount = memberIds.count { memberId -> memberId in mutedIds || operators[memberId]?.name?.let { it in mutedIds } == true },
            lastMessage = lastMessage,
            lastTime = lastTime,
            unreadCount = unreadCount,
            isPinned = isPinned,
            mode = mode,
            autoEnabled = settingsRepo.getGroupAuto(id),
            autoStatus = runCatching { engine.autoGroupChatStatus(id) }.getOrDefault(""),
        )
    }

    /**
     * 0.4.3 R4：临时群聊列表行映射（锚点 = members 首位；场景取自 rules；模式固定 director）。
     * 与 [GroupSummaryDto] 独立，避免给既有群列表 DTO 增列（Swift 侧零影响）。
     */
    private fun ChatSession.toTempSummaryDto(
        operators: Map<String, com.rhodes.privatechat.shared.model.Operator>,
    ): TempGroupSummaryDto {
        val memberIds = TempGroupIds.memberIds(members)
        val anchorId = TempGroupIds.anchorOperatorId(members)
        return TempGroupSummaryDto(
            sessionId = id,
            name = operatorName.ifBlank { operatorId },
            anchorOperatorId = anchorId,
            anchorName = operators[anchorId]?.name.orEmpty(),
            memberIdsCsv = memberIds.joinToString(","),
            memberCount = memberIds.size,
            memberNames = memberIds.map { operators[it]?.name ?: it },
            sceneText = rules,
            lastMessage = lastMessage,
            lastTime = lastTime,
            unreadCount = unreadCount,
            isPinned = isPinned,
            mode = mode,
        )
    }

    private fun ChatSession.toDetailDto(
        operators: Map<String, com.rhodes.privatechat.shared.model.Operator>,
    ): GroupDetailDto {
        val memberIds = members.split(',').map(String::trim).filter(String::isNotBlank).distinct()
        val mutedIds = mutedMembers.split(',').map(String::trim).filter(String::isNotBlank)
        val memberDtos = memberIds.map { memberId ->
            val operator = operators[memberId]
            val muted = memberId in mutedIds || (operator != null && operator.name in mutedIds)
            GroupMemberDto(
                id = memberId,
                name = operator?.name ?: memberId,
                title = operator?.title.orEmpty(),
                avatarId = operator?.avatarUri.orEmpty(),
                isMuted = muted,
                isResolved = operator != null,
            )
        }
        return GroupDetailDto(
            sessionId = id,
            name = operatorName.ifBlank { operatorId },
            avatarId = avatarUri,
            mode = mode,
            rules = rules,
            memberCount = memberDtos.size,
            mutedCount = memberDtos.count { it.isMuted },
            members = memberDtos,
            lastMessage = lastMessage,
            lastTime = lastTime,
            unreadCount = unreadCount,
            isPinned = isPinned,
            autoEnabled = settingsRepo.getGroupAuto(id),
            autoMasterEnabled = settingsRepo.autoAiEnabled,
            autoStatus = runCatching { engine.autoGroupChatStatus(id) }.getOrDefault(""),
            autoMaxRounds = settingsRepo.groupAutoMaxRounds,
        )
    }

    private fun ChatMessage.toGroupMessageDto(
        session: ChatSession,
        operators: Map<String, com.rhodes.privatechat.shared.model.Operator>,
    ): GroupMessageDto {
        val segments = parseSegments(this).mapIndexed { index, segment ->
            GroupMessageSegmentDto(
                index = index,
                speakerName = segment.speakerName,
                speakerId = segment.speakerId,
                avatarId = operators[segment.speakerId]?.avatarUri.orEmpty(),
                text = segment.text,
                emotion = segment.emotion,
                isNarration = segment.isNarration,
                isRecalled = segment.isRecalled(index),
            )
        }
        return GroupMessageDto(
            id = id,
            sessionId = sessionId,
            senderName = when {
                isMe -> "我"
                type == "system" -> "系统"
                senderName.isNotBlank() -> senderName
                else -> session.operatorName
            },
            isMe = isMe,
            type = type,
            text = segments.filter { it.text.isNotBlank() }.joinToString("\n") { it.text },
            imageId = if (type == "image") GroupImageJsonContract.parse(content)?.imageUri.orEmpty() else "",
            timePayload = timePayload(timestamp),
            timestamp = timestamp,
            mode = mode,
            isRecalled = segments.isNotEmpty() && segments.all { it.isRecalled },
            segments = segments,
        )
    }

    private data class ParsedSegment(
        val speakerName: String,
        val speakerId: String,
        val text: String,
        val emotion: String,
        val isNarration: Boolean,
        val rawContent: String? = null,
    ) {
        fun isRecalled(index: Int): Boolean =
            rawContent?.let { GroupReplyParser.isGroupSegmentRecalled(it, index) } ?: false
    }

    /** 群消息解析：`ai_json` → 多发言人分组；其它类型按单段展示（与 Android MessageParser 对齐）。 */
    private fun parseSegments(message: ChatMessage): List<ParsedSegment> {
        if (message.type != "ai_json") {
            val text = when (message.type) {
                "image" -> GroupImageJsonContract.parse(message.content)?.let { image ->
                    if (image.failed) "[图片发送失败]" else image.caption.ifBlank { "[图片]" }
                } ?: "[图片]"
                "gift_hidden" -> "[送出了礼物]"
                "gift_reply_failed" -> "[礼物回复失败]"
                "send_failed" -> message.content
                else -> message.content.trim()
            }
            return listOf(
                ParsedSegment(
                    speakerName = if (message.isMe) "我" else if (message.type == "system") "系统" else message.senderName,
                    speakerId = "",
                    text = text,
                    emotion = "",
                    isNarration = false,
                ),
            )
        }
        val results: List<GroupMsgResult> = GroupReplyParser.decodeGroupResultsOrNull(message.content).orEmpty()
        if (results.isEmpty()) {
            return listOf(
                ParsedSegment(
                    speakerName = message.senderName,
                    speakerId = "",
                    text = message.content.take(300),
                    emotion = "",
                    isNarration = false,
                ),
            )
        }
        return results.map { result ->
            val narration = result.type.equals("narration", ignoreCase = true) || result.speaker == "旁白"
            ParsedSegment(
                speakerName = if (narration) "旁白" else result.speaker.ifBlank { message.senderName },
                speakerId = if (narration) "" else result.speakerId,
                text = result.message,
                emotion = result.emotion,
                isNarration = narration,
                rawContent = message.content,
            )
        }
    }

    private fun timePayload(timestamp: Long): String {
        if (timestamp <= 0L) return ""
        return runCatching {
            val local = Instant.fromEpochMilliseconds(timestamp).toLocalDateTime(TimeZone.currentSystemDefault())
            val now = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
                .toLocalDateTime(TimeZone.currentSystemDefault())
            val hour = local.hour.toString().padStart(2, '0')
            val minute = local.minute.toString().padStart(2, '0')
            if (local.date == now.date) "$hour:$minute" else "${local.monthNumber}/${local.dayOfMonth} $hour:$minute"
        }.getOrDefault("")
    }

    private fun isDeepseekThinking(): Boolean =
        runCatching { settingsRepo.provider == "deepseek" && settingsRepo.deepseekThinkingEnabled }.getOrDefault(false)
}

/** 群列表行（真实 chat_sessions + 成员/禁言计数 + 自动互动开关状态）。 */
class GroupSummaryDto(
    val sessionId: String,
    val name: String,
    val memberCount: Int,
    val mutedCount: Int,
    val lastMessage: String,
    val lastTime: Long,
    val unreadCount: Int,
    val isPinned: Boolean,
    val mode: String,
    val autoEnabled: Boolean,
    val autoStatus: String,
)

/**
 * 0.4.3 R4：临时群聊列表行。
 *
 * - [anchorOperatorId]/[anchorName] = 同行角色（`members` 首位）；
 * - [memberNames] 按 members 顺序（锚点在前），供列表头像/名称展示；
 * - [sceneText] = `chat_sessions.rules`（相遇场景，创建时写入）；
 * - [mode] 恒为 `director`（临时群固定导演模式，不可切换）。
 */
class TempGroupSummaryDto(
    val sessionId: String,
    val name: String,
    val anchorOperatorId: String,
    val anchorName: String,
    val memberIdsCsv: String,
    val memberCount: Int,
    val memberNames: List<String>,
    val sceneText: String,
    val lastMessage: String,
    val lastTime: Long,
    val unreadCount: Int,
    val isPinned: Boolean,
    val mode: String,
)

/** 群成员（operators 名册解析结果 + 禁言状态 = Android 群聊唯一成员权限维度）。 */
class GroupMemberDto(
    val id: String,
    val name: String,
    val title: String,
    val avatarId: String,
    /** mutedMembers 命中（id 或名字）→ 禁言。 */
    val isMuted: Boolean,
    /** operators 表中是否存在；false = 名册未同步（引擎会 release 该轮并提示重试）。 */
    val isResolved: Boolean,
) {
    /** 权限文案（成员权限 = 是否禁言；与 Android GroupEditScreen 的 Switch 语义一致）。 */
    val permissionText: String get() = if (isMuted) "已禁言" else "可发言"
}

/** 群详情（头部：群名/成员数/模式；成员名册；自动互动开关）。 */
class GroupDetailDto(
    val sessionId: String,
    val name: String,
    val avatarId: String,
    val mode: String,
    val rules: String,
    val memberCount: Int,
    val mutedCount: Int,
    val members: List<GroupMemberDto>,
    val lastMessage: String,
    val lastTime: Long,
    val unreadCount: Int,
    val isPinned: Boolean,
    val autoEnabled: Boolean,
    /** 总自动内容开关（settings.autoAiEnabled）；false 时群开关打开也不会自动轮次。 */
    val autoMasterEnabled: Boolean,
    val autoStatus: String,
    val autoMaxRounds: Int,
)

/** 群消息的一个发言段（AI 行按发言人拆分；旁白 isNarration=true）。 */
class GroupMessageSegmentDto(
    val index: Int,
    val speakerName: String,
    val speakerId: String,
    val avatarId: String,
    val text: String,
    val emotion: String,
    val isNarration: Boolean,
    val isRecalled: Boolean,
)

/** 群消息行（一条 DB 行；ai_json 行含多段 segments）。 */
class GroupMessageDto(
    val id: Long,
    val sessionId: String,
    val senderName: String,
    val isMe: Boolean,
    val type: String,
    val text: String,
    val imageId: String,
    val timePayload: String,
    val timestamp: Long,
    val mode: String,
    val isRecalled: Boolean,
    val segments: List<GroupMessageSegmentDto>,
)

/** 群消息分页结果（items 按 id 倒序）。 */
class GroupMessagePageDto(
    val items: List<GroupMessageDto>,
    val hasMore: Boolean,
    val nextBeforeId: Long,
    val totalCount: Int,
)

/** 群聊发送结果（onDone 一次回调）。 */
class GroupSendResultDto(
    val ok: Boolean,
    val userMessageId: Long,
    val aiMessageId: Long,
    val text: String,
    /** 本轮发言人（「、」连接，便于自检日志）。 */
    val speakersCsv: String,
    val narrationCount: Int,
    val error: String,
    val demo: Boolean,
)

/**
 * 真实/演示路由客户端（与 ChatEngineBridge 的 RoutingStreamingClient 同语义，独立一份避免改动 T44 文件）：
 * 每次 complete 重新解析配置 → 已配置走 Ktor Darwin SSE，否则走本地确定性演示通道。
 */
private class GroupRoutingStreamingClient(
    private val resolver: ProviderConfigResolver,
    private val demo: StreamingClient,
    private val real: RealProviderStreamingClient,
) : StreamingClient {
    var lastWasDemo: Boolean = true
        private set

    override suspend fun complete(messages: List<AiMessage>, stage: String): String {
        val config = resolver.resolve()
        if (config.isConfigured) {
            lastWasDemo = false
            return real.complete(messages, stage)
        }
        lastWasDemo = true
        return demo.complete(messages, stage)
    }
}

/**
 * 演示群聊通道：不联网，输出符合群聊 tagged 协议的确定性回复。
 *
 * 从提示词里解析「发言标识：<id>」拿到真实成员，按 tagged 协议输出 2 位成员台词 +
 * 合法【群聊回合状态】块 → 引擎的解析/归一化/落库/结算全链路与真实模型完全一致。
 */
private class DemoGroupStreamingClient : StreamingClient {
    override suspend fun complete(messages: List<AiMessage>, stage: String): String {
        delay(150)
        val promptText = messages.joinToString("\n") { it.content }
        val members = parseMembers(promptText)
        // 0.4.3：临时群的用户输入标签是「本轮输入 · 可能是导演指令，也可能是用户在场景中的言行」，
        // 因此先认既有群聊标签，再退化为任意「用户：」行（演示通道只用于本地桩，容错优先）。
        val userText = (Regex("【用户本轮消息】\\s*\\n?\\s*用户[：:]\\s*([^\\n]*)").find(promptText)
            ?: Regex("【本轮输入[^\\n]*】\\s*\\n?\\s*用户[：:]\\s*([^\\n]*)").find(promptText)
            ?: Regex("\\n用户[：:]\\s*([^\\n]*)").find(promptText))
            ?.groupValues?.get(1)?.trim()?.take(80)?.ifBlank { null }
            ?: "大家好啊"
        val picked = members.take(2).ifEmpty { listOf("妮可" to "zzz058") }
        return buildString {
            append("【群聊回合状态】\n")
            append("【当前主线】演示模式下的群聊寒暄\n")
            append("【用户本轮作用】提问\n")
            append("【本轮承接】用户在群里发了消息\n")
            append("【本轮新增推进】成员们依次回应了用户的问候\n")
            append("【主线状态】继续\n")
            append("【下轮焦点】用户回应成员们的态度\n")
            picked.forEachIndexed { index, (name, id) ->
                append("【发言人: $id】\n")
                append("【心情】").append(if (index == 0) "平静" else "温和").append("\n")
                append(
                    if (index == 0) {
                        "（演示模式，本地群聊桩）$name 收到了「$userText」。当前未配置模型供应商，" +
                            "在「设置 → 模型供应商」填写 API Key 后，群聊会切换到真实模型。"
                    } else {
                        "（演示模式）$name 也在，大家继续聊。"
                    },
                )
                append("\n")
            }
        }
    }

    /** 从成员资料块解析「名字：X / 发言标识：id」对（按发言标识顺序）。 */
    private fun parseMembers(promptText: String): List<Pair<String, String>> {
        val names = Regex("名字[：:]\\s*([^\\n，,]+)").findAll(promptText)
            .map { it.groupValues[1].trim() }.toList()
        val ids = Regex("发言标识[：:]\\s*([A-Za-z0-9_\\-]+)").findAll(promptText)
            .map { it.groupValues[1].trim() }.toList()
        return ids.indices.mapNotNull { index ->
            val id = ids.getOrNull(index) ?: return@mapNotNull null
            val name = names.getOrNull(index) ?: id
            name to id
        }.distinctBy { it.second }.take(4)
    }
}
