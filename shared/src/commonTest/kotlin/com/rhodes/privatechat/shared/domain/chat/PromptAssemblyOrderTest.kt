package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptTemplates
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 提示词组装顺序（T18 建议随本卡落地，契约 13/14）：
 * system = foundation(保护边界+behavior) → protocol(模板 system 层) → tagProtocol(输出协议) →
 * narrationProtocol(旁白协议) 依次拼接；信任上下文以【本轮参考资料】边界块（【资料开始】/【资料结束】）
 * 包裹；用户消息与【输出要求】固定押尾。
 */
class PromptAssemblyOrderTest {

    private val session = ChatSession(id = "s1", operatorId = "op1", operatorName = "金样演示员")

    private fun harness(): Pair<ChatEngineTestHarness, PrivatePromptAssembler> {
        val harness = ChatEngineTestHarness()
        val store = harness.store
        runBlocking {
            store.seedSession(session)
            store.seedOperator(Operator(id = "op1", name = "金样演示员", privatePrompt = "温柔的人设"))
            store.seedMessage(ChatMessage(id = 1, sessionId = "s1", senderName = "我", content = "今天天气不错，想出去走走。", type = "text", timestamp = 100L, isMe = true))
            store.seedMessage(
                ChatMessage(
                    id = 2, sessionId = "s1", senderName = "金样演示员",
                    content = """{"emotion":"平静","location":"宿舍","segments":[{"type":"dialogue","content":"是呀，风很舒服。","speaker":""},{"type":"narration","content":"她朝你笑了笑","speaker":""}]}""",
                    type = "ai_json", timestamp = 200L, isMe = false,
                ),
            )
            store.seedMessage(
                ChatMessage(
                    id = 3, sessionId = "s1", senderName = "我",
                    content = """{"imageUri":"file:///img/a.png","caption":"我拍的图","visionSummary":"一张纯色小图"}""",
                    type = "image", timestamp = 300L, isMe = true,
                ),
            )
            store.seedMessage(ChatMessage(id = 4, sessionId = "s1", senderName = "金样演示员", content = "周末一起出去逛逛？", type = "text", timestamp = 400L, isMe = false))
        }
        val assembler = PrivatePromptAssembler(
            store = store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
        )
        return harness to assembler
    }

    @Test
    fun offlineSystemMessage_layersInFixedOrder() = runBlocking {
        val (_, assembler) = harness()
        val messages = assembler.build(PromptBuildRequest(session = session, userContent = "好呀，一起。", mode = "offline"))
        val system = messages.first { it.role == "system" }.content
        val markers = listOf(
            "【应用保护规则】", // foundation 首层（oracle :3628）
            "【每轮开口前先过一遍（内部，不要写出来）】", // behavior 模块（oracle :3334-3336）
            "【角色身份】", // protocol = 模板 system 层（TAG_PRIVATE_OFFLINE）
            "【回复格式】", // tagProtocol = outputProtocol 模块（oracle :3341）
            "【旁白硬规则】", // narrationProtocol（oracle :3391）
        )
        val positions = markers.map { system.indexOf(it) }
        assertTrue(positions.all { it >= 0 }, "缺层：$markers / $positions")
        assertEquals(positions.sorted(), positions) // 顺序契约
    }

    @Test
    fun onlineSystemMessage_omitsNarrationProtocolButKeepsOrder() = runBlocking {
        val (_, assembler) = harness()
        val messages = assembler.build(PromptBuildRequest(session = session, userContent = "嗯。", mode = "online"))
        val system = messages.first { it.role == "system" }.content
        assertTrue(!system.contains("【旁白硬规则】")) // online 无旁白协议（oracle :185 返回空串）
        val positions = listOf("【应用保护规则】", "【角色身份】", "【回复格式】").map { system.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
    }

    @Test
    fun legacyPrivateSegmentSettingsDoNotConstrainNaturalOutput() = runBlocking {
        val (harness, assembler) = harness()
        // 先写 max 再写 min：避免 repo 的 coerceIn(min<=max) 把 min 压到旧 max
        harness.settingsRepository.diaSegMax = 6
        harness.settingsRepository.diaSegMin = 4
        harness.settingsRepository.narSegMax = 5
        harness.settingsRepository.narSegMin = 2
        harness.settingsRepository.diaMax = 321
        harness.settingsRepository.diaMin = 12
        harness.settingsRepository.narMax = 222
        harness.settingsRepository.narMin = 55

        val online = assembler.build(PromptBuildRequest(session = session, userContent = "嗯。", mode = "online"))
        val onlineSystem = online.first { it.role == "system" }.content
        assertTrue(onlineSystem.contains("正文至少有一段【台词】"), "线上模式应保留非空台词底线")
        assertTrue(!onlineSystem.contains("4~6段台词") && !onlineSystem.contains("12~321字"), "旧设置不应规定线上段数与字数")

        val offline = assembler.build(PromptBuildRequest(session = session, userContent = "好呀。", mode = "offline"))
        val offlineSystem = offline.first { it.role == "system" }.content
        assertTrue(offlineSystem.contains("只写【台词】、只写【旁白】"), "线下模式应允许任一类型独立出现")
        assertTrue(offlineSystem.contains("不设旁白/台词比例") && offlineSystem.contains("不要求末段必须是台词"))
        assertTrue(!offlineSystem.contains("2~5段【旁白】") && !offlineSystem.contains("4~6段【台词】"), "旧设置不应规定线下段数")
        assertTrue(!offlineSystem.contains("55~222字") && !offlineSystem.contains("12~321字"), "私聊不应按每段字数强制扩写")
    }

    @Test
    fun offlineAndDirectorModesKeepNarrationOptionalAcrossEngines() = runBlocking {
        val (harness, assembler) = harness()
        harness.settingsRepository.promptEngineV2Enabled = true
        assertEquals(0, harness.settingsRepository.narSegMin)
        assertEquals(0, harness.settingsRepository.narMin)
        val natural = assembler.build(PromptBuildRequest(session = session, userContent = "好呀。", mode = "offline"))
            .first { it.role == "system" }.content
        assertTrue(natural.contains("可按情境选择只写【台词】、只写【旁白】"))
        assertTrue(natural.contains("不要为增加气泡、凑段数或达到字数拆开完整自然表达"))
        assertTrue(!natural.contains("每轮至少输出一段【旁白】"))

        harness.settingsRepository.promptEngineV2Enabled = false
        val legacy = assembler.build(PromptBuildRequest(session = session, userContent = "好呀。", mode = "offline"))
            .first { it.role == "system" }.content
        assertTrue(legacy.contains("只写【台词】、只写【旁白】"))
        assertTrue(legacy.contains("不要为增加气泡、凑段数或达到字数拆开完整自然表达"))
        assertTrue(legacy.contains("历史消息用于理解事实、称呼和未完话题，不是措辞、篇幅或旁白密度的范本"))

        val directorLegacy = assembler.build(PromptBuildRequest(session = session, userContent = "好呀。", mode = "director"))
        val directorLegacySystem = directorLegacy.first { it.role == "system" }.content
        val directorTail = directorLegacy.last().content
        assertTrue(directorLegacySystem.contains("只写【台词】、只写【旁白】"))
        assertTrue(!directorTail.contains("【旁白】和【台词】"), "旧尾部不能再次要求两种片段同时出现")
        assertTrue(directorTail.contains("按本轮情境输出【台词】、【旁白】或两者自然组合"))

        harness.settingsRepository.promptEngineV2Enabled = true
        harness.settingsRepository.narSegMin = 1
        val configured = assembler.build(PromptBuildRequest(session = session, userContent = "你手冷吗？", mode = "offline"))
            .first { it.role == "system" }.content
        assertTrue(configured.contains("可按情境选择只写【台词】、只写【旁白】"))
        assertTrue(!configured.contains("1~3段【旁白】"), "保存的旧值也不能恢复固定结构")

        val directorV2 = assembler.build(PromptBuildRequest(session = session, userContent = "好呀。", mode = "director"))
            .first { it.role == "system" }.content
        assertTrue(directorV2.contains("不设旁白/台词比例"))
        assertTrue(directorV2.contains("不要求末段必须是台词"))
    }

    @Test
    fun currentContractOverridesFixedShapeTextInLegacyCustomProtocol() = runBlocking {
        val (harness, _) = harness()
        harness.settingsRepository.saveCustomPromptTemplate("private", "director", "你是{{OPERATOR_NAME}}。", PromptTemplates.VERSION)
        harness.settingsRepository.savePromptModule(
            "protocol", "private", "director",
            "旧要求：每轮必须先旁白再台词，最后一段必须是台词。\n用户自定义的成人场景表达补充应保留。", PromptTemplates.VERSION,
        )
        val assembler = PrivatePromptAssembler(
            store = harness.store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
        )

        val system = assembler.build(PromptBuildRequest(session = session, userContent = "继续。", mode = "director"))
            .first { it.role == "system" }.content

        assertTrue(system.contains("旧要求：每轮必须先旁白再台词"))
        assertTrue(system.contains("用户自定义的成人场景表达补充应保留。"))
        assertTrue(system.contains("本协议优先，当前轮不要求采用任何一种旁白/台词组合"))
        assertTrue(system.contains("只输出有意义的自然片段"))

        harness.settingsRepository.promptEngineV2Enabled = true
        val v2System = assembler.build(PromptBuildRequest(session = session, userContent = "继续。", mode = "director"))
            .first { it.role == "system" }.content
        assertTrue(v2System.contains("若旧模板或自定义协议中写有每轮必须旁白、固定段数、动作开头/台词结尾、交叉或配对，这些仅适用于历史格式；本协议优先"))
        assertTrue(v2System.contains("不设旁白/台词比例"))
        assertTrue(v2System.contains("用户自定义的成人场景表达补充应保留。"))
    }

    @Test
    fun directorPromptKeepsNaturalRoleVoiceAndDoesNotReintroduceFixedShape() = runBlocking {
        val (harness, assembler) = harness()
        for (v2 in listOf(false, true)) {
            harness.settingsRepository.promptEngineV2Enabled = v2
            val system = assembler.build(PromptBuildRequest(session = session, userContent = "接着刚才的话说。", mode = "director"))
                .first { it.role == "system" }.content
            if (v2) {
                assertTrue(system.contains("旁白只用简单、温和、能体现角色性格的短句"), "voice v2=$v2")
                assertTrue(system.contains("动作、神态和台词可以按当下节奏自由交错"), "natural mix v2=$v2")
            } else {
                assertTrue(system.contains("动作和神态用简单、温和、能体现角色性格的短旁白表达"), "voice v2=$v2")
                assertTrue(system.contains("动作、神态与台词按当下互动自然组合"), "natural mix v2=$v2")
            }
            assertTrue(system.contains("不设旁白/台词比例"), "ratio v2=$v2")
            assertTrue(!system.contains("本轮必须输出1~3段【旁白】"), "legacy min narration v2=$v2")
            assertTrue(!system.contains("默认按【旁白】→【台词】→【旁白】→【台词】交叉排列"), "legacy cross v2=$v2")
            assertTrue(!system.contains("第一段应为【旁白】"), "legacy first v2=$v2")
        }
    }

    @Test
    fun directorPromptIncludesIndependentEditableIntimacyModuleInBothEngines() = runBlocking {
        val (harness, assembler) = harness()
        for (v2 in listOf(false, true)) {
            harness.settingsRepository.promptEngineV2Enabled = v2
            val system = assembler.build(PromptBuildRequest(session = session, userContent = "顺着刚才的话自然回应。", mode = "director"))
                .first { it.role == "system" }.content
            assertTrue(system.contains("【亲密与成人主题（NSFW）】"), "nsfw title v2=$v2")
            assertTrue(system.contains("不必每次确认或解释"), "nsfw natural confirmation v2=$v2")
            assertTrue(system.contains("用户是场外导演"), "director boundary v2=$v2")
            assertEquals(1, Regex("【亲密与成人主题（NSFW）】").findAll(system).count())
        }
    }

    @Test
    fun trustedContextBlock_isWrappedWithBoundaries() = runBlocking {
        val (_, assembler) = harness()
        val messages = assembler.build(PromptBuildRequest(session = session, userContent = "继续", mode = "offline"))
        val trusted = messages.firstOrNull { it.role == "user" && it.content.contains("【本轮参考资料】") }
        assertTrue(trusted != null, "缺少【本轮参考资料】边界块")
        val content = trusted!!.content
        assertTrue(content.indexOf("【资料开始】") in 1 until content.indexOf("【资料结束】"))
        assertTrue(content.contains("以下内容由应用提供"))
    }

    @Test
    fun historyMessages_formattedAsScriptAndImage() = runBlocking {
        val (_, assembler) = harness()
        val messages = assembler.build(PromptBuildRequest(session = session, userContent = "嗯，周末一起去吧。", mode = "online"))
        val joined = messages.joinToString("\n") { it.content }
        // ai_json 历史 → 【台词】/【旁白】标签；图片历史 → 用户发送图片；纯文本 AI → 原文。
        assertTrue(joined.contains("【台词】是呀，风很舒服。"))
        assertTrue(joined.contains("【旁白】她朝你笑了笑"))
        assertTrue(joined.contains("用户发送图片：一张纯色小图；附言：我拍的图"))
        assertTrue(joined.contains("周末一起出去逛逛？"))
    }

    @Test
    fun userContentAndOutputRequirements_tailInFixedOrder() = runBlocking {
        val (_, assembler) = harness()
        val messages = assembler.build(PromptBuildRequest(session = session, userContent = "嗯，周末一起去吧。", mode = "online"))
        val last = messages.last()
        val secondLast = messages[messages.size - 2]
        assertTrue(secondLast.content.startsWith("【用户本轮消息】"))
        assertTrue(secondLast.content.contains("用户：嗯，周末一起去吧。"))
        assertTrue(last.content.startsWith("【输出要求】"))
        assertTrue(last.content.contains("第一行必须是【状态】"))
    }

    @Test
    fun userContentPlaceholder_renderedIntoCustomTemplate() = runBlocking {
        val (harness, _) = harness()
        harness.settingsRepository.saveCustomPromptTemplate("private", "online", "你是角色。用户说：{{USER_CONTENT}}", 39)
        val assembler = PrivatePromptAssembler(
            store = harness.store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
        )
        val messages = assembler.build(PromptBuildRequest(session = session, userContent = "测试占位符", mode = "online"))
        val system = messages.first { it.role == "system" }.content
        // USER_CONTENT 在 system 层恒空（T18 PromptRender.CachePromptLayering 契约），内容押尾于【用户本轮消息】。
        assertTrue(system.contains("用户说："))
        assertTrue(!system.contains("用户说：测试占位符"))
        assertTrue(system.contains("【应用保护规则】")) // foundation 恒在最前
        // 【用户本轮消息】在【输出要求】之前（输出要求恒压尾）。
        assertTrue(messages[messages.size - 2].content.contains("用户：测试占位符"))
        assertTrue(messages.last().content.startsWith("【输出要求】"))
    }

    @Test
    fun userLastMessageDuplicate_removedFromHistory() = runBlocking {
        val (_, assembler) = harness()
        // 历史末条与 USER_CONTENT 相同 → 从历史剔除（oracle :3322-3324）。
        val messages = assembler.build(
            PromptBuildRequest(session = session, userContent = "周末一起出去逛逛？", mode = "online"),
        )
        val userRoleContents = messages.filter { it.role == "user" }.map { it.content }
        // 历史里的那条 "周末一起出去逛逛？" 不作为独立 history 行出现（仅【用户本轮消息】）。
        assertTrue(userRoleContents.none { it == "周末一起出去逛逛？" })
    }

    @Test
    fun savedPrivateSegmentCountDoesNotEnterTagProtocol() = runBlocking {
        val (harness, _) = harness()
        harness.settingsRepository.diaSegMin = 3
        harness.settingsRepository.diaSegMax = 5
        val assembler = PrivatePromptAssembler(
            store = harness.store, settings = harness.settingsRepository, codec = DefaultReplyCodec(), clock = harness.clock,
        )
        val messages = assembler.build(PromptBuildRequest(session = session, userContent = "你好", mode = "online"))
        val system = messages.first { it.role == "system" }.content
        assertTrue(system.contains("正文至少有一段【台词】"))
        assertTrue(!system.contains("3~5段台词"))
    }
}
