package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.chat.ChatEngineTestHarness
import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import com.rhodes.privatechat.shared.domain.chat.PrivatePromptAssembler
import com.rhodes.privatechat.shared.domain.chat.PromptBuildRequest
import com.rhodes.privatechat.shared.domain.chat.group.DefaultGroupPromptAssembler
import com.rhodes.privatechat.shared.domain.chat.group.GroupEngineHarness
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildRequest
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 4 个生成表面的 PLF 块注入（commonTest）：
 * - 私聊 / 群聊组装器：端口返回非空块时追加到 system 尾部；端口为空 / 关闭时**逐字节零变化**；
 * - 动态 / 主动消息：由 [PlfRuntime] 的 surface=MOMENT / PROACTIVE 覆盖（`ProactiveMessageComposer` 侧见
 *   [PlfProactivePromptTest]）。
 */
class PlfInjectionTest {

    private val session = ChatSession(id = "s1", operatorId = "op1", operatorName = "演示员")

    private fun privateAssembler(plf: PlfPromptPort): Pair<ChatEngineTestHarness, PrivatePromptAssembler> {
        val harness = ChatEngineTestHarness()
        runBlocking {
            harness.store.seedSession(session)
            harness.store.seedOperator(Operator(id = "op1", name = "演示员", privatePrompt = "温柔的人设"))
            harness.store.seedMessage(
                ChatMessage(id = 1, sessionId = "s1", senderName = "我", content = "今天天气不错。", type = "text", timestamp = 100L, isMe = true),
            )
            harness.store.seedMessage(
                ChatMessage(
                    id = 2, sessionId = "s1", senderName = "演示员",
                    content = """{"emotion":"平静","location":"宿舍","segments":[{"type":"dialogue","content":"是呀。","speaker":""}]}""",
                    type = "ai_json", timestamp = 200L, isMe = false,
                ),
            )
        }
        val assembler = PrivatePromptAssembler(
            store = harness.store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
            plf = plf,
        )
        return harness to assembler
    }

    private fun privateSystem(assembler: PrivatePromptAssembler): String = runBlocking {
        assembler.build(PromptBuildRequest(session = session, userContent = "好呀。", mode = "offline"))
            .first { it.role == "system" }.content
    }

    @Test
    fun privateSystemAppendsBlockAndIsUnchangedWhenEmpty() {
        val marker = "【语言指纹·本人表达证据（参考即可，不强制照搬）】\n- 常用语气词「啊」"
        val (_, baselineAssembler) = privateAssembler(PlfPromptPort.NONE)
        val (_, withBlockAssembler) = privateAssembler(PlfPromptPort { marker })
        val (_, withEmptyAssembler) = privateAssembler(PlfPromptPort { "" })

        val baseline = privateSystem(baselineAssembler)
        val withBlock = privateSystem(withBlockAssembler)
        val withEmpty = privateSystem(withEmptyAssembler)

        assertTrue(withBlock.contains(marker), "PLF 块必须注入 system")
        assertTrue(withBlock.endsWith(marker), "PLF 块必须在 system 尾部")
        // 关闭（NONE）/空块 → 逐字节零变化
        assertEquals(baseline, withEmpty, "空块必须与未接线逐字节一致")
        assertEquals(baseline, privateSystem(baselineAssembler), "NONE 端口应稳定")
        assertTrue(!baseline.contains("语言指纹"), "关闭时不得出现 PLF 文案")
    }

    @Test
    fun privateSystemUnchangedWhenRuntimeDisabledEvenWithExplicitNegative() {
        val store = PlfMemoryStore()
        val src = PlfMapSettingsSource()
        val runtime = PlfRuntime(store, src)
        runtime.service().addExplicitNegative("op1", listOf("尬聊"), nowMs = PlfTestSupport.NOW)
        src.put(PlfConfig.KEY_ENABLED, false)

        val (_, disabledAssembler) = privateAssembler(runtime)
        val (_, baselineAssembler) = privateAssembler(PlfPromptPort.NONE)
        assertEquals(privateSystem(baselineAssembler), privateSystem(disabledAssembler), "总开关关闭时必须逐字节零变化")

        src.put(PlfConfig.KEY_ENABLED, true)
        val enabled = privateSystem(disabledAssembler)
        assertTrue(enabled.contains("尬聊") || enabled.contains("语言指纹"), "开启且有负向约束时应注入块")
    }

    @Test
    fun groupSystemAppendsBlockAndIsUnchangedWhenEmpty() = runBlocking {
        val h = GroupEngineHarness()
        h.seedGroup()
        val g = GroupEngineHarness.GROUP_ID
        fun assembler(plf: PlfPromptPort) = DefaultGroupPromptAssembler(
            store = h.store,
            extras = h.extras,
            contextSource = h.context,
            promptSource = h.promptSource,
            settings = h.settings,
            config = h.config,
            clock = h.clock,
            plf = plf,
        )
        val request = GroupPromptBuildRequest(
            groupId = g, groupName = "测试群", mode = "online", isAuto = false, autoSpeak = false,
            requestText = "你们在吗？", originalUserText = "你们在吗？", userMessage = "你们在吗？",
            batchIds = emptySet(), retryMessageId = null, sourceMessageId = null,
            userMessageAlreadyStored = false, turnElapsedMs = { 0L },
        )
        val marker = "【语言指纹·本人表达证据（参考即可，不强制照搬）】\n- 常用语气词「啊」"
        val baseline = assembler(PlfPromptPort.NONE).assemble(request).apiMessages.first().content
        val withBlock = assembler(PlfPromptPort { marker }).assemble(request).apiMessages.first().content
        val withEmpty = assembler(PlfPromptPort { "" }).assemble(request).apiMessages.first().content

        assertTrue(withBlock.contains(marker), "群聊 PLF 块必须注入 system")
        assertTrue(withBlock.endsWith(marker), "群聊 PLF 块必须在 system 尾部")
        assertEquals(baseline, withEmpty, "群聊空块必须与未接线逐字节一致")
        assertTrue(!baseline.contains("语言指纹"))
    }
}
