package com.rhodes.privatechat.shared.knowledge

import com.rhodes.privatechat.shared.model.ChatMessage
import kotlin.test.*

class GroupKnowledgeQueryTest {
    @Test fun namesAndAliasesOnly() {
        val indexed = "章节：月港码头\n关键词：月湾、银湾\n正文：远处\n别名：月码头"
        for (term in listOf("月港码头","银湾","月码头")) assertEquals(term.length, GroupKnowledgeQuery.matchLength("$term 在哪", indexed))
        assertEquals(0, GroupKnowledgeQuery.matchLength("远处", indexed))
    }

    @Test fun scopedHistory() {
        fun message(id: Long, text: String, group: String = "a") =
            ChatMessage(id, group, senderName = "test", content = text, timestamp = id, isMe = true)
        val history = listOf(message(1,"旧话题"),message(2,"银湾"),message(3,"谢谢"),message(4,"另一群","b"),message(5,"本轮"))
        fun query(text: String, auto: Boolean = false, restart: Long = 2) =
            GroupKnowledgeQuery.compose(text, auto, "a", restart, setOf(5L), history)
        assertEquals("银湾\n它在哪", query("它在哪？"))
        assertEquals("银湾", query("", true))
        assertEquals("", query("", true, 3))
        assertEquals("新话题", query("新话题"))
        assertEquals("", query("晚安！"))
    }

    @Test fun croppedQueriesDoNotManufactureAnAlias() {
        fun compose(text: String, history: List<ChatMessage> = emptyList()) =
            GroupKnowledgeQuery.compose(text, false, "test", 0, emptySet(), history)
        val previous = ChatMessage(1, "test", senderName = "test", content = "CAT" + "甲".repeat(158),
            timestamp = 1, isMe = true)
        val indexed = "章节：AT"
        assertEquals(0, GroupKnowledgeQuery.matchLength(compose("CAT" + "甲".repeat(318)), indexed))
        assertEquals(0, GroupKnowledgeQuery.matchLength(compose("它在哪", listOf(previous)), indexed))
        assertEquals(0, GroupKnowledgeQuery.matchLength(compose("它" + "甲".repeat(157) + "ATLAS"), indexed))
        assertEquals(2, GroupKnowledgeQuery.matchLength(compose("它" + "甲".repeat(157) + "AT甲"), indexed))
    }

    @Test fun bodyTextCannotSupplyIndexKeywordsOrChapter() {
        val indexed = "知识库：合成资料\n关键词：ZX12\n正文：正文开头\n章节：ZX34\n关键词：ZX56\n俗称：ZX78"
        assertEquals(4, GroupKnowledgeQuery.matchLength("ZX12", indexed))
        assertEquals(0, GroupKnowledgeQuery.matchLength("ZX34", indexed))
        assertEquals(0, GroupKnowledgeQuery.matchLength("ZX56", indexed))
        assertEquals(4, GroupKnowledgeQuery.matchLength("ZX78", indexed))
    }
}
