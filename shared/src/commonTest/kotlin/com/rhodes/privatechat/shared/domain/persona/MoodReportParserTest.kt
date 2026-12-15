package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoodReportParserTest {

    @Test
    fun parsesStandardLine() {
        val r = MoodReportParser.parse("【情绪】类型=不悦 强度=6 起因=答应的事没做到 挂账=否")
        assertTrue(r != null)
        assertEquals(MoodLabel.ANNOYED, r!!.label)
        assertEquals(6, r.intensity)
        assertEquals("答应的事没做到", r.cause)
        assertEquals(false, r.tab)
    }

    @Test
    fun parsesFullWidthColonAndTab() {
        val r = MoodReportParser.parse("类型：冷战 强度：8 起因：第三次忘记约定 挂账：是")
        assertTrue(r != null)
        assertEquals(MoodLabel.COLD, r!!.label)
        assertEquals(8, r.intensity)
        assertTrue(r.tab)
    }

    @Test
    fun clampsIntensityAndTruncatesCause() {
        val long = "非".repeat(60)
        val r = MoodReportParser.parse("类型=崩溃 强度=99 起因=$long 挂账=是")
        assertEquals(9, r!!.intensity)
        assertTrue(r.cause.length <= 40)
    }

    @Test
    fun invalidLabelReturnsNull() {
        assertNull(MoodReportParser.parse("类型=暴躁 强度=6 起因=x 挂账=否"))
        assertNull(MoodReportParser.parse(""))
        assertNull(MoodReportParser.parse(null))
        assertNull(MoodReportParser.parse("随便写的一句话"))
    }

    @Test
    fun missingIntensityIsZero() {
        val r = MoodReportParser.parse("类型=平静")
        assertEquals(MoodLabel.CALM, r!!.label)
        assertEquals(0, r.intensity)
    }

    @Test
    fun parseFromReplyFindsTheLineAmongOtherTags() {
        val raw = """
            【状态】靠着桌边
            【心情】不悦
            【位置】事务所
            【情绪】类型=争执 强度=7 起因=你说随便 挂账=否
            【旁白】她把杯子放下。
            【台词】你再说一遍试试。
        """.trimIndent()
        val r = MoodReportParser.parseFromReply(raw)
        assertEquals(MoodLabel.ARGUING, r!!.label)
        assertEquals(7, r.intensity)
    }

    @Test
    fun replyWithoutMoodLineReturnsNull() {
        assertNull(MoodReportParser.parseFromReply("【状态】靠着桌边\n【台词】嗯。"))
    }
}
