package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.data.MessageMaxIdSource
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.context.PersonaBehaviorHooks
import com.rhodes.privatechat.shared.domain.persona.context.PersonaTurnEvent
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.ReplyTurn
import com.rhodes.privatechat.shared.model.ReplyTurnStatus
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.time.TestTimeSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M2-F-04 · regenerate / continue 独立 mutation turn、幂等、恢复与 post 事件。 */
class MutationTurnLifecycleTest {

    private val t0 = 1_765_929_600_000L
    private val aiJson = """{"emotion":"平静","state":"坐着","location":"宿舍","continuity":"继续","segments":[{"type":"dialogue","content":"第一段台词。","speaker":""},{"type":"dialogue","content":"第二段台词。","speaker":""}]}"""

    private class Env(
        val store: InMemoryChatStore,
        val engine: ChatEngine,
        val records: MutableList<PersonaTurnEvent>,
        val requests: MutableList<PromptBuildRequest>,
        val clock: TestChatClock,
        val modelCalls: () -> Int,
        val events: MutableList<EngineEvent>,
    )

    private fun env(
        replies: List<String> = emptyList(),
        clientOverride: StreamingClient? = null,
        extraDelayMs: Long = 0L,
    ): Env = runBlocking {
        val store = InMemoryChatStore()
        val settingsStore = PromptTestSettings()
        val settings = SettingsRepository(settingsStore)
        val clock = TestChatClock().apply { now = t0 }
        val records = mutableListOf<PersonaTurnEvent>()
        val requests = mutableListOf<PromptBuildRequest>()
        val events = mutableListOf<EngineEvent>()
        val fake = FakeAiEngine(replies)
        var calls = 0
        val delegate = clientOverride ?: object : StreamingClient {
            override suspend fun complete(messages: List<AiMessage>, stage: String): String {
                calls++
                if (extraDelayMs > 0) kotlinx.coroutines.delay(extraDelayMs)
                return fake.complete(messages, stage)
            }
        }
        var wrappedCalls = 0
        val counting = object : StreamingClient {
            override suspend fun complete(messages: List<AiMessage>, stage: String): String {
                wrappedCalls++
                return delegate.complete(messages, stage)
            }
        }
        val hooks = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                records += event
                return null
            }
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                records += event
                return null
            }
        }
        val assembler = object : PromptAssembler {
            override suspend fun build(request: PromptBuildRequest): List<AiMessage> {
                requests += request
                return listOf(AiMessage("system", "system"), AiMessage("user", "用户：${request.userContent}"))
            }
        }
        val engine = ChatEngine(
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default),
            store = store,
            allocator = MessageIdAllocator(MessageMaxIdSource { store.blockingMaxId() }, settings),
            settings = settings,
            assembler = assembler,
            aiClient = if (clientOverride != null) counting else counting,
            clock = clock,
            timeSource = TestTimeSource(),
            config = ChatEngineConfig(debounceBeforeAiMillis = 0),
            events = EngineEventSink { events += it },
            personaHooks = hooks,
            onPersonaDiagnostic = { },
        )
        Env(store, engine, records, requests, clock, { wrappedCalls }, events)
    }

    private suspend fun seedStandard(env: Env, turnResponseId: Long? = null) {
        env.store.seedSession(ChatSession(id = "s1", operatorId = "op1", operatorName = "角色"))
        env.store.seedMessage(ChatMessage(id = 2, sessionId = "s1", senderName = "角色", content = aiJson, type = "ai_json", isMe = false))
        env.store.seedDisplayEvent(ChatDisplayEventView(2, 0, 100L))
    }

    private suspend fun await(job: kotlinx.coroutines.Job) {
        assertTrue(withTimeoutOrNull(15_000L) { job.join() } != null, "job 超时")
    }

    @Test
    fun mutationIdentityMetadataRoundTripAndValidation() {
        val meta = MutationTurnIdentity.Meta(
            MutationTurnIdentity.TYPE_REGENERATE, 12L, "private:s1:1", MutationTurnIdentity.contentHash("abc"),
        )
        val encoded = MutationTurnIdentity.encodeMetadata(meta)
        assertEquals(meta, MutationTurnIdentity.parseMetadata(encoded))
        assertEquals("private_regenerate", MutationTurnIdentity.triggerKindFor(MutationTurnIdentity.TYPE_REGENERATE))
        assertEquals("private_continue", MutationTurnIdentity.triggerKindFor(MutationTurnIdentity.TYPE_CONTINUE))
        assertEquals(MutationTurnIdentity.TYPE_CONTINUE, MutationTurnIdentity.operationTypeForTrigger(MutationTurnIdentity.TRIGGER_CONTINUE))
        assertTrue(MutationTurnIdentity.isMutationTrigger(MutationTurnIdentity.TRIGGER_REGENERATE))
        assertFalse(MutationTurnIdentity.isMutationTrigger("manual"))
        assertNull(MutationTurnIdentity.parseMetadata("garbage"))
        assertNull(MutationTurnIdentity.parseMetadata("mutation:v1|bad|1|-|-"))
        assertNull(MutationTurnIdentity.parseMetadata("mutation:v1|regenerate|0|-|-"))
        assertEquals(MutationTurnIdentity.turnId("s1", "regenerate", 2L, "op1"), MutationTurnIdentity.turnId("s1", "regenerate", 2L, "op1"))
        assertTrue(MutationTurnIdentity.isValidOperationId("op_A-1"))
        assertFalse(MutationTurnIdentity.isValidOperationId("bad:op"))
        assertFalse(MutationTurnIdentity.isValidOperationId(""))
        assertEquals(16, MutationTurnIdentity.contentHash("abc").length)
        assertTrue(MutationTurnIdentity.contentHash("abc") != MutationTurnIdentity.contentHash("abd"))
        assertEquals("mutation:v1|continue|2|-|" + MutationTurnIdentity.contentHash("x"), MutationTurnIdentity.encodeMetadata(MutationTurnIdentity.Meta("continue", 2, "", MutationTurnIdentity.contentHash("x"))))
    }

    @Test
    fun regenerateUsesIndependentMutationTurnAndPostUsesMutationIdentity() = runBlocking {
        val env = env(listOf(FakeAiEngine.dialogue("重新生成的版本。")))
        seedStandard(env)
        val opId = "op_regen_1"
        val job = assertNotNull(env.engine.regenerateAiMessage("s1", 2L, opId))
        await(job)
        val turnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_REGENERATE, 2L, opId)
        val turn = assertNotNull(env.store.getTurn(turnId))
        assertEquals(MutationTurnIdentity.TRIGGER_REGENERATE, turn.triggerKind)
        assertEquals(ReplyTurnStatus.SUCCEEDED, turn.status)
        val meta = assertNotNull(MutationTurnIdentity.parseMetadata(turn.autoPlanToken))
        assertEquals(MutationTurnIdentity.TYPE_REGENERATE, meta.operationType)
        assertEquals(2L, meta.sourceReplyId)
        assertEquals(MutationTurnIdentity.contentHash(aiJson), meta.sourceReplyHash)
        val updated = assertNotNull(env.store.getMessageById(2))
        assertTrue(updated.content.contains("重新生成的版本。"))
        assertTrue(env.store.getDisplayEvents("s1").isEmpty())
        assertEquals(1, env.requests.size)
        assertEquals(turnId, env.requests.single().turnId, "mutation prompt 使用独立 mutation turnId")
        assertTrue(env.records.none { it.phase == "pre" }, "regenerate 不重复普通 pre")
        val post = env.records.filter { it.phase == "post" }
        assertEquals(1, post.size)
        assertEquals(turnId, post.single().turnId)
        assertEquals("2", post.single().persistedMessageId)
        assertEquals("private", post.single().surface)
        assertEquals("private_regenerate_post", post.single().cause)
        // 幂等重放同一 operationId：不调用模型、不产生新回复版本
        val job2 = assertNotNull(env.engine.regenerateAiMessage("s1", 2L, opId))
        await(job2)
        assertEquals(1, env.modelCalls(), "重放同一 operationId 不得再次调用模型")
        assertEquals(1, env.store.getMessagesSync("s1").size)
        assertEquals(turnId, env.store.getTurn(turnId)!!.id)
        assertTrue(env.store.getMessageById(2)!!.content.contains("重新生成的版本。"))
    }

    @Test
    fun continueUsesMutationTurnReservesResponseIdAndPostUsesNewReply() = runBlocking {
        val env = env(listOf(FakeAiEngine.dialogue("继续说下去的内容。")))
        seedStandard(env)
        val opId = "op_cont_1"
        val job = assertNotNull(env.engine.continueAiMessage("s1", 2L, opId))
        await(job)
        val turnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_CONTINUE, 2L, opId)
        val turn = assertNotNull(env.store.getTurn(turnId))
        assertEquals(MutationTurnIdentity.TRIGGER_CONTINUE, turn.triggerKind)
        assertEquals(ReplyTurnStatus.SUCCEEDED, turn.status)
        assertEquals(3L, turn.responseMessageId, "继续回复预占并关联 responseMessageId")
        val meta = assertNotNull(MutationTurnIdentity.parseMetadata(turn.autoPlanToken))
        assertEquals(MutationTurnIdentity.TYPE_CONTINUE, meta.operationType)
        assertEquals(2L, meta.sourceReplyId)
        val messages = env.store.getMessagesSync("s1")
        assertEquals(2, messages.size)
        assertEquals(3L, messages.last().id)
        assertEquals("ai_json", messages.last().type)
        assertTrue(messages.last().content.contains("继续说下去的内容。"))
        assertEquals(1, env.requests.size)
        assertEquals(turnId, env.requests.single().turnId)
        assertTrue(env.records.none { it.phase == "pre" }, "continue 不执行普通 pre")
        val post = env.records.filter { it.phase == "post" }
        assertEquals(1, post.size)
        assertEquals(turnId, post.single().turnId)
        assertEquals("3", post.single().persistedMessageId)
        assertEquals("private_continue_post", post.single().cause)
        // 幂等重放：不再调用模型、不再追加消息
        val job2 = assertNotNull(env.engine.continueAiMessage("s1", 2L, opId))
        await(job2)
        assertEquals(1, env.modelCalls())
        assertEquals(2, env.store.getMessagesSync("s1").size)
    }

    @Test
    fun concurrentSameOperationGeneratesAndStoresOnlyOnce() = runBlocking {
        val env = env(listOf(FakeAiEngine.dialogue("并发继续。")), extraDelayMs = 120L)
        seedStandard(env)
        val opId = "op_concurrent_1"
        val j1 = assertNotNull(env.engine.continueAiMessage("s1", 2L, opId))
        val j2 = assertNotNull(env.engine.continueAiMessage("s1", 2L, opId))
        await(j1); await(j2)
        assertEquals(1, env.modelCalls(), "同一 operation 并发只生成一次")
        val messages = env.store.getMessagesSync("s1")
        assertEquals(2, messages.size, "只追加一条继续回复")
        assertEquals(1, messages.count { it.type == "ai_json" && it.id != 2L })
        val turnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_CONTINUE, 2L, opId)
        assertEquals(ReplyTurnStatus.SUCCEEDED, env.store.getTurn(turnId)!!.status)
        assertTrue(env.records.count { it.phase == "post" } >= 1)
    }

    @Test
    fun failedRegenerateMarksMutationTurnFailedAndNeverRunsPost() = runBlocking {
        val env = env(listOf(FakeAiEngine.NARRATION_ONLY_JSON))
        seedStandard(env)
        val opId = "op_regen_fail"
        val job = assertNotNull(env.engine.regenerateAiMessage("s1", 2L, opId))
        await(job)
        val turnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_REGENERATE, 2L, opId)
        val turn = assertNotNull(env.store.getTurn(turnId))
        assertEquals(ReplyTurnStatus.FAILED, turn.status)
        assertEquals(aiJson, env.store.getMessageById(2)!!.content, "失败保留原回复")
        assertNotNull(env.store.getMessagesSync("s1").firstOrNull { it.type == "system" })
        assertTrue(env.records.none { it.phase == "post" }, "回复未成功持久化不得执行 post")
    }

    @Test
    fun resumeMutationTurnRecoversInterruptedRegenerateContinueAndAlreadyReplacedCrash() = runBlocking {
        val env = env(listOf(FakeAiEngine.dialogue("恢复重说。"), FakeAiEngine.dialogue("恢复继续。")))
        seedStandard(env)
        val clockNow = env.clock.now
        // 1) 中断的 regenerate（pending，回复未替换）：恢复时生成并提交
        val regenOp = "op_recover_regen"
        val regenTurnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_REGENERATE, 2L, regenOp)
        env.store.seedTurn(
            ReplyTurn(
                regenTurnId, "s1", "private", MutationTurnIdentity.TRIGGER_REGENERATE, null,
                MutationTurnIdentity.encodeMetadata(MutationTurnIdentity.Meta(MutationTurnIdentity.TYPE_REGENERATE, 2L, "", MutationTurnIdentity.contentHash(aiJson))),
                "online", ReplyTurnStatus.PENDING, 0, 0L, "", 0L, null, "", clockNow, clockNow, 0L,
            ),
        )
        assertEquals(1, env.engine.recoverableMutationTurns(since = 0L, now = clockNow))
        val regenTurn = assertNotNull(env.store.getTurn(regenTurnId))
        assertEquals(ReplyTurnStatus.SUCCEEDED, regenTurn.status)
        assertTrue(env.store.getMessageById(2)!!.content.contains("恢复重说。"))
        assertTrue(env.records.any { it.phase == "post" && it.turnId == regenTurnId && it.persistedMessageId == "2" })

        // 2) 中断的 continue（running 租约过期、无预占）：恢复时只追加一条并完成
        val contOp = "op_recover_cont"
        val contTurnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_CONTINUE, 2L, contOp)
        env.store.seedTurn(
            ReplyTurn(
                contTurnId, "s1", "private", MutationTurnIdentity.TRIGGER_CONTINUE, null,
                MutationTurnIdentity.encodeMetadata(MutationTurnIdentity.Meta(MutationTurnIdentity.TYPE_CONTINUE, 2L, "", MutationTurnIdentity.contentHash(aiJson))),
                "online", ReplyTurnStatus.RUNNING, 1, 0L, "stale-token", clockNow - 1L, null, "", clockNow - 10L, clockNow - 10L, 0L,
            ),
        )
        assertEquals(1, env.engine.recoverableMutationTurns(since = 0L, now = clockNow))
        val contTurn = assertNotNull(env.store.getTurn(contTurnId))
        assertEquals(ReplyTurnStatus.SUCCEEDED, contTurn.status)
        val messagesAfter = env.store.getMessagesSync("s1")
        assertEquals(2, messagesAfter.size)
        assertEquals(contTurn.responseMessageId, messagesAfter.last().id)
        assertTrue(messagesAfter.last().content.contains("恢复继续。"))
        assertTrue(env.records.any { it.phase == "post" && it.turnId == contTurnId && it.persistedMessageId == contTurn.responseMessageId.toString() })
        val callsAfterRecover = env.modelCalls()
        // 再次恢复同一 turn（已 succeeded）：不调用模型、不追加消息
        assertTrue(env.engine.resumeMutationTurn(contTurnId))
        assertEquals(callsAfterRecover, env.modelCalls())
        assertEquals(2, env.store.getMessagesSync("s1").size)

        // 3) 崩溃发生在 regenerate 已替换回复但尚未 complete：恢复时检测哈希变化，不重复生成
        val env2 = env(listOf(FakeAiEngine.dialogue("不应被调用。")))
        env2.store.seedSession(ChatSession(id = "s1", operatorId = "op1", operatorName = "角色"))
        val replacedJson = FakeAiEngine.dialogue("已被替换的内容。")
        env2.store.seedMessage(ChatMessage(id = 2, sessionId = "s1", senderName = "角色", content = replacedJson, type = "ai_json", isMe = false))
        val crashOp = "op_crash_after_replace"
        val crashTurnId = MutationTurnIdentity.turnId("s1", MutationTurnIdentity.TYPE_REGENERATE, 2L, crashOp)
        env2.store.seedTurn(
            ReplyTurn(
                crashTurnId, "s1", "private", MutationTurnIdentity.TRIGGER_REGENERATE, null,
                MutationTurnIdentity.encodeMetadata(MutationTurnIdentity.Meta(MutationTurnIdentity.TYPE_REGENERATE, 2L, "", MutationTurnIdentity.contentHash(aiJson))),
                "online", ReplyTurnStatus.RUNNING, 1, 0L, "stale", 0L, null, "", t0 - 10L, t0 - 10L, 0L,
            ),
        )
        assertTrue(env2.engine.resumeMutationTurn(crashTurnId))
        assertEquals(ReplyTurnStatus.SUCCEEDED, env2.store.getTurn(crashTurnId)!!.status)
        assertEquals(0, env2.modelCalls(), "已替换的崩溃场景不得重复调用模型")
        assertEquals(replacedJson, env2.store.getMessageById(2)!!.content)
        assertTrue(env2.records.any { it.phase == "post" && it.turnId == crashTurnId && it.persistedMessageId == "2" })
    }
}
