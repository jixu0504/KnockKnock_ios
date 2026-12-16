package com.rhodes.privatechat.shared.domain.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 印象 → 提示词纯函数：排序、去重、取前 max、空表返回空串。 */
class ImpressionTextTest {

    private fun line(
        value: String,
        layer: String = "interaction",
        confidence: Double = 0.7,
        updatedAt: Long = 100L,
        status: String = "active",
    ) = ImpressionText.Line(value, layer, confidence, updatedAt, status)

    @Test
    fun emptyOrBlankReturnsEmptyString() {
        assertEquals("", ImpressionText.format(emptyList()))
        assertEquals("", ImpressionText.format(listOf(line("   "))))
        assertEquals("", ImpressionText.format(listOf(line("被拒绝的", status = "rejected"))))
    }

    @Test
    fun sortsByLayerThenConfidenceThenUpdatedAt() {
        val text = ImpressionText.format(
            listOf(
                line("互动层", layer = "interaction", confidence = 0.99),
                line("长期低置信", layer = "long_term", confidence = 0.4),
                line("长期高置信", layer = "long_term", confidence = 0.9),
                line("长期新", layer = "long_term", confidence = 0.9, updatedAt = 200L),
                line("进行中", layer = "ongoing", confidence = 0.8),
            ),
        )
        val lines = text.lines()
        assertEquals("【该角色对用户的长期稳定印象】", lines.first())
        assertEquals(
            listOf(
                "- 长期新",
                "- 长期高置信",
                "- 长期低置信",
                "- 进行中",
                "- 互动层",
            ),
            lines.drop(1),
        )
    }

    @Test
    fun deduplicatesByNormalizedValueKeepingHighestRanked() {
        val text = ImpressionText.format(
            listOf(
                line("说话很直", layer = "interaction", confidence = 0.5),
                line(" 说 话 很 直 ", layer = "long_term", confidence = 0.8),
            ),
        )
        val bodyLines = text.lines().drop(1)
        assertEquals(1, bodyLines.size)
        assertEquals("- 说 话 很 直", bodyLines.first())
    }

    @Test
    fun takesAtMostMaxAndTruncatesLongValue() {
        val long = "长".repeat(300)
        val text = ImpressionText.format(
            listOf(
                line("一", layer = "long_term", confidence = 0.9),
                line("二", layer = "long_term", confidence = 0.8),
                line("三", layer = "long_term", confidence = 0.7),
                line(long, layer = "long_term", confidence = 0.6),
            ),
            max = 2,
        )
        val bodyLines = text.lines().drop(1)
        assertEquals(listOf("- 一", "- 二"), bodyLines)
        assertFalse(bodyLines.any { it.contains("三") })

        val longOnly = ImpressionText.format(listOf(line(long)))
        val longLine = longOnly.lines().drop(1).single()
        assertEquals("- " + "长".repeat(180), longLine)
        assertTrue(longLine.length == 182)
    }
}
