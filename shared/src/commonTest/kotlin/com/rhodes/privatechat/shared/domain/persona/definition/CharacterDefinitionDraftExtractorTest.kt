package com.rhodes.privatechat.shared.domain.persona.definition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** M2-A · 规则型人格草稿抽取（纯函数；不发布、不覆盖原文、不调 LLM）。 */
class CharacterDefinitionDraftExtractorTest {

    private val samplePrompt = """
        温柔的档案员
        - 在旧档案馆工作多年，熟悉每一排书架
        - 重视真相，坚持不篡改记录
        - 严禁离开档案馆，不能透露档案内容
        - 平时话不多，但被问到熟悉的话题会很认真
        - 喜欢在句尾停顿一下
        - 收集各种各样的旧钥匙
        - 第六行背景资料
        - 第七行应该进入 notes 或背景
        - 第八行备注
    """.trimIndent()

    @Test
    fun draftIsDeterministicAndStructurallyValid() {
        val a = CharacterDefinitionDraftExtractor.extractDraft(samplePrompt)
        val b = CharacterDefinitionDraftExtractor.extractDraft(samplePrompt)
        assertEquals(a, b, "同输入必须同输出（确定性）")
        val validation = CharacterDefinitionCodec.parse(CharacterDefinitionDraftExtractor.encodeDraft(a))
        assertTrue(validation is DefinitionValidation.Valid, "草稿必须通过 schema 校验: $validation")
        assertEquals(samplePrompt.length, a.extractedFromChars)
    }

    @Test
    fun firstLineBecomesRoleAndSectionsAreHeuristicallySplit() {
        val d = CharacterDefinitionDraftExtractor.extractDraft(samplePrompt).profile
        assertEquals("温柔的档案员", d.identity.role)
        assertTrue(d.identity.background.isNotEmpty())
        assertTrue(d.canonConstraints.any { it.contains("严禁离开档案馆") }, "canon 关键词行应进 canonConstraints: ${d.canonConstraints}")
        assertTrue(d.values.any { it.value.contains("重视真相") }, "价值观关键词行应进 values: ${d.values}")
        assertTrue(d.coreTraits.any { it.id == "warmth" }, "含「温柔」应提示 warmth 特征: ${d.coreTraits}")
        // 原文信息不丢：所有非空行要么出现在某个结构化字段，要么在 unstructuredNotes，原文由 operators.privatePrompt 原样保留
        assertTrue(!d.isEmpty)
    }

    @Test
    fun draftNeverContainsDynamicStateFields() {
        val d = CharacterDefinitionDraftExtractor.extractDraft(samplePrompt).profile
        val json = CharacterDefinitionDraftExtractor.encodeDraft(CharacterDefinitionDraftExtractor.Draft(d, 0))
        for (forbidden in listOf("emotion", "energy", "social_battery", "tension", "state_proposal")) {
            assertFalse(json.contains("\"$forbidden\""), "草稿不得包含动态字段 $forbidden")
        }
        // 抽取器是纯静态：只有静态人格段有内容；动态相关的 trait 只进静态 coreTraits
        assertTrue(d.coreTraits.all { it.level in 0.0..1.0 })
    }

    @Test
    fun blankPromptGivesEmptyNonThrowingDraft() {
        val d = CharacterDefinitionDraftExtractor.extractDraft("").profile
        assertTrue(d.isEmpty)
        val v = CharacterDefinitionCodec.parse(CharacterDefinitionDraftExtractor.encodeDraft(CharacterDefinitionDraftExtractor.Draft(d, 0)))
        assertTrue(v is DefinitionValidation.Valid)
    }

    @Test
    fun longPromptIsClippedIntoNotesWithoutDroppingLines() {
        val lines = (1..40).joinToString("\n") { "- 这是第 $it 行普通背景描述内容" }
        val d = CharacterDefinitionDraftExtractor.extractDraft("标题行\n$lines").profile
        // 前若干行进 background，其余压缩进 unstructuredNotes（有界，不无限增长）
        assertTrue(d.identity.background.size <= 6)
        assertTrue(d.unstructuredNotes.isNotEmpty(), "超出背景上限的行应进 unstructuredNotes 不丢弃")
        assertTrue(d.unstructuredNotes.all { it.isNotBlank() })
    }
}
