package com.rhodes.privatechat.shared.prompt

/**
 * 系统提示词的 provider 适配版本。
 *
 * - [DEEPSEEK_OFFICIAL]：使用 DeepSeek 官方 API，保持现有提示词不变。
 * - [OPENAI_COMPAT_LOCAL]：使用其他 OpenAI 兼容 API 提供商（如 custom / LM Studio 本地部署），
 *   切换到本地模型友好的系统提示词。
 */
enum class SystemPromptProfile {
    DEEPSEEK_OFFICIAL,
    OPENAI_COMPAT_LOCAL;

    companion object {
        /**
         * 只有「其他厂商（OpenAI 兼容）」(providerId = custom) 走本地模型专用提示词路径，
         * 其余所有供应商（含 DeepSeek 官方、Google、Anthropic、千问等）保持原提示词不变。
         */
        fun forProvider(providerId: String?): SystemPromptProfile {
            val normalized = providerId?.trim()?.lowercase()
            return if (normalized == "custom") OPENAI_COMPAT_LOCAL else DEEPSEEK_OFFICIAL
        }
    }
}
