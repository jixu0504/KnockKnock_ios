package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenErrorKind
import com.rhodes.privatechat.shared.photogen.ImageGenErrors
import com.rhodes.privatechat.shared.photogen.ImageGenProviders
import com.rhodes.privatechat.shared.photogen.PhotoGenProgress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 端点拼接 / 错误码映射 / 供应商归一（P1 交付 1、2、3 的公共底盘）。
 * 这些纯函数决定「一行切换换家」是否真的成立，也是集成阶段排查真实 Key 报错的依据。
 */
class ImageGenErrorsAndUrlsTest {

    @Test
    fun openAiEndpointHandlesBareHostTrailingSlashAndFullPath() {
        assertEquals(
            "https://api.openai.com/v1/images/generations",
            ImageGenUrls.openAiGenerations("https://api.openai.com", ImageGenProviders.OPENAI),
            "官方裸域名自动补 /v1",
        )
        assertEquals(
            "https://api.siliconflow.cn/v1/images/generations",
            ImageGenUrls.openAiGenerations("https://api.siliconflow.cn/v1/", ImageGenProviders.SILICONFLOW),
            "尾斜杠不产生 //",
        )
        assertEquals(
            "https://gw.example.com/openai/v1/images/generations",
            ImageGenUrls.openAiGenerations("https://gw.example.com/openai/v1", ImageGenProviders.CUSTOM),
            "自定义端点尊重自带路径",
        )
        assertEquals(
            "https://gw.example.com/images/generations",
            ImageGenUrls.openAiGenerations("https://gw.example.com/images/generations", ImageGenProviders.CUSTOM),
            "已包含完整路径时原样使用",
        )
    }

    @Test
    fun dashScopeEndpointsUseOfficialDefaultsWhenBaseUrlBlank() {
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis",
            ImageGenUrls.dashScopeSubmit(""),
        )
        assertEquals(
            "https://dashscope-intl.aliyuncs.com/api/v1/tasks/t-1",
            ImageGenUrls.dashScopeTask("https://dashscope-intl.aliyuncs.com/", "t-1"),
        )
    }

    @Test
    fun dashScopeFullSubmitEndpointDoesNotLeakIntoTasksUrl() {
        // 设置页默认 imagegen_base_url 就是完整提交端点（见 SettingsBridge.defaultImageGenEndpoint）
        val full = "https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis"
        assertEquals(full, ImageGenUrls.dashScopeSubmit(full), "完整端点原样用于提交")
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/tasks/t-1",
            ImageGenUrls.dashScopeTask(full, "t-1"),
            "轮询必须回到根地址拼 /api/v1/tasks，不能出现 image-synthesis/api/v1/tasks",
        )
        val intlFull = "https://dashscope-intl.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis"
        assertEquals(
            "https://dashscope-intl.aliyuncs.com/api/v1/tasks/t-2",
            ImageGenUrls.dashScopeTask(intlFull, "t-2"),
        )
    }

    @Test
    fun downloadUrlResolutionCoversAbsoluteProtocolRelativeAndPath() {
        assertEquals("https://cdn.x/out/a.png", ImageGenUrls.resolveDownloadUrl("https://api.openai.com/v1", "https://cdn.x/out/a.png"))
        assertEquals("https://cdn.x/out/a.png", ImageGenUrls.resolveDownloadUrl("https://api.openai.com/v1", "//cdn.x/out/a.png"))
        assertEquals(
            "https://api.openai.com/files/a.png",
            ImageGenUrls.resolveDownloadUrl("https://api.openai.com/v1", "/files/a.png"),
            "根路径按 origin 拼，不能拼成 /v1/files",
        )
        assertEquals(
            "https://api.openai.com/v1/files/a.png",
            ImageGenUrls.resolveDownloadUrl("https://api.openai.com/v1/", "files/a.png"),
        )
    }

    @Test
    fun apiKeyIsOnlySentToSameHost() {
        assertTrue(ImageGenUrls.sameHost("https://api.openai.com/v1", "https://api.openai.com/files/a.png"))
        assertFalse(ImageGenUrls.sameHost("https://api.openai.com/v1", "https://dashscope-result.oss-cn-beijing.aliyuncs.com/a.png"))
        assertFalse(ImageGenUrls.sameHost("", "https://cdn.x/a.png"))
    }

    @Test
    fun providerAliasesNormalizeToSupportedIds() {
        assertEquals(ImageGenProviders.ALI_WANX, ImageGenProviders.normalize("DashScope"))
        assertEquals(ImageGenProviders.ALI_WANX, ImageGenProviders.normalize("wanx"))
        assertEquals(ImageGenProviders.OPENAI, ImageGenProviders.normalize("open_ai"))
        assertEquals(ImageGenProviders.SILICONFLOW, ImageGenProviders.normalize("SiliconFlow"))
        assertEquals(ImageGenProviders.CUSTOM, ImageGenProviders.normalize("custom"))
        assertEquals(ImageGenProviders.CUSTOM, ImageGenProviders.normalize("gemini"), "未知值兜底 OpenAI 兼容")
        assertTrue(ImageGenProviders.isDashScope("aliyun"))
        assertFalse(ImageGenProviders.isDashScope("openai"))
    }

    @Test
    fun factoryResolvesDashScopeFromLegacyCustomBaseUrl() {
        val legacy = ImageGenConfig(
            provider = ImageGenProviders.CUSTOM,
            baseUrl = "https://dashscope.aliyuncs.com/some/old/path",
            model = "wanx2.1-t2i-turbo",
            apiKey = "sk-test",
        )
        assertEquals(ImageGenProviders.ALI_WANX, ImageGenGatewayFactory.resolveProvider(legacy))

        val openAi = legacy.copy(provider = ImageGenProviders.OPENAI, baseUrl = "https://api.openai.com/v1")
        assertEquals(ImageGenProviders.OPENAI, ImageGenGatewayFactory.resolveProvider(openAi))

        val unknown = legacy.copy(provider = "mystery", baseUrl = "https://gw.example.com/v1")
        assertEquals(ImageGenProviders.CUSTOM, ImageGenGatewayFactory.resolveProvider(unknown))
    }

    @Test
    fun configRequiresKeyAndModelAndEndpointExceptDashScope() {
        val openAi = ImageGenConfig(ImageGenProviders.OPENAI, "https://api.openai.com/v1", "gpt-image-1", apiKey = "sk-test")
        assertTrue(openAi.configured)

        assertFalse(openAi.copy(apiKey = "").configured, "缺 Key 不算配置完成")
        assertFalse(openAi.copy(model = " ").configured)
        assertFalse(openAi.copy(baseUrl = "").configured, "OpenAI 兼容端点必须显式给 baseUrl")

        val dashScope = ImageGenConfig(ImageGenProviders.ALI_WANX, "", "wanx2.1-t2i-turbo", apiKey = "sk-test")
        assertTrue(dashScope.configured, "万相有官方默认域名，baseUrl 可留空")
    }

    @Test
    fun httpStatusMappingTable() {
        assertEquals(ImageGenErrorKind.Unauthorized, ImageGenErrors.fromHttp(401).kind)
        assertEquals(ImageGenErrorKind.Unauthorized, ImageGenErrors.fromHttp(403).kind)
        assertEquals(ImageGenErrorKind.RateLimited, ImageGenErrors.fromHttp(429).kind)
        assertEquals(ImageGenErrorKind.BadRequest, ImageGenErrors.fromHttp(400, "InvalidParameter size is invalid").kind)
        assertEquals(ImageGenErrorKind.BadRequest, ImageGenErrors.fromHttp(402).kind)
        assertEquals(ImageGenErrorKind.Network, ImageGenErrors.fromHttp(503).kind)
        assertEquals(ImageGenErrorKind.ContentRejected, ImageGenErrors.fromHttp(400, "DataInspectionFailed inappropriate content").kind)

        assertFalse(ImageGenErrors.fromHttp(401).retryable)
        assertTrue(ImageGenErrors.fromHttp(429).retryable)
        assertTrue(ImageGenErrors.fromHttp(503).retryable)
    }

    @Test
    fun throwableMappingRecognisesTimeoutAndNetwork() {
        assertEquals(ImageGenErrorKind.Timeout, ImageGenErrors.fromThrowable(FakeTimeoutException("timed out")).kind)
        assertTrue(ImageGenErrors.fromThrowable(FakeTimeoutException("timed out")).retryable)
        assertEquals(ImageGenErrorKind.Network, ImageGenErrors.fromThrowable(FakeIOException("connection reset")).kind)
        assertEquals(ImageGenErrorKind.Unknown, ImageGenErrors.fromThrowable(IllegalStateException("boom")).kind)
    }

    @Test
    fun busyAndNotConfiguredAreNotRetryable() {
        assertFalse(ImageGenErrors.busy().retryable)
        assertFalse(ImageGenErrors.notConfigured().retryable)
        assertEquals(ImageGenErrorKind.BadRequest, ImageGenErrors.notConfigured().kind)
        assertFalse(ImageGenErrors.cancelled().message.isBlank(), "取消也要有中文可展示文案")
    }

    @Test
    fun progressLabelsAreUserFacingChinese() {
        assertEquals("正在冲印…", PhotoGenProgress.Submitted.label)
        assertEquals("正在取照片…", PhotoGenProgress.Downloading.label)
        assertTrue(PhotoGenProgress.Polling(3).label.contains("第 3 次查询"))
    }
}

/** 类名含 Timeout → 被 fromThrowable 的类名识别命中（不依赖 ktor 内部异常类型）。 */
private class FakeTimeoutException(message: String) : Exception(message)

/** 类名含 IOException → Network。 */
private class FakeIOException(message: String) : Exception(message)