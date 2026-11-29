package com.rhodes.privatechat.shared.photogen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 生图结果校验（P1 交付 4）：字节层面拒掉空体、超限、HTML/JSON 错误页、非 PNG/JPEG/WEBP。
 * 用「魔数 + 结构」构造样本，不解码像素（与实现同口径）。
 */
class ImageGenValidatorTest {

    @Test
    fun acceptsPngJpegWebpByMagic() {
        val png = ImageValidator.validate(pngBytes())
        assertTrue(png is ImageValidationResult.Valid)
        assertEquals(ImageValidator.MIME_PNG, (png as ImageValidationResult.Valid).image.mime)
        assertEquals("png", png.image.ext)

        val jpeg = ImageValidator.validate(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
        assertTrue(jpeg is ImageValidationResult.Valid)
        assertEquals(ImageValidator.MIME_JPEG, (jpeg as ImageValidationResult.Valid).image.mime)
        assertEquals("jpg", jpeg.image.ext, "落盘扩展名沿用 MediaRepository 的 jpg 口径")

        val webp = ImageValidator.validate(webpBytes())
        assertTrue(webp is ImageValidationResult.Valid)
        assertEquals(ImageValidator.MIME_WEBP, (webp as ImageValidationResult.Valid).image.mime)
        assertEquals("webp", webp.image.ext)
    }

    @Test
    fun rejectsEmptyPayload() {
        val result = ImageValidator.validate(ByteArray(0))
        assertTrue(result is ImageValidationResult.Invalid)
        assertEquals(ImageInvalidReason.Empty, (result as ImageValidationResult.Invalid).reason)
    }

    @Test
    fun rejectsPayloadAboveFourMegabytes() {
        val big = pngBytes() + ByteArray(ImageValidator.MAX_BYTES)
        assertTrue(big.size > ImageValidator.MAX_BYTES)
        val result = ImageValidator.validate(big)
        assertTrue(result is ImageValidationResult.Invalid)
        assertEquals(ImageInvalidReason.TooLarge, (result as ImageValidationResult.Invalid).reason)
        assertFalse(result.toImageGenError().retryable, "超限是参数问题，重试同样会超限")
    }

    @Test
    fun rejectsHtmlErrorPage() {
        val html = """
            <!DOCTYPE html><html><head><title>502 Bad Gateway</title></head>
            <body><h1>502 Bad Gateway</h1></body></html>
        """.trimIndent().encodeToByteArray()
        val result = ImageValidator.validate(html)
        assertTrue(result is ImageValidationResult.Invalid)
        assertEquals(ImageInvalidReason.ErrorPage, (result as ImageValidationResult.Invalid).reason)
        assertEquals(ImageGenErrorKind.Network, result.toImageGenError().kind)
        assertTrue(result.toImageGenError().retryable)
    }

    @Test
    fun rejectsJsonErrorPage() {
        val json = """{"error":{"message":"upstream failed","code":"bad_gateway"}}""".encodeToByteArray()
        val result = ImageValidator.validate(json)
        assertTrue(result is ImageValidationResult.Invalid)
        assertEquals(ImageInvalidReason.ErrorPage, (result as ImageValidationResult.Invalid).reason)
    }

    @Test
    fun rejectsUnknownFormat() {
        val noise = ByteArray(64) { 0x00 }
        val result = ImageValidator.validate(noise)
        assertTrue(result is ImageValidationResult.Invalid)
        assertEquals(ImageInvalidReason.UnknownFormat, (result as ImageValidationResult.Invalid).reason)
        assertEquals(ImageGenErrorKind.Unknown, result.toImageGenError().kind)
    }

    @Test
    fun validatedResultNeverWrapsUnvalidatedBytes() {
        val failure = validatedImageResult("<html>error</html>".encodeToByteArray())
        assertTrue(failure is ImageGenResult.Failure, "错误页绝不能变成 Success 图片")
        assertEquals(ImageGenErrorKind.Network, (failure as ImageGenResult.Failure).error.kind)

        val success = validatedImageResult(pngBytes())
        assertTrue(success is ImageGenResult.Success)
        assertEquals(ImageValidator.MIME_PNG, (success as ImageGenResult.Success).mime)
        assertTrue(success.bytes.contentEquals(pngBytes()))
        assertEquals(success, ImageGenResult.Success(pngBytes(), ImageValidator.MIME_PNG), "字节内容参与相等比较")
    }

    private fun pngBytes(): ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D,
    )

    private fun webpBytes(): ByteArray =
        "RIFF".encodeToByteArray() + byteArrayOf(0x24, 0x00, 0x00, 0x00) + "WEBPVP8 ".encodeToByteArray()
}