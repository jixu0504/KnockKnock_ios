package com.rhodes.privatechat.shared.photogen

/**
 * 生图供应商接入层（0.4.0「角色照片生成」P1）。
 *
 * 设计依据：`docs/敲敲-角色照片生成-开发计划书-v1.md`（v1.1）§4.1 / §4.2。
 *
 * 分层约定（零侵入，D4）：
 * - 本包不读设置、不落库、不碰聊天链路；调用方把 `imagegen_*` 设置映射成 [ImageGenConfig] 传进来，
 *   因此「换一家供应商」只是改 [ImageGenConfig.provider] 一行（见 `gateways/ImageGenGatewayFactory.kt`）。
 * - 网络走 `network.createHttpClient()` 的既有 Ktor 客户端（含 HttpTimeout / ContentNegotiation），
 *   不新建引擎、不改 build.gradle 依赖。
 * - 返回值是密封结果而不是异常：调用方按 [ImageGenError.retryable] 决定是否重试，
 *   [ImageGenError.message] 已是可直接展示的中文，不会把服务商的英文报错透给用户。
 */

/** 供应商 id（与设置键 `imagegen_provider` 的取值一致，计划书 §4.2）。 */
object ImageGenProviders {
    /** 阿里云百炼 · 万相文生图（DashScope 异步任务）。 */
    const val ALI_WANX = "ali_wanx"

    /**
     * 阿里云百炼 · 万相**图生图**（`wan2.5-i2i-preview`，双参考图：角色头像 + 风格参考）。
     *
     * 为什么单列一个 provider：纯文生图拿不到「绝区零 3D 渲染风格」也锁不住角色身份，
     * 实测只有 i2i 双参考图能同时做到「身份保留 + cel-shading + 自拍构图」（0.4.0 采纳方案）。
     * 协议与 [ALI_WANX] 同构，仅端点为 image2image、body 多一个 `input.images` 数组。
     */
    const val ALI_WANX_I2I = "ali_wanx_i2i"

    /**
     * 通义千问图像生成（`qwen-image-3.0`）——**0.4.0 新默认**。
     *
     * lead 第二轮横向评测：3D 游戏实机渲染质感明显优于 `wan2.5-i2i-preview`，单价 0.02 元/张（便宜 10 倍）。
     * 与万相 i2i 的关键差异是**同步接口**：`POST .../multimodal-generation/generation`，
     * 响应里直接给图片 URL（无 task_id、无轮询），但**绝不能带 `X-DashScope-Async` 头**
     * （带了会 `AccessDenied: does not support asynchronous calls`）。
     */
    const val QWEN_IMAGE_3_0 = "qwen_image_3_0"

    /** OpenAI Images（同步 `POST /v1/images/generations`）。 */
    const val OPENAI = "openai"

    /** 硅基流动（OpenAI 兼容端点）。 */
    const val SILICONFLOW = "siliconflow"

    /** 自建/第三方 OpenAI 兼容端点。 */
    const val CUSTOM = "custom"

    val all: List<String> = listOf(ALI_WANX, ALI_WANX_I2I, QWEN_IMAGE_3_0, OPENAI, SILICONFLOW, CUSTOM)

    /**
     * 把设置里可能出现的别名归一到 [all] 之一；未知值一律归 [CUSTOM]
     * （OpenAI 兼容是最通用的兜底协议，服务商写错也还能用）。
     */
    fun normalize(provider: String): String = when (provider.trim().lowercase()) {
        QWEN_IMAGE_3_0, "qwen-image-3.0", "qwen_image_3.0", "qwen3image", "qwen3_image",
        "qwen-i2i", "qwen_i2i", "qwen-image", "qwen_image", "qwenimage3.0", "qwen" -> QWEN_IMAGE_3_0
        ALI_WANX_I2I, "aliwanxi2i", "ali_wanxi2i", "wan_i2i", "wanxi2i", "wanx_i2i",
        "wan2.5-i2i", "wan2.5-i2i-preview", "wan25-i2i", "wan25_i2i", "i2i" -> ALI_WANX_I2I
        ALI_WANX, "aliwanx", "ali_wanx", "wanx", "dashscope", "aliyun", "bailian" -> ALI_WANX
        OPENAI, "open_ai", "openai-images", "openai_images" -> OPENAI
        SILICONFLOW, "silicon_flow", "silicon" -> SILICONFLOW
        else -> CUSTOM
    }

    /** DashScope 的三家供应商（t2i / 万相 i2i / qwen 同步多模态）都允许 baseUrl 留空走官方默认域。 */
    fun isDashScope(provider: String): Boolean = when (normalize(provider)) {
        ALI_WANX, ALI_WANX_I2I, QWEN_IMAGE_3_0 -> true
        else -> false
    }

    /** 该 provider 是否吃参考图（万相 i2i / qwen 多模态）：调用方必须传「头像 + 风格图」。 */
    fun supportsReferences(provider: String): Boolean = when (normalize(provider)) {
        ALI_WANX_I2I, QWEN_IMAGE_3_0 -> true
        else -> false
    }
}

/**
 * 一次生图请求的完整供应商配置（由调用方从 `imagegen_*` 设置 + Keychain 组装）。
 *
 * @param provider 供应商 id，接受 [ImageGenProviders] 的值或别名（大小写不敏感）
 * @param baseUrl  端点（含必要路径，如 `https://api.openai.com/v1`）；万相留空时用官方默认域
 * @param model    模型名（`wanx2.1-t2i-turbo` / `gpt-image-1` / `Kwai-Kolors/Kolors` …）
 * @param size     出图尺寸，默认竖图 [DEFAULT_SIZE]（更像手机随手拍）
 * @param apiKey   API Key（Keychain 读出后注入，本包不负责持久化）
 */
data class ImageGenConfig(
    val provider: String,
    val baseUrl: String,
    val model: String,
    val size: String = DEFAULT_SIZE,
    val apiKey: String,
    /**
     * 图生图参考图（原始图片字节，只接受 PNG/JPEG/WEBP）。顺序即语义：
     * `[0]` 角色头像（锁身份）、`[1]` 风格参考图（锁绝区零 cel-shading 画风）。
     *
     * 仅 [ImageGenProviders.ALI_WANX_I2I] 使用，t2i / OpenAI 兼容供应商忽略该字段。
     * 两张图宽高都必须 512–4096px，网关在提交前预检（不足会返回「请先放大」的中文错误）。
     */
    val referenceImages: List<ByteArray> = emptyList(),
) {
    val normalizedProvider: String get() = ImageGenProviders.normalize(provider)

    /** 万相 t2i / i2i 都有官方默认域名，baseUrl 留空不算缺配置；其他家必须显式给端点。 */
    val configured: Boolean
        get() = model.isNotBlank() && apiKey.isNotBlank() &&
            (baseUrl.isNotBlank() || ImageGenProviders.isDashScope(provider))

    val effectiveSize: String get() = size.trim().ifBlank { DEFAULT_SIZE }

    companion object {
        const val DEFAULT_SIZE = "768x1024"
        const val DEFAULT_DASHSCOPE_BASE_URL = "https://dashscope.aliyuncs.com"
    }
}

/** 生图失败分类（错误码映射表见 `docs/敲敲-角色照片生成-开发计划书-v1.md` 与本次 P1 报告）。 */
enum class ImageGenErrorKind {
    /** 401/403：Key 无效、无权限、账户被封。 */
    Unauthorized,

    /** 429：限流/配额，稍后重试可能成功。 */
    RateLimited,

    /** 400/404/422：请求参数、模型名、端点错误。 */
    BadRequest,

    /** 提交/轮询/下载超时。 */
    Timeout,

    /** 服务商安全审核拒绝（prompt 或输出命中内容策略）。 */
    ContentRejected,

    /** 断网、DNS、5xx、下载错误页等传输层问题。 */
    Network,

    /** 无法归类的异常（含用户取消）。 */
    Unknown,
}

/**
 * 失败详情。
 *
 * @param message  可直接展示给用户的中文文案（不含 Key、不含完整响应体）
 * @param retryable 是否值得自动/手动重试；[ImageGenErrorKind.Unauthorized] 与
 *                  [ImageGenErrorKind.ContentRejected] 一律 false，避免无意义重试烧配额
 */
data class ImageGenError(
    val kind: ImageGenErrorKind,
    val message: String,
    val retryable: Boolean,
)

/** 生图结果：成功一定是已通过 [ImageValidator] 校验的图片字节。 */
sealed class ImageGenResult {
    class Success(val bytes: ByteArray, val mime: String) : ImageGenResult() {
        val sizeBytes: Int get() = bytes.size

        override fun equals(other: Any?): Boolean =
            other is Success && mime == other.mime && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * bytes.contentHashCode() + mime.hashCode()

        override fun toString(): String = "ImageGenResult.Success(mime=$mime, sizeBytes=$sizeBytes)"
    }

    data class Failure(val error: ImageGenError) : ImageGenResult() {
        override fun toString(): String =
            "ImageGenResult.Failure(kind=${error.kind}, retryable=${error.retryable}, message=${error.message})"
    }
}

/**
 * 生成进度（给「正在冲印…」占位气泡用）。
 *
 * 说明：计划书写的是 `enum`，但轮询需要携带第几次查询，Kotlin 枚举常量无法逐次带值，
 * 因此这里用语义等价的密封类，调用方写法仍是 `PhotoGenProgress.Submitted` / `Polling(attempt)`。
 */
sealed class PhotoGenProgress {
    /** 已提交生成任务（同步接口：请求已发出；万相：已拿到 task_id）。 */
    data object Submitted : PhotoGenProgress()

    /** 万相异步任务轮询中；[attempt] 从 1 开始计数。 */
    data class Polling(val attempt: Int) : PhotoGenProgress()

    /** 正在下载结果图（b64 场景也会在解码前上报一次，保持 UI 节奏一致）。 */
    data object Downloading : PhotoGenProgress()

    /** 占位气泡文案（中文，不含技术细节）。 */
    val label: String
        get() = when (this) {
            Submitted -> "正在冲印…"
            is Polling -> "正在冲印…（第 $attempt 次查询）"
            Downloading -> "正在取照片…"
        }
}

/**
 * 生图供应商适配接口。
 *
 * 实现约定：
 * - [generate] 永不因业务失败抛异常：网络/鉴权/审核/超时全部映射成 [ImageGenResult.Failure]；
 *   只有调用方协程自身被取消时才可能抛出 `CancellationException`（沿结构化并发向上传播）。
 * - [cancel] 可跨线程调用（UI 取消按钮），只会取消本 gateway 派生的生成任务，不会取消调用方协程。
 * - 同一 gateway 实例同一时刻只跑一个任务；并发调用直接返回可重试的失败（不排队，避免后台烧配额）。
 */
interface ImageGenGateway {
    /**
     * 生成一张图。
     *
     * @param prompt      正向提示词（调用方已组装好人设锚点 + 场景 + 画风）
     * @param negativeHint 负面提示（OpenAI 兼容协议没有 negative_prompt 字段，
     *                     实现会把它折叠进 prompt；万相走 `input.negative_prompt`）
     * @param onProgress  进度回调（可能在后台线程调用，UI 侧自行切主线程）
     */
    suspend fun generate(
        config: ImageGenConfig,
        prompt: String,
        negativeHint: String,
        onProgress: (PhotoGenProgress) -> Unit = {},
    ): ImageGenResult

    /** 取消当前生成（幂等；无任务时无副作用）。 */
    fun cancel()
}

/**
 * 图生图（i2i）扩展接口：文本 + 参考图 → 图片。
 *
 * 与 [ImageGenGateway] 并行的**独立接口**（不改 t2i 签名，D4）：实现类通常两者都实现，
 * 只做 t2i 的供应商不需要关心这个接口。参考图放在 [ImageGenConfig.referenceImages] 时，
 * 也可以直接调 [ImageGenGateway.generate]（i2i 网关会读取该字段）。
 */
interface ReferenceImageGenGateway {
    /**
     * 生成一张图。
     *
     * @param referenceImages 参考图原始字节；默认取 [ImageGenConfig.referenceImages]
     * @param onProgress      进度回调（后台线程；`Submitted → Polling(n) → Downloading`）
     */
    suspend fun generateWithReferences(
        config: ImageGenConfig,
        prompt: String,
        negativeHint: String,
        referenceImages: List<ByteArray> = config.referenceImages,
        onProgress: (PhotoGenProgress) -> Unit = {},
    ): ImageGenResult

    /** 取消当前生成（幂等；只取消本网关派生的任务）。 */
    fun cancel()
}

/** 失败构造与 HTTP/异常 → [ImageGenError] 映射（两家 gateway 共用，纯函数，可单测）。 */
internal object ImageGenErrors {

    fun failure(kind: ImageGenErrorKind, message: String, retryable: Boolean): ImageGenResult =
        ImageGenResult.Failure(ImageGenError(kind, message, retryable))

    fun unauthorised(detail: String = ""): ImageGenError =
        ImageGenError(ImageGenErrorKind.Unauthorized, withDetail("生图服务鉴权失败：API Key 无效或无权限", detail), false)

    fun rateLimited(detail: String = ""): ImageGenError =
        ImageGenError(ImageGenErrorKind.RateLimited, withDetail("生图服务限流（请求过于频繁），请稍后重试", detail), true)

    fun badRequest(message: String, detail: String = ""): ImageGenError =
        ImageGenError(ImageGenErrorKind.BadRequest, withDetail(message, detail), false)

    fun timeout(message: String = "生图超时，请检查网络后重试"): ImageGenError =
        ImageGenError(ImageGenErrorKind.Timeout, message, true)

    fun contentRejected(detail: String = ""): ImageGenError =
        ImageGenError(ImageGenErrorKind.ContentRejected, withDetail("生成内容未通过服务商安全审核，换一种说法再试试", detail), false)

    fun network(message: String = "生图服务连接失败，请检查网络后重试", detail: String = ""): ImageGenError =
        ImageGenError(ImageGenErrorKind.Network, withDetail(message, detail), true)

    fun unknown(message: String, retryable: Boolean = true): ImageGenError =
        ImageGenError(ImageGenErrorKind.Unknown, message, retryable)

    fun missingReferences(): ImageGenError =
        ImageGenError(ImageGenErrorKind.BadRequest, "图生图需要参考图：请传入角色头像（可再加一张风格参考图）", false)

    fun referenceTooLargeCount(count: Int, max: Int): ImageGenError =
        ImageGenError(ImageGenErrorKind.BadRequest, "图生图最多支持 $max 张参考图（当前 $count 张）", false)

    fun referenceSizeOutOfRange(position: Int, width: Int, height: Int, min: Int, max: Int): ImageGenError =
        ImageGenError(
            ImageGenErrorKind.BadRequest,
            "第 $position 张参考图尺寸 ${width}x${height} 不符合要求：宽高都必须在 $min–$max px 之间，请先放大参考图再重试",
            false,
        )

    fun cancelled(): ImageGenError =
        ImageGenError(ImageGenErrorKind.Unknown, "照片生成已取消", true)

    fun busy(): ImageGenError =
        ImageGenError(ImageGenErrorKind.Unknown, "上一张照片还在生成中，请稍候", false)

    fun notConfigured(): ImageGenError =
        ImageGenError(ImageGenErrorKind.BadRequest, "生图配置不完整：请先在「模型供应商 → 生图模型」填写端点和 API Key", false)

    /**
     * HTTP 状态 + 服务商错误体 → 中文错误。
     *
     * 先看服务商文案（OpenAI `error.code=content_policy_violation`、万相 `code=DataInspectionFailed`
     * 这类**HTTP 可能是 400 但语义是内容审核**的情况必须先命中），再看 HTTP 状态兜底。
     */
    fun fromHttp(status: Int, providerMessage: String = "", raw: String = ""): ImageGenError {
        val probe = "$providerMessage ${raw.take(300)}".lowercase()
        val detail = providerMessage.trim().take(160)
        if (probe.hasAny(CONTENT_MARKERS)) return contentRejected(detail)
        if (probe.hasAny(AUTH_MARKERS)) return unauthorised(detail)
        if (probe.hasAny(RATE_MARKERS)) return rateLimited(detail)
        if (probe.hasAny(BAD_REQUEST_MARKERS)) return badRequest("生图请求参数或模型不被支持（HTTP $status）", detail)
        return when {
            status == 401 || status == 403 -> unauthorised(detail)
            status == 429 -> rateLimited(detail)
            status == 402 -> badRequest("生图服务账户余额或额度不足", detail)
            status == 400 || status == 404 || status == 422 -> badRequest("生图请求被服务商拒绝（HTTP $status）", detail)
            status in 500..599 -> network("生图服务暂时不可用（HTTP $status），请稍后重试", detail)
            status in 200..299 -> unknown(withDetail("生图服务返回了错误但没有给出原因（HTTP $status）", detail))
            else -> unknown(withDetail("生图服务返回异常状态（HTTP $status）", detail))
        }
    }

    /** 传输层异常 → 错误（按类名识别，避免为 timeout 类型硬绑 ktor 内部包）。 */
    fun fromThrowable(error: Throwable): ImageGenError {
        val name = error::class.simpleName.orEmpty()
        val detail = error.message.orEmpty().take(120)
        return when {
            name.contains("Timeout", ignoreCase = true) || name.contains("TimedOut", ignoreCase = true) ->
                timeout(withDetail("生图请求超时", detail))
            name.contains("IOException", ignoreCase = true) || name.contains("Socket", ignoreCase = true) ||
                name.contains("Connection", ignoreCase = true) || name.contains("Connect", ignoreCase = true) ->
                network(detail = detail)
            else -> unknown(withDetail("生图失败：${detail.ifBlank { "未知错误" }}", ""))
        }
    }

    private fun withDetail(message: String, detail: String): String =
        if (detail.isBlank()) message else "$message（服务商：${detail.take(160)}）"

    private fun String.hasAny(markers: List<String>): Boolean = markers.any { contains(it) }

    private val CONTENT_MARKERS = listOf(
        "content_policy", "content policy", "content-policy", "content filter", "content_filter",
        "moderation", "safety", "sensitive", "inappropriate", "prohibited", "nsfw",
        "data_inspection", "datainspection", "copyright", "侵权", "违规", "敏感", "审核", "不安全",
    )

    private val AUTH_MARKERS = listOf(
        "invalidapikey", "invalid api key", "invalid_api_key", "invalidapikeyid",
        "unauthorized", "accessdenied", "access denied", "authentication", "invalid access key",
        "api-key", "apikey", "api key",
    )

    private val RATE_MARKERS = listOf(
        "throttling", "rate limit", "rate_limit", "ratelimit", "too many requests",
        "quota exceeded", "requestsratelimit", "exceeded your current quota",
    )

    private val BAD_REQUEST_MARKERS = listOf(
        "invalid_request", "invalid request", "invalidparameter", "invalid parameter",
        "invalid_parameter", "inactivemodel", "inactive model", "model_not_found",
        "model not found", "unsupported", "invalid size", "invalid_size", "bad request",
        "not found", "does not exist",
    )
}