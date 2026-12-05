package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.Operator
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 主动消息提示词是纯函数：断言人设优先、历史/记忆注入、JSON 段结构、无「自动化」痕迹。 */
class ProactiveMessageComposerTest {

    private val operator = Operator(
        id = "op1",
        name = "阿米娅",
        title = "近卫",
        privatePrompt = "喜欢甜食，说话有点毒舌但关心人，习惯叫对方名字。",
        description = "罗德岛的干员。",
        intimacy = 62,
        userRelation = "搭档",
    )

    private fun aiJson(dialogue: String): String =
        """{"emotion":"平静","state":"整理文件","location":"办公室","segments":[{"type":"dialogue","content":"$dialogue"}]}"""

    private fun message(id: Long, text: String, isMe: Boolean): ChatMessage = ChatMessage(
        id = id,
        sessionId = "s1",
        senderName = if (isMe) "绳匠" else "阿米娅",
        content = aiJson(text),
        type = "ai_json",
        timestamp = id,
        isMe = isMe,
    )

    private val forbidden = listOf("自动", "定时", "系统")

    @Test
    fun promptLeadsWithPersonaAndHasNoAutomationTraces() {
        val prompt = ProactiveMessageComposer.compose(
            ProactiveMessageComposer.Input(
                operator = operator,
                recentMessages = listOf(message(1, "今天训练好累", false)),
                shortTermSummary = "用户喜欢咖啡。",
                nowLabel = "2026-12-05 10:00（上午）",
            ),
        )
        assertContains(prompt.system, "阿米娅")
        assertContains(prompt.system, "喜欢甜食，说话有点毒舌")
        assertContains(prompt.system, "搭档")
        assertContains(prompt.user, "今天训练好累")
        assertContains(prompt.user, "用户喜欢咖啡")
        // JSON 段结构要求
        assertContains(prompt.user, "segments")
        assertContains(prompt.user, "\"dialogue\"")
        // 禁止出现任何暴露背后机制的词
        val all = prompt.system + "\n" + prompt.user
        forbidden.forEach { word ->
            assertFalse(all.contains(word), "提示词不应出现「$word」：\n$all")
        }
    }

    @Test
    fun historyIsCappedToMostRecentSix() {
        val history = (1..8).map { idx -> message(idx.toLong(), "第${idx}条内容", idx % 2 == 0) }
        val prompt = ProactiveMessageComposer.compose(
            ProactiveMessageComposer.Input(operator = operator, recentMessages = history),
        )
        assertContains(prompt.user, "第8条内容")
        assertContains(prompt.user, "第3条内容")
        assertFalse(prompt.user.contains("第1条内容"), "应只保留最近 6 条")
        assertFalse(prompt.user.contains("第2条内容"))
    }

    @Test
    fun followUpCarriesPreviousLineAndAvoidsRepeat() {
        val prompt = ProactiveMessageComposer.compose(
            ProactiveMessageComposer.Input(
                operator = operator,
                recentMessages = listOf(message(1, "我在楼下便利店", false)),
                kind = ProactiveMessageComposer.KIND_FOLLOW_UP,
                previousProactiveText = "我在楼下便利店",
            ),
        )
        assertContains(prompt.user, "我在楼下便利店")
        assertContains(prompt.user, "补一句")
        assertContains(prompt.system, "阿米娅")
    }

    @Test
    fun visibleTextExtractsDialogueFromAiJson() {
        assertEqualsValue("今天训练好累", ProactiveMessageComposer.visibleText(aiJson("今天训练好累")))
        assertEqualsValue("纯文本消息", ProactiveMessageComposer.visibleText("纯文本消息"))
    }

    private fun assertEqualsValue(expected: String, actual: String) {
        assertTrue(expected == actual, "期望 [$expected]，实际 [$actual]")
    }
}
