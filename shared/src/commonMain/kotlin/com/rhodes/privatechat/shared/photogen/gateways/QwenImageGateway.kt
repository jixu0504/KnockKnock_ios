package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.network.createHttpClient
import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenError
import com.rhodes.privatechat.shared.photogen.ImageGenErrorKind
import com.rhodes.privatechat.shared.photogen.ImageGenErrors
import com.rhodes.privatechat.shared.photogen.ImageGenGateway
import com.rhodes.privatechat.shared.photogen.ImageGenResult
import com.rhodes.privatechat.shared.photogen.PhotoGenProgress
import com.rhodes.privatechat.shared.photogen.ReferenceImageGenGateway
import com.rhodes.privatechat.shared.photogen.validatedImageResult
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 通义千问图像生成（`qwen-image-3.0`）——**0.4.0 新默认供应商**。
 *
 * 选型依据（lead 第二轮横向评测，见 `screenshots/photo-gen/knock-040-qwen-vs-wan.png`、
 * `knock-040-qwen-3d-final.png`）：3D 游戏实机渲染质感明显优于 `wan2.5-i2i-preview`，
 * 单价 0.02 元/张（约 1/10），且支持多图输入，双参考图 `[角色头像, 风格图]` 直接可用。
 *
 * 与 [Wan25I2IGateway] 的**关键差异**（踩坑点）：
 * - **同步接口**：`POST .../api/v1/services/aigc/multimodal-generation/generation`，
 *   一次请求直接返回图片 URL（无 task_id、无轮询），链路约 8–15 秒；
 * - **绝不能带 `X-DashScope-Async` 头**，否则服务端直接
 *   `AccessDenied: current user api does not support asynchronous calls`；
 * - body 是 messages 多模态格式：`input.messages[0].content = [{image}, {image}, {text}]`；
 * - 响应取 `output.choices[0].message.content[].image`（第一个非空 image）。
 *
 * 参考图顺序与万相 i2i 一致（`[0]` 头像锁身份、`[1]` 风格图锁画风），尺寸预检复用
 * [Wan25I2ICodec.prepareReferences]（宽高 512–4096px，不足会返回「请先放大」的中文错误）。
 */
class QwenImageGateway(
    private val client: HttpClient = createHttpClient(),
) : ImageGenGateway, ReferenceImageGenGateway {

    private val runner = ImageGenTaskRunner()

    /** t2i 入口：qwen 这条链路吃参考图，参考图随 config 传入即可照旧调 generate(...)。 */
    override suspend fun generate(
        config: ImageGenConfig,
        prompt: String,
        negativeHint: String,
        onProgress: (PhotoGenProgress) -> Unit,
    ): ImageGenResult {
        if (config.referenceImages.isEmpty()) {
            return ImageGenResult.Failure(ImageGenErrors.missingReferences())
        }
        return generateWithReferences(config, prompt, negativeHint, config.referenceImages, onProgress)
    }

    override suspend fun generateWithReferences(
        config: ImageGenConfig,
        prompt: String,
        negativeHint: String,
        referenceImages: List<ByteArray>,
        onProgress: (PhotoGenProgress) -> Unit,
    ): ImageGenResult = runner.run {
        if (!config.configured) return@run ImageGenResult.Failure(ImageGenErrors.notConfigured())
        if (prompt.isBlank()) return@run ImageGenResult.Failure(ImageGenErrors.badRequest("照片提示词为空，无法生成"))

        // 与万相 i2i 完全相同的预检（复用同一函数，保证两家行为一致）。
        val prepared = when (val preparation = QwenImageCodec.prepareReferences(referenceImages)) {
            is ReferencePreparation.Invalid -> return@run ImageGenResult.Failure(preparation.error)
            is ReferencePreparation.Ready -> preparation
        }
        val model = config.model.trim().ifBlank { QwenImageCodec.MODEL }
        val composedPrompt = QwenImageCodec.composePrompt(prompt, negativeHint)

        onProgress(PhotoGenProgress.Submitted)
        val first = requestSync(
            config,
            QwenImageCodec.requestBody(model, composedPrompt, prepared.dataUrls, config.effectiveSize, includeSize = true),
        ) ?: return@run ImageGenResult.Failure(timeoutFailure())

        // 兜底：若平台不接受该 size 写法（实测 768*1024 通过），去掉 size 再发一次，仍能出图（服务商默认尺寸）。
        val outcome = if (first is QwenImageOutcome.Failed &&
            first.error.kind == ImageGenErrorKind.BadRequest &&
            QwenImageCodec.shouldRetryWithoutSize(first.providerMessage)
        ) {
            requestSync(
                config,
                QwenImageCodec.requestBody(model, composedPrompt, prepared.dataUrls, config.effectiveSize, includeSize = false),
            ) ?: return@run ImageGenResult.Failure(timeoutFailure())
        } else {
            first
        }

        when (outcome) {
            is QwenImageOutcome.Failed -> ImageGenResult.Failure(outcome.error)
            is QwenImageOutcome.ImagePayload -> {
                onProgress(PhotoGenProgress.Downloading)
                val inline = QwenImageCodec.inlineImageBytes(outcome.image)
                if (inline != null) {
                    validatedImageResult(inline)
                } else {
                    downloadAndValidateImage(client, outcome.image, config, DOWNLOAD_TIMEOUT_MS)
                }
            }
        }
    }

    /**
     * 单次同步 POST；超时返回 null。
     *
     * 这里**只**设置 Bearer + JSON 头，刻意不设 `X-DashScope-Async`（qwen-image 是同步模型，
     * 带上会被判 `AccessDenied: does not support asynchronous calls`）。
     */
    private suspend fun requestSync(config: ImageGenConfig, body: String): QwenImageOutcome? =
        withTimeoutOrNull(SYNC_TIMEOUT_MS) {
            val response = client.post(ImageGenUrls.qwenImageEndpoint(config.baseUrl)) {
                bearerAuth(config.apiKey.trim())
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            val raw = response.bodyAsText()
            QwenImageCodec.parse(response.status.value, raw)
        }

    private fun timeoutFailure(): ImageGenError =
        ImageGenErrors.timeout("图片生成超时（${SYNC_TIMEOUT_MS / 1000} 秒），请稍后重试")

    override fun cancel() {
        runner.cancel()
    }

    companion object {
        /** 同步接口：实测 8–15s，给 180s 上限覆盖高峰期排队。 */
        const val SYNC_TIMEOUT_MS = 180_000L
        const val DOWNLOAD_TIMEOUT_MS = 60_000L
    }
}

/** qwen 同步响应解析结果。 */
internal sealed class QwenImageOutcome {
    /** `output.choices[0].message.content[].image`（URL；兼容 inline dataURL）。 */
    class ImagePayload(val image: String, val revisedPrompt: String?) : QwenImageOutcome()

    class Failed(val error: ImageGenError, val providerMessage: String = "") : QwenImageOutcome()
}

/** qwen-image-3.0 编解码（纯函数，不触网）。 */
internal object QwenImageCodec {
    const val MODEL = "qwen-image-3.0"

    /**
     * 同步多模态请求体：
     * `{model, input:{messages:[{role:"user", content:[{image},{image},{text}]}]}, parameters:{n:1, size:"768*1024"}}`
     *
     * @param includeSize size 兼容回退时为 false（服务商默认尺寸）
     */
    fun requestBody(
        model: String,
        prompt: String,
        imageDataUrls: List<String>,
        size: String,
        includeSize: Boolean = true,
    ): String = buildJsonObject {
        put("model", model)
        put(
            "input",
            buildJsonObject {
                put(
                    "messages",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("role", "user")
                                put(
                                    "content",
                                    buildJsonArray {
                                        // 图片在前、文本在后（lead 实测通过的顺序；参考图顺序 = [头像, 风格图]）
                                        imageDataUrls.forEach { add(buildJsonObject { put("image", it) }) }
                                        add(buildJsonObject { put("text", prompt.trim()) })
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
        put(
            "parameters",
            buildJsonObject {
                put("n", 1)
                if (includeSize) put("size", DashScopeImageCodec.normalizeSize(size))
            },
        )
    }.toString()

    /** 负面提示折叠（与 OpenAI / 万相 i2i 同一实现，避免未验证字段）。 */
    fun composePrompt(prompt: String, negativeHint: String): String =
        composePromptWithNegative(prompt, negativeHint)

    /** 尺寸/格式预检直接复用万相 i2i 的实现（512–4096px，行为保持一致）。 */
    fun prepareReferences(referenceImages: List<ByteArray>): ReferencePreparation =
        Wan25I2ICodec.prepareReferences(referenceImages)

    /**
     * 响应解析：
     * - 顶层 `{code,message}` 错误体（含 `AccessDenied`）→ 中文错误；
     * - 2xx → `output.choices[0].message.content[]` 取第一个非空 `image`；
     * - 无 image / 无 choices / 非 JSON → 不可解析错误。
     */
    fun parse(status: Int, raw: String): QwenImageOutcome {
        val root = parseJsonObjectOrNull(raw)
        val code = root.stringValue("code")
        val message = root.stringValue("message")
        val providerMessage = listOf(code, message).filter { it.isNotBlank() }.joinToString(" ")

        asyncHeaderHint(providerMessage)?.let { return QwenImageOutcome.Failed(it, providerMessage) }

        val output = root?.get("output").asObject()
        if (status !in 200..299 || (output == null && code.isNotBlank())) {
            return QwenImageOutcome.Failed(ImageGenErrors.fromHttp(status, providerMessage, raw), providerMessage)
        }
        if (root == null || output == null) {
            return QwenImageOutcome.Failed(
                ImageGenErrors.unknown("生图服务返回了无法解析的响应（HTTP $status），请稍后重试"),
                providerMessage,
            )
        }
        val content = output["choices"].asArray()
            ?.firstOrNull()
            .asObject()
            ?.get("message")
            .asObject()
            ?.get("content")
            .asArray()
        if (content == null) {
            return QwenImageOutcome.Failed(
                ImageGenErrors.unknown("生图服务响应缺少 output.choices[0].message.content"),
                providerMessage,
            )
        }
        val image = content.firstNotNullOfOrNull { part ->
            (part as? JsonObject)?.stringValue("image")?.takeIf { it.isNotBlank() }
        }
        if (image == null) {
            return QwenImageOutcome.Failed(
                ImageGenErrors.unknown("生图服务没有返回图片（content[].image 为空）"),
                providerMessage,
            )
        }
        val revisedPrompt = content.firstNotNullOfOrNull { part ->
            (part as? JsonObject)?.stringValue("text")?.takeIf { it.isNotBlank() }
        }
        return QwenImageOutcome.ImagePayload(image, revisedPrompt)
    }

    /** 兼容部分返回把图片内联成 dataURL 的情况；不是 dataURL 返回 null（走下载）。 */
    fun inlineImageBytes(image: String): ByteArray? =
        if (image.trim().startsWith("data:", ignoreCase = true)) decodeBase64Image(image) else null

    /** size 被服务端拒绝（InvalidParameter/unsupported）时才值得去掉 size 重发一次。 */
    fun shouldRetryWithoutSize(providerMessage: String): Boolean {
        val probe = providerMessage.lowercase()
        return probe.contains("size") &&
            (probe.contains("invalid") || probe.contains("unsupported") || probe.contains("not support"))
    }

    /** 误带 `X-DashScope-Async` 时的专属提示：这是配置/实现错误，不是用户 Key 问题。 */
    private fun asyncHeaderHint(providerMessage: String): ImageGenError? =
        if (providerMessage.contains("asynchronous", ignoreCase = true)) {
            ImageGenErrors.badRequest(
                "该生图供应商是同步接口，请求不能携带 X-DashScope-Async 头（请确认没有误用异步网关配置）",
                providerMessage,
            )
        } else {
            null
        }
}