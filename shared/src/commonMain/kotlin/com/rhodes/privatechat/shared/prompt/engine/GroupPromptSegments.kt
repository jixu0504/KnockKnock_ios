package com.rhodes.privatechat.shared.prompt.engine

/**
 * M1-D-B · 群聊 Prompt Segment 注册表（仅定义与默认 provider；**未接入** DefaultGroupPromptAssembler，
 * 仅在 `prompt_engine_v2_enabled=true` 且 M1-D-C 接线后才生效）。
 *
 * 复用 M1-B 的 [PromptSegmentSpec] / [PromptRegistry] / [PromptAssemblyContext] /
 * [PromptSegmentCondition] / [PromptCategory]，不另建 Registry / Assembler。
 *
 * 顺序（priority 升序，与 0.6.0 DefaultGroupPromptAssembler 的 system 拼接顺序一致）：
 *
 *   app.foundation(10, required)   = GroupPromptTexts.safetyBoundary()
 *   behavior.base(15)              = promptSource.behaviorModule(mode)（自定义 prompt_behavior_group_<mode> 或 groupBehavior）
 *   scene.mode(20)                 = GroupPromptTexts.foundation(mode) + modeHistoryBoundary(mode)（临时群：TempGroupDirectorFrame.foundation() + modeHistoryBoundary("offline")）
 *   persona.identity(25, required) = renderedTemplate（群聊模板 system 层：成员名册/群名/群规则/用户资料等占位符的渲染结果）
 *   scene.temp_group(28, 条件)      = tempGroupPrivateContext + TempGroupDirectorFrame.PRESENCE_BLOCK（仅 flags["isTempGroup"]==true）
 *   relationship.context(50)       = 成员关系提示（Legacy 当前经模板占位符 GROUP_RELATION_HINTS/RELATION_HINTS 注入；可选段）
 *   memory.context(60)             = 群聊 Memory V2（Legacy 当前经模板占位符 MEMORY_V2_CONTEXT/SHARED_MEMORIES/MEMORY_ANCHORS 注入；可选段）
 *   knowledge.context(70)          = 知识库（Legacy 当前经模板占位符 __KNOWLEDGE_BASE_CONTEXT 注入；可选段）
 *   user.profile(75)               = 用户资料（Legacy 当前经模板占位符 USER_NAME/USER_GENDER/USER_BIO 注入；可选段）
 *   voice.plf(80)                  = plf.systemSuffix(PlfSurface.GROUP)
 *   output.contract(90, required)  = GroupPromptContractText.unified(mode, settings)（群聊回合状态 7 字段的唯一字段定义）
 *   output.narration(92)           = PromptModuleDefaults.narrationProtocol(mode)（仅 offline/director；导演群聊约束已在 unified 内，不在此重复）
 *   output.checklist(95)           = GroupPromptContractText.checklist(mode, settings)（去重版：不含回合状态字段定义）
 *
 * 不注册（有意保留在原链路，见 docs/敲敲-M1-D-B-群聊Segment注册表设计.md）：
 * - `scene.continuity`（群聊连续性 + 上轮成员情绪）→ 属于每轮变化的 runtime user 消息（GroupRuntimeContext 的 continuity 参数），不进 system。
 * - 历史消息 / runtime 上下文 / 本轮用户消息（【本轮用户消息】/【导演指令】/临时群 userTurnLabel /【本轮续聊任务】）/ 互动变化提示 / 输出清单消息体
 *   → 均为 AiMessage(user) 或确定性业务逻辑，不进 system Segment。
 *
 * 注意（预算/核心保护）：M1-B 的 PromptAssembler 已有规则——`required=true` 的段不参与预算丢弃、
 * 也不会被 maxChars 截断（预算不足时只丢最低优先级的可选段，仍超则 warning `core_budget_exceeded`）。
 * 本表把 app.foundation / persona.identity / output.contract 标为 required，从而保护安全边界、成员身份规则与群聊回合状态契约。
 * 本阶段不修改 Engine 的预算策略。
 */
object GroupPromptSegments {

    /** Legacy：auto 轮次传给组装器的 `mode` 仍是真实模式（online/offline/director）；只有模板的 templateMode 是 "auto"。 */
    const val TEMPLATE_MODE_AUTO: String = "auto"

    /** 与 Legacy `templateMode = if (isAuto) "auto" else mode` 一致（仅决定模板选择，不是 Segment 的 mode）。 */
    fun templateMode(mode: String, isAuto: Boolean): String = if (isAuto) TEMPLATE_MODE_AUTO else mode

    const val ID_SCENE_MODE = "scene.mode"
    const val ID_SCENE_TEMP_GROUP = "scene.temp_group"
    const val ID_OUTPUT_CHECKLIST = "output.checklist"

    /** 临时群开关（PromptAssemblyContext.flags 的键；不新增运行时状态系统）。 */
    const val FLAG_IS_TEMP_GROUP = "isTempGroup"

    val SPECS: List<PromptSegmentSpec> = listOf(
        PromptSegmentSpec(
            id = PromptRegistry.ID_APP_FOUNDATION,
            category = PromptCategory.FOUNDATION,
            priority = 10,
            type = "group",
            required = true,
            description = "应用保护规则（GroupPromptTexts.safetyBoundary）",
        ),
        PromptSegmentSpec(
            id = PrivatePromptSegments.ID_BEHAVIOR_BASE,
            category = PromptCategory.BEHAVIOR,
            priority = 15,
            type = "group",
            description = "群聊行为模块（promptSource.behaviorModule(mode)）",
        ),
        PromptSegmentSpec(
            id = ID_SCENE_MODE,
            category = PromptCategory.SCENE,
            priority = 20,
            type = "group",
            description = "群聊回复原则 + 历史边界（GroupPromptTexts.foundation + modeHistoryBoundary）",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_PERSONA_IDENTITY,
            category = PromptCategory.PERSONA,
            priority = 25,
            type = "group",
            required = true,
            description = "群聊模板 system 层（成员名册/群名/群规则/用户资料等，renderedTemplate）",
        ),
        PromptSegmentSpec(
            id = ID_SCENE_TEMP_GROUP,
            category = PromptCategory.SCENE,
            priority = 28,
            type = "group",
            description = "临时群私聊背景块 + 在场判定块（仅 tmpgroup_ 会话）",
            condition = PromptSegmentCondition { ctx -> ctx.flag(FLAG_IS_TEMP_GROUP) },
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_RELATIONSHIP_CONTEXT,
            category = PromptCategory.RELATIONSHIP,
            priority = 50,
            type = "group",
            description = "成员关系提示（Legacy 经模板占位符注入；V2 可选独立段）",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_MEMORY_CONTEXT,
            category = PromptCategory.MEMORY,
            priority = 60,
            type = "group",
            description = "群聊 Memory V2（Legacy 经模板占位符注入；V2 可选独立段）",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_KNOWLEDGE_CONTEXT,
            category = PromptCategory.KNOWLEDGE,
            priority = 70,
            type = "group",
            description = "Knowledge（Legacy 经模板占位符注入；V2 可选独立段）",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_USER_PROFILE,
            category = PromptCategory.USER,
            priority = 75,
            type = "group",
            description = "用户资料（Legacy 经模板占位符注入；V2 可选独立段）",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_VOICE_PLF,
            category = PromptCategory.VOICE,
            priority = 80,
            type = "group",
            description = "群聊 PLF 个人语言指纹后缀（PlfSurface.GROUP）",
        ),
        PromptSegmentSpec(
            id = PromptRegistry.ID_OUTPUT_CONTRACT,
            category = PromptCategory.OUTPUT,
            priority = 90,
            type = "group",
            required = true,
            description = "群聊统一输出协议（GroupPromptContractText.unified，回合状态 7 字段唯一字段定义）",
        ),
        PromptSegmentSpec(
            id = PrivatePromptSegments.ID_OUTPUT_NARRATION,
            category = PromptCategory.OUTPUT,
            priority = 92,
            type = "group",
            modes = setOf("offline", "director"),
            description = "旁白协议（PromptModuleDefaults.narrationProtocol(mode)；online 不注入）",
        ),
        PromptSegmentSpec(
            id = PrivatePromptSegments.ID_LANGUAGE_MODE,
            category = PromptCategory.VOICE,
            priority = 93,
            type = "group",
            description = "语言模式规则（与 Legacy 一致的 LanguageModeRule.TEXT；仅注入一次）",
        ),
        PromptSegmentSpec(
            id = ID_OUTPUT_CHECKLIST,
            category = PromptCategory.OUTPUT,
            priority = 95,
            type = "group",
            // 清单里的指针句指向 system 的【群聊回复格式】→ 真实依赖 output.contract
            dependsOn = listOf(PromptRegistry.ID_OUTPUT_CONTRACT),
            description = "尾部输出检查清单（GroupPromptContractText.checklist，去重版）",
        ),
    )

    /**
     * 构建群聊 V2 注册表（默认 provider 读 PromptAssemblyContext.values[段 id]）。
     * @param includeChecklist M1-D-C 组装 system 时传 false（checklist 在 Legacy 中是独立 user 消息，不是 system 段）；
     *   默认 true 用于注册表测试/报告与需要完整清单的场景。
     */
    fun registry(includeChecklist: Boolean = true): PromptRegistry {
        val registry = PromptRegistry()
        for (spec in SPECS) {
            if (!includeChecklist && spec.id == ID_OUTPUT_CHECKLIST) continue
            registry.register(spec, PromptSegmentContent { ctx -> ctx.value(spec.id) })
        }
        return registry
    }

    /** 作为 system 段的群聊 Segment id（不含 output.checklist——它在 Legacy 里是尾部 user 消息）。 */
    val SYSTEM_SEGMENT_IDS: List<String> = SPECS.filter { it.id != ID_OUTPUT_CHECKLIST }.map { it.id }

    /** 核心（required）群聊段：安全边界、成员身份/角色资料（模板层）、群聊回合状态契约。 */
    val REQUIRED_SEGMENT_IDS: List<String> = SPECS.filter { it.required }.map { it.id }

    /**
     * Legacy 群聊 Prompt 内容 → Segment 映射自检表（测试与设计文档共用）。
     * 值为 null = **有意不迁移**（保留在原有链路：runtime user 消息 / 历史 / 确定性业务逻辑）。
     */
    val LEGACY_BLOCK_TO_SEGMENT: Map<String, String?> = linkedMapOf(
        // —— 迁移为 system Segment ——
        "GroupPromptTexts.safetyBoundary" to PromptRegistry.ID_APP_FOUNDATION,
        "promptSource.behaviorModule(mode)" to PrivatePromptSegments.ID_BEHAVIOR_BASE,
        "GroupPromptTexts.foundation(mode)+modeHistoryBoundary(mode)" to ID_SCENE_MODE,
        "renderedTemplate(群聊模板 system 层，含 MEMBER_PROFILES)" to PromptRegistry.ID_PERSONA_IDENTITY,
        "tempGroupPrivateContext+TempGroupDirectorFrame.PRESENCE_BLOCK(仅 tmpgroup_)" to ID_SCENE_TEMP_GROUP,
        "RELATION_HINTS/GROUP_RELATION_HINTS(模板占位符)" to PromptRegistry.ID_RELATIONSHIP_CONTEXT,
        "MEMORY_V2_CONTEXT/SHARED_MEMORIES/MEMORY_ANCHORS(模板占位符)" to PromptRegistry.ID_MEMORY_CONTEXT,
        "__KNOWLEDGE_BASE_CONTEXT(模板占位符)" to PromptRegistry.ID_KNOWLEDGE_CONTEXT,
        "USER_NAME/USER_GENDER/USER_BIO(模板占位符)" to PromptRegistry.ID_USER_PROFILE,
        "plf.systemSuffix(PlfSurface.GROUP)" to PromptRegistry.ID_VOICE_PLF,
        "groupProtocol(PromptModuleDefaults.outputProtocol(group) / custom)" to PromptRegistry.ID_OUTPUT_CONTRACT,
        "PromptModuleDefaults.narrationProtocol(mode)(+导演群聊旁白约束)" to PrivatePromptSegments.ID_OUTPUT_NARRATION,
        "LanguageModeRule.TEXT" to PrivatePromptSegments.ID_LANGUAGE_MODE,
        "GroupPromptTexts.outputChecklist(去重版)" to ID_OUTPUT_CHECKLIST,
        // —— 有意不迁移：保留在原有链路 ——
        "groupContinuityBlock+上轮成员情绪(runtime user 消息)" to null,
        "scene.continuity(候选表里提出；实际属每轮变化 runtime 上下文)" to null,
        "历史消息(AiMessage user/assistant)" to null,
        "GroupRuntimeContext runtime 上下文(AiMessage user)" to null,
        "本轮用户消息/导演指令/userTurnLabel/【本轮续聊任务】" to null,
        "【本轮互动变化】(pendingModeTransition)" to null,
        "成员权限守卫(全员禁言/名册未解析异常)" to null,
        "GroupOutputBudget 输出上限" to null,
        "内容重试要求(GroupPromptTexts.contentRetryRequirement)" to null,
    )
}
