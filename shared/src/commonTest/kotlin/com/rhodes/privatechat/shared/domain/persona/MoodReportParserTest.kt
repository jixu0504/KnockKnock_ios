package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoodReportParserTest {

    @Test
    fun parses_standard_format() {
        val r = MoodReportParser.parse("强度=6 起因=答应的事没做到 挂账=是")
        assertNotNull(r)
        assertEquals(6, r.intensity)
        assertEquals("答应的事没做到", r.cause)
        assertTrue(r.tab)
    }

    @Test
    fun parses_fullwidth_colon_and_missing_cause() {
        val r = MoodReportParser.parse("强度：6")
        assertNotNull(r)
        assertEquals(6, r.intensity)
        assertEquals("", r.cause)
        assertFalse(r.tab)
    }

    @Test
    fun parses_with_emotion_prefix() {
        val r = MoodReportParser.parse("【情绪】强度=3 起因=迟到 挂账=否")
        assertNotNull(r)
        assertEquals(3, r.intensity)
        assertEquals("迟到", r.cause)
        assertFalse(r.tab)
    }

    @Test
    fun parses_with_extra_spaces_and_various_tab_values() {
        val r = MoodReportParser.parse("  强度 = 4   起因 = 语气不好   挂账 = 是 ")
        assertNotNull(r)
        assertEquals(4, r.intensity)
        assertEquals("语气不好", r.cause)
        assertTrue(r.tab)

        val r2 = MoodReportParser.parse("[情绪] 强度:5 挂账:true")
        assertNotNull(r2)
        assertEquals(5, r2.intensity)
        assertTrue(r2.tab)
    }

    @Test
    fun missing_intensity_returns_null() {
        assertNull(MoodReportParser.parse("起因=xxx 挂账=是"))
        assertNull(MoodReportParser.parse("【情绪】"))
        assertNull(MoodReportParser.parse(""))
        assertNull(MoodReportParser.parse(null))
        assertNull(MoodReportParser.parse("强度=abc"))
    }

    @Test
    fun clamps_intensity_to_valid_range() {
        val high = MoodReportParser.parse("强度=15 起因=很气")
        assertNotNull(high)
        assertEquals(9, high.intensity)

        val low = MoodReportParser.parse("强度=-3")
        assertNotNull(low)
        assertEquals(0, low.intensity)
    }

    @Test
    fun parse_from_multiline_reply() {
        val raw = """
            【状态】普通
            【情绪】强度=7 起因=又忘了 挂账=是
            【心情】不太好
        """.trimIndent()
        val r = MoodReportParser.parseFromReply(raw)
        assertNotNull(r)
        assertEquals(7, r.intensity)
        assertEquals("又忘了", r.cause)
        assertTrue(r.tab)

        assertNull(MoodReportParser.parseFromReply("没有情绪行"))
    }
}
