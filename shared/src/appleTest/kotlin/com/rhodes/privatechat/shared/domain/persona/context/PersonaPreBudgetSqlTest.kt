@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRepository
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorSignal
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionStatus
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalSources
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M2-F-05 · pre 预算/超时回退/取消无写入（真实 SQLite Coordinator）。 */
class PersonaPreBudgetSqlTest {

    private val t0 = 1_765_929_600_000L
    private lateinit var dir: TempSqliteDir
    private lateinit var driver: app.cash.sqldelight.driver.native.NativeSqliteDriver
    private lateinit var db: RhodesDatabase
    private lateinit var stateRepo: CharacterStateRepository
    private lateinit var decisionRepo: BehaviorDecisionRepository
    private lateinit var coordinator: BehaviorDecisionCoordinator

    @BeforeTest
    fun setUp() {
        dir = TempSqliteDir("m2f05-pre-budget")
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

    private fun event(
        userText: String = "今天有点开心",
        turnId: String = "private:s1:1",
        preBudgetMs: Long? = 1_500L,
    ) = PersonaTurnEvent(
        characterId = "amiya", sessionId = "s1", turnId = turnId, phase = DecisionPhase.PRE,
        nowMs = t0, persistedMessageId = "1", userText = userText, surface = "private", preBudgetMs = preBudgetMs,
    )

    private fun playfulSignal() = listOf(BehaviorSignal(SignalTypes.USER_PLAYFUL, 0.9, SignalSources.LLM))

    @Test
    fun preSkippedWhenRemainingBudgetBelowThresholdWithoutProviderOrWrites() = runBlocking {
        var providerCalls = 0
        val diag = mutableListOf<String>()
        val hooks = DefaultPersonaBehaviorHooks(
            coordinator = coordinator,
            signalProvider = PersonaSignalProvider { providerCalls++; playfulSignal() },
            onDiagnostic = { diag += it },
            preBudgetPolicy = PersonaPreBudgetPolicy(maxPreBudgetMs = 1_500L),
        )
        val outcome = hooks.pre(event(preBudgetMs = 10L))
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.Skipped)
        assertEquals("pre_budget_exhausted", (outcome as BehaviorDecisionCoordinator.Outcome.Skipped).reason)
        assertEquals(0, providerCalls, "预算不足不得调用语义信号")
        assertTrue(diag.contains("persona_pre_skipped:budget_exhausted"))
        assertEquals(0, decisionRepo.countForCharacter("amiya"))
        assertNull(stateRepo.getStateRow("amiya"))
    }

    @Test
    fun slowSignalTimesOutFallsBackToRulesAndDoesNotBlockPre() = runBlocking {
        val diag = mutableListOf<String>()
        val hooks = DefaultPersonaBehaviorHooks(
            coordinator = coordinator,
            signalProvider = PersonaSignalProvider { delay(500); playfulSignal() },
            onDiagnostic = { diag += it },
            preBudgetPolicy = PersonaPreBudgetPolicy(maxPreBudgetMs = 400L, signalBudgetMs = 80L, minRuleReserveMs = 100L),
        )
        val outcome = hooks.pre(event(preBudgetMs = 400L))
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.Completed, "$outcome")
        assertTrue(diag.contains("persona_pre_signal_fallback:timeout"), "$diag")
        val decisions = decisionRepo.listByCharacter("amiya")
        assertEquals(1, decisions.size)
        val d = decisions.single()
        assertEquals(DecisionStatus.FALLBACK, d.status, "语义层超时回退规则：无 LLM 信号；无提案时 fallback")
        assertEquals("rule", d.origin)
        assertTrue(d.ruleHits.none { it.ruleId == "playful_teasing" }, "不得使用超时后迟到的 LLM 信号：${d.ruleHits}")
        assertTrue(d.validation.notes.none { it.contains("timeout") }, "决策 notes 不记录私人/异常细节")
    }

    @Test
    fun fastSemanticSignalIsUsedWithinBudgetAndAppliesRuleProposal() = runBlocking {
        val diag = mutableListOf<String>()
        val hooks = DefaultPersonaBehaviorHooks(
            coordinator = coordinator,
            signalProvider = PersonaSignalProvider { delay(15); playfulSignal() },
            onDiagnostic = { diag += it },
            preBudgetPolicy = PersonaPreBudgetPolicy(maxPreBudgetMs = 1_000L, signalBudgetMs = 300L),
        )
        val outcome = hooks.pre(event(preBudgetMs = 1_000L))
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.Completed, "$outcome")
        val d = decisionRepo.listByCharacter("amiya").single()
        assertEquals(DecisionStatus.APPLIED, d.status)
        assertEquals("hybrid", d.origin)
        assertTrue(d.ruleHits.any { it.ruleId == "playful_teasing" }, "${d.ruleHits}")
        assertNotNull(stateRepo.getStateRow("amiya"))
        Unit
    }

    @Test
    fun maliciousModelOutputCannotWriteStateOrProposals() = runBlocking {
        val diag = mutableListOf<String>()
        val malicious = SemanticSignalProvider(
            client = SemanticSignalClient { _, _ -> """{"signals":[{"type":"user_playful","confidence":0.9,"proposal":{"facet":"energy","delta":1.0},"sql":"UPDATE character_state SET energy=1"}]}""" },
            onDiagnostic = { diag += it },
        )
        val hooks = DefaultPersonaBehaviorHooks(
            coordinator = coordinator,
            signalProvider = malicious,
            onDiagnostic = { diag += it },
            preBudgetPolicy = PersonaPreBudgetPolicy(maxPreBudgetMs = 1_000L, signalBudgetMs = 300L),
        )
        val outcome = hooks.pre(event(userText = "随便说点什么", preBudgetMs = 1_000L))
        assertTrue(outcome is BehaviorDecisionCoordinator.Outcome.Completed, "$outcome")
        assertTrue(diag.any { it == "semantic_signal_rejected:unknown_field" }, "$diag")
        val d = decisionRepo.listByCharacter("amiya").single()
        assertTrue(d.proposals.isEmpty(), "恶意 proposal/delta 不得进入状态提案：${d.proposals}")
        assertTrue(d.validation.notes.none { it.contains("energy=") || it.contains("UPDATE") })
        assertNull(stateRepo.getStateRow("amiya"))
    }

    @Test
    fun coordinatorSkipsBeforeApplyingWhenBudgetExhaustedAndLaterRetryStillWorks() = runBlocking {
        val skipped = coordinator.decide(
            BehaviorDecisionCoordinator.Request(
                characterId = "amiya", turnId = "private:s1:budget", phase = DecisionPhase.PRE,
                nowMs = t0, persistedMessageId = "1", sessionId = "s1",
                rawSignals = playfulSignal(), remainingBudgetMs = { 0L },
            ),
        )
        assertTrue(skipped is BehaviorDecisionCoordinator.Outcome.Skipped, "$skipped")
        assertEquals("pre_budget_exhausted", (skipped as BehaviorDecisionCoordinator.Outcome.Skipped).reason)
        assertEquals(0, decisionRepo.countForCharacter("amiya"), "预算耗尽不写任何决策/表")
        assertNull(stateRepo.getStateRow("amiya"))

        // 同一 turn 预算充足时重新执行可完整提交，证明前次未留下半写状态
        val ok = coordinator.decide(
            BehaviorDecisionCoordinator.Request(
                characterId = "amiya", turnId = "private:s1:budget", phase = DecisionPhase.PRE,
                nowMs = t0, persistedMessageId = "1", sessionId = "s1",
                rawSignals = playfulSignal(),
            ),
        )
        assertTrue(ok is BehaviorDecisionCoordinator.Outcome.Completed, "$ok")
        assertEquals(1, decisionRepo.countForCharacter("amiya"))
        assertNotNull(stateRepo.getStateRow("amiya"))
        Unit
    }

    @Test
    fun cancellingDuringSignalStagePropagatesAndWritesNothing() = runBlocking {
        val diag = mutableListOf<String>()
        val hooks = DefaultPersonaBehaviorHooks(
            coordinator = coordinator,
            signalProvider = PersonaSignalProvider { delay(5_000); playfulSignal() },
            onDiagnostic = { diag += it },
            preBudgetPolicy = PersonaPreBudgetPolicy(maxPreBudgetMs = 5_000L, signalBudgetMs = 4_000L),
        )
        val job = async { hooks.pre(event(preBudgetMs = 5_000L)) }
        delay(40)
        job.cancel()
        var cancelled = false
        try {
            job.await()
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled, "取消必须向上传播 CancellationException")
        assertEquals(0, decisionRepo.countForCharacter("amiya"), "取消后旧任务不得写决策")
        assertNull(stateRepo.getStateRow("amiya"))
        assertTrue(diag.none { it.startsWith("persona_pre_completed") || it.startsWith("persona_pre_rejected") })
    }
}
