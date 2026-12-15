package com.rhodes.privatechat.shared.domain.persona

import com.rhodes.privatechat.shared.domain.memory.MemoryParseRules
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 0.7.0 T31：性格观察 / 关系事件（type=trait / type=relation）——
 * 同一条 L1 提取的 JSON 数组里混着这乐观项时：摘得出、不影响记忆项的有效性判定。
 */
class TraitNoteParserTest {

    private val sample = """
    [
      {"type":"preference_expression","content":"用户喜欢喝美式咖啡不加糖","importance":60},
      {"type":"trait","situation":"被戳到痛处时","behavior":"先沉默，再用很短的句子顶回去","evidence":"你别说了"},
      {"type":"relation","situation":"吵完架后对方回来道歉","behavior":"嘴上还冷，但不再提那件事","evidence":"第二次一起吃饭"},
      {"type":"trait","situation":"","behavior":"缺情况，应丢弃","evidence":""},
      {"type":"trait","situation":"开心时","behavior":42}
    ]
    """.trimIndent()

    @Test
    fun parsesOnlyValidTraitAndRelationNotes() {
        val notes = TraitNoteParser.parse(sample, "op1")
        assertEquals(2, notes.size)
        assertEquals("trait", notes[0].kind)
        assertEquals("被戳到痛处时", notes[0].situation)
        assertEquals("先沉默，再用很短的句子顶回去", notes[0].behavior)
        assertEquals("relation", notes[1].kind)
        assertTrue(notes[1].evidence.isNotEmpty())
    }

    @Test
    fun malformedOutputNeverThrows() {
        assertEquals(0, TraitNoteParser.parse("not json", "op1").size)
        assertEquals(0, TraitNoteParser.parse("{}", "op1").size)
    }

    private fun rules() = MemoryParseRules(SettingsRepository(PromptTestSettings()), { it }, { 1_700_000_000_000L }, { "用户" })

    @Test
    fun traitItemsDoNotCountAsInvalidMemoryItems() {
        // 只有观察项、没有记忆项 → 不该抛「没有可用记忆项」
        val onlyTraits = """[{"type":"trait","situation":"被夸时","behavior":"会不好意思地转移话题","evidence":"哪有"}]"""
        val empty = rules().parseExtractedL1(
            onlyTraits, "operator", "op1", MemorySourceKind.PRIVATE_CHAT, "src", "s1"
        )
        assertTrue(empty.isEmpty())

        // 1 条记忆 + 2 条观察项 → 以前会被判「有效项不足一半」重试，现在应通过
        val mixed = """[
          {"type":"event","content":"用户说下周要去上海出差"},
          {"type":"trait","situation":"被夸时","behavior":"会不好意思地转移话题","evidence":"哪有"},
          {"type":"relation","situation":"连续聊了三天","behavior":"开始主动找话题","evidence":"你今天怎么这么晚"}
        ]"""
        val parsed = rules().parseExtractedL1(
            mixed, "operator", "op1", MemorySourceKind.PRIVATE_CHAT, "src", "s1"
        )
        assertEquals(1, parsed.size)
    }
}
