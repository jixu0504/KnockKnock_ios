package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.ChatMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SummaryHistoryFormatterTest {
    @Test
    fun privateJsonKeepsSpokenLinesAndDropsStateAndNarration() {
        val row = message(
            """{"emotion":"害羞","location":"六分街","state":"整理头发","continuity":"用户刚才送花","segments":[{"type":"narration","content":"她反复描写眼神和手部动作"},{"type":"dialogue","content":"【台词】你这句接得也太快了，我差点没反应过来。"}]}""",
            type = "ai_json",
            isMe = false,
        )

        val formatted = SummaryHistoryFormatter.format(row, "绳匠")

        assertEquals("铃：你这句接得也太快了，我差点没反应过来。", formatted)
        assertFalse(formatted.orEmpty().contains("害羞"))
        assertFalse(formatted.orEmpty().contains("六分街"))
        assertFalse(formatted.orEmpty().contains("眼神和手部"))
    }

    @Test
    fun recalledAndNarrationOnlySegmentsAreNotSummaryEvidence() {
        val row = message(
            """{"segments":[{"type":"dialogue","content":"已经撤回","recalled":true},{"type":"narration","content":"她走到门边"}]}""",
            type = "ai_json",
            isMe = false,
        )
        assertNull(SummaryHistoryFormatter.format(row, "绳匠"))
        assertNull(SummaryHistoryFormatter.format(message("{bad json", "ai_json", false), "绳匠"))
    }

    @Test
    fun groupJsonKeepsMemberSpeechButDropsSharedNarration() {
        val row = message(
            """{"messages":[{"speaker":"旁白","type":"narration","message":"灯光暗下来"},{"speaker":"铃","message":"行，那我先把这件事记着。"},{"speaker":"哲","content":"回头再确认时间。"}]}""",
            type = "ai_json",
            isMe = false,
        )
        val formatted = SummaryHistoryFormatter.format(row, "绳匠")
        assertEquals("铃：行，那我先把这件事记着。 哲：回头再确认时间。", formatted)
        assertFalse(formatted.orEmpty().contains("灯光暗下来"))
    }

    @Test
    fun userMediaRowsNeverExposeStoredPayload() {
        val image = message("/private/path/secret.jpg", "image", true)
        assertEquals("绳匠：发送了一张图片", SummaryHistoryFormatter.format(image, "绳匠"))
        assertTrue(SummaryHistoryFormatter.format(message("不要忘记周五", "text", true), "绳匠")!!.contains("周五"))
    }

    private fun message(content: String, type: String = "text", isMe: Boolean) = ChatMessage(
        id = 1L,
        sessionId = "synthetic-session",
        senderName = if (isMe) "我" else "铃",
        content = content,
        type = type,
        mode = "offline",
        timestamp = 1L,
        isMe = isMe,
    )
}
