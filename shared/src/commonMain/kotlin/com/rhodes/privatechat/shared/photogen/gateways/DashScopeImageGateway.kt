package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.network.createHttpClient
import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenError
import com.rhodes.privatechat.shared.photogen.ImageGenErrors
import com.rhodes.privatechat.shared.photogen.ImageGenGateway
import com.rhodes.privatechat.shared.photogen.ImageGenResult
import com.rhodes.privatechat.shared.photogen.PhotoGenProgress
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

/**
 * 阿里云百炼 · 万相（DashScope）异步生图适配。
 *
 * 协议（与 OpenAI 同步接口不同，必须两段式）：
 * 1. `POST https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis`
 *    头 `Authorization: Bearer <key>` + `X-DashScope-Async: enable`；
 *    体 `{model, input:{prompt, negative_prompt}, parameters:{size, n:1}}`；
 * 2. 拿 `output.task_id` → 每 [POLL_INTERVAL_MS] 秒 `GET /api/v1/tasks/{task_id}`，
 *    总预算 [TOTAL_TIMEOUT_MS]；`output.task_status` ∈ PENDING/RUNNING/SUCCEEDED/FAILED；
 * 3. SUCCEEDED 取 `output.results[0].url` 再下载 → [downloadAndValidateImage] 校验。
 *
 * 尺寸格式坑：设置里的人读格式是 `768x1024`（计划书 §4.2），而 DashScope 参数用 `768*1024`，
 * 所以提交前统一由 [DashScopeImageCodec.normalizeSize] 归一（`x`/`×` → `*`）。
 */
class DashScopeImageGateway(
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

        // 预算从「提交」开始算：提交慢时轮询窗口相应缩小，保证用户侧总等待 ≤ 90 秒。
        val started = TimeSource.Monotonic.markNow()
        onProgress(PhotoGenProgress.Submitted)
        val submitUrl = ImageGenUrls.dashScopeSubmit(config.baseUrl)
        val body = DashScopeImageCodec.submitBody(
            model = config.model.trim(),
            prompt = prompt,
            negativeHint = negativeHint,
            size = config.effectiveSize,
        )
        val submitted = withTimeoutOrNull(SUBMIT_TIMEOUT_MS) {
            val response = client.post(submitUrl) {
                bearerAuth(config.apiKey.trim())
                header("X-DashScope-Async", "enable")
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            val raw = response.bodyAsText()
            DashScopeImageCodec.parseSubmit(response.status.value, raw)
        } ?: return@run ImageGenResult.Failure(ImageGenErrors.timeout("提交生图任务超时，请稍后重试"))

        val taskId = when (submitted) {
            is DashScopeSubmitOutcome.Failed -> return@run ImageGenResult.Failure(submitted.error)
            is DashScopeSubmitOutcome.Accepted -> submitted.taskId
        }

        var attempt = 0
        while (started.elapsedNow().inWholeMilliseconds < TOTAL_TIMEOUT_MS) {
            delay(POLL_INTERVAL_MS)
            attempt += 1
            onProgress(PhotoGenProgress.Polling(attempt))
            val outcome = withTimeoutOrNull(TASK_REQUEST_TIMEOUT_MS) {
                val response = client.get(ImageGenUrls.dashScopeTask(config.baseUrl, taskId)) {
                    bearerAuth(config.apiKey.trim())
                }
                val raw = response.bodyAsText()
                DashScopeImageCodec.parseTask(response.status.value, raw)
            } ?: return@run ImageGenResult.Failure(ImageGenErrors.timeout("查询生图任务超时，请稍后重试"))

            when (outcome) {
                is DashScopeTaskOutcome.Failed -> return@run ImageGenResult.Failure(outcome.error)
                is DashScopeTaskOutcome.Succeeded -> {
                    onProgress(PhotoGenProgress.Downloading)
                    return@run downloadAndValidateImage(client, outcome.url, config, DOWNLOAD_TIMEOUT_MS)
                }
                is DashScopeTaskOutcome.Pending -> Unit // 继续轮询
            }
        }
        ImageGenResult.Failure(
            ImageGenErrors.timeout("生图任务超时（${TOTAL_TIMEOUT_MS / 1000} 秒），请稍后重试"),
        )
    }

    override fun cancel() {
        runner.cancel()
    }

    companion object {
        const val SUBMIT_TIMEOUT_MS = 60_000L
        const val POLL_INTERVAL_MS = 2_000L
        const val TOTAL_TIMEOUT_MS = 90_000L
        const val TASK_REQUEST_TIMEOUT_MS = 30_000L
        const val DOWNLOAD_TIMEOUT_MS = 60_000L
    }
}

internal sealed class DashScopeSubmitOutcome {
    class Accepted(val taskId: String, val taskStatus: String) : DashScopeSubmitOutcome()

    class Failed(val error: ImageGenError) : DashScopeSubmitOutcome()
}

internal sealed class DashScopeTaskOutcome {
    class Succeeded(val url: String) : DashScopeTaskOutcome()

    class Pending(val taskStatus: String) : DashScopeTaskOutcome()

    class Failed(val error: ImageGenError) : DashScopeTaskOutcome()
}

/** 纯函数编解码器（不触网），commonTest 覆盖提交/轮询/失败的每个分支。 */
internal object DashScopeImageCodec {
    const val STATUS_PENDING = "PENDING"
    const val STATUS_RUNNING = "RUNNING"
    const val STATUS_SUCCEEDED = "SUCCEEDED"
    const val STATUS_FAILED = "FAILED"
    const val STATUS_CANCELED = "CANCELED"
    const val STATUS_CANCELLED = "CANCELLED"
    const val STATUS_UNKNOWN = "UNKNOWN"

    /** 提交体：`{model, input:{prompt, negative_prompt}, parameters:{size, n:1}}`。 */
    fun submitBody(model: String, prompt: String, negativeHint: String, size: String): String = buildJsonObject {
        put("model", model)
        put(
            "input",
            buildJsonObject {
                put("prompt", prompt.trim())
                if (negativeHint.isNotBlank()) put("negative_prompt", negativeHint.trim())
            },
        )
        put(
            "parameters",
            buildJsonObject {
                put("size", normalizeSize(size))
                put("n", 1)
            },
        )
    }.toString()

    /** `768x1024` / `768×1024` → `768*1024`（DashScope 用星号；已是星号则原样）。 */
    fun normalizeSize(size: String): String = size.trim()
        .replace('x', '*')
        .replace('X', '*')
        .replace('×', '*')

    /** 提交响应：`output.task_id` + `output.task_status`；失败（含 200 里的 FAILED）走错误映射。 */
    fun parseSubmit(status: Int, raw: String): DashScopeSubmitOutcome {
        val root = parseJsonObjectOrNull(raw)
        if (status !in 200..299) return DashScopeSubmitOutcome.Failed(dashScopeError(status, root, raw))
        if (root == null) {
            return DashScopeSubmitOutcome.Failed(
                ImageGenErrors.unknown("提交生图任务返回了无法解析的响应（HTTP $status）"),
            )
        }
        val output = root["output"].asObject()
            ?: return DashScopeSubmitOutcome.Failed(dashScopeError(status, root, raw))
        val taskStatus = output.stringValue("task_status").uppercase()
        if (taskStatus == STATUS_FAILED) return DashScopeSubmitOutcome.Failed(dashScopeError(status, root, raw))
        val taskId = output.stringValue("task_id")
        if (taskId.isBlank()) {
            return DashScopeSubmitOutcome.Failed(
                ImageGenErrors.unknown("生图任务没有返回 task_id（task_status=${taskStatus.ifBlank { STATUS_PENDING }}）"),
            )
        }
        return DashScopeSubmitOutcome.Accepted(taskId, taskStatus.ifBlank { STATUS_PENDING })
    }

    /** 轮询响应：SUCCEEDED 取 `output.results[0].url`；FAILED 映射；其余视为仍在进行。 */
    fun parseTask(status: Int, raw: String): DashScopeTaskOutcome {
        val root = parseJsonObjectOrNull(raw)
        if (status !in 200..299) return DashScopeTaskOutcome.Failed(dashScopeError(status, root, raw))
        if (root == null) {
            return DashScopeTaskOutcome.Failed(
                ImageGenErrors.unknown("查询生图任务返回了无法解析的响应（HTTP $status）"),
            )
        }
        val output = root["output"].asObject()
            ?: return DashScopeTaskOutcome.Failed(dashScopeError(status, root, raw))
        val taskStatus = output.stringValue("task_status").uppercase()
        return when (taskStatus) {
            STATUS_SUCCEEDED -> {
                val url = output["results"].asArray()?.firstOrNull().asObject().stringValue("url")
                if (url.isBlank()) {
                    DashScopeTaskOutcome.Failed(ImageGenErrors.unknown("生图任务已完成但没有返回图片地址，请重试"))
                } else {
                    DashScopeTaskOutcome.Succeeded(url)
                }
            }
            STATUS_FAILED -> DashScopeTaskOutcome.Failed(dashScopeError(status, root, raw))
            STATUS_CANCELED, STATUS_CANCELLED, STATUS_UNKNOWN ->
                DashScopeTaskOutcome.Failed(ImageGenErrors.unknown("生图任务被服务商取消或状态异常（$taskStatus）"))
            STATUS_PENDING, STATUS_RUNNING, "" ->
                DashScopeTaskOutcome.Pending(taskStatus.ifBlank { STATUS_PENDING })
            // 未见过的新中间态当作「仍在排队」，由 90 秒总预算兜底，避免误报失败。
            else -> DashScopeTaskOutcome.Pending(taskStatus)
        }
    }

    /**
     * DashScope 错误体有两种形态：顶层 `{code, message}`，或 `output` 内/`output.results[0]` 内
     * （任务失败时常见 `DataInspectionFailed`，属内容审核而不是参数错误）。
     */
    private fun dashScopeError(status: Int, root: JsonObject?, raw: String): ImageGenError {
        val output = root?.get("output").asObject()
        val firstResult = output?.get("results").asArray()?.firstOrNull().asObject()
        val code = root.stringValue("code")
            .ifBlank { output.stringValue("code") }
            .ifBlank { firstResult.stringValue("code") }
        val message = root.stringValue("message")
            .ifBlank { output.stringValue("message") }
            .ifBlank { firstResult.stringValue("message") }
        val providerMessage = listOf(code, message).filter { it.isNotBlank() }.joinToString(" ")
        return ImageGenErrors.fromHttp(status, providerMessage, raw)
    }
}