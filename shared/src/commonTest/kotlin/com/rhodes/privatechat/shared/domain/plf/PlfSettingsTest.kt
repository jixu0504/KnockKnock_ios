package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 可配置参数：默认值、settings 键、衰减三档、四个场景开关（2026-12-05 产品决策）。
 */
class PlfSettingsTest {

    @Test
    fun defaultsMatchDesignDocument() {
        val config = PlfConfig()
        assertEquals(2, config.observeMin)
        assertEquals(3, config.trendMin)
        assertEquals(5, config.stableMin)
        assertEquals("90d", config.decayMode)
        assertEquals(90.0, config.halfLifeDays())
        assertEquals(2, config.maxSignatureFeatures)
        assertEquals(4, config.contextFeatureLimit)
        assertTrue(config.necessityGateEnabled)
        // 总开关与四个场景开关默认全开（便于本机长测）
        assertTrue(config.enabled)
        assertTrue(config.surfacePrivate)
        assertTrue(config.surfaceGroup)
        assertTrue(config.surfaceMoment)
        assertTrue(config.surfaceProactive)
    }

    @Test
    fun readsAllSettingsKeys() {
        val source = PlfMapSettingsSource(
            mutableMapOf<String, Any>(
                PlfConfig.KEY_ENABLED to false,
                PlfConfig.KEY_SURFACE_PRIVATE to false,
                PlfConfig.KEY_SURFACE_GROUP to false,
                PlfConfig.KEY_SURFACE_MOMENT to false,
                PlfConfig.KEY_SURFACE_PROACTIVE to false,
                PlfConfig.KEY_OBSERVE_MIN to 1,
                PlfConfig.KEY_TREND_MIN to 2,
                PlfConfig.KEY_STABLE_MIN to 4,
                PlfConfig.KEY_DECAY_MODE to "30d",
                PlfConfig.KEY_DECAY_HALF_LIFE_DAYS to 60,
                PlfConfig.KEY_MAX_SIGNATURE to 1,
                PlfConfig.KEY_CONTEXT_FEATURE_LIMIT to 3,
                PlfConfig.KEY_NECESSITY_GATE to false,
            ),
        )
        val config = PlfConfig.from(source)
        assertFalse(config.enabled)
        assertFalse(config.surfaceEnabled(PlfSurface.PRIVATE))
        assertFalse(config.surfaceEnabled(PlfSurface.PROACTIVE))
        assertEquals(1, config.observeMin)
        assertEquals(2, config.trendMin)
        assertEquals(4, config.stableMin)
        // plf_decay_half_life_days=60 作为自定义覆盖优先于 30d 档
        assertEquals(60.0, config.halfLifeDays())
        assertEquals(1, config.maxSignatureFeatures)
        assertEquals(3, config.contextFeatureLimit)
        assertFalse(config.necessityGateEnabled)
    }

    @Test
    fun decayModeIsNormalized() {
        assertEquals("30d", PlfConfig.from(PlfMapSettingsSource(mutableMapOf<String, Any>(PlfConfig.KEY_DECAY_MODE to "30D"))).decayMode)
        assertEquals("off", PlfConfig.from(PlfMapSettingsSource(mutableMapOf<String, Any>(PlfConfig.KEY_DECAY_MODE to "关"))).decayMode)
        assertEquals("90d", PlfConfig.from(PlfMapSettingsSource(mutableMapOf<String, Any>(PlfConfig.KEY_DECAY_MODE to "乱填"))).decayMode)
        assertEquals("90d", PlfConfig.from(null).decayMode)
    }

    @Test
    fun thresholdsAreSanitizedSoStatesStayConsistent() {
        val config = PlfConfig(observeMin = 9, trendMin = 1, stableMin = 2).sanitized()
        assertTrue(config.observeMin <= config.trendMin)
        assertTrue(config.trendMin <= config.stableMin)
    }

    @Test
    fun settingsRepositoryAdapterReadsPlfKeys() {
        val settings = SettingsRepository(PromptTestSettings())
        settings.putBoolean(PlfConfig.KEY_ENABLED, false)
        settings.putInt(PlfConfig.KEY_STABLE_MIN, 7)
        settings.putString(PlfConfig.KEY_DECAY_MODE, "off")
        val config = plfConfigFrom(settings)
        assertFalse(config.enabled)
        assertEquals(7, config.stableMin)
        assertEquals(null, config.halfLifeDays())
    }
}