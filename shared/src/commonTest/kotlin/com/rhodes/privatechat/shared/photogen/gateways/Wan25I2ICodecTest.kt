package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenErrorKind
import com.rhodes.privatechat.shared.photogen.ImageGenProviders
import com.rhodes.privatechat.shared.photogen.ImageValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 图生图（`wan2.5-i2i-preview`）编解码与预检（task-19）：
 * 请求体 images 数组、异步任务解析、512–4096px 尺寸预检、失败体映射、Provider 接线。
 * 全部纯函数用例，不触网、不需要 Key。
 */
class Wan25I2ICodecTest {

    // ------------------------------------------------------------------
    // 请求体
    // ------------------------------------------------------------------

    @Test
    fun submitBodyCarriesImagesArrayAndDashScopeSize() {
        val body = Wan25I2ICodec.submitBody(
            model = Wan25I2ICodec.MODEL,
            prompt = "便利店门口举着关东煮自拍",
            imageDataUrls = listOf("data:image/png;base64,AVATAR", "data:image/png;base64,STYLE"),
            size = "768x1024",
        )
        val root = Json.parseToJsonElement(body).jsonObject
        assertEquals("wan2.5-i2i-preview", root["model"]!!.jsonPrimitive.content)
        val input = root["input"]!!.jsonObject
        assertEquals("便利店门口举着关东煮自拍", input["prompt"]!!.jsonPrimitive.content)
        val images = input["images"]!!.jsonArray
        assertEquals(2, images.size)
        assertEquals("data:image/png;base64,AVATAR", images[0].jsonPrimitive.content, "第 1 张必须是角色头像")
        assertEquals("data:image/png;base64,STYLE", images[1].jsonPrimitive.content, "第 2 张是风格参考")
        val parameters = root["parameters"]!!.jsonObject
        assertEquals(1, parameters["n"]!!.jsonPrimitive.int)
        assertEquals("768*1024", parameters["size"]!!.jsonPrimitive.content, "DashScope 用星号尺寸")
    }

    @Test
    fun i2iBodyDoesNotSendUnverifiedNegativePromptField() {
        val body = Wan25I2ICodec.submitBody("wan2.5-i2i-preview", "prompt", listOf("data:image/png;base64,AA"), "768x1024")
        val input = Json.parseToJsonElement(body).jsonObject["input"]!!.jsonObject
        assertFalse(input.containsKey("negative_prompt"), "未验证字段不进请求体，避免 400")
    }

    @Test
    fun negativeHintFoldedIntoPrompt() {
        val prompt = Wan25I2ICodec.composePrompt("站在便利店门口", "真人肖像、文字水印")
        assertTrue(prompt.startsWith("站在便利店门口"))
        assertTrue(prompt.contains("负面提示"))
        assertTrue(prompt.contains("真人肖像、文字水印"))
        assertEquals("只有场景", Wan25I2ICodec.composePrompt("只有场景", " "))
    }

    // ------------------------------------------------------------------
    // 参考图预检（核心：512–4096px）
    // ------------------------------------------------------------------

    @Test
    fun prepareAcceptsTwoLargeEnoughReferences() {
        val avatar = png(1200, 1600)
        val style = jpeg(1024, 1024)
        val ready = Wan25I2ICodec.prepareReferences(listOf(avatar, style)) as ReferencePreparation.Ready
        assertEquals(2, ready.dataUrls.size)
        assertTrue(ready.dataUrls[0].startsWith("data:image/png;base64,"))
        assertTrue(ready.dataUrls[1].startsWith("data:image/jpeg;base64,"))
        assertEquals(PixelSize(1200, 1600), ready.pixelSizes[0])
        assertEquals(PixelSize(1024, 1024), ready.pixelSizes[1])
        assertTrue(decodeBase64Image(ready.dataUrls[0])!!.contentEquals(avatar), "dataURL 必须无损承载原始字节")
    }

    @Test
    fun prepareRejectsAvatarBelow512WithActionableMessage() {
        // 实测：250px 头像会被服务端拒绝（The height ... between 512 and 4096 pixels）
        val invalid = Wan25I2ICodec.prepareReferences(listOf(png(250, 250))) as ReferencePreparation.Invalid
        assertEquals(ImageGenErrorKind.BadRequest, invalid.error.kind)
        assertFalse(invalid.error.retryable, "放大参考图是调用方动作，不是自动重试能解决的")
        assertTrue(invalid.error.message.contains("250x250"), invalid.error.message)
        assertTrue(invalid.error.message.contains("512"), invalid.error.message)
        assertTrue(invalid.error.message.contains("放大"), "必须提示调用方先放大：${invalid.error.message}")
    }

    @Test
    fun prepareRejectsHeightOnlyBelowMinimum() {
        val invalid = Wan25I2ICodec.prepareReferences(listOf(png(800, 400))) as ReferencePreparation.Invalid
        assertTrue(invalid.error.message.contains("400"), "宽达标但高不足也必须拒绝：${invalid.error.message}")
    }

    @Test
    fun prepareRejectsReferenceAbove4096() {
        val invalid = Wan25I2ICodec.prepareReferences(listOf(png(5000, 5000))) as ReferencePreparation.Invalid
        assertTrue(invalid.error.message.contains("4096"), invalid.error.message)
    }

    @Test
    fun prepareRejectsNonImageAndCorruptBytes() {
        val invalid = Wan25I2ICodec.prepareReferences(listOf(ByteArray(64) { 0x00 })) as ReferencePreparation.Invalid
        assertEquals(ImageGenErrorKind.BadRequest, invalid.error.kind)

        val truncatedPng = png(1024, 1024).copyOfRange(0, 12) // 魔数够但 IHDR 不完整
        assertEquals(ImageValidator.MIME_PNG, ImageValidator.detectMime(truncatedPng))
        val dimensionFailure = Wan25I2ICodec.prepareReferences(listOf(truncatedPng)) as ReferencePreparation.Invalid
        assertTrue(dimensionFailure.error.message.contains("尺寸无法解析"), dimensionFailure.error.message)
    }

    @Test
    fun prepareRejectsEmptyAndTooManyReferences() {
        val empty = Wan25I2ICodec.prepareReferences(emptyList()) as ReferencePreparation.Invalid
        assertEquals(ImageGenErrorKind.BadRequest, empty.error.kind)
        assertTrue(empty.error.message.contains("参考图"))

        val many = Wan25I2ICodec.prepareReferences(List(Wan25I2ICodec.MAX_REFERENCES + 1) { png(800, 800) })
        val invalid = many as ReferencePreparation.Invalid
        assertTrue(invalid.error.message.contains("最多"), invalid.error.message)
    }

    // ------------------------------------------------------------------
    // 异步任务解析（复用 DashScope 任务协议）
    // ------------------------------------------------------------------

    @Test
    fun parsesSubmitTaskId() {
        val raw = """{"output":{"task_id":"i2i-task-1","task_status":"PENDING"},"request_id":"req-1"}"""
        val accepted = Wan25I2ICodec.parseSubmit(200, raw) as DashScopeSubmitOutcome.Accepted
        assertEquals("i2i-task-1", accepted.taskId)
        assertEquals("PENDING", accepted.taskStatus)
    }

    @Test
    fun parsesPollSucceededResultsUrl() {
        val raw = """
            {"request_id":"req-2","output":{"task_id":"i2i-task-1","task_status":"SUCCEEDED",
            "results":[{"url":"https://dashscope-result.oss-cn-beijing.aliyuncs.com/out/i2i.png"}],
            "task_metrics":{"TOTAL":1,"SUCCEEDED":1}}}
        """.trimIndent()
        val succeeded = Wan25I2ICodec.parseTask(200, raw) as DashScopeTaskOutcome.Succeeded
        assertEquals("https://dashscope-result.oss-cn-beijing.aliyuncs.com/out/i2i.png", succeeded.url)
    }

    @Test
    fun pollRunningStaysPendingAndFailedInspectionIsContentRejected() {
        val running = Wan25I2ICodec.parseTask(200, """{"output":{"task_status":"RUNNING"}}""")
        assertTrue(running is DashScopeTaskOutcome.Pending)

        val failedRaw = """{"output":{"task_status":"FAILED","code":"DataInspectionFailed","message":"Input data may contain inappropriate content."}}"""
        val failed = Wan25I2ICodec.parseTask(200, failedRaw) as DashScopeTaskOutcome.Failed
        assertEquals(ImageGenErrorKind.ContentRejected, failed.error.kind)
        assertFalse(failed.error.retryable)
    }

    @Test
    fun submit401MapsToUnauthorized() {
        val raw = """{"code":"InvalidApiKey","message":"Invalid API-key provided.","request_id":"req-1"}"""
        val failed = Wan25I2ICodec.parseSubmit(401, raw) as DashScopeSubmitOutcome.Failed
        assertEquals(ImageGenErrorKind.Unauthorized, failed.error.kind)
        assertFalse(failed.error.retryable)
    }

    @Test
    fun translatesServerSizeRangeErrorToChineseActionableMessage() {
        val raw = """{"code":"InvalidParameter","message":"The height of the image should be between 512 and 4096 pixels."}"""
        val failed = Wan25I2ICodec.parseSubmit(400, raw) as DashScopeSubmitOutcome.Failed
        assertEquals(ImageGenErrorKind.BadRequest, failed.error.kind)
        assertTrue(failed.error.message.contains("512–4096") || failed.error.message.contains("512"), failed.error.message)
        assertTrue(failed.error.message.contains("放大"), failed.error.message)
        assertFalse(failed.error.retryable)
    }

    @Test
    fun timeoutConstantsMatchPlanContract() {
        assertEquals(2_000L, Wan25I2IGateway.POLL_INTERVAL_MS, "轮询间隔 2s")
        assertEquals(90_000L, Wan25I2IGateway.TOTAL_TIMEOUT_MS, "总超时 90s")
        assertEquals(512, Wan25I2ICodec.MIN_REFERENCE_PX)
        assertEquals(4096, Wan25I2ICodec.MAX_REFERENCE_PX)
        assertEquals("wan2.5-i2i-preview", Wan25I2ICodec.MODEL)
    }

    // ------------------------------------------------------------------
    // 尺寸解析（PNG/JPEG/WEBP 文件头）
    // ------------------------------------------------------------------

    @Test
    fun readsPngJpegAndWebpDimensions() {
        assertEquals(PixelSize(1200, 1600), ImageDimensions.of(png(1200, 1600)))
        assertEquals(PixelSize(1024, 768), ImageDimensions.of(jpeg(1024, 768)))
        assertEquals(PixelSize(800, 1200), ImageDimensions.of(webpVp8x(800, 1200)))
        assertEquals(PixelSize(640, 960), ImageDimensions.of(webpVp8l(640, 960)))
        assertEquals(PixelSize(512, 512), ImageDimensions.of(webpVp8(512, 512)))
    }

    @Test
    fun returnsNullForUnknownOrTruncatedBytes() {
        assertNull(ImageDimensions.of(ByteArray(64) { 0x00 }))
        assertNull(ImageDimensions.of(png(1024, 1024).copyOfRange(0, 16)))
        assertNull(ImageDimensions.of(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
    }

    // ------------------------------------------------------------------
    // Provider / 端点接线
    // ------------------------------------------------------------------

    @Test
    fun providerAliasesRouteToI2iAndKeepT2iIntact() {
        assertEquals(ImageGenProviders.ALI_WANX_I2I, ImageGenProviders.normalize("wan2.5-i2i-preview"))
        assertEquals(ImageGenProviders.ALI_WANX_I2I, ImageGenProviders.normalize("wan_i2i"))
        assertTrue(ImageGenProviders.supportsReferences("ali_wanx_i2i"))
        assertFalse(ImageGenProviders.supportsReferences("ali_wanx"), "t2i 不得被当成 i2i")
        assertEquals(ImageGenProviders.ALI_WANX, ImageGenProviders.normalize("wanx"), "t2i 归一保持原行为")
        assertTrue(ImageGenProviders.isDashScope("ali_wanx_i2i"), "i2i 同样允许 baseUrl 留空")
    }

    @Test
    fun factoryResolvesI2iFromLegacyCustomImage2ImageEndpoint() {
        val config = ImageGenConfig(
            provider = ImageGenProviders.CUSTOM,
            baseUrl = "https://dashscope.aliyuncs.com/api/v1/services/aigc/image2image/image-synthesis",
            model = Wan25I2ICodec.MODEL,
            apiKey = "sk-test",
        )
        assertEquals(ImageGenProviders.ALI_WANX_I2I, ImageGenGatewayFactory.resolveProvider(config))
    }

    @Test
    fun i2iEndpointDerivationHandlesBothFullEndpoints() {
        val i2iFull = "https://dashscope.aliyuncs.com/api/v1/services/aigc/image2image/image-synthesis"
        assertEquals(i2iFull, ImageGenUrls.dashScopeI2iSubmit(""), "baseUrl 留空走官方 i2i 端点")
        assertEquals(i2iFull, ImageGenUrls.dashScopeI2iSubmit(i2iFull), "已配 i2i 完整端点原样使用")
        val t2iFull = "https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis"
        assertEquals(i2iFull, ImageGenUrls.dashScopeI2iSubmit(t2iFull), "误配 t2i 端点也能纠正到 i2i")
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/tasks/i2i-task-1",
            ImageGenUrls.dashScopeTask(i2iFull, "i2i-task-1"),
            "轮询回到根地址，不出现 image-synthesis/api/v1/tasks",
        )
    }

    @Test
    fun configAllowsBlankBaseUrlForI2iAndCarriesReferences() {
        val config = ImageGenConfig(
            provider = ImageGenProviders.ALI_WANX_I2I,
            baseUrl = "",
            model = Wan25I2ICodec.MODEL,
            size = "768x1024",
            apiKey = "sk-test",
            referenceImages = listOf(png(800, 1200), png(900, 900)),
        )
        assertTrue(config.configured)
        assertEquals(2, config.referenceImages.size)
        assertEquals("ali_wanx_i2i", config.normalizedProvider)
    }

    // ------------------------------------------------------------------
    // 合成图片字节（只构造文件头 + 必要段，不编码真实像素）
    // ------------------------------------------------------------------

    private fun png(width: Int, height: Int): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            byteArrayOf(0x00, 0x00, 0x00, 0x0D) +
            "IHDR".encodeToByteArray() +
            be32(width) + be32(height) +
            byteArrayOf(0x08, 0x06, 0x00, 0x00, 0x00) + ByteArray(4)

    private fun jpeg(width: Int, height: Int): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
            byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08) +
            be16(height) + be16(width) +
            byteArrayOf(0x03) + ByteArray(9) +
            byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    private fun webpVp8x(width: Int, height: Int): ByteArray =
        "RIFF".encodeToByteArray() + le32(0) + "WEBP".encodeToByteArray() +
            "VP8X".encodeToByteArray() + le32(10) + byteArrayOf(0, 0, 0, 0) +
            le24(width - 1) + le24(height - 1)

    private fun webpVp8l(width: Int, height: Int): ByteArray =
        "RIFF".encodeToByteArray() + le32(0) + "WEBP".encodeToByteArray() +
            "VP8L".encodeToByteArray() + le32(5) + byteArrayOf(0x2F) +
            le32((width - 1) or ((height - 1) shl 14))

    private fun webpVp8(width: Int, height: Int): ByteArray =
        "RIFF".encodeToByteArray() + le32(0) + "WEBP".encodeToByteArray() +
            "VP8 ".encodeToByteArray() + le32(10) +
            byteArrayOf(0x00, 0x00, 0x00, 0x9D.toByte(), 0x01, 0x2A) +
            le16(width) + le16(height)

    private fun be16(value: Int): ByteArray = byteArrayOf(((value shr 8) and 0xFF).toByte(), (value and 0xFF).toByte())

    private fun be32(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(), ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(), (value and 0xFF).toByte(),
    )

    private fun le16(value: Int): ByteArray = byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

    private fun le24(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte(), ((value shr 16) and 0xFF).toByte(),
    )

    private fun le32(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(), ((value shr 24) and 0xFF).toByte(),
    )
}