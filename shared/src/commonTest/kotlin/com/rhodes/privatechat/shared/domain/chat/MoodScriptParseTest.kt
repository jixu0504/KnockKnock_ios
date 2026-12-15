package com.rhodes.privatechat.shared.domain.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 0.7.0 · 回归：标签脚本（【状态】…【情绪】…）是多行的，每个标签的值只到行尾。
 *
 * 曾经 `captureTag` 的正则带 `(?=【|$)`，在没有 MULTILINE 时 `$` 只匹配整个输入末尾，
 * 于是「非最后一个标签」的 capture 全部失败 → state/emotion/location/【情绪】 都是空串，
 * 状态机永远收不到输入。
 */
class MoodScriptParseTest {
    private val raw = buildString {
        appendLine("【状态】盯着屏幕愣了愣")
        appendLine("【心情】有点委屈")
        appendLine("【位置】线上")
        appendLine("【情绪】类型=缓和 强度=3 起因=被说啰嗦烦死了 挂账=否")
        appendLine("【本轮简述】用户嫌我烦，要求少说点。")
        appendLine("【台词】好，我错了。")
        append("【台词】那你先忙，我不吵你了。")
    }

    @Test
    fun scriptParseCapturesEveryTagIncludingMoodLine() {
        val parsed = DefaultReplyCodec().normalize(raw)
        assertEquals("盯着屏幕愣了愣", parsed.state)
        assertEquals("有点委屈", parsed.emotion)
        assertEquals("线上", parsed.location)
        assertEquals("类型=缓和 强度=3 起因=被说啰嗦烦死了 挂账=否", parsed.mood)
        assertTrue(parsed.segments.orEmpty().any { it.content.contains("好，我错了") })
        // 【情绪】行交给 MoodReportParser 能解析出状态
        val report = com.rhodes.privatechat.shared.domain.persona.MoodReportParser.parse(parsed.mood)
        assertEquals(com.rhodes.privatechat.shared.domain.persona.MoodLabel.MENDING, report?.label)
        assertEquals(3, report?.intensity)
    }
}
