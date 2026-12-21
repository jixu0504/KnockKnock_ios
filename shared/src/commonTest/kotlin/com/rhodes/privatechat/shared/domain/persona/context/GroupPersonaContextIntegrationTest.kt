package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.chat.ChatStore
import com.rhodes.privatechat.shared.domain.chat.StreamingClient
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptAssembler
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptAssemblerContractException
import com.rhodes.privatechat.shared.domain.chat.group.GroupEngineEvent
import com.rhodes.privatechat.shared.domain.chat.group.GroupTurnPlan
import com.rhodes.privatechat.shared.domain.chat.group.GroupAllMutedException
import com.rhodes.privatechat.shared.domain.chat.group.GroupMembersUnresolvedException
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildResult
import com.rhodes.privatechat.shared.domain.chat.group.DefaultGroupPromptAssembler
import com.rhodes.privatechat.shared.domain.chat.group.GroupChatEngine
import com.rhodes.privatechat.shared.domain.chat.group.GroupEngineHarness
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildRequest
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.data.MessageMaxIdSource
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionContent
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.definition.TraitSpec
import com.rhodes.privatechat.shared.domain.persona.state.EmotionEntry
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 * M2-E · 群聊 Prompt 集成 + 成员级 pre/post 生命周期测试（内存 store + 假模型 + 记录型 hooks）。
 * 真实 SQLite 持久化隔离由 appleTest 的 GroupPersonaRuntimeSqlTest 验证。
 */
class GroupPersonaContextIntegrationTest {

    private val t0 = 1_765_929_600_000L

    // ===================== A. Prompt Segment 集成 =====================

    private class PromptFixture(
        val h: GroupEngineHarness,
        val assembler: DefaultGroupPromptAssembler,
        val reports: MutableList<PromptAssemblyReport>,
    )

    private suspend fun promptFixture(provider: GroupPersonaPromptContextProvider, v2: Boolean): PromptFixture {
        val h = GroupEngineHarness()
        h.seedGroup()
        h.seedUserMessage()
        h.seedAiReply()
        h.settings.promptEngineV2Enabled = v2
        val reports = mutableListOf<PromptAssemblyReport>()
        val asm = DefaultGroupPromptAssembler(
            store = h.store, extras = h.extras, contextSource = h.context,
            promptSource = h.promptSource, settings = h.settings, config = h.config, clock = h.clock,
            personaContextProvider = provider,
            onAssemblyReport = { reports.add(it) },
        )
        return PromptFixture(h, asm, reports)
    }

    private fun promptRequest(turnId: String = "group:group_test:1") = GroupPromptBuildRequest(
        groupId = GroupEngineHarness.GROUP_ID, groupName = "测试群", mode = "offline",
        isAuto = false, autoSpeak = false, requestText = "你们在吗？", originalUserText = "你们在吗？",
        userMessage = "你们在吗？", batchIds = setOf(1L), retryMessageId = null, sourceMessageId = 1L,
        userMessageAlreadyStored = true, turnElapsedMs = { 0L }, turnId = turnId,
    )

    private fun memberContext(member: GroupPersonaMember, req: GroupPersonaPromptRequest): PersonaContext {
        val id = member.operatorId
        return PersonaContext(
            characterId = id, sessionId = req.groupId, turnId = req.turnId, phase = "pre",
            surface = PersonaContextRequest.SURFACE_GROUP, mode = req.mode, nowMs = req.nowMs,
            definition = PersonaDefinitionContext(
                id, 1L,
                CharacterDefinitionProfile(
                    coreTraits = listOf(TraitSpec("trait_$id", 0.85, "特质_$id")),
                    canonConstraints = listOf("约束_$id"),
                ),
            ),
            definitionSource = PersonaContext.DEFINITION_STRUCTURED,
            runtimeGlobal = PersonaRuntimeSnapshot(
                emotions = listOf(EmotionEntry("emotion_$id", 0.4, req.nowMs)),
                energy = 0.8, socialBattery = 0.7, revision = 1L, protected = false,
            ),
            runtimeSession = PersonaSessionSnapshot(0.1, emptyList(), 1L, false),
            behavior = if (id == "amiya") PersonaBehaviorContext(
                phase = "pre",
                decisions = listOf(
                    PersonaBehaviorDecisionView(
                        decisionId = "d_$id", scope = "global", status = "applied", origin = "rule", inputRevision = 1L,
                        content = BehaviorDecisionContent("respond", "warm", "low", "restrained", "none", "open"),
                        ruleIds = listOf("r"), confidence = 0.8, failureReason = "",
                        appliedEventIds = listOf("e"), effective = true,
                    ),
                ),
            ) else PersonaBehaviorContext(phase = "pre"),
            impressions = listOf(PersonaImpressionItem(1, "用户", "印象", "印象_$id", "interaction", 0.8, "active", req.nowMs)),
        )
    }

    @Test
    fun groupLegacyPathNeverCallsPersonaProviderAndHasNoPersonaSegment() = runBlocking {
        var calls = 0
        val provider = GroupPersonaPromptContextProvider { req ->
            calls++
            GroupPersonaPromptResult(req.members.map { memberContext(it, req) })
        }
        val f = promptFixture(provider, v2 = false)
        val result = f.assembler.assemble(promptRequest())
        assertEquals(0, calls, "Legacy 群聊路径不得调用 PersonaContextProvider")
        assertNull(f.assembler.lastAssemblyReport)
        assertTrue(f.assembler.lastPersonaContexts.isEmpty())
        val system = result.apiMessages.first { it.role == "system" }.content
        assertFalse(system.contains("【群聊成员人格与当前状态"))
        assertFalse(system.contains("成员 amiya"))
        // 与未接线 Legacy 输出一致
        val plain = DefaultGroupPromptAssembler(
            store = f.h.store, extras = f.h.extras, contextSource = f.h.context,
            promptSource = f.h.promptSource, settings = f.h.settings, config = f.h.config, clock = f.h.clock,
        ).assemble(promptRequest()).apiMessages.first { it.role == "system" }.content
        assertEquals(plain, system)
    }

    @Test
    fun groupV2WithProviderInjectsIsolatedMemberSegmentAndOrderingIsStable() = runBlocking {
        var captured: GroupPersonaPromptRequest? = null
        val provider = GroupPersonaPromptContextProvider { req ->
            captured = req
            GroupPersonaPromptResult(req.members.map { memberContext(it, req) })
        }
        val f = promptFixture(provider, v2 = true)
        val result = f.assembler.assemble(promptRequest("turn_g_1"))
        val req = assertNotNull(captured)
        assertEquals("group_test", req.groupId)
        assertEquals("turn_g_1", req.turnId)
        assertEquals("pre", req.phase)
        assertEquals("offline", req.mode)
        assertEquals(false, req.isAuto)
        assertEquals(false, req.isTempGroup)
        assertEquals(listOf("amiya", "blaze"), req.members.map { it.operatorId }, "活跃成员按真实名册传入")
        assertEquals("你们在吗？", req.userText)

        val report = assertNotNull(f.assembler.lastAssemblyReport)
        assertEquals(
            listOf("app.foundation", "behavior.base", "scene.mode", "persona.identity", "group.member.context", "output.contract", "output.narration", "language.mode"),
            report.includedIds,
        )
        val system = result.apiMessages.first { it.role == "system" }.content
        assertTrue(system.contains("【群聊成员人格与当前状态"), system)
        val blockAmiya = system.substringAfter("成员 amiya：").substringBefore("成员 blaze：")
        val blockBlaze = system.substringAfter("成员 blaze：")
        assertTrue(blockAmiya.contains("trait_amiya") && blockAmiya.contains("约束_amiya"), blockAmiya)
        assertTrue(blockAmiya.contains("emotion_amiya 0.4"), blockAmiya)
        assertTrue(blockAmiya.contains("温和关切"), "amiya 的已持久化决策进入自己的成员块")
        assertTrue(blockAmiya.contains("印象_amiya") && !blockAmiya.contains("印象_blaze"), "成员印象严格隔离")
        assertTrue(blockBlaze.contains("trait_blaze") && blockBlaze.contains("约束_blaze"), blockBlaze)
        assertFalse(blockBlaze.contains("温和关切"), "blaze 无决策，不混入 amiya 的决策")
        assertFalse(blockBlaze.contains("印象_amiya"))
        assertFalse(blockAmiya.contains("trait_blaze"))
        assertEquals(listOf("amiya", "blaze"), f.assembler.lastPersonaContexts.map { it.characterId })
        // 重跑 system 稳定
        val again = f.assembler.assemble(promptRequest("turn_g_1")).apiMessages.first { it.role == "system" }.content
        assertEquals(system, again)
    }

    @Test
    fun groupProviderFailureFallsBackToBaseV2SystemWithoutMemberSegment() = runBlocking {
        val baselineFixture = promptFixture(GroupPersonaPromptContextProvider.NONE, v2 = true)
        val baseline = baselineFixture.assembler.assemble(promptRequest()).apiMessages.first { it.role == "system" }.content
        val failing = promptFixture(GroupPersonaPromptContextProvider { throw IllegalStateException("group builder failed /secret") }, v2 = true)
        val system = failing.assembler.assemble(promptRequest()).apiMessages.first { it.role == "system" }.content
        assertEquals(baseline, system, "群聊 Persona Provider 失败必须安全回退到基础 V2 system")
        val report = assertNotNull(failing.assembler.lastAssemblyReport)
        assertFalse(report.includedIds.contains("group.member.context"))
        val seg = report.segments.first { it.id == "group.member.context" }
        assertEquals("empty", seg.skipReason)
        assertFalse(system.contains("secret") || system.contains("builder failed"))
    }

    @Test
    fun groupAutoAndTempFlagsReachProvider() = runBlocking {
        val captured = mutableListOf<GroupPersonaPromptRequest>()
        val provider = GroupPersonaPromptContextProvider { req -> captured += req; GroupPersonaPromptResult(emptyList()) }
        val f = promptFixture(provider, v2 = true)
        f.assembler.assemble(promptRequest().copy(isAuto = true, turnId = "auto:group_test:plan_x"))
        assertEquals(true, captured.last().isAuto)
        assertEquals("auto:group_test:plan_x", captured.last().turnId)
        assertFalse(captured.last().isTempGroup)
    }

    // ===================== B. 成员级 pre/post 生命周期 =====================

    private class EngineFixture(
        val h: GroupEngineHarness,
        val engine: GroupChatEngine,
        val diagnostics: MutableList<String>,
        val records: MutableList<PersonaTurnEvent>,
        val persistedDuringHook: MutableList<String>,
    )

    private fun engineFixture(
        groupId: String = GroupEngineHarness.GROUP_ID,
        hooksOverride: PersonaBehaviorHooks? = null,
        replyText: String = GroupEngineHarness.taggedReply(),
        v2: Boolean = false,
        assemblerProvider: GroupPersonaPromptContextProvider? = null,
        wrapAssembler: ((GroupPromptAssembler) -> GroupPromptAssembler)? = null,
        wrapStore: ((ChatStore) -> ChatStore)? = null,
        clientOverride: StreamingClient? = null,
    ): EngineFixture = runBlocking {
        val h = GroupEngineHarness()
        h.seedGroup(groupId = groupId)
        if (v2) h.settings.promptEngineV2Enabled = true
        val baseAssembler: GroupPromptAssembler = if (assemblerProvider != null) {
            DefaultGroupPromptAssembler(
                store = h.store, extras = h.extras, contextSource = h.context,
                promptSource = h.promptSource, settings = h.settings, config = h.config, clock = h.clock,
                personaContextProvider = assemblerProvider,
            )
        } else h.assembler
        val effectiveAssembler = wrapAssembler?.invoke(baseAssembler) ?: baseAssembler
        val effectiveStore: ChatStore = wrapStore?.invoke(h.store) ?: h.store
        val diagnostics = mutableListOf<String>()
        val records = mutableListOf<PersonaTurnEvent>()
        val persistedDuringHook = mutableListOf<String>()
        val recording = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                val row = event.persistedMessageId.toLongOrNull()?.let { h.store.getMessageById(it) }
                persistedDuringHook += "pre:${event.characterId}:${if (row != null) "persisted" else event.persistedMessageId}"
                records += event
                return null
            }

            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                val row = event.persistedMessageId.toLongOrNull()?.let { h.store.getMessageById(it) }
                persistedDuringHook += "post:${event.characterId}:${if (row?.type == "ai_json") "persisted" else "missing"}"
                records += event
                return null
            }
        }
        val hooks = hooksOverride ?: recording
        val client = clientOverride ?: object : StreamingClient {
            override suspend fun complete(messages: List<com.rhodes.privatechat.shared.model.AiMessage>, stage: String): String = replyText
        }
        val engine = GroupChatEngine(
            scope = h.scope,
            store = effectiveStore,
            extras = h.extras,
            allocator = MessageIdAllocator(MessageMaxIdSource { h.store.blockingMaxId() }, h.settings),
            settings = h.settings,
            assembler = effectiveAssembler,
            aiClient = client,
            contextSource = h.context,
            promptSource = h.promptSource,
            clock = h.clock,
            timeSource = h.timeSource,
            config = h.config,
            semantics = h.semantics,
            events = { e -> h.events += e },
            visionConfigured = { true },
            visionAnalyze = { """{"visibleSummary":"桌上有一只猫","sceneQuality":"clear"}""" },
            imageForModelResolver = { it },
            chatConfigError = { null },
            personaHooks = hooks,
            onPersonaDiagnostic = { diagnostics += it },
        )
        EngineFixture(h, engine, diagnostics, records, persistedDuringHook)
    }

    private suspend fun sendGroup(
        f: EngineFixture,
        text: String = "你们在吗？",
        mode: String = "online",
        isAuto: Boolean = false,
        autoPlanToken: String? = null,
        replyTurnIdOverride: String? = null,
        groupId: String = GroupEngineHarness.GROUP_ID,
    ): Boolean {
        val done = CompletableDeferred<Boolean>()
        val job = f.engine.sendGroupMessage(
            groupId = groupId, groupName = "测试群", text = text, mode = mode,
            isAuto = isAuto, autoGeneration = null,
            autoPlanToken = autoPlanToken, autoPlanRevision = null,
            replyTurnIdOverride = replyTurnIdOverride,
            onResponseComplete = { done.complete(it) },
        )
        if (job == null) return false
        withTimeoutOrNull(20_000L) { job.join() }
        return withTimeoutOrNull(20_000L) { done.await() } == true
    }

    @Test
    fun manualGroupTurnRunsPerMemberPreAfterUserMessageAndPostAfterReplyForSpeakers() = runBlocking {
        val f = engineFixture()
        val ok = sendGroup(f)
        assertTrue(ok, "群聊应成功产出并落库回复")
        val pre = f.records.filter { it.phase == "pre" }
        val post = f.records.filter { it.phase == "post" }
        assertEquals(listOf("amiya", "blaze"), pre.map { it.characterId })
        assertEquals(setOf("amiya", "blaze"), post.map { it.characterId }.toSet())
        assertTrue(f.records.indexOfFirst { it.phase == "post" } > f.records.indexOfLast { it.phase == "pre" }, "post 必须在 pre 之后")
        // 同一群 turn / 同一 session；角色独立 characterId
        assertEquals(1, pre.map { it.turnId }.distinct().size)
        assertTrue(pre.first().turnId.startsWith("group:group_test:"), "真实群 turnId：${pre.first().turnId}")
        assertTrue(f.records.all { it.turnId == pre.first().turnId })
        assertTrue(f.records.all { it.sessionId == "group_test" && it.surface == "group" && !it.isAuto })
        // 持久化时序证据：pre 时用户消息已落库；post 时 AI 回复（ai_json）已落库
        assertTrue(f.persistedDuringHook.filter { it.startsWith("pre:") }.all { it.endsWith(":persisted") }, "${f.persistedDuringHook}")
        assertTrue(f.persistedDuringHook.filter { it.startsWith("post:") }.all { it.endsWith(":persisted") }, "${f.persistedDuringHook}")
        val userMsg = f.h.store.getMessagesSync("group_test").single { it.isMe }
        assertTrue(pre.all { it.persistedMessageId == userMsg.id.toString() }, "pre 的 persistedMessageId 必须是真实用户群消息 ID")
        val replyMsg = f.h.store.getMessagesSync("group_test").single { it.type == "ai_json" }
        assertTrue(post.all { it.persistedMessageId == replyMsg.id.toString() }, "post 的 persistedMessageId 必须是真实 AI 回复消息 ID")
        assertTrue(pre.all { it.userText == "你们在吗？" })
        assertTrue(post.any { it.assistantText.contains("我在听") })
    }

    @Test
    fun postRunsOnlyForMembersWhoActuallySpoke() = runBlocking {
        val onlyAmiya = GroupEngineHarness.taggedReply().substringBefore("【发言人: blaze】").trim()
        val f = engineFixture(replyText = onlyAmiya)
        val ok = sendGroup(f)
        assertTrue(ok)
        val pre = f.records.filter { it.phase == "pre" }
        val post = f.records.filter { it.phase == "post" }
        assertEquals(setOf("amiya", "blaze"), pre.map { it.characterId }.toSet(), "pre 覆盖活跃成员")
        assertEquals(listOf("amiya"), post.map { it.characterId }, "post 只针对实际发言成员")
    }

    @Test
    fun tempGroupRunsSessionOnlyHooksWithTemporarySurfaceButStillReplies() = runBlocking {
        val f = engineFixture(groupId = "tmpgroup_1")
        val ok = sendGroup(f, groupId = "tmpgroup_1")
        assertTrue(ok)
        val pre = f.records.filter { it.phase == "pre" }
        val post = f.records.filter { it.phase == "post" }
        assertEquals(listOf("amiya", "blaze"), pre.map { it.characterId }, "M2-F-03：临时群执行 session-only pre：${f.records}")
        assertEquals(setOf("amiya", "blaze"), post.map { it.characterId }.toSet(), "M2-F-03：临时群执行 session-only post")
        assertTrue(f.records.all { it.surface == "temporary_group" }, "临时群事件必须标记 temporary_group：${f.records.map { it.surface }}")
        assertTrue(f.diagnostics.none { it.contains("temp_group_session_only_deferred") }, "${f.diagnostics}")
        assertTrue(f.h.store.getMessagesSync("tmpgroup_1").any { it.type == "ai_json" })
    }

    @Test
    fun autoGroupTurnUsesRealPersistedTriggerTokenNotFabricatedUserMessage() = runBlocking {
        val f = engineFixture()
        f.h.settings.autoAiEnabled = true
        f.h.settings.putGroupAuto("group_test", true)
        val ok = sendGroup(
            f, text = "", mode = "online", isAuto = true,
            autoPlanToken = "plan_abc", replyTurnIdOverride = "auto:group_test:plan_abc",
        )
        assertTrue(ok, "自动群聊轮次应完成")
        val pre = f.records.filter { it.phase == "pre" }
        val post = f.records.filter { it.phase == "post" }
        assertEquals(setOf("amiya", "blaze"), pre.map { it.characterId }.toSet())
        assertTrue(pre.all { it.isAuto && it.turnId == "auto:group_test:plan_abc" }, "${pre.map { it.turnId }}")
        assertTrue(pre.all { it.persistedMessageId == "auto_trigger:plan_abc" }, "auto 使用持久化计划 token 触发标识：${pre.map { it.persistedMessageId }}")
        assertTrue(post.all { it.persistedMessageId.toLongOrNull() != null && it.isAuto }, "post 使用真实 AI 回复消息 ID")
        // 不虚构用户消息：没有 isMe 消息
        assertTrue(f.h.store.getMessagesSync("group_test").none { it.isMe }, "自动轮不得写入虚假用户消息")
    }

    @Test
    fun memberResolutionFailureSkipsBehaviorLifecycleAndDoesNotFakeReply() = runBlocking {
        val f = engineFixture()
        f.h.extras.operators = emptyList()
        f.h.context.operators = emptyList()
        val ok = sendGroup(f)
        assertFalse(ok, "成员名册无法解析时不得伪造回复")
        assertTrue(f.records.isEmpty(), "成员解析失败发生在 pre 之前，不得执行任何成员决策")
        assertTrue(f.h.store.getMessagesSync("group_test").none { it.type == "ai_json" })
    }

    @Test
    fun groupHookFailuresDoNotBreakReply() = runBlocking {
        val throwing = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? = throw RuntimeException("pre failed /secret")
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? = throw RuntimeException("post failed /secret")
        }
        val f = engineFixture(hooksOverride = throwing)
        val ok = sendGroup(f)
        assertTrue(ok, "hooks 失败不得影响群聊回复")
        assertTrue(f.h.store.getMessagesSync("group_test").any { it.type == "ai_json" })
        assertTrue(f.diagnostics.any { it.startsWith("group_persona_pre_failed:RuntimeException") }, "${f.diagnostics}")
        assertTrue(f.diagnostics.any { it.startsWith("group_persona_post_failed:RuntimeException") }, "${f.diagnostics}")
        assertTrue(f.diagnostics.none { it.contains("/secret") || it.contains("failed") && !it.contains("persona_") })
    }

    // ===================== C. M2-E-Review-02：群聊 pre 时序与成员解析对照 =====================

    private class TraceStore(private val delegate: ChatStore, private val trace: MutableList<String>) : ChatStore by delegate {
        override suspend fun sendMessageAndCreateReplyTurn(sessionId: String, message: com.rhodes.privatechat.shared.model.ChatMessage, turn: com.rhodes.privatechat.shared.model.ReplyTurn) {
            delegate.sendMessageAndCreateReplyTurn(sessionId, message, turn)
            trace += "message_persisted"
        }

        override suspend fun claimTurn(id: String, token: String, now: Long, leaseUntil: Long): com.rhodes.privatechat.shared.model.ReplyTurn? {
            val r = delegate.claimTurn(id, token, now, leaseUntil)
            if (r != null) trace += "claim_succeeded"
            return r
        }

        override suspend fun sendReplyAndCompleteTurn(sessionId: String, message: com.rhodes.privatechat.shared.model.ChatMessage, turnId: String, leaseToken: String, now: Long): Boolean {
            val ok = delegate.sendReplyAndCompleteTurn(sessionId, message, turnId, leaseToken, now)
            if (ok) trace += "reply_persisted"
            return ok
        }
    }

    private class TracingAssembler(
        private val delegate: GroupPromptAssembler,
        private val trace: MutableList<String>,
    ) : GroupPromptAssembler {
        override suspend fun resolveTurnPlan(request: GroupPromptBuildRequest): GroupTurnPlan? {
            val plan = delegate.resolveTurnPlan(request)
            trace += "members_resolved:" + plan?.activeMembers?.joinToString(",") { it.id }
            return plan
        }

        override suspend fun assemble(request: GroupPromptBuildRequest, plan: GroupTurnPlan): GroupPromptBuildResult {
            val result = delegate.assemble(request, plan)
            trace += "prompt_assembled"
            return result
        }

        override suspend fun assemble(request: GroupPromptBuildRequest): GroupPromptBuildResult {
            trace += "prompt_assembled_legacy_entry"
            return delegate.assemble(request)
        }

        override fun lastTempGroupPrivateContext(): String = delegate.lastTempGroupPrivateContext()
    }

    @Test
    fun review02TraceOrderProvesResolveThenPreThenPersonaReadThenAssembleThenModelThenPost() = runBlocking {
        val trace = mutableListOf<String>()
        val hooks = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                trace += "pre_${event.characterId}"
                return null
            }

            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                trace += "post_${event.characterId}"
                return null
            }
        }
        val provider = GroupPersonaPromptContextProvider { req ->
            trace += "persona_context_read:${req.members.joinToString(",") { it.operatorId }}"
            GroupPersonaPromptResult(emptyList())
        }
        val client = object : StreamingClient {
            override suspend fun complete(messages: List<com.rhodes.privatechat.shared.model.AiMessage>, stage: String): String {
                trace += "model_request"
                return GroupEngineHarness.taggedReply()
            }
        }
        val f = engineFixture(
            hooksOverride = hooks, v2 = true, assemblerProvider = provider,
            wrapAssembler = { a -> TracingAssembler(a, trace) },
            wrapStore = { st -> TraceStore(st, trace) },
            clientOverride = client,
        )
        val ok = sendGroup(f)
        assertTrue(ok, "群聊应完成；trace=$trace")
        val idx = { key: String -> trace.indexOfFirst { it.startsWith(key) } }
        val membersResolved = idx("members_resolved")
        val preA = idx("pre_amiya")
        val preB = idx("pre_blaze")
        val personaRead = idx("persona_context_read")
        val promptAssembled = idx("prompt_assembled")
        val modelRequest = idx("model_request")
        val replyPersisted = idx("reply_persisted")
        val postA = idx("post_amiya")
        assertTrue(trace.contains("prompt_assembled_legacy_entry").not(), "真实主路径不得走旧 assemble(request) 入口")
        assertTrue(listOf(membersResolved, preA, preB, personaRead, promptAssembled, modelRequest, replyPersisted, postA).all { it >= 0 }, "trace=$trace")
        assertTrue(trace[membersResolved] == "members_resolved:amiya,blaze", "成员选择先于 pre：$trace")
        assertTrue(membersResolved < preA && membersResolved < preB, "members_resolved 必须在所有 pre 之前：$trace")
        assertTrue(preA < personaRead && preB < personaRead, "所有成员 pre 必须早于 PersonaContextProvider 读取：$trace")
        assertTrue(personaRead < promptAssembled, "PersonaContext 读取发生在最终组装内/之前：$trace")
        assertTrue(promptAssembled < modelRequest, "最终 Prompt 组装必须早于模型请求：$trace")
        assertTrue(modelRequest < replyPersisted, "模型请求早于回复落库：$trace")
        assertTrue(replyPersisted < postA && replyPersisted < idx("post_blaze"), "post 必须在回复落库成功之后：$trace")
        assertTrue(idx("message_persisted") < idx("claim_succeeded"), "用户消息先落库再 claim：$trace")
        assertTrue(idx("claim_succeeded") < membersResolved, "claim 成功后 Resolve 成员：$trace")
    }

    @Test
    fun review02ClaimDeniedOnAlreadySucceededTurnSkipsPrePromptModelAndKeepsStateIntact() = runBlocking {
        var preCalls = 0
        var postCalls = 0
        val f = engineFixture(hooksOverride = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { preCalls++; return null }
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { postCalls++; return null }
        })
        assertTrue(sendGroup(f, text = "第一轮"))
        val userMsg = f.h.store.getMessagesSync("group_test").single { it.isMe }
        val aiMsg = f.h.store.getMessagesSync("group_test").single { it.type == "ai_json" }
        val turn = assertNotNull(f.h.store.getTurnBySource("group_test", userMsg.id))
        val preBefore = preCalls
        val postBefore = postCalls
        val traceStore = TraceStore(f.h.store, mutableListOf()) // not wired; use send directly via engine with same turn override
        val done = CompletableDeferred<Boolean>()
        val job = f.engine.sendGroupMessage(
            groupId = "group_test", groupName = "测试群", text = "第一轮", mode = "online",
            userMessageAlreadyStored = true, sourceMessageId = userMsg.id,
            replyTurnIdOverride = turn.id, onResponseComplete = { done.complete(it) },
        )
        if (job != null) withTimeoutOrNull(10_000L) { job.join() }
        val completed = withTimeoutOrNull(5_000L) { done.await() }
        assertTrue(completed == false, "已成功 turn 的重复请求必须被 ClaimDenied 拒绝：$completed")
        assertTrue(f.h.events.any { it is GroupEngineEvent.ClaimDenied }, "必须发出 ClaimDenied 事件")
        assertEquals(preBefore, preCalls, "ClaimDenied 不得重复执行 pre")
        assertEquals(postBefore, postCalls, "ClaimDenied 不得重复执行 post")
        assertEquals(1, f.h.store.getMessagesSync("group_test").count { it.type == "ai_json" }, "不得重复落库回复")
        assertEquals(aiMsg.id, f.h.store.getMessagesSync("group_test").single { it.type == "ai_json" }.id)
    }

    // 原始成员选择算法（调整前 GroupPromptAssembler.assemble 内的逐行逻辑；仅作测试对照 oracle，不进入生产）。
    private fun legacyOracleActiveMembers(session: com.rhodes.privatechat.shared.model.ChatSession, allOps: List<com.rhodes.privatechat.shared.model.Operator>): List<com.rhodes.privatechat.shared.model.Operator> {
        val memberIds = session.members.split(",").map { it.trim() }.filter { it.isNotBlank() }
        val opsById = allOps.associateBy { it.id }
        val opsByName = allOps.associateBy { it.name }
        val members = memberIds.mapNotNull { id -> opsById[id] ?: opsByName[id] }
        val mutedIds = session.mutedMembers.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
        return members.filter { it.id !in mutedIds && it.name !in mutedIds }
    }

    @Test
    fun review02ResolvedMembersMatchLegacySelectionAcrossCasesAndOrderIsStable() = runBlocking {
        // 多成员（覆盖成员上限概念：6 成员全部保留、顺序稳定）
        val sixOps = (1..6).map { com.rhodes.privatechat.shared.model.Operator(id = "op$it", name = "角色$it") }
        val cases = listOf(
            Triple("group_test", listOf("amiya", "blaze"), ""),
            Triple("group_order", listOf("blaze", "amiya"), ""),
            Triple("group_mute_id", listOf("amiya", "blaze"), "amiya"),
            Triple("group_mute_name", listOf("amiya", "blaze"), "煌"),
            Triple("group_missing_one", listOf("amiya", "ghost", "blaze"), ""),
            Triple("group_six", sixOps.map { it.id }, ""),
            Triple("tmpgroup_1", listOf("amiya", "blaze"), ""),
        )
        // Keep both entry points in the same minute even when the test crosses a clock boundary.
        val comparisonClock = object : kotlinx.datetime.Clock {
            override fun now() = kotlinx.datetime.Instant.fromEpochMilliseconds(1700000000000L)
        }
        for ((gid, ids, muted) in cases) {
            val h = GroupEngineHarness(promptClock = comparisonClock)
            val ops = if (gid == "group_six") sixOps else GroupEngineHarness.defaultOperators()
            h.seedGroup(groupId = gid, members = ops, memberIds = ids, mutedMembers = muted)
            val assembler = DefaultGroupPromptAssembler(
                store = h.store, extras = h.extras, contextSource = h.context,
                promptSource = h.promptSource, settings = h.settings, config = h.config, clock = h.clock,
            )
            val request = promptRequest().copy(groupId = gid, turnId = "turn_$gid")
            val plan = assertNotNull(assembler.resolveTurnPlan(request), "resolveTurnPlan 必须返回计划：$gid")
            val session = assertNotNull(h.store.getSession(gid))
            val oracle = legacyOracleActiveMembers(session, ops)
            assertEquals(oracle, plan.activeMembers, "resolve 结果必须与原始算法一致：$gid")
            assertEquals(oracle.map { it.id }, plan.activeMembers.map { it.id })
            // 旧入口 assemble(request) 与真实主路径 assemble(request, plan) 的成员一致
            val oldResult = assembler.assemble(request)
            assertEquals(oldResult.activeMembers, plan.activeMembers, "旧入口与 Resolve 计划成员一致：$gid")
            val newResult = assembler.assemble(request, plan)
            assertEquals(newResult.activeMembers, oldResult.activeMembers, "Final Assembly 不得重新选择成员：$gid")
            assertEquals(gid, plan.groupId)
            assertEquals(gid, plan.sessionId)
            assertEquals("turn_$gid", plan.turnId)
            // Prompt 逐字节一致（旧入口兼容）
            assertEquals(oldResult.apiMessages, newResult.apiMessages, "旧/新入口 Prompt 必须逐字节一致：$gid")
        }
    }

    @Test
    fun review02ResolveKeepsPermissionGuardsAndMemoryRosterFallback() = runBlocking {
        // 全部成员无法解析 → GroupMembersUnresolvedException（resolve 与旧入口均抛，且发生在任何 pre/assembler 前）
        val h1 = GroupEngineHarness()
        h1.seedGroup(groupId = "group_unresolved", memberIds = listOf("ghost1", "ghost2"))
        // seedGroup 默认 operators=[amiya,blaze]；清掉名册使 ghost 无法解析
        h1.extras.operators = emptyList(); h1.context.operators = emptyList()
        val a1 = DefaultGroupPromptAssembler(
            store = h1.store, extras = h1.extras, contextSource = h1.context,
            promptSource = h1.promptSource, settings = h1.settings, config = h1.config, clock = h1.clock,
        )
        val req1 = promptRequest().copy(groupId = "group_unresolved", turnId = "t1")
        assertFailsWith<GroupMembersUnresolvedException> { a1.resolveTurnPlan(req1) }
        assertFailsWith<GroupMembersUnresolvedException> { a1.assemble(req1) }

        // 全员禁言 → GroupAllMutedException（resolve 阶段即抛出）
        val h2 = GroupEngineHarness()
        h2.seedGroup(groupId = "group_muted", mutedMembers = "amiya,煌")
        val a2 = DefaultGroupPromptAssembler(
            store = h2.store, extras = h2.extras, contextSource = h2.context,
            promptSource = h2.promptSource, settings = h2.settings, config = h2.config, clock = h2.clock,
        )
        val req2 = promptRequest().copy(groupId = "group_muted", turnId = "t2")
        assertFailsWith<GroupAllMutedException> { a2.resolveTurnPlan(req2) }
        assertFailsWith<GroupAllMutedException> { a2.assemble(req2) }

        // 内存名册可用（extras 为空）时仍走 inMemoryOperators；DB 名册可用（内存为空）时回退 extras
        val h3 = GroupEngineHarness()
        h3.seedGroup(groupId = "group_mem_roster")
        h3.extras.operators = emptyList()
        val a3 = DefaultGroupPromptAssembler(
            store = h3.store, extras = h3.extras, contextSource = h3.context,
            promptSource = h3.promptSource, settings = h3.settings, config = h3.config, clock = h3.clock,
        )
        val plan3 = assertNotNull(a3.resolveTurnPlan(promptRequest().copy(groupId = "group_mem_roster")))
        assertEquals(listOf("amiya", "blaze"), plan3.activeMembers.map { it.id })

        val h4 = GroupEngineHarness()
        h4.seedGroup(groupId = "group_db_roster")
        h4.context.operators = emptyList()
        h4.context.inMemoryRoster = emptyList()
        val a4 = DefaultGroupPromptAssembler(
            store = h4.store, extras = h4.extras, contextSource = h4.context,
            promptSource = h4.promptSource, settings = h4.settings, config = h4.config, clock = h4.clock,
        )
        val plan4 = assertNotNull(a4.resolveTurnPlan(promptRequest().copy(groupId = "group_db_roster")))
        assertEquals(listOf("amiya", "blaze"), plan4.activeMembers.map { it.id })
    }

    @Test
    fun review02LegacyEnginePathRunsPreBeforeAssemblyWithoutPersonaProviderOrNewSegment() = runBlocking {
        var providerCalls = 0
        val provider = GroupPersonaPromptContextProvider { providerCalls++; GroupPersonaPromptResult(emptyList()) }
        val trace = mutableListOf<String>()
        val hooks = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { trace += "pre_${event.characterId}"; return null }
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { trace += "post_${event.characterId}"; return null }
        }
        val client = object : StreamingClient {
            override suspend fun complete(messages: List<com.rhodes.privatechat.shared.model.AiMessage>, stage: String): String {
                trace += "model_request"
                return GroupEngineHarness.taggedReply()
            }
        }
        val f = engineFixture(
            hooksOverride = hooks, v2 = false, assemblerProvider = provider,
            wrapAssembler = { a -> TracingAssembler(a, trace) }, clientOverride = client,
        )
        val ok = sendGroup(f)
        assertTrue(ok)
        assertEquals(0, providerCalls, "Legacy 路径不得调用 Persona Prompt Provider")
        assertTrue(trace.indexOf("pre_amiya") < trace.indexOf("prompt_assembled"), "Legacy 同样 pre 在最终组装之前：$trace")
        assertTrue(trace.indexOf("prompt_assembled") < trace.indexOf("model_request"))
        val fake = f
        assertEquals(false, fake.h.settings.promptEngineV2Enabled, "V2 默认关闭")
        assertTrue(fake.h.store.getMessagesSync("group_test").any { it.type == "ai_json" })
    }

    @Test
    fun v2GroupAssemblyReportCarriesCorrelationAndMemberBudgetReportWithoutSecondTruncation() = runBlocking {
        val provider = GroupPersonaPromptContextProvider { req ->
            GroupPersonaPromptResult(
                req.members.map { m ->
                    val base = memberContext(m, req)
                    base.copy(
                        definition = PersonaDefinitionContext(
                            m.operatorId, 1L,
                            CharacterDefinitionProfile(
                                coreTraits = (0 until 4).map { i ->
                                    TraitSpec("t_${m.operatorId}_$i", 0.8, "设定内容_${m.operatorId}_$i" + "详细".repeat(120))
                                },
                                canonConstraints = listOf("约束_${m.operatorId}_" + "很长".repeat(150)),
                            ),
                        ),
                        definitionSource = PersonaContext.DEFINITION_STRUCTURED,
                    )
                },
                diagnostics = emptyList(),
            )
        }
        val f = promptFixture(provider, v2 = true)
        val result = f.assembler.assemble(promptRequest())
        assertTrue(result.apiMessages.isNotEmpty())
        val report = assertNotNull(f.assembler.lastAssemblyReport)
        val c = assertNotNull(report.correlation)
        assertEquals("group", c.surface)
        assertEquals("group_test", c.sessionId)
        assertEquals("group:group_test:1", c.turnId)
        assertEquals("offline", c.mode)
        assertEquals("offline", c.templateMode)
        val mr = assertNotNull(report.memberReport, "群聊 V2 接线必须附带成员预算报告")
        assertEquals(2, mr.memberCount)
        assertTrue(mr.rawChars > 1100, "构造数据应超 1100：${mr.rawChars}")
        assertTrue(mr.finalChars <= 1100)
        assertEquals(mr.finalChars, mr.rawChars - mr.trimmedChars)
        assertTrue(mr.members.all { it.characterId in setOf("amiya", "blaze") && it.finalChars > 0 })
        val seg = report.segments.first { it.id == PersonaContextPromptSegments.GROUP_SPECS.first().id }
        assertTrue(seg.included)
        assertEquals(1100, seg.maxChars)
        assertTrue(seg.chars <= 1100)
        assertEquals(0, seg.trimmedChars, "成员预算后不得再被 PromptAssembler 二次截断")
        // 报告不含成员正文/姓名/设定内容
        val reportText = report.toString()
        assertTrue(!reportText.contains("设定内容_") && !reportText.contains("约束_") && !reportText.contains("阿米娅"))
        Unit
    }

    @Test
    fun oldOnlyAssemblerStillWorksViaLegacyEntryAndTwoPhaseEntryFailsFastWithoutRecursion() = runBlocking {
        var oldOnlyRef: GroupPromptAssembler? = null
        val f = engineFixture(wrapAssembler = { base ->
            val old = object : GroupPromptAssembler {
                override suspend fun assemble(request: GroupPromptBuildRequest): GroupPromptBuildResult = base.assemble(request)
                override fun lastTempGroupPrivateContext(): String = base.lastTempGroupPrivateContext()
            }
            oldOnlyRef = old
            old
        })
        val ok = sendGroup(f)
        assertTrue(ok, "仅实现旧入口的自定义 Assembler 仍应可正常完成群聊")
        assertTrue(f.diagnostics.contains("group_persona_pre_skipped:no_turn_plan"), "旧实现无 plan 必须记录安全诊断：${f.diagnostics}")
        assertTrue(f.records.none { it.phase == "pre" }, "无 plan 时不得执行 pre")
        assertTrue(f.records.any { it.phase == "post" }, "回复成功后的 post 仍应执行")
        assertTrue(f.h.store.getMessagesSync("group_test").any { it.type == "ai_json" })
        val old = assertNotNull(oldOnlyRef)
        val req = promptRequest()
        assertNull(old.resolveTurnPlan(req), "旧实现默认 resolveTurnPlan 返回 null")
        val basePlan = assertNotNull(f.h.assembler.resolveTurnPlan(req))
        assertFailsWith<GroupPromptAssemblerContractException> {
            old.assemble(req, basePlan)
        }
        // 默认实现旧入口与新两阶段入口结果完全一致（内部不可覆写委托，不递归）
        val baseOld = f.h.assembler.assemble(req)
        val baseTwo = f.h.assembler.assemble(req, assertNotNull(f.h.assembler.resolveTurnPlan(req)))
        assertEquals(baseOld.apiMessages, baseTwo.apiMessages)
        // 坏实现（旧入口反向调用两阶段入口）不会引发栈溢出（由接口默认抛异常 fail-fast）
        val bad = object : GroupPromptAssembler {
            override suspend fun assemble(request: GroupPromptBuildRequest): GroupPromptBuildResult =
                assemble(request, GroupTurnPlan("g", "g", "t", "online", false, false,
                    com.rhodes.privatechat.shared.model.ChatSession("g", "op", "name"), emptyList(), emptyList()))
        }
        assertFailsWith<GroupPromptAssemblerContractException> { bad.assemble(req) }
        Unit
    }

}
