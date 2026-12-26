package com.rhodes.privatechat.shared.domain.persona.behavior

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import platform.Foundation.NSUUID
import platform.Foundation.NSTemporaryDirectory

/**
 * M2-D · BehaviorDecisionRepository 真实 SQLite 测试（appleTest → macosArm64Test）。
 *
 * 覆盖：schema 39 fresh / 表与索引 / proposed 创建与查询 / 排序 / 重复 decisionId / 同 turn+phase+scope 唯一 /
 * 不同 character/session/phase/scope 允许 / turn_id='' 不冲突 / 终态不可修改 / 非法流转 / 遗留 proposed 恢复 /
 * 数据库重开 / Migration 38→39 保留旧数据。
 */
class BehaviorDecisionSqlTest {

    private val t0 = 1_765_929_600_000L

    private fun newName(): String = "bd_test_${NSUUID().UUIDString}.db"

    /** Keep file-backed tests independent of the process working directory. */
    private fun openDriver(name: String = newName()): NativeSqliteDriver =
        NativeSqliteDriver(
            RhodesDatabase.Schema,
            name,
            onConfiguration = { config ->
                config.copy(extendedConfig = config.extendedConfig.copy(basePath = NSTemporaryDirectory().trimEnd('/')))
            },
        )

    private fun queryStrings(driver: SqlDriver, sql: String, column: Int = 0): List<String> {
        val out = mutableListOf<String>()
        driver.executeQuery(null, sql, { cursor ->
            while (cursor.next().value) cursor.getString(column)?.let { out += it }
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

    private fun record(
        decisionId: String,
        characterId: String = "c1",
        sessionId: String = "",
        turnId: String = "turn1",
        phase: String = DecisionPhase.PRE,
        scope: String = DecisionScope.GLOBAL,
        status: String = DecisionStatus.PROPOSED,
        createdAt: Long = t0,
        content: BehaviorDecisionContent = BehaviorWhitelist.NEUTRAL,
        ruleHits: List<RuleHit> = listOf(RuleHit("rule_a", 1, 10, "r", 0.8)),
        proposals: List<StateProposal> = listOf(
            StateProposal(facet = "energy", mode = ProposalModes.DELTA, delta = 0.1, phase = phase, confidence = 0.8, reason = "test", ruleId = "rule_a", ruleVersion = 1, priority = 10),
        ),
        validation: DecisionValidationSummary = DecisionValidationSummary(totalProposals = 1, acceptedCount = 1, statusHint = UpdaterStatusHint.APPLIED),
    ) = BehaviorDecisionRecord(
        decisionId = decisionId,
        characterId = characterId,
        sessionId = sessionId,
        turnId = turnId,
        phase = phase,
        scope = scope,
        origin = DecisionOrigin.RULE,
        status = status,
        inputRevision = 3L,
        content = content,
        confidence = 0.8,
        ruleHits = ruleHits,
        proposals = proposals,
        validation = validation,
        appliedEventIds = emptyList(),
        failureReason = "",
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    private fun counterIds(): () -> String {
        var n = 0
        return { "dec_test_${++n}" }
    }

    @Test
    fun freshSchema39HasBehaviorDecisionsTableAndIndexes() {
        val driver = openDriver()
        try {
            assertEquals(39L, RhodesDatabase.Schema.version)
            assertEquals(39L, queryLong(driver, "PRAGMA user_version"))
            val tables = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            assertTrue("behavior_decisions" in tables)
            // M2-B 表仍在
            for (t in listOf("character_state", "character_state_events", "character_session_state", "character_definitions")) {
                assertTrue(t in tables, "缺少表 $t")
            }
            val indexes = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='index'").toSet()
            for (i in listOf("behavior_decisions_char_created", "behavior_decisions_turn_id", "behavior_decisions_session", "behavior_decisions_turn_phase_scope")) {
                assertTrue(i in indexes, "缺少索引 $i")
            }
            val cols = queryStrings(driver, "PRAGMA table_info(behavior_decisions)", column = 1)
            assertTrue(cols.containsAll(listOf("decision_id", "character_id", "session_id", "turn_id", "phase", "scope", "origin", "status", "input_revision", "rule_hits_json", "state_proposal_json", "validation_json", "applied_event_ids", "failure_reason", "created_at", "updated_at")))
            // 不复制 Character State 列（无 emotion_json/energy 等快照列）
            assertTrue("emotion_json" !in cols && "energy" !in cols && "revision" !in cols, "behavior_decisions 不得冗余保存 Runtime 快照")
        } finally {
            driver.close()
        }
    }

    @Test
    fun createProposedRoundTripAndQueries() {
        val driver = openDriver()
        try {
            val db = RhodesDatabase(driver)
            val repo = BehaviorDecisionRepository(db)
            val rec = record("dec_1", sessionId = "s1")
            val ins = repo.createProposed(rec) as BehaviorDecisionRepository.InsertResult.Inserted
            assertEquals("proposed", ins.record.status)
            assertEquals(rec.content, ins.record.content)
            assertEquals(rec.ruleHits, ins.record.ruleHits)
            assertEquals(rec.proposals, ins.record.proposals)
            assertEquals(rec.validation, ins.record.validation)
            assertEquals(3L, ins.record.inputRevision)
            assertEquals(0.8, ins.record.confidence)
            assertEquals(BehaviorDecisionRepository.defaultDecisionId().let { it.startsWith("dec_") && it.length == 28 }, true)

            val byId = repo.getByDecisionId("dec_1")!!
            assertEquals(ins.record, byId)
            assertEquals(ins.record, repo.getByTurnPhaseScope("c1", "s1", "turn1", DecisionPhase.PRE, DecisionScope.GLOBAL))
            assertEquals(1, repo.listByCharacter("c1").size)
            assertEquals(1, repo.listByTurn("c1", "s1", "turn1").size)
            assertEquals(1, repo.listBySession("c1", "s1").size)
            assertEquals(1, repo.listByStatus("c1", DecisionStatus.PROPOSED).size)
            assertEquals(1L, repo.countForCharacter("c1"))
            assertEquals(0, repo.listByCharacter("other").size)
        } finally {
            driver.close()
        }
    }

    @Test
    fun duplicateDecisionIdAndTurnKeyAreRejectedIdempotently() {
        val driver = openDriver()
        try {
            val repo = BehaviorDecisionRepository(RhodesDatabase(driver))
            val first = repo.createProposed(record("dec_1", turnId = "turn1")) as BehaviorDecisionRepository.InsertResult.Inserted
            // 相同 decisionId（不同 turn）→ Duplicate(existing)，不修改既有行
            val dupId = repo.createProposed(record("dec_1", turnId = "turn2", content = BehaviorWhitelist.NEUTRAL.copy(intent = "refuse")))
            assertTrue(dupId is BehaviorDecisionRepository.InsertResult.Duplicate)
            assertEquals("turn1", (dupId as BehaviorDecisionRepository.InsertResult.Duplicate).existing.turnId)
            assertEquals(first.record, repo.getByDecisionId("dec_1"))
            // 新 decisionId 但同 turn/phase/scope → Duplicate(既有行)
            val dupTurn = repo.createProposed(record("dec_other", turnId = "turn1"))
            assertTrue(dupTurn is BehaviorDecisionRepository.InsertResult.Duplicate)
            assertEquals("dec_1", (dupTurn as BehaviorDecisionRepository.InsertResult.Duplicate).existing.decisionId)
            assertEquals(1L, repo.countForCharacter("c1"))

            // 不同 character / session / phase / scope 允许
            assertTrue(repo.createProposed(record("dec_c2", characterId = "c2", turnId = "turn1")) is BehaviorDecisionRepository.InsertResult.Inserted)
            assertTrue(repo.createProposed(record("dec_s1", sessionId = "s1", turnId = "turn1")) is BehaviorDecisionRepository.InsertResult.Inserted)
            assertTrue(repo.createProposed(record("dec_post", turnId = "turn1", phase = DecisionPhase.POST)) is BehaviorDecisionRepository.InsertResult.Inserted)
            assertTrue(repo.createProposed(record("dec_sess", turnId = "turn1", scope = DecisionScope.SESSION)) is BehaviorDecisionRepository.InsertResult.Inserted)
            assertEquals(4L, repo.countForCharacter("c1"))

            // turn_id='' 不占用 turn 唯一键（可多条）
            assertTrue(repo.createProposed(record("dec_empty_1", turnId = "")) is BehaviorDecisionRepository.InsertResult.Inserted)
            assertTrue(repo.createProposed(record("dec_empty_2", turnId = "")) is BehaviorDecisionRepository.InsertResult.Inserted)
            assertEquals(6L, repo.countForCharacter("c1"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun finalizeProposedTransitionsAndTerminalImmutability() {
        val driver = openDriver()
        try {
            val repo = BehaviorDecisionRepository(RhodesDatabase(driver))
            repo.createProposed(record("dec_1", turnId = "turn1"))
            val validation = DecisionValidationSummary(totalProposals = 1, acceptedCount = 1, statusHint = UpdaterStatusHint.APPLIED)
            val fin = repo.finalizeProposed("dec_1", DecisionStatus.APPLIED, validation, listOf("evt_1", "evt_2"), "", t0 + 100)
                as BehaviorDecisionRepository.FinalizeResult.Finalized
            assertEquals(DecisionStatus.APPLIED, fin.record.status)
            assertEquals(listOf("evt_1", "evt_2"), fin.record.appliedEventIds)
            assertEquals(t0 + 100, fin.record.updatedAt)
            assertEquals(validation, fin.record.validation)

            // 终态不可修改：任何后续 finalize 都是 InvalidTransition，记录保持原样
            for (target in listOf(DecisionStatus.APPLIED, DecisionStatus.PARTIALLY_APPLIED, DecisionStatus.REJECTED, DecisionStatus.FALLBACK)) {
                val again = repo.finalizeProposed("dec_1", target, DecisionValidationSummary(), emptyList(), "x", t0 + 200)
                assertTrue(again is BehaviorDecisionRepository.FinalizeResult.InvalidTransition, "终态不得迁移到 $target：$again")
                assertEquals(DecisionStatus.APPLIED, (again as BehaviorDecisionRepository.FinalizeResult.InvalidTransition).current.status)
            }
            assertEquals(fin.record, repo.getByDecisionId("dec_1"), "终态记录必须保持不变")

            // 非法目标状态
            repo.createProposed(record("dec_2", turnId = "turn2"))
            val bad = repo.finalizeProposed("dec_2", "weird", DecisionValidationSummary(), emptyList(), "", t0 + 300)
            assertTrue(bad is BehaviorDecisionRepository.FinalizeResult.InvalidTransition)
            val notFound = repo.finalizeProposed("missing", DecisionStatus.APPLIED, DecisionValidationSummary(), emptyList(), "", t0)
            assertEquals(BehaviorDecisionRepository.FinalizeResult.NotFound, notFound)

            // 四种合法终态都能从 proposed 到达
            var n = 3
            for (status in listOf(DecisionStatus.APPLIED, DecisionStatus.PARTIALLY_APPLIED, DecisionStatus.REJECTED, DecisionStatus.FALLBACK)) {
                val id = "dec_t_$n"
                repo.createProposed(record(id, turnId = "turn_$n"))
                val ok = repo.finalizeProposed(id, status, DecisionValidationSummary(), emptyList(), if (status == DecisionStatus.PROPOSED) "x" else "", t0 + n * 10)
                assertTrue(ok is BehaviorDecisionRepository.FinalizeResult.Finalized, "proposed → $status 应允许")
                assertEquals(status, (ok as BehaviorDecisionRepository.FinalizeResult.Finalized).record.status)
                n++
            }
        } finally {
            driver.close()
        }
    }

    @Test
    fun recoverStaleProposedMarksOnlyStaleRows() {
        val driver = openDriver()
        try {
            val repo = BehaviorDecisionRepository(RhodesDatabase(driver))
            repo.createProposed(record("dec_old", turnId = "t_old", createdAt = t0))
            repo.createProposed(record("dec_new", turnId = "t_new", createdAt = t0 + 1_000))
            val stale = repo.listProposedOlderThan(t0 + 100)
            assertEquals(listOf("dec_old"), stale.map { it.decisionId })

            val rec = repo.recoverStaleProposed(createdBeforeMs = t0 + 100, nowMs = t0 + 5_000)
                as BehaviorDecisionRepository.StaleRecoveryResult.Recovered
            assertEquals(1L, rec.count)
            val old = repo.getByDecisionId("dec_old")!!
            assertEquals(DecisionStatus.REJECTED, old.status)
            assertEquals("abandoned_stale_proposed", old.failureReason)
            assertEquals(t0 + 5_000, old.updatedAt)
            assertEquals(DecisionStatus.PROPOSED, repo.getByDecisionId("dec_new")!!.status)

            // 再次恢复：已终态不再被改
            val again = repo.recoverStaleProposed(createdBeforeMs = t0 + 10_000, nowMs = t0 + 20_000) as BehaviorDecisionRepository.StaleRecoveryResult.Recovered
            assertEquals(1L, again.count) // 只剩 dec_new 被标为 abandoned
            assertEquals(DecisionStatus.REJECTED, repo.getByDecisionId("dec_new")!!.status)
            assertEquals("abandoned_stale_proposed", repo.getByDecisionId("dec_new")!!.failureReason)
            assertEquals(t0 + 5_000, repo.getByDecisionId("dec_old")!!.updatedAt, "已终态行的 updated_at 不得再变")
        } finally {
            driver.close()
        }
    }

    @Test
    fun listOrderingByCharacterAndTurn() {
        val driver = openDriver()
        try {
            val repo = BehaviorDecisionRepository(RhodesDatabase(driver))
            repo.createProposed(record("dec_b", turnId = "turnB", createdAt = t0 + 200))
            repo.createProposed(record("dec_a", turnId = "turnA", phase = DecisionPhase.PRE, createdAt = t0 + 100))
            repo.createProposed(record("dec_c", turnId = "turnA", phase = DecisionPhase.POST, createdAt = t0 + 300))
            assertEquals(listOf("dec_c", "dec_b", "dec_a"), repo.listByCharacter("c1").map { it.decisionId })
            assertEquals(listOf("dec_a", "dec_c"), repo.listByTurn("c1", "", "turnA").map { it.decisionId })
        } finally {
            driver.close()
        }
    }

    @Test
    fun reopenDatabasePreservesDecisionsAndFinalizedState() {
        val name = newName()
        val d1 = openDriver(name)
        try {
            val repo = BehaviorDecisionRepository(RhodesDatabase(d1))
            repo.createProposed(record("dec_1", turnId = "turn1"))
            repo.finalizeProposed("dec_1", DecisionStatus.APPLIED, DecisionValidationSummary(acceptedCount = 1), listOf("evt_1"), "", t0 + 50)
        } finally {
            d1.close()
        }
        val d2 = openDriver(name)
        try {
            assertEquals(39L, queryLong(d2, "PRAGMA user_version"), "重开仍为 39")
            val repo = BehaviorDecisionRepository(RhodesDatabase(d2))
            val rec = repo.getByDecisionId("dec_1")
            assertNotNull(rec)
            assertEquals(DecisionStatus.APPLIED, rec.status)
            assertEquals(listOf("evt_1"), rec.appliedEventIds)
            assertEquals(1, rec.ruleHits.size)
            assertEquals(1, rec.proposals.size)
            assertEquals(t0, rec.createdAt)
            assertEquals(t0 + 50, rec.updatedAt)
            // 重开后仍保持幂等
            val dup = repo.createProposed(record("dec_2", turnId = "turn1"))
            assertTrue(dup is BehaviorDecisionRepository.InsertResult.Duplicate)
        } finally {
            d2.close()
        }
    }

    @Test
    fun migration38To39CreatesTableAndPreservesStateEventsDefinitions() {
        val name = newName()
        val d1 = openDriver(name)
        try {
            val db = RhodesDatabase(d1)
            var evN = 0
            val stateRepo = com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository(db) { "evt_${++evN}" }
            exec(d1, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('c1','角色','原人设  ','群原文','friend', 42)")
            stateRepo.initialize("c1", t0)
            stateRepo.applyGlobal(
                "c1",
                listOf(com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest(kind = "energy_change", energyDelta = 0.1)),
                nowMs = t0 + 1000,
            )
            // 构造 v38 形态：删 behavior_decisions 与索引，user_version=38
            exec(d1, "DROP TABLE behavior_decisions")
            exec(d1, "PRAGMA user_version = 38")
            val before = queryStrings(d1, "SELECT type || '|' || name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'").toSet()
            assertTrue("table|behavior_decisions" !in before)
        } finally {
            d1.close()
        }
        val d2 = openDriver(name)
        try {
            assertEquals(39L, queryLong(d2, "PRAGMA user_version"), "38 → 39 自动迁移")
            val after = queryStrings(d2, "SELECT type || '|' || name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'").toSet()
            // 迁移只新增 behavior_decisions + 4 索引；其它对象不变（v38 形态已在上面构造）
            // 既有状态/事件/操作员数据保留
            assertEquals("原人设  ", queryStrings(d2, "SELECT privatePrompt FROM operators WHERE id='c1'").single())
            val db = RhodesDatabase(d2)
            var evM = 0
            val stateRepo = com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository(db) { "evt_y_${++evM}" }
            assertEquals(2L, stateRepo.getStateRow("c1")!!.revision)
            assertEquals(2L, stateRepo.countEvents("c1", "global"))
            assertTrue(stateRepo.verifyGlobalConsistency("c1", t0 + 1000) is com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome.Ok)
            // 新表可用
            val repo = BehaviorDecisionRepository(db)
            assertTrue(repo.createProposed(record("dec_mig", characterId = "c1")) is BehaviorDecisionRepository.InsertResult.Inserted)
            // 幂等重开
            d2.close()
            val d3 = openDriver(name)
            try {
                assertEquals(39L, queryLong(d3, "PRAGMA user_version"))
                assertEquals("dec_mig", BehaviorDecisionRepository(RhodesDatabase(d3)).getByDecisionId("dec_mig")!!.decisionId)
            } finally {
                d3.close()
            }
        } finally {
            runCatching { d2.close() }
        }
    }
}
