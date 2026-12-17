@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.chat.ChatStore
import com.rhodes.privatechat.shared.domain.chat.StreamingClient
import com.rhodes.privatechat.shared.domain.chat.group.DefaultGroupPromptAssembler
import com.rhodes.privatechat.shared.domain.chat.group.GroupAllMutedException
import com.rhodes.privatechat.shared.domain.chat.group.GroupEngineEvent
import com.rhodes.privatechat.shared.domain.chat.group.GroupMembersUnresolvedException
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptAssembler
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildRequest
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildResult
import com.rhodes.privatechat.shared.domain.chat.group.GroupTurnPlan
import com.rhodes.privatechat.shared.domain.chat.group.GroupChatEngine
import com.rhodes.privatechat.shared.domain.chat.group.GroupEngineHarness
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.data.MessageMaxIdSource
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRepository
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorSignal
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionScope
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionStatus
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalSources
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome
import com.rhodes.privatechat.shared.domain.persona.state.StateScope
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ReplyTurn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M2-E · 群聊真实 Persona Runtime 集成（真实 SQLite + 群聊引擎 + 成员级 Coordinator）。
 * 验证：每成员独立 characterId / 独立状态 / 独立决策；同 turnId 不交叉；幂等；多轮独立更新。
 */
class GroupPersonaRuntimeSqlTest {

    private val t0 = 1_765_929_600_000L
    private lateinit var dir: TempSqliteDir
    private lateinit var driver: app.cash.sqldelight.driver.native.NativeSqliteDriver
    private lateinit var db: RhodesDatabase
    private lateinit var stateRepo: CharacterStateRepository
    private lateinit var decisionRepo: BehaviorDecisionRepository
    private lateinit var coordinator: BehaviorDecisionCoordinator
    private lateinit var builder: PersonaContextBuilder

    @BeforeTest
    fun setUp() {
        dir = TempSqliteDir("m2e-group")
        driver = createFileDriver(dir)
        db = RhodesDatabase(driver)
        stateRepo = CharacterStateRepository(db)
        decisionRepo = BehaviorDecisionRepository(db)
        coordinator = BehaviorDecisionCoordinator(db, stateRepo, decisionRepo)
        builder = PersonaContextBuilder(
            definitionResolver = com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver(db),
            stateRepository = stateRepo,
            decisionRepository = decisionRepo,
            relationshipSource = DbPersonaRelationshipSource(db),
        )
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('amiya','阿米娅','PRIVATE_AMIYA','GROUP_AMIYA','搭档', 20)")
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('blaze','煌','PRIVATE_BLAZE','GROUP_BLAZE','同事', 5)")
    }

    @AfterTest
    fun tearDown() {
        runCatching { driver.close() }
        dir.close()
    }

    private class Env(
        val h: GroupEngineHarness,
        val engine: GroupChatEngine,
        val diagnostics: MutableList<String>,
        val hooks: DefaultPersonaBehaviorHooks,
    )

    private fun env(signalProvider: PersonaSignalProvider): Env = runBlocking {
        val h = GroupEngineHarness()
        h.seedGroup()
        val diagnostics = mutableListOf<String>()
        val hooks = DefaultPersonaBehaviorHooks(coordinator, signalProvider, onDiagnostic = { diagnostics += it })
        val client = object : StreamingClient {
            override suspend fun complete(messages: List<AiMessage>, stage: String): String = GroupEngineHarness.taggedReply()
        }
        val engine = GroupChatEngine(
            scope = h.scope, store = h.store, extras = h.extras,
            allocator = MessageIdAllocator(MessageMaxIdSource { h.store.blockingMaxId() }, h.settings),
            settings = h.settings, assembler = h.assembler, aiClient = client,
            contextSource = h.context, promptSource = h.promptSource, clock = h.clock,
            timeSource = h.timeSource, config = h.config, semantics = h.semantics,
            events = { e -> h.events += e }, visionConfigured = { true },
            visionAnalyze = { """{"visibleSummary":"桌上有一只猫","sceneQuality":"clear"}""" },
            imageForModelResolver = { it }, chatConfigError = { null },
            personaHooks = hooks, onPersonaDiagnostic = { diagnostics += it },
        )
        Env(h, engine, diagnostics, hooks)
    }

    private suspend fun send(env: Env, text: String): Boolean {
        val done = CompletableDeferred<Boolean>()
        val job = env.engine.sendGroupMessage(
            groupId = "group_test", groupName = "测试群", text = text, mode = "online",
            onResponseComplete = { done.complete(it) },
        ) ?: return false
        withTimeoutOrNull(20_000L) { job.join() }
        return withTimeoutOrNull(20_000L) { done.await() } == true
    }

    private val playful = PersonaSignalProvider {
        listOf(BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM))
    }

    @Test
    fun groupMembersGetIndependentStateAndDecisionsUnderSameTurnId() = runBlocking {
        val e = env(playful)
        assertTrue(send(e, "你们好呀"), "群聊回合应成功")
        val turnId = assertNotNull(e.h.store.getMessagesSync("group_test").firstOrNull { it.isMe }).let { msg ->
            assertNotNull(e.h.store.getTurnBySource("group_test", msg.id)).id
        }
        assertTrue(turnId.startsWith("group:group_test:"), turnId)

        // 两个成员各自独立的 pre/post 决策（同一群 turnId；不同 characterId；sessionId = 群 ID）
        for (member in listOf("amiya", "blaze")) {
            val rows = decisionRepo.listByTurn(member, "group_test", turnId)
            assertEquals(2, rows.size, "$member 应有 pre + post 两条决策：${rows.map { it.phase + ":" + it.status }}")
            val pre = rows.single { it.phase == DecisionPhase.PRE }
            val post = rows.single { it.phase == DecisionPhase.POST }
            assertEquals(DecisionStatus.APPLIED, pre.status)
            assertEquals(DecisionScope.GLOBAL, pre.scope)
            assertEquals("playful_defensive", pre.content.interactionStyle)
            assertEquals(1, pre.appliedEventIds.size)
            assertEquals(DecisionStatus.APPLIED, post.status)
            assertTrue(post.appliedEventIds.isEmpty(), "post 无状态请求")
            // 真实状态/事件/决策一致 + Replay
            val st = stateRepo.getStateRow(member)!!
            assertEquals(2L, st.revision)
            assertEquals("joy", st.emotion.single().type)
            assertEquals(0.10, st.emotion.single().intensity, 1e-9)
            val events = stateRepo.getEvents(member, StateScope.GLOBAL)
            assertEquals(listOf("init", "emotion_change"), events.map { it.kind })
            assertEquals(pre.decisionId, events.last().decisionId)
            assertEquals(listOf(events.last().eventId), pre.appliedEventIds)
            assertTrue(stateRepo.verifyGlobalConsistency(member, t0) is ReplayOutcome.Ok)
        }
        // 决策互不交叉：4 条决策 decisionId 唯一；每条只属于一个成员
        val amiyaRows = decisionRepo.listByTurn("amiya", "group_test", turnId)
        val blazeRows = decisionRepo.listByTurn("blaze", "group_test", turnId)
        assertTrue(amiyaRows.map { it.decisionId }.intersect(blazeRows.map { it.decisionId }.toSet()).isEmpty())
        assertTrue((amiyaRows + blazeRows).all { it.sessionId == "group_test" })
        assertEquals(4L, decisionRepo.countForCharacter("amiya") + decisionRepo.countForCharacter("blaze"))
        // 没有写入虚构的 session 状态（无 session 请求时 session 行不存在）
        assertEquals(null, stateRepo.getSessionStateRow("amiya", "group_test"))
        // 成员状态完全独立：只改 amiya 不会影响 blaze
        assertTrue(e.diagnostics.any { it.startsWith("group_persona_pre_completed") }, "${e.diagnostics}")
        assertTrue(e.diagnostics.any { it.startsWith("group_persona_post_completed") }, "${e.diagnostics}")
    }

    @Test
    fun sameMemberRepeatedHookCallForSameTurnIsIdempotent() = runBlocking {
        val e = env(playful)
        assertTrue(send(e, "你们好呀"))
        val userMsg = e.h.store.getMessagesSync("group_test").first { it.isMe }
        val turnId = assertNotNull(e.h.store.getTurnBySource("group_test", userMsg.id)).id
        val stateBefore = stateRepo.getStateRow("amiya")!!
        val eventsBefore = stateRepo.getEvents("amiya", StateScope.GLOBAL).size
        val rowsBefore = decisionRepo.countForCharacter("amiya")
        val event = PersonaTurnEvent(
            characterId = "amiya", sessionId = "group_test", turnId = turnId, phase = DecisionPhase.PRE,
            nowMs = t0 + 1, persistedMessageId = userMsg.id.toString(), userText = "你们好呀", surface = "group", mode = "online",
        )
        val again = assertNotNull(e.hooks.pre(event))
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "重复成员 pre 必须幂等：$again")
        assertEquals(stateBefore, stateRepo.getStateRow("amiya"))
        assertEquals(eventsBefore, stateRepo.getEvents("amiya", StateScope.GLOBAL).size)
        assertEquals(rowsBefore, decisionRepo.countForCharacter("amiya"))
        // blaze 也未受影响
        assertEquals(2L, stateRepo.getStateRow("blaze")!!.revision)
    }

    @Test
    fun consecutiveGroupTurnsUpdateEachMemberIndependentlyWithoutCrossContamination() = runBlocking {
        val e = env(playful)
        assertTrue(send(e, "第一轮"))
        assertTrue(send(e, "第二轮"))
        for (member in listOf("amiya", "blaze")) {
            val st = stateRepo.getStateRow(member)!!
            assertEquals(3L, st.revision, "$member 两轮 pre 各 +1 revision")
            assertEquals(0.20, st.emotion.single().intensity, 1e-9)
            val events = stateRepo.getEvents(member, StateScope.GLOBAL)
            assertEquals(listOf("init", "emotion_change", "emotion_change"), events.map { it.kind })
            assertTrue(stateRepo.verifyGlobalConsistency(member, t0) is ReplayOutcome.Ok)
            // 两轮 × (pre+post) = 4 条决策，decisionId 唯一，turnId 不同
            val rows = decisionRepo.listByCharacter(member).filter { it.sessionId == "group_test" }
            assertEquals(4, rows.size)
            assertEquals(2, rows.map { it.turnId }.distinct().size)
            assertEquals(4, rows.map { it.decisionId }.distinct().size)
            assertEquals(4, rows.count { it.status == DecisionStatus.APPLIED })
        }
    }

    // ===================== M2-E-Review-02：群聊当轮 pre 进入当轮 Prompt（真实 SQLite） =====================

    private class AppleTraceStore(private val delegate: ChatStore, private val trace: MutableList<String>) : ChatStore by delegate {
        override suspend fun sendMessageAndCreateReplyTurn(sessionId: String, message: ChatMessage, turn: ReplyTurn) {
            delegate.sendMessageAndCreateReplyTurn(sessionId, message, turn)
            trace += "message_persisted"
        }

        override suspend fun claimTurn(id: String, token: String, now: Long, leaseUntil: Long): ReplyTurn? {
            val r = delegate.claimTurn(id, token, now, leaseUntil)
            if (r != null) trace += "claim_succeeded"
            return r
        }

        override suspend fun sendReplyAndCompleteTurn(sessionId: String, message: ChatMessage, turnId: String, leaseToken: String, now: Long): Boolean {
            val ok = delegate.sendReplyAndCompleteTurn(sessionId, message, turnId, leaseToken, now)
            if (ok) trace += "reply_persisted"
            return ok
        }
    }

    private class AppleTracingAssembler(
        private val delegate: GroupPromptAssembler,
        private val trace: MutableList<String>,
    ) : GroupPromptAssembler {
        override suspend fun resolveTurnPlan(request: GroupPromptBuildRequest): GroupTurnPlan? {
            val plan = delegate.resolveTurnPlan(request)
            trace += "members_resolved:" + plan?.activeMembers?.joinToString(",") { it.id }
            return plan
        }

        override suspend fun assemble(request: GroupPromptBuildRequest, plan: GroupTurnPlan): GroupPromptBuildResult {
            val r = delegate.assemble(request, plan)
            trace += "prompt_assembled"
            return r
        }

        override suspend fun assemble(request: GroupPromptBuildRequest): GroupPromptBuildResult = delegate.assemble(request)
        override fun lastTempGroupPrivateContext(): String = delegate.lastTempGroupPrivateContext()
    }

    private class V2Env(
        val h: GroupEngineHarness,
        val engine: GroupChatEngine,
        val diagnostics: MutableList<String>,
        val trace: MutableList<String>,
        val outcomes: MutableList<String>,
        val requests: MutableList<List<AiMessage>>,
        val delegateHooks: DefaultPersonaBehaviorHooks,
        val readRowCounts: MutableList<String>,
    )

    private fun v2Env(
        signalProvider: PersonaSignalProvider,
        wrapStore: ((ChatStore) -> ChatStore)? = null,
        trace: MutableList<String> = mutableListOf(),
    ): V2Env = runBlocking {
        val h = GroupEngineHarness()
        h.seedGroup()
        h.settings.promptEngineV2Enabled = true
        val diagnostics = mutableListOf<String>()
        val outcomes = mutableListOf<String>()
        val requests = mutableListOf<List<AiMessage>>()
        val readRowCounts = mutableListOf<String>()
        val delegateHooks = DefaultPersonaBehaviorHooks(coordinator, signalProvider, onDiagnostic = { diagnostics += it })
        val hooks = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                trace += "pre_${event.characterId}"
                val out = delegateHooks.pre(event)
                if (out != null) {
                    val desc = DefaultPersonaBehaviorHooks.describeOutcome(out)
                    outcomes += "${event.characterId}:pre:$desc"
                    trace += "pre_completed_${event.characterId}:$desc"
                }
                return out
            }
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                trace += "post_${event.characterId}"
                val out = delegateHooks.post(event)
                if (out != null) outcomes += "${event.characterId}:post:${DefaultPersonaBehaviorHooks.describeOutcome(out)}"
                return out
            }
        }
        val adapter = GroupPersonaContextAdapter(builder)
        val provider = GroupPersonaPromptContextProvider { req ->
            trace += "persona_context_read:${req.members.joinToString(",") { it.operatorId }}"
            if (req.phase == DecisionPhase.PRE) {
                val counts = req.members.map { m ->
                    m.operatorId to decisionRepo.listByTurn(m.operatorId, req.groupId, req.turnId).count { it.phase == DecisionPhase.PRE }
                }
                readRowCounts += counts.joinToString(",") { "${it.first}=${it.second}" }
            }
            adapter.build(req)
        }
        val assembler = DefaultGroupPromptAssembler(
            store = h.store, extras = h.extras, contextSource = h.context,
            promptSource = h.promptSource, settings = h.settings, config = h.config, clock = h.clock,
            personaContextProvider = provider,
        )
        val tracingAssembler = AppleTracingAssembler(assembler, trace)
        val effectiveStore: ChatStore = wrapStore?.invoke(h.store) ?: h.store
        val client = object : StreamingClient {
            override suspend fun complete(messages: List<AiMessage>, stage: String): String {
                trace += "model_request"
                requests += messages
                return GroupEngineHarness.taggedReply()
            }
        }
        val engine = GroupChatEngine(
            scope = h.scope, store = effectiveStore, extras = h.extras,
            allocator = MessageIdAllocator(MessageMaxIdSource { h.store.blockingMaxId() }, h.settings),
            settings = h.settings, assembler = tracingAssembler, aiClient = client,
            contextSource = h.context, promptSource = h.promptSource, clock = h.clock,
            timeSource = h.timeSource, config = h.config, semantics = h.semantics,
            events = { e -> h.events += e }, visionConfigured = { true },
            visionAnalyze = { """{"visibleSummary":"桌上有一只猫","sceneQuality":"clear"}""" },
            imageForModelResolver = { it }, chatConfigError = { null },
            personaHooks = hooks, onPersonaDiagnostic = { diagnostics += it },
        )
        V2Env(h, engine, diagnostics, trace, outcomes, requests, delegateHooks, readRowCounts)
    }

    private suspend fun sendV2(env: V2Env, text: String): Boolean {
        val done = CompletableDeferred<Boolean>()
        val job = env.engine.sendGroupMessage(
            groupId = "group_test", groupName = "测试群", text = text, mode = "online",
            onResponseComplete = { done.complete(it) },
        ) ?: return false
        withTimeoutOrNull(20_000L) { job.join() }
        return withTimeoutOrNull(20_000L) { done.await() } == true
    }

    private fun blockOf(system: String, memberId: String, nextMemberId: String? = null): String {
        val start = system.indexOf("成员 $memberId：")
        if (start < 0) return ""
        val end = if (nextMemberId != null) system.indexOf("成员 $nextMemberId：").let { if (it < 0) system.length else it } else system.length
        return system.substring(start, end)
    }

    @Test
    fun review02CurrentTurnPreDecisionsEnterCorrectMembersPromptFromDatabase() = runBlocking {
        val trace = mutableListOf<String>()
        val signals = PersonaSignalProvider { e -> when (e.characterId) {
            "amiya" -> listOf(BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM))
            "blaze" -> listOf(BehaviorSignal(type = SignalTypes.USER_INSULT, confidence = 0.9, source = SignalSources.LLM))
            else -> emptyList()
        } }
        val env = v2Env(signals, wrapStore = { st -> AppleTraceStore(st, trace) }, trace = trace)
        assertTrue(sendV2(env, "你们好呀"), "群聊应成功")
        val userMsg = env.h.store.getMessagesSync("group_test").single { it.isMe }
        val turnId = assertNotNull(env.h.store.getTurnBySource("group_test", userMsg.id)).id
        assertTrue(turnId.startsWith("group:group_test:"), turnId)
        val replyMsg = env.h.store.getMessagesSync("group_test").single { it.type == "ai_json" }

        // 1) 两个成员的 pre 决策均真实写入数据库，且规则命中随角色信号不同
        // M2-D D-3：一个决策行 = 单 scope；amiya（playful 仅 global 提案）1 条 pre 行；
        // blaze（insult 含 global emotion/social + session tension 提案）拆成 global + session 两条 pre 行。
        val amiyaPreRows = decisionRepo.listByTurn("amiya", "group_test", turnId).filter { it.phase == DecisionPhase.PRE }
        val blazePreRows = decisionRepo.listByTurn("blaze", "group_test", turnId).filter { it.phase == DecisionPhase.PRE }
        assertEquals(1, amiyaPreRows.size, "amiya pre 应 1 条 global 决策：${amiyaPreRows.map { it.scope }}")
        assertEquals(setOf(DecisionScope.GLOBAL, DecisionScope.SESSION), blazePreRows.map { it.scope }.toSet(), "blaze pre 应拆成 global+session 两条")
        val amiyaPre = amiyaPreRows.single()
        val blazePre = blazePreRows.single { it.scope == DecisionScope.GLOBAL }
        val blazePreSession = blazePreRows.single { it.scope == DecisionScope.SESSION }
        for (row in listOf(amiyaPre, blazePre, blazePreSession)) {
            assertEquals(DecisionStatus.APPLIED, row.status)
            assertEquals("group_test", row.sessionId)
            assertEquals(turnId, row.turnId)
            assertTrue(row.appliedEventIds.isNotEmpty())
            // 语义信号（LLM 来源、门禁接受）参与规则输入 → origin=hybrid（纯规则时为 rule）
            assertEquals("hybrid", row.origin)
        }
        assertEquals(DecisionScope.GLOBAL, amiyaPre.scope)
        assertTrue(amiyaPre.decisionId != blazePre.decisionId && blazePre.decisionId != blazePreSession.decisionId)
        assertEquals("playful_defensive", amiyaPre.content.interactionStyle)
        assertEquals("expressive", amiyaPre.content.emotionalExpression)
        assertTrue(amiyaPre.ruleHits.any { it.ruleId == "playful_teasing" })
        assertEquals("guarded", blazePre.content.interactionStyle)
        assertEquals("set_boundary", blazePre.content.conflictStrategy)
        assertTrue(blazePre.ruleHits.any { it.ruleId == "insult_boundary" })

        // 2) Provider 读取时，两个成员的当轮 pre 决策已提交在数据库（非内存 Draft）
        assertTrue(env.readRowCounts.isNotEmpty(), "Provider 必须被调用")
        assertTrue(env.readRowCounts.all { it.contains("amiya=1") && it.contains("blaze=2") }, "Provider 读取时 DB 已存在两名成员的 pre 行（amiya=1, blaze=2）：${env.readRowCounts}")

        // 3) 最终 Prompt（模型收到的 system）来自数据库决策：各自成员块只含自己的决策内容
        val system = env.requests.last().first { it.role == "system" }.content
        assertTrue(system.contains("【群聊成员人格与当前状态"), "V2 群聊应含成员 Persona 段")
        val amiyaBlock = blockOf(system, "amiya", "blaze")
        val blazeBlock = blockOf(system, "blaze")
        assertTrue(amiyaBlock.contains("【本轮行为决策"), "amiya 当轮决策进入自身成员上下文：$amiyaBlock")
        assertTrue(amiyaBlock.contains("俏皮中带一点防备") && amiyaBlock.contains("情绪外露"), amiyaBlock)
        assertTrue(amiyaBlock.contains("joy 0.1"), "amiya 当轮 pre 生效后的情绪状态：$amiyaBlock")
        assertTrue(blazeBlock.contains("【本轮行为决策"), "blaze 当轮决策进入自身成员上下文：$blazeBlock")
        assertTrue(blazeBlock.contains("谨慎克制") && blazeBlock.contains("明确设定边界") && blazeBlock.contains("封闭、保护自己"), blazeBlock)
        assertTrue(blazeBlock.contains("anger 0.11"), "blaze 当轮 pre 生效后的 anger：$blazeBlock")
        // 严格隔离：成员 A 的决策不进入成员 B 块
        assertFalse(amiyaBlock.contains("明确设定边界") || amiyaBlock.contains("谨慎克制"), "amiya 不得混入 blaze 的决策：$amiyaBlock")
        assertFalse(blazeBlock.contains("俏皮中带一点防备") || blazeBlock.contains("情绪外露"), "blaze 不得混入 amiya 的决策：$blazeBlock")
        // 未应用内容/失败原因不得进入 Prompt
        assertFalse(system.contains("state_conflict") || system.contains("database_error") || system.contains("rejected"), "失败/终态诊断不得进入 Prompt")
        assertFalse(system.contains("proposal") || system.contains("state_proposal") || system.contains("delta"), "未应用 Proposal 字段不得进入 Prompt")
        // 直接独立用 Builder 复核：Prompt 中决策内容 == 数据库中当轮 effective 决策
        val amiyaCtx = builder.build(PersonaContextRequest("amiya", "group_test", turnId, DecisionPhase.PRE, t0, "你们好呀", surface = PersonaContextRequest.SURFACE_GROUP, mode = "online"))
        val blazeCtx = builder.build(PersonaContextRequest("blaze", "group_test", turnId, DecisionPhase.PRE, t0, "你们好呀", surface = PersonaContextRequest.SURFACE_GROUP, mode = "online"))
        assertEquals(amiyaPre.decisionId, amiyaCtx.behavior.effectiveDecisions.single().decisionId)
        // blaze 的 pre 决策拆成 global + session 两行，两行都是 effective 且内容相同（Renderer 合并渲染一次）
        assertEquals(setOf(blazePre.decisionId, blazePreSession.decisionId), blazeCtx.behavior.effectiveDecisions.map { it.decisionId }.toSet())
        assertTrue(blazeCtx.behavior.effectiveDecisions.all { it.content == blazePre.content })
        assertEquals(1, Regex("回应意图：").findAll(PersonaContextRenderer.groupMemberSegmentValue(listOf(blazeCtx))).count())
        assertFalse(PersonaContextRenderer.groupMemberSegmentValue(listOf(amiyaCtx)).contains("明确设定边界"))

        // 4) post 也发生在回复落库后，且仅实际发言成员（taggedReply 两名成员）
        assertTrue(env.trace.indexOf("members_resolved:amiya,blaze") in 0 until env.trace.indexOf("pre_amiya"))
        assertTrue(env.trace.indexOf("pre_amiya") < env.trace.indexOf("persona_context_read:amiya,blaze"), "trace=${env.trace}")
        assertTrue(env.trace.indexOf("pre_blaze") < env.trace.indexOf("persona_context_read:amiya,blaze"), "trace=${env.trace}")
        assertTrue(env.trace.indexOf("persona_context_read:amiya,blaze") < env.trace.indexOf("prompt_assembled"), "trace=${env.trace}")
        assertTrue(env.trace.indexOf("prompt_assembled") < env.trace.indexOf("model_request"), "trace=${env.trace}")
        assertTrue(env.trace.indexOf("model_request") < env.trace.indexOf("reply_persisted"), "trace=${env.trace}")
        assertTrue(env.trace.indexOf("reply_persisted") < env.trace.indexOf("post_amiya"), "trace=${env.trace}")
        assertTrue(env.trace.indexOf("reply_persisted") < env.trace.indexOf("post_blaze"), "trace=${env.trace}")
        for (member in listOf("amiya", "blaze")) {
            val postRow = decisionRepo.listByTurn(member, "group_test", turnId).single { it.phase == DecisionPhase.POST }
            assertEquals(DecisionStatus.APPLIED, postRow.status)
            assertTrue(postRow.appliedEventIds.isEmpty())
        }
        assertTrue(env.outcomes.any { it.startsWith("amiya:pre:completed:applied") }, "${env.outcomes}")
        assertTrue(env.outcomes.any { it.startsWith("blaze:pre:completed:applied") }, "${env.outcomes}")
        // 5) 数据库一致性 + Replay（两人独立）
        for (member in listOf("amiya", "blaze")) {
            val st = stateRepo.getStateRow(member)!!
            assertEquals(2L, st.revision)
            val events = stateRepo.getEvents(member, StateScope.GLOBAL)
            val kinds = events.map { it.kind }.toSet()
            assertEquals(if (member == "amiya") setOf("init", "emotion_change") else setOf("init", "emotion_change", "social_battery_change"), kinds)
            assertEquals(events.size, kinds.size, "同一 revision 不同 facet 各一条事件")
            assertTrue(stateRepo.verifyGlobalConsistency(member, t0) is ReplayOutcome.Ok)
        }
        // 6) 当轮 pre 决策与事件双向关联（含 blaze 的 session scope 决策）
        for (row in listOf(amiyaPre, blazePre)) {
            val evs = stateRepo.getEvents(row.characterId, StateScope.GLOBAL).filter { it.decisionId == row.decisionId }
            assertTrue(evs.isNotEmpty(), "决策 ${row.decisionId} 应有对应事件")
            assertEquals(evs.map { it.eventId }.toSet(), row.appliedEventIds.toSet())
        }
        val blazeSessionEvents = stateRepo.getEvents("blaze", StateScope.SESSION, "group_test").filter { it.decisionId == blazePreSession.decisionId }
        assertTrue(blazeSessionEvents.isNotEmpty())
        assertEquals(blazeSessionEvents.map { it.eventId }.toSet(), blazePreSession.appliedEventIds.toSet())
        assertTrue(stateRepo.verifySessionConsistency("blaze", "group_test", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun review02RuleHitChangesWithExternalStateWriteFlowsIntoNewTurnPromptAndEventsReplayConsistent() = runBlocking {
        // 独立连接：先初始化 amiya 状态并把 energy 调到 0.45（0.8 - 0.35）
        val conn2 = createFileDriver(dir)
        try {
            val stateRepo2 = CharacterStateRepository(RhodesDatabase(conn2))
            assertTrue(stateRepo2.initialize("amiya", t0) is CharacterStateRepository.InitStateResult.Initialized)
            val r1 = stateRepo2.applyGlobal(
                "amiya",
                listOf(com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest(
                    kind = com.rhodes.privatechat.shared.domain.persona.state.EventKinds.ENERGY_CHANGE, energyDelta = -0.35,
                )),
                nowMs = t0,
            )
            assertTrue(r1 is CharacterStateRepository.ApplyStateResult.Applied, "setup energy: $r1")
            assertEquals(0.45, stateRepo2.getStateRow("amiya")!!.energy, 1e-6)

            val signals = PersonaSignalProvider { e ->
                if (e.characterId == "amiya") listOf(BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM)) else emptyList()
            }
            val env = v2Env(signals)
            assertTrue(sendV2(env, "第一轮"))
            val turn1 = assertNotNull(env.h.store.getTurnBySource("group_test", env.h.store.getMessagesSync("group_test").first { it.isMe }.id)).id
            val amiya1 = decisionRepo.listByTurn("amiya", "group_test", turn1).single { it.phase == DecisionPhase.PRE }
            assertEquals("playful_defensive", amiya1.content.interactionStyle)
            assertEquals("expressive", amiya1.content.emotionalExpression)
            val prompt1 = env.requests.last().first { it.role == "system" }.content
            assertTrue(blockOf(prompt1, "amiya", "blaze").contains("俏皮中带一点防备"), "turn1 积极互动行为进入 Prompt")
            assertFalse(blockOf(prompt1, "amiya", "blaze").contains("保持沉默"))

            // 独立连接修改 amiya 状态：energy 0.45 → 0.10（≤0.15 触发 stay_silent_when_exhausted）
            env.h.clock.now = t0 + 1
            val r2 = stateRepo2.applyGlobal(
                "amiya",
                listOf(com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest(
                    kind = com.rhodes.privatechat.shared.domain.persona.state.EventKinds.ENERGY_CHANGE, energyDelta = -0.35,
                )),
                nowMs = t0 + 1,
            )
            assertTrue(r2 is CharacterStateRepository.ApplyStateResult.Applied, "external energy change: $r2")
            assertEquals(0.10, stateRepo2.getStateRow("amiya")!!.energy, 1e-6)

            // 新真实 turn
            assertTrue(sendV2(env, "第二轮"))
            val msgs = env.h.store.getMessagesSync("group_test")
            val turn2 = assertNotNull(env.h.store.getTurnBySource("group_test", msgs.filter { it.isMe }.maxByOrNull { it.id }!!.id)).id
            assertTrue(turn2 != turn1)
            val amiya2 = decisionRepo.listByTurn("amiya", "group_test", turn2).single { it.phase == DecisionPhase.PRE }
            assertEquals("stay_silent", amiya2.content.intent)
            assertEquals("guarded", amiya2.content.interactionStyle)
            assertEquals("none", amiya2.content.initiative)
            assertEquals("flat", amiya2.content.emotionalExpression)
            assertEquals("closed", amiya2.content.socialBoundary)
            assertTrue(amiya2.ruleHits.any { it.ruleId == "stay_silent_when_exhausted" })

            // 新 Prompt 使用最新决策，不出现过期行为内容
            val prompt2 = env.requests.last().first { it.role == "system" }.content
            val amiya2Block = blockOf(prompt2, "amiya", "blaze")
            assertTrue(amiya2Block.contains("【本轮行为决策"), amiya2Block)
            assertTrue(amiya2Block.contains("保持沉默") && amiya2Block.contains("谨慎克制") && amiya2Block.contains("平淡、少情绪波动") && amiya2Block.contains("封闭、保护自己"), amiya2Block)
            assertFalse(amiya2Block.contains("俏皮中带一点防备") || amiya2Block.contains("情绪外露"), "Prompt 不得出现过期行为内容：$amiya2Block")
            // turn1 的历史决策仍保留在数据库（未被改写）
            assertEquals("playful_defensive", decisionRepo.listByTurn("amiya", "group_test", turn1).single { it.phase == DecisionPhase.PRE }.content.interactionStyle)

            // Decision ↔ Event 关联；外部连接改的动态只产生 energy 事件（无 decisionId），Replay 一致
            val events = stateRepo.getEvents("amiya", StateScope.GLOBAL)
            val decisionEvents = events.filter { it.decisionId == amiya2.decisionId }
            assertTrue(decisionEvents.isNotEmpty(), "turn2 决策应有对应事件")
            assertEquals(decisionEvents.map { it.eventId }.toSet(), amiya2.appliedEventIds.toSet())
            assertTrue(events.any { it.kind == "energy_change" && it.decisionId.isBlank() }, "外部连接能量修改事件 decisionId 为空")
            val st = stateRepo.getStateRow("amiya")!!
            assertTrue(st.energy < 0.11, "最终能量约 0.10（ decays slightly ）：${st.energy}")
            assertTrue(stateRepo.verifyGlobalConsistency("amiya", t0 + 1) is ReplayOutcome.Ok, "Replay 与 Snapshot 一致")
        } finally {
            runCatching { conn2.close() }
        }
    }

    @Test
    fun review02MemberPreFailureDoesNotFabricateDecisionOrContaminateOtherMemberPrompt() = runBlocking {
        // blaze 的 behavior_decisions 插入被触发器拒绝；amiya 正常
        rawSql(driver, "CREATE TRIGGER fail_blaze_decision BEFORE INSERT ON behavior_decisions WHEN NEW.character_id = 'blaze' BEGIN SELECT RAISE(ABORT, 'secret_blaze_db_error'); END")
        val signals = PersonaSignalProvider { e ->
            when (e.characterId) {
                "amiya" -> listOf(BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM))
                "blaze" -> listOf(BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM))
                else -> emptyList()
            }
        }
        val env = v2Env(signals)
        assertTrue(sendV2(env, "你们好"), "单成员 pre 失败不得阻断群聊")
        val turnId = assertNotNull(env.h.store.getTurnBySource("group_test", env.h.store.getMessagesSync("group_test").first { it.isMe }.id)).id
        // A 成功；B 失败且不虚构决策/状态
        assertTrue(env.outcomes.any { it == "amiya:pre:completed:applied" }, "amiya pre 应成功：${env.outcomes}")
        assertTrue(env.outcomes.any { it == "blaze:pre:database_error" }, "blaze pre 应失败（DatabaseError）：${env.outcomes}")
        assertTrue(decisionRepo.listByTurn("amiya", "group_test", turnId).any { it.phase == DecisionPhase.PRE && it.status == DecisionStatus.APPLIED })
        assertTrue(decisionRepo.listByTurn("blaze", "group_test", turnId).isEmpty(), "blaze 不得有虚构/半写入决策")
        assertNull(stateRepo.getStateRow("blaze"), "blaze 状态事务应回滚（无状态）")
        assertEquals(2L, stateRepo.getStateRow("amiya")!!.revision)
        assertTrue(env.diagnostics.any { it == "persona_pre_database_error" }, "记录安全诊断：${env.diagnostics}")
        assertTrue(env.diagnostics.none { it.contains("secret_blaze_db_error") || it.contains("SQLITE") }, "诊断不得泄露异常 message/SQL：${env.diagnostics}")

        // Prompt：A 的决策进入 A 块；B 块无决策且无错误信息；A 不受 B 影响
        val system = env.requests.last().first { it.role == "system" }.content
        val aBlock = blockOf(system, "amiya", "blaze")
        val bBlock = blockOf(system, "blaze")
        assertTrue(aBlock.contains("俏皮中带一点防备"), "A 的有效决策进入 A 上下文：$aBlock")
        assertTrue(bBlock.contains("成员 blaze"), "B 成员块存在")
        assertFalse(bBlock.contains("【本轮行为决策"), "B 无决策不得虚构行为段：$bBlock")
        assertFalse(bBlock.contains("俏皮中带一点防备"), "B 不得借用 A 的决策：$bBlock")
        assertFalse(system.contains("secret_blaze_db_error") || system.contains("database_error") || system.contains("SQLITE"), "错误信息不得泄露到 Prompt")
        // 群聊不得谎称全部成员决策成功：outcomes 明确记录 B 失败
        val blazePreOutcome = env.outcomes.first { it.startsWith("blaze:pre:") }
        assertTrue(blazePreOutcome.endsWith("database_error"), blazePreOutcome)
        // Replay A 一致
        assertTrue(stateRepo.verifyGlobalConsistency("amiya", t0) is ReplayOutcome.Ok)
        rawSql(driver, "DROP TRIGGER fail_blaze_decision")
    }

    @Test
    fun review02RepeatedHookPreSameTurnIsIdempotentAndContextStillUsesPersistedExistingDecision() = runBlocking {
        val signals = PersonaSignalProvider { e ->
            if (e.characterId == "amiya") listOf(BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM)) else emptyList()
        }
        val env = v2Env(signals)
        assertTrue(sendV2(env, "你好"))
        val userMsg = env.h.store.getMessagesSync("group_test").first { it.isMe }
        val turnId = assertNotNull(env.h.store.getTurnBySource("group_test", userMsg.id)).id
        val preBefore = decisionRepo.listByTurn("amiya", "group_test", turnId).single { it.phase == DecisionPhase.PRE }
        val stateBefore = stateRepo.getStateRow("amiya")!!
        val eventsBefore = stateRepo.getEvents("amiya", StateScope.GLOBAL).size
        val rowsBefore = decisionRepo.countForCharacter("amiya")
        val event = PersonaTurnEvent(
            characterId = "amiya", sessionId = "group_test", turnId = turnId, phase = DecisionPhase.PRE,
            nowMs = t0, persistedMessageId = userMsg.id.toString(), userText = "你好", surface = "group", mode = "online",
        )
        val again = assertNotNull(env.delegateHooks.pre(event))
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "重复 pre 必须 AlreadyDecided：$again")
        assertEquals(stateBefore, stateRepo.getStateRow("amiya"))
        assertEquals(eventsBefore, stateRepo.getEvents("amiya", StateScope.GLOBAL).size)
        assertEquals(rowsBefore, decisionRepo.countForCharacter("amiya"))
        // Prompt/Context 继续使用已持久化的既有 Decision（来自 DB）
        val ctx = builder.build(PersonaContextRequest("amiya", "group_test", turnId, DecisionPhase.PRE, t0, "你好", surface = PersonaContextRequest.SURFACE_GROUP, mode = "online"))
        val effective = ctx.behavior.effectiveDecisions.single()
        assertEquals(preBefore.decisionId, effective.decisionId)
        assertEquals(preBefore.content, effective.content)
        assertTrue(PersonaContextRenderer.groupMemberSegmentValue(listOf(ctx)).contains("俏皮中带一点防备"))
        assertEquals(1, decisionRepo.listByTurn("amiya", "group_test", turnId).count { it.phase == DecisionPhase.PRE })
    }

}
