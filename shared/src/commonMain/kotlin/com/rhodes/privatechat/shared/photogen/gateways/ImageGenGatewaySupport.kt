package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenError
import com.rhodes.privatechat.shared.photogen.ImageGenErrors
import com.rhodes.privatechat.shared.photogen.ImageGenProviders
import com.rhodes.privatechat.shared.photogen.ImageGenResult
import com.rhodes.privatechat.shared.photogen.validatedImageResult
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 两家 gateway 共用的底座：端点拼接、任务跑批（可取消）、结果下载、Base64 解码。
 *
 * 刻意放在 `gateways/` 而不是 `network/`：不改既有网络层，只复用它的 [createHttpClient]。
 */

/** 端点拼接（纯函数）。三家供应商的路径差异都收敛在这里，gateway 只管协议。 */
internal object ImageGenUrls {
    const val OPENAI_IMAGES_PATH = "/images/generations"
    const val OPENAI_V1_PATH = "/v1"
    const val DASHSCOPE_SUBMIT_PATH = "/api/v1/services/aigc/text2image/image-synthesis"
    const val DASHSCOPE_I2I_SUBMIT_PATH = "/api/v1/services/aigc/image2image/image-synthesis"
    const val DASHSCOPE_QWEN_IMAGE_PATH = "/api/v1/services/aigc/multimodal-generation/generation"
    const val DASHSCOPE_TASK_PATH = "/api/v1/tasks/"

    /**
     * OpenAI 兼容出图端点：`{baseUrl}/images/generations`。
     *
     * - 已含 `/images/generations` 的配置原样使用（自定义网关常见写法）；
     * - 官方/硅基流动只给了裸域名时自动补 `/v1`（`https://api.openai.com` → `…/v1/images/generations`）；
     * - 自定义端点不猜 `/v1`：计划书 §4.2 要求 base_url 自带必要路径。
     */
    fun openAiGenerations(baseUrl: String, provider: String): String {
        var base = baseUrl.trim().trimEnd('/')
        if (base.isBlank()) return ""
        val normalized = ImageGenProviders.normalize(provider)
        if (isBareHost(base) &&
            (normalized == ImageGenProviders.OPENAI || normalized == ImageGenProviders.SILICONFLOW)
        ) {
            base += OPENAI_V1_PATH
        }
        return if (base.endsWith(OPENAI_IMAGES_PATH)) base else base + OPENAI_IMAGES_PATH
    }

    /** 万相异步提交端点；baseUrl 留空走官方默认域（设置项可只填 Key + 模型）。 */
    fun dashScopeSubmit(baseUrl: String): String = joinPath(dashScopeBase(baseUrl), DASHSCOPE_SUBMIT_PATH)

    /** 万相图生图（wan2.5-i2i-preview）异步提交端点。 */
    fun dashScopeI2iSubmit(baseUrl: String): String = joinPath(dashScopeBase(baseUrl), DASHSCOPE_I2I_SUBMIT_PATH)

    /** 通义千问图像（qwen-image-3.0）**同步**多模态端点（无 task_id、不轮询）。 */
    fun qwenImageEndpoint(baseUrl: String): String = joinPath(dashScopeBase(baseUrl), DASHSCOPE_QWEN_IMAGE_PATH)

    /** 万相任务查询端点：`{baseUrl}/api/v1/tasks/{task_id}`（t2i / i2i 共用）。 */
    fun dashScopeTask(baseUrl: String, taskId: String): String =
        joinPath(dashScopeBase(baseUrl), DASHSCOPE_TASK_PATH + taskId.trim().trimStart('/'))

    /**
     * 万相根地址。
     *
     * 设置页的默认 `imagegen_base_url` 是**完整提交端点**
     * （`https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis`），
     * 而轮询要拼 `/api/v1/tasks/{id}`，所以这里先把已知 API 路径剥掉再拼，避免出现
     * `…/image-synthesis/api/v1/tasks/…` 这种 404 地址。用户只填域名同样成立。
     */
    fun dashScopeBase(baseUrl: String): String {
        var base = baseUrl.trim().trimEnd('/')
        if (base.isBlank()) return ImageGenConfig.DEFAULT_DASHSCOPE_BASE_URL
        val submitIndex = base.indexOf(DASHSCOPE_SUBMIT_PATH, ignoreCase = true)
        if (submitIndex > 0) base = base.substring(0, submitIndex)
        val i2iIndex = base.indexOf(DASHSCOPE_I2I_SUBMIT_PATH, ignoreCase = true)
        if (i2iIndex > 0) base = base.substring(0, i2iIndex)
        val qwenIndex = base.indexOf(DASHSCOPE_QWEN_IMAGE_PATH, ignoreCase = true)
        if (qwenIndex > 0) base = base.substring(0, qwenIndex)
        val taskIndex = base.indexOf(DASHSCOPE_TASK_PATH, ignoreCase = true)
        if (taskIndex > 0) base = base.substring(0, taskIndex)
        return base.trimEnd('/')
    }

    /** 结果图 URL：绝对地址原样；协议相对补 https；路径相对按 baseUrl 的 origin/根拼接。 */
    fun resolveDownloadUrl(baseUrl: String, rawUrl: String): String {
        val url = rawUrl.trim()
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        if (url.startsWith("//")) return "https:$url"
        val base = baseUrl.trim()
        if (url.startsWith("/")) return originOf(base).ifBlank { base.trimEnd('/') } + url
        return base.trimEnd('/') + "/" + url
    }

    /** 下载鉴权只在同域时附加：OSS/CDN 签名直链不需要 Key，也不能把 Key 带出去。 */
    fun sameHost(baseUrl: String, url: String): Boolean {
        val a = hostOf(baseUrl)
        val b = hostOf(url)
        return a.isNotBlank() && a == b
    }

    private fun joinPath(base: String, path: String): String {
        val b = base.trim().trimEnd('/')
        val p = if (path.startsWith("/")) path else "/$path"
        return if (b.endsWith(p)) b else b + p
    }

    private fun isBareHost(url: String): Boolean {
        val afterScheme = url.substringAfter("://", "")
        return afterScheme.isNotEmpty() && !afterScheme.contains('/')
    }

    private fun originOf(url: String): String {
        val scheme = url.substringBefore("://", "")
        if (scheme.isBlank()) return ""
        val hostPort = url.substringAfter("://").substringBefore('/')
        return if (hostPort.isBlank()) "" else "$scheme://$hostPort"
    }

    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore('/').substringBefore('?').lowercase()
}

/**
 * 单 gateway 的任务跑批器：把生成放到本类私有 scope，[cancel] 才能只杀生成、不杀调用方协程。
 *
 * 为什么不用调用方协程：UI 的「取消」按钮在任何线程触发 `cancel()`；若直接取消调用方 Job，
 * 会把 PhotoGenService 的整条链路（含后续兜底文案）一起取消掉。
 * 代价是 gateway 持有 scope，`generate` 返回前会 join，不残留后台任务。
 */
internal class ImageGenTaskRunner(private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)) {

    private var activeJob: Job? = null

    suspend fun run(block: suspend () -> ImageGenResult): ImageGenResult {
        if (activeJob?.isActive == true) {
            return ImageGenResult.Failure(ImageGenErrors.busy())
        }
        val result = CompletableDeferred<ImageGenResult>()
        val job = scope.launch {
            val produced = try {
                block()
            } catch (e: TimeoutCancellationException) {
                ImageGenResult.Failure(ImageGenErrors.timeout())
            } catch (e: CancellationException) {
                ImageGenResult.Failure(ImageGenErrors.cancelled())
            } catch (e: Throwable) {
                // 兜底：block 正常已把异常映射成 Failure，这里防止任何未预期异常穿透到聊天链路。
                ImageGenResult.Failure(ImageGenErrors.fromThrowable(e))
            }
            result.complete(produced)
        }
        // 任务在启动前就被取消时，body 不会执行，靠完成回调兜底，避免 await 永久挂起。
        job.invokeOnCompletion {
            if (!result.isCompleted) result.complete(ImageGenResult.Failure(ImageGenErrors.cancelled()))
        }
        activeJob = job
        return try {
            job.join()
            if (!result.isCompleted) result.complete(ImageGenResult.Failure(ImageGenErrors.fromThrowable(IllegalStateException("生成任务意外结束"))))
            result.await()
        } finally {
            if (activeJob === job) activeJob = null
            if (!job.isCompleted) job.cancel()
        }
    }

    fun cancel() {
        activeJob?.cancel()
    }
}

/** 下载结果（区别于 gateway 级 `ImageGenResult`：这里还没做图片校验）。 */
internal sealed class ImageDownloadOutcome {
    class Bytes(val bytes: ByteArray) : ImageDownloadOutcome()

    class Failed(val error: ImageGenError) : ImageDownloadOutcome()
}

/**
 * 下载结果图并校验；返回的 Success 一定通过 [com.rhodes.privatechat.shared.photogen.ImageValidator]。
 *
 * 超时用 [withTimeoutOrNull] 包住「建连 + 读 body」整段；外层任务被 cancel 时
 * `CancellationException` 会原样抛给 [ImageGenTaskRunner] 统一映射。
 */
internal suspend fun downloadAndValidateImage(
    client: HttpClient,
    rawUrl: String,
    config: ImageGenConfig,
    timeoutMs: Long,
): ImageGenResult {
    val url = ImageGenUrls.resolveDownloadUrl(config.baseUrl.ifBlank { ImageGenConfig.DEFAULT_DASHSCOPE_BASE_URL }, rawUrl)
    val outcome = withTimeoutOrNull(timeoutMs) {
        try {
            val response = client.get(url) {
                if (config.apiKey.isNotBlank() && ImageGenUrls.sameHost(config.baseUrl, url)) {
                    bearerAuth(config.apiKey.trim())
                }
            }
            if (!response.status.isSuccess()) {
                val raw = response.bodyAsText()
                ImageDownloadOutcome.Failed(ImageGenErrors.fromHttp(response.status.value, raw.take(160), raw))
            } else {
                ImageDownloadOutcome.Bytes(response.body())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ImageDownloadOutcome.Failed(ImageGenErrors.fromThrowable(e))
        }
    } ?: ImageDownloadOutcome.Failed(ImageGenErrors.timeout("下载生成结果超时，请稍后重试"))

    return when (outcome) {
        is ImageDownloadOutcome.Failed -> ImageGenResult.Failure(outcome.error)
        is ImageDownloadOutcome.Bytes -> validatedImageResult(outcome.bytes)
    }
}

/** 去掉 `data:image/png;base64,` 前缀（部分兼容端点会带）。 */
internal fun stripBase64DataUrl(encoded: String): String {
    val trimmed = encoded.trim()
    if (!trimmed.startsWith("data:", ignoreCase = true)) return trimmed
    val comma = trimmed.indexOf(',')
    return if (comma >= 0) trimmed.substring(comma + 1).trim() else ""
}

/** Base64 → 字节；非法/空返回 null。允许换行与空白（部分服务商按 76 列折行）。 */
@OptIn(ExperimentalEncodingApi::class)
internal fun decodeBase64Image(encoded: String): ByteArray? {
    val payload = stripBase64DataUrl(encoded).filterNot { it.isWhitespace() }
    if (payload.isBlank()) return null
    return runCatching { Base64.decode(payload) }.getOrNull()?.takeIf { it.isNotEmpty() }
}

/**
 * 负面提示折叠（三家 gateway 共用）。
 *
 * OpenAI 兼容协议没有 `negative_prompt` 字段；万相 i2i 与 qwen 多模态的 `negative_prompt`
 * 未在真实链路验证过，因此统一把负面约束写进 prompt 文本，避免发送未验证字段导致 400。
 */
internal fun composePromptWithNegative(prompt: String, negativeHint: String): String {
    val base = prompt.trim()
    val negative = negativeHint.trim()
    if (negative.isBlank() || base.contains(negative)) return base
    return "$base\n【负面提示｜画面中禁止出现】$negative"
}

/** 宽松取字符串字段（`{"output":{"task_id":…}}` 里任何一层）：缺失/非字符串一律空串。 */
internal fun JsonObject?.stringValue(key: String): String =
    (this?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun JsonElement?.asObject(): JsonObject? = this as? JsonObject

internal fun JsonElement?.asArray(): JsonArray? = this as? JsonArray

/** 宽松 JSON 解析：错误页/纯文本响应返回 null，由调用方映射成可展示错误而不是抛异常。 */
internal fun parseJsonObjectOrNull(raw: String): JsonObject? =
    runCatching { Json { ignoreUnknownKeys = true; isLenient = true }.parseToJsonElement(raw) }.getOrNull().asObject()

/** 宽松 JSON 解析器（两家 gateway 共用；`isLenient` 容忍部分服务商返回的裸字符串/尾逗号）。 */
internal val imageGenJson: Json = Json { ignoreUnknownKeys = true; isLenient = true }