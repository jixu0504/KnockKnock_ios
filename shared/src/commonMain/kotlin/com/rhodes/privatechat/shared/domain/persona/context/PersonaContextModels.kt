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
object PersonaContextSurface {
    const val PRIVATE = "private"
    const val GROUP = "group"
    const val TEMPORARY_GROUP = "temporary_group"

    fun isKnown(value: String): Boolean = value == PRIVATE || value == GROUP || value == TEMPORARY_GROUP
}

object PersonaContextDataClass {
    const val CHARACTER_INTERNAL = "character_internal"
    const val PRIVATE_USER_CHARACTER = "private_user_character"
    const val MEMBER_SCOPED_PRIVATE = "member_scoped_private"
    const val PUBLIC_GROUP_CONTEXT = "public_group_context"
}

object PersonaContextVisibility {
    const val PRIVATE = "private"
    const val SAFE_TO_SHARE = "safe_to_share"
    const val PUBLIC_GROUP = "public_group"
    const val UNKNOWN = "unknown"
}

/**
 * M2-F-02 · Persona Context 跨场景访问策略（默认 fail-closed）。
 *
 * 规则（与 M2-F-01 技术债审计一致，全部由 Builder/来源共同执行）：
 * - surface 必须是已知值（private / group / temporary_group）；未知值不查询任何可选来源。
 * - Relationship 仅 private 可读；group / temporary_group 跳过，避免把全局私聊关系带入群聊。
 * - Memory / PLF / Knowledge / impressions 查询：
 *     private 允许；group / temporary_group 仅当 characterId 属于当前 groupMemberIds 时允许。
 * - 可选文本块除了元数据声明（ownerCharacterId / sessionId / sourceSurface / dataClass / visibility）必须与请求完全匹配外：
 *     private  → visibility=private 且 dataClass=private_user_character；
 *     group    → visibility ∈ {safe_to_share, public_group} 且 dataClass=public_group_context；
 *     temporary_group → visibility=public_group 且 dataClass=public_group_context（仅显式公开群摘要，默认不注入任何私聊文本）。
 * - impressions：生产 SQL 已在查询层按 owner + characterId 精确过滤（兼容旧行 characterId='' 仅限 owner 归属）；
 *   group / temporary_group 在 Builder 再要求条目显式 characterId 等于当前成员（不允许旧空白行或无归属条目）。
 */
object PersonaContextAccessPolicy {
    fun allowsRelationship(surface: String): Boolean = surface == PersonaContextSurface.PRIVATE

    fun allowsOptionalQuery(request: PersonaContextRequest): Boolean {
        if (request.characterId.isBlank() || !PersonaContextSurface.isKnown(request.surface)) return false
        return when (request.surface) {
            PersonaContextSurface.PRIVATE -> true
            PersonaContextSurface.GROUP, PersonaContextSurface.TEMPORARY_GROUP -> request.groupMemberIds.contains(request.characterId)
            else -> false
        }
    }

    fun allowsOptionalQuery(request: PersonaContextSourceRequest): Boolean {
        if (request.characterId.isBlank() || !PersonaContextSurface.isKnown(request.surface)) return false
        return when (request.surface) {
            PersonaContextSurface.PRIVATE -> true
            PersonaContextSurface.GROUP, PersonaContextSurface.TEMPORARY_GROUP -> request.groupMemberIds.contains(request.characterId)
            else -> false
        }
    }

    fun allowsOptionalBlock(request: PersonaContextRequest, block: PersonaOptionalBlock): Boolean {
        if (!allowsOptionalQuery(request)) return false
        if (block.text.isBlank()) return false
        if (block.ownerCharacterId != request.characterId) return false
        if (block.sessionId != request.sessionId) return false
        if (block.sourceSurface != request.surface) return false
        return when (request.surface) {
            PersonaContextSurface.PRIVATE ->
                block.visibility == PersonaContextVisibility.PRIVATE &&
                    block.dataClass == PersonaContextDataClass.PRIVATE_USER_CHARACTER
            PersonaContextSurface.GROUP ->
                block.visibility in setOf(PersonaContextVisibility.SAFE_TO_SHARE, PersonaContextVisibility.PUBLIC_GROUP) &&
                    block.dataClass == PersonaContextDataClass.PUBLIC_GROUP_CONTEXT
            PersonaContextSurface.TEMPORARY_GROUP ->
                block.visibility == PersonaContextVisibility.PUBLIC_GROUP &&
                    block.dataClass == PersonaContextDataClass.PUBLIC_GROUP_CONTEXT
            else -> false
        }
    }

    fun allowsImpressionsItem(request: PersonaContextRequest, item: PersonaImpressionItem): Boolean {
        if (!allowsOptionalQuery(request)) return false
        return when (request.surface) {
            PersonaContextSurface.PRIVATE -> item.characterId.isBlank() || item.characterId == request.characterId
            else -> item.characterId == request.characterId
        }
    }
}

/** 可选上下文来源的统一、不可变访问请求。 */
data class PersonaContextSourceRequest(
    val characterId: String,
    val sessionId: String,
    val turnId: String,
    val phase: String,
    val surface: String,
    val mode: String,
    val queryText: String,
    val groupMemberIds: Set<String> = emptySet(),
)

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
    /** 群聊成员身份集合；私聊为空。 */
    val groupMemberIds: Set<String> = emptySet(),
) {
    fun sourceRequest(): PersonaContextSourceRequest = PersonaContextSourceRequest(
        characterId = characterId,
        sessionId = sessionId,
        turnId = turnId,
        phase = phase,
        surface = surface,
        mode = mode,
        queryText = queryText,
        groupMemberIds = groupMemberIds,
    )

    companion object {
        const val SURFACE_PRIVATE = PersonaContextSurface.PRIVATE
        const val SURFACE_GROUP = PersonaContextSurface.GROUP
        const val SURFACE_TEMPORARY_GROUP = PersonaContextSurface.TEMPORARY_GROUP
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
    val characterId: String = "",
)

/** 可选来源返回的文本块，可携带过期时间。 */
data class PersonaOptionalBlock(
    val text: String,
    val expiresAtMs: Long? = null,
    val ownerCharacterId: String = "",
    val sessionId: String = "",
    val dataClass: String = PersonaContextDataClass.PRIVATE_USER_CHARACTER,
    val visibility: String = PersonaContextVisibility.UNKNOWN,
    val sourceSurface: String = "",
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
