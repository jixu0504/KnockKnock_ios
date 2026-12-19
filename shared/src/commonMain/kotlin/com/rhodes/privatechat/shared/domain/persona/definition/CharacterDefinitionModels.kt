package com.rhodes.privatechat.shared.domain.persona.definition

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * M2-A · 角色静态人格结构化定义（Character Definition）。
 *
 * 设计依据：docs/敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md §4.1（profile_json schema_version=1）。
 * 只描述**静态人格**；不包含情绪/精力/社交电量/关系/行为决策等动态状态（属 M2-B..M2-F）。
 *
 * 三版本区分（不可混用）：
 * - 数据库 schema 版本：PRAGMA user_version / RhodesDatabase.Schema.version（M2-A 后 = 36）；
 * - Character Definition 的 `schema_version`：profile_json 结构版本（当前 1，见 [CharacterDefinitionCodec.CURRENT_SCHEMA_VERSION]）；
 * - 业务版本 `version`：每角色自增的整数（1,2,3…），每次修改新增一行，旧版本只读保留。
 */
@Serializable
data class CharacterDefinitionProfile(
    @SerialName("schema_version") val schemaVersion: Int = CharacterDefinitionCodec.CURRENT_SCHEMA_VERSION,
    val identity: IdentitySection = IdentitySection(),
    @SerialName("core_traits") val coreTraits: List<TraitSpec> = emptyList(),
    val values: List<ValueSpec> = emptyList(),
    @SerialName("social_traits") val socialTraits: List<SocialTraitSpec> = emptyList(),
    @SerialName("behavioral_patterns") val behavioralPatterns: List<BehaviorPatternSpec> = emptyList(),
    @SerialName("canon_constraints") val canonConstraints: List<String> = emptyList(),
    @SerialName("speech_profile_ref") val speechProfileRef: String = "",
    @SerialName("unstructured_notes") val unstructuredNotes: List<String> = emptyList(),
    @SerialName("extra_dimensions") val extraDimensions: List<ExtraDimensionSpec> = emptyList(),
) {
    /** 是否「空人格」（所有内容维度都为空）。空定义允许存在（草稿），但无内容时调用方应回退原文。 */
    val isEmpty: Boolean
        get() = identity.role.isBlank() && identity.background.isEmpty() && identity.affiliation.isEmpty() &&
            coreTraits.isEmpty() && values.isEmpty() && socialTraits.isEmpty() && behavioralPatterns.isEmpty() &&
            canonConstraints.isEmpty() && speechProfileRef.isBlank() && unstructuredNotes.isEmpty() &&
            extraDimensions.isEmpty()
}

/** 身份与基本设定。 */
@Serializable
data class IdentitySection(
    val role: String = "",
    val background: List<String> = emptyList(),
    val affiliation: List<String> = emptyList(),
)

/** 核心性格特征：level 0..1 为倾向参考（渲染成文字描述，不直接当数值进 Prompt）。 */
@Serializable
data class TraitSpec(
    val id: String,
    val level: Double = 0.5,
    val note: String = "",
)

/** 价值观 / 原则。priority 越小越优先（1 = 最高）。 */
@Serializable
data class ValueSpec(
    val value: String,
    val priority: Int = 1,
    val note: String = "",
)

/** 社交特征。 */
@Serializable
data class SocialTraitSpec(
    val id: String,
    val level: Double = 0.5,
    val behavior: String = "",
)

/** 稳定行为倾向：情境 → 倾向。 */
@Serializable
data class BehaviorPatternSpec(
    val situation: String,
    val tendency: String,
)

/** 角色专属扩展维度（不强制统一七维模型）。 */
@Serializable
data class ExtraDimensionSpec(
    val id: String,
    val note: String = "",
)

/** 数据库中的一行 character_definitions。 */
data class CharacterDefinitionRecord(
    val characterId: String,
    val version: Long,
    val schemaVersion: Long,
    val profileJson: String,
    val source: String,
    val privatePromptHash: String,
    val groupPromptHash: String,
    val isActive: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 合法 source 取值。 */
object CharacterDefinitionSource {
    const val MANUAL = "manual"
    const val EXTRACTED = "extracted"
    const val IMPORTED = "imported"
    const val MIGRATED = "migrated"
    const val BUILTIN = "builtin"
    val ALL: Set<String> = setOf(MANUAL, EXTRACTED, IMPORTED, MIGRATED, BUILTIN)
}

/** 校验失败的稳定错误码（可进日志/UI；不抛到聊天主链路）。 */
enum class DefinitionErrorCode {
    BLANK_JSON,
    JSON_SYNTAX,
    NOT_OBJECT,
    UNSUPPORTED_SCHEMA_VERSION,
    TRAIT_LEVEL_OUT_OF_RANGE,
    DUPLICATE_TRAIT_ID,
    DUPLICATE_VALUE,
    VALUE_PRIORITY_INVALID,
    EMPTY_REQUIRED_TEXT,
    TOO_LARGE,
    UNKNOWN_SOURCE,
    /** 数据库列 schema_version 与 profile_json 内 schema_version 不一致（M2-A-Review-02 P3-1）。 */
    SCHEMA_VERSION_COLUMN_MISMATCH,
}

/** 校验结果。 */
sealed interface DefinitionValidation {
    data class Valid(val profile: CharacterDefinitionProfile) : DefinitionValidation
    data class Invalid(val code: DefinitionErrorCode, val detail: String) : DefinitionValidation
}

val DefinitionValidation.profileOrNull: CharacterDefinitionProfile?
    get() = (this as? DefinitionValidation.Valid)?.profile

val DefinitionValidation.errorOrNull: DefinitionValidation.Invalid?
    get() = this as? DefinitionValidation.Invalid

/** 解析（带校验）后的 active 定义查询结果：区分「有效」「无」「有记录但无效（须回退原文）」。 */
sealed interface ActiveDefinitionLookup {
    data class Valid(val record: CharacterDefinitionRecord, val profile: CharacterDefinitionProfile) : ActiveDefinitionLookup
    data class Invalid(val record: CharacterDefinitionRecord, val error: DefinitionValidation.Invalid) : ActiveDefinitionLookup
    data object None : ActiveDefinitionLookup
}

/** 角色人格来源裁决结果（Legacy 兼容 / 回退规则 §4.4、§4.5）。 */
sealed interface ResolvedPersonaSource {
    /** 有有效 active Definition：使用结构化人格；原始 privatePrompt 仍然保留在 operators 行里。 */
    data class Structured(
        val record: CharacterDefinitionRecord,
        val profile: CharacterDefinitionProfile,
        val legacyPrivatePrompt: String,
    ) : ResolvedPersonaSource

    /** 无 active Definition，或 active 解析失败/未知 schema：回退原始 privatePrompt（0.6.0 行为）。 */
    data class LegacyFallback(
        val privatePrompt: String,
        val reason: String,
    ) : ResolvedPersonaSource
}
