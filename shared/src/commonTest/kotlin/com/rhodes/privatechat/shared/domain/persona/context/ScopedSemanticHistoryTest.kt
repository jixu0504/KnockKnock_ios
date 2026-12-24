package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ScopedSemanticHistoryTest {
    private val event = PersonaTurnEvent("c", "s", "t", "pre", 1000, "100", "小笨蛋", mode = "online", cause = "private_send")
    private val session = ChatSession("s", "c", "测试角色")
    private val source = message(100, "小笨蛋")
    private fun message(id: Long, text: String, me: Boolean = true) = ChatMessage(
        id, "s", senderName = if (me) "我" else "角色", content = text, isMe = me, timestamp = id,
    )
    private fun history(rows: List<ChatMessage>, ev: PersonaTurnEvent = event, ses: ChatSession = session, restart: Long = 0) =
        ScopedSemanticHistory.build(ev, ses, source, rows, restart, DefaultReplyCodec())

    @Test fun onlyCurrentPrivateTimelineVisibleDialogueCanBeUsed() {
        val visible = listOf(message(40, "约好用玩笑称呼"), message(50, "我听见啦", false))
        val secret = "EXCLUDED_SYNTHETIC_SECRET"
        val hidden = listOf(
            message(60, secret).copy(sessionId = "other"), message(61, secret).copy(mode = "offline"),
            message(62, secret).copy(type = "system"), message(63, secret).copy(type = "send_failed"),
            message(64, secret).copy(isMe = false, senderId = "other-character"), message(120, secret),
            source, message(65, secret).copy(type = "image"), message(66, secret).copy(timestamp = 120),
        )
        assertEquals(listOf("约好用玩笑称呼", "我听见啦"), history((hidden + visible).reversed()).map { it.text })
        assertEquals(listOf("我听见啦"), history(hidden + visible, restart = 45).map { it.text })
        assertTrue(history(visible, ev = event.copy(surface = "group")).isEmpty())
        assertTrue(history(visible, ev = event.copy(phase = "post")).isEmpty())
        assertTrue(history(visible, ev = event.copy(isAuto = true)).isEmpty())
        assertTrue(history(visible, ev = event.copy(cause = "regenerate")).isEmpty())
        assertTrue(history(visible, ev = event.copy(characterId = "other")).isEmpty())
        assertTrue(history(visible, ses = session.copy(members = "c,other")).isEmpty())
    }

    @Test fun structuredRepliesExposeDialogueOnlyWithinAHardBudget() {
        val raw = """{"dialogue":"visible","emotion":"HIDDEN_STATE","segments":[{"type":"narration","content":"HIDDEN_NARRATION"},{"type":"dialogue","content":"visible dialogue"}]}"""
        val rows = (1L..8L).map { message(it, "x".repeat(400)) } + message(90, raw, false).copy(type = "ai_json")
        val context = history(rows)
        assertEquals(4, context.size)
        assertTrue(context.sumOf { it.text.length } <= 800)
        assertEquals("visible dialogue", context.last().text)
        assertFalse(context.any { "HIDDEN" in it.text })
    }

    @Test fun contextualDisambiguationIsOptInAndHistoryCannotSupplyState() = runBlocking {
        var enabled = false
        var reads = 0
        var seen: SemanticSignalRequest? = null
        var promptText = ""
        val provider = ConversationSignalProvider(
            enabled = { enabled },
            client = SemanticSignalClient { req, prompt ->
                seen = req
                promptText = prompt
                """{"signals":[{"type":"user_playful","confidence":0.95}]}"""
            },
            recentContext = { reads++; history(listOf(message(30, "刚刚的共同玩笑"), message(40, "接住了", false))) },
        )
        assertTrue(provider.signals(event).isEmpty())
        assertEquals(0, reads)
        enabled = true
        assertEquals("user_playful", provider.signals(event).single().type)
        assertEquals(2, assertNotNull(seen).recentContext.size)
        assertTrue("刚刚的共同玩笑" in promptText)
        assertFalse(event.characterId.let { "characterId=$it" } in promptText)
        provider.signals(event.copy(surface = "group"))
        provider.signals(event.copy(isAuto = true))
        provider.signals(event.copy(cause = "regenerate"))
        assertEquals(1, reads)
    }

    @Test fun historyReadSharesTheExistingTimeoutAndCancelsTheModelCall() = runBlocking {
        var calls = 0
        val provider = SemanticSignalProvider(
            SemanticSignalClient { _, _ -> calls++; "{\"signals\":[]}" },
            policy = SemanticSignalPolicy(timeoutMs = 10),
            recentContext = { delay(200); emptyList() },
        )
        assertTrue(provider.signals(event).isEmpty())
        assertEquals(0, calls)
    }
}
