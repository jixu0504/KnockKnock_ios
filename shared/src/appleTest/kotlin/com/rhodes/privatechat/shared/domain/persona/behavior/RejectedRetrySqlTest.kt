@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.ReplayOutcome
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M2-F-04 · rejected 决策独立 retry identity（真实 SQLite；原终态不可变、不复用旧 Proposal）。 */
class RejectedRetrySqlTest {

    private val t0 = 1_765_929_600_000L
    private lateinit var dir: TempSqliteDir
    private lateinit var driver: app.cash.sqldelight.driver.native.NativeSqliteDriver
    private lateinit var db: RhodesDatabase
    private lateinit var stateRepo: CharacterStateRepository
    private lateinit var decisionRepo: BehaviorDecisionRepository
    private lateinit var coordinator: BehaviorDecisionCoordinator

    @BeforeTest
    fun setUp() {
        dir = TempSqliteDir("m2f04-retry")
        driver = createFileDriver(dir)
        db = RhodesDatabase(driver)
        stateRepo = CharacterStateRepository(db)
        decisionRepo = BehaviorDecisionRepository(db)
        coordinator = BehaviorDecisionCoordinator(db, stateRepo, decisionRepo)
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('amiya','阿米娅','PRIVATE_AMIYA','GROUP_AMIYA','搭档', 20)")
    }

    @AfterTest
    fun tearDown() {
        runCatching { driver.close() }
        dir.close()
    }

    private fun seedRejected(
        decisionId: String,
        turnId: String = "private:s1:1",
        sessionId: String = "",
        scope: String = DecisionScope.GLOBAL,
        phase: String = DecisionPhase.PRE,
        notes: List<String> = emptyList(),
        failureReason: String = "database_busy",
    ): BehaviorDecisionRecord {
        val validation = DecisionValidationSummary(notes = notes, statusHint = UpdaterStatusHint.REJECTED)
        val record = BehaviorDecisionRecord(
            decisionId = decisionId,
            characterId = "amiya",
            sessionId = sessionId,
            turnId = turnId,
            phase = phase,
            scope = scope,
            origin = "rule",
            status = DecisionStatus.PROPOSED,
            inputRevision = 1L,
            content = BehaviorDecisionContent("boundary", "guarded", "none", "flat", "set_boundary", "closed"),
            confidence = 0.8,
            ruleHits = listOf(RuleHit("insult_boundary", 1, 100)),
            proposals = listOf(
                StateProposal(
                    facet = com.rhodes.privatechat.shared.domain.persona.state.Facets.ENERGY,
                    mode = ProposalModes.DELTA, delta = 0.35, phase = phase,
                    confidence = 0.8, reason = "old_rejected_proposal", ruleId = "old_rule",
                ),
            ),
            validation = validation,
            appliedEventIds = emptyList(),
            failureReason = "",
            createdAt = t0,
            updatedAt = t0,
        )
        assertTrue(decisionRepo.createProposed(record) is BehaviorDecisionRepository.InsertResult.Inserted)
        val fin = decisionRepo.finalizeProposed(decisionId, DecisionStatus.REJECTED, validation, emptyList(), failureReason, t0)
        assertTrue(fin is BehaviorDecisionRepository.FinalizeResult.Finalized, "$fin")
        return assertNotNull(decisionRepo.getByDecisionId(decisionId))
    }

    private fun playful() = listOf(BehaviorSignal(type = SignalTypes.USER_PLAYFUL, confidence = 0.9, source = SignalSources.LLM))
    private fun insult() = listOf(BehaviorSignal(type = SignalTypes.USER_INSULT, confidence = 0.9, source = SignalSources.LLM))

    @Test
    fun retryRejectedRunsFreshDecisionWithRetryIdentityAndLeavesOriginalTerminal() = runBlocking {
        val original = seedRejected("dec_rej_1")
        val outcome = coordinator.retryRejected(
            originalDecisionId = "dec_rej_1",
            retryTurnId = "retry:s1:1",
            nowMs = t0 + 100,
            persistedMessageId = "42",
            rawSignals = playful(),
        )
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.Completed, "retry 应成功：$outcome")
        val completed = outcome as BehaviorDecisionCoordinator.Outcome.Completed
        val retried = completed.decisions.single()
        assertTrue(retried.decisionId != original.decisionId)
        assertEquals("retry:s1:1", retried.turnId)
        assertEquals(DecisionStatus.APPLIED, retried.status)
        assertEquals("playful_defensive", retried.content.interactionStyle, "必须基于当前信号重新执行 Engine，而不是复制旧 boundary 决策")
        assertEquals("expressive", retried.content.emotionalExpression)
        assertTrue(retried.proposals.isNotEmpty() && retried.proposals.all { it.facet == "emotion" && it.emotionType == "joy" })
        assertTrue(retried.proposals.none { it.facet == "energy" || it.delta == 0.35 }, "不得复用旧 Proposal：${retried.proposals}")
        assertTrue(retried.appliedEventIds.isNotEmpty())
        assertTrue(retried.validation.notes.contains("retry_of:dec_rej_1"), "${retried.validation.notes}")
        assertTrue(retried.validation.notes.contains("retry_attempt:1"), "${retried.validation.notes}")
        assertTrue(retried.validation.notes.any { it.startsWith("retry_token:retry:dec_rej_1:retry:s1:1") }, "${retried.validation.notes}")

        // 原 rejected 行保持终态与旧内容（不 reopen、不修改旧 Proposal/applied_event_ids/failure_reason）
        val originalAfter = assertNotNull(decisionRepo.getByDecisionId("dec_rej_1"))
        assertEquals(original, originalAfter)
        assertEquals(DecisionStatus.REJECTED, originalAfter.status)
        assertEquals(emptyList(), originalAfter.appliedEventIds)
        assertEquals("database_busy", originalAfter.failureReason)
        assertEquals(0.35, originalAfter.proposals.single().delta)

        // 新状态与事件关联完整；原不相关状态未被旧 Proposal 修改
        val globalView = stateRepo.readGlobal("amiya", t0 + 100)
        assertTrue(globalView.decayed.emotion.any { it.type == "joy" && it.intensity > 0.05 }, "应以新决策应用 joy：${globalView.decayed.emotion}")
        assertTrue(globalView.decayed.emotion.none { it.type == "joy" && it.intensity > 0.2 }, "不得叠加旧 rejected Proposal 的 0.35 energy（只应用新规则 joy 0.1）")
        val events = stateRepo.getEvents("amiya", "global")
        assertEquals(events.filter { it.decisionId == retried.decisionId }.map { it.eventId }.toSet(), retried.appliedEventIds.toSet())
        assertTrue(events.none { it.decisionId == original.decisionId })
        assertTrue(stateRepo.verifyGlobalConsistency("amiya", t0 + 100) is ReplayOutcome.Ok)
        assertEquals(2, decisionRepo.countForCharacter("amiya"))
    }

    @Test
    fun repeatedRetriesUseDistinctAttemptsAndSameRetryTurnIsIdempotent() = runBlocking {
        val original = seedRejected("dec_rej_2")
        assertTrue(
            coordinator.retryRejected("dec_rej_2", "retry:s1:attempt1", t0 + 100, "42", playful()) is BehaviorDecisionCoordinator.Outcome.Completed,
        )
        assertTrue(
            coordinator.retryRejected("dec_rej_2", "retry:s1:attempt2", t0 + 200, "43", playful()) is BehaviorDecisionCoordinator.Outcome.Completed,
        )
        val children = decisionRepo.listByCharacter("amiya").filter {
            it.decisionId != original.decisionId && it.validation.notes.contains("retry_of:dec_rej_2")
        }.sortedBy { it.turnId }
        assertEquals(2, children.size)
        assertEquals("retry:s1:attempt1", children[0].turnId)
        assertEquals("retry:s1:attempt2", children[1].turnId)
        assertTrue(children[0].validation.notes.contains("retry_attempt:1"))
        assertTrue(children[1].validation.notes.contains("retry_attempt:2"))
        assertTrue(children[0].decisionId != children[1].decisionId)

        // 同一 retryTurnId 再次执行 → AlreadyDecided，不新增决策/事件、不修改状态
        val beforeCount = decisionRepo.countForCharacter("amiya")
        val beforeState = stateRepo.getStateRow("amiya")
        val again = coordinator.retryRejected("dec_rej_2", "retry:s1:attempt2", t0 + 300, "43", playful())
        assertTrue(again is BehaviorDecisionCoordinator.Outcome.AlreadyDecided, "$again")
        assertEquals(beforeCount, decisionRepo.countForCharacter("amiya"))
        assertEquals(beforeState, stateRepo.getStateRow("amiya"))
        assertEquals(original, decisionRepo.getByDecisionId("dec_rej_2"), "原 rejected 始终不变")
        assertTrue(stateRepo.verifyGlobalConsistency("amiya", t0 + 300) is ReplayOutcome.Ok)
    }

    @Test
    fun retryRejectedRejectsInvalidOriginalAndTurnIdentitiesWithoutWriting() = runBlocking {
        val rejected = seedRejected("dec_rej_3")
        val done = coordinator.retryRejected("dec_rej_3", "retry:s1:ok", t0 + 100, "42", playful())
        assertTrue(done is BehaviorDecisionCoordinator.Outcome.Completed)
        val appliedId = (done as BehaviorDecisionCoordinator.Outcome.Completed).decisions.single().decisionId
        val countBefore = decisionRepo.countForCharacter("amiya")
        val stateBefore = stateRepo.getStateRow("amiya")

        val notFound = coordinator.retryRejected("missing", "retry:x", t0 + 500, "44", playful())
        assertTrue(notFound is BehaviorDecisionCoordinator.Outcome.InvalidRequest)
        assertEquals("ORIGINAL_DECISION_NOT_FOUND", notFound.code)

        val notRejected = coordinator.retryRejected(appliedId, "retry:x2", t0 + 500, "44", playful())
        assertTrue(notRejected is BehaviorDecisionCoordinator.Outcome.InvalidRequest)
        assertEquals("ORIGINAL_DECISION_NOT_REJECTED", notRejected.code)

        val reuse = coordinator.retryRejected("dec_rej_3", rejected.turnId, t0 + 500, "44", playful())
        assertTrue(reuse is BehaviorDecisionCoordinator.Outcome.InvalidRequest)
        assertEquals("RETRY_REUSES_ORIGINAL_TURN", reuse.code)

        val blankTurn = coordinator.retryRejected("dec_rej_3", "  ", t0 + 500, "44", playful())
        assertTrue(blankTurn is BehaviorDecisionCoordinator.Outcome.InvalidRequest)
        assertEquals("INVALID_RETRY_TURN", blankTurn.code)

        val blankOriginal = coordinator.retryRejected("", "retry:z", t0 + 500, "44", playful())
        assertTrue(blankOriginal is BehaviorDecisionCoordinator.Outcome.InvalidRequest)
        assertEquals("INVALID_ORIGINAL_DECISION", blankOriginal.code)

        assertEquals(countBefore, decisionRepo.countForCharacter("amiya"))
        assertEquals(stateBefore, stateRepo.getStateRow("amiya"))
        assertEquals(rejected, decisionRepo.getByDecisionId("dec_rej_3"))
    }

    @Test
    fun retryRejectedPreservesSessionOnlyForTempGroupAndNeverWritesGlobal() = runBlocking {
        val original = seedRejected(
            "dec_rej_temp",
            turnId = "tmpgroup:tmpgroup_r:1",
            sessionId = "tmpgroup_r",
            scope = DecisionScope.SESSION,
            notes = listOf("session_only"),
            failureReason = "database_busy",
        )
        val outcome = coordinator.retryRejected(
            originalDecisionId = "dec_rej_temp",
            retryTurnId = "tmpgroup:tmpgroup_r:2",
            nowMs = t0 + 100,
            persistedMessageId = "77",
            rawSignals = insult(),
        )
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.Completed, "$outcome")
        val d = (outcome as BehaviorDecisionCoordinator.Outcome.Completed).decisions.single()
        assertEquals(DecisionScope.SESSION, d.scope)
        assertEquals("tmpgroup_r", d.sessionId)
        assertEquals(DecisionStatus.APPLIED, d.status)
        assertTrue(d.proposals.all { it.facet == "tension" }, "${d.proposals}")
        assertTrue(d.validation.notes.contains("session_only"))
        assertTrue(d.validation.notes.contains("retry_of:dec_rej_temp"))
        assertTrue(d.validation.notes.contains("retry_attempt:1"))
        assertNull(stateRepo.getStateRow("amiya"), "临时群 rejected 重试仍 session-only，不写 global")
        val sessionRow = assertNotNull(stateRepo.getSessionStateRow("amiya", "tmpgroup_r"))
        assertEquals(0.10, sessionRow.tension, 1e-6)
        assertEquals(original, decisionRepo.getByDecisionId("dec_rej_temp"))
        assertTrue(stateRepo.verifySessionConsistency("amiya", "tmpgroup_r", t0 + 100) is ReplayOutcome.Ok)
    }
}
