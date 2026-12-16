package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 0.7.1 P2 验收：私聊 system 里「情绪信号」协议 + 人格状态槽位（MoodPromptPort）+ 行为层冲突规则。
 *
 * - 默认协议必须要求模型输出【情绪】行（强度/起因/挂账），且尾部【输出要求】也提醒它；
 * - MoodPromptPort 非空时，槽位文本落在 protocol 之后、tagProtocol 之前；
 * - MoodPromptPort.NONE（默认）时 system 与不接端口逐字节一致（关闭开关 = 0.6.0 行为）；
 * - 行为层里「出招…宠着接住」那行必须带上“真贬低/辱骂不算出招”的例外。
 */
class MoodSignalPromptTest {

    private val session = ChatSession(id = "s1", operatorId = "op1", operatorName = "金样演示员")

    private fun assembler(mood: MoodPromptPort = MoodPromptPort.NONE): PrivatePromptAssembler {
        val harness = ChatEngineTestHarness()
        runBlocking {
            harness.store.seedSession(session)
            harness.store.seedOperator(Operator(id = "op1", name = "金样演示员", privatePrompt = "温柔的人设"))
        }
        return PrivatePromptAssembler(
            store = harness.store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
            mood = mood,
        )
    }

    private fun systemOf(mode: String, mood: MoodPromptPort = MoodPromptPort.NONE): String = runBlocking {
        assembler(mood).build(PromptBuildRequest(session = session, userContent = "你好。", mode = mode))
            .first { it.role == "system" }.content
    }

    @Test
    fun defaultProtocolAsksModelForMoodSignalLine() {
        listOf("online", "offline", "director").forEach { mode ->
            val system = systemOf(mode)
            assertTrue(system.contains("必须先依次输出【状态】【心情】【位置】【情绪】【本轮简述】"), "$mode 缺标签顺序")
            assertTrue(system.contains("【情绪】只写一行三个键：强度=<0~9> 起因=<不超过15字> 挂账=<是|否>"), "$mode 缺情绪行说明")
            assertTrue(system.contains("强度用 0~9"), "$mode 缺强度标尺")
        }
    }

    @Test
    fun tailOutputRequirementAlsoMentionsMoodSignal() = runBlocking {
        val messages = assembler().build(PromptBuildRequest(session = session, userContent = "你好。", mode = "online"))
        val tail = messages.last { it.role == "user" }.content
        assertTrue(tail.contains("【输出要求】"))
        assertTrue(tail.contains("【情绪】也要先输出"), "尾部输出要求没有提醒【情绪】")
        assertTrue(tail.contains("强度=<0~9> 起因=<不超过15字> 挂账=<是|否>"))
    }

    @Test
    fun moodPortBlockSitsBetweenProtocolAndTagProtocol() {
        val block = "【此刻状态】\n情绪：不悦（起因：被嫌啰嗦）"
        val system = systemOf("offline", MoodPromptPort { _, _, _, _ -> block })
        val idxBlock = system.indexOf(block)
        val idxProtocol = system.indexOf("【角色身份】")
        val idxTag = system.indexOf("【回复格式】")
        assertTrue(idxBlock > 0 && idxProtocol >= 0 && idxTag >= 0)
        assertTrue(idxProtocol < idxBlock && idxBlock < idxTag, "槽位顺序错：protocol=$idxProtocol block=$idxBlock tag=$idxTag")
    }

    @Test
    fun nonePortIsByteIdenticalToDefault() {
        assertEquals(systemOf("offline"), systemOf("offline", MoodPromptPort.NONE))
    }

    @Test
    fun behaviorModuleHasMoodOverridesForRealInsults() {
        val system = systemOf("online")
        assertTrue(system.contains("不是「出招」"), "行为层仍把辱骂当“出招/撒娇”")
        assertTrue(system.contains("可以顶回去"), "行为层没有允许情绪反应")
    }

    @Test
    fun personaSwitchOffRestoresProtocolWithoutMoodSignal() = runBlocking {
        val harness = ChatEngineTestHarness()
        harness.store.seedSession(session)
        harness.store.seedOperator(Operator(id = "op1", name = "金样演示员", privatePrompt = "温柔的人设"))
        harness.settingsRepository.personaSystemEnabled = false
        val assembler = PrivatePromptAssembler(
            store = harness.store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
        )
        val messages = assembler.build(PromptBuildRequest(session = session, userContent = "你好。", mode = "online"))
        val system = messages.first { it.role == "system" }.content
        assertTrue(!system.contains("【情绪】"), "关闭开关后 system 仍要求输出【情绪】 :: " + system.let { val i = it.indexOf("【情绪】"); if (i<0) "" else it.substring((i-80).coerceAtLeast(0), (i+80).coerceAtMost(it.length)).replace("\n","⏎") })
        assertTrue(system.contains("必须先依次输出【状态】【心情】【位置】【本轮简述】"))
        val tail = messages.last { it.role == "user" }.content
        assertTrue(!tail.contains("【情绪】"), "关闭开关后尾部输出要求仍提【情绪】")
    }
}
