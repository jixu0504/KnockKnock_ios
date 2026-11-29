package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.photogen.ImageGenErrorKind
import com.rhodes.privatechat.shared.photogen.ImageValidator
import com.rhodes.privatechat.shared.photogen.ImageValidationResult
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * OpenAI Images 协议编解码（P1 交付 2）：请求体契约、b64/url 两条成功路径、
 * 401/429/内容审核/错误页四类失败映射。纯函数测试，不触网（commonTest 无 mock engine 依赖）。
 */
@OptIn(ExperimentalEncodingApi::class)
class ImageGenOpenAiCodecTest {

    @Test
    fun requestBodyMatchesImagesGenerationsContract() {
        val body = OpenAIImagesCodec.requestBody("gpt-image-1", "雨夜街角的自拍", "768x1024")
        val root = Json.parseToJsonElement(body).jsonObject
        assertEquals("gpt-image-1", root["model"]!!.jsonPrimitive.content)
        assertEquals("雨夜街角的自拍", root["prompt"]!!.jsonPrimitive.content)
        assertEquals("768x1024", root["size"]!!.jsonPrimitive.content)
        assertEquals(1, root["n"]!!.jsonPrimitive.int)
        assertEquals("b64_json", root["response_format"]!!.jsonPrimitive.content)
    }

    @Test
    fun negativeHintIsFoldedIntoPrompt() {
        val prompt = OpenAIImagesCodec.composePrompt("穿着大衣站在便利店门口", "真人肖像、文字水印")
        assertTrue(prompt.startsWith("穿着大衣站在便利店门口"))
        assertTrue(prompt.contains("负面提示"))
        assertTrue(prompt.contains("真人肖像、文字水印"))
        assertEquals("只有场景", OpenAIImagesCodec.composePrompt("只有场景", "  "))
    }

    @Test
    fun parsesBase64PayloadAndDecodesToValidatedPng() {
        val encoded = Base64.encode(PNG_HEAD)
        val raw = """{"created":1730000000,"data":[{"b64_json":"$encoded","revised_prompt":"a photo"}]}"""
        val parsed = OpenAIImagesCodec.parse(200, raw)
        assertTrue(parsed is OpenAiParseOutcome.Images)
        val images = parsed as OpenAiParseOutcome.Images
        assertEquals(encoded, images.base64)
        assertNull(images.url)

        val bytes = decodeBase64Image(images.base64.orEmpty())
        assertTrue(bytes != null)
        val validation = ImageValidator.validate(bytes)
        assertTrue(validation is ImageValidationResult.Valid, "b64 解码结果必须能通过图片校验")
    }

    @Test
    fun parsesUrlPayloadWhenProviderOmitsBase64() {
        val raw = """{"data":[{"url":"https://cdn.example.com/out/abc.png"}]}"""
        val parsed = OpenAIImagesCodec.parse(200, raw) as OpenAiParseOutcome.Images
        assertNull(parsed.base64)
        assertEquals("https://cdn.example.com/out/abc.png", parsed.url)
        // 相对地址按 baseUrl 的 origin 补齐（部分自建网关返回 /files/x.png）
        assertEquals(
            "https://api.openai.com/files/x.png",
            ImageGenUrls.resolveDownloadUrl("https://api.openai.com/v1", "/files/x.png"),
        )
    }

    @Test
    fun stripsDataUrlPrefixAndWhitespace() {
        val encoded = Base64.encode(PNG_HEAD)
        assertEquals(encoded, stripBase64DataUrl("data:image/png;base64,$encoded"))
        val wrapped = encoded.chunked(16).joinToString("\n")
        val decoded = decodeBase64Image(wrapped)
        assertTrue(decoded != null && decoded.contentEquals(PNG_HEAD), "折行 Base64 也要能解码")
    }

    @Test
    fun maps401ToUnauthorizedNonRetryable() {
        val raw = """{"error":{"message":"Incorrect API key provided: sk-***.","type":"invalid_request_error","code":"invalid_api_key"}}"""
        val failed = OpenAIImagesCodec.parse(401, raw) as OpenAiParseOutcome.Failed
        assertEquals(ImageGenErrorKind.Unauthorized, failed.error.kind)
        assertFalse(failed.error.retryable, "Key 错了重试无意义")
        assertTrue(failed.error.message.contains("鉴权"), "错误文案必须是可展示中文：${failed.error.message}")
    }

    @Test
    fun maps429ToRetryableRateLimit() {
        val raw = """{"error":{"message":"Rate limit reached for images per min","type":"requests","code":"rate_limit_exceeded"}}"""
        val failed = OpenAIImagesCodec.parse(429, raw) as OpenAiParseOutcome.Failed
        assertEquals(ImageGenErrorKind.RateLimited, failed.error.kind)
        assertTrue(failed.error.retryable)
    }

    @Test
    fun mapsContentPolicyViolationToContentRejected() {
        val raw = """{"error":{"message":"Your request was rejected as a result of our safety system.","type":"invalid_request_error","code":"content_policy_violation"}}"""
        val failed = OpenAIImagesCodec.parse(400, raw) as OpenAiParseOutcome.Failed
        assertEquals(ImageGenErrorKind.ContentRejected, failed.error.kind, "400 里的内容审核必须先于状态码兜底命中")
        assertFalse(failed.error.retryable)
    }

    @Test
    fun errorBodyOnHttp200IsStillFailure() {
        val raw = """{"error":{"message":"upstream provider unavailable"}}"""
        val failed = OpenAIImagesCodec.parse(200, raw) as OpenAiParseOutcome.Failed
        assertEquals(ImageGenErrorKind.Unknown, failed.error.kind)
        assertTrue(failed.error.retryable)
    }

    @Test
    fun htmlErrorBodyIsNotAcceptedAsImage() {
        val html = "<html><head><title>502</title></head><body>Bad Gateway</body></html>".encodeToByteArray()
        val parsed = OpenAIImagesCodec.parse(502, html.decodeToString()) as OpenAiParseOutcome.Failed
        assertEquals(ImageGenErrorKind.Network, parsed.error.kind)

        // 即使服务商把错误页塞进 b64_json，校验环节也必须拒绝。
        val validation = ImageValidator.validate(html)
        assertTrue(validation is ImageValidationResult.Invalid)
    }

    @Test
    fun providerMessagePreferErrorNode() {
        val raw = """{"error":{"message":"bad prompt","code":"invalid_request_error"},"message":"outer"}"""
        val failed = OpenAIImagesCodec.parse(400, raw) as OpenAiParseOutcome.Failed
        assertEquals(ImageGenErrorKind.BadRequest, failed.error.kind)
        assertTrue(failed.error.message.contains("bad prompt"), "优先读 error.message：${failed.error.message}")
    }

    @Test
    fun requestBodyOmitsResponseFormatOnCompatRetry() {
        val body = OpenAIImagesCodec.requestBody("gpt-image-1", "场景", "1024x1024", includeResponseFormat = false)
        val root = Json.parseToJsonElement(body).jsonObject
        assertFalse(root.containsKey("response_format"), "gpt-image-1 回退请求不带该字段")
        assertEquals(1, root["n"]!!.jsonPrimitive.int, "回退仍保留 n=1")
    }

    @Test
    fun responseFormatFallbackOnlyWhenProviderComplainsAboutIt() {
        assertTrue(OpenAIImagesCodec.shouldRetryWithoutResponseFormat("Unknown parameter: 'response_format'."))
        assertTrue(OpenAIImagesCodec.shouldRetryWithoutResponseFormat("Invalid value for response format"))
        assertFalse(
            OpenAIImagesCodec.shouldRetryWithoutResponseFormat("Billing hard limit has been reached"),
            "与 response_format 无关的 400 不得重发（避免重复烧配额）",
        )
    }

    @Test
    fun failedCarriesProviderMessageForFallbackDecision() {
        val raw = """{"error":{"message":"Unknown parameter: 'response_format'.","code":"unknown_parameter"}}"""
        val failed = OpenAIImagesCodec.parse(400, raw) as OpenAiParseOutcome.Failed
        assertEquals(ImageGenErrorKind.BadRequest, failed.error.kind)
        assertTrue(failed.providerMessage.contains("response_format"))
    }

    private companion object {
        /** 只给魔数，校验器不做像素解码（与实现同口径）。 */
        val PNG_HEAD = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D,
        )
    }
}
