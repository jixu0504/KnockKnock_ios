package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenErrorKind
import com.rhodes.privatechat.shared.photogen.ImageGenProviders
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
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
 * qwen-image-3.0 同步网关编解码（task-22）：
 * messages 多模态请求体、`content[].image` URL 提取、顶层错误体映射、尺寸预检复用、provider 归一。
 * 全部纯函数用例，不触网。
 */
@OptIn(ExperimentalEncodingApi::class)
class QwenImageCodecTest {

    // ------------------------------------------------------------------
    // 请求体（同步多模态）
    // ------------------------------------------------------------------

    @Test
    fun requestBodyMatchesSyncMultimodalContract() {
        val body = QwenImageCodec.requestBody(
            model = QwenImageCodec.MODEL,
            prompt = "便利店门口举着关东煮自拍",
            imageDataUrls = listOf("data:image/png;base64,AVATAR", "data:image/png;base64,STYLE"),
            size = "768x1024",
        )
        val root = Json.parseToJsonElement(body).jsonObject
        assertEquals("qwen-image-3.0", root["model"]!!.jsonPrimitive.content)
        val messages = root["input"]!!.jsonObject["messages"]!!.jsonArray
        assertEquals(1, messages.size, "单轮 user message")
        val message = messages[0].jsonObject
        assertEquals("user", message["role"]!!.jsonPrimitive.content)
        val content = message["content"]!!.jsonArray
        assertEquals(3, content.size, "2 张参考图 + 1 段文本")
        assertEquals("data:image/png;base64,AVATAR", content[0].jsonObject["image"]!!.jsonPrimitive.content)
        assertEquals("data:image/png;base64,STYLE", content[1].jsonObject["image"]!!.jsonPrimitive.content)
        assertEquals("便利店门口举着关东煮自拍", content[2].jsonObject["text"]!!.jsonPrimitive.content, "文本必须在最后")
        val parameters = root["parameters"]!!.jsonObject
        assertEquals(1, parameters["n"]!!.jsonPrimitive.int)
        assertEquals("768*1024", parameters["size"]!!.jsonPrimitive.content, "DashScope 用星号尺寸")
    }

    @Test
    fun requestBodyCanOmitSizeForCompatRetry() {
        val body = QwenImageCodec.requestBody(
            model = QwenImageCodec.MODEL,
            prompt = "prompt",
            imageDataUrls = listOf("data:image/png;base64,AA"),
            size = "768x1024",
            includeSize = false,
        )
        val parameters = Json.parseToJsonElement(body).jsonObject["parameters"]!!.jsonObject
        assertFalse(parameters.containsKey("size"), "size 兼容回退时不带该字段")
        assertEquals(1, parameters["n"]!!.jsonPrimitive.int)
    }

    @Test
    fun negativeHintIsFoldedIntoTextPart() {
        val prompt = QwenImageCodec.composePrompt("站在便利店门口", "真人肖像、文字水印")
        assertTrue(prompt.startsWith("站在便利店门口"))
        assertTrue(prompt.contains("负面提示"))
        assertTrue(prompt.contains("真人肖像、文字水印"))
    }

    // ------------------------------------------------------------------
    // 响应解析（同步：直接取 URL，无 task_id）
    // ------------------------------------------------------------------

    @Test
    fun parsesImageUrlFromChoicesContent() {
        val raw = """
            {"output":{"choices":[{"finish_reason":"stop","message":{"role":"assistant",
            "content":[{"type":"image","image":"https://dashscope-result.oss-cn-beijing.aliyuncs.com/out/qwen.png"}]}}]},
            "usage":{"width":768,"height":1024,"image_count":1},"request_id":"req-1"}
        """.trimIndent()
        val payload = QwenImageCodec.parse(200, raw) as QwenImageOutcome.ImagePayload
        assertEquals("https://dashscope-result.oss-cn-beijing.aliyuncs.com/out/qwen.png", payload.image)
    }

    @Test
    fun parsesImageWhenTextPartComesFirst() {
        val raw = """{"output":{"choices":[{"message":{"content":[
            {"type":"text","text":"生成的图片描述"},
            {"type":"image","image":"https://cdn.example.com/a.png"}]}}]}}"""
        val payload = QwenImageCodec.parse(200, raw) as QwenImageOutcome.ImagePayload
        assertEquals("https://cdn.example.com/a.png", payload.image)
        assertEquals("生成的图片描述", payload.revisedPrompt)
    }

    @Test
    fun skipsBlankImagePartAndReturnsInlineDataUrl() {
        val encoded = Base64.encode(png(1024, 1024))
        val raw = """{"output":{"choices":[{"message":{"content":[
            {"type":"image","image":""},
            {"type":"image","image":"data:image/png;base64,$encoded"}]}}]}}"""
        val payload = QwenImageCodec.parse(200, raw) as QwenImageOutcome.ImagePayload
        assertTrue(payload.image.startsWith("data:image/png;base64,"))
        val inline = QwenImageCodec.inlineImageBytes(payload.image)
        assertTrue(inline != null && inline.contentEquals(png(1024, 1024)), "inline dataURL 可解码回原字节")
        assertNull(QwenImageCodec.inlineImageBytes("https://cdn.example.com/a.png"), "普通 URL 走下载")
    }

    @Test
    fun missingImageInContentIsFailureNotSilentSuccess() {
        val raw = """{"output":{"choices":[{"message":{"content":[{"type":"text","text":"抱歉"}]}}]}}"""
        val failed = QwenImageCodec.parse(200, raw) as QwenImageOutcome.Failed
        assertEquals(ImageGenErrorKind.Unknown, failed.error.kind)
    }

    @Test
    fun malformedSuccessBodyIsFailure() {
        val failed = QwenImageCodec.parse(200, "<html>upstream error</html>") as QwenImageOutcome.Failed
        assertEquals(ImageGenErrorKind.Unknown, failed.error.kind)
    }

    // ------------------------------------------------------------------
    // 错误映射
    // ------------------------------------------------------------------

    @Test
    fun topLevelCodeMessageMapsByStatus() {
        val unauthorized = QwenImageCodec.parse(
            401,
            """{"code":"InvalidApiKey","message":"Invalid API-key provided.","request_id":"req-1"}""",
        ) as QwenImageOutcome.Failed
        assertEquals(ImageGenErrorKind.Unauthorized, unauthorized.error.kind)
        assertFalse(unauthorized.error.retryable)

        val badRequest = QwenImageCodec.parse(
            400,
            """{"code":"InvalidParameter","message":"size is invalid"}""",
        ) as QwenImageOutcome.Failed
        assertEquals(ImageGenErrorKind.BadRequest, badRequest.error.kind)
    }

    @Test
    fun contentInspectionFailureMapsToContentRejected() {
        val raw = """{"code":"DataInspectionFailed","message":"Input data may contain inappropriate content."}"""
        val failed = QwenImageCodec.parse(400, raw) as QwenImageOutcome.Failed
        assertEquals(ImageGenErrorKind.ContentRejected, failed.error.kind)
        assertFalse(failed.error.retryable)
    }

    @Test
    fun asyncHeaderAccidentGetsActionableChineseHint() {
        val raw = """{"code":"AccessDenied","message":"current user api does not support asynchronous calls"}"""
        val failed = QwenImageCodec.parse(403, raw) as QwenImageOutcome.Failed
        assertEquals(ImageGenErrorKind.BadRequest, failed.error.kind, "实现/配置错误，不能当用户 Key 无权限")
        assertTrue(failed.error.message.contains("同步接口"), failed.error.message)
        assertTrue(failed.error.message.contains("X-DashScope-Async"), failed.error.message)
    }

    @Test
    fun genericAccessDeniedFallsBackToUnauthorized() {
        val raw = """{"code":"AccessDenied","message":"Access denied."}"""
        val failed = QwenImageCodec.parse(403, raw) as QwenImageOutcome.Failed
        assertEquals(ImageGenErrorKind.Unauthorized, failed.error.kind)
    }

    @Test
    fun sizeRetryPredicateOnlyMatchesSizeParameterErrors() {
        assertTrue(QwenImageCodec.shouldRetryWithoutSize("InvalidParameter size is invalid"))
        assertTrue(QwenImageCodec.shouldRetryWithoutSize("unsupported value for size"))
        assertFalse(QwenImageCodec.shouldRetryWithoutSize("content policy violation"), "内容审核不得触发 size 重发")
        assertFalse(QwenImageCodec.shouldRetryWithoutSize("Incorrect API key provided"))
    }

    // ------------------------------------------------------------------
    // 尺寸预检（复用 Wan25I2ICodec.prepareReferences）
    // ------------------------------------------------------------------

    @Test
    fun referencesUseSamePrecheckAsWanI2i() {
        val ready = QwenImageCodec.prepareReferences(listOf(png(1200, 1600), png(1024, 1024))) as ReferencePreparation.Ready
        assertEquals(2, ready.dataUrls.size)
        assertTrue(ready.dataUrls.all { it.startsWith("data:image/png;base64,") })

        val tooSmall = QwenImageCodec.prepareReferences(listOf(png(250, 250))) as ReferencePreparation.Invalid
        assertEquals(ImageGenErrorKind.BadRequest, tooSmall.error.kind)
        assertFalse(tooSmall.error.retryable)
        assertTrue(tooSmall.error.message.contains("512"), tooSmall.error.message)
        assertTrue(tooSmall.error.message.contains("放大"), tooSmall.error.message)

        val tooBig = QwenImageCodec.prepareReferences(listOf(png(5000, 5000))) as ReferencePreparation.Invalid
        assertTrue(tooBig.error.message.contains("4096"), tooBig.error.message)
    }

    // ------------------------------------------------------------------
    // Provider / 端点 / 超时接线
    // ------------------------------------------------------------------

    @Test
    fun providerAliasesRouteToQwenAndKeepOthersIntact() {
        assertEquals(ImageGenProviders.QWEN_IMAGE_3_0, ImageGenProviders.normalize("qwen-image-3.0"))
        assertEquals(ImageGenProviders.QWEN_IMAGE_3_0, ImageGenProviders.normalize("qwen3image"))
        assertEquals(ImageGenProviders.QWEN_IMAGE_3_0, ImageGenProviders.normalize("qwen_i2i"))
        assertEquals(ImageGenProviders.QWEN_IMAGE_3_0, ImageGenProviders.normalize("qwen"))
        assertTrue(ImageGenProviders.supportsReferences("qwen_image_3_0"))
        assertTrue(ImageGenProviders.isDashScope("qwen_image_3_0"), "baseUrl 可留空走官方域")
        assertEquals(ImageGenProviders.ALI_WANX, ImageGenProviders.normalize("wanx"), "wan t2i 归一不受影响")
        assertEquals(ImageGenProviders.ALI_WANX_I2I, ImageGenProviders.normalize("wan2.5-i2i-preview"))
    }

    @Test
    fun factoryResolvesQwenFromLegacyCustomMultimodalEndpoint() {
        val config = ImageGenConfig(
            provider = ImageGenProviders.CUSTOM,
            baseUrl = "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation",
            model = QwenImageCodec.MODEL,
            apiKey = "sk-test",
        )
        assertEquals(ImageGenProviders.QWEN_IMAGE_3_0, ImageGenGatewayFactory.resolveProvider(config))
    }

    @Test
    fun qwenEndpointDerivationHandlesAllConfiguredEndpoints() {
        val qwenFull = "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation"
        assertEquals(qwenFull, ImageGenUrls.qwenImageEndpoint(""), "baseUrl 留空走官方同步端点")
        assertEquals(qwenFull, ImageGenUrls.qwenImageEndpoint("https://dashscope.aliyuncs.com"))
        assertEquals(qwenFull, ImageGenUrls.qwenImageEndpoint(qwenFull), "已配完整端点原样使用")
        val t2iFull = "https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis"
        assertEquals(qwenFull, ImageGenUrls.qwenImageEndpoint(t2iFull), "误配 t2i 端点也能纠正")
        val i2iFull = "https://dashscope.aliyuncs.com/api/v1/services/aigc/image2image/image-synthesis"
        assertEquals(qwenFull, ImageGenUrls.qwenImageEndpoint(i2iFull), "误配 i2i 端点也能纠正")
    }

    @Test
    fun configAllowsBlankBaseUrlAndSyncTimeoutIs180Seconds() {
        val config = ImageGenConfig(
            provider = ImageGenProviders.QWEN_IMAGE_3_0,
            baseUrl = "",
            model = QwenImageCodec.MODEL,
            size = "768x1024",
            apiKey = "sk-test",
            referenceImages = listOf(png(1024, 1024)),
        )
        assertTrue(config.configured)
        assertEquals(180_000L, QwenImageGateway.SYNC_TIMEOUT_MS)
        assertEquals(60_000L, QwenImageGateway.DOWNLOAD_TIMEOUT_MS)
        assertEquals("qwen-image-3.0", QwenImageCodec.MODEL)
    }

    // ------------------------------------------------------------------
    // 合成 PNG（只构造文件头，供尺寸预检用）
    // ------------------------------------------------------------------

    private fun png(width: Int, height: Int): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            byteArrayOf(0x00, 0x00, 0x00, 0x0D) +
            "IHDR".encodeToByteArray() +
            be32(width) + be32(height) +
            byteArrayOf(0x08, 0x06, 0x00, 0x00, 0x00) + ByteArray(4)

    private fun be32(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(), ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(), (value and 0xFF).toByte(),
    )
}