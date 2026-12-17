@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.chat.StreamingClient
import com.rhodes.privatechat.shared.domain.chat.group.GroupChatEngine
import com.rhodes.privatechat.shared.domain.chat.group.GroupEngineHarness
import com.rhodes.privatechat.shared.domain.chat.group.TempGroupLifecycle
import com.rhodes.privatechat.shared.domain.chat.group.TempGroupLifecycleService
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
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatSession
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
 * M2-F-03 · 临时群生命周期、session-only Persona 持久化与清理（真实 SQLite + 群聊引擎）。
 */
class TempGroupSessionOnlySqlTest {

    private val t0 = 1_765_929_600_000L
    private lateinit var dir: TempSqliteDir
    private lateinit var driver: app.cash.sqldelight.driver.native.NativeSqliteDriver
    private lateinit var db: RhodesDatabase
    private lateinit var stateRepo: CharacterStateRepository
    private lateinit var decisionRepo: BehaviorDecisionRepository
    private lateinit var coordinator: BehaviorDecisionCoordinator

    @BeforeTest
    fun setUp() {
        dir = TempSqliteDir("m2f03-tempgroup")
        driver = createFileDriver(dir)
        db = RhodesDatabase(driver)
        stateRepo = CharacterStateRepository(db)
        decisionRepo = BehaviorDecisionRepository(db)
        coordinator = BehaviorDecisionCoordinator(db, stateRepo, decisionRepo)
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('amiya','阿米娅','PRIVATE_AMIYA','GROUP_AMIYA','搭档', 20)")
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('blaze','煌','PRIVATE_BLAZE','GROUP_BLAZE','同事', 5)")
    }

    @AfterTest
    fun tearDown() {
        runCatching { driver.close() }
        dir.close()
    }

    private fun insult() = listOf(
        BehaviorSignal(type = SignalTypes.USER_INSULT, confidence = 0.9, source = SignalSources.LLM),
    )

    private fun playful() = listOf(
        BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM),
    )

    private fun request(
        characterId: String = "amiya",
        sessionId: String? = "tmpgroup_t1",
        turnId: String = "tmpgroup:tmpgroup_t1:1",
        phase: String = DecisionPhase.PRE,
        signals: List<BehaviorSignal> = insult(),
        sessionOnly: Boolean = true,
        persistedMessageId: String = "1",
    ) = BehaviorDecisionCoordinator.Request(
        characterId = characterId,
        turnId = turnId,
        phase = phase,
        nowMs = t0,
        persistedMessageId = persistedMessageId,
        sessionId = sessionId,
        rawSignals = signals,
        cause = "temp_group_test",
        sessionOnly = sessionOnly,
    )

    private fun insertSessionRow(id: String, lastTime: Long) {
        rawSql(
            driver,
            "INSERT OR REPLACE INTO chat_sessions(id, operatorId, operatorName, lastMessage, lastTime, mode, isPinned, unreadCount, members, rules, avatarUri, mutedMembers) " +
                "VALUES ('$id','$id','偶遇 · 阿米娅','', $lastTime, 'director', 0, 0, 'amiya,blaze', '相遇场景', '', '')",
        )
    }

    @Test
    fun sessionOnlyWritesOnlyTempSessionStateDecisionAndEvents() = runBlocking {
        val outcome = coordinator.decide(request(sessionId = "tmpgroup_t1", turnId = "tmpgroup:tmpgroup_t1:1"))
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.Completed, "sessionOnly 应成功：$outcome")
        val completed = outcome as BehaviorDecisionCoordinator.Outcome.Completed
        val decision = completed.decisions.single()
        assertEquals(DecisionScope.SESSION, decision.scope)
        assertEquals("tmpgroup_t1", decision.sessionId)
        assertEquals(DecisionStatus.APPLIED, decision.status)
        assertEquals("tmpgroup:tmpgroup_t1:1", decision.turnId)
        assertTrue(decision.proposals.isNotEmpty(), "应记录生效的 session 提案")
        assertTrue(decision.proposals.all { it.facet == "tension" }, "sessionOnly 不得记录 global 提案：${decision.proposals}")
        assertTrue(decision.validation.notes.contains("session_only"), "validation 应标记 session_only：${decision.validation.notes}")
        assertTrue(decision.appliedEventIds.isNotEmpty())
        assertTrue(completed.events.all { it.scope == "session" && it.sessionId == "tmpgroup_t1" })

        // 只写 session state；不得创建/修改 global 状态
        assertNull(stateRepo.getStateRow("amiya"), "临时群不得写 character_state 全局快照")
        val sessionRow = assertNotNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_t1"))
        assertEquals(0.10, sessionRow.tension, 1e-6)
        val events = stateRepo.getEvents("amiya", "session", "tmpgroup_t1")
        assertTrue(events.any { it.decisionId == decision.decisionId && it.kind == "tension_change" })
        assertEquals(events.filter { it.decisionId == decision.decisionId }.map { it.eventId }.toSet(), decision.appliedEventIds.toSet())
        assertTrue(stateRepo.verifySessionConsistency("amiya", "tmpgroup_t1", t0) is ReplayOutcome.Ok)
        val allDecisions = decisionRepo.listByTurn("amiya", "tmpgroup_t1", "tmpgroup:tmpgroup_t1:1")
        assertEquals(listOf(DecisionScope.SESSION), allDecisions.map { it.scope })
        assertEquals(1, decisionRepo.countForCharacter("amiya"))
    }

    @Test
    fun sessionOnlyWithOnlyGlobalProposalsWritesSessionDecisionWithoutAnyState() = runBlocking {
        val r = request(signals = playful(), sessionId = "tmpgroup_t2", turnId = "tmpgroup:tmpgroup_t2:1")
        val outcome = coordinator.decide(r)
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.Completed, "$outcome")
        val d = (outcome as BehaviorDecisionCoordinator.Outcome.Completed).decisions.single()
        assertEquals(DecisionScope.SESSION, d.scope)
        assertEquals(DecisionStatus.APPLIED, d.status)
        assertTrue(d.proposals.isEmpty(), "仅 global 提案的规则在 sessionOnly 下不记录提案：${d.proposals}")
        assertTrue(d.appliedEventIds.isEmpty(), "无 session 变化不应产生事件")
        assertTrue(d.validation.notes.contains("session_only"))
        assertNull(stateRepo.getStateRow("amiya"))
        assertNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_t2"))
        assertTrue(stateRepo.getEvents("amiya", "session", "tmpgroup_t2").isEmpty())

        // 同 turn/phase 重复 → AlreadyDecided，不重复写
        val again = coordinator.decide(r)
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "$again")
        assertEquals(1, decisionRepo.countForCharacter("amiya"))
        assertNull(stateRepo.getStateRow("amiya"))
    }

    @Test
    fun sessionOnlyRequiresSessionIdAndNeverModifiesGlobalOrPrivateSessionData() = runBlocking {
        val invalid = coordinator.decide(request(sessionId = null, sessionOnly = true))
        assertTrue(invalid is BehaviorDecisionCoordinator.Outcome.InvalidRequest)
        assertEquals("SESSION_REQUIRED_FOR_SESSION_ONLY", (invalid as BehaviorDecisionCoordinator.Outcome.InvalidRequest).code)
        assertEquals(0, decisionRepo.countForCharacter("amiya"))
        assertNull(stateRepo.getStateRow("amiya"))

        // 普通私聊轮次写入 global + private session 状态/决策
        val normal = coordinator.decide(
            request(
                sessionId = "session_amiya", turnId = "private:session_amiya:1",
                sessionOnly = false, persistedMessageId = "1",
            ),
        )
        assertTrue(normal is BehaviorDecisionCoordinator.Outcome.Completed, "$normal")
        val globalBefore = assertNotNull(stateRepo.getStateRow("amiya"))
        val globalEventsBefore = stateRepo.getEvents("amiya", "global").size
        val privateSessionBefore = assertNotNull(stateRepo.getSessionStateRow("amiya", "session_amiya"))
        val decisionsBefore = decisionRepo.countForCharacter("amiya")

        // 临时群 session-only 轮次
        val temp = coordinator.decide(
            request(sessionId = "tmpgroup_t3", turnId = "tmpgroup:tmpgroup_t3:1", sessionOnly = true),
        )
        assertTrue(temp is BehaviorDecisionCoordinator.Outcome.Completed, "$temp")

        // 普通 global / private session 完全不受影响
        assertEquals(globalBefore, stateRepo.getStateRow("amiya"))
        assertEquals(globalEventsBefore, stateRepo.getEvents("amiya", "global").size)
        assertEquals(privateSessionBefore, stateRepo.getSessionStateRow("amiya", "session_amiya"))
        assertEquals(decisionsBefore + 1, decisionRepo.countForCharacter("amiya"))
        assertNotNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_t3"))
        assertTrue(stateRepo.verifyGlobalConsistency("amiya", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun cleanupPurgesOnlyEndedOrExpiredTempSessionDataAuditablyAndIdempotently() = runBlocking {
        // 三个临时群：ended（无 chat_sessions 行）、expired（lastTime 超 TTL）、active（lastTime 新鲜）
        for ((sid, turn) in listOf(
            "tmpgroup_ended" to "tmpgroup:tmpgroup_ended:1",
            "tmpgroup_expired" to "tmpgroup:tmpgroup_expired:1",
            "tmpgroup_active" to "tmpgroup:tmpgroup_active:1",
        )) {
            assertTrue(coordinator.decide(request(sessionId = sid, turnId = turn)) is BehaviorDecisionCoordinator.Outcome.Completed)
        }
        // 普通私聊 + global 数据（用于验证 cleanup 的边界）
        assertTrue(
            coordinator.decide(
                request(sessionId = "session_amiya", turnId = "private:session_amiya:1", sessionOnly = false),
            ) is BehaviorDecisionCoordinator.Outcome.Completed,
        )
        insertSessionRow("tmpgroup_active", t0 - 1_000L)
        insertSessionRow("tmpgroup_expired", t0 - TempGroupLifecycle.DEFAULT_TTL_MS - 10_000L)

        val globalBefore = assertNotNull(stateRepo.getStateRow("amiya"))
        val globalEventsBefore = stateRepo.getEvents("amiya", "global").size
        val privateSessionBefore = assertNotNull(stateRepo.getSessionStateRow("amiya", "session_amiya"))
        val privateDecisionsBefore = decisionRepo.listByTurn("amiya", "session_amiya", "private:session_amiya:1")

        val service = TempGroupLifecycleService(db)

        // 非临时群：拒绝且不删除
        val notTemp = service.purgeSessionOnlyData("group_normal", t0)
        assertFalse(notTemp.eligible)
        assertEquals("not_temp_group", notTemp.reason)
        assertFalse(notTemp.deletedAny)
        val privatePurge = service.purgeSessionOnlyData("session_amiya", t0)
        assertFalse(privatePurge.eligible)
        assertEquals("not_temp_group", privatePurge.reason)

        // 活跃临时群：拒绝清理
        val activeTry = service.purgeSessionOnlyData("tmpgroup_active", t0)
        assertFalse(activeTry.eligible)
        assertEquals("session_active", activeTry.reason)
        assertNotNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_active"))

        // 已结束临时群：dry-run 只统计
        val dry = service.purgeSessionOnlyData("tmpgroup_ended", t0, dryRun = true)
        assertTrue(dry.eligible)
        assertEquals(TempGroupLifecycle.STATE_ENDED, dry.state)
        assertEquals("ended", dry.reason)
        assertEquals(1L, dry.countedStateRows)
        assertTrue(dry.countedEventRows > 0 && dry.countedDecisionRows == 1L)
        assertEquals(0L, dry.deletedStateRows)
        assertFalse(dry.globalRowsTouched)
        assertNotNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_ended"), "dry-run 不得删除")

        // 实际清理：仅该 sessionId 的 session rows 被删；审计报告带计数
        val cleanup = service.purgeSessionOnlyData("tmpgroup_ended", t0)
        assertTrue(cleanup.eligible && cleanup.deletedAny)
        assertEquals(dry.countedStateRows, cleanup.deletedStateRows)
        assertEquals(dry.countedEventRows, cleanup.deletedEventRows)
        assertEquals(dry.countedDecisionRows, cleanup.deletedDecisionRows)
        assertTrue(cleanup.auditLine().contains("temp_group_cleanup session=tmpgroup_ended"))
        assertNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_ended"))
        assertTrue(stateRepo.getEvents("amiya", "session", "tmpgroup_ended").isEmpty())
        assertTrue(decisionRepo.listBySession("amiya", "tmpgroup_ended").isEmpty())

        // 幂等重复清理
        val again = service.purgeSessionOnlyData("tmpgroup_ended", t0)
        assertTrue(again.eligible)
        assertFalse(again.deletedAny)
        assertEquals(0L, again.countedStateRows)

        // 全局 / 私聊数据完好
        assertEquals(globalBefore, stateRepo.getStateRow("amiya"))
        assertEquals(globalEventsBefore, stateRepo.getEvents("amiya", "global").size)
        assertEquals(privateSessionBefore, stateRepo.getSessionStateRow("amiya", "session_amiya"))
        assertEquals(privateDecisionsBefore, decisionRepo.listByTurn("amiya", "session_amiya", "private:session_amiya:1"))
        assertTrue(stateRepo.verifyGlobalConsistency("amiya", t0) is ReplayOutcome.Ok)

        // 过期批量扫描：只清 expired，跳过 active
        val sweepDry = service.sweepExpired(t0, dryRun = true)
        assertEquals(listOf("tmpgroup_expired"), sweepDry.cleaned.map { it.sessionId })
        assertEquals(listOf("tmpgroup_active"), sweepDry.skippedActive)
        assertTrue(sweepDry.totalCountedStateRows >= 1L)
        assertEquals(0L, sweepDry.totalDeletedRows)
        assertNotNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_expired"), "sweep dry-run 不删除")

        val sweep = service.sweepExpired(t0)
        assertEquals(listOf("tmpgroup_expired"), sweep.cleaned.map { it.sessionId })
        assertEquals(TempGroupLifecycle.STATE_EXPIRED, sweep.cleaned.single().state)
        assertTrue(sweep.totalDeletedRows >= 1L)
        assertNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_expired"))
        assertTrue(stateRepo.getEvents("amiya", "session", "tmpgroup_expired").isEmpty())
        assertTrue(decisionRepo.listBySession("amiya", "tmpgroup_expired").isEmpty())
        // active 仍保留
        assertNotNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_active"))
        // 再次 sweep 幂等
        val sweepAgain = service.sweepExpired(t0)
        assertTrue(sweepAgain.cleaned.isEmpty())
        // 全局/私聊仍完好
        assertEquals(globalBefore, stateRepo.getStateRow("amiya"))
        assertEquals(privateSessionBefore, stateRepo.getSessionStateRow("amiya", "session_amiya"))
    }

    private class EngineFixture(
        val h: GroupEngineHarness,
        val engine: GroupChatEngine,
        val diagnostics: MutableList<String>,
    )

    private fun engineFixture(groupId: String, lastTime: Long): EngineFixture = runBlocking {
        val h = GroupEngineHarness()
        val members = GroupEngineHarness.defaultOperators()
        h.context.operators = members
        h.extras.operators = members
        val session = ChatSession(
            id = groupId, operatorId = groupId, operatorName = "偶遇 · 阿米娅",
            members = "amiya,blaze", rules = "相遇场景", mode = "director", lastTime = lastTime,
        )
        h.store.seedSession(session)
        h.extras.sessions = listOf(session)
        val diagnostics = mutableListOf<String>()
        val hooks = DefaultPersonaBehaviorHooks(
            coordinator = coordinator,
            signalProvider = PersonaSignalProvider { insult() },
            onDiagnostic = { diagnostics += it },
        )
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
        EngineFixture(h, engine, diagnostics)
    }

    private suspend fun send(f: EngineFixture, groupId: String): Boolean {
        val done = CompletableDeferred<Boolean>()
        val job = f.engine.sendGroupMessage(
            groupId = groupId, groupName = "偶遇 · 阿米娅", text = "你们好", mode = "director",
            onResponseComplete = { done.complete(it) },
        ) ?: return false
        withTimeoutOrNull(20_000L) { job.join() }
        return withTimeoutOrNull(20_000L) { done.await() } == true
    }

    @Test
    fun engineRunsTempGroupPrePostSessionOnlyAndSkipsExpiredWithoutGlobalState() = runBlocking {
        val liveId = "tmpgroup_engine_live"
        val live = engineFixture(liveId, lastTime = 0L)
        assertTrue(send(live, liveId), "临时群聊天应成功")
        val userMsg = live.h.store.getMessagesSync(liveId).first { it.isMe }
        val turnId = assertNotNull(live.h.store.getTurnBySource(liveId, userMsg.id)).id
        assertTrue(live.h.store.getMessagesSync(liveId).any { it.type == "ai_json" })
        for (member in listOf("amiya", "blaze")) {
            val rows = decisionRepo.listByTurn(member, liveId, turnId)
            val pre = rows.single { it.phase == DecisionPhase.PRE }
            val post = rows.single { it.phase == DecisionPhase.POST }
            assertEquals(DecisionScope.SESSION, pre.scope)
            assertEquals(DecisionScope.SESSION, post.scope)
            assertEquals(DecisionStatus.APPLIED, pre.status)
            assertEquals(DecisionStatus.APPLIED, post.status)
            assertTrue(pre.proposals.isNotEmpty() && pre.proposals.all { it.facet == "tension" })
            assertTrue(pre.validation.notes.contains("session_only"))
            assertTrue(pre.appliedEventIds.isNotEmpty())
            assertTrue(post.appliedEventIds.isEmpty(), "post 无信号不产生状态变化")
            assertNull(stateRepo.getStateRow(member), "临时群 pre/post 不得写 global 快照")
            val sessionRow = assertNotNull(stateRepo.getSessionStateRow(member, liveId))
            assertEquals(0.10, sessionRow.tension, 1e-6)
            assertTrue(stateRepo.getEvents(member, "global").isEmpty())
            assertTrue(stateRepo.getEvents(member, "session", liveId).all { it.scope == "session" })
            assertTrue(stateRepo.verifySessionConsistency(member, liveId, live.h.clock.nowMillis()) is ReplayOutcome.Ok)
            assertEquals(setOf(DecisionScope.SESSION), decisionRepo.listBySession(member, liveId).map { it.scope }.toSet())
        }
        assertTrue(live.diagnostics.any { it.contains("group_persona_pre_completed:applied") }, "${live.diagnostics}")
        assertTrue(live.diagnostics.none { it.contains("temp_group_expired") || it.contains("session_only_deferred") })

        // 过期临时群：跳过 pre/post（不写任何 Persona 数据），聊天仍成功
        val expiredId = "tmpgroup_engine_expired"
        val now = live.h.clock.nowMillis()
        val expired = engineFixture(expiredId, lastTime = now - TempGroupLifecycle.DEFAULT_TTL_MS - 10_000L)
        assertTrue(send(expired, expiredId), "过期临时群聊天仍可完成")
        val expiredTurn = assertNotNull(expired.h.store.getTurnBySource(expiredId, expired.h.store.getMessagesSync(expiredId).first { it.isMe }.id)).id
        assertTrue(decisionRepo.listByTurn("amiya", expiredId, expiredTurn).isEmpty())
        assertTrue(decisionRepo.listByTurn("blaze", expiredId, expiredTurn).isEmpty())
        assertNull(stateRepo.getStateRow("amiya"))
        assertNull(stateRepo.getSessionStateRow("amiya", expiredId))
        assertTrue(expired.diagnostics.contains("group_persona_pre_skipped:temp_group_expired"), "${expired.diagnostics}")
        assertTrue(expired.diagnostics.contains("group_persona_post_skipped:temp_group_expired"), "${expired.diagnostics}")
        assertTrue(expired.h.store.getMessagesSync(expiredId).any { it.type == "ai_json" })
    }
}
