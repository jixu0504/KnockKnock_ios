package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.photogen.ImageGenErrorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 阿里万相（DashScope）异步协议编解码（P1 交付 3）：提交体、任务轮询、失败映射、时限常量。
 * 与 OpenAI 的关键差异全部由这些纯函数断言覆盖。
 */
class ImageGenDashScopeCodecTest {

    @Test
    fun submitBodyUsesAsyncText2ImageContract() {
        val body = DashScopeImageCodec.submitBody(
            model = "wanx2.1-t2i-turbo",
            prompt = "雨夜车站的自拍",
            negativeHint = "真人肖像、文字水印",
            size = "768x1024",
        )
        val root = Json.parseToJsonElement(body).jsonObject
        assertEquals("wanx2.1-t2i-turbo", root["model"]!!.jsonPrimitive.content)
        val input = root["input"]!!.jsonObject
        assertEquals("雨夜车站的自拍", input["prompt"]!!.jsonPrimitive.content)
        assertEquals("真人肖像、文字水印", input["negative_prompt"]!!.jsonPrimitive.content)
        val parameters = root["parameters"]!!.jsonObject
        assertEquals("768*1024", parameters["size"]!!.jsonPrimitive.content, "DashScope 用星号尺寸")
        assertEquals(1, parameters["n"]!!.jsonPrimitive.int)
    }

    @Test
    fun negativePromptIsOmittedWhenBlank() {
        val body = DashScopeImageCodec.submitBody("wanx2.1-t2i-turbo", "场景", "  ", "1024x1024")
        val input = Json.parseToJsonElement(body).jsonObject["input"]!!.jsonObject
        assertFalse(input.containsKey("negative_prompt"))
    }

    @Test
    fun normalizeSizeAcceptsXAndMultiplicationSign() {
        assertEquals("768*1024", DashScopeImageCodec.normalizeSize("768x1024"))
        assertEquals("768*1024", DashScopeImageCodec.normalizeSize("768X1024"))
        assertEquals("768*1024", DashScopeImageCodec.normalizeSize("768×1024"))
        assertEquals("1024*1024", DashScopeImageCodec.normalizeSize(" 1024*1024 "))
    }

    @Test
    fun parsesSubmitTaskIdAndStatus() {
        val raw = """{"output":{"task_id":"b1f2c3","task_status":"PENDING"},"request_id":"req-1"}"""
        val accepted = DashScopeImageCodec.parseSubmit(200, raw) as DashScopeSubmitOutcome.Accepted
        assertEquals("b1f2c3", accepted.taskId)
        assertEquals("PENDING", accepted.taskStatus)
    }

    @Test
    fun submit401MapsToUnauthorized() {
        val raw = """{"code":"InvalidApiKey","message":"Invalid API-key provided.","request_id":"req-1"}"""
        val failed = DashScopeImageCodec.parseSubmit(401, raw) as DashScopeSubmitOutcome.Failed
        assertEquals(ImageGenErrorKind.Unauthorized, failed.error.kind)
        assertFalse(failed.error.retryable)
        assertTrue(failed.error.message.contains("鉴权"))
    }

    @Test
    fun pollPendingAndRunningStayPending() {
        val pending = DashScopeImageCodec.parseTask(200, """{"output":{"task_status":"PENDING"}}""")
        assertTrue(pending is DashScopeTaskOutcome.Pending)
        assertEquals("PENDING", (pending as DashScopeTaskOutcome.Pending).taskStatus)

        val running = DashScopeImageCodec.parseTask(
            200,
            """{"output":{"task_id":"t1","task_status":"RUNNING","task_metrics":{"TOTAL":1,"SUCCEEDED":0}}}""",
        )
        assertTrue(running is DashScopeTaskOutcome.Pending)
        assertEquals("RUNNING", (running as DashScopeTaskOutcome.Pending).taskStatus)
    }

    @Test
    fun pollSucceededExtractsResultUrl() {
        val raw = """
            {"request_id":"req-2","output":{"task_id":"t1","task_status":"SUCCEEDED",
            "results":[{"url":"https://dashscope-result.oss-cn-beijing.aliyuncs.com/out/1.png","orig_prompt":"x"}],
            "task_metrics":{"TOTAL":1,"SUCCEEDED":1}},"usage":{"image_count":1}}
        """.trimIndent()
        val succeeded = DashScopeImageCodec.parseTask(200, raw) as DashScopeTaskOutcome.Succeeded
        assertEquals("https://dashscope-result.oss-cn-beijing.aliyuncs.com/out/1.png", succeeded.url)
    }

    @Test
    fun pollFailedContentInspectionMapsToContentRejected() {
        val raw = """{"output":{"task_status":"FAILED","code":"DataInspectionFailed","message":"Input data may contain inappropriate content."}}"""
        val failed = DashScopeImageCodec.parseTask(200, raw) as DashScopeTaskOutcome.Failed
        assertEquals(ImageGenErrorKind.ContentRejected, failed.error.kind, "审核拒绝要先于 200 状态兜底命中")
        assertFalse(failed.error.retryable)
    }

    @Test
    fun pollFailedInvalidParameterMapsToBadRequest() {
        val raw = """{"output":{"task_status":"FAILED","code":"InvalidParameter","message":"size is invalid"}}"""
        val failed = DashScopeImageCodec.parseTask(200, raw) as DashScopeTaskOutcome.Failed
        assertEquals(ImageGenErrorKind.BadRequest, failed.error.kind)
        assertFalse(failed.error.retryable)
    }

    @Test
    fun pollTaskNotFoundMapsToBadRequest() {
        val raw = """{"code":"InvalidParameter","message":"task not found"}"""
        val failed = DashScopeImageCodec.parseTask(404, raw) as DashScopeTaskOutcome.Failed
        assertEquals(ImageGenErrorKind.BadRequest, failed.error.kind)
    }

    @Test
    fun pollSucceededWithoutUrlIsFailureNotSilentSuccess() {
        val raw = """{"output":{"task_status":"SUCCEEDED","results":[]}}"""
        val failed = DashScopeImageCodec.parseTask(200, raw) as DashScopeTaskOutcome.Failed
        assertEquals(ImageGenErrorKind.Unknown, failed.error.kind)
    }

    @Test
    fun timeoutConstantsMatchPlanContract() {
        assertEquals(2_000L, DashScopeImageGateway.POLL_INTERVAL_MS, "轮询间隔 2s")
        assertEquals(90_000L, DashScopeImageGateway.TOTAL_TIMEOUT_MS, "总超时 90s")
        assertEquals(60_000L, DashScopeImageGateway.SUBMIT_TIMEOUT_MS)
        assertEquals(60_000L, DashScopeImageGateway.DOWNLOAD_TIMEOUT_MS)
        assertEquals(120_000L, OpenAIImagesGateway.GENERATE_TIMEOUT_MS)
    }
}