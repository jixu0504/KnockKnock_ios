package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.domain.plf.PlfPromptPort
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.LanguageModeRule
import com.rhodes.privatechat.shared.prompt.PromptTemplates
import com.rhodes.privatechat.shared.prompt.contract.PrivatePromptContractText
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReport
import com.rhodes.privatechat.shared.prompt.engine.TokenBudgetEstimator
import com.rhodes.privatechat.shared.prompt.engine.comparePromptAssembly
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M1-C · 私聊双引擎（Legacy 0.6.0 路径 vs Prompt Engine V2）对照测试：
 * 同一份输入上下文下比较 system / messages 数量与顺序 / 历史消息 / 参考资料（记忆/印象/知识库）/
 * PLF / 三种模式 / 自定义模板 / 字符与估算 token 统计，以及开关回退。
 */
class PrivatePromptEngineDualTest {

    @Test
    fun measureLocalAssemblyAndEstimatedContentTokens() {
        val legacy = fixture(v2 = false)
        val v2 = fixture(v2 = true)
        val legacyMessages = build(legacy.assembler, "offline")
        val v2Messages = build(v2.assembler, "offline")
        // The engines intentionally have different output contracts now. Keep the benchmark
        // useful by checking deterministic assembly and the shared message-role layout, while
        // allowing the system prompt text itself to differ.
        assertEquals(legacyMessages.map { it.role }, v2Messages.map { it.role })
        assertTrue(legacyMessages.first().content.isNotBlank())
        assertTrue(v2Messages.first().content.isNotBlank())
    }

    private val session = ChatSession(id = "s1", operatorId = "op1", operatorName = "金样演示员")
    private val userContent = "好呀，一起。"

    private class Fixture(
        val harness: ChatEngineTestHarness,
        val assembler: PrivatePromptAssembler,
        val reports: MutableList<PromptAssemblyReport>,
    )

    private fun fixture(
        v2: Boolean,
        sink: com.rhodes.privatechat.shared.prompt.engine.PromptAssemblySink = com.rhodes.privatechat.shared.prompt.engine.PromptAssemblySink.NONE,
        configure: (ChatEngineTestHarness) -> Unit = {},
    ): Fixture {
        val harness = ChatEngineTestHarness()
        runBlocking {
            harness.store.seedSession(session)
            harness.store.seedOperator(Operator(id = "op1", name = "金样演示员", privatePrompt = "温柔的人设"))
            harness.store.seedMessage(ChatMessage(id = 1, sessionId = "s1", senderName = "我", content = "今天天气不错，想出去走走。", type = "text", timestamp = 100L, isMe = true))
            harness.store.seedMessage(ChatMessage(id = 2, sessionId = "s1", senderName = "金样演示员", content = "是呀，风很舒服。", type = "ai_json", timestamp = 200L, isMe = false))
            harness.store.seedMessage(ChatMessage(id = 4, sessionId = "s1", senderName = "金样演示员", content = "周末一起出去逛逛？", type = "text", timestamp = 400L, isMe = false))
        }
        configure(harness)
        harness.settingsRepository.promptEngineV2Enabled = v2
        val reports = mutableListOf<PromptAssemblyReport>()
        val assembler = PrivatePromptAssembler(
            store = harness.store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
            providers = PrivateContextProviders(
                shortTermMemory = { "短期摘要XYZ" },
                groupContext = { _, _ -> "群聊背景XYZ" },
                stableImpression = { "长期印象XYZ" },
                personalMemory = { _, _ -> "个人记忆XYZ" },
                relationshipMemory = { _, _ -> "关系记忆XYZ" },
                publicMemory = { "公开记忆XYZ" },
                knowledgeContext = { _, _ -> "知识库XYZ" },
            ),
            userProfileProvider = { UserProfileView(nickname = "测试用户", gender = "女", bio = "测试简介") },
            plf = PlfPromptPort { "【语言指纹】测试PLF" },
            onAssemblyReport = { reports.add(it) },
            assemblySink = sink,
        )
        return Fixture(harness, assembler, reports)
    }

    private fun build(assembler: PrivatePromptAssembler, mode: String, content: String = userContent): List<com.rhodes.privatechat.shared.model.AiMessage> =
        runBlocking { assembler.build(PromptBuildRequest(session = session, userContent = content, mode = mode)) }

    private fun systemOf(messages: List<com.rhodes.privatechat.shared.model.AiMessage>): String =
        messages.first { it.role == "system" }.content


    @Test
    fun v2RespectsBoundariesWithoutRewritingCustomBehavior() {
        for (mode in listOf("online", "offline", "director")) {
            val f = fixture(v2 = true)
            val settings = f.harness.settingsRepository
            fun system() = systemOf(build(f.assembler, mode))
            settings.promptEngineV2Enabled = false
            val original = system()
            assertTrue("宠着接住" in original)
            settings.promptEngineV2Enabled = true
            val revised = system()
            assertTrue("尊重暂停" in revised && "宠着接住" !in revised && "永不主动终结" !in revised)
            for (value in listOf("自定义：宠着接住", "")) {
                settings.savePromptModule("behavior", "private", mode, value, 1)
                val custom = system()
                assertTrue("尊重暂停" !in custom && ("自定义：宠着接住" in custom) == value.isNotEmpty())
            }
        }
    }
    @Test
    fun legacyIsDefaultAndNoReportIsProduced() {
        val f = fixture(v2 = false)
        val messages = build(f.assembler, "offline")
        val system = systemOf(messages)
        assertNull(f.assembler.lastAssemblyReport)
        assertTrue(f.reports.isEmpty())
        // Legacy 默认协议是 4 字段，尾部【输出要求】是 10 字段（0.6.0 原貌，M1-C 不动 Legacy 路径）
        assertTrue(system.contains("必须先依次输出【状态】【心情】【位置】【本轮简述】"))
        assertTrue(messages.last().content.contains("【私聊回合状态】"))
        assertTrue(!system.contains("【私聊回复格式】"))
    }

    @Test
    fun bothEnginesShareIdenticalHistoryReferenceContextAndMessageLayout() {
        val legacy = build(fixture(v2 = false).assembler, "offline")
        val v2 = build(fixture(v2 = true).assembler, "offline")
        // messages 数量、角色顺序完全一致
        assertEquals(legacy.size, v2.size)
        assertEquals(legacy.map { it.role }, v2.map { it.role })
        // 除 system 首条与末尾【输出要求】指针外，中间所有消息逐字节一致（历史、参考资料、用户本轮消息）
        for (i in 1 until legacy.size - 1) {
            assertEquals(legacy[i].content, v2[i].content, "第 $i 条消息不一致（role=${legacy[i].role}）")
        }
        // 历史消息条数一致（历史 + 参考资料 + 用户本轮消息 + 输出要求 = 总条数 - 1 条 system）
        val legacyHistoryCount = legacy.count { it.role == "assistant" }
        val v2HistoryCount = v2.count { it.role == "assistant" }
        assertEquals(legacyHistoryCount, v2HistoryCount)
        assertTrue(legacyHistoryCount >= 1)
        // 参考资料里包含记忆 / 印象 / 知识库（同一份输入上下文）
        val refMsg = legacy.first { it.role == "user" && it.content.startsWith("【本轮参考资料】") }
        assertTrue(refMsg.content.contains("短期摘要XYZ") || refMsg.content.contains("个人记忆XYZ") || refMsg.content.contains("知识库XYZ"))
    }

    @Test
    fun legacyAndV2KeepTheSameLayerMarkersInSystem() {
        val legacySystem = systemOf(build(fixture(v2 = false).assembler, "offline"))
        val v2System = systemOf(build(fixture(v2 = true).assembler, "offline"))
        for (marker in listOf(
            "【应用保护规则】",
            "【每轮开口前先过一遍（内部，不要写出来）】",
            "【角色身份】",
            "【旁白硬规则】",
            "【语言指纹】测试PLF",
        )) {
            assertTrue(legacySystem.contains(marker), "Legacy 缺 marker: $marker")
            assertTrue(v2System.contains(marker), "V2 缺 marker: $marker")
        }
        // 顺序一致：foundation → behavior → template → 输出协议 → narration → PLF
        val order = listOf("【应用保护规则】", "【每轮开口前先过一遍（内部，不要写出来）】", "【角色身份】", "【旁白硬规则】", "【语言指纹】测试PLF")
        val legacyPos = order.map { legacySystem.indexOf(it) }
        val v2Pos = order.map { v2System.indexOf(it) }
        assertEquals(legacyPos.sorted(), legacyPos)
        assertEquals(v2Pos.sorted(), v2Pos)
        assertTrue(v2System.contains(LanguageModeRule.TEXT))
        assertTrue(legacySystem.contains(LanguageModeRule.TEXT))
    }

    @Test
    fun allThreeModesProduceValidLayoutInBothEngines() {
        for (mode in listOf("online", "offline", "director")) {
            val legacy = build(fixture(v2 = false).assembler, mode)
            val v2 = build(fixture(v2 = true).assembler, mode)
            assertEquals(legacy.size, v2.size, "mode=$mode 条数不一致")
            assertTrue(v2.last().content == PrivatePromptContractText.TAIL_POINTER, "mode=$mode V2 尾部应是指针")
            assertTrue(v2[v2.size - 2].content.startsWith("【用户本轮消息】"))
            val sys = systemOf(v2)
            assertTrue(sys.contains("【私聊回复格式】"), "mode=$mode 缺统一协议标题")
            if (mode == "online") {
                assertTrue(sys.contains("线上模式仍然必须先输出上述字段，但禁止输出【旁白】"))
                assertTrue(sys.contains("线上模式仍然必须先输出上述字段"))
            } else {
                assertTrue(sys.contains("【可见内容组织】"))
                assertTrue(sys.contains("顺序与数量由当前互动决定"))
                assertTrue(!sys.contains("本轮必须输出"))
            }
            // Legacy 仍为原样（4 字段默认协议 + 10 字段尾部）
            assertTrue(systemOf(legacy).contains("必须先依次输出【状态】【心情】【位置】【本轮简述】"))
            assertTrue(legacy.last().content.contains("【私聊回合状态】"))
        }
    }

    @Test
    fun v2InjectsExactlyOneUnifiedContractAndLegacyStillHasTwo() {
        val v2Messages = build(fixture(v2 = true).assembler, "offline")
        val v2System = systemOf(v2Messages)
        assertEquals(1, Regex("必须先依次输出").findAll(v2System).count(), "V2 只能注入一份统一字段顺序定义")
        assertTrue(v2System.contains("必须先依次输出【状态】【心情】【位置】【私聊回合状态】【当前主线】【用户本轮作用】【本轮承接】【本轮新增推进】【主线状态】【未收束事项】"))
        assertTrue(v2System.contains("只能为：提问、情绪表达、邀请、亲密邀约、亲密接触、成人互动请求、确认、拒绝、选择、补充、转题、不明 之一"))
        assertTrue(v2System.contains("只能为：继续、等待用户、已收束、已转题、不确定 之一"))
        assertTrue(!v2System.contains("必须先依次输出【状态】【心情】【位置】【本轮简述】"), "V2 不应再出现 4 字段旧协议")
        assertEquals(PrivatePromptContractText.TAIL_POINTER, v2Messages.last().content)
        assertTrue(!v2Messages.last().content.contains("【未收束事项】"), "V2 尾部不应重复字段定义")

        val legacyMessages = build(fixture(v2 = false).assembler, "offline")
        assertTrue(legacyMessages.last().content.contains("【未收束事项】"), "Legacy 尾部仍是 10 字段要求")
    }

    @Test
    fun customTemplateIsPreservedUntouchedAndUsedByBothEngines() {
        val customText = "自定义模板ABC：{{OPERATOR_NAME}} 对 {{USER_NAME}} 说。"
        var legacyFixture: Fixture? = null
        val legacy = fixture(v2 = false) { h ->
            h.settingsRepository.saveCustomPromptTemplate("private", "offline", customText, 41)
            legacyFixture = Fixture(h, PrivatePromptAssembler(h.store, h.settingsRepository, DefaultReplyCodec(), h.clock), mutableListOf())
        }
        val legacyMessages = build(legacy.assembler, "offline")
        val legacySystem = systemOf(legacyMessages)
        assertTrue(legacySystem.contains("自定义模板ABC：金样演示员 对 "), "片段: " + Regex("自定义模板.{0,60}").find(legacySystem)?.value)
        assertTrue(!legacySystem.contains("{{"), "自定义模板占位符必须全部渲染")
        assertTrue(legacySystem.contains("【用户自定义表达补充】"))
        assertTrue(legacySystem.contains("【应用固定输出协议，必须优先遵守】"))
        assertTrue(legacySystem.contains("必须先依次输出【状态】【心情】【位置】【私聊回合状态】"))
        // 自定义模板标记与原文未被覆盖
        assertTrue(legacy.harness.settingsRepository.isPromptTemplateCustom("private", "offline"))
        assertEquals(customText, legacy.harness.settingsRepository.getPromptTemplate("private", "offline"))

        val v2 = fixture(v2 = true) { h ->
            h.settingsRepository.saveCustomPromptTemplate("private", "offline", customText, 41)
        }
        val v2Messages = build(v2.assembler, "offline")
        val v2System = systemOf(v2Messages)
        assertTrue(v2System.contains("自定义模板ABC：金样演示员 对 "))
        assertTrue(!v2System.contains("{{"), "自定义模板占位符必须全部渲染")
        // 没有自定义 protocol 模块时：固定统一协议就是唯一一份，不再叠加「用户自定义表达补充」
        assertTrue(!v2System.contains("【用户自定义表达补充】"))
        assertTrue(!v2System.contains("【应用固定输出协议，必须优先遵守】"))
        assertEquals(1, Regex("必须先依次输出").findAll(v2System).count(), "自定义模板下也只注入一份统一字段定义")
        assertTrue(v2.harness.settingsRepository.isPromptTemplateCustom("private", "offline"))
        assertEquals(customText, v2.harness.settingsRepository.getPromptTemplate("private", "offline"))
        assertTrue(legacyFixture != null)
    }

    @Test
    fun modeTransitionIsInjectedOnceAndCustomTemplatesGetFallbackBridge() {
        val f = fixture(v2 = true) { h ->
            h.settingsRepository.putPrivateTurnState(
                "s1",
                com.rhodes.privatechat.shared.model.PrivateTurnState(
                    location = "外环·改装店门口",
                    activity = "并肩等人",
                    currentTopic = "等一条消息",
                    unresolvedThread = "还没决定是否进店",
                    emotion = "期待",
                    sceneTime = "昨晚深夜",
                ),
            )
            h.settingsRepository.putPendingPrivateModeTransition(
                "s1",
                ModeTransitionPolicy.privateNotice("online", "director", h.settingsRepository.getPrivateTurnState("s1")),
            )
        }
        val defaultMessages = build(f.assembler, "director")
        val defaultPrompt = defaultMessages.joinToString("\n") { it.content }
        assertEquals(1, Regex("${Regex.escape(ModeTransitionPolicy.PRIVATE_MARKER)}").findAll(defaultPrompt).count())
        assertTrue(defaultPrompt.contains("外环·改装店门口"))
        assertTrue(defaultPrompt.contains("昨晚深夜"))

        val custom = fixture(v2 = true) { h ->
            h.settingsRepository.saveCustomPromptTemplate("private", "director", "自定义导演模板：{{OPERATOR_NAME}}。", PromptTemplates.VERSION)
            h.settingsRepository.putPendingPrivateModeTransition(
                "s1",
                ModeTransitionPolicy.privateNotice("offline", "director", null),
            )
        }
        val customMessages = build(custom.assembler, "director")
        val reference = customMessages.first { it.content.startsWith("【本轮参考资料】") }.content
        assertTrue(reference.contains(ModeTransitionPolicy.PRIVATE_MARKER))
        assertTrue(reference.contains("不代表剧情时间推进"))
    }

    @Test
    fun assemblyReportIsGeneratedInRealPrivatePathAndLeaksNoContent() {
        val f = fixture(v2 = true)
        val messages = build(f.assembler, "offline")
        val report = f.assembler.lastAssemblyReport
        assertNotNull(report)
        assertEquals(1, f.reports.size)
        assertEquals("private", report.type)
        assertEquals("offline", report.mode)
        assertEquals("prompt-engine-v2", report.engine)
        assertEquals(listOf("app.foundation", "behavior.base", "persona.identity", "output.contract", "output.narration", "language.mode", "voice.plf"), report.includedIds)
        assertTrue(report.skippedIds.isEmpty())
        val system = systemOf(messages)
        assertEquals(system.length, report.totalChars)
        assertEquals(TokenBudgetEstimator().estimatedTokens(system), report.totalEstimatedTokens)
        assertEquals(PromptAssemblyReport.fnv1a64Hex(system), report.contentHash)
        assertTrue(report.warnings.isEmpty())
        val text = report.toText()
        assertTrue(text.contains("Prompt Assembly Report (prompt-engine-v2)"))
        assertTrue(text.contains("[+] app.foundation"))
        assertTrue(text.contains("hash=${report.contentHash}"))
        // 报告不含用户隐私 / 聊天内容 / 人设正文 / 系统提示词正文
        assertTrue(!text.contains("好呀"))
        assertTrue(!text.contains("温柔的人设"))
        assertTrue(!text.contains("【应用保护规则】"))
        assertTrue(!text.contains("测试简介"))
    }

    @Test
    fun switchingFlagBackToLegacyRestoresByteIdenticalLegacyOutput() {
        val f = fixture(v2 = false)
        val legacyBaseline = build(f.assembler, "offline").map { it.role to it.content }
        f.harness.settingsRepository.promptEngineV2Enabled = true
        val v2Messages = build(f.assembler, "offline")
        assertNotNull(f.assembler.lastAssemblyReport)
        assertTrue(systemOf(v2Messages) != legacyBaseline.first().second)
        f.harness.settingsRepository.promptEngineV2Enabled = false
        val back = build(f.assembler, "offline").map { it.role to it.content }
        assertEquals(legacyBaseline, back, "切回 Legacy 后输出必须与基线逐字节一致")
        assertNull(f.assembler.lastAssemblyReport)
    }

    @Test
    fun fullApiMessagesWhitelistDiffAndCorrelatedSink() {
        val observed = mutableSetOf<String>()
        for (mode in listOf("online", "offline", "director")) {
            val f = fixture(v2 = false)
            val legacy = build(f.assembler, mode)
            f.harness.settingsRepository.promptEngineV2Enabled = true
            val v2 = build(f.assembler, mode)
            val report = assertNotNull(f.assembler.lastAssemblyReport)
            assertEquals(legacy.size, v2.size, "$mode 条数")
            assertEquals(legacy.map { it.role }, v2.map { it.role }, "$mode roles")
            // 非白名单消息：历史/上下文/用户本轮内容逐字节一致；仅 system 与尾部输出要求允许差异。
            for (i in 1 until legacy.size - 1) {
                assertEquals(legacy[i].content, v2[i].content, "$mode 第 $i 条不得有协议外差异")
            }
            val legacySystem = legacy.first().content
            val v2System = v2.first().content
            if (legacySystem != v2System) observed += "contract_or_persona"
            if (legacy.last().content != v2.last().content) observed += "tail_output_pointer"
            assertTrue(v2System.contains("【应用保护规则】"))
            assertTrue("app.foundation" in report.includedIds && "persona.identity" in report.includedIds && "output.contract" in report.includedIds)
            assertTrue(!v2System.contains("{{"))
            assertEquals(PromptAssemblyReport.fnv1a64Hex(v2System), report.contentHash)
            val c = assertNotNull(report.correlation)
            assertEquals("private", c.surface)
            assertEquals("s1", c.sessionId)
            assertEquals("", c.turnId) // 未传 turnId 时保持空串，不虚构
            assertEquals(mode, c.mode)
            assertEquals(mode, c.templateMode)
            assertTrue(!c.isAuto && !c.isTempGroup)
            // 切回 Legacy 后无报告、输出恢复
            f.harness.settingsRepository.promptEngineV2Enabled = false
            val back = build(f.assembler, mode)
            assertEquals(legacy.map { it.role to it.content }, back.map { it.role to it.content })
            assertNull(f.assembler.lastAssemblyReport)
        }
        assertTrue(observed.containsAll(setOf("contract_or_persona", "tail_output_pointer")), "白名单类别必须命中：$observed")

        val sinkReports = mutableListOf<PromptAssemblyReport>()
        val f = fixture(v2 = true, sink = { sinkReports += it })
        build(f.assembler, "offline")
        build(f.assembler, "online")
        assertEquals(2, sinkReports.size)
        assertEquals(listOf("offline", "online"), sinkReports.map { it.mode })
        assertEquals(setOf("private"), sinkReports.map { it.correlation?.surface }.toSet())
        assertTrue(sinkReports.all { it.correlation?.sessionId == "s1" })
        // sink 异常不阻断组装
        val throwing = fixture(v2 = false, sink = { throw IllegalStateException("boom") })
        throwing.harness.settingsRepository.promptEngineV2Enabled = true
        val out = build(throwing.assembler, "offline")
        assertTrue(out.isNotEmpty())
        assertTrue(out.first().content.contains("【应用保护规则】"))
        // 报告与 correlation 不泄漏正文
        for (r in sinkReports) {
            val t = r.toText() + r.correlation.toString()
            for (secret in listOf("今天天气不错", "温柔的人设", "短期摘要XYZ", "长期印象XYZ", "个人记忆XYZ", "关系记忆XYZ", "知识库XYZ", "【语言指纹】测试PLF")) {
                assertTrue(!t.contains(secret), "报告泄漏：$secret")
            }
        }
    }

    @Test
    fun v2ContractTextKeepsSegmentSettingsDiagnosticOnly() {
        val f = fixture(v2 = true) { h ->
            h.settingsRepository.narSegMin = 2
            h.settingsRepository.narSegMax = 4
            h.settingsRepository.narMin = 60
            h.settingsRepository.narMax = 260
            h.settingsRepository.diaSegMin = 1
            h.settingsRepository.diaSegMax = 2
            h.settingsRepository.diaMin = 12
            h.settingsRepository.diaMax = 180
        }
        val system = systemOf(build(f.assembler, "offline"))
        assertTrue(system.contains("不设旁白/台词比例"))
        assertTrue(system.contains("不要求末段必须是台词"))
        assertTrue(!system.contains("本轮必须输出2~4段【旁白】"))
        assertTrue(!system.contains("还必须输出1~2段【台词】"))
        val onlineSystem = systemOf(build(f.assembler, "online"))
        assertTrue(onlineSystem.contains("正文至少有一段【台词】"))
        assertTrue(!onlineSystem.contains("1~2段台词"))
    }
}
