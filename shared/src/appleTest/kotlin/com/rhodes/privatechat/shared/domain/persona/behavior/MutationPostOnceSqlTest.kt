@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.chat.ChatEngine
import com.rhodes.privatechat.shared.domain.chat.ChatEngineConfig
import com.rhodes.privatechat.shared.domain.chat.FakeAiEngine
import com.rhodes.privatechat.shared.domain.chat.InMemoryChatStore
import com.rhodes.privatechat.shared.domain.chat.MutationTurnIdentity
import com.rhodes.privatechat.shared.domain.chat.PromptAssembler
import com.rhodes.privatechat.shared.domain.chat.PromptBuildRequest
import com.rhodes.privatechat.shared.domain.chat.TestChatClock
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.data.MessageMaxIdSource
import com.rhodes.privatechat.shared.domain.persona.context.DefaultPersonaBehaviorHooks
import com.rhodes.privatechat.shared.domain.persona.context.PersonaSignalProvider
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.time.TestTimeSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M2-F-04 · mutation post 在真实 SQLite Coordinator 下只生效一次（重复操作/恢复不重复落 Decision/Event）。 */
class MutationPostOnceSqlTest {

    private val t0 = 1_765_929_600_000L
    private val aiJson = """{"emotion":"平静","state":"坐着","location":"宿舍","continuity":"继续","segments":[{"type":"dialogue","content":"第一段台词。","speaker":""}]}"""
    private lateinit var dir: TempSqliteDir
    private lateinit var driver: app.cash.sqldelight.driver.native.NativeSqliteDriver
    private lateinit var db: RhodesDatabase
    private lateinit var stateRepo: CharacterStateRepository
    private lateinit var decisionRepo: BehaviorDecisionRepository
    private lateinit var coordinator: BehaviorDecisionCoordinator

    @BeforeTest
    fun setUp() {
        dir = TempSqliteDir("m2f04-mutation-post")
        driver = createFileDriver(dir)
        db = RhodesDatabase(driver)
        stateRepo = CharacterStateRepository(db)
        decisionRepo = BehaviorDecisionRepository(db)
        coordinator = BehaviorDecisionCoordinator(db, stateRepo, decisionRepo)
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('op1','角色','PRIVATE_RAW','GROUP_RAW','搭档', 20)")
    }

    @AfterTest
    fun tearDown() {
        runCatching { driver.close() }
        dir.close()
    }

    private class Fixture(val store: InMemoryChatStore, val engine: ChatEngine, val clock: TestChatClock)

    private fun fixture(reply: String): Fixture = runBlocking {
        val store = InMemoryChatStore()
        store.seedSession(ChatSession(id = "s1", operatorId = "op1", operatorName = "角色"))
        store.seedMessage(ChatMessage(id = 2, sessionId = "s1", senderName = "角色", content = aiJson, type = "ai_json", isMe = false))
        val settingsStore = PromptTestSettings()
        val settings = SettingsRepository(settingsStore)
        val clock = TestChatClock().apply { now = t0 }
        val hooks = DefaultPersonaBehaviorHooks(coordinator, PersonaSignalProvider.NONE, onDiagnostic = { })
        val assembler = object : PromptAssembler {
            override suspend fun build(request: PromptBuildRequest): List<AiMessage> =
                listOf(AiMessage("system", "system"), AiMessage("user", "用户：${request.userContent}"))
        }
        val engine = ChatEngine(
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default),
            store = store,
            allocator = MessageIdAllocator(MessageMaxIdSource { store.blockingMaxId() }, settings),
            settings = settings,
            assembler = assembler,
            aiClient = FakeAiEngine(listOf(reply)),
            clock = clock,
            timeSource = TestTimeSource(),
            config = ChatEngineConfig(debounceBeforeAiMillis = 0),
            personaHooks = hooks,
        )
        Fixture(store, engine, clock)
    }

    private suspend fun await(job: kotlinx.coroutines.Job) {
        assertTrue(withTimeoutOrNull(15_000L) { job.join() } != null)
    }

    @Test
    fun regeneratePostPersistsOnceAndReplayOrResumeDoesNotDuplicateDecisionOrState() = runBlocking {
        val f = fixture(FakeAiEngine.dialogue("重说结果。"))
        val opId = "op_post_once_regen"
        await(assertNotNull(f.engine.regenerateAiMessage("s1", 2L, opId)))
        val turnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_REGENERATE, 2L, opId)
        val posts = decisionRepo.listByTurn("op1", "s1", turnId).filter { it.phase == DecisionPhase.POST }
        assertEquals(1, posts.size, "regenerate 成功只产生一条 mutation POST 决策")
        val post = posts.single()
        assertEquals(DecisionStatus.APPLIED, post.status)
        assertTrue(post.validation.notes.contains("session_only").not())
        val decisionsBefore = decisionRepo.countForCharacter("op1")
        val stateBefore = stateRepo.getStateRow("op1")
        val eventsBefore = stateRepo.getEvents("op1", "global").size
        // 重复同一 operationId：幂等重放再次调用 post hook，但 Coordinator AlreadyDecided 不重复写
        await(assertNotNull(f.engine.regenerateAiMessage("s1", 2L, opId)))
        // 已 succeeded 的 turn 再走恢复路径：同样只补 post（AlreadyDecided）
        assertTrue(f.engine.resumeMutationTurn(turnId))
        assertEquals(decisionsBefore, decisionRepo.countForCharacter("op1"), "post 不得重复落决策")
        assertEquals(1, decisionRepo.listByTurn("op1", "s1", turnId).count { it.phase == DecisionPhase.POST })
        assertEquals(stateBefore, stateRepo.getStateRow("op1"))
        assertEquals(eventsBefore, stateRepo.getEvents("op1", "global").size)
        assertTrue(stateRepo.getStateRow("op1") == null || stateRepo.verifyGlobalConsistency("op1", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun continuePostPersistsOnceAndReplayOrResumeDoesNotDuplicateDecisionOrReply() = runBlocking {
        val f = fixture(FakeAiEngine.dialogue("续写结果。"))
        val opId = "op_post_once_cont"
        await(assertNotNull(f.engine.continueAiMessage("s1", 2L, opId)))
        val turnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_CONTINUE, 2L, opId)
        val turn = assertNotNull(f.store.getTurn(turnId))
        val replyId = assertNotNull(turn.responseMessageId)
        val posts = decisionRepo.listByTurn("op1", "s1", turnId).filter { it.phase == DecisionPhase.POST }
        assertEquals(1, posts.size)
        assertEquals(DecisionStatus.APPLIED, posts.single().status)
        val messagesAfterFirst = f.store.getMessagesSync("s1").size
        assertEquals(2, messagesAfterFirst)
        val decisionsBefore = decisionRepo.countForCharacter("op1")
        val stateBefore = stateRepo.getStateRow("op1")
        // 重放同一 operationId
        await(assertNotNull(f.engine.continueAiMessage("s1", 2L, opId)))
        assertTrue(f.engine.resumeMutationTurn(turnId))
        assertEquals(messagesAfterFirst, f.store.getMessagesSync("s1").size, "重放/恢复不得追加第二条继续回复")
        assertEquals(decisionsBefore, decisionRepo.countForCharacter("op1"), "post 不得重复落决策")
        assertEquals(1, decisionRepo.listByTurn("op1", "s1", turnId).count { it.phase == DecisionPhase.POST })
        assertEquals(stateBefore, stateRepo.getStateRow("op1"))
        assertEquals(replyId, f.store.getTurn(turnId)!!.responseMessageId)
        assertTrue(stateRepo.getStateRow("op1") == null || stateRepo.verifyGlobalConsistency("op1", t0) is ReplayOutcome.Ok)
    }
}
