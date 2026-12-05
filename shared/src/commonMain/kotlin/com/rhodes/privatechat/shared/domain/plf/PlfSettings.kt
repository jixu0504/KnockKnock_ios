package com.rhodes.privatechat.shared.domain.plf

/**
 * PLF 可配置参数（设计文档 §2.3 + §3.3 + 2026-12-05 产品决策）。
 *
 * 全部读取自 settings 键（键名见 [PlfConfig] 的常量），本模块**不直接持有存储**：
 * 生产实现由 [SettingsRepositoryPlfSource] 适配 SettingsRepository，
 * 单测用 [PlfMapSettingsSource]（内存 Map），B/C 侧也可自行实现 [PlfSettingsSource]。
 *
 * 产品决策（2026-12-05）：
 * - 衰减三选一 `plf_decay_mode` ∈ `30d | 90d | off`（off = 永久不衰减），默认 `90d`；
 *   `plf_decay_half_life_days` > 0 时作为自定义覆盖（off 仍然优先，不衰减）。
 * - 四个场景开关默认全开；总开关 `plf_enabled` 默认 true（便于本机长测）。
 */
data class PlfConfig(
    val observeMin: Int = DEFAULT_OBSERVE_MIN,
    val trendMin: Int = DEFAULT_TREND_MIN,
    val stableMin: Int = DEFAULT_STABLE_MIN,
    val decayMode: String = DEFAULT_DECAY_MODE,
    val decayHalfLifeDaysOverride: Int = 0,
    val maxSignatureFeatures: Int = DEFAULT_MAX_SIGNATURE,
    val contextFeatureLimit: Int = DEFAULT_CONTEXT_FEATURE_LIMIT,
    val necessityGateEnabled: Boolean = true,
    val enabled: Boolean = true,
    val surfacePrivate: Boolean = true,
    val surfaceGroup: Boolean = true,
    val surfaceMoment: Boolean = true,
    val surfaceProactive: Boolean = true,
) {
    /** 衰减半衰期（天）；null = 不衰减。 */
    fun halfLifeDays(): Double? = when (decayMode.trim().lowercase()) {
        DECAY_OFF -> null
        DECAY_30D -> if (decayHalfLifeDaysOverride > 0) decayHalfLifeDaysOverride.toDouble() else 30.0
        else -> if (decayHalfLifeDaysOverride > 0) decayHalfLifeDaysOverride.toDouble() else 90.0
    }

    fun surfaceEnabled(surface: PlfSurface): Boolean = when (surface) {
        PlfSurface.PRIVATE -> surfacePrivate
        PlfSurface.GROUP -> surfaceGroup
        PlfSurface.MOMENT -> surfaceMoment
        PlfSurface.PROACTIVE -> surfaceProactive
    }

    /** 阈值做一次硬校验，避免设置页把 trendMin 改得比 stableMin 还大时状态机自相矛盾。 */
    fun sanitized(): PlfConfig {
        val observe = observeMin.coerceIn(1, 50)
        val trend = trendMin.coerceIn(observe, 100)
        val stable = stableMin.coerceIn(trend, 200)
        return copy(
            observeMin = observe,
            trendMin = trend,
            stableMin = stable,
            maxSignatureFeatures = maxSignatureFeatures.coerceIn(0, 6),
            contextFeatureLimit = contextFeatureLimit.coerceIn(0, 10),
        )
    }

    companion object {
        const val KEY_ENABLED = "plf_enabled"
        const val KEY_SURFACE_PRIVATE = "plf_surface_private"
        const val KEY_SURFACE_GROUP = "plf_surface_group"
        const val KEY_SURFACE_MOMENT = "plf_surface_moment"
        const val KEY_SURFACE_PROACTIVE = "plf_surface_proactive"
        const val KEY_OBSERVE_MIN = "plf_observe_min"
        const val KEY_TREND_MIN = "plf_trend_min"
        const val KEY_STABLE_MIN = "plf_stable_min"
        const val KEY_DECAY_MODE = "plf_decay_mode"
        const val KEY_DECAY_HALF_LIFE_DAYS = "plf_decay_half_life_days"
        const val KEY_MAX_SIGNATURE = "plf_max_signature_features_per_post"
        const val KEY_CONTEXT_FEATURE_LIMIT = "plf_context_feature_limit"
        const val KEY_NECESSITY_GATE = "plf_necessity_gate_enabled"

        const val DECAY_30D = "30d"
        const val DECAY_90D = "90d"
        const val DECAY_OFF = "off"

        const val DEFAULT_OBSERVE_MIN = 2
        const val DEFAULT_TREND_MIN = 3
        const val DEFAULT_STABLE_MIN = 5
        const val DEFAULT_DECAY_MODE = DECAY_90D
        const val DEFAULT_MAX_SIGNATURE = 2
        const val DEFAULT_CONTEXT_FEATURE_LIMIT = 4

        /** 从 settings 源读一份完整配置（缺键一律回落默认值）。 */
        fun from(source: PlfSettingsSource?): PlfConfig {
            if (source == null) return PlfConfig()
            return PlfConfig(
                observeMin = source.getInt(KEY_OBSERVE_MIN, DEFAULT_OBSERVE_MIN),
                trendMin = source.getInt(KEY_TREND_MIN, DEFAULT_TREND_MIN),
                stableMin = source.getInt(KEY_STABLE_MIN, DEFAULT_STABLE_MIN),
                decayMode = normalizeDecayMode(source.getString(KEY_DECAY_MODE, DEFAULT_DECAY_MODE)),
                decayHalfLifeDaysOverride = source.getInt(KEY_DECAY_HALF_LIFE_DAYS, 0),
                maxSignatureFeatures = source.getInt(KEY_MAX_SIGNATURE, DEFAULT_MAX_SIGNATURE),
                contextFeatureLimit = source.getInt(KEY_CONTEXT_FEATURE_LIMIT, DEFAULT_CONTEXT_FEATURE_LIMIT),
                necessityGateEnabled = source.getBoolean(KEY_NECESSITY_GATE, true),
                enabled = source.getBoolean(KEY_ENABLED, true),
                surfacePrivate = source.getBoolean(KEY_SURFACE_PRIVATE, true),
                surfaceGroup = source.getBoolean(KEY_SURFACE_GROUP, true),
                surfaceMoment = source.getBoolean(KEY_SURFACE_MOMENT, true),
                surfaceProactive = source.getBoolean(KEY_SURFACE_PROACTIVE, true),
            ).sanitized()
        }

        fun normalizeDecayMode(raw: String): String = when (raw.trim().lowercase()) {
            DECAY_30D, "30", "30天" -> DECAY_30D
            DECAY_OFF, "none", "never", "permanent", "关", "不衰减" -> DECAY_OFF
            else -> DECAY_90D
        }
    }
}

/** PLF 参数读取窄接口（只读；写由设置页负责）。 */
interface PlfSettingsSource {
    fun getString(key: String, defaultValue: String): String
    fun getInt(key: String, defaultValue: Int): Int
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
}

/** 测试/预览用内存实现。 */
class PlfMapSettingsSource(
    private val map: MutableMap<String, Any> = mutableMapOf(),
) : PlfSettingsSource {

    fun put(key: String, value: Any) {
        map[key] = value
    }

    fun raw(): Map<String, Any> = map.toMap()

    override fun getString(key: String, defaultValue: String): String =
        (map[key] as? String) ?: defaultValue

    override fun getInt(key: String, defaultValue: Int): Int = when (val v = map[key]) {
        is Int -> v
        is Long -> v.toInt()
        is String -> v.toIntOrNull() ?: defaultValue
        else -> defaultValue
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = when (val v = map[key]) {
        is Boolean -> v
        is String -> v.equals("true", ignoreCase = true)
        is Int -> v != 0
        else -> defaultValue
    }
}