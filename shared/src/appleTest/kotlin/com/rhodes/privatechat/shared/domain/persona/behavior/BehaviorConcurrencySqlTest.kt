package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionRepository
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.EventKinds
import com.rhodes.privatechat.shared.domain.persona.state.EventPhase
import com.rhodes.privatechat.shared.domain.persona.state.HookedSqlDriver
import com.rhodes.privatechat.shared.domain.persona.state.RecordingSqliteErrorClassifier
import com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome
import com.rhodes.privatechat.shared.domain.persona.state.StateScope
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.onWorker
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import com.rhodes.privatechat.shared.domain.persona.state.runConcurrentTest
import com.rhodes.privatechat.shared.db.SqliteLockKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M2-D · Behavior Decision 真实多连接并发测试（两个 NativeSqliteDriver 指向同一 SQLite 文件）。
 *
 * 方式与 M2-C 相同：HookedSqlDriver 在指定写语句执行前发信号并阻塞（确定性交错，不靠 sleep 猜测），
 * 超时 60s，finally 关闭连接并清理临时目录。
 * 预期规律：连接 A 先读后写、期间连接 B 提交 → A 的写升级遇 SQLITE_BUSY_SNAPSHOT → Repository 回滚 →
 * 重试重读 → dedupe 命中 / 重新应用；决策插入钩子检测唯一键冲突 → 状态/事件事务整体回滚。
 */
class BehaviorConcurrencySqlTest {

    private val t0 = 1_765_929_600_000L

    private class PauseGate(private val predicate: (String) -> Boolean) {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private var used = false
        fun attach(hooked: HookedSqlDriver) {
            hooked.beforeExecute = { sql ->
                if (!used && predicate(sql)) {
                    used = true
                    reached.complete(Unit)
                    runBlocking { release.await() }
                }
            }
        }
    }

    private class Conn(
        val driver: app.cash.sqldelight.driver.native.NativeSqliteDriver,
        val hooked: HookedSqlDriver,
        val db: RhodesDatabase,
        val recorder: RecordingSqliteErrorClassifier,
        val stateRepo: CharacterStateRepository,
        val decisionRepo: BehaviorDecisionRepository,
        val coordinator: BehaviorDecisionCoordinator,
    )

    private fun openConn(dir: TempSqliteDir, tag: String): Conn {
        val driver = createFileDriver(dir)
        val hooked = HookedSqlDriver(driver)
        val db = RhodesDatabase(hooked)
        val recorder = RecordingSqliteErrorClassifier()
        var evN = 0
        val stateRepo = CharacterStateRepository(db, recorder) { "evt_${tag}_${++evN}" }
        val decisionRepo = BehaviorDecisionRepository(db)
        var decN = 0
        val coordinator = BehaviorDecisionCoordinator(
            db = db, stateRepository = stateRepo, decisionRepository = decisionRepo,
            engine = BehaviorEngine(), resolver = CharacterDefinitionResolver(db),
            decisionIdGenerator = { "dec_${tag}_${++decN}" },
        )
        return Conn(driver, hooked, db, recorder, stateRepo, decisionRepo, coordinator)
    }

    private fun <T> withTwoConns(block: (TempSqliteDir, Conn, Conn, Conn) -> T): T {
        val dir = TempSqliteDir("m2d-cc")
        val setup = openConn(dir, "setup")
        try {
            rawSql(setup.driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('c1','角色','原始人设  ','群原文','friend', 77)")
            // 预置全局状态（rev1 + init 事件）：使被测连接的事务在挂起点之前只做「读」，
            // 从而真实复现「先读 → 另一连接提交 → 原事务写升级 BUSY_SNAPSHOT」交错（bootstrap 写入不属于被测交错）
            val initRes = setup.stateRepo.initialize("c1", t0)
            assertTrue(initRes is CharacterStateRepository.InitStateResult.Initialized, "seed state failed: $initRes")
            val profile = """{"schema_version":1,"identity":{"role":"档案员"},"core_traits":[{"id":"warmth","level":0.9}]}"""
            val def = CharacterDefinitionRepository(setup.db).createVersion("c1", profile, nowMs = t0, activate = true)
            assertTrue(def is CharacterDefinitionRepository.CreateResult.Created, "seed definition failed: $def")
            val a = openConn(dir, "a")
            val b = openConn(dir, "b")
            try {
                return block(dir, setup, a, b)
            } finally {
                runCatching { a.driver.close() }
                runCatching { b.driver.close() }
            }
        } finally {
            runCatching { setup.driver.close() }
            dir.close()
        }
    }

    private fun request(
        turnId: String,
        phase: String = DecisionPhase.PRE,
        signals: List<BehaviorSignal> = emptyList(),
        sessionId: String? = null,
        requestedDecisionId: String? = null,
        persistedMessageId: String = "msg_$turnId",
        semanticLayerStatus: String = SemanticLayerStatus.OK,
    ) = BehaviorDecisionCoordinator.Request(
        characterId = "c1", turnId = turnId, phase = phase, nowMs = t0, persistedMessageId = persistedMessageId,
        sessionId = sessionId, rawSignals = signals, semanticLayerStatus = semanticLayerStatus, requestedDecisionId = requestedDecisionId,
    )

    private fun sig(type: String, conf: Double = 0.85) = BehaviorSignal(type = type, confidence = conf, source = SignalSources.LLM)

    private fun isGuardedGlobal(sql: String) = sql.contains("UPDATE character_state SET") && sql.contains("emotion_json")
    private fun isInsertDecision(sql: String) = sql.contains("INSERT INTO behavior_decisions")

    @Test
    fun twoConnectionsInsertSameDecisionIdConcurrently() = withTwoConns { _, _, a, b ->
        val gate = PauseGate(::isInsertDecision)
        gate.attach(a.hooked)
        val recA = BehaviorDecisionRecord(
            decisionId = "dec_same", characterId = "c1", sessionId = "", turnId = "turnA", phase = DecisionPhase.PRE,
            scope = DecisionScope.GLOBAL, origin = DecisionOrigin.RULE, status = DecisionStatus.PROPOSED, inputRevision = 0L,
            content = BehaviorWhitelist.NEUTRAL, confidence = 0.0, ruleHits = emptyList(), proposals = emptyList(),
            validation = DecisionValidationSummary(), appliedEventIds = emptyList(), failureReason = "", createdAt = t0, updatedAt = t0,
        )
        var resA: BehaviorDecisionRepository.InsertResult? = null
        var resB: BehaviorDecisionRepository.InsertResult? = null
        runConcurrentTest {
            val jobA = onWorker { resA = a.decisionRepo.createProposed(recA) }
            gate.reached.await()
            resB = b.decisionRepo.createProposed(recA.copy(turnId = "turnB"))
            gate.release.complete(Unit)
            jobA.await()
        }
        assertTrue(resB is BehaviorDecisionRepository.InsertResult.Inserted, "B 先提交：$resB")
        val dup = resA as BehaviorDecisionRepository.InsertResult.Duplicate
        assertEquals("turnB", dup.existing.turnId, "A 检测到已存在并返回既有行")
        assertEquals(1L, a.decisionRepo.countForCharacter("c1"))
        assertEquals("turnB", b.decisionRepo.getByDecisionId("dec_same")!!.turnId)
    }

    @Test
    fun concurrentSamePreDecisionIsAppliedOnceAndOtherConnectionGetsAlreadyDecided() = withTwoConns { _, setup, a, b ->
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        // 两连接使用相同 requestedDecisionId 与相同 turn
        val req = request("turn1", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), requestedDecisionId = "dec_same")
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outB: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            val jobA = onWorker { outA = a.coordinator.decide(req) }
            gate.reached.await()
            outB = b.coordinator.decide(req)
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedB = (outB as? BehaviorDecisionCoordinator.Outcome.Completed) ?: error("B=$outB seenB=${b.recorder.seen}")
        assertEquals(DecisionStatus.APPLIED, completedB.decisions.single().status)
        assertEquals("dec_same", completedB.decisions.single().decisionId)
        // M2-D-Review-01：A 第一次尝试 BUSY（BUSY_SNAPSHOT）→ 置 maxAttempts=1 立即返回 → Coordinator 重算前发现既有决策 → AlreadyDecided
        assertEquals(listOf(SqliteLockKind.BUSY), a.recorder.seen)
        val decidedA = (outA as? BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
            ?: error("A=$outA seenA=${a.recorder.seen}")
        assertEquals(listOf("dec_same"), decidedA.decisions.map { it.decisionId })
        // 数据库：只有一次状态应用、一条决策、关联事件完整
        val row = setup.stateRepo.getStateRow("c1")!!
        assertEquals(2L, row.revision, "init(rev1) + 一次应用(rev2)")
        assertEquals(0.75, row.socialBattery, 1e-9)
        assertEquals(1, row.emotion.size)
        val events = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        assertEquals(listOf(EventKinds.INIT, EventKinds.EMOTION_CHANGE, EventKinds.SOCIAL_BATTERY_CHANGE), events.map { it.kind })
        val appliedEvents = events.filter { it.decisionId == "dec_same" }
        assertEquals(2, appliedEvents.size)
        assertEquals(appliedEvents.map { it.eventId }, completedB.decisions.single().appliedEventIds)
        assertEquals(1L, setup.decisionRepo.countForCharacter("c1"))
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun concurrentSameTurnPhaseWithoutSharedDecisionIdStillAppliesOnce() = withTwoConns { _, setup, a, b ->
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        val req = request("turnX", signals = listOf(sig(SignalTypes.USER_AFFECTION, 0.87)))
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outB: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            val jobA = onWorker { outA = a.coordinator.decide(req) }
            gate.reached.await()
            outB = b.coordinator.decide(req)
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedB = outB as BehaviorDecisionCoordinator.Outcome.Completed
        val decidedA = outA as BehaviorDecisionCoordinator.Outcome.AlreadyDecided
        assertEquals(completedB.decisions.single().decisionId, decidedA.decisions.single().decisionId, "A 返回 B 的既有决策")
        assertEquals(1L, setup.decisionRepo.countForCharacter("c1"), "同 turn/phase 只允许一条决策")
        val row = setup.stateRepo.getStateRow("c1")!!
        assertEquals(2L, row.revision)
        // affection：joy ABSOLUTE 0.4 被步长裁剪（base 0 → +0.35），social +0.05 → 0.85
        assertEquals(0.35, row.emotion.single().intensity, 1e-9)
        assertEquals("joy", row.emotion.single().type)
        assertEquals(0.85, row.socialBattery, 1e-9)
        assertEquals(3L, setup.stateRepo.countEvents("c1", StateScope.GLOBAL))
        assertEquals(listOf(SqliteLockKind.BUSY), a.recorder.seen)
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun concurrentSameTurnPhaseDifferentSignalsWinnerDeterminesDecision() = withTwoConns { _, setup, a, b ->
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outB: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            val jobA = onWorker { outA = a.coordinator.decide(request("turnR", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)))) }
            gate.reached.await()
            outB = b.coordinator.decide(request("turnR", signals = listOf(sig(SignalTypes.USER_AFFECTION, 0.9))))
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedB = outB as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals("warm", completedB.decisions.single().content.interactionStyle)
        val decidedA = outA as BehaviorDecisionCoordinator.Outcome.AlreadyDecided
        assertEquals("warm", decidedA.decisions.single().content.interactionStyle, "A 必须看到胜出方的决策")
        // 只有 B 的状态效果：joy 0.35（裁剪）、social 0.85；不得出现 A 的 anger / social -0.05
        val row = setup.stateRepo.getStateRow("c1")!!
        assertEquals("joy", row.emotion.single().type)
        assertEquals(0.85, row.socialBattery, 1e-9)
        assertEquals(2L, row.revision)
        assertTrue(setup.stateRepo.getEvents("c1", StateScope.GLOBAL).none { it.decisionId == "dec_a_1" })
        assertEquals(1L, setup.decisionRepo.countForCharacter("c1"))
    }

    @Test
    fun concurrentDifferentTurnsBothDecisionsAppliedWithoutLostUpdate() = withTwoConns { _, setup, a, b ->
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outB: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            // A: playful → joy DELTA +0.10（global）
            val jobA = onWorker { outA = a.coordinator.decide(request("turnA", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8)))) }
            gate.reached.await()
            // B: distress → calm ABSOLUTE 0.25（global）
            outB = b.coordinator.decide(request("turnB", signals = listOf(sig(SignalTypes.USER_DISTRESS, 0.8))))
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedA = outA as BehaviorDecisionCoordinator.Outcome.Completed
        val completedB = outB as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionStatus.APPLIED, completedA.overallStatus)
        assertEquals(DecisionStatus.APPLIED, completedB.overallStatus)
        assertEquals(listOf(SqliteLockKind.BUSY), a.recorder.seen)
        val decA = completedA.decisions.single()
        val decB = completedB.decisions.single()
        assertTrue(decA.decisionId != decB.decisionId)
        // 状态：rev1 init + rev2 B + rev3 A（无丢失更新）
        val row = setup.stateRepo.getStateRow("c1")!!
        assertEquals(3L, row.revision)
        val byType = row.emotion.associate { it.type to it.intensity }
        assertEquals(setOf("joy", "calm"), byType.keys)
        assertEquals(0.10, byType.getValue("joy"), 1e-9)
        assertEquals(0.25, byType.getValue("calm"), 1e-9)
        // 两个决策各自关联自己 turn 的事件
        val events = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        val evA = events.filter { it.decisionId == decA.decisionId }
        val evB = events.filter { it.decisionId == decB.decisionId }
        assertEquals(listOf(EventKinds.EMOTION_CHANGE), evA.map { it.kind })
        assertEquals("turnA", evA.single().turnId)
        assertEquals(listOf(EventKinds.EMOTION_CHANGE), evB.map { it.kind })
        assertEquals("turnB", evB.single().turnId)
        assertEquals(evA.map { it.eventId }, decA.appliedEventIds)
        assertEquals(evB.map { it.eventId }, decB.appliedEventIds)
        assertEquals(2L, setup.decisionRepo.countForCharacter("c1"))
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun concurrentSessionScopedSameDecisionProducesSingleGlobalAndSingleSessionDecision() = withTwoConns { _, setup, a, b ->
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        val req = request("turnS", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), sessionId = "s1")
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outB: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            val jobA = onWorker { outA = a.coordinator.decide(req) }
            gate.reached.await()
            outB = b.coordinator.decide(req)
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedB = outB as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(2, completedB.decisions.size)
        val decidedA = outA as BehaviorDecisionCoordinator.Outcome.AlreadyDecided
        assertTrue(decidedA.decisions.isNotEmpty())
        // 总共 2 条决策（1 global + 1 session），无 A 的重复行
        assertEquals(2L, setup.decisionRepo.countForCharacter("c1"))
        assertEquals(1, setup.decisionRepo.listByTurn("c1", "s1", "turnS").count { it.scope == DecisionScope.GLOBAL })
        assertEquals(1, setup.decisionRepo.listByTurn("c1", "s1", "turnS").count { it.scope == DecisionScope.SESSION })
        // 状态各应用一次
        assertEquals(2L, setup.stateRepo.getStateRow("c1")!!.revision)
        assertEquals(0.75, setup.stateRepo.getStateRow("c1")!!.socialBattery, 1e-9)
        val sess = setup.stateRepo.getSessionStateRow("c1", "s1")!!
        assertEquals(2L, sess.revision)
        assertEquals(0.10, sess.tension, 1e-9)
        assertEquals(3L, setup.stateRepo.countEvents("c1", StateScope.GLOBAL))
        assertEquals(2L, setup.stateRepo.countEvents("c1", StateScope.SESSION, "s1"))
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        assertTrue(setup.stateRepo.verifySessionConsistency("c1", "s1", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun multiScopeDecisionConcurrentWithOtherConnectionGlobalApplyKeepsBothScopesConsistent() = withTwoConns { _, setup, a, b ->
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outB: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            // A: turnA + session s1 + insult → global（anger/social）+ session（tension）
            val jobA = onWorker { outA = a.coordinator.decide(request("turnA", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), sessionId = "s1")) }
            gate.reached.await()
            // B: turnB + affection（global only）
            outB = b.coordinator.decide(request("turnB", signals = listOf(sig(SignalTypes.USER_AFFECTION, 0.9))))
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedA = outA as BehaviorDecisionCoordinator.Outcome.Completed
        val completedB = outB as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionStatus.APPLIED, completedA.overallStatus)
        assertEquals(2, completedA.decisions.size, "A 拆成 global + session 两个决策行")
        assertEquals(1, completedB.decisions.size)
        val aGlobal = completedA.decisions.first { it.scope == DecisionScope.GLOBAL }
        val aSession = completedA.decisions.first { it.scope == DecisionScope.SESSION }
        val bGlobal = completedB.decisions.single()
        assertEquals(3L, setup.decisionRepo.countForCharacter("c1"))
        // global 状态：init rev1 → B rev2 → A rev3
        val row = setup.stateRepo.getStateRow("c1")!!
        assertEquals(3L, row.revision)
        val byType = row.emotion.associate { it.type to it.intensity }
        assertEquals(0.35, byType.getValue("joy"), 1e-9)
        assertTrue(byType.containsKey("anger"))
        // social：B +0.05 = 0.85，A -0.05 = 0.80
        assertEquals(0.80, row.socialBattery, 1e-9)
        // session：init rev1 + A tension rev2 = 0.10
        val sess = setup.stateRepo.getSessionStateRow("c1", "s1")!!
        assertEquals(2L, sess.revision)
        assertEquals(0.10, sess.tension, 1e-9)
        // 事件归属正确
        val gEvents = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        assertEquals(gEvents.filter { it.decisionId == aGlobal.decisionId }.map { it.eventId }, aGlobal.appliedEventIds)
        assertEquals(gEvents.filter { it.decisionId == bGlobal.decisionId }.map { it.eventId }, bGlobal.appliedEventIds)
        val sEvents = setup.stateRepo.getEvents("c1", StateScope.SESSION, "s1")
        assertEquals(sEvents.filter { it.decisionId == aSession.decisionId }.map { it.eventId }, aSession.appliedEventIds)
        assertEquals(listOf(EventKinds.TENSION_CHANGE), sEvents.filter { it.decisionId == aSession.decisionId }.map { it.kind })
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        assertTrue(setup.stateRepo.verifySessionConsistency("c1", "s1", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun decisionInsertFailureOnSecondConnectionRollsBackItsStateAndEvents() = withTwoConns { _, setup, a, b ->
        // A 先用 dec_fixed 完成 turnA
        val first = a.coordinator.decide(
            request("turnA", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8)), requestedDecisionId = "dec_fixed"),
        ) as BehaviorDecisionCoordinator.Outcome.Completed
        val rowA = setup.stateRepo.getStateRow("c1")!!
        val eventsA = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        assertEquals(2L, rowA.revision)
        assertEquals(2, eventsA.size)

        // 连接 B 在另一个 turn 复用 dec_fixed：状态 UPDATE + 事件插入成功后决策插入钩子失败 → 整事务回滚
        val dup = b.coordinator.decide(
            request("turnB", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), requestedDecisionId = "dec_fixed"),
        )
        assertTrue(dup is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "实际 $dup")
        assertEquals(listOf("dec_fixed"), (dup as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.map { it.decisionId })
        assertEquals(rowA, setup.stateRepo.getStateRow("c1"), "B 的状态修改必须随事务回滚")
        assertEquals(eventsA, setup.stateRepo.getEvents("c1", StateScope.GLOBAL), "B 不得留下事件")
        assertEquals(first.decisions.single(), setup.decisionRepo.getByDecisionId("dec_fixed"))
        assertEquals(1L, setup.decisionRepo.countForCharacter("c1"))
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun eventInsertFailureRollsBackStateAndLeavesOnlyRejectedDecision() {
        // 事务一致性（单连接触发 ABORT）：事件插入失败 → 状态/决策同事务回滚 → 只留独立 rejected 决策行
        val dir = TempSqliteDir("m2d-tx")
        val conn = openConn(dir, "tx")
        try {
            rawSql(conn.driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('c1','角色','原文','群','friend',1)")
            rawSql(conn.driver, "CREATE TRIGGER fail_emotion BEFORE INSERT ON character_state_events WHEN NEW.kind = 'emotion_change' BEGIN SELECT RAISE(ABORT, 'forced'); END")
            val out = conn.coordinator.decide(request("turnT", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9))))
            assertTrue(out is BehaviorDecisionCoordinator.Outcome.DatabaseError, "实际 $out")
            assertEquals(null, conn.stateRepo.getStateRow("c1"), "状态事务整体回滚")
            assertEquals(0L, conn.stateRepo.countEvents("c1", StateScope.GLOBAL))
            val decision = conn.decisionRepo.getByTurnPhaseScope("c1", "", "turnT", DecisionPhase.PRE, DecisionScope.GLOBAL)!!
            assertEquals(DecisionStatus.REJECTED, decision.status)
            assertEquals("database_error", decision.failureReason)
            assertTrue(decision.appliedEventIds.isEmpty())
        } finally {
            runCatching { conn.driver.close() }
            dir.close()
        }
    }

    @Test
    fun sameTurnPostLifecycleConcurrentWithOtherConnectionPreIsIndependent() = withTwoConns { _, setup, a, b ->
        // pre 先完成（B），然后 post 与另一连接 new pre（A，不同 turn）并发：phase 独立，互不覆盖
        val pre = b.coordinator.decide(request("turnP", phase = DecisionPhase.PRE, persistedMessageId = "u1", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(pre is BehaviorDecisionCoordinator.Outcome.Completed)
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outPost: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            val jobA = onWorker { outA = a.coordinator.decide(request("turnOther", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8)))) }
            gate.reached.await()
            outPost = b.coordinator.decide(request("turnP", phase = DecisionPhase.POST, persistedMessageId = "r1", signals = listOf(sig(SignalTypes.USER_APOLOGY, 0.9))))
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedPost = outPost as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionPhase.POST, completedPost.decisions.single().phase)
        val completedA = outA as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionPhase.PRE, completedA.decisions.single().phase)
        // turnP 有 pre 与 post 两条独立决策；turnOther 一条 → 共 3 条
        assertEquals(3L, setup.decisionRepo.countForCharacter("c1"))
        assertEquals(2, setup.decisionRepo.listByTurn("c1", "", "turnP").size)
        assertTrue(setup.decisionRepo.listByTurn("c1", "", "turnP").all { it.status == DecisionStatus.APPLIED })
        // 事件 phase 归属
        val events = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        val postEvents = events.filter { it.decisionId == completedPost.decisions.single().decisionId }
        assertTrue(postEvents.isNotEmpty() && postEvents.all { it.phase == EventPhase.POST })
        val aEvents = events.filter { it.decisionId == completedA.decisions.single().decisionId }
        assertTrue(aEvents.isNotEmpty() && aEvents.all { it.phase == EventPhase.PRE && it.turnId == "turnOther" })
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }
}
