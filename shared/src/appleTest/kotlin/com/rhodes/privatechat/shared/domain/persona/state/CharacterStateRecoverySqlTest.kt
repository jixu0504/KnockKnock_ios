package com.rhodes.privatechat.shared.domain.persona.state

import com.rhodes.privatechat.shared.db.RhodesDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M2-C · 失败回滚 / 崩溃恢复 / 重开一致性测试（真实 SQLite 文件）。
 *
 * 覆盖：
 * 1) 事件插入失败（触发器 ABORT）→ 整个事务回滚：快照不变、无孤立事件、revision 不推进、Replay 仍一致。
 * 2) 一个事务多个事件时第二个事件插入失败 → 第一个事件也回滚（无部分事件）。
 * 3) 失败后重试成功；关闭并重开数据库后数据/回放仍一致。
 * 4) 包含 reset / 保护态 / 确认解除 的混合序列 → 重开后重放一致。
 *
 * 未覆盖（明确记录）：COMMIT 阶段锁失败——WAL + 单写者 + busy_timeout=5000 条件下，写事务在首次写语句已取得
 * 写锁，COMMIT 不会再因读者阻塞而返回 BUSY（见 M2-C 设计文档限制一节）；无法在本机确定性构造，未伪造测试。
 */
class CharacterStateRecoverySqlTest {

    private val t0 = 1_765_929_600_000L
    private val h = 3_600_000L
    private val d = 86_400_000L

    private fun execRaw(driver: app.cash.sqldelight.db.SqlDriver, sql: String) = rawSql(driver, sql)

    @Test
    fun eventInsertFailureRollsBackSnapshotAndRetrySucceeds() {
        val env = TempSqliteDir("m2c-rec")
        val driver = createFileDriver(env)
        try {
            val repo = CharacterStateRepository(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val before = repo.getStateRow("c1")!!
            execRaw(
                driver,
                "CREATE TRIGGER fail_energy_event BEFORE INSERT ON character_state_events " +
                    "WHEN NEW.kind = 'energy_change' BEGIN SELECT RAISE(ABORT, 'forced_event_failure'); END",
            )
            val res = repo.applyGlobal(
                "c1",
                listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)),
                nowMs = t0 + 1000,
            )
            assertTrue(res is CharacterStateRepository.ApplyStateResult.DatabaseError, "事件插入失败应回滚并返回 DatabaseError，实际 $res: ${(res as? CharacterStateRepository.ApplyStateResult.DatabaseError)?.cause}")
            assertEquals(before, repo.getStateRow("c1"), "UPDATE 已执行但事件插入失败 → 整个事务回滚，快照必须回到原值")
            assertEquals(1L, repo.countEvents("c1", StateScope.GLOBAL), "不得留下孤立事件")
            val check = repo.verifyGlobalConsistency("c1", nowMs = t0 + 1000)
            assertTrue(check is ReplayOutcome.Ok, "回滚后回放应一致：$check")

            // 移除故障 → 重试成功
            execRaw(driver, "DROP TRIGGER fail_energy_event")
            val ok = repo.applyGlobal(
                "c1",
                listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)),
                nowMs = t0 + 1000,
            ) as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(2L, ok.state.revision)
            assertTrue(ok.state.energy > 0.89, "energy 应约 0.9，实际 ${ok.state.energy}")
            assertTrue(repo.verifyGlobalConsistency("c1", nowMs = t0 + 1000) is ReplayOutcome.Ok)
            driver.close()

            // 重开数据库：数据与回放仍一致
            val d2 = createFileDriver(env)
            try {
                val repo2 = CharacterStateRepository(RhodesDatabase(d2))
                assertEquals(ok.state, repo2.getStateRow("c1"))
                assertEquals(2L, repo2.countEvents("c1", StateScope.GLOBAL))
                assertTrue(repo2.verifyGlobalConsistency("c1", nowMs = t0 + 1000) is ReplayOutcome.Ok)
            } finally {
                d2.close()
            }
        } finally {
            runCatching { driver.close() }
            env.close()
        }
    }

    @Test
    fun secondEventInsertFailureRollsBackWholeMultiEventTransaction() {
        val env = TempSqliteDir("m2c-rec")
        val driver = createFileDriver(env)
        try {
            val repo = CharacterStateRepository(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val before = repo.getStateRow("c1")!!
            execRaw(
                driver,
                "CREATE TRIGGER fail_social_event BEFORE INSERT ON character_state_events " +
                    "WHEN NEW.kind = 'social_battery_change' BEGIN SELECT RAISE(ABORT, 'forced_second_event_failure'); END",
            )
            val res = repo.applyGlobal(
                "c1",
                listOf(
                    StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1),
                    StateChangeRequest(kind = EventKinds.SOCIAL_BATTERY_CHANGE, socialBatteryDelta = 0.1),
                ),
                nowMs = t0 + 2000,
                phase = EventPhase.PRE,
                turnId = "t1",
            )
            assertTrue(res is CharacterStateRepository.ApplyStateResult.DatabaseError, "第二个事件失败应整体回滚，实际 $res")
            assertEquals(before, repo.getStateRow("c1"), "快照回滚")
            assertEquals(1L, repo.countEvents("c1", StateScope.GLOBAL), "第一个事件也不得残留（无部分事件）")
            assertTrue(repo.verifyGlobalConsistency("c1", nowMs = t0 + 2000) is ReplayOutcome.Ok)
            // 去掉故障后同一请求（同 turnId/phase）可正常写入（没有因失败残留 dedupe 键）
            execRaw(driver, "DROP TRIGGER fail_social_event")
            val ok = repo.applyGlobal(
                "c1",
                listOf(
                    StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1),
                    StateChangeRequest(kind = EventKinds.SOCIAL_BATTERY_CHANGE, socialBatteryDelta = 0.1),
                ),
                nowMs = t0 + 2000,
                phase = EventPhase.PRE,
                turnId = "t1",
            )
            assertTrue(ok is CharacterStateRepository.ApplyStateResult.Applied, "失败回滚后重试同请求应成功：$ok")
            assertEquals(3L, repo.countEvents("c1", StateScope.GLOBAL), "init + 2 事件")
        } finally {
            runCatching { driver.close() }
            env.close()
        }
    }

    @Test
    fun mixedLifecycleSequenceSurvivesCloseReopenAndReplays() {
        val env = TempSqliteDir("m2c-rec")
        val d1 = createFileDriver(env)
        try {
            val repo = CharacterStateRepository(RhodesDatabase(d1))
            repo.initialize("c1", t0)
            repo.initializeSession("c1", "s1", t0)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), nowMs = t0 + 1)
            repo.applySession("c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.3)), nowMs = t0 + 2)
            // 长时间离线写 → 进入保护
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), nowMs = t0 + 31 * d)
            // 确认解除（纯元数据）
            val confirmNow = t0 + 31 * d + 5000
            assertTrue(repo.confirmTimeAnomalyExit("c1", nowMs = confirmNow) is CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed)
            // reset
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.RESET, resetToDefaults = true)), nowMs = confirmNow + h)
            // reset 后继续写（走 1h 衰减）
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.3)))), nowMs = confirmNow + 2 * h)
            val globalBefore = repo.getStateRow("c1")!!
            val sessionBefore = repo.getSessionStateRow("c1", "s1")!!
            val globalEvents = repo.countEvents("c1", StateScope.GLOBAL)
            val sessionEvents = repo.countEvents("c1", StateScope.SESSION, "s1")
            val verifyAt = confirmNow + 2 * h
            assertTrue(repo.verifyGlobalConsistency("c1", nowMs = verifyAt) is ReplayOutcome.Ok, "关闭前 global 回放应一致")
            assertTrue(repo.verifySessionConsistency("c1", "s1", nowMs = verifyAt) is ReplayOutcome.Ok, "关闭前 session 回放应一致")
            d1.close()

            val d2 = createFileDriver(env)
            try {
                val repo2 = CharacterStateRepository(RhodesDatabase(d2))
                assertEquals(globalBefore, repo2.getStateRow("c1"), "重开后全局快照一致")
                assertEquals(sessionBefore, repo2.getSessionStateRow("c1", "s1"), "重开后会话快照一致")
                assertEquals(globalEvents, repo2.countEvents("c1", StateScope.GLOBAL))
                assertEquals(sessionEvents, repo2.countEvents("c1", StateScope.SESSION, "s1"))
                assertTrue(repo2.verifyGlobalConsistency("c1", nowMs = verifyAt) is ReplayOutcome.Ok, "重开后 global 回放一致（含 reset、保护、确认解除）")
                assertTrue(repo2.verifySessionConsistency("c1", "s1", nowMs = verifyAt) is ReplayOutcome.Ok, "重开后 session 回放一致")
                // 保护已解除、discarded 保留、reset 后为默认 energy
                assertEquals(0, globalBefore.timeAnomaly)
                // last_decay_at 在 t0+1ms 的写入后推进到 t0+1 → discarded = confirmNow - (t0+1)
                assertEquals(confirmNow - (t0 + 1), globalBefore.anomalyDiscardedMs)
                assertTrue(globalBefore.energy <= 0.8 + 1e-9)
                // 重开后继续写仍正常（revision 继续递增）
                val next = repo2.applyGlobal(
                    "c1",
                    listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)),
                    nowMs = verifyAt + h,
                ) as CharacterStateRepository.ApplyStateResult.Applied
                assertEquals(globalBefore.revision + 1, next.state.revision)
                assertTrue(repo2.verifyGlobalConsistency("c1", nowMs = verifyAt + h) is ReplayOutcome.Ok)
            } finally {
                d2.close()
            }
        } finally {
            runCatching { d1.close() }
            env.close()
        }
    }
}
