package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.prompt.engine.GroupPromptSegments
import com.rhodes.privatechat.shared.prompt.engine.PrivatePromptSegments
import com.rhodes.privatechat.shared.prompt.engine.PromptCategory
import com.rhodes.privatechat.shared.prompt.engine.PromptRegistry
import com.rhodes.privatechat.shared.prompt.engine.PromptSegmentSpec

/**
 * M2-E · Persona Context 专属 Prompt Segment 定义。
 *
 * 为什么不改 M1 的默认注册表：
 * - M1 已封存测试对 `PrivatePromptSegments.registry()`（7 段）与 `GroupPromptSegments.registry()`（13/12 段）的段集合、
 *   顺序、报告 skipped 集合有逐项断言；M2-E 不修改 M1 默认注册表，也不改 PromptAssembler/Parser/OutputContract。
 * - 仅当调用方（PrivatePromptAssembler / DefaultGroupPromptAssembler）显式提供 PersonaContextProvider 且
 *   `prompt_engine_v2_enabled=true` 时，使用本文件提供的**扩展注册表**（基础段 + 新增 Persona 段）。默认构造路径
 *   （含所有既有测试与 Legacy 路径）继续使用原注册表，逐字节不变。
 *
 * 新段（required 均为 false：可由预算安全裁剪/整段丢弃，不会挤掉 app.foundation / persona.identity / output.contract）：
 * 私聊（type=private）：
 * - persona.traits (priority 25, category PERSONA, maxChars 900)
 * - persona.values (priority 26, category PERSONA, maxChars 360)
 * - persona.canon  (priority 27, category PERSONA, maxChars 360)
 * - behavior.decision (priority 40, category BEHAVIOR, maxChars 600)
 * - state.emotion (priority 45, category STATE, maxChars 320)
 * - state.energy  (priority 46, category STATE, maxChars 180)
 * - impression.context (priority 65, category IMPRESSION, maxChars 520)
 * 群聊（type=group）：
 * - group.member.context (priority 29, category PERSONA, maxChars 1100) —— 成员各自独立的定义/状态/决策/印象摘要。
 *
 * Memory/Relationship/PLF/Knowledge 不新增段（继续走现有通道），避免重复注入（见 M2-E 设计 §6）。
 */
object PersonaContextPromptSegments {

    const val ID_PERSONA_TRAITS = PromptRegistry.ID_PERSONA_TRAITS
    const val ID_PERSONA_VALUES = PromptRegistry.ID_PERSONA_VALUES
    const val ID_PERSONA_CANON = PromptRegistry.ID_PERSONA_CANON
    const val ID_BEHAVIOR_DECISION = PromptRegistry.ID_BEHAVIOR_DECISION
    const val ID_STATE_EMOTION = PromptRegistry.ID_STATE_EMOTION
    const val ID_STATE_ENERGY = PromptRegistry.ID_STATE_ENERGY
    const val ID_IMPRESSION_CONTEXT = PromptRegistry.ID_IMPRESSION_CONTEXT
    const val ID_GROUP_MEMBER_CONTEXT = "group.member.context"

    val PRIVATE_SPECS: List<PromptSegmentSpec> = listOf(
        PromptSegmentSpec(
            id = ID_PERSONA_TRAITS,
            category = PromptCategory.PERSONA,
            priority = 25,
            type = "private",
            maxChars = 900,
            source = "persona_context",
            description = "结构化 Definition：核心倾向/社交倾向/稳定行为方式（非台词、非指令）",
        ),
        PromptSegmentSpec(
            id = ID_PERSONA_VALUES,
            category = PromptCategory.PERSONA,
            priority = 26,
            type = "private",
            maxChars = 360,
            source = "persona_context",
            description = "结构化 Definition：价值观与原则",
        ),
        PromptSegmentSpec(
            id = ID_PERSONA_CANON,
            category = PromptCategory.PERSONA,
            priority = 27,
            type = "private",
            maxChars = 360,
            source = "persona_context",
            description = "结构化 Definition：原作事实约束",
        ),
        PromptSegmentSpec(
            id = ID_BEHAVIOR_DECISION,
            category = PromptCategory.BEHAVIOR,
            priority = 40,
            type = "private",
            maxChars = 600,
            source = "behavior_decision",
            description = "本轮已持久化生效的 BehaviorDecision（rejected 不透出）",
        ),
        PromptSegmentSpec(
            id = ID_STATE_EMOTION,
            category = PromptCategory.STATE,
            priority = 45,
            type = "private",
            maxChars = 320,
            source = "runtime_state",
            description = "当前情绪 / 会话张力 / 临时情绪（读时衰减视图）",
        ),
        PromptSegmentSpec(
            id = ID_STATE_ENERGY,
            category = PromptCategory.STATE,
            priority = 46,
            type = "private",
            maxChars = 180,
            source = "runtime_state",
            description = "当前精力 / 社交电量",
        ),
        PromptSegmentSpec(
            id = ID_IMPRESSION_CONTEXT,
            category = PromptCategory.IMPRESSION,
            priority = 65,
            type = "private",
            maxChars = 520,
            source = "impression",
            description = "impressions 有效集（active/frozen；rejected 不进入）",
        ),
    )

    val GROUP_SPECS: List<PromptSegmentSpec> = listOf(
        PromptSegmentSpec(
            id = ID_GROUP_MEMBER_CONTEXT,
            category = PromptCategory.PERSONA,
            priority = 29,
            type = "group",
            maxChars = 1100,
            source = "persona_context",
            description = "群聊成员各自独立的 Persona Context 摘要（按 characterId 稳定排序，不跨成员混入）",
        ),
    )

    /** 私聊扩展注册表：M1 私聊 7 基础段 + Persona 新段（顺序由 priority 决定）。 */
    fun privateRegistry(): PromptRegistry = PromptRegistry().apply {
        PrivatePromptSegments.SPECS.forEach { register(it) }
        PRIVATE_SPECS.forEach { register(it) }
    }

    /** 群聊扩展注册表：M1 群聊基础段 + 群成员 Persona 段。 */
    fun groupRegistry(includeChecklist: Boolean = false): PromptRegistry {
        val base = GroupPromptSegments.registry(includeChecklist = includeChecklist)
        val registry = PromptRegistry()
        base.all().forEach { reg -> registry.register(reg.spec, reg.content) }
        GROUP_SPECS.forEach { spec -> registry.register(spec) }
        return registry
    }
}
