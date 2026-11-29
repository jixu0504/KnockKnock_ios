package com.rhodes.privatechat.shared.photogen

/**
 * 生图结果校验（计划书 §4.1 第 4 条 / §2.1 步骤 c）。
 *
 * 只做字节级检查，**不引入图像解码库**（commonMain 里没有 Bitmap/BitmapFactory）：
 * - 非空、≤4MB（服务商偶尔返回整页错误或超大图，落盘前就挡掉）；
 * - 魔数识别 PNG / JPEG / WEBP（来源是三家生图端点，不会出现 GIF/HEIC）；
 * - 拒绝 HTML / JSON 错误页（CDN 或网关把 502 当 200 返回时会命中）。
 *
 * 尺寸/NSFW 像素级判断不在这里做（P4 再议），本类只保证「字节确实是一张图」。
 */

/** 校验失败原因；gateway 依此映射成 [ImageGenErrorKind]。 */
enum class ImageInvalidReason {
    /** 0 字节或点开才发现的空文件。 */
    Empty,

    /** 超过 [ImageValidator.MAX_BYTES]。 */
    TooLarge,

    /** HTML / JSON 错误页（`<html`、`<!doctype html`、`{"error`、`{"code`…）。 */
    ErrorPage,

    /** 魔数不是 PNG/JPEG/WEBP。 */
    UnknownFormat,
}

/** 已校验通过的图片；`ext` 为落盘推荐扩展名（与 MediaRepository 的 `jpg/png/webp` 口径一致）。 */
class ValidatedImage(val bytes: ByteArray, val mime: String, val ext: String) {
    val sizeBytes: Int get() = bytes.size

    override fun equals(other: Any?): Boolean =
        other is ValidatedImage && mime == other.mime && ext == other.ext && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = (bytes.contentHashCode() * 31 + mime.hashCode()) * 31 + ext.hashCode()

    override fun toString(): String = "ValidatedImage(mime=$mime, ext=$ext, sizeBytes=$sizeBytes)"
}

sealed class ImageValidationResult {
    class Valid(val image: ValidatedImage) : ImageValidationResult() {
        override fun toString(): String = "ImageValidationResult.Valid(${image})"
    }

    data class Invalid(val reason: ImageInvalidReason, val message: String) : ImageValidationResult()
}

/** 无状态校验器；纯函数，可在 commonTest 里直接断言。 */
object ImageValidator {
    /** 上限 4MB（字节）。 */
    const val MAX_BYTES: Int = 4 * 1024 * 1024

    /** 只看头部即可判断格式/错误页，避免把 4MB 全解码成字符串。 */
    private const val HEAD_PROBE_BYTES = 512

    fun validate(bytes: ByteArray): ImageValidationResult {
        if (bytes.isEmpty()) {
            return ImageValidationResult.Invalid(ImageInvalidReason.Empty, "生图服务返回了空内容")
        }
        if (bytes.size > MAX_BYTES) {
            return ImageValidationResult.Invalid(
                ImageInvalidReason.TooLarge,
                "生成图片超过 4MB 上限（实际 ${bytes.size} 字节）",
            )
        }
        if (looksLikeErrorPage(bytes)) {
            return ImageValidationResult.Invalid(
                ImageInvalidReason.ErrorPage,
                "生图服务返回了错误页而不是图片",
            )
        }
        val mime = detectMime(bytes)
            ?: return ImageValidationResult.Invalid(
                ImageInvalidReason.UnknownFormat,
                "生成结果不是可识别的 PNG/JPEG/WEBP 图片",
            )
        val ext = when (mime) {
            MIME_PNG -> "png"
            MIME_JPEG -> "jpg"
            MIME_WEBP -> "webp"
            else -> return ImageValidationResult.Invalid(
                ImageInvalidReason.UnknownFormat,
                "生成结果不是可识别的 PNG/JPEG/WEBP 图片",
            )
        }
        return ImageValidationResult.Valid(ValidatedImage(bytes, mime, ext))
    }

    /** 魔数识别（只认三家生图端点可能返回的格式）；无法识别返回 null。 */
    fun detectMime(bytes: ByteArray): String? = when {
        isPng(bytes) -> MIME_PNG
        isJpeg(bytes) -> MIME_JPEG
        isWebp(bytes) -> MIME_WEBP
        else -> null
    }

    const val MIME_PNG = "image/png"
    const val MIME_JPEG = "image/jpeg"
    const val MIME_WEBP = "image/webp"

    private fun isPng(bytes: ByteArray): Boolean =
        bytes.size >= PNG_MAGIC.size && PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }

    private fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()

    private fun isWebp(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()

    /**
     * HTML/JSON 错误页判定：真实 PNG/JPEG/WEBP 的头部字节不可能以 `{`、`[`、`<` 当可见首字符，
     * 而网关错误页、Cloudflare 拦截页、DashScope 的 JSON 错误体都会。
     */
    private fun looksLikeErrorPage(bytes: ByteArray): Boolean {
        val head = bytes.copyOfRange(0, minOf(bytes.size, HEAD_PROBE_BYTES)).decodeToString()
        val probe = head.trimStart().lowercase()
        if (probe.startsWith("<")) return true
        if (probe.startsWith("{") || probe.startsWith("[")) return true
        return probe.contains("<html") || probe.contains("<!doctype html") || probe.contains("<head") ||
            probe.contains("<?xml") || probe.contains("\"error\"") || probe.contains("\"code\":")
    }

    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
}

/** 校验失败 → 可展示错误：错误页/空体属于传输层问题（可重试），超限是参数问题（不可重试）。 */
internal fun ImageValidationResult.Invalid.toImageGenError(): ImageGenError = when (reason) {
    ImageInvalidReason.Empty -> ImageGenErrors.network("生图服务返回了空内容，请稍后重试")
    ImageInvalidReason.TooLarge -> ImageGenErrors.badRequest("生成图片超过 4MB 上限，请调小尺寸后重试")
    ImageInvalidReason.ErrorPage -> ImageGenErrors.network("生图服务返回了错误页而不是图片，请稍后重试")
    ImageInvalidReason.UnknownFormat -> ImageGenErrors.unknown("生成结果不是可识别的图片，请重试")
}

/** 字节 → [ImageGenResult] 的唯一出口：保证 `Success` 一定是校验过的图片。 */
internal fun validatedImageResult(bytes: ByteArray): ImageGenResult =
    when (val result = ImageValidator.validate(bytes)) {
        is ImageValidationResult.Valid -> ImageGenResult.Success(result.image.bytes, result.image.mime)
        is ImageValidationResult.Invalid -> ImageGenResult.Failure(result.toImageGenError())
    }