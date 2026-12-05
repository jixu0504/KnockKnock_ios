package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.settings.SettingsRepository

/**
 * `SettingsRepository` → [PlfSettingsSource] 适配（只读）。
 *
 * 不往 SettingsRepository 里加字段：PLF 的参数键由本模块自己声明（[PlfConfig] 常量），
 * 这样设置页只需要 put/get 字符串，不会污染既有设置面。
 */
class SettingsRepositoryPlfSource(
    private val settings: SettingsRepository,
) : PlfSettingsSource {

    override fun getString(key: String, defaultValue: String): String =
        settings.getString(key, defaultValue)

    override fun getInt(key: String, defaultValue: Int): Int =
        settings.getInt(key, defaultValue)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        settings.getBoolean(key, defaultValue)
}

/** 便捷：从 SettingsRepository 直接读一份 PLF 配置。 */
fun plfConfigFrom(settings: SettingsRepository): PlfConfig =
    PlfConfig.from(SettingsRepositoryPlfSource(settings))