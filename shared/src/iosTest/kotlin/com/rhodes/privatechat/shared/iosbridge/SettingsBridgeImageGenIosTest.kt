package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import platform.Foundation.NSUserDefaults
import platform.posix.getpid
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `SettingsBridge` 生图配置（imagegen_*）iOS 回归：0.4.0 新默认供应商 `qwen_image_3_0`。
 *
 * 覆盖：
 *  - 未配置时默认 provider / 显示名 / 端点 / 模型 / 尺寸正确（不允许出现「未知 provider → 端点为空」）；
 *  - 保存 qwen 配置后 `configured=true`、Key 只返回掩码、settings 键可回读；
 *  - 清空后回到默认 qwen 且 `configured=false`。
 */
class SettingsBridgeImageGenIosTest {

    private val suiteName = "settings_bridge_imagegen_${getpid()}_${Random.nextInt(100000)}"
    private val qwenEndpoint =
        "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation"

    private lateinit var defaults: NSUserDefaults
    private lateinit var bridge: SettingsBridge

    @BeforeTest
    fun setUp() {
        defaults = NSUserDefaults(suiteName = suiteName)
        bridge = SettingsBridge(SettingsRepository(NSUserDefaultsSettings(defaults)))
    }

    @AfterTest
    fun tearDown() {
        // 删除 Keychain/回退文件里的演示 Key，并清掉本测试专属 NSUserDefaults suite。
        bridge.clearImageGenConfiguration()
        defaults.removePersistentDomainForName(suiteName)
    }

    @Test
    fun defaultsToQwenImageProvider() {
        val status = bridge.imageGenStatus()

        assertEquals(SettingsBridge.IMAGE_GEN_PROVIDER_QWEN, status.provider, "默认供应商必须是 qwen_image_3_0")
        assertEquals("qwen_image_3_0", status.provider)
        assertEquals("通义千问图像（qwen-image-3.0）", status.providerName)
        assertEquals(qwenEndpoint, status.endpoint, "未知 provider 不得退化为空端点")
        assertEquals("qwen-image-3.0", status.model)
        assertEquals("768x1024", status.size)
        assertEquals("custom", status.mode)
        assertFalse(status.keyConfigured)
        assertFalse(status.configured, "没有 Key 时 configured 必须为 false")
    }

    @Test
    fun saveQwenConfigurationBecomesConfiguredAndReadsBack() {
        val result = bridge.saveImageGenConfiguration(
            provider = SettingsBridge.IMAGE_GEN_PROVIDER_QWEN,
            endpoint = qwenEndpoint,
            model = "qwen-image-3.0",
            size = "768x1024",
            apiKey = "sk-qwen-image-test-1234",
        )
        assertEquals("", result, "保存应成功（不再报「生图端点不能为空」）")

        val status = bridge.imageGenStatus()
        assertTrue(status.configured)
        assertTrue(status.keyConfigured)
        assertEquals(SettingsBridge.IMAGE_GEN_PROVIDER_QWEN, status.provider)
        assertEquals(qwenEndpoint, status.endpoint)
        assertEquals("qwen-image-3.0", status.model)
        assertEquals("768x1024", status.size)
        assertEquals("custom", status.mode)
        // Key 只返回掩码，绝不返回明文。
        assertEquals("••••1234", status.keyPreview)
        assertFalse(status.summary.contains("sk-qwen-image-test-1234"))

        // settings 镜像键可回读（冷启动解析路径依赖它）。
        val repo = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suiteName)))
        assertEquals(SettingsBridge.IMAGE_GEN_PROVIDER_QWEN, repo.getString(SettingsBridge.IMAGE_GEN_PROVIDER))
        assertEquals("qwen-image-3.0", repo.getString(SettingsBridge.IMAGE_GEN_MODEL))
        assertEquals(qwenEndpoint, repo.getString(SettingsBridge.IMAGE_GEN_BASE_URL))
        assertEquals("768x1024", repo.getString(SettingsBridge.IMAGE_GEN_SIZE))
        assertEquals(SettingsBridge.IMAGE_GEN_MODE_CUSTOM, repo.getString(SettingsBridge.IMAGE_GEN_MODE))
    }

    @Test
    fun clearResetsToDefaultQwenAndUnconfigured() {
        bridge.saveImageGenConfiguration(
            provider = SettingsBridge.IMAGE_GEN_PROVIDER_QWEN,
            endpoint = qwenEndpoint,
            model = "qwen-image-3.0",
            size = "768x1024",
            apiKey = "sk-qwen-image-test-1234",
        )
        assertTrue(bridge.imageGenStatus().configured)

        bridge.clearImageGenConfiguration()
        val status = bridge.imageGenStatus()
        assertEquals(SettingsBridge.IMAGE_GEN_MODE_OFF, status.mode)
        assertFalse(status.configured)
        assertFalse(status.keyConfigured)
        assertEquals(SettingsBridge.IMAGE_GEN_PROVIDER_QWEN, status.provider, "清空后回落到产品默认 qwen")
        assertEquals(qwenEndpoint, status.endpoint)
        assertEquals("qwen-image-3.0", status.model)
    }
}