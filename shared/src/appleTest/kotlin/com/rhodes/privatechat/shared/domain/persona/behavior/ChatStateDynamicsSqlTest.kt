package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionRepository
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSUUID

/** 正式版 V2：真实 SQLite 下每轮对话精力/社交电量消耗 + 关键词信号规则 + 时间衰减恢复。 */
class ChatStateDynamicsSqlTest {
    private val t0 = 1_765_929_600_000L

    @Test
    fun chatTurnsConsumeEnergyAndSocialBatteryAndWarmWordsRestoreSocial() = runBlocking {
        val dir = TempSqliteDir("chat-state-dynamics")
        val driver = createFileDriver(dir)
        val db = RhodesDatabase(driver)
        var evtN = 0
        var decN = 0
        val stateRepo = CharacterStateRepository(db) { "evt_${++evtN}" }
        val decisionRepo = BehaviorDecisionRepository(db)
        val coordinator = BehaviorDecisionCoordinator(
            db = db,
            stateRepository = stateRepo,
            decisionRepository = decisionRepo,
            resolver = CharacterDefinitionResolver(db),
            decisionIdGenerator = { "dec_${++decN}" },
            applyChatStateDynamics = true,
        )
        try {
            driver.execute(null, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('c1','角色','人设','群人设','friend', 10)", 0)
            val profile = """{"schema_version":1,"identity":{"role":"档案员"},"core_traits":[{"id":"warmth","level":0.9}]}"""
            assertTrue(CharacterDefinitionRepository(db).createVersion("c1", profile, nowMs = t0, activate = true) is CharacterDefinitionRepository.CreateResult.Created)

            fun req(turnId: String, phase: String, msg: String, now: Long, signals: List<BehaviorSignal> = emptyList()) =
                BehaviorDecisionCoordinator.Request(
                    characterId = "c1", turnId = turnId, phase = phase, nowMs = now,
                    persistedMessageId = msg, sessionId = null, rawSignals = signals,
                )

            // 普通聊天 pre：生成初始状态快照并消耗少量精力/社交电量
            val preOutcome = coordinator.decide(req("t1", DecisionPhase.PRE, "m1", t0))
            assertTrue(preOutcome is BehaviorDecisionCoordinator.Outcome.Completed, "pre=$preOutcome")
            val preRow = assertNotNull(stateRepo.getStateRow("c1"))
            assertEquals(ChatStateDynamics.PRE_ENERGY_DELTA, preRow.energy - 0.8, 1e-9)
            assertEquals(ChatStateDynamics.PRE_SOCIAL_DELTA, preRow.socialBattery - 0.8, 1e-9)

            // 普通聊天 post：继续少量消耗
            val postOutcome = coordinator.decide(req("t1", DecisionPhase.POST, "m2", t0 + 1000))
            assertTrue(postOutcome is BehaviorDecisionCoordinator.Outcome.Completed, "post=$postOutcome")
            val postRow = assertNotNull(stateRepo.getStateRow("c1"))
            assertEquals(0.8 + ChatStateDynamics.PRE_ENERGY_DELTA + ChatStateDynamics.POST_ENERGY_DELTA, postRow.energy, 1e-4)
            assertEquals(0.8 + ChatStateDynamics.PRE_SOCIAL_DELTA + ChatStateDynamics.POST_SOCIAL_DELTA, postRow.socialBattery, 1e-4)

            // 感谢/好感关键词信号：既有 affection_warmth 规则优先于基础消耗，提升 joy 与社交电量
            val warm = listOf(BehaviorSignal(type = SignalTypes.USER_GRATITUDE, confidence = 0.8, source = SignalSources.RULE, issuedAtMs = t0 + 2000))
            val warmOutcome = coordinator.decide(req("t2", DecisionPhase.PRE, "m3", t0 + 2000, warm))
            assertTrue(warmOutcome is BehaviorDecisionCoordinator.Outcome.Completed, "warm=$warmOutcome")
            val warmRow = assertNotNull(stateRepo.getStateRow("c1"))
            assertTrue(warmRow.socialBattery > postRow.socialBattery, "社交电量应因感谢上升：${postRow.socialBattery} -> ${warmRow.socialBattery}")
            assertTrue(warmRow.emotion.any { it.type == "joy" && it.intensity >= 0.3 }, "应出现 joy 情绪：${warmRow.emotion}")

            // 时间衰减：8 小时后精力/社交电量向基准恢复（读取时衰减，不写库）
            val later = stateRepo.readGlobal("c1", t0 + 8 * 3600_000L).decayed
            assertTrue(later.energy > warmRow.energy, "8h 后精力应回升：${warmRow.energy} -> ${later.energy}")
            assertTrue(later.socialBattery > warmRow.socialBattery, "8h 后社交电量应回升：${warmRow.socialBattery} -> ${later.socialBattery}")
        } finally {
            runCatching { driver.close() }
            runCatching { dir.close() }
        }
    }
}
