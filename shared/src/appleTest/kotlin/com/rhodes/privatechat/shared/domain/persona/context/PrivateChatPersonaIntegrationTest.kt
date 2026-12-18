@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.chat.ChatEngine
import com.rhodes.privatechat.shared.domain.chat.ChatEngineConfig
import com.rhodes.privatechat.shared.domain.chat.ChatStore
import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import com.rhodes.privatechat.shared.domain.chat.EngineEvent
import com.rhodes.privatechat.shared.domain.chat.EngineEventSink
import com.rhodes.privatechat.shared.domain.chat.FakeAiEngine
import com.rhodes.privatechat.shared.domain.chat.InMemoryChatStore
import com.rhodes.privatechat.shared.domain.chat.PrivatePromptAssembler
import com.rhodes.privatechat.shared.domain.chat.StreamingClient
import com.rhodes.privatechat.shared.domain.chat.TestChatClock
import com.rhodes.privatechat.shared.domain.chat.UserProfileView
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.data.MessageMaxIdSource
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionContent
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRepository
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorSignal
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionScope
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionStatus
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalSources
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionRepository
import com.rhodes.privatechat.shared.domain.persona.definition.PersonaEditor
import com.rhodes.privatechat.shared.domain.persona.definition.PersonaSheet
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome
import com.rhodes.privatechat.shared.domain.persona.state.StateScope
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.prompt.engine.PromptAssembler as PromptEngineV2Assembler
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.TestTimeSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M2-E · 私聊真实调用链集成测试：ChatEngine + 真实 SQLite Persona Runtime（Coordinator/Builder）+ 内存消息存储 + 假模型。
 * 验证 pre/post 持久化时序、幂等、失败隔离、PartiallyCompleted 与 Prompt V2 接线。
 */
class PrivateChatPersonaIntegrationTest {

    private val t0 = 1_765_929_600_000L
    private lateinit var dir: TempSqliteDir
    private lateinit var driver: app.cash.sqldelight.driver.native.NativeSqliteDriver
    private lateinit var db: RhodesDatabase
    private lateinit var stateRepo: CharacterStateRepository
    private lateinit var decisionRepo: BehaviorDecisionRepository
    private lateinit var coordinator: BehaviorDecisionCoordinator
    private lateinit var builder: PersonaContextBuilder
    private lateinit var defRepo: CharacterDefinitionRepository

    private val profileJson = """
        {"schema_version":1,
         "identity":{"role":"罗德岛干员"},
         "core_traits":[{"id":"warmth","level":0.7,"note":"对朋友热忱"}],
         "values":[{"value":"保护同伴","priority":1}],
         "canon_constraints":["不会主动伤害同伴"]}
    """.trimIndent()

    @BeforeTest
    fun setUp() {
        dir = TempSqliteDir("m2e-private")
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
        defRepo = CharacterDefinitionRepository(db)
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('op1','角色甲','RAW_LEGACY_ALPHA','RAW_GROUP_ALPHA','搭档', 10)")
        val created = defRepo.createVersion("op1", profileJson, nowMs = t0, activate = true)
        assertTrue(created is CharacterDefinitionRepository.CreateResult.Created, "definition: $created")
    }

    @AfterTest
    fun tearDown() {
        runCatching { driver.close() }
        dir.close()
    }

    private val session = ChatSession(id = "sess_1", operatorId = "op1", operatorName = "角色甲", mode = "online")

    private fun seed(backing: InMemoryChatStore) = runBlocking {
        backing.seedOperator(Operator(id = "op1", name = "角色甲", privatePrompt = "RAW_LEGACY_ALPHA", userRelation = "搭档"))
        backing.seedSession(session)
    }

    /** 可注入失败点的 ChatStore 包装（读/写默认委托内存 store）。 */
    private class FaultyStore(private val delegate: ChatStore) : ChatStore by delegate {
        var failUserWrite = false
        var failReplyWrite = false
        var failReplyReadBackBeforeReturn = false
        var afterReplyWrite: (() -> Unit)? = null
        var sendReplyCalls = 0
        var sendUserCalls = 0

        override suspend fun sendMessageAndCreateReplyTurn(sessionId: String, message: com.rhodes.privatechat.shared.model.ChatMessage, turn: com.rhodes.privatechat.shared.model.ReplyTurn) {
            sendUserCalls++
            if (failUserWrite) throw IllegalStateException("user message write failed")
            delegate.sendMessageAndCreateReplyTurn(sessionId, message, turn)
        }

        override suspend fun sendReplyAndCompleteTurn(sessionId: String, message: com.rhodes.privatechat.shared.model.ChatMessage, turnId: String, leaseToken: String, now: Long): Boolean {
            sendReplyCalls++
            if (failReplyWrite) return false
            val r = delegate.sendReplyAndCompleteTurn(sessionId, message, turnId, leaseToken, now)
            if (failReplyReadBackBeforeReturn) return false
            afterReplyWrite?.invoke()
            return r
        }
    }

    private class Fixture(
        val backing: InMemoryChatStore,
        val store: ChatStore,
        val engine: ChatEngine,
        val assembler: PrivatePromptAssembler,
        val settingsStore: PromptTestSettings,
        val settings: SettingsRepository,
        val clock: TestChatClock,
        val diagnostics: MutableList<String>,
        val events: MutableList<EngineEvent>,
        val hooks: PersonaBehaviorHooks,
        val delegate: DefaultPersonaBehaviorHooks,
        val ai: FakeAiEngine,
    )

    private fun fixture(
        backing: InMemoryChatStore = InMemoryChatStore(),
        store: ChatStore? = null,
        signals: PersonaSignalProvider = PersonaSignalProvider.NONE,
        hooksDecorator: (PersonaBehaviorHooks) -> PersonaBehaviorHooks = { it },
        v2: Boolean = false,
        ai: FakeAiEngine = FakeAiEngine(emptyList()),
        aiClientOverride: StreamingClient? = null,
        codecOverride: com.rhodes.privatechat.shared.domain.chat.ModelOutputCodec? = null,
        wrapFaulty: (FaultyStore) -> Unit = {},
    ): Fixture = runBlocking {
        seed(backing)
        val settingsStore = PromptTestSettings()
        settingsStore.putBoolean(PromptEngineV2Assembler.FLAG_KEY, v2)
        val settings = SettingsRepository(settingsStore)
        val clock = TestChatClock().apply { now = t0 }
        val diagnostics = mutableListOf<String>()
        val events = mutableListOf<EngineEvent>()
        val delegate = DefaultPersonaBehaviorHooks(coordinator, signals, onDiagnostic = { diagnostics += it })
        val hooks = hooksDecorator(delegate)
        val faulty = store as? FaultyStore ?: FaultyStore(backing)
        wrapFaulty(faulty)
        val effectiveStore: ChatStore = store ?: faulty
        val assembler = PrivatePromptAssembler(
            store = backing,
            settings = settings,
            codec = DefaultReplyCodec(),
            clock = clock,
            userProfileProvider = { UserProfileView("绳匠", "未知", "无") },
            personaContextProvider = PrivatePersonaContextAdapter(builder),
        )
        val engine = ChatEngine(
            scope = CoroutineScope(Dispatchers.Default),
            store = effectiveStore,
            allocator = MessageIdAllocator(MessageMaxIdSource { backing.blockingMaxId() }, settings),
            settings = settings,
            assembler = assembler,
            aiClient = aiClientOverride ?: ai,
            codec = codecOverride ?: DefaultReplyCodec(),
            clock = clock,
            timeSource = TestTimeSource(),
            config = ChatEngineConfig(),
            events = EngineEventSink { events += it },
            visionConfigured = { false },
            personaHooks = hooks,
            onPersonaDiagnostic = { diagnostics += it },
        )
        Fixture(backing, effectiveStore, engine, assembler, settingsStore, settings, clock, diagnostics, events, hooks, delegate, ai)
    }

    private suspend fun send(f: Fixture, text: String = "你好呀", mode: String = "online"): Boolean {
        val done = CompletableDeferred<Boolean>()
        val job = assertNotNull(f.engine.sendMessage(text, session, mode, onResponseComplete = { done.complete(it) }))
        withTimeout(15_000L) { job.join() }
        return withTimeout(15_000L) { done.await() }
    }

    private val playfulSignals = PersonaSignalProvider {
        listOf(BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM))
    }

    // ---------- 1. pre / post 持久化时序 ----------

    @Test
    fun preRunsAfterUserMessageCommittedAndPostAfterReplyCommittedWithRealDbDecision() = runBlocking {
        val backing = InMemoryChatStore()
        var fixture: Fixture? = null
        val order = mutableListOf<String>()
        var userMsgId = 0L
        var aiMsgId = 0L
        val recording = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                val persisted = backing.getMessageById(event.persistedMessageId.toLong())
                order += "pre:exists=${persisted?.isMe == true}:phase=${event.phase}"
                userMsgId = event.persistedMessageId.toLong()
                return fixture!!.delegate.pre(event)
            }

            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                val persisted = backing.getMessageById(event.persistedMessageId.toLong())
                order += "post:exists=${persisted?.type == "ai_json"}:phase=${event.phase}"
                aiMsgId = event.persistedMessageId.toLong()
                return fixture!!.delegate.post(event)
            }
        }
        fixture = fixture(backing = backing, signals = playfulSignals, hooksDecorator = { recording })
        val f = fixture!!
        val responded = send(f)
        assertTrue(responded, "私聊应成功产出并落库回复")
        assertEquals(listOf("pre:exists=true:phase=pre", "post:exists=true:phase=post"), order, "pre 必须在用户消息落库后；post 必须在回复落库后")
        val turnId = assertNotNull(backing.getTurnBySource("sess_1", userMsgId)).id
        assertEquals("private:sess_1:$userMsgId", turnId)

        val rows = decisionRepo.listByTurn("op1", "sess_1", turnId)
        assertEquals(2, rows.size, "pre + post 各一条决策（post 无状态变化也留决策行）")
        val pre = rows.single { it.phase == DecisionPhase.PRE }
        val post = rows.single { it.phase == DecisionPhase.POST }
        assertEquals(DecisionStatus.APPLIED, pre.status)
        assertEquals(DecisionScope.GLOBAL, pre.scope)
        assertEquals(1, pre.appliedEventIds.size, "pre 应用了 playful joy +0.10 事件")
        assertEquals("playful_defensive", pre.content.interactionStyle)
        assertEquals(DecisionStatus.APPLIED, post.status)
        assertTrue(post.appliedEventIds.isEmpty(), "post 无状态请求，不写事件")
        assertEquals("no_op", post.validation.statusHint)

        // 真实 DB：状态/事件/决策一致 + Replay
        val state = stateRepo.getStateRow("op1")!!
        assertEquals(2L, state.revision)
        assertEquals("joy", state.emotion.single().type)
        assertEquals(0.10, state.emotion.single().intensity, 1e-9)
        val events = stateRepo.getEvents("op1", StateScope.GLOBAL)
        assertEquals(listOf("init", "emotion_change"), events.map { it.kind })
        assertEquals(pre.decisionId, events.last().decisionId)
        assertEquals(listOf(events.last().eventId), pre.appliedEventIds)
        assertTrue(stateRepo.verifyGlobalConsistency("op1", t0) is ReplayOutcome.Ok)
        // 消息存储：用户消息、AI 回复、轮次成功
        assertTrue(assertNotNull(backing.getMessageById(userMsgId)).isMe)
        assertEquals("ai_json", assertNotNull(backing.getMessageById(aiMsgId)).type)
        assertEquals("succeeded", assertNotNull(backing.getTurn(turnId)).status)
        assertTrue(f.diagnostics.any { it.startsWith("persona_pre_completed") }, "${f.diagnostics}")
        assertTrue(f.diagnostics.any { it.startsWith("persona_post_completed") }, "${f.diagnostics}")
    }

    // ---------- 2. V2 Prompt 读取已持久化 pre Decision + 真实 PersonaContext ----------

    @Test
    fun editorChangesNextRequestAndRollbackRestoresOriginalPrinciples() = runBlocking {
        val editor = PersonaEditor(db)
        val f = fixture(v2 = true)
        val json = kotlinx.serialization.json.Json
        fun current() = json.decodeFromString<PersonaSheet>(editor.run("op1", "load", "", 0, "", t0))
        val first = current()
        val input = """{"traits":[{"id":"reserve","level":0.9,"note":"保持距离"}],"principles":[{"value":"守护档案","priority":1,"note":""}],"canon":["不离开档案馆"]}"""
        assertEquals("ok", editor.run("op1", "save", first.revision, 0, input, t0 + 1))
        val second = current()
        assertTrue(send(f))
        val changed = f.ai.requests.last().messages.first { it.role == "system" }.content
        assertTrue("守护档案" in changed && "不离开档案馆" in changed && "保持距离" in changed)
        assertFalse("保护同伴" in changed)
        assertEquals("ok", editor.run("op1", "activate", second.revision, first.active, "", t0 + 2))
        assertTrue(send(f, "下一轮"))
        val restored = f.ai.requests.last().messages.first { it.role == "system" }.content
        assertTrue("保护同伴" in restored && "守护档案" !in restored)
    }

    @Test
    fun v2PromptContainsPersistedPreDecisionAndStructuredPersonaContext() = runBlocking {
        val backing = InMemoryChatStore()
        val f = fixture(backing = backing, signals = playfulSignals, v2 = true)
        val responded = send(f)
        assertTrue(responded)
        val userMsgId = backing.getMessagesSync("sess_1").first { it.isMe }.id
        val turnId = "private:sess_1:$userMsgId"
        val system = f.ai.requests.last().messages.first { it.role == "system" }.content
        // 结构化人格段
        assertTrue(system.contains("【角色人格倾向"), "V2 system 应含人格段")
        assertTrue(system.contains("warmth") && system.contains("对朋友热忱"), "结构化 traits 渲染")
        assertTrue(system.contains("保护同伴"))
        assertTrue(system.contains("不会主动伤害同伴"))
        // 已持久化 pre 决策（playful signal → playful_teasing 规则 → playful_defensive）被 ContextBuilder 从 DB 读到
        assertTrue(system.contains("【本轮行为决策"), "V2 system 应含行为决策段")
        assertTrue(system.contains("俏皮中带一点防备"), "必须读取到已持久化 pre 决策内容")
        assertTrue(system.contains("情绪外露"), system)
        // 真实 Runtime 状态（pre 应用后的 joy 0.10）
        assertTrue(system.contains("【角色当前情绪状态"), system)
        assertTrue(system.contains("joy 0.1"), system)
        assertTrue(system.contains("【角色当前精力状态"), system)
        // 原始 privatePrompt 仍只由既有协议通道注入一次
        assertEquals(1, Regex("RAW_LEGACY_ALPHA").findAll(system).count())
        val ctx = assertNotNull(f.assembler.lastPersonaContext)
        assertEquals("op1", ctx.characterId)
        assertEquals("sess_1", ctx.sessionId)
        assertEquals(turnId, ctx.turnId)
        assertEquals(DecisionPhase.PRE, ctx.phase)
        assertEquals(PersonaContext.DEFINITION_STRUCTURED, ctx.definitionSource)
        assertEquals("playful_defensive", ctx.behavior.effectiveDecisions.first().content.interactionStyle)
        assertEquals(2L, ctx.runtimeGlobal!!.revision)
        val report = assertNotNull(f.assembler.lastAssemblyReport)
        assertTrue(report.includedIds.containsAll(listOf(
            "persona.traits", "persona.values", "persona.canon", "behavior.decision", "state.emotion", "state.energy",
        )), "${report.includedIds}")
        assertEquals(1, f.assembler.lastAssemblyReport!!.includedIds.count { it == "behavior.decision" })
    }

    // ---------- 3. 失败注入 ----------

    @Test
    fun userMessageWriteFailureDoesNotRunPreOrPost() = runBlocking {
        var preCalls = 0
        var postCalls = 0
        lateinit var backing: InMemoryChatStore
        backing = InMemoryChatStore()
        val f = fixture(backing = backing, signals = playfulSignals,
            hooksDecorator = { delegate -> object : PersonaBehaviorHooks {
                override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { preCalls++; return delegate.pre(event) }
                override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { postCalls++; return delegate.post(event) }
            } },
            wrapFaulty = { it.failUserWrite = true })
        val responded = send(f)
        assertFalse(responded)
        assertEquals(0, preCalls, "用户消息保存失败不得执行 pre")
        assertEquals(0, postCalls)
        assertTrue(backing.getMessagesSync("sess_1").isEmpty())
        assertEquals(0L, decisionRepo.countForCharacter("op1"))
        assertNull(stateRepo.getStateRow("op1"))
    }

    @Test
    fun modelRequestFailureRunsPreButNeverPost() = runBlocking {
        val backing = InMemoryChatStore()
        var preCalls = 0
        var postCalls = 0
        val throwingClient = object : StreamingClient {
            override suspend fun complete(messages: List<AiMessage>, stage: String): String = throw IllegalStateException("model down")
        }
        val f = fixture(backing = backing, signals = playfulSignals, aiClientOverride = throwingClient,
            hooksDecorator = { delegate -> object : PersonaBehaviorHooks {
                override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { preCalls++; return delegate.pre(event) }
                override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { postCalls++; return delegate.post(event) }
            } })
        val responded = send(f)
        assertFalse(responded)
        assertEquals(1, preCalls, "pre 在用户消息落库后已执行（模型失败不回滚 pre/用户消息）")
        assertEquals(0, postCalls, "模型失败不得执行 post")
        assertTrue(backing.getMessagesSync("sess_1").any { it.isMe }, "用户消息保留")
        assertTrue(backing.getMessagesSync("sess_1").none { it.type == "ai_json" })
        assertEquals(1, decisionRepo.listByStatus("op1", DecisionStatus.APPLIED).count { it.phase == DecisionPhase.PRE })
        assertEquals(0, decisionRepo.listByTurn("op1", "sess_1", "private:sess_1:${backing.getMessagesSync("sess_1").first { it.isMe }.id}").count { it.phase == DecisionPhase.POST })
        assertEquals(2L, stateRepo.getStateRow("op1")!!.revision, "pre 状态保留")
    }

    @Test
    fun replyParseFailureNeverRunsPost() = runBlocking {
        val backing = InMemoryChatStore()
        var preCalls = 0
        var postCalls = 0
        val throwingCodec = object : com.rhodes.privatechat.shared.domain.chat.ModelOutputCodec {
            override fun normalize(raw: String): com.rhodes.privatechat.shared.model.OfflineModeResponse = throw IllegalStateException("parser exploded")
            override fun cleanJson(raw: String): String = throw IllegalStateException("parser exploded")
        }
        val f = fixture(backing = backing, signals = playfulSignals, codecOverride = throwingCodec,
            hooksDecorator = { delegate -> object : PersonaBehaviorHooks {
                override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { preCalls++; return delegate.pre(event) }
                override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { postCalls++; return delegate.post(event) }
            } })
        val responded = send(f)
        assertFalse(responded)
        assertEquals(1, preCalls)
        assertEquals(0, postCalls, "输出解析失败不得执行 post")
        assertTrue(backing.getMessagesSync("sess_1").none { it.type == "ai_json" })
    }

    @Test
    fun replyPersistFailureNeverRunsPostAndKeepsPreState() = runBlocking {
        val backing = InMemoryChatStore()
        var preCalls = 0
        var postCalls = 0
        val f = fixture(backing = backing, signals = playfulSignals,
            hooksDecorator = { delegate -> object : PersonaBehaviorHooks {
                override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { preCalls++; return delegate.pre(event) }
                override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? { postCalls++; return delegate.post(event) }
            } },
            wrapFaulty = { it.failReplyWrite = true })
        val responded = send(f)
        assertFalse(responded)
        assertEquals(1, preCalls)
        assertEquals(0, postCalls, "AI 回复入库失败不得执行 post")
        assertTrue(backing.getMessagesSync("sess_1").none { it.type == "ai_json" })
        val turnId = "private:sess_1:${backing.getMessagesSync("sess_1").first { it.isMe }.id}"
        val rows = decisionRepo.listByTurn("op1", "sess_1", turnId)
        assertEquals(1, rows.size, "仅 pre 决策行")
        assertEquals(DecisionPhase.PRE, rows.single().phase)
        assertEquals(DecisionStatus.APPLIED, rows.single().status)
        assertEquals(2L, stateRepo.getStateRow("op1")!!.revision)
    }

    @Test
    fun postDatabaseFailureDoesNotUndoSavedReply() = runBlocking {
        val backing = InMemoryChatStore()
        val f = fixture(backing = backing, signals = playfulSignals,
            hooksDecorator = { delegate -> object : PersonaBehaviorHooks {
                override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? = delegate.pre(event)
                override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                    // 在 post 真正执行前破坏 behavior_decisions 写入（模拟 post 阶段的 DB 失败/BUSY 不可写），
                    // 已落库的 AI 回复不得被撤销或修改。
                    rawSql(driver, "CREATE TRIGGER fail_decision_insert BEFORE INSERT ON behavior_decisions BEGIN SELECT RAISE(ABORT, 'forced_post_db_failure'); END")
                    return delegate.post(event)
                }
            } })
        val responded = send(f)
        assertTrue(responded, "回复已成功落库，post 失败不得影响聊天结果")
        assertTrue(backing.getMessagesSync("sess_1").any { it.type == "ai_json" }, "已保存的 AI 回复保留")
        assertTrue(f.diagnostics.any { it == "persona_post_database_error" }, "post DB 失败记录安全诊断：${f.diagnostics}")
        // 仅 pre 决策/状态存在
        val turnId = "private:sess_1:${backing.getMessagesSync("sess_1").first { it.isMe }.id}"
        assertEquals(1, decisionRepo.listByTurn("op1", "sess_1", turnId).count { it.phase == DecisionPhase.PRE })
        assertEquals(0, decisionRepo.listByTurn("op1", "sess_1", turnId).count { it.phase == DecisionPhase.POST })
        assertEquals(2L, stateRepo.getStateRow("op1")!!.revision)
        assertTrue(stateRepo.verifyGlobalConsistency("op1", t0) is ReplayOutcome.Ok)
        rawSql(driver, "DROP TRIGGER fail_decision_insert")
    }

    @Test
    fun hookExceptionsDoNotBreakChatAndAreDiagnosedSafely() = runBlocking {
        val backing = InMemoryChatStore()
        val throwingHooks = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? = throw RuntimeException("pre exploded /secret")
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? = throw RuntimeException("post exploded /secret")
        }
        val f = fixture(backing = backing, signals = playfulSignals, hooksDecorator = { throwingHooks })
        val responded = send(f)
        assertTrue(responded)
        assertTrue(backing.getMessagesSync("sess_1").any { it.type == "ai_json" })
        assertTrue(backing.getMessagesSync("sess_1").any { it.isMe })
        assertTrue(f.diagnostics.any { it == "persona_pre_failed:RuntimeException" }, "${f.diagnostics}")
        assertTrue(f.diagnostics.any { it == "persona_post_failed:RuntimeException" }, "${f.diagnostics}")
        assertTrue(f.diagnostics.none { it.contains("/secret") || it.contains("exploded") })
        assertEquals(0L, decisionRepo.countForCharacter("op1"))
        assertNull(stateRepo.getStateRow("op1"))
    }

    @Test
    fun nonCompletedPreOutcomeDoesNotBreakChatAndIsDiagnosedAsOutcomeCode() = runBlocking {
        val backing = InMemoryChatStore()
        val busyHooks = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? =
                BehaviorDecisionCoordinator.Outcome.DatabaseBusy(RuntimeException("busy /secret"))
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? =
                BehaviorDecisionCoordinator.Outcome.DatabaseBusy(RuntimeException("busy /secret"))
        }
        val f = fixture(backing = backing, hooksDecorator = { busyHooks })
        val responded = send(f)
        assertTrue(responded, "pre/post 返回 DatabaseBusy 不得阻断聊天")
        assertTrue(backing.getMessagesSync("sess_1").any { it.type == "ai_json" })
        assertTrue(f.diagnostics.contains("persona_pre_database_busy"), "${f.diagnostics}")
        assertTrue(f.diagnostics.contains("persona_post_database_busy"), "${f.diagnostics}")
        assertTrue(f.diagnostics.none { it.contains("/secret") || it.contains("busy /secret") })
        assertNull(stateRepo.getStateRow("op1"))
    }

    @Test
    fun legacyChatWithPersonaHooksStillRunsLifecycleButPromptUnchangedAndProviderNotCalledInLegacy() = runBlocking {
        val backing = InMemoryChatStore()
        val f = fixture(backing = backing, signals = playfulSignals, v2 = false)
        val responded = send(f)
        assertTrue(responded)
        val system = f.ai.requests.last().messages.first { it.role == "system" }.content
        assertFalse(system.contains("【角色人格倾向"), "Legacy system 不得新增 Persona 段")
        assertFalse(system.contains("【本轮行为决策"))
        assertNull(f.assembler.lastPersonaContext)
        assertEquals(1, Regex("RAW_LEGACY_ALPHA").findAll(system).count())
        // Legacy 下 pre/post 行为生命周期仍按真实调用链执行（不依赖 V2 开关）
        val turnId = "private:sess_1:${backing.getMessagesSync("sess_1").first { it.isMe }.id}"
        assertEquals(2, decisionRepo.listByTurn("op1", "sess_1", turnId).size)
    }

    // ---------- 4. 幂等与重复执行 ----------

    @Test
    fun sameTurnHookInvocationIsIdempotentNoDuplicateStateOrDecision() = runBlocking {
        val backing = InMemoryChatStore()
        val f = fixture(backing = backing, signals = playfulSignals)
        assertTrue(send(f))
        val userMsgId = backing.getMessagesSync("sess_1").first { it.isMe }.id
        val turnId = assertNotNull(backing.getTurnBySource("sess_1", userMsgId)).id
        val stateBefore = stateRepo.getStateRow("op1")!!
        val eventsBefore = stateRepo.getEvents("op1", StateScope.GLOBAL).size
        val rowsBefore = decisionRepo.countForCharacter("op1")
        val event = PersonaTurnEvent(
            characterId = "op1", sessionId = "sess_1", turnId = turnId, phase = DecisionPhase.PRE,
            nowMs = t0 + 1, persistedMessageId = userMsgId.toString(), userText = "你好呀", surface = "private", mode = "online",
        )
        val again = assertNotNull(f.delegate.pre(event))
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "重复 pre 必须幂等：$again")
        assertEquals(stateBefore, stateRepo.getStateRow("op1"))
        assertEquals(eventsBefore, stateRepo.getEvents("op1", StateScope.GLOBAL).size)
        assertEquals(rowsBefore, decisionRepo.countForCharacter("op1"))
        // 重试失败消息后再走 sendMessage(retryMessageId) 不会重复状态
        val postEvent = event.copy(phase = DecisionPhase.POST, persistedMessageId = backing.getMessagesSync("sess_1").first { it.type == "ai_json" }.id.toString())
        val againPost = assertNotNull(f.delegate.post(postEvent))
        assertTrue(againPost is BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
        assertEquals(stateBefore, stateRepo.getStateRow("op1"))
    }

    // ---------- 5. PartiallyCompleted 只使用已生效 Scope ----------

    @Test
    fun partiallyCompletedPreOnlyExposesAppliedScopeInPersonaContext() = runBlocking {
        // 让 session 状态 UPDATE 失败 → InsultBoundary 的 global 建议成功、session 建议失败 → PartiallyCompleted
        rawSql(driver, "CREATE TRIGGER fail_session_update BEFORE UPDATE ON character_session_state BEGIN SELECT RAISE(ABORT, 'forced_session_failure'); END")
        val insult = PersonaSignalProvider {
            listOf(BehaviorSignal(type = SignalTypes.USER_INSULT, confidence = 0.9, source = SignalSources.LLM))
        }
        val hooks = DefaultPersonaBehaviorHooks(coordinator, insult)
        val event = PersonaTurnEvent(
            characterId = "op1", sessionId = "sess_1", turnId = "turn_partial", phase = DecisionPhase.PRE,
            nowMs = t0, persistedMessageId = "msg_partial", userText = "你真是个废物", surface = "private", mode = "online",
        )
        val outcome = assertNotNull(hooks.pre(event))
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.PartiallyCompleted, "实际：$outcome")
        val partial = outcome as BehaviorDecisionCoordinator.Outcome.PartiallyCompleted
        assertEquals(DecisionStatus.PARTIALLY_APPLIED, partial.overallStatus)
        assertEquals(DecisionScope.SESSION, partial.failures.single().scope)
        val globalRow = partial.decisions.single { it.scope == DecisionScope.GLOBAL }
        val sessionRow = partial.decisions.single { it.scope == DecisionScope.SESSION }
        assertEquals(DecisionStatus.APPLIED, globalRow.status)
        assertEquals(DecisionStatus.REJECTED, sessionRow.status)
        assertEquals("database_error", sessionRow.failureReason)
        assertNull(stateRepo.getSessionStateRow("op1", "sess_1"), "Session 失败事务回滚，不虚构 session 状态")

        val ctx = builder.build(PersonaContextRequest(
            characterId = "op1", sessionId = "sess_1", turnId = "turn_partial", phase = DecisionPhase.PRE,
            nowMs = t0, queryText = "你真是个废物", surface = PersonaContextRequest.SURFACE_PRIVATE, mode = "online",
        ))
        assertEquals(1, ctx.behavior.rejectedCount)
        assertEquals(1, ctx.behavior.effectiveDecisions.size)
        assertEquals(DecisionScope.GLOBAL, ctx.behavior.effectiveDecisions.single().scope)
        val rendered = PersonaContextRenderer.renderBehaviorDecision(ctx)
        assertEquals(1, Regex("回应意图：").findAll(rendered).count(), "同一内容只渲染一次（仅使用已生效的 Global Scope）")
        assertTrue(rendered.contains("不是台词"), rendered)
        assertFalse(rendered.contains("database_error"), "rejected 根因不进入 Prompt：$rendered")
        // 状态：只有 global 写入（rev2）；session 无状态/事件
        assertEquals(2L, stateRepo.getStateRow("op1")!!.revision)
        assertEquals(0L, stateRepo.countEvents("op1", StateScope.SESSION, "sess_1"))
        assertTrue(stateRepo.verifyGlobalConsistency("op1", t0) is ReplayOutcome.Ok)
        // 重复 pre 同 turn：已终态 → AlreadyDecided（不重跑 rejected scope）
        val again = hooks.pre(event)
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "实际：$again")
        assertEquals(DecisionStatus.APPLIED, assertNotNull(decisionRepo.getByDecisionId(globalRow.decisionId)).status)
        assertEquals(2L, stateRepo.getStateRow("op1")!!.revision)
    }
}
