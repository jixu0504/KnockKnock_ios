package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.db.SqliteLockKind
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.state.CharacterState
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.EventKinds
import com.rhodes.privatechat.shared.domain.persona.state.EventPhase
import com.rhodes.privatechat.shared.domain.persona.state.HookedSqlDriver
import com.rhodes.privatechat.shared.domain.persona.state.RecordingSqliteErrorClassifier
import com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome
import com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest
import com.rhodes.privatechat.shared.domain.persona.state.StateScope
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.onWorker
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import com.rhodes.privatechat.shared.domain.persona.state.runConcurrentTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * M2-D-Review-01 · BehaviorDecision 完整重算与双 Scope 一致性专项审计测试（真实多连接）。
 *
 * 覆盖：
 * - A：状态变化导致规则命中改变 → Coordinator 重算重新执行 BehaviorEngine（而非复用旧 Draft），最终决策与最终状态/事件一致。
 * - B：状态变化但规则命中不变 → 重算后仍可应用仍有效的建议；inputRevision 更新为最新读取 revision。
 * - C：重算耗尽（连续两次真实 BUSY_SNAPSHOT）→ 明确失败、rejected 决策、无部分状态/事件、幂等后续。
 * - D：相同 Logical Decision 并发竞争 → 仅一次生效，另一方 AlreadyDecided（不再走旧 Draft 的应用）。
 * - E（并入 A/B）：BUSY 路径下 BehaviorEngine.evaluate 被实际重复调用（探针规则计数）与分类器记录 [BUSY]。
 * - 双 Scope 部分成功：Global 成功 + Session 失败；Global 失败 + Session 成功；同一 turn 重放幂等；两个 Scope 并发写入。
 */
class BehaviorRecomputeAuditTest {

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

    private class QueueGate(private val predicate: (String) -> Boolean, count: Int) {
        val gates: List<Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>> = (0 until count).map { CompletableDeferred<Unit>() to CompletableDeferred<Unit>() }
        private var idx = 0
        fun attach(hooked: HookedSqlDriver) {
            hooked.beforeExecute = { sql ->
                if (predicate(sql) && idx < gates.size) {
                    val g = gates[idx++]
                    g.first.complete(Unit)
                    runBlocking { g.second.await() }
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

    private fun openConn(dir: TempSqliteDir, tag: String, registry: BehaviorRuleRegistry = BehaviorRuleRegistry.builtIn()): Conn {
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
            engine = BehaviorEngine(registry), resolver = CharacterDefinitionResolver(db),
            decisionIdGenerator = { "dec_${tag}_${++decN}" },
        )
        return Conn(driver, hooked, db, recorder, stateRepo, decisionRepo, coordinator)
    }

    private fun <T> withTwoConns(
        registryA: BehaviorRuleRegistry = BehaviorRuleRegistry.builtIn(),
        block: (TempSqliteDir, Conn, Conn, Conn) -> T,
    ): T {
        val dir = TempSqliteDir("m2dr-cc")
        val setup = openConn(dir, "setup")
        try {
            rawSql(setup.driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('c1','角色','原始人设  ','群原文','friend', 77)")
            val a = openConn(dir, "a", registryA)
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
        signals: List<BehaviorSignal> = emptyList(),
        sessionId: String? = null,
        requestedDecisionId: String? = null,
        phase: String = DecisionPhase.PRE,
        persistedMessageId: String = "msg_$turnId",
    ) = BehaviorDecisionCoordinator.Request(
        characterId = "c1", turnId = turnId, phase = phase, nowMs = t0, persistedMessageId = persistedMessageId,
        sessionId = sessionId, rawSignals = signals, requestedDecisionId = requestedDecisionId,
    )

    private fun sig(type: String, conf: Double = 0.85) = BehaviorSignal(type = type, confidence = conf, source = SignalSources.LLM)
    private fun isGuardedGlobal(sql: String) = sql.contains("UPDATE character_state SET") && sql.contains("emotion_json")

    private fun probeRule(counter: () -> Unit): BehaviorRule = object : BehaviorRule {
        override val id = "audit_probe"
        override val version = 1
        override val priority = 1
        override val allowedFacets: Set<String> = emptySet()
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            counter()
            return RuleEvaluation.NotMatched
        }
    }

    private fun expectedDraft(
        state: CharacterState,
        signals: List<BehaviorSignal>,
        phase: String = DecisionPhase.PRE,
    ): BehaviorDecisionDraft {
        val engine = BehaviorEngine()
        val out = engine.decide(
            BehaviorEngineInput(
                characterId = "c1", sessionId = null, turnId = "expected", phase = phase, nowMs = t0,
                rawSignals = signals, globalState = state, globalRevision = state.revision,
            ),
        )
        return out.draft
    }

    // ===================== 测试 A：状态变化导致规则命中改变 =====================

    @Test
    fun recomputeRerunsBehaviorEngineWhenStateChangeAltersRuleHits() {
        var probeCalls = 0
        val registryWithProbe = BehaviorRuleRegistry(BuiltInBehaviorRules.all() + probeRule { probeCalls++ })
        withTwoConns(registryA = registryWithProbe) { _, setup, a, b ->
            // 初始：init rev1（energy 0.8）→ energy -0.35 → rev2 energy 0.45（>0.35：low_energy / stay_silent 均不命中）
            setup.stateRepo.initialize("c1", t0)
            val prep = setup.stateRepo.applyGlobal(
                "c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = -0.35)), nowMs = t0,
            )
            assertTrue(prep is CharacterStateRepository.ApplyStateResult.Applied)
            val stateBefore = setup.stateRepo.getStateRow("c1")!!
            assertEquals(2L, stateBefore.revision)
            assertEquals(0.45, stateBefore.energy, 1e-9)

            val gate = PauseGate(::isGuardedGlobal)
            gate.attach(a.hooked)
            val signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8))
            var outA: BehaviorDecisionCoordinator.Outcome? = null
            runConcurrentTest {
                val jobA = onWorker { outA = a.coordinator.decide(request("turnA", signals = signals)) }
                gate.reached.await() // A 已读 rev2（energy 0.45）并完成第一次 BehaviorEngine+StateUpdater，停在 UPDATE 前
                // B 修改 energy：0.45 - 0.35 = 0.10（≤0.15 → stay_silent_when_exhausted 将命中）→ rev3
                val rb = b.stateRepo.applyGlobal(
                    "c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = -0.35)), nowMs = t0,
                )
                assertTrue(rb is CharacterStateRepository.ApplyStateResult.Applied, "B 状态修改应成功：$rb")
                assertEquals(3L, b.stateRepo.getStateRow("c1")!!.revision)
                gate.release.complete(Unit) // A 的旧 Draft UPDATE → BUSY_SNAPSHOT → 返回 Coordinator → 完整重算
                jobA.await()
            }

            // 真实 BUSY 路径：第一次尝试真实触发 SQLITE_BUSY（BUSY_SNAPSHOT），且仅一次（第二次成功）
            assertEquals(listOf(SqliteLockKind.BUSY), a.recorder.seen, "A 第一次尝试必须真实触发 SQLITE_BUSY_SNAPSHOT")
            // 探针证明 BehaviorEngine.evaluate 被执行了 ≥2 次（首次 + 重算）
            assertTrue(probeCalls >= 2, "重算必须重新执行 BehaviorEngine，实际 evaluate 次数=$probeCalls")

            val completed = outA as BehaviorDecisionCoordinator.Outcome.Completed
            val decision = completed.decisions.single()
            assertEquals(DecisionStatus.APPLIED, decision.status)

            // 对比：旧状态(energy 0.45) 与新状态(energy 0.10) 下同一信号的规则命中/内容存在预期差异
            val draftOld = expectedDraft(stateBefore, signals)
            // 用 A 重算时读到的最新状态（rev3；A 应用后 facets 未变，仅 revision 变为 4，规则不依赖 revision）计算期望 Draft
            val draftNew = expectedDraft(setup.stateRepo.getStateRow("c1")!!, signals)
            assertNotEquals(draftOld.content, draftNew.content, "构造的规则命中必须随状态改变")
            assertEquals("playful_defensive", draftOld.content.interactionStyle)
            assertEquals("respond", draftOld.content.intent)
            assertTrue(draftOld.ruleHits.none { it.ruleId == "stay_silent_when_exhausted" })
            assertTrue(draftNew.content == BehaviorWhitelist.NEUTRAL.with(
                intent = "stay_silent", interactionStyle = "guarded", initiative = "none",
                emotionalExpression = "flat", conflictStrategy = "none", socialBoundary = "closed",
            ), "期望 Draft 必须命中 stay_silent 规则：${draftNew.content}")
            assertEquals("stay_silent", draftNew.content.intent)
            assertEquals("guarded", draftNew.content.interactionStyle)
            assertEquals("none", draftNew.content.initiative)
            assertEquals("flat", draftNew.content.emotionalExpression)
            assertEquals("closed", draftNew.content.socialBoundary)
            assertTrue(draftNew.ruleHits.any { it.ruleId == "stay_silent_when_exhausted" })

            // 最终决策必须等于「基于最新状态重算」的结果，而不是旧 Draft
            assertEquals(draftNew.content, decision.content, "最终决策内容必须反映最新状态的规则命中")
            assertEquals(draftNew.ruleHits, decision.ruleHits, "最终 ruleHits 必须是重算后的命中")
            assertNotEquals(draftOld.content, decision.content, "不得提交基于旧状态的旧 Draft")
            assertTrue(decision.ruleHits.any { it.ruleId == "stay_silent_when_exhausted" })

            // inputRevision = 重算时读取的最新 revision（3）；实际应用 revision = 事件 snapshot_rev（4）
            assertEquals(3L, decision.inputRevision, "input_revision 必须是成功尝试读取的最新 revision")
            val event = setup.stateRepo.getEvents("c1", StateScope.GLOBAL).last()
            assertEquals(4L, event.snapshotRev, "实际应用 revision 由事件 snapshot_rev 记录")
            assertEquals(decision.decisionId, event.decisionId)
            assertEquals(listOf(event.eventId), decision.appliedEventIds)
            assertEquals(EventKinds.EMOTION_CHANGE, event.kind, "playful 提案仍生效（joy +0.10）；stay_silent 规则本身不产生提案")
            assertEquals(EventPhase.PRE, event.phase)
            assertEquals("turnA", event.turnId)

            // 最终状态：energy 保持 B 写入的 0.10（A 未改 energy）；joy 0.10；只有 1 条 turnA 决策、无重复应用
            val row = setup.stateRepo.getStateRow("c1")!!
            assertEquals(4L, row.revision)
            assertEquals(0.10, row.energy, 1e-9)
            assertEquals(1, row.emotion.size)
            assertEquals("joy", row.emotion.single().type)
            assertEquals(0.10, row.emotion.single().intensity, 1e-9)
            assertEquals(1L, setup.decisionRepo.countForCharacter("c1"))
            assertEquals(1, setup.stateRepo.getEvents("c1", StateScope.GLOBAL).count { it.decisionId == decision.decisionId })
            assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        }
    }

    // ===================== 测试 B：状态变化但规则命中不变 =====================

    @Test
    fun recomputeKeepsRuleHitWhenStateChangeDoesNotAffectRulesAndUpdatesInputRevision() = withTwoConns { _, setup, a, b ->
        setup.stateRepo.initialize("c1", t0) // rev1 energy 0.8
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outB: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            val jobA = onWorker { outA = a.coordinator.decide(request("turnB1", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8)))) }
            gate.reached.await()
            // B 的另一 turn：distress → calm ABSOLUTE 0.25（不改变 playful 的命中条件）
            outB = b.coordinator.decide(request("turnB2", signals = listOf(sig(SignalTypes.USER_DISTRESS, 0.8))))
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedB = outB as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionStatus.APPLIED, completedB.overallStatus)
        assertEquals(listOf(SqliteLockKind.BUSY), a.recorder.seen)
        val completedA = outA as BehaviorDecisionCoordinator.Outcome.Completed
        val decA = completedA.decisions.single()
        assertEquals(DecisionStatus.APPLIED, decA.status)
        // 规则命中不变：playful_defensive 仍成立（不是 stay_silent / low_energy）
        assertEquals("playful_defensive", decA.content.interactionStyle)
        assertEquals("respond", decA.content.intent)
        assertTrue(decA.ruleHits.any { it.ruleId == "playful_teasing" })
        assertTrue(decA.ruleHits.none { it.ruleId == "stay_silent_when_exhausted" || it.ruleId == "low_energy_restraint" })
        // 重算后仍应用有效建议：joy +0.10 在最新状态（已含 B 的 calm 0.25）上应用
        assertEquals(2L, decA.inputRevision, "inputRevision 更新为重算时读取的最新 revision（B 写入后 rev2）")
        val row = setup.stateRepo.getStateRow("c1")!!
        assertEquals(3L, row.revision, "init rev1 → B rev2 → A rev3（不因 revision 变化而错误拒绝）")
        val byType = row.emotion.associate { it.type to it.intensity }
        assertEquals(0.25, byType.getValue("calm"), 1e-9)
        assertEquals(0.10, byType.getValue("joy"), 1e-9)
        val decAEvents = setup.stateRepo.getEvents("c1", StateScope.GLOBAL).filter { it.decisionId == decA.decisionId }
        assertEquals(listOf(EventKinds.EMOTION_CHANGE), decAEvents.map { it.kind })
        assertEquals(3L, decAEvents.single().snapshotRev, "实际应用 revision = 3")
        assertEquals(decAEvents.map { it.eventId }, decA.appliedEventIds)
        // 无额外重复决策
        assertEquals(2L, setup.decisionRepo.countForCharacter("c1"))
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }

    // ===================== 测试 C：重算耗尽 =====================

    @Test
    fun recomputeExhaustionYieldsRejectedDecisionWithoutPartialStateWrite() = withTwoConns { _, setup, a, b ->
        setup.stateRepo.initialize("c1", t0) // rev1
        val queue = QueueGate(::isGuardedGlobal, 2)
        queue.attach(a.hooked)
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            val jobA = onWorker { outA = a.coordinator.decide(request("turnC1", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8)))) }
            queue.gates[0].first.await()
            val rb1 = b.coordinator.decide(request("turnCB1", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8)))) as BehaviorDecisionCoordinator.Outcome.Completed
            assertEquals(DecisionStatus.APPLIED, rb1.overallStatus) // rev2
            queue.gates[0].second.complete(Unit)
            queue.gates[1].first.await() // A 已进入第二轮完整重算（重新读状态→Engine→Updater→UPDATE 前）
            val rb2 = b.coordinator.decide(request("turnCB2", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8)))) as BehaviorDecisionCoordinator.Outcome.Completed
            assertEquals(DecisionStatus.APPLIED, rb2.overallStatus) // rev3
            queue.gates[1].second.complete(Unit)
            jobA.await()
        }
        // 两次尝试均为真实 BUSY_SNAPSHOT → 重算预算（2 轮）耗尽
        assertEquals(listOf(SqliteLockKind.BUSY, SqliteLockKind.BUSY), a.recorder.seen)
        val busy = outA as BehaviorDecisionCoordinator.Outcome.DatabaseBusy
        assertEquals(1, busy.decisions.size)
        val rejected = busy.decisions.single()
        assertEquals("turnC1", rejected.turnId)
        assertEquals(DecisionStatus.REJECTED, rejected.status)
        assertEquals("database_busy", rejected.failureReason)
        assertTrue(rejected.appliedEventIds.isEmpty(), "失败决策不得声称应用了事件")
        // 无部分状态写入：状态只含 B 的两次提交；A 的 turn 没有任何事件
        val row = setup.stateRepo.getStateRow("c1")!!
        assertEquals(3L, row.revision)
        val events = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        assertEquals(listOf(EventKinds.INIT, EventKinds.EMOTION_CHANGE, EventKinds.EMOTION_CHANGE), events.map { it.kind })
        assertTrue(events.none { it.turnId == "turnC1" && it.decisionId == rejected.decisionId })
        assertEquals(3L, setup.decisionRepo.countForCharacter("c1"), "B 两条 applied + A 一条 rejected")
        assertEquals(0, events.count { it.decisionId == rejected.decisionId })
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        // 后续同 turn：终态 rejected → AlreadyDecided（不偷偷应用）；新 turn 正常
        val again = a.coordinator.decide(request("turnC1", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8))))
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
        assertEquals(DecisionStatus.REJECTED, (again as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.single().status)
        assertEquals(row, setup.stateRepo.getStateRow("c1"))
        val next = a.coordinator.decide(request("turnC2", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8))))
        assertTrue(next is BehaviorDecisionCoordinator.Outcome.Completed)
    }

    // ===================== 测试 D：相同 Logical Decision 并发竞争 =====================

    @Test
    fun concurrentSameLogicalDecisionAppliedOnceOtherGetsAlreadyDecidedWithoutStaleApply() = withTwoConns { _, setup, a, b ->
        setup.stateRepo.initialize("c1", t0) // rev1
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        val req = request("turnD", signals = listOf(sig(SignalTypes.USER_PLAYFUL, 0.8)), requestedDecisionId = "dec_same_identity")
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
        val winner = completedB.decisions.single()
        assertEquals("dec_same_identity", winner.decisionId)
        assertEquals(DecisionStatus.APPLIED, winner.status)
        assertEquals(listOf(SqliteLockKind.BUSY), a.recorder.seen)
        // A 在重算时发现相同 logical decision 已存在 → AlreadyDecided（不再应用旧 Draft）
        val decidedA = outA as BehaviorDecisionCoordinator.Outcome.AlreadyDecided
        assertEquals(listOf(winner.decisionId), decidedA.decisions.map { it.decisionId })
        assertEquals(winner, decidedA.decisions.single())
        // 仅一次应用：rev2，事件 init+joy 两条，决策一条
        val row = setup.stateRepo.getStateRow("c1")!!
        assertEquals(2L, row.revision)
        assertEquals(0.10, row.emotion.single().intensity, 1e-9)
        val events = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        assertEquals(2, events.size)
        assertEquals(events.filter { it.decisionId == winner.decisionId }.map { it.eventId }, winner.appliedEventIds)
        assertEquals(1L, setup.decisionRepo.countForCharacter("c1"))
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }

    // ===================== 双 Scope 部分成功（Global 成功 + Session 失败） =====================

    @Test
    fun globalSuccessSessionFailureIsExplicitPartialAndNoFabricatedSessionEvent() = withTwoConns { _, setup, a, _ ->
        rawSql(a.driver, "CREATE TRIGGER fail_session_update BEFORE UPDATE ON character_session_state BEGIN SELECT RAISE(ABORT, 'forced_session_failure'); END")
        val req = request("turnPA", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), sessionId = "s1")
        val out = a.coordinator.decide(req) as BehaviorDecisionCoordinator.Outcome.PartiallyCompleted
        assertEquals(DecisionStatus.PARTIALLY_APPLIED, out.overallStatus)
        assertEquals(1, out.failures.size)
        val failure = out.failures.single()
        assertEquals(DecisionScope.SESSION, failure.scope)
        assertEquals("database_error", failure.failureReason)
        // Global 成功且事件/决策一致
        val globalDecision = out.decisions.first { it.scope == DecisionScope.GLOBAL }
        assertEquals(DecisionStatus.APPLIED, globalDecision.status)
        val gEvents = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        assertEquals(listOf(EventKinds.INIT, EventKinds.EMOTION_CHANGE, EventKinds.SOCIAL_BATTERY_CHANGE), gEvents.map { it.kind })
        assertEquals(gEvents.filter { it.decisionId == globalDecision.decisionId }.map { it.eventId }, globalDecision.appliedEventIds)
        assertEquals(2, globalDecision.appliedEventIds.size)
        val gRow = setup.stateRepo.getStateRow("c1")!!
        assertEquals(2L, gRow.revision)
        // Session 失败可追踪：rejected 决策、无伪造事件、bootstrap 也随事务回滚（无 session 行）
        val sessionDecision = out.decisions.first { it.scope == DecisionScope.SESSION }
        assertEquals(DecisionStatus.REJECTED, sessionDecision.status)
        assertEquals("database_error", sessionDecision.failureReason)
        assertTrue(sessionDecision.appliedEventIds.isEmpty())
        assertEquals(null, setup.stateRepo.getSessionStateRow("c1", "s1"), "session 失败事务整体回滚（bootstrap 不保留）")
        assertEquals(0L, setup.stateRepo.countEvents("c1", StateScope.SESSION, "s1"))
        assertEquals(2L, setup.decisionRepo.countForCharacter("c1"))
        assertEquals(2, out.events.size, "只有 global 本次应用事件（emotion+social_battery；bootstrap init 在 rev1 不计入本次应用事件）")
        assertTrue(out.events.all { it.scope == StateScope.GLOBAL })
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        assertEquals(null, setup.stateRepo.verifySessionConsistency("c1", "s1", t0))
        // 同一 turn 再次执行：已成功 global 不重复应用，已 rejected session 为终态 → AlreadyDecided（不重放、不伪造）
        val again = a.coordinator.decide(req)
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "实际 $again")
        assertEquals(2, (again as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.size)
        assertEquals(gRow, setup.stateRepo.getStateRow("c1"))
        assertEquals(3, setup.stateRepo.countEvents("c1", StateScope.GLOBAL))
        assertEquals(2L, setup.decisionRepo.countForCharacter("c1"))
        // 新 turn（触发器移除）两 scope 均可正常应用（失败 scope 的恢复路径：新 turnId）
        rawSql(a.driver, "DROP TRIGGER fail_session_update")
        val next = a.coordinator.decide(request("turnPA2", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), sessionId = "s1"))
        assertTrue(next is BehaviorDecisionCoordinator.Outcome.Completed, "实际 $next")
        next as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(2, next.decisions.size)
        assertTrue(next.decisions.all { it.status == DecisionStatus.APPLIED })
        val sess = setup.stateRepo.getSessionStateRow("c1", "s1")!!
        assertEquals(2L, sess.revision)
        assertEquals(0.10, sess.tension, 1e-9)
        assertTrue(setup.stateRepo.verifySessionConsistency("c1", "s1", t0) is ReplayOutcome.Ok)
    }

    // ===================== 双 Scope 部分成功（Global 失败 + Session 成功） =====================

    @Test
    fun globalFailureSessionSuccessKeepsSessionAppliedAndDoesNotRollItBack() = withTwoConns { _, setup, a, _ ->
        rawSql(a.driver, "CREATE TRIGGER fail_global_update BEFORE UPDATE ON character_state BEGIN SELECT RAISE(ABORT, 'forced_global_failure'); END")
        val req = request("turnPB", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), sessionId = "s1")
        val out = a.coordinator.decide(req) as BehaviorDecisionCoordinator.Outcome.PartiallyCompleted
        assertEquals(DecisionStatus.PARTIALLY_APPLIED, out.overallStatus)
        val failure = out.failures.single()
        assertEquals(DecisionScope.GLOBAL, failure.scope)
        assertEquals("database_error", failure.failureReason)
        // Global 失败：事务整体回滚（无 global 行/事件/决策 applied），rejected 决策保留根因
        assertEquals(null, setup.stateRepo.getStateRow("c1"))
        assertEquals(0L, setup.stateRepo.countEvents("c1", StateScope.GLOBAL))
        val globalDecision = out.decisions.first { it.scope == DecisionScope.GLOBAL }
        assertEquals(DecisionStatus.REJECTED, globalDecision.status)
        assertEquals("database_error", globalDecision.failureReason)
        assertTrue(globalDecision.appliedEventIds.isEmpty())
        // Session 成功且不被回滚/覆盖
        val sessionDecision = out.decisions.first { it.scope == DecisionScope.SESSION }
        assertEquals(DecisionStatus.APPLIED, sessionDecision.status)
        val sRow = setup.stateRepo.getSessionStateRow("c1", "s1")!!
        assertEquals(2L, sRow.revision)
        assertEquals(0.10, sRow.tension, 1e-9)
        val sEvents = setup.stateRepo.getEvents("c1", StateScope.SESSION, "s1")
        assertEquals(listOf(EventKinds.INIT, EventKinds.TENSION_CHANGE), sEvents.map { it.kind })
        assertEquals(sEvents.filter { it.decisionId == sessionDecision.decisionId }.map { it.eventId }, sessionDecision.appliedEventIds)
        assertEquals(2L, setup.decisionRepo.countForCharacter("c1"))
        assertEquals(1, out.events.size, "只有 session 的 tension 事件（bootstrap init 在 rev1 不计入本次应用事件）")
        assertTrue(out.events.all { it.scope == StateScope.SESSION })
        assertTrue(setup.stateRepo.verifySessionConsistency("c1", "s1", t0) is ReplayOutcome.Ok)
        assertEquals(null, setup.stateRepo.verifyGlobalConsistency("c1", t0))
        // 同 turn 再次执行：session 不重复应用；global rejected 终态 → AlreadyDecided
        val again = a.coordinator.decide(req)
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
        assertEquals(2, (again as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.size)
        assertEquals(sRow, setup.stateRepo.getSessionStateRow("c1", "s1"))
        assertEquals(2, setup.stateRepo.countEvents("c1", StateScope.SESSION, "s1"))
        // 移除故障后新 turn 两 scope 正常
        rawSql(a.driver, "DROP TRIGGER fail_global_update")
        val next = a.coordinator.decide(request("turnPB2", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), sessionId = "s1"))
        assertTrue(next is BehaviorDecisionCoordinator.Outcome.Completed, "实际 $next")
        assertEquals(2, (next as BehaviorDecisionCoordinator.Outcome.Completed).decisions.size)
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }

    // ===================== 两个 Scope 并发写入 =====================

    @Test
    fun twoMultiScopeDecisionsConcurrentlyKeepBothScopesIsolatedAndConsistent() = withTwoConns { _, setup, a, b ->
        setup.stateRepo.initialize("c1", t0) // rev1
        val gate = PauseGate(::isGuardedGlobal)
        gate.attach(a.hooked)
        var outA: BehaviorDecisionCoordinator.Outcome? = null
        var outB: BehaviorDecisionCoordinator.Outcome? = null
        runConcurrentTest {
            val jobA = onWorker { outA = a.coordinator.decide(request("turnS1", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), sessionId = "s1")) }
            gate.reached.await()
            outB = b.coordinator.decide(request("turnS2", signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), sessionId = "s1"))
            gate.release.complete(Unit)
            jobA.await()
        }
        val completedB = outB as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(2, completedB.decisions.size)
        val completedA = outA as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(2, completedA.decisions.size, "A 经完整重算后两个 scope 均成功")
        assertEquals(listOf(SqliteLockKind.BUSY), a.recorder.seen)

        // 四条决策记录：两个 turn × 两个 scope，互不覆盖，session_id / scope 正确
        val all = setup.decisionRepo.listByTurn("c1", "s1", "turnS1") + setup.decisionRepo.listByTurn("c1", "s1", "turnS2")
        assertEquals(4, all.size)
        for (turn in listOf("turnS1", "turnS2")) {
            val rows = all.filter { it.turnId == turn }
            assertEquals(setOf(DecisionScope.GLOBAL, DecisionScope.SESSION), rows.map { it.scope }.toSet())
            assertTrue(rows.all { it.status == DecisionStatus.APPLIED && it.sessionId == "s1" })
        }
        // 状态：global rev3（init rev1 + B rev2 + A rev3）；session rev3（bootstrap init rev1 + B rev2 + A rev3）
        val g = setup.stateRepo.getStateRow("c1")!!
        val s = setup.stateRepo.getSessionStateRow("c1", "s1")!!
        assertEquals(3L, g.revision)
        assertEquals(3L, s.revision)
        val byType = g.emotion.associate { it.type to it.intensity }
        assertEquals(0.225, byType.getValue("anger"), 1e-9, "两次 insult 各 +0.1125")
        assertEquals(0.70, g.socialBattery, 1e-9, "0.8 - 0.05 - 0.05")
        assertEquals(0.20, s.tension, 1e-9, "0 + 0.10 + 0.10")
        // 事件关联：每个决策的 applied_event_ids 与事件表 decision_id 双向一致
        val gEvents = setup.stateRepo.getEvents("c1", StateScope.GLOBAL)
        val sEvents = setup.stateRepo.getEvents("c1", StateScope.SESSION, "s1")
        assertEquals(5, gEvents.size, "init + 2 turn × (emotion+social)")
        assertEquals(3, sEvents.size, "init + 2 turn × tension")
        for (d in all) {
            val evs = (if (d.scope == DecisionScope.GLOBAL) gEvents else sEvents).filter { it.decisionId == d.decisionId }
            assertTrue(evs.isNotEmpty())
            assertEquals(evs.map { it.eventId }, d.appliedEventIds)
            assertEquals(setOf(d.turnId), evs.map { it.turnId }.toSet())
        }
        assertTrue(setup.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        assertTrue(setup.stateRepo.verifySessionConsistency("c1", "s1", t0) is ReplayOutcome.Ok)
    }
}
