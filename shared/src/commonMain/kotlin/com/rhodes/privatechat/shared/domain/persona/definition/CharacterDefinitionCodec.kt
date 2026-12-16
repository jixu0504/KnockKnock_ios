package com.rhodes.privatechat.shared.domain.persona.definition

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * Character Definition JSON 编解码 + 校验（M2-A）。
 *
 * 约定（设计文档 §4.1 / R1-08 相关）：
 * - [CURRENT_SCHEMA_VERSION] = 1；[SUPPORTED_SCHEMA_VERSIONS] = {1}（未知版本 → Invalid(UNSUPPORTED_SCHEMA_VERSION) → 调用方回退原文）。
 * - 解析：未知字段**忽略**（`ignoreUnknownKeys = true`，向前兼容）；可选字段缺失取默认值（**不因可选字段缺失丢弃整个人格**）。
 * - 原始 JSON 原文存库（profile_json 不做重编码），读时校验；不修改、不覆盖原文。
 * - 校验失败 → [DefinitionValidation.Invalid]（含稳定 code）；**不得成为有效 active Definition**（由 Repository 保证）。
 * - 这里是纯函数，不读数据库、不调模型、不读写 [operators] 原字段。
 */
object CharacterDefinitionCodec {

    const val CURRENT_SCHEMA_VERSION: Int = 1
    val SUPPORTED_SCHEMA_VERSIONS: Set<Int> = setOf(1)

    /** profile_json 文本上限（防呆；正常人格定义远小于此）。 */
    const val MAX_PROFILE_JSON_CHARS: Int = 64 * 1024

    /** 规范化输出（写库时用 encodeToString）；读解析用宽容 Json。 */
    private val encodeJson = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    private val decodeJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = false
    }

    /** 编码（写新版本时用）。 */
    fun encode(profile: CharacterDefinitionProfile): String =
        encodeJson.encodeToString(CharacterDefinitionProfile.serializer(), profile)

    /**
     * 解析 + 校验 profile_json。
     *
     * 顺序：大小/空白 → JSON 语法 → 必须对象 → 结构反序列化 → schema_version → 语义校验。
     */
    fun parse(rawJson: String): DefinitionValidation {
        if (rawJson.isBlank()) {
            return DefinitionValidation.Invalid(DefinitionErrorCode.BLANK_JSON, "profile_json 为空")
        }
        if (rawJson.length > MAX_PROFILE_JSON_CHARS) {
            return DefinitionValidation.Invalid(
                DefinitionErrorCode.TOO_LARGE,
                "profile_json 长度 ${rawJson.length} 超过上限 $MAX_PROFILE_JSON_CHARS",
            )
        }
        val element: JsonElement = try {
            decodeJson.parseToJsonElement(rawJson)
        } catch (t: Throwable) {
            return DefinitionValidation.Invalid(DefinitionErrorCode.JSON_SYNTAX, t.message ?: "JSON 语法错误")
        }
        if (element !is JsonObject) {
            return DefinitionValidation.Invalid(DefinitionErrorCode.NOT_OBJECT, "profile_json 顶层必须是 JSON 对象")
        }
        // schema_version 先判（未知版本不得当有效数据；缺失按 CURRENT 处理？——缺失视为不支持，避免猜测结构）
        val svElement = element["schema_version"]
        val schemaVersion: Int = when {
            svElement == null -> return DefinitionValidation.Invalid(
                DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION,
                "缺少 schema_version 字段",
            )
            else -> {
                val p = svElement as? JsonPrimitive
                p?.intOrNull ?: return DefinitionValidation.Invalid(
                    DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION,
                    "schema_version 不是整数: ${svElement}",
                )
            }
        }
        if (schemaVersion !in SUPPORTED_SCHEMA_VERSIONS) {
            return DefinitionValidation.Invalid(
                DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION,
                "不支持的 schema_version=$schemaVersion（支持: $SUPPORTED_SCHEMA_VERSIONS）",
            )
        }
        val profile: CharacterDefinitionProfile = try {
            decodeJson.decodeFromJsonElement(CharacterDefinitionProfile.serializer(), element)
        } catch (t: Throwable) {
            return DefinitionValidation.Invalid(DefinitionErrorCode.JSON_SYNTAX, "结构不符合 schema: ${t.message ?: t::class.simpleName}")
        }
        return validateSemantics(profile)
    }

    /** 语义校验（范围/唯一性/必填文本）。 */
    fun validateSemantics(profile: CharacterDefinitionProfile): DefinitionValidation {
        if (profile.schemaVersion !in SUPPORTED_SCHEMA_VERSIONS) {
            return DefinitionValidation.Invalid(
                DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION,
                "不支持的 schema_version=${profile.schemaVersion}",
            )
        }
        // traits / social traits: id 非空、唯一；level ∈ [0,1]
        val traitIds = mutableSetOf<String>()
        profile.coreTraits.forEachIndexed { index, t ->
            if (t.id.isBlank()) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.EMPTY_REQUIRED_TEXT, "core_traits[$index].id 为空")
            }
            if (!traitIds.add(t.id)) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.DUPLICATE_TRAIT_ID, "core_traits 重复 id: ${t.id}")
            }
            if (t.level.isNaN() || t.level < 0.0 || t.level > 1.0) {
                return DefinitionValidation.Invalid(
                    DefinitionErrorCode.TRAIT_LEVEL_OUT_OF_RANGE,
                    "core_traits[${t.id}].level=${t.level} 超出 [0,1]",
                )
            }
        }
        val socialIds = mutableSetOf<String>()
        profile.socialTraits.forEachIndexed { index, t ->
            if (t.id.isBlank()) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.EMPTY_REQUIRED_TEXT, "social_traits[$index].id 为空")
            }
            if (!socialIds.add(t.id)) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.DUPLICATE_TRAIT_ID, "social_traits 重复 id: ${t.id}")
            }
            if (t.level.isNaN() || t.level < 0.0 || t.level > 1.0) {
                return DefinitionValidation.Invalid(
                    DefinitionErrorCode.TRAIT_LEVEL_OUT_OF_RANGE,
                    "social_traits[${t.id}].level=${t.level} 超出 [0,1]",
                )
            }
        }
        val seenValues = mutableSetOf<String>()
        profile.values.forEachIndexed { index, v ->
            if (v.value.isBlank()) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.EMPTY_REQUIRED_TEXT, "values[$index].value 为空")
            }
            if (!seenValues.add(v.value.trim())) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.DUPLICATE_VALUE, "values 重复: ${v.value}")
            }
            if (v.priority < 1) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.VALUE_PRIORITY_INVALID, "values[${v.value}].priority=${v.priority} 必须 ≥1")
            }
        }
        profile.behavioralPatterns.forEachIndexed { index, p ->
            if (p.situation.isBlank() || p.tendency.isBlank()) {
                return DefinitionValidation.Invalid(
                    DefinitionErrorCode.EMPTY_REQUIRED_TEXT,
                    "behavioral_patterns[$index] 的 situation/tendency 不能为空",
                )
            }
        }
        profile.extraDimensions.forEachIndexed { index, d ->
            if (d.id.isBlank()) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.EMPTY_REQUIRED_TEXT, "extra_dimensions[$index].id 为空")
            }
        }
        profile.canonConstraints.forEachIndexed { index, c ->
            if (c.isBlank()) {
                return DefinitionValidation.Invalid(DefinitionErrorCode.EMPTY_REQUIRED_TEXT, "canon_constraints[$index] 为空")
            }
        }
        return DefinitionValidation.Valid(profile.copy(schemaVersion = profile.schemaVersion))
    }

    /** 从 JSON 对象里读 schema_version（不做完整解析；诊断/日志用）。 */
    fun peekSchemaVersion(rawJson: String): Int? {
        val el = try { decodeJson.parseToJsonElement(rawJson) } catch (_: Throwable) { return null }
        val obj = el as? JsonObject ?: return null
        return (obj["schema_version"] as? JsonPrimitive)?.intOrNull
    }

    /** 兼容不同 JSON 元素类型的辅助（测试用）。 */
    @Suppress("unused")
    internal fun isJsonArray(el: JsonElement): Boolean = el is JsonArray
}
