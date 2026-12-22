package com.rhodes.privatechat.shared.knowledge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KnowledgeRecallPrecisionTest {
    @Test fun latinAliasesRespectWholeIdentifiers() {
        val indexed = "章节：AT\n别名：AB12\n正文：合成店铺资料"
        for (query in listOf("CAT 在哪", "ATLAS 的地址", "XAB12在哪", "AB123几点开门", "AB12_store")) {
            assertEquals(0, GroupKnowledgeQuery.matchLength(query, indexed), query)
        }
        for (query in listOf("AT在哪", "at 在哪", "AB12的地址", "请介绍(AB12)")) {
            assertTrue(GroupKnowledgeQuery.matchLength(query, indexed) > 0, query)
        }
    }

    @Test fun repeatedBookNameIsNotExcerptEvidence() {
        val ranker = LocalGroupRanker("银湾")
        assertEquals(0.0, ranker.score("知识库：银湾地区资料\n正文：暖棚内部种植盆栽。"))
        assertTrue(ranker.score("知识库：地区资料\n章节：银湾\n正文：码头在东岸。") > 0)
        assertTrue(ranker.score("知识库：地区资料\n正文：银湾码头在东岸。") > 0)
    }

    @Test fun partialLatinIdentifierDoesNotBecomeSemanticEvidence() {
        for (query in listOf("AT", "CATX89在哪", "AB12是什么")) {
            val ranker = LocalGroupRanker(query)
            assertEquals(0.0, ranker.score("章节：CATX890\n正文：合成场馆资料"), query)
        }
        assertTrue(LocalGroupRanker("CATX89在哪").score("章节：CATX89\n正文：合成场馆资料") > 0)
        assertTrue(LocalGroupRanker("AB12是什么").score("正文：AB12是合成站点。") > 0)
    }

    @Test fun clippingDoesNotCreateCompleteAsciiIdentifiers() {
        val queryTail = " ".repeat(126)
        val excerptHead = " ".repeat(638)
        assertEquals(0.0, LocalGroupRanker("CAT" + queryTail).score("AT"))
        assertEquals(0.0, LocalGroupRanker("AT").score(excerptHead + "ATLAS"))
        assertTrue(LocalGroupRanker(" AT" + queryTail).score("AT") > 0)
        assertTrue(LocalGroupRanker("AT").score(excerptHead + "AT在东边") > 0)
    }
}
