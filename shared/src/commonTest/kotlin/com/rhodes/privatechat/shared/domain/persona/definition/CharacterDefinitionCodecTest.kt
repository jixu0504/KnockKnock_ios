package com.rhodes.privatechat.shared.domain.persona.definition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M2-A · Character Definition JSON codec / 校验（纯逻辑，无数据库）。 */
class CharacterDefinitionCodecTest {

    private fun validJson(): String = """
        {
          "schema_version": 1,
          "identity": { "role": "档案员", "background": ["在旧档案馆工作"], "affiliation": ["档案馆"] },
          "core_traits": [ { "id": "independence", "level": 0.85, "note": "坚持自己判断" } ],
          "values": [ { "value": "真相优先", "priority": 1, "note": "宁可沉默也不说谎" } ],
          "social_traits": [ { "id": "reserved", "level": 0.7, "behavior": "初次见面话少" } ],
          "behavioral_patterns": [ { "situation": "被质疑", "tendency": "先给出依据再回应" } ],
          "canon_constraints": ["不能离开档案馆编制"],
          "speech_profile_ref": "plf:op_demo",
          "unstructured_notes": ["喜欢在句尾停顿"],
          "extra_dimensions": [ { "id": "collects_keys", "note": "收集旧钥匙" } ]
        }
    """.trimIndent()

    @Test
    fun roundTripPreservesAllFields() {
        val parsed = CharacterDefinitionCodec.parse(validJson())
        assertTrue(parsed is DefinitionValidation.Valid, "应有效: $parsed")
        val p = (parsed as DefinitionValidation.Valid).profile
        assertEquals(1, p.schemaVersion)
        assertEquals("档案员", p.identity.role)
        assertEquals(listOf("在旧档案馆工作"), p.identity.background)
        assertEquals(listOf("档案馆"), p.identity.affiliation)
        assertEquals(1, p.coreTraits.size)
        assertEquals("independence", p.coreTraits[0].id)
        assertEquals(0.85, p.coreTraits[0].level)
        assertEquals("真相优先", p.values[0].value)
        assertEquals(1, p.values[0].priority)
        assertEquals("reserved", p.socialTraits[0].id)
        assertEquals("被质疑", p.behavioralPatterns[0].situation)
        assertEquals(listOf("不能离开档案馆编制"), p.canonConstraints)
        assertEquals("plf:op_demo", p.speechProfileRef)
        assertEquals(listOf("喜欢在句尾停顿"), p.unstructuredNotes)
        assertEquals("collects_keys", p.extraDimensions[0].id)

        // encode → parse 往返稳定
        val encoded = CharacterDefinitionCodec.encode(p)
        val again = CharacterDefinitionCodec.parse(encoded)
        assertTrue(again is DefinitionValidation.Valid)
        assertEquals(p, (again as DefinitionValidation.Valid).profile)
        assertFalse(p.isEmpty)
    }

    @Test
    fun minimalJsonWithOnlySchemaVersionIsValidAndDefaultsRest() {
        val parsed = CharacterDefinitionCodec.parse("""{"schema_version":1}""")
        assertTrue(parsed is DefinitionValidation.Valid, "可选字段缺失不得丢弃人格: $parsed")
        val p = (parsed as DefinitionValidation.Valid).profile
        assertEquals("", p.identity.role)
        assertTrue(p.coreTraits.isEmpty() && p.values.isEmpty() && p.canonConstraints.isEmpty())
        assertTrue(p.isEmpty, "全空定义允许存在（草稿），但应标记 isEmpty 供调用方回退")
    }

    @Test
    fun missingOptionalFieldInsideSectionKeepsOtherFields() {
        val json = """{"schema_version":1,"identity":{"role":"学徒"},"core_traits":[{"id":"curiosity","level":0.9}]}"""
        val p = (CharacterDefinitionCodec.parse(json) as DefinitionValidation.Valid).profile
        assertEquals("学徒", p.identity.role)
        assertTrue(p.identity.background.isEmpty())
        assertEquals("curiosity", p.coreTraits[0].id)
        assertEquals("", p.coreTraits[0].note)
    }

    @Test
    fun unknownFieldsAreIgnoredForForwardCompatibility() {
        val json = """{"schema_version":1,"identity":{"role":"新人","future_field":42},"future_top":[1,2,3]}"""
        val parsed = CharacterDefinitionCodec.parse(json)
        assertTrue(parsed is DefinitionValidation.Valid, "未知字段应被忽略而不是拒绝: $parsed")
        assertEquals("新人", (parsed as DefinitionValidation.Valid).profile.identity.role)
    }

    @Test
    fun rejectsBlankInvalidSyntaxAndNonObject() {
        assertEquals(DefinitionErrorCode.BLANK_JSON, CharacterDefinitionCodec.parse("   ").errorOrNull?.code)
        assertEquals(DefinitionErrorCode.JSON_SYNTAX, CharacterDefinitionCodec.parse("{not json").errorOrNull?.code)
        assertEquals(DefinitionErrorCode.NOT_OBJECT, CharacterDefinitionCodec.parse("[1,2,3]").errorOrNull?.code)
        assertEquals(DefinitionErrorCode.NOT_OBJECT, CharacterDefinitionCodec.parse("\"text\"").errorOrNull?.code)
    }

    @Test
    fun rejectsMissingOrUnsupportedSchemaVersion() {
        assertEquals(
            DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION,
            CharacterDefinitionCodec.parse("""{"identity":{"role":"x"}}""").errorOrNull?.code,
        )
        assertEquals(
            DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION,
            CharacterDefinitionCodec.parse("""{"schema_version":2,"identity":{"role":"x"}}""").errorOrNull?.code,
        )
        assertEquals(
            DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION,
            CharacterDefinitionCodec.parse("""{"schema_version":"one"}""").errorOrNull?.code,
        )
        assertEquals(1, CharacterDefinitionCodec.peekSchemaVersion("""{"schema_version":1}"""))
        assertNull(CharacterDefinitionCodec.peekSchemaVersion("nope"))
        assertEquals(2, CharacterDefinitionCodec.peekSchemaVersion("""{"schema_version":2}"""))
    }

    @Test
    fun rejectsWrongTypesInKnownFields() {
        // core_traits 不是数组 → 结构不符 schema（JSON_SYNTAX，不是静默 null）
        val res = CharacterDefinitionCodec.parse("""{"schema_version":1,"core_traits":{}}""")
        assertEquals(DefinitionErrorCode.JSON_SYNTAX, res.errorOrNull?.code)
    }

    @Test
    fun semanticValidationRejectsOutOfRangeAndDuplicates() {
        fun code(json: String) = CharacterDefinitionCodec.parse(json).errorOrNull?.code
        assertEquals(
            DefinitionErrorCode.TRAIT_LEVEL_OUT_OF_RANGE,
            code("""{"schema_version":1,"core_traits":[{"id":"a","level":1.5}]}"""),
        )
        assertEquals(
            DefinitionErrorCode.TRAIT_LEVEL_OUT_OF_RANGE,
            code("""{"schema_version":1,"social_traits":[{"id":"s","level":-0.1}]}"""),
        )
        assertEquals(
            DefinitionErrorCode.DUPLICATE_TRAIT_ID,
            code("""{"schema_version":1,"core_traits":[{"id":"a"},{"id":"a"}]}"""),
        )
        assertEquals(
            DefinitionErrorCode.EMPTY_REQUIRED_TEXT,
            code("""{"schema_version":1,"core_traits":[{"id":"  "}]}"""),
        )
        assertEquals(
            DefinitionErrorCode.DUPLICATE_VALUE,
            code("""{"schema_version":1,"values":[{"value":"诚实"},{"value":"诚实"}]}"""),
        )
        assertEquals(
            DefinitionErrorCode.VALUE_PRIORITY_INVALID,
            code("""{"schema_version":1,"values":[{"value":"诚实","priority":0}]}"""),
        )
        assertEquals(
            DefinitionErrorCode.EMPTY_REQUIRED_TEXT,
            code("""{"schema_version":1,"behavioral_patterns":[{"situation":"","tendency":"x"}]}"""),
        )
        assertEquals(
            DefinitionErrorCode.EMPTY_REQUIRED_TEXT,
            code("""{"schema_version":1,"canon_constraints":["  "]}"""),
        )
        assertEquals(
            DefinitionErrorCode.EMPTY_REQUIRED_TEXT,
            code("""{"schema_version":1,"extra_dimensions":[{"id":""}]}"""),
        )
    }

    @Test
    fun tooLargeJsonIsRejected() {
        val big = """{"schema_version":1,"identity":{"role":"x"},"unstructured_notes":[""" +
            (1..3000).joinToString(",") { "\"" + "字".repeat(30) + "\"" } + "]}"
        assertEquals(DefinitionErrorCode.TOO_LARGE, CharacterDefinitionCodec.parse(big).errorOrNull?.code)
    }

    @Test
    fun definitionSourceWhitelistMatchesDesign() {
        // Built-in defaults are a fifth persisted source, distinct from user imports.
        assertEquals("builtin", CharacterDefinitionSource.BUILTIN)
        assertEquals(setOf("manual", "extracted", "imported", "migrated", "builtin"), CharacterDefinitionSource.ALL)
        assertFalse("automatic" in CharacterDefinitionSource.ALL)
    }

    @Test
    fun profileEncodesWithoutDynamicStateFields() {
        // 本阶段只存静态人格：编码结果里不得出现情绪/精力/电量/关系/决策等动态字段
        val p = (CharacterDefinitionCodec.parse(validJson()) as DefinitionValidation.Valid).profile
        val encoded = CharacterDefinitionCodec.encode(p)
        for (forbidden in listOf("emotion", "energy", "social_battery", "tension", "state_proposal", "behavior_decision")) {
            assertFalse(encoded.contains("\"$forbidden\""), "静态定义不应含动态字段 $forbidden")
        }
        assertNotNull(CharacterDefinitionCodec.parse(encoded).profileOrNull, "encode 后应可解析回 profile")
    }
}
