package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.network.createHttpClient
import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenError
import com.rhodes.privatechat.shared.photogen.ImageGenErrors
import com.rhodes.privatechat.shared.photogen.ImageGenGateway
import com.rhodes.privatechat.shared.photogen.ImageGenResult
import com.rhodes.privatechat.shared.photogen.ImageValidator
import com.rhodes.privatechat.shared.photogen.PhotoGenProgress
import com.rhodes.privatechat.shared.photogen.ReferenceImageGenGateway
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

/**
 * 万相图生图（i2i）：`wan2.5-i2i-preview`，双参考图锁身份 + 锁画风。
 *
 * 为什么需要 i2i（0.4.0 方案变更，lead 实测结论）：纯文生图拿不到「绝区零 3D 渲染 / cel-shading」，
 * 也锁不住角色身份；`wan2.5-i2i-preview` + `[角色头像, 风格参考图]` 才能同时得到
 * 身份保留 + ZZZ 画风 + 自拍构图（证据：`screenshots/photo-gen/knock-040-i2i-*.png`）。
 * `wanx2.1-imageedit` 的 description_edit 只会保持原肖像构图，不产出场景自拍，不采用。
 *
 * 协议（与 [DashScopeImageGateway] 同构，只有端点与 body 不同）：
 * 1. `POST https://dashscope.aliyuncs.com/api/v1/services/aigc/image2image/image-synthesis`
 *    头 `Authorization: Bearer <key>` + `X-DashScope-Async: enable`；
 *    体 `{model, input:{prompt, images:[dataURL1, dataURL2]}, parameters:{n:1, size:"768*1024"}}`；
 * 2. `output.task_id` → 每 [POLL_INTERVAL_MS] 秒 `GET /api/v1/tasks/{id}`，总预算 [TOTAL_TIMEOUT_MS]；
 * 3. `SUCCEEDED` → `output.results[0].url` → 下载 → [com.rhodes.privatechat.shared.photogen.validatedImageResult] 校验。
 *
 * 尺寸硬约束（实测）：参考图宽高都必须 ≥ [MIN_REFERENCE_PX] 且 ≤ [MAX_REFERENCE_PX]，
 * 250px 头像会被服务端拒绝（`The height of the image should be between 512 and 4096 pixels`）。
 * 本网关在**提交前**用字节头解析尺寸做预检（不解码像素），不足直接返回「请先放大」的中文错误，
 * 不消耗一次网络请求与配额。
 *
 * 兼容：同时实现 [ImageGenGateway]，因此 `ImageGenGatewayFactory.create()` 的返回类型不变；
 * 只需把 `provider` 改成 [com.rhodes.privatechat.shared.photogen.ImageGenProviders.ALI_WANX_I2I]，
 * 参考图放 `ImageGenConfig.referenceImages`，然后照旧调 `generate(...)` 即可（内部转 i2i）。
 */
class Wan25I2IGateway(
    private val client: HttpClient = createHttpClient(),
) : ImageGenGateway, ReferenceImageGenGateway {

    private val runner = ImageGenTaskRunner()

    /**
     * t2i 入口的兼容实现：i2i 模型必须带参考图，所以这里只做「参考图是否随 config 传入」的分流，
     * 不额外包一层 runner（否则 [generateWithReferences] 里会重复跑批）。
     */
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

        // 参考图预检：尺寸/格式/张数不合格直接失败，不提交任务（省钱也省一次 90 秒等待）。
        val prepared = when (val preparation = Wan25I2ICodec.prepareReferences(referenceImages)) {
            is ReferencePreparation.Invalid -> return@run ImageGenResult.Failure(preparation.error)
            is ReferencePreparation.Ready -> preparation
        }

        val started = TimeSource.Monotonic.markNow()
        onProgress(PhotoGenProgress.Submitted)
        val submitUrl = ImageGenUrls.dashScopeI2iSubmit(config.baseUrl)
        val body = Wan25I2ICodec.submitBody(
            model = config.model.trim().ifBlank { Wan25I2ICodec.MODEL },
            prompt = Wan25I2ICodec.composePrompt(prompt, negativeHint),
            imageDataUrls = prepared.dataUrls,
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
            Wan25I2ICodec.parseSubmit(response.status.value, raw)
        } ?: return@run ImageGenResult.Failure(ImageGenErrors.timeout("提交图生图任务超时，请稍后重试"))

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
                Wan25I2ICodec.parseTask(response.status.value, raw)
            } ?: return@run ImageGenResult.Failure(ImageGenErrors.timeout("查询图生图任务超时，请稍后重试"))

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
            ImageGenErrors.timeout("图生图任务超时（${TOTAL_TIMEOUT_MS / 1000} 秒），请稍后重试"),
        )
    }

    override fun cancel() {
        runner.cancel()
    }

    companion object {
        const val MODEL = "wan2.5-i2i-preview"
        const val SUBMIT_TIMEOUT_MS = 60_000L
        const val POLL_INTERVAL_MS = 2_000L
        const val TOTAL_TIMEOUT_MS = 90_000L
        const val TASK_REQUEST_TIMEOUT_MS = 30_000L
        const val DOWNLOAD_TIMEOUT_MS = 60_000L
    }
}

/** 参考图预检结果：要么可直接提交的 dataURL + 尺寸，要么一个明确的中文错误。 */
internal sealed class ReferencePreparation {
    class Ready(val dataUrls: List<String>, val pixelSizes: List<PixelSize>) : ReferencePreparation()

    class Invalid(val error: ImageGenError) : ReferencePreparation()
}

/** 图片像素尺寸（只从文件头解析，不解码像素）。 */
internal data class PixelSize(val width: Int, val height: Int) {
    override fun toString(): String = "${width}x$height"
}

/**
 * 从 PNG/JPEG/WEBP 文件头解析宽高（commonMain 无图像解码库，属于字节级解析）。
 *
 * 只支持生图链路里会出现的三种格式（与 [ImageValidator] 的魔数白名单一致）；
 * 解析失败返回 null，由调用方转成「尺寸无法解析」的可展示错误。
 */
internal object ImageDimensions {

    fun of(bytes: ByteArray): PixelSize? = pngSize(bytes) ?: jpegSize(bytes) ?: webpSize(bytes)

    /** PNG：8 字节签名 + 长度(4) + "IHDR"(4) + 宽(4 BE) + 高(4 BE)。 */
    private fun pngSize(bytes: ByteArray): PixelSize? {
        if (bytes.size < 24) return null
        if (u8(bytes, 0) != 0x89 || u8(bytes, 1) != 0x50 || u8(bytes, 2) != 0x4E || u8(bytes, 3) != 0x47) return null
        if (u8(bytes, 12) != 0x49 || u8(bytes, 13) != 0x48 || u8(bytes, 14) != 0x44 || u8(bytes, 15) != 0x52) return null
        val width = be32(bytes, 16)
        val height = be32(bytes, 20)
        return if (width > 0 && height > 0) PixelSize(width, height) else null
    }

    /** JPEG：从 SOI 起逐段跳，遇到 SOFn（排除 DHT/JPG/DAC）取 精度(1)+高(2 BE)+宽(2 BE)。 */
    private fun jpegSize(bytes: ByteArray): PixelSize? {
        if (bytes.size < 4 || u8(bytes, 0) != 0xFF || u8(bytes, 1) != 0xD8) return null
        var index = 2
        while (index + 4 <= bytes.size) {
            if (u8(bytes, index) != 0xFF) return null
            val marker = u8(bytes, index + 1)
            // 无长度段：TEM(01)、RSTn(D0-D7)、SOI(D8)
            if (marker == 0x01 || marker == 0xD8 || marker in 0xD0..0xD7) {
                index += 2
                continue
            }
            val length = be16(bytes, index + 2)
            if (length < 2) return null
            val isStartOfFrame = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isStartOfFrame) {
                if (index + 9 > bytes.size) return null
                val height = be16(bytes, index + 5)
                val width = be16(bytes, index + 7)
                return if (width > 0 && height > 0) PixelSize(width, height) else null
            }
            index += 2 + length
        }
        return null
    }

    /** WEBP：RIFF/WEBP 容器 + 首个 chunk（VP8X 扩展 / VP8L 无损 / VP8 有损）。 */
    private fun webpSize(bytes: ByteArray): PixelSize? {
        if (bytes.size < 25) return null
        if (u8(bytes, 0) != 0x52 || u8(bytes, 1) != 0x49 || u8(bytes, 2) != 0x46 || u8(bytes, 3) != 0x46) return null
        if (u8(bytes, 8) != 0x57 || u8(bytes, 9) != 0x45 || u8(bytes, 10) != 0x42 || u8(bytes, 11) != 0x50) return null
        val fourCc = bytes.copyOfRange(12, 16).decodeToString()
        return when (fourCc) {
            "VP8X" -> {
                if (bytes.size < 30) return null
                val width = 1 + le24(bytes, 24)
                val height = 1 + le24(bytes, 27)
                if (width > 0 && height > 0) PixelSize(width, height) else null
            }
            "VP8L" -> {
                if (bytes.size < 25 || u8(bytes, 20) != 0x2F) return null
                val bits = le32(bytes, 21)
                val width = 1 + (bits and 0x3FFF)
                val height = 1 + ((bits ushr 14) and 0x3FFF)
                if (width > 0 && height > 0) PixelSize(width, height) else null
            }
            "VP8 " -> {
                if (bytes.size < 30) return null
                // 帧标签(3) + 起始码 9D 01 2A + 宽(2 LE, 低 14 位) + 高(2 LE, 低 14 位)
                if (u8(bytes, 23) != 0x9D || u8(bytes, 24) != 0x01 || u8(bytes, 25) != 0x2A) return null
                val width = le16(bytes, 26) and 0x3FFF
                val height = le16(bytes, 28) and 0x3FFF
                if (width > 0 && height > 0) PixelSize(width, height) else null
            }
            else -> null
        }
    }

    private fun u8(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xFF

    private fun be16(bytes: ByteArray, index: Int): Int = (u8(bytes, index) shl 8) or u8(bytes, index + 1)

    private fun be32(bytes: ByteArray, index: Int): Int =
        (u8(bytes, index) shl 24) or (u8(bytes, index + 1) shl 16) or (u8(bytes, index + 2) shl 8) or u8(bytes, index + 3)

    private fun le16(bytes: ByteArray, index: Int): Int = u8(bytes, index) or (u8(bytes, index + 1) shl 8)

    private fun le24(bytes: ByteArray, index: Int): Int =
        u8(bytes, index) or (u8(bytes, index + 1) shl 8) or (u8(bytes, index + 2) shl 16)

    private fun le32(bytes: ByteArray, index: Int): Int =
        u8(bytes, index) or (u8(bytes, index + 1) shl 8) or (u8(bytes, index + 2) shl 16) or (u8(bytes, index + 3) shl 24)
}

/**
 * wan2.5-i2i-preview 编解码（纯函数，不触网）。
 *
 * 异步任务状态解析复用 [DashScopeImageCodec]（DashScope 任务协议与 t2i 完全一致），
 * 这里只额外做两件事：构造带 `input.images` 的提交体、把参考图尺寸/格式预检成可展示错误。
 */
internal object Wan25I2ICodec {
    const val MODEL = "wan2.5-i2i-preview"

    /** 参考图宽高下限（实测：250px 头像会被服务端拒绝）。 */
    const val MIN_REFERENCE_PX = 512

    /** 参考图宽高上限（服务商报错文案：between 512 and 4096 pixels）。 */
    const val MAX_REFERENCE_PX = 4096

    /** 参考图张数上限（实测双图最优：头像 + 风格图；留 3 给后续「多角度」探索）。 */
    const val MAX_REFERENCES = 3

    /** 提交体：`{model, input:{prompt, images:[dataURL...]}, parameters:{n:1, size:"768*1024"}}`。 */
    fun submitBody(model: String, prompt: String, imageDataUrls: List<String>, size: String): String =
        buildJsonObject {
            put("model", model)
            put(
                "input",
                buildJsonObject {
                    put("prompt", prompt.trim())
                    put("images", buildJsonArray { imageDataUrls.forEach { add(JsonPrimitive(it)) } })
                },
            )
            put(
                "parameters",
                buildJsonObject {
                    put("n", 1)
                    put("size", DashScopeImageCodec.normalizeSize(size))
                },
            )
        }.toString()

    /**
     * i2i 提交体只带 `input.prompt`（lead 实测的最小可用字段集，未验证 `negative_prompt` 支持），
     * 因此负面提示与 OpenAI 兼容路径一样折叠进 prompt，避免发送未验证字段导致 400。
     */
    fun composePrompt(prompt: String, negativeHint: String): String =
        composePromptWithNegative(prompt, negativeHint)

    /**
     * 参考图预检（提交前）：张数、空字节、格式（PNG/JPEG/WEBP 魔数）、尺寸区间。
     *
     * 尺寸解析只看文件头（[ImageDimensions]），不解码像素；不足 512px 时明确提示「先放大」。
     */
    fun prepareReferences(referenceImages: List<ByteArray>): ReferencePreparation {
        if (referenceImages.isEmpty()) return ReferencePreparation.Invalid(ImageGenErrors.missingReferences())
        if (referenceImages.size > MAX_REFERENCES) {
            return ReferencePreparation.Invalid(ImageGenErrors.referenceTooLargeCount(referenceImages.size, MAX_REFERENCES))
        }
        val dataUrls = ArrayList<String>(referenceImages.size)
        val sizes = ArrayList<PixelSize>(referenceImages.size)
        referenceImages.forEachIndexed { index, bytes ->
            val position = index + 1
            if (bytes.isEmpty()) {
                return ReferencePreparation.Invalid(ImageGenErrors.badRequest("第 $position 张参考图内容为空"))
            }
            val mime = ImageValidator.detectMime(bytes)
                ?: return ReferencePreparation.Invalid(
                    ImageGenErrors.badRequest("第 $position 张参考图不是可识别的 PNG/JPEG/WEBP 图片"),
                )
            val size = ImageDimensions.of(bytes)
                ?: return ReferencePreparation.Invalid(
                    ImageGenErrors.badRequest("第 $position 张参考图的尺寸无法解析，请换一张图片"),
                )
            if (size.width < MIN_REFERENCE_PX || size.height < MIN_REFERENCE_PX ||
                size.width > MAX_REFERENCE_PX || size.height > MAX_REFERENCE_PX
            ) {
                return ReferencePreparation.Invalid(
                    ImageGenErrors.referenceSizeOutOfRange(
                        position, size.width, size.height, MIN_REFERENCE_PX, MAX_REFERENCE_PX,
                    ),
                )
            }
            dataUrls += dataUrl(mime, bytes)
            sizes += size
        }
        return ReferencePreparation.Ready(dataUrls, sizes)
    }

    /** `data:image/png;base64,…`（DashScope i2i 只接受 dataURL 或公网 URL，本地字节必须内联）。 */
    @OptIn(ExperimentalEncodingApi::class)
    fun dataUrl(mime: String, bytes: ByteArray): String = "data:$mime;base64," + Base64.encode(bytes)

    /** 提交响应：复用 t2i 的任务协议解析，并把「尺寸超范围」的英文报错转成中文可操作提示。 */
    fun parseSubmit(status: Int, raw: String): DashScopeSubmitOutcome {
        val outcome = DashScopeImageCodec.parseSubmit(status, raw)
        val translated = sizeRangeError(raw) ?: return outcome
        return if (outcome is DashScopeSubmitOutcome.Accepted) outcome else DashScopeSubmitOutcome.Failed(translated)
    }

    /** 任务轮询响应：SUCCEEDED / PENDING·RUNNING / FAILED（含 `DataInspectionFailed` 内容审核）。 */
    fun parseTask(status: Int, raw: String): DashScopeTaskOutcome {
        val outcome = DashScopeImageCodec.parseTask(status, raw)
        val translated = sizeRangeError(raw) ?: return outcome
        return if (outcome is DashScopeTaskOutcome.Succeeded) outcome else DashScopeTaskOutcome.Failed(translated)
    }

    /** 服务端尺寸报错文案 → 中文；其它错误交给 [ImageGenErrors] 的统一映射。 */
    private fun sizeRangeError(raw: String): ImageGenError? =
        if (raw.contains("between 512 and 4096", ignoreCase = true)) {
            ImageGenErrors.badRequest(
                "参考图尺寸不符合服务商要求（宽高需在 512–4096px 之间），请先放大参考图再重试",
                "between 512 and 4096 pixels",
            )
        } else {
            null
        }
}