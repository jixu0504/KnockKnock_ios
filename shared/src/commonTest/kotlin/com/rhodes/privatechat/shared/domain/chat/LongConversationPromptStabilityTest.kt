package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Synthetic prompt-assembly replay only; it does not claim to evaluate model-generated prose. */
class LongConversationPromptStabilityTest {

    @Test
    fun stableGuidanceSurvivesLongTimelineWhileHistoryRemainsBounded() = runBlocking {
        val harness = ChatEngineTestHarness()
        val session = ChatSession(id = "synthetic-long-session", operatorId = "synthetic-role", operatorName = "合成角色")
        harness.settingsRepository.promptEngineV2Enabled = true
        harness.settingsRepository.historyMessages = 15
        harness.store.seedSession(session)
        harness.store.seedOperator(
            Operator(
                id = session.operatorId,
                name = session.operatorName,
                privatePrompt = "稳定人格锚点：说话自然，保留自己的判断，不靠长篇动作证明性格。",
            ),
        )
        for (round in 1..500) {
            val userId = round.toLong() * 2L - 1L
            val assistantId = userId + 1L
            harness.store.seedMessage(
                ChatMessage(
                    id = userId,
                    sessionId = session.id,
                    senderName = "合成用户",
                    content = "合成话题第${round}轮。",
                    type = "text",
                    timestamp = round.toLong() * 2L - 1L,
                    isMe = true,
                ),
            )
            harness.store.seedMessage(
                ChatMessage(
                    id = assistantId,
                    sessionId = session.id,
                    senderName = session.operatorName,
                    content = "【旁白】她反复描写眼神、眉毛、手部和环境细节，形成冗长的合成叙述。\n【台词】合成角色回复第${round}轮。",
                    type = "text",
                    timestamp = round.toLong() * 2L,
                    isMe = false,
                ),
            )
        }

        val assembler = PrivatePromptAssembler(
            store = harness.store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
            providers = PrivateContextProviders(
                shortTermMemory = { "合成摘要锚点：角色愿意简洁交流；用户和角色共同延续一个玩笑。" },
            ),
        )

        for (checkpoint in listOf(1, 10, 25, 50, 100, 200, 500)) {
            val messages = assembler.build(
                PromptBuildRequest(
                    session = session,
                    userContent = "第${checkpoint}轮检查：我们继续刚才的话题。",
                    historyLimitOverride = 15,
                    historyBeforeMessageId = checkpoint.toLong() * 2L + 1L,
                    mode = "offline",
                ),
            )
            val system = messages.first { it.role == "system" }.content
            val assistantHistory = messages.filter { it.role == "assistant" }.map { it.content }

            assertTrue(system.contains("稳定人格锚点"), "第${checkpoint}轮缺少稳定角色身份")
            assertTrue(system.contains("按角色自己的口语、价值观和关系表达"), "第${checkpoint}轮缺少通用表达锚点")
            assertTrue(system.contains("历史消息用于理解事实、称呼和未完话题，不是措辞、篇幅或旁白密度的范本"), "第${checkpoint}轮缺少抗风格自我强化约束")
            assertTrue(system.contains("可按情境选择只写【台词】、只写【旁白】") || system.contains("不规定片段数量、顺序、比例"), "第${checkpoint}轮仍限制固定回复结构")
            assertTrue(messages.any { it.content.contains("合成摘要锚点") }, "第${checkpoint}轮未装配摘要")
            assertEquals(minOf(checkpoint, 15), assistantHistory.size, "第${checkpoint}轮历史窗口不符合配置")

            if (checkpoint >= 16) {
                assertTrue(
                    assistantHistory.none { it.contains("合成角色回复第1轮") },
                    "第${checkpoint}轮仍携带超出窗口的早期范例",
                )
            }
            if (checkpoint == 500) {
                assertTrue(
                    assistantHistory.any { it.contains("反复描写眼神、眉毛、手部") },
                    "第500轮未把窗口内的合成低质量风格暴露给模型",
                )
            }
        }
    }
}
