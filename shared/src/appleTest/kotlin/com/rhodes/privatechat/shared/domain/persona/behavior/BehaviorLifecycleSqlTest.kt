package com.rhodes.privatechat.shared.domain.persona.behavior

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionRepository
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.EventKinds
import com.rhodes.privatechat.shared.domain.persona.state.EventPhase
import com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome
import com.rhodes.privatechat.shared.domain.persona.state.StateScope
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import platform.Foundation.NSUUID

/**
 * M2-D · pre / post 两阶段生命周期测试（真实 SQLite，单连接顺序路径）。
 *
 * 覆盖：pre/post 完整链路 / Decision ↔ StateEvent 关联 / 幂等重复执行 / 消息未持久化跳过 / 模型失败不虚构状态 /
 * 状态写入失败回滚并记录 rejected / 事件插入失败回滚状态与决策 / 全拒绝 / 部分应用 / 遗留 proposed 恢复 /
 * Definition 结构化与 Legacy 回退 / 用户关系只读 / Replay 一致性。
 */
class BehaviorLifecycleSqlTest {

    private val t0 = 1_765_929_600_000L

    private fun newName(): String = "bl_test_${NSUUID().UUIDString}.db"

    private fun queryStrings(driver: SqlDriver, sql: String): List<String> {
        val out = mutableListOf<String>()
        driver.executeQuery(null, sql, { cursor ->
            while (cursor.next().value) cursor.getString(0)?.let { out += it }
            QueryResult.Value(Unit)
        }, 0)
        return out
    }

    private fun queryLong(driver: SqlDriver, sql: String): Long =
        driver.executeQuery(null, sql, { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0) ?: 0L)
        }, 0).value

    private fun exec(driver: SqlDriver, sql: String) {
        driver.execute(null, sql, 0)
    }

    private inner class Fixture(
        val profileJson: String? = """{"schema_version":1,"identity":{"role":"档案员"},"core_traits":[{"id":"warmth","level":0.9}]}""",
        val registry: BehaviorRuleRegistry = BehaviorRuleRegistry.builtIn(),
    ) : AutoCloseable {
        val dir = TempSqliteDir("m2d-life")
        val driver = createFileDriver(dir)
        val db = RhodesDatabase(driver)
        private var evtN = 0
        private var decN = 0
        val stateRepo = CharacterStateRepository(db) { "evt_${++evtN}" }
        val decisionRepo = BehaviorDecisionRepository(db)
        val coordinator = BehaviorDecisionCoordinator(
            db = db,
            stateRepository = stateRepo,
            decisionRepository = decisionRepo,
            engine = BehaviorEngine(registry),
            resolver = CharacterDefinitionResolver(db),
            decisionIdGenerator = { "dec_${++decN}" },
        )

        init {
            exec(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('c1','角色','原始人设原文  ','群原文','friend', 77)")
            if (profileJson != null) {
                val r = CharacterDefinitionRepository(db).createVersion("c1", profileJson, nowMs = t0, activate = true)
                assertTrue(r is CharacterDefinitionRepository.CreateResult.Created, "seed definition failed: $r")
            }
        }

        fun req(
            turnId: String,
            phase: String,
            persistedMessageId: String = "msg_$turnId",
            sessionId: String? = null,
            signals: List<BehaviorSignal> = emptyList(),
            semanticLayerStatus: String = SemanticLayerStatus.OK,
            requestedDecisionId: String? = null,
            nowMs: Long = t0,
        ) = BehaviorDecisionCoordinator.Request(
            characterId = "c1", turnId = turnId, phase = phase, nowMs = nowMs,
            persistedMessageId = persistedMessageId, sessionId = sessionId, rawSignals = signals,
            semanticLayerStatus = semanticLayerStatus, requestedDecisionId = requestedDecisionId,
        )

        fun signal(type: String, conf: Double = 0.85, source: String = SignalSources.LLM) =
            BehaviorSignal(type = type, confidence = conf, source = source)

        override fun close() {
            runCatching { driver.close() }
            runCatching { dir.close() }
        }
    }

    private fun <T> withFixture(
        profileJson: String? = """{"schema_version":1,"identity":{"role":"档案员"},"core_traits":[{"id":"warmth","level":0.9}]}""",
        registry: BehaviorRuleRegistry = BehaviorRuleRegistry.builtIn(),
        block: (Fixture) -> T,
    ): T {
        val f = Fixture(profileJson, registry)
        try {
            return block(f)
        } finally {
            f.close()
        }
    }

    @Test
    fun preLifecycleAppliesStateAndLinksDecisionToEvents() = withFixture { f ->
        val out = f.coordinator.decide(f.req("turn1", DecisionPhase.PRE, "user_msg_1", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(out is BehaviorDecisionCoordinator.Outcome.Completed, "实际 $out")
        out as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionStatus.APPLIED, out.overallStatus)
        val decision = out.decisions.single()
        assertEquals(DecisionScope.GLOBAL, decision.scope)
        assertEquals(DecisionPhase.PRE, decision.phase)
        assertEquals("turn1", decision.turnId)
        assertEquals(DecisionOrigin.HYBRID, decision.origin)
        assertEquals("guarded", decision.content.interactionStyle)
        assertEquals("set_boundary", decision.content.conflictStrategy)
        assertEquals("closed", decision.content.socialBoundary)
        assertEquals(0L, decision.inputRevision, "首次写入前读到的 snapshot revision=0")
        // 事件：bootstrap init(rev1) + rev2 的 emotion_change / social_battery_change
        val events = f.stateRepo.getEvents("c1", StateScope.GLOBAL)
        assertEquals(listOf(EventKinds.INIT, EventKinds.EMOTION_CHANGE, EventKinds.SOCIAL_BATTERY_CHANGE), events.map { it.kind })
        val appliedEvents = events.filter { it.decisionId == decision.decisionId }
        assertEquals(2, appliedEvents.size, "应用事件必须携带 decision_id")
        assertEquals(appliedEvents.map { it.eventId }, decision.appliedEventIds)
        assertTrue(appliedEvents.all { it.phase == EventPhase.PRE && it.turnId == "turn1" && it.source == "rule" })
        // 状态结果：energy 不变 0.8；social 0.8-0.05=0.75；anger ≈ 0.15*(0.5+0.5*0.5)=0.1125
        val row = f.stateRepo.getStateRow("c1")!!
        assertEquals(2L, row.revision)
        assertEquals(0.8, row.energy)
        assertEquals(0.75, row.socialBattery, 1e-9)
        assertEquals(1, row.emotion.size)
        assertEquals("anger", row.emotion.single().type)
        assertEquals(0.1125, row.emotion.single().intensity, 1e-9)
        // Replay 一致
        assertTrue(f.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        // 持久化决策与返回值一致
        assertEquals(decision, f.decisionRepo.getByDecisionId(decision.decisionId))
        assertEquals(1, f.decisionRepo.listByTurn("c1", "", "turn1").size)
    }

    @Test
    fun postLifecycleCreatesIndependentDecisionAndIsIdempotent() = withFixture { f ->
        f.coordinator.decide(f.req("turn1", DecisionPhase.PRE, "user_msg_1", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        val preDecision = f.decisionRepo.getByTurnPhaseScope("c1", "", "turn1", DecisionPhase.PRE, DecisionScope.GLOBAL)!!
        val revAfterPre = f.stateRepo.getStateRow("c1")!!.revision

        val out = f.coordinator.decide(
            f.req("turn1", DecisionPhase.POST, "reply_msg_1", signals = listOf(f.signal(SignalTypes.USER_APOLOGY, 0.9))),
        ) as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionStatus.APPLIED, out.overallStatus)
        val postDecision = out.decisions.single()
        assertEquals(DecisionPhase.POST, postDecision.phase)
        assertTrue(postDecision.decisionId != preDecision.decisionId)
        assertEquals("warm", postDecision.content.interactionStyle)
        assertEquals("deescalate", postDecision.content.conflictStrategy)
        // 事件：post 事件 phase=post 且 decision_id=postDecision；anger 0.1125 - 0.15 → 剪除 → 事件 delta = -0.1125
        val allEvents = f.stateRepo.getEvents("c1", StateScope.GLOBAL)
        val postEvents = allEvents.filter { it.decisionId == postDecision.decisionId }
        assertEquals(listOf(EventKinds.EMOTION_CHANGE), postEvents.map { it.kind })
        assertTrue(postEvents.all { it.phase == EventPhase.POST })
        assertEquals(postEvents.map { it.eventId }, postDecision.appliedEventIds)
        val row = f.stateRepo.getStateRow("c1")!!
        assertEquals(revAfterPre + 1, row.revision)
        assertTrue(row.emotion.isEmpty(), "anger 被道歉规则降到低于 0.05 → 剪除")
        // pre 决策未被 post 修改
        assertEquals(preDecision, f.decisionRepo.getByDecisionId(preDecision.decisionId))
        assertEquals(2, f.decisionRepo.listByTurn("c1", "", "turn1").size)
        assertTrue(f.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)

        // 同 turn 同 post 重复执行 → AlreadyDecided，不再写事件/推进 revision
        val eventsBefore = f.stateRepo.countEvents("c1", StateScope.GLOBAL)
        val revBefore = row.revision
        val dup = f.coordinator.decide(
            f.req("turn1", DecisionPhase.POST, "reply_msg_1", signals = listOf(f.signal(SignalTypes.USER_APOLOGY, 0.9))),
        )
        assertTrue(dup is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "实际 $dup")
        assertEquals(listOf(postDecision.decisionId), (dup as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.map { it.decisionId })
        assertEquals(eventsBefore, f.stateRepo.countEvents("c1", StateScope.GLOBAL))
        assertEquals(revBefore, f.stateRepo.getStateRow("c1")!!.revision)
        assertEquals(2, f.decisionRepo.countForCharacter("c1"))
    }

    @Test
    fun preWithSessionCreatesGlobalAndSessionDecisionsEachAtomic() = withFixture { f ->
        val out = f.coordinator.decide(
            f.req("turnS", DecisionPhase.PRE, "user_msg_s", sessionId = "s1", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))),
        ) as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionStatus.APPLIED, out.overallStatus)
        assertEquals(2, out.decisions.size)
        val global = out.decisions.first { it.scope == DecisionScope.GLOBAL }
        val session = out.decisions.first { it.scope == DecisionScope.SESSION }
        assertEquals("s1", session.sessionId)
        // 每个决策各自关联自己 scope 的事件
        val gEvents = f.stateRepo.getEvents("c1", StateScope.GLOBAL).filter { it.decisionId == global.decisionId }
        val sEvents = f.stateRepo.getEvents("c1", StateScope.SESSION, "s1").filter { it.decisionId == session.decisionId }
        assertEquals(2, gEvents.size)
        assertEquals(listOf(EventKinds.INIT, EventKinds.TENSION_CHANGE), f.stateRepo.getEvents("c1", StateScope.SESSION, "s1").map { it.kind })
        assertEquals(1, sEvents.size)
        assertEquals(EventKinds.TENSION_CHANGE, sEvents.single().kind)
        assertEquals(gEvents.map { it.eventId }, global.appliedEventIds)
        assertEquals(sEvents.map { it.eventId }, session.appliedEventIds)
        // 会话状态：tension 0 + 0.10 = 0.10，rev2（bootstrap rev1）
        val sess = f.stateRepo.getSessionStateRow("c1", "s1")!!
        assertEquals(2L, sess.revision)
        assertEquals(0.10, sess.tension, 1e-9)
        val row = f.stateRepo.getStateRow("c1")!!
        assertEquals(2L, row.revision)
        assertEquals(0.8, row.energy)
        // 事件表里 global 事件不带 session 的 decision id，session 事件不带 global decision id
        assertTrue(sEvents.none { it.decisionId == global.decisionId })
        assertTrue(f.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        assertTrue(f.stateRepo.verifySessionConsistency("c1", "s1", t0) is ReplayOutcome.Ok)
        assertEquals(2, f.decisionRepo.listByTurn("c1", "s1", "turnS").size)
        assertEquals(2, f.decisionRepo.listBySession("c1", "s1").size, "该会话下含 global 与 session 两个决策行")
    }

    @Test
    fun repeatedPreIsIdempotentNoExtraEventsOrRevision() = withFixture { f ->
        val req = f.req("turnI", DecisionPhase.PRE, "user_msg_i", signals = listOf(f.signal(SignalTypes.USER_AFFECTION, 0.8)))
        val first = f.coordinator.decide(req) as BehaviorDecisionCoordinator.Outcome.Completed
        val decision = first.decisions.single()
        val eventsAfterFirst = f.stateRepo.getEvents("c1", StateScope.GLOBAL)
        val rev = f.stateRepo.getStateRow("c1")!!.revision
        val second = f.coordinator.decide(req)
        assertTrue(second is BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
        second as BehaviorDecisionCoordinator.Outcome.AlreadyDecided
        assertEquals(listOf(decision.decisionId), second.decisions.map { it.decisionId })
        assertEquals(decision, second.decisions.single())
        assertEquals(eventsAfterFirst, f.stateRepo.getEvents("c1", StateScope.GLOBAL), "逐字节无新事件")
        assertEquals(rev, f.stateRepo.getStateRow("c1")!!.revision)
        assertEquals(1, f.decisionRepo.countForCharacter("c1"))
    }

    @Test
    fun duplicateDecisionIdAcrossDifferentTurnRollsBackStateTransaction() = withFixture { f ->
        // 先占用 decisionId dec_fixed（turn A）
        val first = f.coordinator.decide(
            f.req("turnA", DecisionPhase.PRE, "msg_a", signals = listOf(f.signal(SignalTypes.USER_PLAYFUL, 0.8)), requestedDecisionId = "dec_fixed"),
        ) as BehaviorDecisionCoordinator.Outcome.Completed
        val decisionA = first.decisions.single()
        val eventsA = f.stateRepo.countEvents("c1", StateScope.GLOBAL)
        val revA = f.stateRepo.getStateRow("c1")!!.revision
        val rowA = f.stateRepo.getStateRow("c1")!!

        // turn B 复用同一 decisionId：状态写入 + 事件插入成功后，决策插入钩子检测到唯一键冲突 → 整体回滚
        val dup = f.coordinator.decide(
            f.req("turnB", DecisionPhase.PRE, "msg_b", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9)), requestedDecisionId = "dec_fixed"),
        )
        assertTrue(dup is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "实际 $dup")
        assertEquals(listOf(decisionA.decisionId), (dup as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.map { it.decisionId })
        assertEquals(rowA, f.stateRepo.getStateRow("c1"), "状态必须完全回滚（energy/social/emotion/revision/updatedAt 不变）")
        assertEquals(eventsA, f.stateRepo.countEvents("c1", StateScope.GLOBAL), "turn B 不得留下任何事件")
        assertTrue(f.stateRepo.getEvents("c1", StateScope.GLOBAL).none { it.turnId == "turnB" })
        assertEquals(1, f.decisionRepo.countForCharacter("c1"))
        assertTrue(f.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
    }

    @Test
    fun unpersistedUserMessageOrReplyCreatesNothing() = withFixture { f ->
        // pre：用户消息未入库 → Skipped，不创建决策、不 bootstrap 状态
        val pre = f.coordinator.decide(f.req("turnN", DecisionPhase.PRE, persistedMessageId = "   ", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertEquals(BehaviorDecisionCoordinator.Outcome.Skipped("user_message_not_persisted"), pre)
        assertEquals(0L, f.decisionRepo.countForCharacter("c1"))
        assertEquals(null, f.stateRepo.getStateRow("c1"), "未持久化消息不得触发 bootstrap 状态行")
        assertEquals(0L, f.stateRepo.countEvents("c1", StateScope.GLOBAL))

        // 正常 pre
        f.coordinator.decide(f.req("turnN", DecisionPhase.PRE, "user_msg_n", signals = listOf(f.signal(SignalTypes.USER_PLAYFUL, 0.8))))
        val revAfterPre = f.stateRepo.getStateRow("c1")!!.revision
        val eventsAfterPre = f.stateRepo.countEvents("c1", StateScope.GLOBAL)

        // post：回复未落库（模型失败/解析失败）→ Skipped，不创建 post 决策、不改状态
        val post = f.coordinator.decide(f.req("turnN", DecisionPhase.POST, persistedMessageId = "", signals = listOf(f.signal(SignalTypes.USER_AFFECTION, 0.9))))
        assertEquals(BehaviorDecisionCoordinator.Outcome.Skipped("reply_not_persisted"), post)
        assertEquals(1, f.decisionRepo.countForCharacter("c1"), "只有 pre 决策")
        assertTrue(f.decisionRepo.getByTurnPhaseScope("c1", "", "turnN", DecisionPhase.POST, DecisionScope.GLOBAL) == null)
        assertEquals(revAfterPre, f.stateRepo.getStateRow("c1")!!.revision)
        assertEquals(eventsAfterPre, f.stateRepo.countEvents("c1", StateScope.GLOBAL))
    }

    @Test
    fun modelFailureFallsBackWithoutFabricatingState() = withFixture { f ->
        // post 回复已落库，但语义层 FAILED；仅提供 LLM 信号（affection 会改 joy/social/tension）→ 必须全部忽略
        val out = f.coordinator.decide(
            f.req("turnF", DecisionPhase.POST, "reply_f", semanticLayerStatus = SemanticLayerStatus.FAILED, signals = listOf(f.signal(SignalTypes.USER_AFFECTION, 0.95))),
        ) as BehaviorDecisionCoordinator.Outcome.Completed
        val decision = out.decisions.single()
        assertEquals(DecisionStatus.FALLBACK, decision.status)
        assertEquals(DecisionOrigin.RULE, decision.origin)
        assertEquals(BehaviorWhitelist.NEUTRAL, decision.content)
        assertTrue(decision.appliedEventIds.isEmpty())
        assertTrue(out.events.isEmpty())
        assertEquals(null, f.stateRepo.getStateRow("c1"), "模型失败不得虚构状态（无 bootstrap、无事件）")
        assertEquals(0L, f.stateRepo.countEvents("c1", StateScope.GLOBAL))
        assertEquals("neutral_baseline", decision.ruleHits.last().ruleId)
        assertTrue(decision.proposals.isEmpty(), "语义层信号被拒绝后规则层不产生任何提案")
        assertTrue(decision.ruleHits.none { it.ruleId == "affection_warmth" }, "LLM 规则不得基于失败语义层信号命中")

        // 语义层 INVALID 同样兜底
        val invalid = f.coordinator.decide(
            f.req("turnG", DecisionPhase.POST, "reply_g", semanticLayerStatus = SemanticLayerStatus.INVALID, signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.95))),
        ) as BehaviorDecisionCoordinator.Outcome.Completed
        assertEquals(DecisionStatus.FALLBACK, invalid.decisions.single().status)
        assertEquals(null, f.stateRepo.getStateRow("c1"))
    }

    @Test
    fun stateUpdateFailureRollsBackAndRecordsRejectedDecision() = withFixture { f ->
        exec(f.driver, "CREATE TRIGGER fail_update BEFORE UPDATE ON character_state BEGIN SELECT RAISE(ABORT, 'forced_state_update_failure'); END")
        val out = f.coordinator.decide(f.req("turnE", DecisionPhase.PRE, "msg_e", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(out is BehaviorDecisionCoordinator.Outcome.DatabaseError, "实际 $out")
        assertEquals(null, f.stateRepo.getStateRow("c1"), "失败事务整体回滚（bootstrap 也不保留）")
        assertEquals(0L, f.stateRepo.countEvents("c1", StateScope.GLOBAL))
        val decision = f.decisionRepo.getByTurnPhaseScope("c1", "", "turnE", DecisionPhase.PRE, DecisionScope.GLOBAL)!!
        assertEquals(DecisionStatus.REJECTED, decision.status)
        assertEquals("database_error", decision.failureReason)
        assertTrue(decision.appliedEventIds.isEmpty())
        // 终态不可改：重新提交同 turn → AlreadyDecided(rejected)，不偷偷应用状态
        exec(f.driver, "DROP TRIGGER fail_update")
        val again = f.coordinator.decide(f.req("turnE", DecisionPhase.PRE, "msg_e", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
        assertEquals(DecisionStatus.REJECTED, (again as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.single().status)
        assertEquals(null, f.stateRepo.getStateRow("c1"))
        // 新 turn 可正常写入
        val next = f.coordinator.decide(f.req("turnE2", DecisionPhase.PRE, "msg_e2", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(next is BehaviorDecisionCoordinator.Outcome.Completed)
    }

    @Test
    fun eventInsertFailureRollsBackStateAndDecision() = withFixture { f ->
        exec(
            f.driver,
            "CREATE TRIGGER fail_event BEFORE INSERT ON character_state_events WHEN NEW.kind = 'emotion_change' " +
                "BEGIN SELECT RAISE(ABORT, 'forced_event_failure'); END",
        )
        val out = f.coordinator.decide(f.req("turnV", DecisionPhase.PRE, "msg_v", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(out is BehaviorDecisionCoordinator.Outcome.DatabaseError, "实际 $out")
        // 状态事务整体回滚：bootstrap 行/init 事件、state 更新、事件、决策（同事务内）都不存在
        assertEquals(null, f.stateRepo.getStateRow("c1"))
        assertEquals(0L, f.stateRepo.countEvents("c1", StateScope.GLOBAL))
        val decision = f.decisionRepo.getByTurnPhaseScope("c1", "", "turnV", DecisionPhase.PRE, DecisionScope.GLOBAL)!!
        assertEquals(DecisionStatus.REJECTED, decision.status)
        assertEquals("database_error", decision.failureReason)
        assertTrue(decision.appliedEventIds.isEmpty())
        // 去掉故障后新 turn 成功
        exec(f.driver, "DROP TRIGGER fail_event")
        val ok = f.coordinator.decide(f.req("turnV2", DecisionPhase.PRE, "msg_v2", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(ok is BehaviorDecisionCoordinator.Outcome.Completed)
    }

    @Test
    fun allProposalsRejectedYieldsRejectedDecisionNoStateChange() {
        // 自定义规则：产生越界目标（全部被 StateUpdater 拒绝）
        val rule = object : BehaviorRule {
            override val id = "bad_target_rule"
            override val version = 1
            override val priority = 50
            override val allowedFacets: Set<String> = setOf("energy")
            override fun evaluate(input: BehaviorRuleInput) = RuleEvaluation.Matched(
                content = PartialDecisionContent(interactionStyle = "guarded"),
                proposals = listOf(
                    StateProposal(facet = "energy", mode = ProposalModes.ABSOLUTE, absolute = 1.7, phase = input.phase, confidence = 1.0, ruleId = "x"),
                ),
                confidence = 1.0, reason = "bad",
            )
        }
        withFixture(registry = BehaviorRuleRegistry(listOf(rule))) { f ->
            val out = f.coordinator.decide(f.req("turnR", DecisionPhase.PRE, "msg_r")) as BehaviorDecisionCoordinator.Outcome.Completed
            val decision = out.decisions.single()
            assertEquals(DecisionStatus.REJECTED, decision.status)
            assertEquals(1, decision.validation.rejectedCount)
            assertTrue(out.events.isEmpty())
            assertEquals(0L, f.stateRepo.countEvents("c1", StateScope.GLOBAL))
            assertEquals(null, f.stateRepo.getStateRow("c1"))
            assertEquals("guarded", decision.content.interactionStyle, "决策内容仍记录（用于审计）")
        }
    }

    @Test
    fun partialRejectedProposalsYieldPartiallyAppliedDecision() {
        val rule = object : BehaviorRule {
            override val id = "mixed_rule"
            override val version = 1
            override val priority = 50
            override val allowedFacets: Set<String> = ProposalFacets.ALL
            override fun evaluate(input: BehaviorRuleInput) = RuleEvaluation.Matched(
                content = PartialDecisionContent(interactionStyle = "guarded"),
                proposals = listOf(
                    StateProposal(facet = "energy", mode = ProposalModes.DELTA, delta = 0.1, phase = input.phase, confidence = 1.0, ruleId = "x"),
                    StateProposal(facet = "social_battery", mode = ProposalModes.ABSOLUTE, absolute = 1.7, phase = input.phase, confidence = 1.0, ruleId = "x"),
                ),
                confidence = 1.0, reason = "mixed",
            )
        }
        withFixture(registry = BehaviorRuleRegistry(listOf(rule))) { f ->
            val out = f.coordinator.decide(f.req("turnP", DecisionPhase.PRE, "msg_p")) as BehaviorDecisionCoordinator.Outcome.Completed
            val decision = out.decisions.single()
            assertEquals(DecisionStatus.PARTIALLY_APPLIED, decision.status)
            assertEquals(1, decision.validation.rejectedCount)
            assertEquals(1, decision.validation.acceptedCount)
            assertEquals(setOf(EventKinds.ENERGY_CHANGE), out.events.map { it.kind }.toSet())
            val row = f.stateRepo.getStateRow("c1")!!
            assertEquals(0.9, row.energy, 1e-9)
            assertEquals(listOf(EventKinds.INIT, EventKinds.ENERGY_CHANGE), f.stateRepo.getEvents("c1", StateScope.GLOBAL).map { it.kind })
            assertEquals(listOf(EventKinds.ENERGY_CHANGE), out.events.filter { it.decisionId == decision.decisionId }.map { it.kind })
            assertTrue(f.stateRepo.verifyGlobalConsistency("c1", t0) is ReplayOutcome.Ok)
        }
    }

    @Test
    fun staleProposedIsDetectedAndRecoveredWithoutTouchingState() = withFixture { f ->
        // 模拟程序中断遗留的 proposed 行（真实链路同事务提交不会产生；此处用独立 createProposed 构造）
        val proposed = BehaviorDecisionRecord(
            decisionId = "dec_leftover", characterId = "c1", sessionId = "", turnId = "turnL", phase = DecisionPhase.PRE,
            scope = DecisionScope.GLOBAL, origin = DecisionOrigin.RULE, status = DecisionStatus.PROPOSED, inputRevision = 0L,
            content = BehaviorWhitelist.NEUTRAL, confidence = 0.0, ruleHits = emptyList(), proposals = emptyList(),
            validation = DecisionValidationSummary(), appliedEventIds = emptyList(), failureReason = "",
            createdAt = t0 - 5_000, updatedAt = t0 - 5_000,
        )
        assertTrue(f.decisionRepo.createProposed(proposed) is BehaviorDecisionRepository.InsertResult.Inserted)

        // 识别：listProposedOlderThan
        assertEquals(listOf("dec_leftover"), f.decisionRepo.listProposedOlderThan(t0 - 1_000).map { it.decisionId })

        // 协调器不会把 proposed 当成功：同 turn 重新提交 → AlreadyDecided(proposed)，不写状态
        val decided = f.coordinator.decide(f.req("turnL", DecisionPhase.PRE, "msg_l", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(decided is BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
        assertEquals(DecisionStatus.PROPOSED, (decided as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.single().status)
        assertEquals(null, f.stateRepo.getStateRow("c1"))
        assertEquals(0L, f.stateRepo.countEvents("c1", StateScope.GLOBAL))

        // 恢复：标为 rejected(abandoned_stale_proposed)（终态），不影响状态
        val recovered = f.coordinator.recoverStaleProposed(createdBeforeMs = t0 - 1_000, nowMs = t0) as BehaviorDecisionRepository.StaleRecoveryResult.Recovered
        assertEquals(1L, recovered.count)
        val row = f.decisionRepo.getByDecisionId("dec_leftover")!!
        assertEquals(DecisionStatus.REJECTED, row.status)
        assertEquals("abandoned_stale_proposed", row.failureReason)
        // 恢复后同 turn 重试 → AlreadyDecided(rejected)，仍不应用状态
        val again = f.coordinator.decide(f.req("turnL", DecisionPhase.PRE, "msg_l", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
        assertEquals(DecisionStatus.REJECTED, (again as BehaviorDecisionCoordinator.Outcome.AlreadyDecided).decisions.single().status)
        assertEquals(null, f.stateRepo.getStateRow("c1"))
        // 新 turn 正常
        assertTrue(f.coordinator.decide(f.req("turnL2", DecisionPhase.PRE, "msg_l2", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9)))) is BehaviorDecisionCoordinator.Outcome.Completed)
    }

    @Test
    fun stateConditionalUpdateConflictRecordsRejectedDecisionWithoutPartialWrite() = withFixture { f ->
        // 预置状态 rev1，然后让 UPDATE 影响 0 行（RAISE(IGNORE)）→ Repository 判定 CAS 冲突 → 重试耗尽 → Conflict
        f.stateRepo.initialize("c1", t0)
        val rowBefore = f.stateRepo.getStateRow("c1")!!
        exec(f.driver, "CREATE TRIGGER ignore_state_update BEFORE UPDATE ON character_state BEGIN SELECT RAISE(IGNORE); END")
        val out = f.coordinator.decide(f.req("turnC", DecisionPhase.PRE, "msg_c", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(out is BehaviorDecisionCoordinator.Outcome.Rejected, "实际 $out")
        out as BehaviorDecisionCoordinator.Outcome.Rejected
        assertEquals("state_conflict", out.reason)
        assertEquals(rowBefore, f.stateRepo.getStateRow("c1"), "冲突后状态必须保持原值")
        assertEquals(listOf(EventKinds.INIT), f.stateRepo.getEvents("c1", StateScope.GLOBAL).map { it.kind }, "不得写入任何应用事件")
        val decision = f.decisionRepo.getByTurnPhaseScope("c1", "", "turnC", DecisionPhase.PRE, DecisionScope.GLOBAL)!!
        assertEquals(DecisionStatus.REJECTED, decision.status)
        assertEquals("state_conflict", decision.failureReason)
        assertTrue(decision.appliedEventIds.isEmpty())
        // 去掉故障后同 turn 已是终态 rejected → AlreadyDecided，不偷偷应用；新 turn 正常
        exec(f.driver, "DROP TRIGGER ignore_state_update")
        val again = f.coordinator.decide(f.req("turnC", DecisionPhase.PRE, "msg_c", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9))))
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided)
        assertEquals(rowBefore, f.stateRepo.getStateRow("c1"))
        assertTrue(f.coordinator.decide(f.req("turnC2", DecisionPhase.PRE, "msg_c2", signals = listOf(f.signal(SignalTypes.USER_INSULT, 0.9)))) is BehaviorDecisionCoordinator.Outcome.Completed)
    }

    @Test
    fun definitionStructuredAndLegacyFallbackAndRelationshipReadOnly() = withFixture { f ->
        // 无信号 + 结构化 Definition（warmth 0.9）→ warm 基线
        val structured = f.coordinator.decide(f.req("turnD1", DecisionPhase.PRE, "msg_d1")) as BehaviorDecisionCoordinator.Outcome.Completed
        val d1 = structured.decisions.single()
        assertEquals("warm", d1.content.interactionStyle)
        assertEquals(DecisionOrigin.RULE, d1.origin)
        assertTrue(d1.ruleHits.any { it.ruleId == "definition_baseline" })
        assertTrue(d1.proposals.isEmpty())
        assertEquals(DecisionStatus.APPLIED, d1.status, "无提案的规则决策状态为 applied（无事件）")
        // 用户关系只读：operators 行未被修改
        assertEquals(77L, queryLong(f.driver, "SELECT intimacy FROM operators WHERE id='c1'"))
        assertEquals("friend", queryStrings(f.driver, "SELECT userRelation FROM operators WHERE id='c1'").single())
        assertEquals("原始人设原文  ", queryStrings(f.driver, "SELECT privatePrompt FROM operators WHERE id='c1'").single())
    }

    @Test
    fun legacyFallbackWithoutActiveDefinitionUsesNeutralRulesOnly() {
        withFixture(profileJson = null) { f ->
            // 只有 legacy privatePrompt（含边界/攻击性文本），不得影响行为决策 → neutral
            val out = f.coordinator.decide(f.req("turnLg", DecisionPhase.PRE, "msg_lg")) as BehaviorDecisionCoordinator.Outcome.Completed
            val d = out.decisions.single()
            assertEquals(BehaviorWhitelist.NEUTRAL, d.content)
            assertEquals(DecisionOrigin.RULE, d.origin)
            assertTrue(d.ruleHits.none { it.ruleId == "definition_baseline" })
            assertTrue(d.ruleHits.any { it.ruleId == "neutral_baseline" })
            assertTrue(d.failureReason.contains("definition_legacy_fallback"))
            assertEquals(DecisionStatus.APPLIED, d.status)
            assertEquals(0L, f.stateRepo.countEvents("c1", StateScope.GLOBAL))
        }
    }

    @Test
    fun fullTwoPhaseMultiTurnLifecycleReplaysConsistently() = withFixture { f ->
        // 多轮 pre/post，含 session、reset 不涉及；验证 final replay & 事件-决策对齐
        val turns = listOf(
            Triple("t1", DecisionPhase.PRE, listOf(SignalTypes.USER_INSULT)),
            Triple("t1", DecisionPhase.POST, listOf(SignalTypes.USER_APOLOGY)),
            Triple("t2", DecisionPhase.PRE, listOf(SignalTypes.USER_AFFECTION)),
            Triple("t2", DecisionPhase.POST, listOf(SignalTypes.USER_PLAYFUL)),
        )
        val allDecisionIds = ArrayList<String>()
        for ((turn, phase, sigs) in turns) {
            val out = f.coordinator.decide(
                f.req(turn, phase, "msg_${turn}_$phase", sessionId = "s1", signals = sigs.map { f.signal(it, 0.85) }, nowMs = t0 + turn.last().toLong() * 1000),
            )
            assertTrue(out is BehaviorDecisionCoordinator.Outcome.Completed, "$turn/$phase => $out")
            allDecisionIds.addAll((out as BehaviorDecisionCoordinator.Outcome.Completed).decisions.map { it.decisionId })
        }
        // t1 pre 2（global+session）；t1 post 2（global+session）；t2 pre 1（tension 提案 -0.05 在 base=0 时无效变化 → 仅 global）；
        // t2 post 1（playful 只产出 global joy 提案）→ 共 6 个独立决策
        assertEquals(6, allDecisionIds.size)
        assertEquals(6, allDecisionIds.distinct().size)
        // 每个决策的 applied_event_ids 与事件表 decision_id 双向一致
        val globalEvents = f.stateRepo.getEvents("c1", StateScope.GLOBAL)
        val sessionEvents = f.stateRepo.getEvents("c1", StateScope.SESSION, "s1")
        for (id in allDecisionIds) {
            val d = f.decisionRepo.getByDecisionId(id)!!
            val events = (if (d.scope == DecisionScope.GLOBAL) globalEvents else sessionEvents).filter { it.decisionId == id }
            assertEquals(events.map { it.eventId }, d.appliedEventIds, "decision $id 与事件不一致")
            assertEquals(events.size, d.appliedEventIds.size)
        }
        assertTrue(f.stateRepo.verifyGlobalConsistency("c1", t0 + 5000) is ReplayOutcome.Ok)
        assertTrue(f.stateRepo.verifySessionConsistency("c1", "s1", t0 + 5000) is ReplayOutcome.Ok)
        assertEquals(6, f.decisionRepo.countForCharacter("c1"))
    }
}
