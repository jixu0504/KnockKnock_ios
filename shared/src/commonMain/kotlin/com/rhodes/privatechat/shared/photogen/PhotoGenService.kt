package com.rhodes.privatechat.shared.photogen

import com.rhodes.privatechat.shared.photogen.gateways.ImageGenGatewayFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/**
 * 角色照片生成 · 编排服务（0.4.0 P2-3，计划书 §2.1 / §4.4 / §4.7）。
 *
 * 一次完整编排（顺序固定）：
 * ```
 * 配额/冷却/开关  ──(拒)──► Rejected(QUOTA)
 *      │(允)
 *      ▼
 * Started ──► 场景构建（模型 8s / 本地兜底）──► SceneReady
 *      ▼
 * 装配 [头像768, 风格图] + prompt ──► quota.recordGeneration（提交即计费）
 *      ▼
 * gateway.generateWithReferences ──► Progress(Submitted/Polling/Downloading)
 *      │失败
 *      ├─ ContentRejected ──► Rejected(CONTENT)（**不重试**）
 *      ├─ retryable 且还有重试额度 ──► 退避 1s / 3s 再试（共 2 次尝试）
 *      └─ 否则 ──► Failed(reason, retryable)
 *      │成功
 *      ▼
 * ImageValidator（二次校验）──► PhotoMediaSink.ingest（MediaRepository.ingest）──► PhotoMessageSink（插 type=image, isMe=false）
 *      ▼
 * Succeeded(mediaId, messageId, scene)
 * ```
 *
 * 纪律：
 * - **不改聊天链路**：本类只在 `ReplyStored` 之后被桥层调用，不参与聊天回合、不写 `reply_turns`；
 * - **零 schema 变更**：图片走既有 `MediaRepository.ingest`，消息沿用 `chat_messages`（type=image、isMe=false）；
 * - **失败不留垃圾**：图片未通过 [ImageValidator] 就不落盘；落盘失败不插消息；
 * - **取消**：[cancel] 会取消当前网关任务并抛出 `CancellationException`，本类把它映射成 [PhotoGenEvent.Cancelled]。
 */
object PhotoRejectKinds {
    /** 配额/开关/冷却拦截（没花一分钱、没发一次请求）。 */
    const val QUOTA: String = "quota"

    /** 服务商内容安全拒绝（不重试、不提示技术原因）。 */
    const val CONTENT: String = "content"

    /** 生图配置缺失（未配置 Key/端点/模型）。 */
    const val NOT_CONFIGURED: String = "not_configured"

    /** 供应商不支持参考图（配置成了 t2i 供应商）。 */
    const val PROVIDER_UNSUPPORTED: String = "provider_unsupported"

    /** 参考图不合法（缺失/尺寸不足，网关预检拦截）。 */
    const val REFERENCES_INVALID: String = "references_invalid"
}

/** 照片生成事件（桥层按 Swift 窄门面逐条映射成 DTO）。 */
sealed class PhotoGenEvent {
    /** 配额通过、任务开始（UI 立刻出现「冲印中」占位）。 */
    data object Started : PhotoGenEvent()

    /** 供应商进度（Submitted / Polling(n) / Downloading）。 */
    class Progress(val progress: PhotoGenProgress) : PhotoGenEvent() {
        override fun toString(): String = "Progress(${progress.label})"
    }

    /** 场景已就绪（诊断/审计用；不改变 UI 状态）。 */
    class SceneReady(val scene: PhotoScene) : PhotoGenEvent()

    /** 成功：图片已落盘 + 消息已入库。 */
    class Succeeded(val mediaId: String, val messageId: Long, val scene: PhotoScene) : PhotoGenEvent()

    /** 失败（已重试用尽或不可重试）。 */
    class Failed(
        val reason: String,
        val retryable: Boolean,
        val kind: ImageGenErrorKind?,
        val attempts: Int,
    ) : PhotoGenEvent()

    /** 被策略拒绝：配额 / 内容安全 / 配置 / 参考图。不重试。 */
    class Rejected(val kind: String, val reason: String) : PhotoGenEvent()

    /** 用户取消。 */
    data object Cancelled : PhotoGenEvent()
}

/**
 * 一次生图请求（桥层从会话/角色/设置 + Swift 传来的参考图字节组装）。
 *
 * @param avatarPng   角色头像 PNG（已放大到 ≥512px，生产 768×768）
 * @param styleRefPng 内置风格图（768×1024；JPG/PNG 均可，网关按魔数识别）
 * @param personaAnchor 人设锚点短摘录（≤200 字，补足参考图看不到的服装/气质）
 * @param seedText    本轮触发文本（场景兜底时作为关键词来源）
 */
class PhotoGenRequest(
    val sessionId: String,
    val operatorId: String,
    val operatorName: String,
    val mode: String,
    val personaAnchor: String,
    val seedText: String,
    val avatarPng: ByteArray,
    val styleRefPng: ByteArray,
    /** 默认空串：负面词已内嵌在 [PhotoPromptTemplates.I2I_BASE] 末尾，避免拼两遍。 */
    val negativeHint: String = "",
)

/** 图片字节 → 媒体 ID（生产 = 落盘后走 `MediaRepository.ingest(MediaSource.CAMERA, ...)`）。 */
fun interface PhotoMediaSink {
    /** @return 媒体 ID（`media/<uuid>.<ext>`）；落盘失败返回 null */
    suspend fun ingest(bytes: ByteArray, ext: String, mime: String): String?
}

/** 图片消息入库（生产 = `chat_messages` 插 `type=image, isMe=false, senderId=operatorId`）。 */
fun interface PhotoMessageSink {
    /** @return 消息 id */
    suspend fun appendPhotoMessage(
        sessionId: String,
        operatorId: String,
        operatorName: String,
        mode: String,
        mediaId: String,
        scene: String,
    ): Long
}

/**
 * 编排服务（依赖全部由调用方注入，便于 commonTest 用假网关/假落库跑全链路）。
 *
 * @param quota 冷却/日/小时配额（生产 = `PhotoQuota(SettingsPhotoQuotaStore(settingsRepo))`）
 * @param sceneBuilder 场景构建（模型抽取 + 本地兜底）
 * @param configProvider 每次生成前重新读生图配置（设置保存后立即生效）；未配置返回 null
 * @param gatewayFactory 供应商网关工厂（默认 `ImageGenGatewayFactory.createReference`）
 * @param mediaSink 图片落盘
 * @param messageSink 图片消息入库
 * @param events 事件出口（桥层切主线程后回调 Swift）
 * @param retryBackoffMillis 重试退避（默认 1s → 3s，即「首次 + 1 次重试」）
 * @param totalTimeoutMillis 单张照片总预算（默认 90s）
 */
class PhotoGenService(
    private val quota: PhotoQuota,
    private val sceneBuilder: PhotoSceneBuilder,
    private val configProvider: () -> ImageGenConfig?,
    private val gatewayFactory: (ImageGenConfig) -> ReferenceImageGenGateway = { config ->
        ImageGenGatewayFactory.createReference(config)
    },
    private val mediaSink: PhotoMediaSink,
    private val messageSink: PhotoMessageSink,
    private val events: (PhotoGenEvent) -> Unit = {},
    private val retryBackoffMillis: List<Long> = listOf(1_000L, 3_000L),
    /** 自动重试次数（默认 1 次 → 最多 2 次尝试；`ContentRejected` / 不可重试错误不在此列）。 */
    private val maxRetries: Int = 1,
    private val totalTimeoutMillis: Long = 90_000L,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {

    private var activeGateway: ReferenceImageGenGateway? = null
    private var cancelRequested: Boolean = false

    /**
     * 生成一张照片（挂起点；UI 取消时抛 `CancellationException`，同时上报 [PhotoGenEvent.Cancelled]）。
     *
     * @param bypassCooldown 用户显式「再试一次」时跳过同会话冷却（日/小时/全局闸仍然生效）
     * @return 终止事件（Succeeded / Failed / Rejected / Cancelled），便于单测与自检断言
     */
    suspend fun generate(request: PhotoGenRequest, bypassCooldown: Boolean = false): PhotoGenEvent {
        cancelRequested = false
        return try {
            runGeneration(request, bypassCooldown)
        } catch (cancellation: CancellationException) {
            activeGateway?.cancel()
            emit(PhotoGenEvent.Cancelled)
            throw cancellation
        } finally {
            activeGateway = null
        }
    }

    /** 取消当前生成（幂等；无任务时无副作用）。 */
    fun cancel() {
        cancelRequested = true
        activeGateway?.cancel()
    }

    private suspend fun runGeneration(request: PhotoGenRequest, bypassCooldown: Boolean): PhotoGenEvent {
        // 1) 配额/开关/冷却：不通过时**零请求、零成本**（计划书 §8b.3 第 4 条）。
        val decision = quotaDecision(request.sessionId, bypassCooldown)
        if (!decision.allowed) {
            return emitReturn(PhotoGenEvent.Rejected(PhotoRejectKinds.QUOTA, decision.detail))
        }
        emit(PhotoGenEvent.Started)

        // 2) 场景构建（模型 8s 超时 → 本地兜底；永不抛业务异常）。
        val scene = sceneBuilder.build(
            request.sessionId, request.operatorName, request.seedText, request.personaAnchor,
        )
        emit(PhotoGenEvent.SceneReady(scene))

        // 3) 生图配置（每次重新读，设置保存后立即生效）。
        val config = configProvider()
        if (config == null || !config.configured) {
            return emitReturn(
                PhotoGenEvent.Failed(
                    reason = "生图配置不完整：请先在「模型供应商 → 生图模型」填写端点和 API Key",
                    retryable = false,
                    kind = ImageGenErrorKind.BadRequest,
                    attempts = 0,
                ),
            )
        }
        if (!ImageGenProviders.supportsReferences(config.provider)) {
            return emitReturn(
                PhotoGenEvent.Rejected(
                    PhotoRejectKinds.PROVIDER_UNSUPPORTED,
                    "当前生图供应商不支持参考图（请选择 ${ImageGenProviders.ALI_WANX_I2I}）",
                ),
            )
        }
        if (request.avatarPng.isEmpty() || request.styleRefPng.isEmpty()) {
            return emitReturn(
                PhotoGenEvent.Rejected(PhotoRejectKinds.REFERENCES_INVALID, "角色头像或风格参考图缺失，无法锁定身份与画风"),
            )
        }

        // 4) 提示词（固定模板只替换 3 个槽位）。
        val prompt = PhotoPromptTemplates.i2iPrompt(
            request.operatorName, scene.text, scene.lighting, scene.demeanor,
        )

        // 5) 提交即计费：真实请求会消耗一张图的钱，配额在提交前记账（失败也计入，防止重试风暴）。
        quota.recordGeneration(request.sessionId)

        val gateway = try {
            gatewayFactory(config)
        } catch (t: Throwable) {
            return emitReturn(
                PhotoGenEvent.Failed(
                    reason = t.message ?: "生图网关初始化失败",
                    retryable = false,
                    kind = ImageGenErrorKind.Unknown,
                    attempts = 0,
                ),
            )
        }
        activeGateway = gateway

        // 6) 生成 + 校验 + 落库（总预算 90s）。
        val attemptResult = generateWithRetry(gateway, config, prompt, request)
        when (attemptResult) {
            is AttemptOutcome.Success -> Unit
            is AttemptOutcome.Terminal -> return emitReturn(attemptResult.event)
        }
        val image = (attemptResult as AttemptOutcome.Success).image

        // 7) 落盘（MediaRepository.ingest）→ 媒体 ID。
        val mediaId = try {
            mediaSink.ingest(image.bytes, image.ext, image.mime)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
        }
        if (mediaId.isNullOrBlank()) {
            return emitReturn(
                PhotoGenEvent.Failed(
                    reason = "照片已生成但保存失败（磁盘写入异常）",
                    retryable = false,
                    kind = ImageGenErrorKind.Unknown,
                    attempts = 1,
                ),
            )
        }

        // 8) 插图片消息（type=image / isMe=false / senderId=operatorId）。
        val messageId = try {
            messageSink.appendPhotoMessage(
                sessionId = request.sessionId,
                operatorId = request.operatorId,
                operatorName = request.operatorName,
                mode = request.mode,
                mediaId = mediaId,
                scene = scene.combined,
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            -1L
        }
        if (messageId <= 0L) {
            return emitReturn(
                PhotoGenEvent.Failed(
                    reason = "照片已保存但消息入库失败",
                    retryable = false,
                    kind = ImageGenErrorKind.Unknown,
                    attempts = 1,
                ),
            )
        }

        return emitReturn(PhotoGenEvent.Succeeded(mediaId, messageId, scene))
    }

    // ------------------------------------------------------------------
    // 生成 + 重试
    // ------------------------------------------------------------------

    private sealed class AttemptOutcome {
        class Success(val image: ValidatedImage) : AttemptOutcome()
        class Terminal(val event: PhotoGenEvent) : AttemptOutcome()
    }

    private suspend fun generateWithRetry(
        gateway: ReferenceImageGenGateway,
        config: ImageGenConfig,
        prompt: String,
        request: PhotoGenRequest,
    ): AttemptOutcome {
        val referenceImages = listOf(request.avatarPng, request.styleRefPng)
        val maxAttempts = maxRetries + 1
        val totalMark = TimeSource.Monotonic.markNow()
        var lastError: ImageGenError? = null
        var attempts = 0

        while (attempts < maxAttempts) {
            val remaining = totalTimeoutMillis - totalMark.elapsedNow().inWholeMilliseconds
            if (remaining <= 0L) {
                lastError = ImageGenErrors.timeout("照片生成超过 ${totalTimeoutMillis / 1_000}s 仍未完成，已放弃")
                break
            }
            attempts++
            val result: ImageGenResult = try {
                withTimeoutOrNull(remaining) {
                    gateway.generateWithReferences(
                        config = config.copy(referenceImages = referenceImages),
                        prompt = prompt,
                        negativeHint = request.negativeHint,
                        referenceImages = referenceImages,
                        onProgress = { progress -> emit(PhotoGenEvent.Progress(progress)) },
                    )
                } ?: run {
                    gateway.cancel()
                    ImageGenResult.Failure(ImageGenErrors.timeout("照片生成超时（${totalTimeoutMillis / 1_000}s），请稍后重试"))
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                ImageGenResult.Failure(ImageGenErrors.fromThrowable(t))
            }

            when (result) {
                is ImageGenResult.Success -> {
                    // 二次校验（网关应已校验；这里兜住任何「注入了别的 gateway」的情况）。
                    when (val validation = ImageValidator.validate(result.bytes)) {
                        is ImageValidationResult.Valid -> return AttemptOutcome.Success(validation.image)
                        is ImageValidationResult.Invalid -> {
                            lastError = validation.toImageGenError()
                            if (lastError?.retryable != true) break
                        }
                    }
                }
                is ImageGenResult.Failure -> {
                    lastError = result.error
                    // 内容安全拒绝：**不重试**（重试只会再被拒一次，且白烧 0.2 元）。
                    if (result.error.kind == ImageGenErrorKind.ContentRejected) {
                        return AttemptOutcome.Terminal(
                            PhotoGenEvent.Rejected(PhotoRejectKinds.CONTENT, result.error.message),
                        )
                    }
                    if (!result.error.retryable) break
                }
            }

            // 用户取消：网关会返回 Unknown/「已取消」的失败，不能当成可重试错误再发一次请求。
            if (cancelRequested) {
                return AttemptOutcome.Terminal(PhotoGenEvent.Cancelled)
            }
            if (attempts >= maxAttempts) break
            // 1s → 3s 退避（只在还有下一次尝试时等待）。
            val backoff = retryBackoffMillis.getOrElse(attempts - 1) { retryBackoffMillis.lastOrNull() ?: 0L }
            if (backoff > 0L) sleep(backoff)
        }

        val error = lastError ?: ImageGenErrors.unknown("照片生成失败，请稍后重试", retryable = true)
        return AttemptOutcome.Terminal(
            PhotoGenEvent.Failed(
                reason = error.message,
                retryable = error.retryable,
                kind = error.kind,
                attempts = attempts,
            ),
        )
    }

    // ------------------------------------------------------------------
    // 配额
    // ------------------------------------------------------------------

    /**
     * 配额判定。
     *
     * 用户显式点「再试一次」时允许跳过**同会话冷却**（否则刚失败的一次就把 60s 冷却吃满，
     * 重试按钮永远点不动）；日/小时/全局闸一律不跳。
     */
    private fun quotaDecision(sessionId: String, bypassCooldown: Boolean): PhotoQuotaDecision {
        val decision = quota.canGenerate(sessionId)
        if (!decision.allowed && bypassCooldown && decision.reason == PhotoQuotaReasons.COOLDOWN) {
            return PhotoQuotaDecision(
                allowed = true,
                reason = PhotoQuotaReasons.ALLOWED,
                detail = "用户显式重试，跳过冷却（${decision.detail}）",
                retryAfterMillis = 0L,
                usedToday = decision.usedToday,
                usedTodayGlobal = decision.usedTodayGlobal,
                usedThisHour = decision.usedThisHour,
            )
        }
        return decision
    }

    private fun emit(event: PhotoGenEvent) {
        runCatching { events(event) }
    }

    private fun emitReturn(event: PhotoGenEvent): PhotoGenEvent {
        emit(event)
        return event
    }
}