package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TraitExtractionTest {

    @Test
    fun parse_normal_json() {
        val raw = """
            {"traits":[
              {"situation":"被叫起床时","behavior":"先撒娇再赖五分钟"},
              {"situation":"聊到工作时","behavior":"认真追问细节"}
            ]}
        """.trimIndent()
        val notes = TraitParser.parse(raw)
        assertEquals(2, notes.size)
        assertEquals("trait", notes[0].kind)
        assertEquals("被叫起床时", notes[0].situation)
        assertEquals("先撒娇再赖五分钟", notes[0].behavior)
    }

    @Test
    fun parse_fenced_json() {
        val raw = """
            ```json
            {"traits":[{"situation":"加班晚归","behavior":"嘴上抱怨但还是留了饭"}]}
            ```
        """.trimIndent()
        val notes = TraitParser.parse(raw)
        assertEquals(1, notes.size)
        assertEquals("加班晚归", notes[0].situation)
        assertEquals("嘴上抱怨但还是留了饭", notes[0].behavior)
    }

    @Test
    fun parse_garbage_or_empty_returns_empty() {
        assertEquals(emptyList(), TraitParser.parse(""))
        assertEquals(emptyList(), TraitParser.parse("   "))
        assertEquals(emptyList(), TraitParser.parse("我不知道该怎么回答"))
        assertEquals(emptyList(), TraitParser.parse("```json\n{不合法}}\n```"))
        assertEquals(emptyList(), TraitParser.parse("""{"traits":[]}"""))
    }

    @Test
    fun parse_truncates_overlong_fields() {
        val situation = "一".repeat(60)
        val behavior = "二".repeat(80)
        val notes = TraitParser.parse("""{"traits":[{"situation":"$situation","behavior":"$behavior"}]}""")
        assertEquals(1, notes.size)
        assertEquals(24, notes[0].situation.length)
        assertEquals(40, notes[0].behavior.length)
    }

    @Test
    fun parse_dedupes_and_drops_blank() {
        val raw = """
            {"traits":[
              {"situation":"被夸时","behavior":"嘴上否认"},
              {"situation":" 被夸时 ","behavior":" 嘴上否认 "},
              {"situation":"","behavior":"不该保留"},
              {"situation":"没有行为","behavior":"   "}
            ]}
        """.trimIndent()
        val notes = TraitParser.parse(raw)
        assertEquals(1, notes.size)
        assertEquals("被夸时", notes[0].situation)
        assertEquals("嘴上否认", notes[0].behavior)
    }

    @Test
    fun parse_non_json_returns_empty_without_throw() {
        assertEquals(emptyList(), TraitParser.parse("<html>502 Bad Gateway</html>"))
        assertEquals(emptyList(), TraitParser.parse("null"))
        assertEquals(emptyList(), TraitParser.parse("[]"))
    }

    @Test
    fun prompt_mentions_situation_and_behavior_and_input_text() {
        val prompt = TraitPrompt.build("用户：今天好累\n她：早点睡")
        assertTrue(prompt.contains("situation"), prompt)
        assertTrue(prompt.contains("behavior"), prompt)
        assertTrue(prompt.contains("traits"), prompt)
        assertTrue(prompt.contains("用户：今天好累"), prompt)
    }
}
