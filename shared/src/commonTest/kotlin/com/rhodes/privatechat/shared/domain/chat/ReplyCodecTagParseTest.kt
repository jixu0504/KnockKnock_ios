package com.rhodes.privatechat.shared.domain.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P0 回归：多行标签脚本里每个标签都必须能独立解析（captureTag 不能依赖 $ 匹配整段末尾）。
 */
class ReplyCodecTagParseTest {

    @Test
    fun parsesMultiLineTagScript() {
        val raw = """
            【状态】警惕戒备
            【心情】不悦
            【位置】办公室
            【情绪】强度=6 起因=被说没用 挂账=是
            【本轮简述】用户质疑其能力
            【台词】你懂什么。
            【台词】别再来烦我。
        """.trimIndent()

        val parsed = DefaultReplyCodec().normalize(raw)
        assertEquals("警惕戒备", parsed.state)
        assertEquals("不悦", parsed.emotion)
        assertEquals("办公室", parsed.location)
        assertEquals("强度=6 起因=被说没用 挂账=是", parsed.mood)
        assertEquals("用户质疑其能力", parsed.continuity)

        val segments = parsed.segments.orEmpty()
        assertEquals(2, segments.size)
        assertTrue(segments.all { it.type == "dialogue" })
        assertEquals("你懂什么。", segments[0].content)
        assertEquals("别再来烦我。", segments[1].content)
    }

    @Test
    fun parsesShortTwoTagScript() {
        val raw = """
            【状态】平静
            【台词】嗯，我知道了。
        """.trimIndent()

        val parsed = DefaultReplyCodec().normalize(raw)
        assertEquals("平静", parsed.state)
        assertEquals(1, parsed.segments.orEmpty().size)
        assertEquals("嗯，我知道了。", parsed.segments.orEmpty().first().content)
    }
}
