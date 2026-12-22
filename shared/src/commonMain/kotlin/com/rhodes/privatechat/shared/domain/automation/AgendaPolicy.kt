package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.settings.SettingsRepository

internal fun SettingsRepository.chatAgendaEnabled(): Boolean =
    promptEngineV2Enabled && (autoAiEnabled || independentLifeEnabled)
