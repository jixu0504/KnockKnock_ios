package com.rhodes.privatechat.shared.domain.plf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 情境分类：允许重叠 + 关键词表可覆盖 + 动机/人设只做弱补充（任务书 §6）。
 */
class PlfContextsTest {

    private val lexicon = PlfContextLexicon.DEFAULT

    @Test
    fun overlappingContextsForOneSentence() {
        val contexts = lexicon.classify("今天跑了五公里 累死了")
        assertTrue(PlfContexts12.DAILY_LIFE in contexts, "实际：$contexts")
        assertTrue(PlfContexts12.EXERCISE in contexts, "实际：$contexts")
        assertTrue(PlfContexts12.EMOTIONAL in contexts, "实际：$contexts")
        assertTrue(contexts.size >= 2)
    }

    @Test
    fun foodAndComplaintOverlap() {
        val contexts = lexicon.classify("又吃蛋包饭 烦死了")
        assertTrue(PlfContexts12.FOOD in contexts, "实际：$contexts")
        assertTrue(PlfContexts12.COMPLAINT in contexts, "实际：$contexts")
    }

    @Test
    fun emptyTextFallsBackToDailyLife() {
        assertEquals(setOf(PlfContexts12.DAILY_LIFE), lexicon.classify("嗯"))
    }

    @Test
    fun motiveOnlyContributesWhenNothingElseMatches() {
        val contexts = lexicon.classify(text = "嗯", motive = "分享照片/一个画面（重点写你看到的）")
        assertTrue(PlfContexts12.OBSERVATION in contexts, "实际：$contexts")
    }

    @Test
    fun customLexiconOverridesKeywords() {
        val custom = PlfContextLexicon(mapOf(PlfContexts12.FOOD to listOf("烤冷面")))
        assertTrue(PlfContexts12.FOOD in custom.classify("楼下烤冷面出摊了"))
        // 覆盖后旧的「咖啡」不再命中 food（除非其它情境兜底）
        assertTrue(PlfContexts12.FOOD !in custom.classify("今天的咖啡有点苦"))
    }

    @Test
    fun allTenContextsExist() {
        assertEquals(10, lexicon.contexts.size)
        assertTrue(lexicon.contexts.containsAll(PlfContexts12.all))
    }
}