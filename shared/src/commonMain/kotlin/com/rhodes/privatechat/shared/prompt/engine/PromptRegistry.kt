package com.rhodes.privatechat.shared.prompt.engine

/**
 * Prompt 段注册表（M1-B 基础设施）：保存段定义与内容提供者，按 type / mode / priority 提供有序候选列表。
 *
 * 默认注册表只包含**语义段定义**（id / 分类 / 优先级 / 是否核心 / 适用模式 / 依赖），
 * 默认内容提供者读取 [PromptAssemblyContext.values] 里同 id 的文本——
 * 这样 M1-C 迁移时只需把旧装配器已算好的各块内容放进 context，不必改写段定义。
 * 本类与任何现有装配器（PrivatePromptAssembler / GroupPromptAssembler）目前没有调用关系。
 */
class PromptRegistry(initial: List<RegisteredSegment> = emptyList()) {

    private val entries = mutableListOf<RegisteredSegment>()

    init {
        entries.addAll(initial)
    }

    fun register(
        spec: PromptSegmentSpec,
        content: PromptSegmentContent = PromptSegmentContent { ctx -> ctx.value(spec.id) },
    ): PromptRegistry {
        require(entries.none { it.spec.id == spec.id }) { "重复注册的 Segment id: ${spec.id}" }
        entries.add(RegisteredSegment(spec, content))
        return this
    }

    fun all(): List<RegisteredSegment> = entries.toList()

    fun find(id: String): RegisteredSegment? = entries.firstOrNull { it.spec.id == id }

    /**
     * 过滤类型与模式后的候选段，按 priority 升序、同优先级保持注册顺序。
     * 注意：这里只做静态过滤；启用条件（condition）与内容为空在装配时评估。
     */
    fun candidates(type: String, mode: String): List<RegisteredSegment> {
        val indexed = entries.mapIndexed { i, reg -> i to reg }
        return indexed
            .filter { (_, reg) ->
                (reg.spec.type == null || reg.spec.type == type) &&
                    (reg.spec.modes == null || mode in reg.spec.modes)
            }
            .sortedWith(compareBy({ it.second.spec.priority }, { it.first }))
            .map { it.second }
    }

    companion object {
        const val ID_APP_FOUNDATION = "app.foundation"
        const val ID_PERSONA_IDENTITY = "persona.identity"
        const val ID_PERSONA_TRAITS = "persona.traits"
        const val ID_PERSONA_VALUES = "persona.values"
        const val ID_PERSONA_CANON = "persona.canon"
        const val ID_SCENE_MODE = "scene.mode"
        const val ID_SCENE_CONTINUITY = "scene.continuity"
        const val ID_BEHAVIOR_DECISION = "behavior.decision"
        const val ID_STATE_EMOTION = "state.emotion"
        const val ID_STATE_ENERGY = "state.energy"
        const val ID_RELATIONSHIP_CONTEXT = "relationship.context"
        const val ID_MEMORY_CONTEXT = "memory.context"
        const val ID_IMPRESSION_CONTEXT = "impression.context"
        const val ID_KNOWLEDGE_CONTEXT = "knowledge.context"
        const val ID_USER_PROFILE = "user.profile"
        const val ID_VOICE_PLF = "voice.plf"
        const val ID_OUTPUT_CONTRACT = "output.contract"

        /**
         * 默认语义段定义（对应 Persona Runtime 2.0 计划书 §4.1 的初始分类）。
         * required=true 的核心段：app.foundation（安全边界）、persona.identity（角色身份/核心人设）、
         * output.contract（输出协议）——预算不足时不会被丢弃或截断。
         */
        val DEFAULT_SPECS: List<PromptSegmentSpec> = listOf(
            PromptSegmentSpec(ID_APP_FOUNDATION, PromptCategory.FOUNDATION, priority = 10, required = true, description = "应用基本约束/安全边界"),
            PromptSegmentSpec(ID_PERSONA_IDENTITY, PromptCategory.PERSONA, priority = 20, required = true, description = "角色身份/核心人设"),
            PromptSegmentSpec(ID_PERSONA_TRAITS, PromptCategory.PERSONA, priority = 25, description = "核心人格倾向"),
            PromptSegmentSpec(ID_PERSONA_VALUES, PromptCategory.PERSONA, priority = 26, description = "价值观与原则"),
            PromptSegmentSpec(ID_PERSONA_CANON, PromptCategory.PERSONA, priority = 27, description = "原作事实约束"),
            PromptSegmentSpec(ID_SCENE_MODE, PromptCategory.SCENE, priority = 30, description = "online/offline/director 场景"),
            PromptSegmentSpec(ID_SCENE_CONTINUITY, PromptCategory.SCENE, priority = 35, description = "剧情连续性"),
            PromptSegmentSpec(ID_BEHAVIOR_DECISION, PromptCategory.BEHAVIOR, priority = 40, description = "当前行为决策"),
            PromptSegmentSpec(ID_STATE_EMOTION, PromptCategory.STATE, priority = 45, description = "当前情绪"),
            PromptSegmentSpec(ID_STATE_ENERGY, PromptCategory.STATE, priority = 46, description = "当前精力"),
            PromptSegmentSpec(ID_RELATIONSHIP_CONTEXT, PromptCategory.RELATIONSHIP, priority = 50, description = "当前关系"),
            PromptSegmentSpec(ID_MEMORY_CONTEXT, PromptCategory.MEMORY, priority = 60, description = "Memory V2 召回"),
            PromptSegmentSpec(ID_IMPRESSION_CONTEXT, PromptCategory.IMPRESSION, priority = 65, description = "人工确认的印象"),
            PromptSegmentSpec(ID_KNOWLEDGE_CONTEXT, PromptCategory.KNOWLEDGE, priority = 70, description = "知识库资料"),
            PromptSegmentSpec(ID_USER_PROFILE, PromptCategory.USER, priority = 75, description = "用户资料"),
            PromptSegmentSpec(ID_VOICE_PLF, PromptCategory.VOICE, priority = 80, description = "PLF 语言特征"),
            PromptSegmentSpec(ID_OUTPUT_CONTRACT, PromptCategory.OUTPUT, priority = 90, required = true, description = "唯一输出协议"),
        )

        /** 默认注册表：17 个语义段 + 读取 context.values[id] 的默认提供者。 */
        fun default(): PromptRegistry {
            val registry = PromptRegistry()
            for (spec in DEFAULT_SPECS) {
                registry.register(spec, PromptSegmentContent { ctx -> ctx.value(spec.id) })
            }
            return registry
        }
    }
}
