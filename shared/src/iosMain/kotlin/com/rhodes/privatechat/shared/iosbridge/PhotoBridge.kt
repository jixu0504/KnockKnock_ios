@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalObjCName::class)

package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.domain.chat.ImageMessageContract
import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import com.rhodes.privatechat.shared.domain.media.MediaRepository
import com.rhodes.privatechat.shared.domain.media.MediaSource
import com.rhodes.privatechat.shared.files.FileIo
import com.rhodes.privatechat.shared.files.MediaDirectory
import com.rhodes.privatechat.shared.files.MediaStoreIos
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.network.ProviderConfigResolver
import com.rhodes.privatechat.shared.network.RealProviderStreamingClient
import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenError
import com.rhodes.privatechat.shared.photogen.ImageGenErrors
import com.rhodes.privatechat.shared.photogen.ImageGenProviders
import com.rhodes.privatechat.shared.photogen.ImageGenResult
import com.rhodes.privatechat.shared.photogen.PhotoContextProvider
import com.rhodes.privatechat.shared.photogen.PhotoDialogueTurn
import com.rhodes.privatechat.shared.photogen.PhotoGenEvent
import com.rhodes.privatechat.shared.photogen.PhotoGenProgress
import com.rhodes.privatechat.shared.photogen.PhotoGenRequest
import com.rhodes.privatechat.shared.photogen.PhotoGenService
import com.rhodes.privatechat.shared.photogen.PhotoMediaSink
import com.rhodes.privatechat.shared.photogen.PhotoMessageSink
import com.rhodes.privatechat.shared.photogen.PhotoPromptTemplates
import com.rhodes.privatechat.shared.photogen.PhotoQuota
import com.rhodes.privatechat.shared.photogen.PhotoQuotaDecision
import com.rhodes.privatechat.shared.photogen.PhotoQuotaKeys
import com.rhodes.privatechat.shared.photogen.PhotoQuotaReasons
import com.rhodes.privatechat.shared.photogen.PhotoQuotaStore
import com.rhodes.privatechat.shared.photogen.PhotoRejectKinds
import com.rhodes.privatechat.shared.photogen.PhotoScene
import com.rhodes.privatechat.shared.photogen.PhotoSceneBuilder
import com.rhodes.privatechat.shared.photogen.PhotoSceneExtractor
import com.rhodes.privatechat.shared.photogen.ReferenceImageGenGateway
import com.rhodes.privatechat.shared.photogen.SettingsPhotoQuotaStore
import com.rhodes.privatechat.shared.photogen.shouldRequestPhoto
import com.rhodes.privatechat.shared.platformSynchronized
import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.security.toNSData
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock as DateTimeClock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSLog
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDefaults
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIGraphicsBeginImageContextWithOptions
import platform.UIKit.UIGraphicsEndImageContext
import platform.UIKit.UIGraphicsGetImageFromCurrentImageContext
import kotlin.native.ObjCName

/**
 * 角色照片生成 · iOS 桥（0.4.0 P2；计划书 §4.6 窄门面）。
 *
 * 职责边界（D4）：
 * - 只做「Swift ↔ 共享层」的窄门面：状态、生成/取消/重试、事件流；
 * - 编排全部在 commonMain `PhotoGenService`（配额 → 场景 → i2i → 校验 → 落库 → 插消息 → 事件）；
 * - **参考图字节由 Swift 侧传入**（[generatePhoto] / [generatePhotoWithReferenceFiles]），
 *   commonMain 不做图像放大；本文件自带 [PhotoReferenceLoader] 供「聊天触发」自动路径
 *   从 App Bundle 读头像并放大到 768×768（CoreGraphics/UIKit，仅 iosMain）。
 * - 聊天接线：[onReplyStored] 由 `ChatEngineBridge` 的 `ReplyStored` 增量钩子调用；
 *   **群聊不接**（`group_` 前缀直接返回），线下/导演由 `shouldRequestPhoto` 的模式闸门拦住（D2/D3）。
 */

// ---------------------------------------------------------------------------
// Swift 窄门面 DTO（只用简单类型，不暴露 Kotlin 密封类 / ByteArray 语义）
// ---------------------------------------------------------------------------

/** 照片事件类型（Swift 侧按字符串 switch）。 */
object PhotoEventTypes {
    const val STARTED: String = "started"
    const val SCENE: String = "scene"
    const val PROGRESS: String = "progress"
    const val SUCCEEDED: String = "succeeded"
    const val FAILED: String = "failed"
    const val REJECTED: String = "rejected"
    const val CANCELLED: String = "cancelled"
}

/**
 * 一条照片事件（Swift 侧一一映射成自己的 struct/enum）。
 *
 * @property type      [PhotoEventTypes]
 * @property stage     progress 专用：`submitted` / `polling` / `downloading`
 * @property label     中文占位气泡文案（可直接显示）
 * @property mediaId   成功时为媒体 ID（`media/<uuid>.<ext>`）
 * @property messageId 成功时为插入的图片消息 id
 * @property reason    失败/拒绝的中文原因（可直接给角色文案用，不含技术细节）
 * @property retryable 失败是否值得再试（UI 决定是否显示「再试一次」）
 * @property kind      失败分类（`content` / `quota` / `unauthorized` / `network` …）
 * @property scene     成功/场景就绪时为场景描述（供重试/审计）
 * @property attempts  实际尝试次数（1 = 没重试）
 * @property source    场景来源（`model` / `heuristic` / `default`）
 */
class PhotoEventDto(
    val type: String,
    val stage: String,
    val label: String,
    val mediaId: String,
    val messageId: Long,
    val reason: String,
    val retryable: Boolean,
    val kind: String,
    val scene: String,
    val attempts: Int,
    val source: String,
    /** 事件所属会话（Swift 侧按当前打开的会话过滤，避免多会话串台）。 */
    val sessionId: String = "",
)

/**
 * 照片能力状态（设置页/诊断用）。
 *
 * @property ready 现在能不能发一张（开关 + 配置 + 配额全部通过）
 */
class PhotoStatusDto(
    val configured: Boolean,
    val enabled: Boolean,
    val ready: Boolean,
    val provider: String,
    val providerName: String,
    val model: String,
    val size: String,
    val reason: String,
    val dailyUsedSession: Int,
    val dailyLimitSession: Int,
    val dailyUsedGlobal: Int,
    val dailyLimitGlobal: Int,
    val hourlyUsed: Int,
    val hourlyLimit: Int,
    val cooldownRemainingSeconds: Int,
)

// ---------------------------------------------------------------------------
// 桥本体
// ---------------------------------------------------------------------------

/**
 * @param chatRepo 私聊消息/会话/角色（读最近 6 轮、插图片消息）
 * @param settingsRepo `photo_gen_*` / `imagegen_*` 设置 + Key 镜像
 * @param workScope 生成任务（Default）
 * @param mainScope 事件回调（Main；Swift 直接在闭包里刷 UI）
 */
@ObjCName(swiftName = "PhotoBridge")
class PhotoBridge internal constructor(
    private val chatRepo: ChatRepository,
    private val settingsRepo: SettingsRepository,
    private val workScope: CoroutineScope,
    private val mainScope: CoroutineScope,
    private val mediaStore: MediaStoreIos = MediaStoreIos(),
) {

    private val lock = Any()
    private val mediaRepository = MediaRepository(mediaStore)
    private val quota = PhotoQuota(SettingsPhotoQuotaStore(settingsRepo))
    private val providerResolver = ProviderConfigResolver(settingsRepo)
    private val sceneClient = RealProviderStreamingClient(providerResolver)
    private val codec = DefaultReplyCodec()

    private var activeJob: Job? = null
    private var activeListener: ((PhotoEventDto) -> Unit)? = null
    /// 常驻监听（Swift 侧订阅一次即可）：**聊天自动触发**的照片事件也走这里，
    /// 与 [activeListener]（仅覆盖 Swift 主动发起的那一次）互补。
    private var persistentListener: ((PhotoEventDto) -> Unit)? = null
    /// 当前生成任务所属会话（事件 DTO 回填 sessionId 用）。
    private var activeSessionId: String = ""

    // ---- 场景构建（模型独立请求 8s → 本地兜底） ----
    private val sceneBuilder = PhotoSceneBuilder(
        context = PhotoContextProvider { sessionId, limit -> recentTurns(sessionId, limit) },
        extractor = PhotoSceneExtractor { systemPrompt, userPrompt -> extractScene(systemPrompt, userPrompt) },
        blockedTerms = { privacyBlockedTerms() },
    )

    // ---- 编排服务（依赖注入；事件 → DTO → Swift） ----
    private val service = PhotoGenService(
        quota = quota,
        sceneBuilder = sceneBuilder,
        configProvider = { imageGenConfig() },
        mediaSink = PhotoMediaSink { bytes, ext, _ -> ingestGeneratedImage(bytes, ext) },
        messageSink = PhotoMessageSink { sessionId, operatorId, operatorName, mode, mediaId, scene ->
            appendPhotoMessage(sessionId, operatorId, operatorName, mode, mediaId, scene)
        },
        events = { event -> deliver(event) },
    )

    // ==================================================================
    // 对外：状态
    // ==================================================================

    /** 能力状态（无会话上下文；冷却按空会话键判，不用来显示「还要等几秒」）。 */
    fun photoStatus(): PhotoStatusDto = photoStatusForSession("")

    /** 能力状态（带会话：冷却/会话日余量按该会话算）。 */
    fun photoStatusForSession(sessionId: String): PhotoStatusDto {
        val decision: PhotoQuotaDecision = runCatching { quota.canGenerate(sessionId) }
            .getOrElse {
                PhotoQuotaDecision(false, PhotoQuotaReasons.DISABLED, "配额读取失败：${it.message}", 0L, 0, 0, 0)
            }
        val limits = runCatching { quota.limits() }.getOrNull()
        val config = runCatching { imageGenConfig() }.getOrNull()
        val imageGenStatus = runCatching { SettingsBridge(settingsRepo).imageGenStatus() }.getOrNull()
        val provider = config?.provider ?: imageGenStatus?.provider.orEmpty()
        val configured = config?.configured == true
        val enabled = limits?.enabled ?: false
        val reason = when {
            !enabled -> "照片生成未开启（photo_gen_enabled=false）"
            !configured -> imageGenStatus?.summary ?: "生图配置不完整"
            !decision.allowed -> decision.detail
            else -> "可以生成（${decision.detail}）"
        }
        return PhotoStatusDto(
            configured = configured,
            enabled = enabled,
            ready = enabled && configured && decision.allowed,
            provider = provider,
            providerName = imageGenStatus?.providerName.orEmpty(),
            model = config?.model ?: imageGenStatus?.model.orEmpty(),
            size = config?.effectiveSize ?: imageGenStatus?.size.orEmpty(),
            reason = reason,
            dailyUsedSession = decision.usedToday,
            dailyLimitSession = limits?.dailyPerSession ?: 0,
            dailyUsedGlobal = decision.usedTodayGlobal,
            dailyLimitGlobal = limits?.dailyGlobal ?: 0,
            hourlyUsed = decision.usedThisHour,
            hourlyLimit = limits?.hourlyGlobal ?: 0,
            cooldownRemainingSeconds = ((decision.retryAfterMillis + 999L) / 1_000L).toInt(),
        )
    }

    // ==================================================================
    // 对外：生成 / 取消 / 重试
    // ==================================================================

    /**
     * 生成一张角色照片（参考图由 Swift 侧准备好的 PNG 字节传入）。
     *
     * @param avatarPng 角色头像 PNG（**必须 ≥512px**；Swift 侧 [PhotoReferenceProvider] 放大到 768×768）
     * @param styleRefPng 内置风格图字节（768×1024；JPG/PNG 均可，网关按魔数识别）
     * @param onEvent 事件回调（Main 队列；`started → progress… → succeeded/failed/rejected/cancelled`）
     */
    /**
     * 注册/注销常驻事件监听（Swift 侧在聊天页出现时注册、消失时注销）。
     * - 覆盖聊天自动触发路径（`onReplyStored → service.generate`）产生的事件；
     * - 与单次 `generatePhoto(onEvent:)` 的 `activeListener` 并存：两条路径都会回调；
     * - 回主线程（与既有 onEvent 语义一致）；`null` 表示注销。
     */
    /** 照片生成总开关（settings 键 `photo_gen_enabled`）。设置页/诊断钩子共用。 */
    fun setEnabled(enabled: Boolean) {
        settingsRepo.putBoolean(PhotoQuotaKeys.ENABLED, enabled)
        photoLog("setEnabled=$enabled")
    }

    fun setEventListener(listener: ((PhotoEventDto) -> Unit)?) {
        platformSynchronized(lock) { persistentListener = listener }
    }

    fun generatePhoto(
        sessionId: String,
        operatorId: String,
        avatarPng: ByteArray,
        styleRefPng: ByteArray,
        onEvent: (PhotoEventDto) -> Unit,
    ): IosCancellable = startGeneration(sessionId, operatorId, avatarPng, styleRefPng, referencePaths = null, onEvent = onEvent)

    /**
     * 同上，但参考图以**文件路径**传入（Swift 侧写临时 PNG 即可，避免跨语言拷贝大 ByteArray）。
     *
     * 这是 Swift 侧推荐路径（`PhotoReferenceProvider` 输出到 NSTemporaryDirectory）。
     */
    fun generatePhotoWithReferenceFiles(
        sessionId: String,
        operatorId: String,
        avatarPngPath: String,
        styleRefPngPath: String,
        onEvent: (PhotoEventDto) -> Unit,
    ): IosCancellable = startGeneration(
        sessionId = sessionId,
        operatorId = operatorId,
        avatarPng = ByteArray(0),
        styleRefPng = ByteArray(0),
        referencePaths = avatarPngPath to styleRefPngPath,
        onEvent = onEvent,
    )

    /**
     * 重试一张失败的照片（同一场景由 `photo_scene_<messageId>` / 最近对话重新构建）。
     *
     * 与 [generatePhoto] 的唯一差别：**跳过同会话冷却**（日/小时/全局闸仍然生效），
     * 否则刚失败的一次就把 60s 冷却吃满，重试按钮永远点不动。
     */
    fun retryPhoto(
        sessionId: String,
        operatorId: String,
        avatarPng: ByteArray,
        styleRefPng: ByteArray,
        onEvent: (PhotoEventDto) -> Unit,
    ): IosCancellable = startGeneration(
        sessionId, operatorId, avatarPng, styleRefPng, referencePaths = null, onEvent = onEvent, bypassCooldown = true,
    )

    /** 重试（参考图走文件路径；Swift 推荐）。 */
    fun retryPhotoWithReferenceFiles(
        sessionId: String,
        operatorId: String,
        avatarPngPath: String,
        styleRefPngPath: String,
        onEvent: (PhotoEventDto) -> Unit,
    ): IosCancellable = startGeneration(
        sessionId = sessionId,
        operatorId = operatorId,
        avatarPng = ByteArray(0),
        styleRefPng = ByteArray(0),
        referencePaths = avatarPngPath to styleRefPngPath,
        onEvent = onEvent,
        bypassCooldown = true,
    )

    /** 取消当前生成（幂等）。服务会先上报 `cancelled` 事件再结束协程。 */
    fun cancelPhoto() {
        service.cancel()
        platformSynchronized(lock) { activeJob }?.cancel()
    }

    /** 是否有照片任务在飞（UI 占位/防重入用）。 */
    fun isGenerating(): Boolean = platformSynchronized(lock) { activeJob?.isActive == true }

    // ==================================================================
    // 对内：生成实现
    // ==================================================================

    private fun startGeneration(
        sessionId: String,
        operatorId: String,
        avatarPng: ByteArray,
        styleRefPng: ByteArray,
        referencePaths: Pair<String, String>?,
        onEvent: (PhotoEventDto) -> Unit,
        bypassCooldown: Boolean = false,
    ): IosCancellable {
        val cancellable = IosCancellable { cancelPhoto() }
        if (platformSynchronized(lock) { activeJob?.isActive == true }) {
            mainScope.launch {
                onEvent(
                    PhotoEventDto(
                        type = PhotoEventTypes.REJECTED,
                        stage = "",
                        label = "",
                        mediaId = "",
                        messageId = 0L,
                        reason = "上一张照片还在冲印中，请稍候",
                        retryable = true,
                        kind = "busy",
                        scene = "",
                        attempts = 0,
                        source = "",
                    ),
                )
            }
            return cancellable
        }
        platformSynchronized(lock) {
            activeListener = onEvent
            activeSessionId = sessionId
        }
        val job = workScope.launch {
            try {
                val avatar = referencePaths?.first?.let { FileIo.readBytes(it) } ?: avatarPng
                val style = referencePaths?.second?.let { FileIo.readBytes(it) } ?: styleRefPng
                val request = buildRequest(sessionId, operatorId, avatar, style)
                if (request == null) {
                    emitFailed("会话或角色不存在，无法生成照片", retryable = false, kind = "unknown")
                    return@launch
                }
                service.generate(request, bypassCooldown = bypassCooldown)
            } catch (cancellation: CancellationException) {
                // 服务已在取消路径上报 Cancelled；这里不重复上报。
            } catch (t: Throwable) {
                emitFailed("照片生成异常：${t.message ?: "未知错误"}", retryable = true, kind = "unknown")
            } finally {
                platformSynchronized(lock) {
                    activeListener = null
                    activeJob = null
                }
            }
        }
        platformSynchronized(lock) { activeJob = job }
        return cancellable
    }

    /**
     * 组装请求：会话（兼容把 operatorId 当 sessionId）→ 角色（人设锚点/头像）→ 参考图字节。
     */
    private suspend fun buildRequest(
        sessionId: String,
        operatorId: String,
        avatarPng: ByteArray,
        styleRefPng: ByteArray,
    ): PhotoGenRequest? {
        val session = resolveSession(sessionId) ?: return null
        val resolvedOperatorId = operatorId.ifBlank { session.operatorId }
        val operator = runCatching { chatRepo.getOperator(resolvedOperatorId) }.getOrNull()
        val persona = operator?.privatePrompt.orEmpty()
        return PhotoGenRequest(
            sessionId = session.id,
            operatorId = resolvedOperatorId.ifBlank { session.operatorId },
            operatorName = operator?.name ?: session.operatorName,
            mode = session.mode,
            personaAnchor = persona,
            seedText = operator?.activity.orEmpty(),
            avatarPng = avatarPng,
            styleRefPng = styleRefPng,
        )
    }

    private suspend fun resolveSession(sessionId: String) = runCatching {
        if (sessionId.isBlank()) null
        else chatRepo.sessions.getSession(sessionId)
            ?: chatRepo.sessions.getSessionByOperator(sessionId)
    }.getOrNull()

    // ==================================================================
    // 对内：事件 → DTO
    // ==================================================================

    private fun deliver(event: PhotoGenEvent) {
        val dto = when (event) {
            PhotoGenEvent.Started -> PhotoEventDto(
                PhotoEventTypes.STARTED, "", "正在冲印…", "", 0L, "", false, "", "", 0, "",
            )
            is PhotoGenEvent.SceneReady -> PhotoEventDto(
                PhotoEventTypes.SCENE, "", "", "", 0L, "", false, "", event.scene.combined, 0, event.scene.source,
            )
            is PhotoGenEvent.Progress -> PhotoEventDto(
                PhotoEventTypes.PROGRESS,
                stageOf(event.progress),
                event.progress.label,
                "", 0L, "", false, "", "", 0, "",
            )
            is PhotoGenEvent.Succeeded -> PhotoEventDto(
                PhotoEventTypes.SUCCEEDED, "", "冲印好了", event.mediaId, event.messageId, "", false, "",
                event.scene.combined, 0, event.scene.source,
            )
            is PhotoGenEvent.Failed -> PhotoEventDto(
                PhotoEventTypes.FAILED, "", "", "", 0L, event.reason, event.retryable,
                event.kind?.name ?: "unknown", "", event.attempts, "",
            )
            is PhotoGenEvent.Rejected -> PhotoEventDto(
                PhotoEventTypes.REJECTED, "", "", "", 0L, event.reason, false, event.kind, "", 0, "",
            )
            PhotoGenEvent.Cancelled -> PhotoEventDto(
                PhotoEventTypes.CANCELLED, "", "已取消", "", 0L, "照片生成已取消", true, "", "", 0, "",
            )
        }
        photoLog(
            "event=${dto.type} stage=${dto.stage} kind=${dto.kind} retryable=${dto.retryable} " +
                "messageId=${dto.messageId} mediaId=${dto.mediaId} reason=${dto.reason}",
        )
        val (persistent, active) = platformSynchronized(lock) {
            persistentListener to activeListener
        }
        if (persistent == null && active == null) return
        val withSession = PhotoEventDto(
            dto.type, dto.stage, dto.label, dto.mediaId, dto.messageId, dto.reason,
            dto.retryable, dto.kind, dto.scene, dto.attempts, dto.source,
            platformSynchronized(lock) { activeSessionId },
        )
        persistent?.let { mainScope.launch { it(withSession) } }
        active?.let { mainScope.launch { it(withSession) } }
    }

    private fun emitFailed(reason: String, retryable: Boolean, kind: String) {
        photoLog("event=${PhotoEventTypes.FAILED} kind=$kind retryable=$retryable reason=$reason")
        val listener = platformSynchronized(lock) { activeListener } ?: return
        val dto = PhotoEventDto(
            PhotoEventTypes.FAILED, "", "", "", 0L, reason, retryable, kind, "", 0, "",
        )
        mainScope.launch { runCatching { listener(dto) } }
    }

    private fun stageOf(progress: PhotoGenProgress): String = when (progress) {
        PhotoGenProgress.Submitted -> "submitted"
        is PhotoGenProgress.Polling -> "polling"
        PhotoGenProgress.Downloading -> "downloading"
    }

    // ==================================================================
    // 对内：配置 / 隐私 / 场景 / 参考图 / 落库
    // ==================================================================

    /** 生图配置（每次重新读 settings，设置保存后立即生效；Key 读镜像字段，Keychain 由 SettingsBridge 写入镜像）。 */
    private fun imageGenConfig(): ImageGenConfig? {
        val mode = settingsRepo.getString(SettingsBridge.IMAGE_GEN_MODE, SettingsBridge.IMAGE_GEN_MODE_CUSTOM)
        if (mode == SettingsBridge.IMAGE_GEN_MODE_OFF) return null
        val provider = settingsRepo.getString(
            SettingsBridge.IMAGE_GEN_PROVIDER,
            SettingsBridge.DEFAULT_IMAGE_GEN_PROVIDER,
        )
        val normalized = ImageGenProviders.normalize(provider)
        val baseUrl = settingsRepo.getString(SettingsBridge.IMAGE_GEN_BASE_URL, "").ifBlank {
            when (normalized) {
                ImageGenProviders.ALI_WANX_I2I ->
                    "https://dashscope.aliyuncs.com/api/v1/services/aigc/image2image/image-synthesis"
                ImageGenProviders.ALI_WANX ->
                    "https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis"
                ImageGenProviders.OPENAI -> "https://api.openai.com/v1"
                ImageGenProviders.SILICONFLOW -> "https://api.siliconflow.cn/v1"
                else -> ""
            }
        }
        val model = settingsRepo.getString(SettingsBridge.IMAGE_GEN_MODEL, "").ifBlank {
            when (normalized) {
                ImageGenProviders.ALI_WANX_I2I -> "wan2.5-i2i-preview"
                ImageGenProviders.ALI_WANX -> "wanx2.1-t2i-turbo"
                ImageGenProviders.OPENAI -> "gpt-image-1"
                ImageGenProviders.SILICONFLOW -> "Kwai-Kolors/Kolors"
                else -> ""
            }
        }
        val size = settingsRepo.getString(SettingsBridge.IMAGE_GEN_SIZE, SettingsBridge.DEFAULT_IMAGE_GEN_SIZE)
            .ifBlank { SettingsBridge.DEFAULT_IMAGE_GEN_SIZE }
        val apiKey = settingsRepo.getString(SettingsBridge.IMAGE_GEN_API_KEY, "")
        return ImageGenConfig(
            provider = provider,
            baseUrl = baseUrl,
            model = model,
            size = size,
            apiKey = apiKey,
        )
    }

    /** 隐私黑名单：用户昵称 / 签名（场景里出现即替换成「画面外的对话者」）。 */
    private fun privacyBlockedTerms(): List<String> = buildList {
        val name = settingsRepo.getString("user_name", "").trim()
        if (name.isNotEmpty()) add(name)
        val signature = settingsRepo.getString("user_signature", "").trim()
        if (signature.length in 2..20) add(signature)
    }

    /**
     * 场景抽取的模型调用（一次独立请求，8s 超时由 [PhotoSceneBuilder] 控制）。
     *
     * 走聊天 provider（`RealProviderStreamingClient`），但**不经过聊天回合**：
     * 独立 messages、独立 stage、不落库、不进上下文（计划书 §0 D4 / §4.5）。
     */
    private suspend fun extractScene(systemPrompt: String, userPrompt: String): String? = runCatching {
        sceneClient.complete(
            messages = listOf(
                AiMessage(role = "system", content = systemPrompt),
                AiMessage(role = "user", content = userPrompt),
            ),
            stage = "photo_scene",
        )
    }.getOrNull()

    /** 最近 N 条对话（时间正序；只要文本/ai_json，图片消息跳过）。 */
    private suspend fun recentTurns(sessionId: String, limit: Int): List<PhotoDialogueTurn> {
        val recent = chatRepo.messages.getRecentMessagesSync(sessionId, limit.toLong())
            .sortedBy { it.timestamp }
        return recent.mapNotNull { message ->
            val text = when (message.type) {
                "text" -> message.content
                "ai_json" -> runCatching {
                    visibleReplySegments(message.content, codec).joinToString("") { it.text }
                }.getOrDefault("")
                else -> ""
            }.trim()
            if (text.isBlank()) null else PhotoDialogueTurn(fromOperator = !message.isMe, text = text.take(300))
        }
    }

    /** 图片字节 → 媒体 ID（临时文件 → `MediaRepository.ingest(MediaSource.CAMERA, …)` → 删临时文件）。 */
    private suspend fun ingestGeneratedImage(bytes: ByteArray, ext: String): String? {
        if (bytes.isEmpty()) return null
        val dir = NSTemporaryDirectory().trimEnd('/') + "/photo_gen"
        if (!MediaDirectory.ensureDirectory(dir)) return null
        val suffix = ext.ifBlank { "png" }
        val path = "$dir/photo_${DateTimeClock.System.now().toEpochMilliseconds()}.$suffix"
        if (!FileIo.writeBytes(path, bytes)) return null
        return try {
            val mediaId = mediaRepository.ingest(MediaSource.CAMERA, path)
            if (mediaId.startsWith(MediaRepository.MEDIA_ID_PREFIX)) mediaId else null
        } finally {
            FileIo.delete(path)
        }
    }

    /**
     * 插一条 `type=image / isMe=false / senderId=operatorId` 消息（零 schema 变更，计划书 §4.4）。
     *
     * 场景描述旁挂到 `settings.photo_scene_<messageId>`（供重试/审计，不改表）。
     */
    private suspend fun appendPhotoMessage(
        sessionId: String,
        operatorId: String,
        operatorName: String,
        mode: String,
        mediaId: String,
        scene: String,
    ): Long {
        val id = chatRepo.getNextMessageId()
        chatRepo.sendMessage(
            sessionId,
            ChatMessage(
                id = id,
                sessionId = sessionId,
                senderId = operatorId,
                senderName = operatorName,
                // 必须用 ImageMessageContract 编码：聊天页只认该 JSON 的 imageUri，
                // 否则 type=image 的裸 mediaId 会被解析成「[图片]」且无 imageId → 气泡空白。
                content = ImageMessageContract.placeholder(mediaId, caption = ""),
                type = "image",
                mode = mode.ifBlank { "online" },
                timestamp = DateTimeClock.System.now().toEpochMilliseconds(),
                isMe = false,
            ),
        )
        runCatching { settingsRepo.putString("photo_scene_$id", scene) }
        notifyChatDataChanged(sessionId)
        return id
    }

    /** 通知已打开的聊天页刷新（复用既有 `.chatDataDidChangeExternally` 通道，不改 ChatView）。 */
    private fun notifyChatDataChanged(sessionId: String) {
        runCatching {
            // 不带 userInfo = 全局变更，已打开的聊天页/会话列表都会刷新（ChatViewModel 对该通知的语义）。
            NSNotificationCenterBridge.postChatDataChanged(null)
        }
    }

    // ==================================================================
    // 聊天接线（ReplyStored 增量钩子；仅线上私聊）
    // ==================================================================

    /**
     * 一轮回复落库后的照片后处理（由 `ChatEngineBridge` 在 `ReplyStored` 分支增量调用）。
     *
     * 纪律：
     * - `group_` 前缀（群聊）直接返回（决策 D3）；
     * - 模式不是 `online` 直接返回（决策 D2，闸门里还有一道，这里先短路省查询）；
     * - 闸门/开关/配额/配置任一不通过 → **零请求**（计划书 §8b.3 第 4 条）。
     */
    internal fun onReplyStored(sessionId: String, userMessageIds: Set<Long>) {
        if (sessionId.isBlank() || sessionId.startsWith("group_")) return
        workScope.launch {
            runCatching { handleReplyStored(sessionId, userMessageIds) }
                .onFailure { photoLog("chat-trigger failed: ${it.message}") }
        }
    }

    private suspend fun handleReplyStored(sessionId: String, userMessageIds: Set<Long>) {
        val session = resolveSession(sessionId) ?: return
        if (session.id.startsWith("group_")) return
        if (!session.mode.equals("online", ignoreCase = true)) {
            photoLog("chat-trigger skip mode=${session.mode}")
            return
        }
        val operator = runCatching { chatRepo.getOperator(session.operatorId) }.getOrNull()
        val operatorName = operator?.name ?: session.operatorName
        val text = userMessageText(session.id, userMessageIds) ?: return
        val gate = shouldRequestPhoto(text, operatorName, session.mode)
        photoLog(
            "chat-trigger session=${session.id} gate=${gate.requested} reason=${gate.reason} " +
                "keyword=${gate.matchedKeyword} addressee=${gate.addressee}",
        )
        if (!gate.requested) return

        val decision = quota.canGenerate(session.id)
        if (!decision.allowed) {
            photoLog("chat-trigger quota blocked: ${decision.reason} / ${decision.detail}")
            return
        }
        val config = imageGenConfig()
        if (config == null || !config.configured) {
            photoLog("chat-trigger skip: imagegen 未配置")
            return
        }
        if (platformSynchronized(lock) { activeJob?.isActive == true }) {
            photoLog("chat-trigger skip: 已有照片任务在飞")
            return
        }

        // 参考图：内置头像（放大到 768×768）+ 内置风格图（768×1024，按触发文本关键词选）。
        val avatar = PhotoReferenceLoader.avatarPngBytes(operator?.avatarUri ?: session.avatarUri)
        if (avatar == null) {
            photoLog("chat-trigger skip: 找不到角色头像（avatarUri=${operator?.avatarUri ?: session.avatarUri}）")
            return
        }
        val styleName = PhotoPromptTemplates.styleRefNameFor(text)
        val style = PhotoReferenceLoader.styleRefBytes(styleName)
        if (style == null) {
            photoLog("chat-trigger skip: 找不到内置风格图（$styleName）")
            return
        }
        photoLog(
            "chat-trigger start session=${session.id} operator=$operatorName avatar=${avatar.size}B style=${styleName}/${style.size}B",
        )
        val request = PhotoGenRequest(
            sessionId = session.id,
            operatorId = session.operatorId,
            operatorName = operatorName,
            mode = session.mode,
            personaAnchor = operator?.privatePrompt.orEmpty(),
            seedText = text,
            avatarPng = avatar,
            styleRefPng = style,
        )
        // 聊天自动触发：事件走 [persistentListener]（Swift 在聊天页注册），UI 据此显示「冲印中/失败」。
        platformSynchronized(lock) { activeSessionId = session.id }
        service.generate(request, bypassCooldown = false)
    }

    /** 本轮用户消息文本（优先 ReplyStored 给的 batchIds；缺失时回退最近一条用户消息）。 */
    private suspend fun userMessageText(sessionId: String, ids: Set<Long>): String? {
        for (id in ids.sortedDescending()) {
            val message = runCatching { chatRepo.getMessageById(id) }.getOrNull() ?: continue
            if (!message.isMe) continue
            val text = when (message.type) {
                "text" -> message.content
                "ai_json" -> ""
                else -> ""
            }.trim()
            if (text.isNotEmpty()) return text
        }
        val recent = chatRepo.messages.getRecentMessagesSync(sessionId, 8)
        return recent.sortedBy { it.timestamp }
            .lastOrNull { it.isMe && it.type == "text" && it.content.isNotBlank() }
            ?.content
    }

    // ==================================================================
    // 自检（`--photo-selftest`，仅启动参数；对用户路径零影响）
    // ==================================================================

    /**
     * 端到端自检：闸门正负 → 配额三档 → demo gateway → 落库 → DB 可查 → 事件序列 → 失败分支。
     *
     * 由 `IosAppGraph.maybeRunPhotoSelfTest()` 在检测到 `--photo-selftest` 时触发；
     * 报告写 `Application Support/photo-selftest.log`，控制台按 `[PhotoSelfTest]` 可 grep。
     */
    fun debugRunSelfTest(onDone: (String) -> Unit) {
        workScope.launch {
            val report = try {
                runSelfTest()
            } catch (t: Throwable) {
                "FAIL fatal: ${t.message ?: "未知错误"}"
            }
            PhotoSelfTestLog.flushToDisk(report)
            mainScope.launch { onDone(report) }
        }
    }

    private suspend fun runSelfTest(): String {
        val lines = mutableListOf<String>()
        var pass = 0
        var fail = 0
        fun check(name: String, ok: Boolean, detail: String = "") {
            if (ok) pass++ else fail++
            lines += "${if (ok) "PASS" else "FAIL"} | $name | $detail"
        }

        PhotoSelfTestLog.add("start photo selftest, template VERSION=${PhotoPromptTemplates.VERSION}")
        lines += "# photo-selftest @ ${DateTimeClock.System.now()}"
        lines += "# template VERSION=${PhotoPromptTemplates.VERSION}"

        // ---- 1) 闸门正负 ----
        val gatePos = shouldRequestPhoto("在干嘛呀？你能发张照片看看吗", "希希芙", "online")
        check(
            "gate.online-photo",
            gatePos.requested && gatePos.addressee == "you" && gatePos.matchedKeyword == "照片",
            "keyword=${gatePos.matchedKeyword} addressee=${gatePos.addressee}",
        )
        val gateOffline = shouldRequestPhoto("发张照片看看", "希希芙", "offline")
        check("gate.offline-rejected", !gateOffline.requested && gateOffline.reason == "mode_not_online", gateOffline.reason)
        val gateThirdParty = shouldRequestPhoto("发张照片给他看看", "希希芙", "online")
        check("gate.third-party-rejected", !gateThirdParty.requested, gateThirdParty.reason)
        val gateExisting = shouldRequestPhoto("照片里那个人是谁", "希希芙", "online")
        check("gate.existing-photo-rejected", !gateExisting.requested, gateExisting.reason)
        val gateName = shouldRequestPhoto("希希芙今天长什么样", "希希芙", "online")
        check("gate.operator-name", gateName.requested, gateName.detail)

        // ---- 2) 配额三档（内存 store + 假时钟） ----
        val quotaStore = SelfTestQuotaStore().apply { putBoolean(PhotoQuotaKeys.ENABLED, true) }
        val selfClock = SelfTestClock(Instant.parse("2026-11-29T04:00:00Z"))
        val selfQuota = PhotoQuota(quotaStore, selfClock, TimeZone.UTC)
        check("quota.enabled", selfQuota.canGenerate("selftest").allowed, "首次应允许")
        selfQuota.recordGeneration("selftest")
        val cooldown = selfQuota.canGenerate("selftest")
        check("quota.cooldown", !cooldown.allowed && cooldown.reason == PhotoQuotaReasons.COOLDOWN, cooldown.detail)
        selfClock.advanceSeconds(61)
        check("quota.cooldown-elapsed", selfQuota.canGenerate("selftest").allowed, "61s 后应允许")
        repeat(5) {
            selfQuota.recordGeneration("selftest")
            selfClock.advanceSeconds(61)
        }
        val daily = selfQuota.canGenerate("selftest")
        check("quota.daily", !daily.allowed && daily.reason == PhotoQuotaReasons.DAILY_LIMIT, daily.detail)
        selfClock.advanceSeconds(24 * 3600)
        check("quota.daily-reset", selfQuota.canGenerate("selftest").allowed, "跨日应归零")
        // 全局小时闸（默认 10 张/小时）：用独立 store 在同一小时内记满 10 张，第 11 张应被拒。
        val hourlyStore = SelfTestQuotaStore().apply { putBoolean(PhotoQuotaKeys.ENABLED, true) }
        val hourlyQuota = PhotoQuota(hourlyStore, selfClock, TimeZone.UTC)
        repeat(10) { index -> hourlyQuota.recordGeneration("hourly-$index") }
        val hourly = hourlyQuota.canGenerate("hourly-fresh")
        check(
            "quota.hourly",
            !hourly.allowed && hourly.reason == PhotoQuotaReasons.HOURLY_LIMIT,
            "reason=${hourly.reason} detail=${hourly.detail}",
        )

        // ---- 3) 端到端：demo gateway → 落库 → DB 可查 → 事件序列 ----
        val session = ensureSelfTestSession() ?: run {
            PhotoSelfTestLog.add("cannot prepare session")
            return (lines + "FAIL | e2e.session | 无法准备会话").joinToString("\n") + "\n# pass=$pass fail=${fail + 1}"
        }
        val operator = runCatching { chatRepo.getOperator(session.operatorId) }.getOrNull()
        val operatorName = operator?.name ?: session.operatorName

        // ---- 参考图准备（Bundle 头像放大到 768×768 + 内置风格图）----
        val avatarUri = operator?.avatarUri ?: session.avatarUri
        val avatarBytes = PhotoReferenceLoader.avatarPngBytes(avatarUri)
        val avatarPixels = avatarBytes?.let { pngPixelSize(it) }
        check(
            "refs.avatar-loaded",
            avatarBytes != null && avatarBytes.isNotEmpty(),
            "avatarUri=$avatarUri bytes=${avatarBytes?.size} png=$avatarPixels",
        )
        check(
            "refs.avatar-512px",
            avatarPixels != null && avatarPixels.first >= 512 && avatarPixels.second >= 512,
            "pngSize=$avatarPixels（必须 ≥512 否则服务端拒绝）",
        )
        val styleBytes = PhotoReferenceLoader.styleRefBytes(PhotoPromptTemplates.StyleRefs.STREET)
        val stylePixels = styleBytes?.let { jpegOrPngPixels(it) }
        check(
            "refs.style-loaded",
            styleBytes != null && styleBytes.isNotEmpty() && (stylePixels == null || stylePixels.first >= 512),
            "bytes=${styleBytes?.size} size=$stylePixels",
        )

        val png = DemoPhotoImages.PNG_1PX
        val e2eQuotaStore = SelfTestQuotaStore().apply { putBoolean(PhotoQuotaKeys.ENABLED, true) }
        val e2eQuota = PhotoQuota(e2eQuotaStore, DateTimeClock.System, TimeZone.currentSystemDefault())
        val e2eEvents = mutableListOf<PhotoGenEvent>()

        fun serviceWith(
            gateway: ReferenceImageGenGateway,
            sceneText: String = "拉面店吧台前，正挑起一筷子拉面\n暖黄吊灯",
            events: MutableList<PhotoGenEvent> = e2eEvents,
        ): PhotoGenService = PhotoGenService(
            quota = e2eQuota,
            sceneBuilder = PhotoSceneBuilder(
                context = PhotoContextProvider { _, _ ->
                    listOf(
                        PhotoDialogueTurn(fromOperator = false, text = "今晚拉面店等你，发张照片看看"),
                        PhotoDialogueTurn(fromOperator = true, text = "好，这就拍"),
                    )
                },
                extractor = PhotoSceneExtractor { _, _ -> sceneText },
            ),
            configProvider = {
                ImageGenConfig(
                    provider = ImageGenProviders.ALI_WANX_I2I,
                    baseUrl = "",
                    model = "wan2.5-i2i-preview",
                    apiKey = "sk-selftest",
                )
            },
            gatewayFactory = { gateway },
            mediaSink = PhotoMediaSink { bytes, ext, _ -> ingestGeneratedImage(bytes, ext) },
            messageSink = PhotoMessageSink { sid, oid, oname, mode, mediaId, scene ->
                appendPhotoMessage(sid, oid, oname, mode, mediaId, scene)
            },
            events = { event -> events.add(event) },
            sleep = { },
        )

        val e2eService = serviceWith(DemoPhotoGateway(ImageGenResult.Success(png, "image/png")))
        val request = PhotoGenRequest(
            sessionId = session.id,
            operatorId = session.operatorId,
            operatorName = operatorName,
            mode = session.mode.ifBlank { "online" },
            personaAnchor = operator?.privatePrompt.orEmpty(),
            seedText = "发张照片看看",
            avatarPng = png,
            styleRefPng = png,
        )
        val before = chatRepo.messages.getMessagesSync(session.id).count { it.type == "image" }
        val terminal = e2eService.generate(request)
        val after = chatRepo.messages.getMessagesSync(session.id).count { it.type == "image" }
        val succeeded = terminal as? PhotoGenEvent.Succeeded
        check("e2e.succeeded", succeeded != null, terminal.toString())
        if (succeeded != null) {
            val row = runCatching { chatRepo.getMessageById(succeeded.messageId) }.getOrNull()
            check("db.row-exists", row != null, "messageId=${succeeded.messageId}")
            check("db.type-image", row?.type == "image", "type=${row?.type}")
            check("db.isMe-false", row?.isMe == false, "isMe=${row?.isMe}")
            check("db.sender-operator", row?.senderId == session.operatorId, "senderId=${row?.senderId}")
            // 0.4.0 起照片消息用 ImageMessageContract 编码（聊天页只认该 JSON 的 imageUri），
            // 因此断言改为「解析出的 imageUri == mediaId」，兼容历史裸 mediaId 行。
            val encodedImageUri = row?.content?.let { ImageMessageContract.parse(it)?.imageUri }
                ?: row?.content.orEmpty().takeIf { it.startsWith("media/") }
            check(
                "db.content-mediaId",
                encodedImageUri == succeeded.mediaId,
                "content=${row?.content} parsed=$encodedImageUri",
            )
            check("db.image-count+1", after == before + 1, "before=$before after=$after")
            check("media.resolvable", mediaRepository.resolve(succeeded.mediaId) != null, succeeded.mediaId)
            check("scene.stored", settingsRepo.getString("photo_scene_${succeeded.messageId}", "").isNotBlank(), "photo_scene_*")
        }
        val kindSeq = e2eEvents.map { event ->
            when (event) {
                PhotoGenEvent.Started -> "started"
                is PhotoGenEvent.SceneReady -> "scene"
                is PhotoGenEvent.Progress -> "progress"
                is PhotoGenEvent.Succeeded -> "succeeded"
                is PhotoGenEvent.Failed -> "failed"
                is PhotoGenEvent.Rejected -> "rejected"
                PhotoGenEvent.Cancelled -> "cancelled"
            }
        }
        check(
            "e2e.event-sequence",
            kindSeq == listOf("started", "scene", "progress", "progress", "progress", "succeeded"),
            kindSeq.joinToString(","),
        )

        // ---- 4) 内容拒绝不重试 ----
        val rejectEvents = mutableListOf<PhotoGenEvent>()
        val rejectGateway = DemoPhotoGateway(ImageGenResult.Failure(ImageGenErrors.contentRejected()))
        val rejectCooldownStore = SelfTestQuotaStore().apply { putBoolean(PhotoQuotaKeys.ENABLED, true) }
        val rejectService = PhotoGenService(
            quota = PhotoQuota(rejectCooldownStore, DateTimeClock.System, TimeZone.currentSystemDefault()),
            sceneBuilder = PhotoSceneBuilder(PhotoContextProvider { _, _ -> emptyList() }),
            configProvider = {
                ImageGenConfig(ImageGenProviders.ALI_WANX_I2I, "", "wan2.5-i2i-preview", "768x1024", "sk-selftest")
            },
            gatewayFactory = { rejectGateway },
            mediaSink = PhotoMediaSink { _, _, _ -> "unused" },
            messageSink = PhotoMessageSink { _, _, _, _, _, _ -> 1L },
            events = { rejectEvents.add(it) },
            sleep = { },
        )
        val rejectTerminal = rejectService.generate(request)
        check(
            "failure.content-rejected",
            rejectTerminal is PhotoGenEvent.Rejected &&
                (rejectTerminal as PhotoGenEvent.Rejected).kind == PhotoRejectKinds.CONTENT &&
                rejectGateway.attempts == 1,
            "attempts=${rejectGateway.attempts}",
        )

        // ---- 5) 瞬时失败重试 1 次 ----
        val retryStore = SelfTestQuotaStore().apply { putBoolean(PhotoQuotaKeys.ENABLED, true) }
        val retryGateway = DemoPhotoGateway(
            ImageGenResult.Failure(ImageGenErrors.network()),
            ImageGenResult.Success(png, "image/png"),
        )
        val retryEvents = mutableListOf<PhotoGenEvent>()
        val retryService = PhotoGenService(
            quota = PhotoQuota(retryStore, DateTimeClock.System, TimeZone.currentSystemDefault()),
            sceneBuilder = PhotoSceneBuilder(PhotoContextProvider { _, _ -> emptyList() }),
            configProvider = {
                ImageGenConfig(ImageGenProviders.ALI_WANX_I2I, "", "wan2.5-i2i-preview", "768x1024", "sk-selftest")
            },
            gatewayFactory = { retryGateway },
            mediaSink = PhotoMediaSink { bytes, ext, _ -> ingestGeneratedImage(bytes, ext) },
            messageSink = PhotoMessageSink { sid, oid, oname, mode, mediaId, scene ->
                appendPhotoMessage(sid, oid, oname, mode, mediaId, scene)
            },
            events = { retryEvents.add(it) },
            sleep = { },
        )
        val retryTerminal = retryService.generate(request)
        check(
            "failure.transient-retried",
            retryTerminal is PhotoGenEvent.Succeeded && retryGateway.attempts == 2,
            "attempts=${retryGateway.attempts}",
        )

        // ---- 6) 隐私：昵称不得进场景 ----
        val privacyName = settingsRepo.getString("user_name", "").trim().ifBlank { "测试昵称甲" }
        val privacyBuilder = PhotoSceneBuilder(
            context = PhotoContextProvider { _, _ ->
                listOf(PhotoDialogueTurn(fromOperator = false, text = "$privacyName 说今晚拉面店见"))
            },
            extractor = PhotoSceneExtractor { _, _ -> "$privacyName 在拉面店吧台前\n暖黄吊灯" },
            blockedTerms = { listOf(privacyName) },
        )
        val privacyScene = privacyBuilder.build(session.id, operatorName)
        check(
            "privacy.nickname-scrubbed",
            !privacyScene.combined.contains(privacyName),
            "scene=${privacyScene.combined}",
        )

        val summary = "# pass=$pass fail=$fail"
        PhotoSelfTestLog.add(summary)
        return (lines + summary).joinToString("\n")
    }

    /** 自检会话：确保有 62 位种子角色 + 一个私聊会话（幂等）。 */
    private suspend fun ensureSelfTestSession() = runCatching {
        chatRepo.operators.ensurePresetOperators()
        val existing = chatRepo.sessions.getAllSessionsSync().firstOrNull {
            !it.id.startsWith("group_") && it.mode.equals("online", ignoreCase = true)
        }
        if (existing != null) return@runCatching existing
        val operator = chatRepo.getAllOperatorsSync().firstOrNull() ?: return@runCatching null
        chatRepo.getOrCreateSession(operator.id, operator.name, operator.avatarUri)
    }.getOrNull()
}

// ---------------------------------------------------------------------------
// 参考图准备（iosMain；Swift 侧 PhotoReferenceProvider 走同一口径）
// ---------------------------------------------------------------------------

/**
 * 内置参考图准备（聊天触发自动路径用；Swift 显式调用走 `PhotoReferenceProvider.swift`）。
 *
 * - 头像：`Resources/AvatarsKnock/knock_NNN.png`（250×250）→ **UIKit 放大到 768×768 PNG**（≥512 硬要求）；
 * - 风格图：`Resources/PhotoStyleRefs/style_selfie_*.jpg`（768×1024）→ **原样字节**（不再缩放）。
 */
internal object PhotoReferenceLoader {

    /** 头像放大目标边长（lead 口径 768×768；两者都必须 ≥512 才不会被服务端拒绝）。 */
    const val AVATAR_SIDE: Int = 768

    fun avatarPngBytes(avatarUri: String, side: Int = AVATAR_SIDE): ByteArray? {
        val assetName = avatarAssetName(avatarUri) ?: return null
        val path = bundledPath(assetName, "png", "AvatarsKnock") ?: return null
        val data = NSData.dataWithContentsOfFile(path) ?: return null
        val bytes = data.toByteArray()
        // Bundle 内头像固定 250×250（<512 会被服务端拒绝），一律放大到 side×side 再送。
        return upscalePng(bytes, side) ?: bytes
    }

    fun styleRefBytes(name: String): ByteArray? {
        val path = bundledPath(name, "jpg", "PhotoStyleRefs")
            ?: bundledPath(name, "jpeg", "PhotoStyleRefs")
            ?: bundledPath(name, "png", "PhotoStyleRefs")
            ?: return null
        return NSData.dataWithContentsOfFile(path)?.toByteArray()
    }

    /** `knock:008` / `knock_008` / `8` → `knock_008`；无法识别返回 null。 */
    fun avatarAssetName(avatarUri: String): String? {
        val raw = avatarUri.trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith("knock:")) return "knock_" + raw.removePrefix("knock:").trim().padStart(3, '0')
        if (raw.startsWith("knock_")) return raw
        val digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return null
        return "knock_" + digits.padStart(3, '0')
    }

    private fun bundledPath(fileName: String, extension: String, subdirectory: String): String? {
        val bundle = NSBundle.mainBundle
        return bundle.pathForResource(fileName, ofType = extension, inDirectory = subdirectory)
            ?: bundle.pathForResource("$subdirectory/$fileName", ofType = extension)
            ?: bundle.pathForResource(fileName, ofType = extension)
    }

    /** 等比放大到 `side×side` 并编码 PNG（CoreGraphics；不做高质量插值，仅满足尺寸下限）。 */
    private fun upscalePng(bytes: ByteArray, side: Int): ByteArray? {
        val data = bytes.toNSData() ?: return null
        val image = UIImage.imageWithData(data) ?: return null
        val size = CGSizeMake(side.toDouble(), side.toDouble())
        UIGraphicsBeginImageContextWithOptions(size, true, 1.0)
        image.drawInRect(CGRectMake(0.0, 0.0, side.toDouble(), side.toDouble()))
        val scaled = UIGraphicsGetImageFromCurrentImageContext()
        UIGraphicsEndImageContext()
        if (scaled == null) return null
        return UIImagePNGRepresentation(scaled)?.toByteArray()
    }

}

// ---------------------------------------------------------------------------
// 聊天页刷新通知（复用既有 `.chatDataDidChangeExternally` 通道）
// ---------------------------------------------------------------------------

/** `rhodeslink.chat.dataChangedExternally`（与 ChatViewModel.swift 的 Notification.Name 同名）。 */
internal object NSNotificationCenterBridge {
    fun postChatDataChanged(userInfo: Map<Any?, Any?>?) {
        val center = platform.Foundation.NSNotificationCenter.defaultCenter
        center.postNotificationName(
            aName = "rhodeslink.chat.dataChangedExternally",
            `object` = null,
            userInfo = userInfo,
        )
    }
}

// ---------------------------------------------------------------------------
// 自检日志
// ---------------------------------------------------------------------------

/** `--photo-selftest` 日志（NSLog 前缀 `[PhotoSelfTest]`，控制台可 grep；同时落盘）。 */
object PhotoSelfTestLog {
    private val lock = Any()
    private val lines = mutableListOf<String>()

    fun add(line: String) {
        NSLog("[PhotoSelfTest] " + line)
        platformSynchronized(lock) { lines += line }
    }

    fun snapshot(): List<String> = platformSynchronized(lock) { lines.toList() }

    /** 写 `Application Support/photo-selftest.log`（模拟器可用 simctl get_app_container 取出）。 */
    fun flushToDisk(summary: String) {
        val header = buildString {
            appendLine("# 敲敲 0.4.0 角色照片生成自检（--photo-selftest）")
            appendLine("# template VERSION=${PhotoPromptTemplates.VERSION}")
            appendLine("# ————————————————————")
        }
        val text = header + snapshot().joinToString("\n") + "\n\n## summary\n" + summary
        val dir = MediaDirectory.applicationSupportDirectory()
        val path = "$dir/photo-selftest.log"
        FileIo.writeBytes(path, text.encodeToByteArray())
        NSLog("[PhotoSelfTest] report written to " + path)
    }
}

// ---------------------------------------------------------------------------
// 自检替身（不出现在用户路径）
// ---------------------------------------------------------------------------

internal class SelfTestQuotaStore : PhotoQuotaStore {
    private val values = mutableMapOf<String, Any>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> value(key: String, default: T): T = values[key] as? T ?: default

    override fun getString(key: String, default: String): String = value(key, default)
    override fun putString(key: String, value: String) { values[key] = value }
    override fun getInt(key: String, default: Int): Int = value(key, default)
    override fun putInt(key: String, value: Int) { values[key] = value }
    override fun getLong(key: String, default: Long): Long = value(key, default)
    override fun putLong(key: String, value: Long) { values[key] = value }
    override fun getBoolean(key: String, default: Boolean): Boolean = value(key, default)
    override fun putBoolean(key: String, value: Boolean) { values[key] = value }
}

internal class SelfTestClock(var instant: Instant) : kotlinx.datetime.Clock {
    override fun now(): Instant = instant
    fun advanceSeconds(seconds: Long) {
        instant = Instant.fromEpochMilliseconds(instant.toEpochMilliseconds() + seconds * 1_000L)
    }
}

/** 确定性 demo gateway（固定返回给定结果；离线自检用，不联网）。 */
internal class DemoPhotoGateway(vararg results: ImageGenResult) : ReferenceImageGenGateway {
    private val queue = ArrayDeque(results.toList())
    var attempts: Int = 0

    override suspend fun generateWithReferences(
        config: ImageGenConfig,
        prompt: String,
        negativeHint: String,
        referenceImages: List<ByteArray>,
        onProgress: (PhotoGenProgress) -> Unit,
    ): ImageGenResult {
        attempts++
        onProgress(PhotoGenProgress.Submitted)
        onProgress(PhotoGenProgress.Polling(attempts))
        onProgress(PhotoGenProgress.Downloading)
        return queue.removeFirstOrNull() ?: ImageGenResult.Failure(ImageGenErrors.unknown("demo 队列为空"))
    }

    override fun cancel() {}
}

/** demo 图：1×1 PNG（校验只看魔数，足够走完整链路）。 */
internal object DemoPhotoImages {
    val PNG_1PX: ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x44, 0x41, 0x54,
        0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00, 0x05, 0x00, 0x01,
        0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
        0x42, 0x60, 0x82.toByte(),
    )
}

/** PNG 宽高（IHDR 第 16..23 字节，大端）；非 PNG 返回 null。 */
private fun pngPixelSize(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 24) return null
    if (bytes[0] != 0x89.toByte() || bytes[1] != 0x50.toByte() || bytes[2] != 0x4E.toByte() || bytes[3] != 0x47.toByte()) {
        return null
    }
    fun be(offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    return be(16) to be(20)
}

/** 风格图是 JPG 时无法字节级取宽高：只对 PNG 尝试，JPG 返回 null（由调用方只校验字节非空）。 */
private fun jpegOrPngPixels(bytes: ByteArray): Pair<Int, Int>? = pngPixelSize(bytes)

private fun photoLog(message: String) {
    NSLog("[PhotoSelfTest] " + message)
}