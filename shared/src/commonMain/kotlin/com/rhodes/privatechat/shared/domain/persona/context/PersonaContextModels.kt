package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionContent
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.state.EmotionEntry

/**
 * M2-E · Persona Context 结构化模型。
 *
 * 设计依据：M2 总体设计 §8.1（PersonaContextBuilder）、§9（Prompt Engine 接入）、§10（共享核心 + 业务适配）；
 * M2-E 设计 `docs/敲敲-M2-E-Design-01-PersonaContext与聊天链路集成设计.md`。
 *
 * 边界：
 * - 本模型与 Builder 只**读取**既有模块：CharacterDefinitionResolver / CharacterStateRepository /
 *   BehaviorDecisionRepository / operators 关系列 / 可选外部源（Memory V2、impressions、PLF、Knowledge）。
 * - 不写数据库、不修改 Definition、不写 Relationship、不重新实现 Decay / 规则 / 记忆检索。
 * - 不包含原始 privatePrompt 的复制字段：结构化 Definition 缺失时由既有 Legacy 模板通道继续提供；
 *   Renderer 不会把 privatePrompt 原文当运行时上下文再注入一次。
 * - Memory / PLF / Knowledge 文本只进入模型用于来源追溯/诊断；私聊/群聊 Prompt 仍走既有注入通道，
 *   以避免重复注入（见 Renderer 注释）。
 */

/** 构建 PersonaContext 的最小请求。 */
data class PersonaContextRequest(
    val characterId: String,
    /** 角色会话 ID：私聊 = chat session id（session_xxx）；群聊 = 群 ID（group_xxx）。空串表示无会话状态。 */
    val sessionId: String,
    /** 真实 turnId（私聊 = reply_turns.turnId；群聊 = 群 reply_turn id 或 auto:<group>:<token>）。 */
    val turnId: String,
    /** M2-D 决策阶段：pre / post。 */
    val phase: String,
    val nowMs: Long,
    /** 召回/匹配查询文本（用户本轮消息或最近上下文摘要）。 */
    val queryText: String,
    /** private / group。 */
    val surface: String = SURFACE_PRIVATE,
    /** 私聊模式或群聊模式（online/offline/director）；用于 PLF 召回/诊断。 */
    val mode: String = "",
) {
    companion object {
        const val SURFACE_PRIVATE = "private"
        const val SURFACE_GROUP = "group"
    }
}

/** 结构化 Definition 段（仅来自 active 且通过校验的 M2-A Definition；Legacy 回退时为空）。 */
data class PersonaDefinitionContext(
    val characterId: String,
    val version: Long,
    val profile: CharacterDefinitionProfile,
)

/** 运行时状态的内存视图（来自 CharacterStateRepository 的只读衰减视图；不是新真相来源）。 */
data class PersonaRuntimeSnapshot(
    val emotions: List<EmotionEntry>,
    val energy: Double,
    val socialBattery: Double,
    val revision: Long,
    val protected: Boolean,
)

data class PersonaSessionSnapshot(
    val tension: Double,
    val tempEmotions: List<EmotionEntry>,
    val revision: Long,
    val protected: Boolean,
)

/** 已持久化的单条 BehaviorDecision 视图（只来自 BehaviorDecisionRepository 的数据库行）。 */
data class PersonaBehaviorDecisionView(
    val decisionId: String,
    val scope: String,
    val status: String,
    val origin: String,
    val inputRevision: Long,
    val content: BehaviorDecisionContent,
    val ruleIds: List<String>,
    val confidence: Double?,
    val failureReason: String,
    val appliedEventIds: List<String>,
    /** 仅当 status ∈ {applied, partially_applied, fallback} 且内容合法时为 true；rejected 永不生效。 */
    val effective: Boolean,
)

data class PersonaBehaviorContext(
    val phase: String,
    /** 本 turn + phase 的已持久化决策（global / session 可能多条）；按 scope 排序，不含内存 Draft。 */
    val decisions: List<PersonaBehaviorDecisionView> = emptyList(),
    val rejectedCount: Int = 0,
) {
    /** 实际生效的决策（供 Prompt 使用的唯一来源；排除 rejected）。 */
    val effectiveDecisions: List<PersonaBehaviorDecisionView> get() = decisions.filter { it.effective }
    val hasAnyDecisionRow: Boolean get() = decisions.isNotEmpty()
}

/** 关系只读视图（字符串关系标签 + 数值仅作模型溯源；Renderer 不把数值转成指令）。 */
data class PersonaRelationshipSummary(
    val relationLabel: String,
    val intimacy: Long?,
)

/** 印象条目（仅 active/frozen 有效集进入 Builder；rejected 不进入）。 */
data class PersonaImpressionItem(
    val id: Long,
    val subject: String,
    val predicate: String,
    val value: String,
    val layer: String,
    val confidence: Double,
    val status: String,
    val updatedAt: Long,
)

/** 可选来源返回的文本块，可携带过期时间。 */
data class PersonaOptionalBlock(
    val text: String,
    val expiresAtMs: Long? = null,
)

/** 来源状态（用于 Context Provenance / Diagnostics）。 */
object PersonaSourceStatus {
    const val OK = "ok"
    const val EMPTY = "empty"
    const val UNAVAILABLE = "unavailable"
    const val FAILED = "failed"
    const val EXPIRED = "expired"
    const val REJECTED = "rejected"
    const val SKIPPED = "skipped"
}

data class PersonaContextProvenance(
    val source: String,
    val status: String,
    val detail: String = "",
)

/** 最终不可变上下文模型。 */
data class PersonaContext(
    val characterId: String,
    val sessionId: String,
    val turnId: String,
    val phase: String,
    val surface: String,
    val mode: String,
    val nowMs: Long,
    val definition: PersonaDefinitionContext? = null,
    /** structured / legacy_fallback / unavailable / none */
    val definitionSource: String = DEFINITION_NONE,
    val definitionDiagnostic: String = "",
    val runtimeGlobal: PersonaRuntimeSnapshot? = null,
    val runtimeSession: PersonaSessionSnapshot? = null,
    val behavior: PersonaBehaviorContext = PersonaBehaviorContext(phase = phase),
    val relationship: PersonaRelationshipSummary? = null,
    /** 相关记忆（Memory V2 渲染文本；仅模型/追溯，不用于新增 Prompt 段以免重复注入）。 */
    val memories: List<PersonaOptionalBlock> = emptyList(),
    /** 相关印象（有效集 active/frozen）。 */
    val impressions: List<PersonaImpressionItem> = emptyList(),
    /** PLF 文本（仅模型/追溯；Prompt 仍走既有 voice.plf 段）。 */
    val plfContext: PersonaOptionalBlock? = null,
    /** Knowledge 文本（仅模型/追溯；Prompt 仍走既有 knowledge.context / 模板占位符）。 */
    val knowledgeContext: PersonaOptionalBlock? = null,
    val provenance: List<PersonaContextProvenance> = emptyList(),
    val diagnostics: List<String> = emptyList(),
    val globalRevision: Long = 0L,
    val sessionRevision: Long = 0L,
    val builtAtMs: Long = 0L,
) {
    companion object {
        const val DEFINITION_STRUCTURED = "structured"
        const val DEFINITION_LEGACY_FALLBACK = "legacy_fallback"
        const val DEFINITION_UNAVAILABLE = "unavailable"
        const val DEFINITION_NONE = "none"
    }
}

/** 群聊一次组的成员上下文集合（核心 Builder 共享，群聊适配器填充）。 */
data class PersonaGroupContext(
    val groupId: String,
    val turnId: String,
    val phase: String,
    val members: List<PersonaContext>,
    val diagnostics: List<String> = emptyList(),
)
