package com.rhodes.privatechat.shared.photogen

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 编排服务单测（0.4.0 / P2-3）。
 *
 * 全部走**假网关 + 假落库 + 假消息入库 + 内存配额**，不联网、不碰真实 DB：
 * 验证顺序（配额 → 场景 → 生成 → 校验 → 落盘 → 消息 → 事件）、重试策略、
 * `ContentRejected` 不重试、配额不通过时零请求。
 */
class PhotoGenServiceTest {

    // ---- 测试替身 ----

    private class MutableClock(var instant: Instant) : Clock {
        override fun now(): Instant = instant
    }

    private class FakeStore : PhotoQuotaStore {
        val values = mutableMapOf<String, Any>()
        @Suppress("UNCHECKED_CAST")
        private fun <T> value(key: String, default: T): T = values[key] as? T ?: default
        override fun getString(key: String, default: String): String = value(key, default)
        override fun putString(key: String, value: String) { values[key] = value }
        override fun getInt(key: String, default: Int): Int = value(key, default)
        override fun putInt(key: String, value: Int) { values[key] = value }
        override fun getLong(key: String, default: Long): Long = value(key, default)
        override fun putLong(key: String, value: Long) { values[key] = value }
        override fun getBoolean(key: String, default: Boolean): Boolean = value(key, default)
        override fun putBoolean(key: String, value: Boolean) { values[key] = value }
    }

    private class FakeGateway(private val results: MutableList<ImageGenResult>) : ReferenceImageGenGateway {
        var attempts: Int = 0
        var lastPrompt: String = ""
        var lastReferenceCount: Int = 0
        override suspend fun generateWithReferences(
            config: ImageGenConfig,
            prompt: String,
            negativeHint: String,
            referenceImages: List<ByteArray>,
            onProgress: (PhotoGenProgress) -> Unit,
        ): ImageGenResult {
            attempts++
            lastPrompt = prompt
            lastReferenceCount = referenceImages.size
            onProgress(PhotoGenProgress.Submitted)
            onProgress(PhotoGenProgress.Polling(attempts))
            onProgress(PhotoGenProgress.Downloading)
            return results.removeFirst()
        }
        override fun cancel() {}
    }

    /** 1×1 PNG（校验只看魔数，不需要真实解码）。 */
    private val png = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private fun config(): ImageGenConfig = ImageGenConfig(
        provider = ImageGenProviders.ALI_WANX_I2I,
        baseUrl = "",
        model = "wan2.5-i2i-preview",
        size = "768x1024",
        apiKey = "sk-test",
    )

    private fun request(seed: String = "发张照片看看") = PhotoGenRequest(
        sessionId = "session_zzz008",
        operatorId = "zzz008",
        operatorName = "希希芙",
        mode = "online",
        personaAnchor = "金发红瞳，蝴蝶结发饰",
        seedText = seed,
        avatarPng = png,
        styleRefPng = png,
    )

    private class Harness(
        enabled: Boolean = true,
        private val results: MutableList<ImageGenResult> = mutableListOf(),
    ) {
        val store = FakeStore()
        val clock = MutableClock(Instant.parse("2026-11-29T10:00:00Z"))
        val quota = PhotoQuota(store, clock, TimeZone.UTC)
        val gateway = FakeGateway(results)
        val events = mutableListOf<PhotoGenEvent>()
        val sleeps = mutableListOf<Long>()
        var mediaIngests = 0
        var appendedMessages = 0
        var lastMediaExt = ""
        var lastScene: String = ""
        val service: PhotoGenService

        init {
            store.putBoolean(PhotoQuotaKeys.ENABLED, enabled)
            val sceneBuilder = PhotoSceneBuilder(
                context = PhotoContextProvider { _, _ ->
                    listOf(
                        PhotoDialogueTurn(fromOperator = false, text = "今晚拉面店等你"),
                        PhotoDialogueTurn(fromOperator = true, text = "好"),
                    )
                },
                extractor = PhotoSceneExtractor { _, _ -> "拉面店吧台前，正挑起一筷子拉面\n暖黄吊灯" },
            )
            service = PhotoGenService(
                quota = quota,
                sceneBuilder = sceneBuilder,
                configProvider = {
                    ImageGenConfig(
                        provider = ImageGenProviders.ALI_WANX_I2I,
                        baseUrl = "",
                        model = "wan2.5-i2i-preview",
                        apiKey = "sk-test",
                    )
                },
                gatewayFactory = { gateway },
                mediaSink = PhotoMediaSink { bytes, ext, _ ->
                    mediaIngests++
                    lastMediaExt = ext
                    if (bytes.isEmpty()) null else "media/00000000-0000-4000-8000-000000000001.$ext"
                },
                messageSink = PhotoMessageSink { sessionId, operatorId, _, _, mediaId, scene ->
                    appendedMessages++
                    lastScene = scene
                    assertEquals("session_zzz008", sessionId)
                    assertEquals("zzz008", operatorId)
                    assertTrue(mediaId.startsWith("media/"))
                    51201L
                },
                events = { events += it },
                sleep = { millis -> sleeps += millis },
            )
        }
    }

    // ---- 用例 ----

    @Test
    fun happyPathEmitsOrderedEventsAndPersists() = runBlocking {
        val harness = Harness(results = mutableListOf(ImageGenResult.Success(png, ImageValidator.MIME_PNG)))
        val terminal = harness.service.generate(request())

        assertTrue(terminal is PhotoGenEvent.Succeeded)
        assertEquals(1, harness.gateway.attempts)
        assertEquals(2, harness.gateway.lastReferenceCount, "必须传双参考图（头像 + 风格图）")
        assertTrue(harness.gateway.lastPrompt.contains("请生成：希希芙 用手机自拍的一张照片。"))
        assertTrue(harness.gateway.lastPrompt.contains("场景：拉面店吧台前"))
        assertEquals("png", harness.lastMediaExt)
        assertEquals(1, harness.mediaIngests)
        assertEquals(1, harness.appendedMessages)
        assertTrue(harness.lastScene.contains("暖黄吊灯"))

        val kinds = harness.events.map { event ->
            when (event) {
                PhotoGenEvent.Started -> "started"
                is PhotoGenEvent.SceneReady -> "scene"
                is PhotoGenEvent.Progress -> "progress"
                is PhotoGenEvent.Succeeded -> "succeeded"
                is PhotoGenEvent.Failed -> "failed"
                is PhotoGenEvent.Rejected -> "rejected"
                PhotoGenEvent.Cancelled -> "cancelled"
            }
        }
        assertEquals(listOf("started", "scene", "progress", "progress", "progress", "succeeded"), kinds)
        val succeeded = harness.events.last() as PhotoGenEvent.Succeeded
        assertEquals(51201L, succeeded.messageId)
        assertEquals("media/00000000-0000-4000-8000-000000000001.png", succeeded.mediaId)
    }

    @Test
    fun quotaDisabledMakesZeroRequests() = runBlocking {
        val harness = Harness(enabled = false, results = mutableListOf())
        val terminal = harness.service.generate(request())

        assertTrue(terminal is PhotoGenEvent.Rejected)
        assertEquals(PhotoRejectKinds.QUOTA, (terminal as PhotoGenEvent.Rejected).kind)
        assertEquals(0, harness.gateway.attempts, "配额不通过必须零请求（不烧钱）")
        assertEquals(0, harness.mediaIngests)
        assertEquals(listOf("rejected"), harness.events.map { if (it is PhotoGenEvent.Rejected) "rejected" else "other" })
    }

    @Test
    fun contentRejectedIsNeverRetried() = runBlocking {
        val harness = Harness(
            results = mutableListOf(
                ImageGenResult.Failure(ImageGenErrors.contentRejected()),
            ),
        )
        val terminal = harness.service.generate(request())

        assertTrue(terminal is PhotoGenEvent.Rejected)
        assertEquals(PhotoRejectKinds.CONTENT, (terminal as PhotoGenEvent.Rejected).kind)
        assertEquals(1, harness.gateway.attempts, "ContentRejected 不得重试")
        assertTrue(harness.sleeps.isEmpty())
        assertEquals(0, harness.appendedMessages)
    }

    @Test
    fun transientFailureRetriesOnceWithBackoffThenSucceeds() = runBlocking {
        val harness = Harness(
            results = mutableListOf(
                ImageGenResult.Failure(ImageGenErrors.network()),
                ImageGenResult.Success(png, ImageValidator.MIME_PNG),
            ),
        )
        val terminal = harness.service.generate(request())

        assertTrue(terminal is PhotoGenEvent.Succeeded)
        assertEquals(2, harness.gateway.attempts)
        assertEquals(listOf(1_000L), harness.sleeps, "首次重试退避 1s")
    }

    @Test
    fun retryBudgetIsExactlyOneRetry() = runBlocking {
        val harness = Harness(
            results = mutableListOf(
                ImageGenResult.Failure(ImageGenErrors.network()),
                ImageGenResult.Failure(ImageGenErrors.network()),
            ),
        )
        val terminal = harness.service.generate(request())

        assertTrue(terminal is PhotoGenEvent.Failed)
        val failed = terminal as PhotoGenEvent.Failed
        assertEquals(2, failed.attempts, "最多 2 次尝试（首次 + 1 次重试）")
        assertTrue(failed.retryable)
        assertEquals(0, harness.appendedMessages)
        assertEquals(2, harness.gateway.attempts)
    }

    @Test
    fun nonRetryableFailureStopsImmediately() = runBlocking {
        val harness = Harness(
            results = mutableListOf(
                ImageGenResult.Failure(ImageGenErrors.unauthorised()),
            ),
        )
        val terminal = harness.service.generate(request())

        assertTrue(terminal is PhotoGenEvent.Failed)
        assertFalse((terminal as PhotoGenEvent.Failed).retryable)
        assertEquals(1, harness.gateway.attempts)
    }

    @Test
    fun quotaIsRecordedWhenSubmitted() = runBlocking {
        val harness = Harness(results = mutableListOf(ImageGenResult.Success(png, ImageValidator.MIME_PNG)))
        harness.service.generate(request())

        // 提交即记账：同会话下一次在 60s 冷却内会被拦。
        val second = harness.service.generate(request())
        assertTrue(second is PhotoGenEvent.Rejected)
        assertEquals(PhotoRejectKinds.QUOTA, (second as PhotoGenEvent.Rejected).kind)
        assertEquals(1, harness.gateway.attempts)
    }

    @Test
    fun cooldownBypassAllowsUserRetry() = runBlocking {
        val harness = Harness(
            results = mutableListOf(
                ImageGenResult.Success(png, ImageValidator.MIME_PNG),
                ImageGenResult.Success(png, ImageValidator.MIME_PNG),
            ),
        )
        harness.service.generate(request())
        // 显式「再试一次」：跳过同会话冷却（日/小时闸仍在）。
        val retried = harness.service.generate(request(), bypassCooldown = true)
        assertTrue(retried is PhotoGenEvent.Succeeded)
        assertEquals(2, harness.gateway.attempts)
    }

    @Test
    fun missingConfigFailsWithoutGatewayCall() = runBlocking {
        val store = FakeStore().also { it.putBoolean(PhotoQuotaKeys.ENABLED, true) }
        val quota = PhotoQuota(store, MutableClock(Instant.parse("2026-11-29T10:00:00Z")), TimeZone.UTC)
        var gatewayCalls = 0
        val events = mutableListOf<PhotoGenEvent>()
        val service = PhotoGenService(
            quota = quota,
            sceneBuilder = PhotoSceneBuilder(PhotoContextProvider { _, _ -> emptyList() }),
            configProvider = { null },
            gatewayFactory = { gatewayCalls++; error("不应创建网关") },
            mediaSink = PhotoMediaSink { _, _, _ -> "media/x.png" },
            messageSink = PhotoMessageSink { _, _, _, _, _, _ -> 1L },
            events = { events += it },
        )
        val terminal = service.generate(request())
        assertTrue(terminal is PhotoGenEvent.Failed)
        assertTrue((terminal as PhotoGenEvent.Failed).reason.contains("生图配置不完整"))
        assertEquals(0, gatewayCalls)
        assertTrue(events.first() is PhotoGenEvent.Started)
        assertTrue(events.last() is PhotoGenEvent.Failed)
    }

    @Test
    fun t2iProviderIsRejectedAsUnsupported() = runBlocking {
        val store = FakeStore().also { it.putBoolean(PhotoQuotaKeys.ENABLED, true) }
        val quota = PhotoQuota(store, MutableClock(Instant.parse("2026-11-29T10:00:00Z")), TimeZone.UTC)
        val service = PhotoGenService(
            quota = quota,
            sceneBuilder = PhotoSceneBuilder(PhotoContextProvider { _, _ -> emptyList() }),
            configProvider = {
                ImageGenConfig(
                    provider = ImageGenProviders.ALI_WANX,
                    baseUrl = "",
                    model = "wanx2.1-t2i-turbo",
                    apiKey = "sk-test",
                )
            },
            gatewayFactory = { error("不应创建网关") },
            mediaSink = PhotoMediaSink { _, _, _ -> "media/x.png" },
            messageSink = PhotoMessageSink { _, _, _, _, _, _ -> 1L },
        )
        val terminal = service.generate(request())
        assertTrue(terminal is PhotoGenEvent.Rejected)
        assertEquals(PhotoRejectKinds.PROVIDER_UNSUPPORTED, (terminal as PhotoGenEvent.Rejected).kind)
    }

    @Test
    fun emptyReferencesAreRejectedBeforeNetwork() = runBlocking {
        val harness = Harness(results = mutableListOf())
        val terminal = harness.service.generate(
            PhotoGenRequest(
                sessionId = "session_zzz008",
                operatorId = "zzz008",
                operatorName = "希希芙",
                mode = "online",
                personaAnchor = "",
                seedText = "",
                avatarPng = ByteArray(0),
                styleRefPng = png,
            ),
        )
        assertTrue(terminal is PhotoGenEvent.Rejected)
        assertEquals(PhotoRejectKinds.REFERENCES_INVALID, (terminal as PhotoGenEvent.Rejected).kind)
        assertEquals(0, harness.gateway.attempts)
    }

    @Test
    fun mediaFailureDoesNotInsertMessage() = runBlocking {
        val store = FakeStore().also { it.putBoolean(PhotoQuotaKeys.ENABLED, true) }
        val quota = PhotoQuota(store, MutableClock(Instant.parse("2026-11-29T10:00:00Z")), TimeZone.UTC)
        val gateway = FakeGateway(mutableListOf(ImageGenResult.Success(png, ImageValidator.MIME_PNG)))
        var appended = 0
        val events = mutableListOf<PhotoGenEvent>()
        val service = PhotoGenService(
            quota = quota,
            sceneBuilder = PhotoSceneBuilder(PhotoContextProvider { _, _ -> emptyList() }),
            configProvider = { config() },
            gatewayFactory = { gateway },
            mediaSink = PhotoMediaSink { _, _, _ -> null },
            messageSink = PhotoMessageSink { _, _, _, _, _, _ -> appended++; 9L },
            events = { events += it },
        )
        val terminal = service.generate(request())
        assertTrue(terminal is PhotoGenEvent.Failed)
        assertTrue((terminal as PhotoGenEvent.Failed).reason.contains("保存失败"))
        assertEquals(0, appended, "落盘失败不得插消息")
    }
}