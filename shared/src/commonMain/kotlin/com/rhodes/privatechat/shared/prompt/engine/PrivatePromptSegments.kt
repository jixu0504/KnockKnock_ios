package com.rhodes.privatechat.shared.prompt.engine

/**
 * 私聊 Prompt Engine V2 的 Segment 注册表（M1-C）。
 *
 * 与 [PromptRegistry.DEFAULT_SPECS] 的关系：复用同名的语义段 id（app.foundation / persona.identity /
 * output.contract / voice.plf），并按 0.6.0 PrivatePromptAssembler 的实际顺序补齐私聊专属段：
 *
 *   app.foundation(10, required)  = 【应用保护规则】安全边界
 *   behavior.base(15)             = behavior 行为层模块（自定义或默认）
 *   persona.identity(20, required)= protocol 模板 system 层（角色身份/场景/连续性/现场边界）
 *   output.contract(90, required) = 统一输出协议（OutputContract + 排版规则）
 *   output.narration(92)          = 旁白协议 narrationProtocol
 *   language.mode(93)             = 语言模式常量 LanguageModeRule.TEXT
 *   voice.plf(95)                 = PLF 个人语言指纹后缀
 *
 * 拼接顺序 = 优先级升序，分隔符 "\n\n" → 与 0.6.0 system 的 block 顺序一致。
 */
object PrivatePromptSegments {

    const val ID_BEHAVIOR_BASE = "behavior.base"
    const val ID_OUTPUT_NARRATION = "output.narration"
    const val ID_LANGUAGE_MODE = "language.mode"

    val SPECS: List<PromptSegmentSpec> = listOf(
        PromptSegmentSpec(
            id = PromptRegistry.ID_APP_FOUNDATION,
            category = PromptCategory.FOUNDATION,
            priority = 10,
            type = "private",
            required = true,
            description = "应用保护规则（安全边界）",
        ),
        PromptSegmentSpec(
            id = ID_BEHAVIOR_BASE,
            category = PromptCategory.BEHAVIOR,
            priority = 15,
            type = "private",
            description = "behavior 行为层模块",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_PERSONA_IDENTITY,
            category = PromptCategory.PERSONA,
            priority = 20,
            type = "private",
            required = true,
            description = "protocol 模板 system 层（角色身份与场景）",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_OUTPUT_CONTRACT,
            category = PromptCategory.OUTPUT,
            priority = 90,
            type = "private",
            required = true,
            description = "统一输出协议（OutputContract）",
        ),
        PromptSegmentSpec(
            id = ID_OUTPUT_NARRATION,
            category = PromptCategory.OUTPUT,
            priority = 92,
            type = "private",
            description = "旁白协议",
        ),
        PromptSegmentSpec(
            id = ID_LANGUAGE_MODE,
            category = PromptCategory.VOICE,
            priority = 93,
            type = "private",
            description = "语言模式规则",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_VOICE_PLF,
            category = PromptCategory.VOICE,
            priority = 95,
            type = "private",
            description = "PLF 个人语言指纹",
        ),
    )

    fun registry(): PromptRegistry = PromptRegistry().apply { SPECS.forEach { register(it) } }
}
