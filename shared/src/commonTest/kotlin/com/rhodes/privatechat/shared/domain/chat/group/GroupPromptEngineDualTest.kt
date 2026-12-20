package com.rhodes.privatechat.shared.domain.chat.group

import com.rhodes.privatechat.shared.domain.plf.PlfPromptPort
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.prompt.contract.GroupPromptContractText
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReport
import com.rhodes.privatechat.shared.prompt.engine.TokenBudgetEstimator
import com.rhodes.privatechat.shared.prompt.engine.comparePromptAssembly
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M1-D-C · 群聊双引擎（Legacy 0.6.0 路径 vs Prompt Engine V2）对照测试：
 * 同一份 GroupPromptBuildRequest 下比较 messages 数量/role 顺序、历史、runtime user 消息、用户本轮消息、
 * 四种模式 + auto、普通群/临时群、自定义模板、上下文注入、OutputContract 唯一注入、Assembly Report 与隐私。
 */
class GroupPromptEngineDualTest {

    @Test
    fun measureLocalAssemblyAndEstimatedContentTokens() {
        val legacy = runBlocking { fixture(configure = ::richContext) }
        val v2 = runBlocking { fixture(configure = ::richContext) }
        legacy.h.settings.promptEngineV2Enabled = false
        v2.h.settings.promptEngineV2Enabled = true
        // A greeting deliberately bypasses knowledge retrieval. Benchmark a substantive turn.
        val prompt = request(requestText = "月港码头怎么去？")
        for (fixture in listOf(legacy, v2)) {
            val messages = assemble(fixture, prompt).apiMessages
            assertTrue(messages.any { "知识库召回_UNIQUE" in it.content })
            assertTrue(messages.any { "群记忆_UNIQUE" in it.content })
        }
        comparePromptAssembly(
            "group-offline",
            legacy = { assemble(legacy, prompt).apiMessages },
            v2 = { assemble(v2, prompt).apiMessages },
        )
    }

    private val g = GroupEngineHarness.GROUP_ID

    private class Fixture(
        val h: GroupEngineHarness,
        val assembler: DefaultGroupPromptAssembler,
        val reports: MutableList<PromptAssemblyReport>,
    )

    private suspend fun fixture(
        groupId: String = g,
        sink: com.rhodes.privatechat.shared.prompt.engine.PromptAssemblySink = com.rhodes.privatechat.shared.prompt.engine.PromptAssemblySink.NONE,
        configure: suspend (GroupEngineHarness) -> Unit = {},
    ): Fixture {
        val h = GroupEngineHarness()
        h.seedGroup(groupId = groupId)
        h.seedUserMessage(groupId = groupId, content = "你们在吗？")
        h.seedAiReply(groupId = groupId)
        configure(h)
        val reports = mutableListOf<PromptAssemblyReport>()
        val assembler = DefaultGroupPromptAssembler(
            store = h.store,
            extras = h.extras,
            contextSource = h.context,
            promptSource = h.promptSource,
            settings = h.settings,
            config = h.config,
            clock = h.clock,
            plf = PlfPromptPort { "【语言指纹】测试群PLF" },
            onAssemblyReport = { reports.add(it) },
            assemblySink = sink,
        )
        return Fixture(h, assembler, reports)
    }

    private fun request(
        mode: String = "offline",
        isAuto: Boolean = false,
        autoSpeak: Boolean = false,
        requestText: String = "你们在吗？",
        groupId: String = g,
        groupName: String = "测试群",
    ) = GroupPromptBuildRequest(
        groupId = groupId,
        groupName = groupName,
        mode = mode,
        isAuto = isAuto,
        autoSpeak = autoSpeak,
        requestText = requestText,
        originalUserText = requestText,
        userMessage = when {
            isAuto -> "（用户没有新发言。请只根据最近群聊自然延续话题，不要替用户发言。）"
            autoSpeak -> "（群聊已空闲一段时间，代理人自然地闲聊起来，无需等待用户发言。）"
            else -> requestText
        },
        batchIds = emptySet(),
        retryMessageId = null,
        sourceMessageId = null,
        userMessageAlreadyStored = false,
        turnElapsedMs = { 0L },
    )

    private fun assemble(f: Fixture, req: GroupPromptBuildRequest = request()) = runBlocking { f.assembler.assemble(req) }

    private fun systemOf(messages: List<AiMessage>): String = messages.first { it.role == "system" }.content

    @Test
    fun scopedGroupFollowUpAndAutoUseOnlyRecentGroupText() = runBlocking {
        val f = fixture { h ->
            h.context.blocks[GroupOptionalContext.KNOWLEDGE_BINDINGS] = "bound"
            h.context.blocks[GroupOptionalContext.KNOWLEDGE_RECALL] = "BOOK_MARKER"
            h.seedUserMessage(groupId = g, id = 40, content = "月港码头", timestamp = 4000)
            h.seedUserMessage(groupId = "group_other", id = 41, content = "OTHER_MARKER", timestamp = 4100)
        }
        for (auto in listOf(false, true)) {
            val messages = assemble(f, request(isAuto = auto, requestText = if (auto) "" else "它在哪？")).apiMessages
            assertTrue(f.h.context.lastKnowledgeQuery.contains("月港码头"))
            assertTrue(messages.any { "BOOK_MARKER" in it.content })
            assertTrue(messages.none { "OTHER_MARKER" in it.content })
        }
        assertTrue(assemble(f, request(requestText = "晚安！")).apiMessages.none { "BOOK_MARKER" in it.content })
    }

    private suspend fun richContext(h: GroupEngineHarness) {
        h.settings.setMemoryInjectionAllowed("group_chat", "RELATIONSHIP", true)
        h.settings.setMemoryInjectionAllowed("group_chat", "MEMBER_PRIVATE_CHAT", true)
        h.context.blocks[GroupOptionalContext.RELATIONSHIP] = "关系背景_UNIQUE"
        h.context.blocks[GroupOptionalContext.MEMBER_PRIVATE] = "成员私聊背景_UNIQUE"
        h.context.blocks[GroupOptionalContext.GROUP_MEMORY] = "群记忆_UNIQUE"
        h.context.blocks[GroupOptionalContext.PUBLIC_MEMORY] = "公开记忆_UNIQUE"
        h.context.blocks[GroupOptionalContext.RECENT_SOCIAL] = "动态背景_UNIQUE"
        h.context.blocks[GroupOptionalContext.KNOWLEDGE_BINDINGS] = "book-1"
        h.context.blocks[GroupOptionalContext.KNOWLEDGE_RECALL] = "知识库召回_UNIQUE"
        h.extras.shortTerm[g] = groupMemory(g, "滚动摘要_UNIQUE")
    }


    @Test
    fun v2RespectsBoundariesWithoutRewritingCustomBehavior() {
        for (mode in listOf("online", "offline", "director")) {
            val f = runBlocking { fixture() }
            val settings = f.h.settings
            fun system() = assemble(f, request(mode = mode, isAuto = false)).apiMessages.first().content
            settings.promptEngineV2Enabled = false
            val original = system()
            assertTrue("宠着接住" in original)
            settings.promptEngineV2Enabled = true
            val revised = system()
            assertTrue("尊重暂停" in revised && "宠着接住" !in revised && "永不主动终结" !in revised)
            for (value in listOf("自定义：宠着接住", "")) {
                settings.savePromptModule("behavior", "group", mode, value, 1)
                val custom = system()
                assertTrue("尊重暂停" !in custom && ("自定义：宠着接住" in custom) == value.isNotEmpty())
            }
        }
    }
    @Test
    fun legacyIsDefaultAndProducesNoReport() {
        val f = runBlocking { fixture() }
        f.h.settings.promptEngineV2Enabled = false
        val result = assemble(f)
        assertNull(f.assembler.lastAssemblyReport)
        assertTrue(f.reports.isEmpty())
        val system = systemOf(result.apiMessages)
        // Legacy 原貌：手写群聊协议 + 尾部 checklist 各含一份字段定义
        assertTrue(system.contains("【群聊回复格式】"))
        assertTrue(system.contains("必须先输出【群聊回合状态】，随后依次输出【当前主线】"))
        assertTrue(result.apiMessages.last().content.contains("必须依次输出【当前主线】"))
    }

    @Test
    fun enablingV2UsesGroupPromptSegmentsAndProducesReport() {
        val f = runBlocking { fixture() }
        f.h.settings.promptEngineV2Enabled = true
        val result = assemble(f)
        val report = f.assembler.lastAssemblyReport
        assertNotNull(report)
        assertEquals(1, f.reports.size)
        assertEquals("group", report.type)
        assertEquals("offline", report.mode)
        assertEquals("prompt-engine-v2", report.engine)
        assertEquals(
            listOf("app.foundation", "behavior.base", "scene.mode", "persona.identity", "voice.plf", "output.contract", "output.narration", "language.mode"),
            report.includedIds,
        )
        val byId = report.segments.associateBy { it.id }
        assertEquals("condition_false", byId["scene.temp_group"]?.skipReason)
        for (id in listOf("relationship.context", "memory.context", "knowledge.context", "user.profile")) {
            assertEquals("empty", byId[id]?.skipReason, "$id 在 Legacy 经模板注入，V2 不应再提供第二份内容")
        }
        val system = systemOf(result.apiMessages)
        assertEquals(system.length, report.totalChars)
        assertEquals(TokenBudgetEstimator().estimatedTokens(system), report.totalEstimatedTokens)
        assertEquals(PromptAssemblyReport.fnv1a64Hex(system), report.contentHash)
        assertTrue(report.warnings.isEmpty())
    }

    @Test
    fun switchingFlagBackToLegacyRestoresByteIdenticalOutput() {
        val f = runBlocking { fixture() }
        f.h.settings.promptEngineV2Enabled = false
        val legacyBaseline = assemble(f).apiMessages.map { it.role to it.content }
        f.h.settings.promptEngineV2Enabled = true
        val v2Messages = assemble(f).apiMessages
        assertNotNull(f.assembler.lastAssemblyReport)
        assertTrue(v2Messages.first().content != legacyBaseline.first().second, "V2 system 应与 Legacy 不同（协议去重）")
        f.h.settings.promptEngineV2Enabled = false
        val back = assemble(f).apiMessages.map { it.role to it.content }
        assertEquals(legacyBaseline, back, "关闭 V2 后必须与 Legacy 基线逐字节一致")
        assertNull(f.assembler.lastAssemblyReport)
    }

    @Test
    fun repeatedTogglingAlternatesDeterministically() {
        val f = runBlocking { fixture() }
        val outputs = mutableMapOf<String, List<Pair<String, String>>>()
        repeat(3) {
            f.h.settings.promptEngineV2Enabled = false
            val legacy = assemble(f).apiMessages.map { it.role to it.content }
            f.h.settings.promptEngineV2Enabled = true
            val v2 = assemble(f).apiMessages.map { it.role to it.content }
            outputs.getOrPut("legacy") { legacy }
            outputs.getOrPut("v2") { v2 }
            assertEquals(outputs["legacy"], legacy)
            assertEquals(outputs["v2"], v2)
        }
        assertTrue(outputs["legacy"] != outputs["v2"])
    }

    @Test
    fun messagesStructureIsIdenticalAcrossEnginesForAllModesAndAuto() {
        for (mode in listOf("online", "offline", "director")) {
            for (isAuto in listOf(false, true)) {
                val f = runBlocking { fixture() }
                val req = request(mode = mode, isAuto = isAuto)
                f.h.settings.promptEngineV2Enabled = false
                val legacy = assemble(f, req).apiMessages
                f.h.settings.promptEngineV2Enabled = true
                val v2 = assemble(f, req).apiMessages
                assertEquals(legacy.size, v2.size, "mode=$mode isAuto=$isAuto 条数")
                assertEquals(legacy.map { it.role }, v2.map { it.role }, "mode=$mode isAuto=$isAuto role 顺序")
                // 除 system 首条与最后一条 checklist 外，其余消息（历史 / runtime user / 本轮输入）逐字节一致
                for (i in 1 until legacy.size - 1) {
                    assertEquals(legacy[i].content, v2[i].content, "mode=$mode isAuto=$isAuto 第 $i 条消息不一致")
                }
                // 历史 assistant 消息数量一致
                assertEquals(
                    legacy.count { it.role == "assistant" },
                    v2.count { it.role == "assistant" },
                    "mode=$mode isAuto=$isAuto 历史条数",
                )
                // 尾部仍是【本轮输出检查清单】
                assertTrue(v2.last().content.startsWith("【本轮输出检查清单】"))
                assertTrue(v2[v2.size - 2].role == "user", "mode=$mode 用户输入消息应在 checklist 之前")
            }
        }
    }

    @Test
    fun onlineOfflineDirectorAutoNarrationRulesInV2() {
        // online：V2 不含旁白协议段
        val online = runBlocking { fixture() }
        online.h.settings.promptEngineV2Enabled = true
        val onlineResult = assemble(online, request(mode = "online"))
        val onlineReport = online.assembler.lastAssemblyReport!!
        assertTrue("output.narration" !in onlineReport.includedIds)
        assertTrue(!systemOf(onlineResult.apiMessages).contains("【旁白硬规则】"))

        // offline：含旁白协议段
        val offline = runBlocking { fixture() }
        offline.h.settings.promptEngineV2Enabled = true
        val offlineResult = assemble(offline, request(mode = "offline"))
        assertTrue("output.narration" in offline.assembler.lastAssemblyReport!!.includedIds)
        assertTrue(systemOf(offlineResult.apiMessages).contains("【旁白硬规则】"))

        // director：导演群聊旁白约束只出现一次，由 output.contract（unified）携带
        val director = runBlocking { fixture() }
        director.h.settings.promptEngineV2Enabled = true
        val directorSystem = systemOf(assemble(director, request(mode = "director")).apiMessages)
        assertEquals(1, Regex("【导演群聊旁白约束】").findAll(directorSystem).count())
        assertTrue(directorSystem.contains("【旁白硬规则】"))

        // auto：mode 仍是真实模式（offline）→ 仍有旁白协议段；模板用 templateMode=auto
        val auto = runBlocking { fixture() }
        auto.h.settings.promptEngineV2Enabled = true
        val autoResult = assemble(auto, request(mode = "offline", isAuto = true))
        assertTrue("output.narration" in auto.assembler.lastAssemblyReport!!.includedIds)
        assertTrue(systemOf(autoResult.apiMessages).contains("【群聊回复格式】"))
        // auto 模式用户输入是【本轮续聊任务】或 auto 占位文本（两种引擎一致）
        val autoLegacy = runBlocking { fixture() }
        autoLegacy.h.settings.promptEngineV2Enabled = false
        val autoLegacyMsgs = assemble(autoLegacy, request(mode = "offline", isAuto = true)).apiMessages
        assertEquals(autoLegacyMsgs.map { it.role }, autoResult.apiMessages.map { it.role })
        for (i in 1 until autoLegacyMsgs.size - 1) {
            assertEquals(autoLegacyMsgs[i].content, autoResult.apiMessages[i].content)
        }
    }

    @Test
    fun tempGroupSegmentsInsertedOnceInOrder() = runBlocking {
        val tempId = "tmpgroup_m1dc_1"
        val f = fixture(groupId = tempId)
        val req = request(groupId = tempId)
        f.h.settings.promptEngineV2Enabled = false
        val legacyMessages = assemble(f, req).apiMessages
        val legacySystem = systemOf(legacyMessages)
        f.h.settings.promptEngineV2Enabled = true
        val v2Messages = assemble(f, req).apiMessages
        val v2System = systemOf(v2Messages)
        val report = f.assembler.lastAssemblyReport!!
        assertTrue("scene.temp_group" in report.includedIds, "临时群应纳入 scene.temp_group")
        // PRESENCE_BLOCK 只在 system 出现一次（不重复注入）
        assertEquals(1, Regex(Regex.escape("【临时群 · 导演与在场判定】")).findAll(v2System).count())
        assertEquals(
            1,
            Regex(Regex.escape("【临时群 · 导演与在场判定】")).findAll(legacySystem).count(),
        )
        // 临时群回复原则（TempGroupDirectorFrame.foundation）
        assertTrue(v2System.contains("当前为临时群的相遇场景"), "临时群基础规则应使用 TempGroupDirectorFrame.foundation")
        assertTrue(legacySystem.contains("当前为临时群的相遇场景"))
        // 顺序：scene.temp_group 在 persona.identity 之后、output.contract 之前
        val idxTemp = v2System.indexOf("【临时群 · 导演与在场判定】")
        val idxTemplate = v2System.indexOf("【群聊回复格式】")
        assertTrue(idxTemp in 0 until idxTemplate)
        // 临时群下两引擎消息结构一致
        assertEquals(legacyMessages.size, v2Messages.size)
        assertEquals(legacyMessages.map { it.role }, v2Messages.map { it.role })
        for (i in 1 until legacyMessages.size - 1) {
            assertEquals(legacyMessages[i].content, v2Messages[i].content, "临时群第 $i 条消息不一致")
        }
        // R1-01：临时群同样保留唯一一次 language.mode 约束（Legacy/V2 行为一致，不重复）
        val lang = com.rhodes.privatechat.shared.prompt.LanguageModeRule.TEXT
        assertEquals(1, Regex(Regex.escape(lang)).findAll(legacySystem).count())
        assertEquals(1, Regex(Regex.escape(lang)).findAll(v2System).count())
        assertTrue("language.mode" in report.includedIds)
    }

    @Test
    fun tempDirectorGroupKeepsPresenceAndDirConstraintOnce() = runBlocking {
        val tempId = "tmpgroup_m1dc_dir"
        val f = fixture(groupId = tempId)
        val req = request(mode = "director", groupId = tempId)
        f.h.settings.promptEngineV2Enabled = true
        val v2System = systemOf(assemble(f, req).apiMessages)
        assertEquals(1, Regex(Regex.escape("【临时群 · 导演与在场判定】")).findAll(v2System).count())
        assertEquals(1, Regex("【导演群聊旁白约束】").findAll(v2System).count())
        assertTrue(v2System.contains("当前为临时群的相遇场景"))
        // 临时群不需要把「导演不在场」硬约束替换失败：sanitize 结果中不得留下模板原文的硬句子
        assertTrue(!v2System.contains("用户是这场戏的导演，本人不在场景里，也不是任何一位在场角色。"))
    }

    @Test
    fun customTemplatePreservedAndUsedByBothEngines() = runBlocking {
        val customText = "自定义群聊模板_UNIQUE：{{GROUP_NAME}}"
        val f = fixture { h ->
            h.settings.saveCustomPromptTemplate("group", "offline", customText, 41)
        }
        val req = request(mode = "offline")
        f.h.settings.promptEngineV2Enabled = false
        val legacySystem = systemOf(assemble(f, req).apiMessages)
        f.h.settings.promptEngineV2Enabled = true
        val v2System = systemOf(assemble(f, req).apiMessages)
        for (sys in listOf(legacySystem, v2System)) {
            assertTrue(sys.contains("自定义群聊模板_UNIQUE"), "自定义模板必须被使用")
            assertTrue(!sys.contains("{{"), "自定义模板占位符必须全部渲染")
        }
        assertTrue(f.h.settings.isPromptTemplateCustom("group", "offline"))
        assertEquals(customText, f.h.settings.getPromptTemplate("group", "offline"))
        // 自定义 protocol 模块仍走「用户自定义表达补充 + 应用固定输出协议」
        val f2 = fixture { h ->
            h.settings.savePromptModule("protocol", "group", "offline", "群自定义协议_UNIQUE", 41)
        }
        f2.h.settings.promptEngineV2Enabled = true
        val v2WithCustomProtocol = systemOf(assemble(f2, request(mode = "offline")).apiMessages)
        assertTrue(v2WithCustomProtocol.contains("群自定义协议_UNIQUE"))
        assertTrue(v2WithCustomProtocol.contains("【用户自定义表达补充】"))
        assertTrue(v2WithCustomProtocol.contains("【应用固定输出协议，必须优先遵守】"))
        assertEquals(1, Regex("必须先依次输出").findAll(v2WithCustomProtocol).count())
    }

    @Test
    fun richContextInjectedEquallyByBothEngines() = runBlocking {
        val f = fixture { h -> richContext(h) }
        val req = request(mode = "offline", requestText = "阿米娅在吗？")
        f.h.settings.promptEngineV2Enabled = false
        val legacyText = assemble(f, req).apiMessages.joinToString("\n") { it.content }
        f.h.settings.promptEngineV2Enabled = true
        val v2Messages = assemble(f, req).apiMessages
        val v2Text = v2Messages.joinToString("\n") { it.content }
        for (marker in listOf(
            "关系背景_UNIQUE", "成员私聊背景_UNIQUE", "群记忆_UNIQUE", "公开记忆_UNIQUE",
            "动态背景_UNIQUE", "知识库召回_UNIQUE", "滚动摘要_UNIQUE", "【语言指纹】测试群PLF",
        )) {
            assertTrue(legacyText.contains(marker), "Legacy 缺 $marker")
            assertTrue(v2Text.contains(marker), "V2 缺 $marker")
            assertEquals(
                legacyText.split(marker).size - 1,
                v2Text.split(marker).size - 1,
                "$marker 在 V2 里出现次数应与 Legacy 一致（不重复注入）",
            )
        }
        // V2 的上下文段应记录 skip=empty（内容来自 Legacy 模板/runtime，不二次注入 system）
        val report = f.assembler.lastAssemblyReport!!
        for (id in listOf("relationship.context", "memory.context", "knowledge.context", "user.profile")) {
            assertEquals("empty", report.segments.first { it.id == id }.skipReason)
        }
    }

    @Test
    fun temporaryV2KeepsItsOwnSummaryAndExcludesExternalSources() = runBlocking {
        val tempId = "tmpgroup_isolation"
        val f = fixture(groupId = tempId) { h ->
            richContext(h)
            h.extras.shortTerm[tempId] = groupMemory(tempId, "临时群摘要_UNIQUE")
            val privateSession = ChatSession(id = "session_amiya", operatorId = "amiya", operatorName = "阿米娅")
            h.store.seedSession(privateSession)
            h.extras.sessions = h.extras.sessions + privateSession
            h.settings.setMemoryInjectionAllowed("private_chat", "PRIVATE_CHAT", true)
            h.extras.shortTerm[privateSession.id] = groupMemory(privateSession.id, "私聊摘要_UNIQUE")
            h.store.seedMessage(ChatMessage(id = 901L, sessionId = privateSession.id, senderName = "我",
                content = "私聊原文_UNIQUE", isMe = true, timestamp = 1_000L))
        }
        f.h.settings.promptEngineV2Enabled = true
        val request = request(groupId = tempId, requestText = "阿米娅在吗？")
        f.h.settings.promptEngineV2Enabled = false
        assemble(f, request)
        assertTrue("私聊原文_UNIQUE" in f.assembler.lastTempGroupPrivateContext())
        assertTrue("私聊摘要_UNIQUE" in f.assembler.lastTempGroupPrivateContext())
        f.h.settings.promptEngineV2Enabled = true
        val text = assemble(f, request).apiMessages.joinToString("\n") { it.content }
        assertTrue("临时群摘要_UNIQUE" in text)
        for (marker in listOf("成员私聊背景_UNIQUE", "群记忆_UNIQUE", "公开记忆_UNIQUE",
            "关系背景_UNIQUE", "动态背景_UNIQUE", "知识库召回_UNIQUE", "滚动摘要_UNIQUE", "私聊原文_UNIQUE", "私聊摘要_UNIQUE")) {
            assertFalse(marker in text)
        }
    }

    @Test
    fun disabledMemberMemoryAndUnboundKnowledgeStayOutOfTheEntireRequest() = runBlocking {
        val f = fixture { h -> richContext(h) }
        val req = request(mode = "offline", requestText = "阿米娅在吗？")
        f.h.settings.promptEngineV2Enabled = true
        f.h.settings.setMemoryInjectionAllowed("group_chat", "MEMBER_PRIVATE_CHAT", false)
        f.h.context.blocks.remove(GroupOptionalContext.KNOWLEDGE_BINDINGS)
        f.h.extras.shortTerm["group_other_same_members"] =
            groupMemory("group_other_same_members", "其他普通群摘要_UNIQUE")

        val restricted = assemble(f, req).apiMessages.joinToString("\n") { it.content }
        assertTrue("群记忆_UNIQUE" in restricted)
        assertTrue("滚动摘要_UNIQUE" in restricted)
        assertFalse("其他普通群摘要_UNIQUE" in restricted)
        assertFalse("成员私聊背景_UNIQUE" in restricted)
        assertFalse("知识库召回_UNIQUE" in restricted)

        f.h.settings.setMemoryInjectionAllowed("group_chat", "MEMBER_PRIVATE_CHAT", true)
        f.h.context.blocks[GroupOptionalContext.KNOWLEDGE_BINDINGS] = "book-1"
        val allowed = assemble(f, req).apiMessages.joinToString("\n") { it.content }
        assertTrue("成员私聊背景_UNIQUE" in allowed)
        assertTrue("知识库召回_UNIQUE" in allowed)
    }

    @Test
    fun outputContractOnlyOnceAndChecklistDedupedInV2() = runBlocking {
        val f = fixture()
        val req = request(mode = "offline")
        f.h.settings.promptEngineV2Enabled = true
        val messages = assemble(f, req).apiMessages
        val system = systemOf(messages)
        assertEquals(1, Regex("必须先依次输出").findAll(system).count(), "V2 system 只注入一份字段定义")
        assertTrue(system.contains("必须先依次输出【群聊回合状态】【当前主线】【用户本轮作用】【本轮承接】【本轮新增推进】【主线状态】【下轮焦点】"))
        assertTrue(!system.contains("随后依次输出【当前主线】"), "V2 不应出现 Legacy 的手写字段顺序句")
        val checklist = messages.last().content
        assertEquals(GroupPromptContractText.checklist("offline", f.h.settings), checklist)
        assertTrue(!checklist.contains("必须依次输出"))
        for (label in listOf("群聊回合状态", "当前主线", "用户本轮作用", "本轮承接", "本轮新增推进", "主线状态", "下轮焦点")) {
            assertTrue(!checklist.contains("【$label】"), "V2 checklist 不应复述【$label】")
        }
    }

    @Test
    fun assemblyReportLeaksNoPrivateContent() = runBlocking {
        val f = fixture { h -> richContext(h) }
        f.h.settings.promptEngineV2Enabled = true
        assemble(f, request(mode = "offline", requestText = "阿米娅在吗？"))
        val report = f.assembler.lastAssemblyReport!!
        val text = report.toText()
        assertTrue(text.startsWith("Prompt Assembly Report (prompt-engine-v2)"))
        assertTrue(text.contains("[+] app.foundation"))
        assertTrue(text.contains("skip=empty"))
        assertTrue(text.contains("estimatedTokens="))
        assertTrue(text.contains("(estimated, not exact tokenizer)"))
        assertTrue(text.contains("hash=${report.contentHash}"))
        for (secret in listOf(
            "你们在吗", "阿米娅在吗", "阿米娅", "关系背景_UNIQUE", "成员私聊背景_UNIQUE",
            "群记忆_UNIQUE", "知识库召回_UNIQUE", "滚动摘要_UNIQUE", "【应用保护规则】", "测试群",
            "【语言指纹】测试群PLF", "温柔", "人设",
        )) {
            assertTrue(!text.contains(secret), "报告泄漏了隐私/正文内容：$secret")
        }
    }

    @Test
    fun reportPresentOnlyWhenV2Active() = runBlocking {
        val f = fixture()
        f.h.settings.promptEngineV2Enabled = true
        assemble(f)
        assertEquals(1, f.reports.size)
        f.h.settings.promptEngineV2Enabled = false
        assemble(f)
        assertEquals(1, f.reports.size, "Legacy 不应再产生报告")
        assertNull(f.assembler.lastAssemblyReport)
    }

    @Test
    fun fullApiMessagesWhitelistDiffAcrossModesAutoAndCorrelation() = runBlocking {
        val observed = mutableSetOf<String>()
        for (mode in listOf("online", "offline", "director")) {
            for (isAuto in listOf(false, true)) {
                val f = fixture()
                val req = request(mode = mode, isAuto = isAuto).copy(turnId = "group:group_test:$mode:$isAuto")
                f.h.settings.promptEngineV2Enabled = false
                val legacy = assemble(f, req)
                assertNull(f.assembler.lastAssemblyReport)
                f.h.settings.promptEngineV2Enabled = true
                val v2 = assemble(f, req)
                val report = assertNotNull(f.assembler.lastAssemblyReport)
                assertEquals(legacy.apiMessages.size, v2.apiMessages.size, "$mode/$isAuto 条数")
                assertEquals(legacy.apiMessages.map { it.role }, v2.apiMessages.map { it.role }, "$mode/$isAuto roles")
                // 非白名单消息（历史/上下文/本轮用户输入）必须逐字节一致；仅 system 与尾部 checklist 允许差异。
                for (i in 1 until legacy.apiMessages.size - 1) {
                    assertEquals(legacy.apiMessages[i].content, v2.apiMessages[i].content, "$mode/$isAuto index=$i")
                }
                val legacySystem = legacy.apiMessages.first().content
                val v2System = v2.apiMessages.first().content
                val legacyTail = legacy.apiMessages.last().content
                val v2Tail = v2.apiMessages.last().content
                if (legacySystem != v2System) observed += "contract_or_persona_or_order"
                if (legacyTail != v2Tail) observed += "group_checklist"
                assertTrue(v2Tail.startsWith("【本轮输出检查清单】"))
                // R1-01：群聊 V2 已补齐 language.mode；与 Legacy 一致且只注入一次（无重复）。
                assertTrue(legacySystem.contains(com.rhodes.privatechat.shared.prompt.LanguageModeRule.TEXT))
                assertTrue(v2System.contains(com.rhodes.privatechat.shared.prompt.LanguageModeRule.TEXT))
                assertEquals(1, Regex(Regex.escape(com.rhodes.privatechat.shared.prompt.LanguageModeRule.TEXT)).findAll(legacySystem).count())
                assertEquals(1, Regex(Regex.escape(com.rhodes.privatechat.shared.prompt.LanguageModeRule.TEXT)).findAll(v2System).count())
                assertTrue("language.mode" in report.includedIds)
                observed += "language_mode_present"
                // 结构不变式 + correlation + 无未渲染占位符
                assertTrue("app.foundation" in report.includedIds)
                assertTrue("persona.identity" in report.includedIds)
                assertTrue("output.contract" in report.includedIds)
                assertTrue(v2System.contains("【群聊回复原则】"))
                assertTrue(!v2System.contains("{{"))
                assertEquals(PromptAssemblyReport.fnv1a64Hex(v2System), report.contentHash)
                assertEquals(v2System.length, report.totalChars)
                val c = assertNotNull(report.correlation)
                assertEquals("group", c.surface)
                assertEquals(g, c.sessionId)
                assertEquals("group:group_test:$mode:$isAuto", c.turnId)
                assertEquals(mode, c.mode)
                assertEquals(if (isAuto) "auto" else mode, c.templateMode)
                assertEquals(isAuto, c.isAuto)
                assertTrue(!c.isTempGroup)
            }
        }
        assertTrue(observed.containsAll(setOf("contract_or_persona_or_order", "group_checklist", "language_mode_present")), "白名单类别必须实际命中：$observed")
    }

    @Test
    fun languageModeGoldenOrderingAcrossModesAndTempGroups() = runBlocking {
        val lang = com.rhodes.privatechat.shared.prompt.LanguageModeRule.TEXT
        for (mode in listOf("online", "offline", "director")) {
            for (gid in listOf(null, "tmpgroup_lang_golden")) {
                val id = gid ?: g
                val f = fixture(groupId = id)
                val req = request(mode = mode, groupId = id)
                f.h.settings.promptEngineV2Enabled = false
                val legacy = systemOf(assemble(f, req).apiMessages)
                f.h.settings.promptEngineV2Enabled = true
                val v2 = systemOf(assemble(f, req).apiMessages)
                val report = assertNotNull(f.assembler.lastAssemblyReport)
                assertEquals(1, Regex(Regex.escape(lang)).findAll(legacy).count(), "Legacy language 一次：$mode/$id")
                assertEquals(1, Regex(Regex.escape(lang)).findAll(v2).count(), "V2 language 一次（不重复）：$mode/$id")
                assertTrue("language.mode" in report.includedIds)
                val contractTitle = "【群聊回复格式】"
                assertTrue(v2.indexOf(lang) > v2.indexOf(contractTitle), "language.mode 在输出协议之后：$mode/$id")
                if (mode != "online") {
                    val narrationTitle = "【旁白硬规则】"
                    assertTrue(v2.indexOf(narrationTitle) in 0 until v2.indexOf(lang), "language.mode 在旁白协议之后")
                }
                assertEquals(PromptAssemblyReport.fnv1a64Hex(v2), report.contentHash)
                assertEquals(v2.length, report.totalChars)
            }
        }
    }

    @Test
    fun assemblySinkReceivesPerTurnCorrelatedReportsAndSurvivesSinkError() = runBlocking {
        val sinkReports = mutableListOf<PromptAssemblyReport>()
        var callbackCount = 0
        val h = GroupEngineHarness()
        h.seedGroup()
        h.seedUserMessage()
        h.seedAiReply()
        h.settings.promptEngineV2Enabled = true
        val assembler = DefaultGroupPromptAssembler(
            store = h.store, extras = h.extras, contextSource = h.context, promptSource = h.promptSource,
            settings = h.settings, config = h.config, clock = h.clock,
            onAssemblyReport = { callbackCount++ },
            assemblySink = { sinkReports += it },
        )
        val turns = listOf("group:group_test:101", "group:group_test:102")
        for (tid in turns) {
            val res = assembler.assemble(request().copy(turnId = tid))
            assertTrue(res.apiMessages.isNotEmpty())
        }
        assertEquals(turns, sinkReports.map { it.correlation?.turnId })
        assertEquals(setOf("group"), sinkReports.map { it.correlation?.surface }.toSet())
        assertTrue(sinkReports.all { it.correlation?.sessionId == g })
        assertEquals(2, callbackCount, "旧兼容回调与稳定 sink 均收到同一报告")
        assertEquals(turns.last(), assembler.lastAssemblyReport?.correlation?.turnId)

        // sink 抛异常不得阻断 Prompt 组装；构造器使用独立 assembler
        val throwing = DefaultGroupPromptAssembler(
            store = h.store, extras = h.extras, contextSource = h.context, promptSource = h.promptSource,
            settings = h.settings, config = h.config, clock = h.clock,
            assemblySink = { throw IllegalStateException("sink boom secret") },
        )
        val res = throwing.assemble(request().copy(turnId = "group:group_test:103"))
        assertTrue(res.apiMessages.isNotEmpty())
        assertTrue(res.apiMessages.first().content.contains("【应用保护规则】"))
        // 报告不泄漏私有正文/关键词
        for (r in sinkReports) {
            val t = r.toText() + r.correlation.toString()
            for (secret in listOf("你们在吗", "关系背景_UNIQUE", "成员私聊背景_UNIQUE", "群记忆_UNIQUE", "知识库召回_UNIQUE", "【语言指纹】测试群PLF")) {
                assertTrue(!t.contains(secret), "报告/关联泄漏：$secret")
            }
        }
    }
}
