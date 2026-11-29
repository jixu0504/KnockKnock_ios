package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.network.createHttpClient
import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenError
import com.rhodes.privatechat.shared.photogen.ImageGenErrorKind
import com.rhodes.privatechat.shared.photogen.ImageGenErrors
import com.rhodes.privatechat.shared.photogen.ImageGenGateway
import com.rhodes.privatechat.shared.photogen.ImageGenResult
import com.rhodes.privatechat.shared.photogen.PhotoGenProgress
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * OpenAI Images 协议适配：`POST {baseUrl}/images/generations`。
 *
 * 一家实现覆盖三家供应商（计划书 §4.1 `CustomImageGateway` 合并进本类）：
 * - `openai`：`https://api.openai.com/v1` + `gpt-image-1`（`response_format=b64_json`）；
 * - `siliconflow`：`https://api.siliconflow.cn/v1` + `Kwai-Kolors/Kolors` 等；
 * - `custom`：任何同协议自建端点（Ollama 网关、OneAPI、国内中转等）。
 *
 * 协议要点：
 * - 鉴权 `Authorization: Bearer <key>`；
 * - 请求体固定 `{model, prompt, size, n:1, response_format:"b64_json"}`；
 * - 响应优先 `data[0].b64_json`（少一次下载），退化时取 `data[0].url` 二次下载；
 * - 错误体读 `error.message`（也兼容 `message` / `detail` 平铺写法）。
 *
 * 负面提示：OpenAI 协议没有 `negative_prompt` 字段，[OpenAIImagesCodec.composePrompt]
 * 会把 [negativeHint] 折叠进 prompt；万相 gateway 走原生 `input.negative_prompt`。
 */
class OpenAIImagesGateway(
    private val client: HttpClient = createHttpClient(),
) : ImageGenGateway {

    private val runner = ImageGenTaskRunner()

    override suspend fun generate(
        config: ImageGenConfig,
        prompt: String,
        negativeHint: String,
        onProgress: (PhotoGenProgress) -> Unit,
    ): ImageGenResult = runner.run {
        if (!config.configured) return@run ImageGenResult.Failure(ImageGenErrors.notConfigured())
        if (prompt.isBlank()) return@run ImageGenResult.Failure(ImageGenErrors.badRequest("照片提示词为空，无法生成"))

        onProgress(PhotoGenProgress.Submitted)
        val composedPrompt = OpenAIImagesCodec.composePrompt(prompt, negativeHint)
        val first = postGenerations(
            config,
            OpenAIImagesCodec.requestBody(config.model.trim(), composedPrompt, config.effectiveSize, includeResponseFormat = true),
        ) ?: return@run ImageGenResult.Failure(timeoutFailure())

        // gpt-image-1 官方接口不支持 response_format（默认就是 b64_json）。服务商明确抱怨该参数时
        // 去掉字段重发一次；其余 400（尺寸/参数/内容）不重发，避免重复烧配额。
        val outcome = if (first is OpenAiParseOutcome.Failed &&
            first.error.kind == ImageGenErrorKind.BadRequest &&
            OpenAIImagesCodec.shouldRetryWithoutResponseFormat(first.providerMessage)
        ) {
            postGenerations(
                config,
                OpenAIImagesCodec.requestBody(config.model.trim(), composedPrompt, config.effectiveSize, includeResponseFormat = false),
            ) ?: return@run ImageGenResult.Failure(timeoutFailure())
        } else {
            first
        }

        when (outcome) {
            is OpenAiParseOutcome.Failed -> ImageGenResult.Failure(outcome.error)
            is OpenAiParseOutcome.Images -> {
                onProgress(PhotoGenProgress.Downloading)
                val base64 = outcome.base64
                if (base64 != null) {
                    val bytes = decodeBase64Image(base64)
                        ?: return@run ImageGenResult.Failure(
                            ImageGenErrors.unknown("生图服务返回的 Base64 图片数据无法解码，请重试"),
                        )
                    validatedImageResult(bytes)
                } else {
                    downloadAndValidateImage(client, outcome.url.orEmpty(), config, DOWNLOAD_TIMEOUT_MS)
                }
            }
        }
    }

    /** 单次 POST；超时返回 null（由调用方转成可重试 Timeout 错误）。 */
    private suspend fun postGenerations(config: ImageGenConfig, body: String): OpenAiParseOutcome? =
        withTimeoutOrNull(GENERATE_TIMEOUT_MS) {
            val response = client.post(ImageGenUrls.openAiGenerations(config.baseUrl, config.provider)) {
                bearerAuth(config.apiKey.trim())
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            val raw = response.bodyAsText()
            OpenAIImagesCodec.parse(response.status.value, raw)
        }

    private fun timeoutFailure(): ImageGenError =
        ImageGenErrors.timeout("生图请求超时（${GENERATE_TIMEOUT_MS / 1000} 秒），请稍后重试")

    override fun cancel() {
        runner.cancel()
    }

    companion object {
        const val GENERATE_TIMEOUT_MS = 120_000L
        const val DOWNLOAD_TIMEOUT_MS = 60_000L
    }
}

/** 解析结果：成功拿到 b64 或 url，二选一（两者都有时优先 b64）。 */
internal sealed class OpenAiParseOutcome {
    class Images(val base64: String?, val url: String?, val revisedPrompt: String?) : OpenAiParseOutcome()

    class Failed(val error: ImageGenError, val providerMessage: String = "") : OpenAiParseOutcome()
}

/** 纯函数编解码器（不触网），commonTest 直接覆盖请求体与全部响应分支。 */
internal object OpenAIImagesCodec {
    const val RESPONSE_FORMAT_B64 = "b64_json"

    /**
     * 请求体（字段顺序固定，便于日志与单测断言）。
     *
     * @param includeResponseFormat 仅 gpt-image-1 兼容回退时置 false（该模型默认返回 b64_json）
     */
    fun requestBody(model: String, prompt: String, size: String, includeResponseFormat: Boolean = true): String =
        buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            put("size", size)
            put("n", 1)
            if (includeResponseFormat) put("response_format", RESPONSE_FORMAT_B64)
        }.toString()

    /** 服务商明确不接受 `response_format` 时才值得去掉字段重发（避免把正常 400 重试一遍）。 */
    fun shouldRetryWithoutResponseFormat(providerMessage: String): Boolean {
        val probe = providerMessage.lowercase()
        return probe.contains("response_format") || probe.contains("response format")
    }

    /** 负面提示折叠：模型看到的是同一段 prompt，负面约束显式标注，避免与正向描述语义打架。 */
    fun composePrompt(prompt: String, negativeHint: String): String =
        composePromptWithNegative(prompt, negativeHint)

    /**
     * 响应解析：
     * - `error` 节点（含 HTTP 200 却返回错误体的兼容端点）→ 错误映射；
     * - 非 2xx → 错误映射；
     * - 2xx 但无 `data[0]` / 无 b64 且无 url → 不可解析错误。
     */
    fun parse(status: Int, raw: String): OpenAiParseOutcome {
        val root = parseJsonObjectOrNull(raw)
        val providerMessage = providerMessageOf(root)
        if (root?.get("error") != null) {
            return OpenAiParseOutcome.Failed(ImageGenErrors.fromHttp(status, providerMessage, raw), providerMessage)
        }
        if (status !in 200..299) {
            return OpenAiParseOutcome.Failed(ImageGenErrors.fromHttp(status, providerMessage, raw), providerMessage)
        }
        if (root == null) {
            return OpenAiParseOutcome.Failed(
                ImageGenErrors.unknown("生图服务返回了无法解析的响应（HTTP $status），请稍后重试"),
                providerMessage,
            )
        }
        val first = root["data"].asArray()?.firstOrNull().asObject()
            ?: return OpenAiParseOutcome.Failed(ImageGenErrors.unknown("生图服务响应缺少 data[0]（HTTP $status）"))
        val base64 = first.stringValue("b64_json").takeIf { it.isNotBlank() }
        val url = first.stringValue("url").takeIf { it.isNotBlank() }
        if (base64 == null && url == null) {
            return OpenAiParseOutcome.Failed(
                ImageGenErrors.unknown("生图服务没有返回图片数据（b64_json 与 url 均为空）"),
            )
        }
        return OpenAiParseOutcome.Images(base64, url, first.stringValue("revised_prompt").takeIf { it.isNotBlank() })
    }

    /** 服务商文案：`error.message` / `error.code` / 平铺 `message` / `detail`（顺序即优先级）。 */
    fun providerMessageOf(root: JsonObject?): String {
        val error = root?.get("error")
        val fromError = when (error) {
            is JsonObject -> error.stringValue("message").ifBlank { error.stringValue("code") }
            is JsonPrimitive -> error.contentOrNull.orEmpty()
            else -> ""
        }
        return fromError.ifBlank { root.stringValue("message") }.ifBlank { root.stringValue("detail") }
    }
}