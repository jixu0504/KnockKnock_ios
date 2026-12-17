package com.rhodes.privatechat.shared.domain.persona.state

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.db.SqliteLockKind
import co.touchlab.sqliter.interop.SQLiteExceptionErrorCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * M2-C · 真实多连接并发测试（Global / Session / 时间异常 / Reset / Dedupe / Bootstrap）。
 *
 * 方式：每个测试创建 ≥2 个独立 NativeSqliteDriver（同一 SQLite 文件、两个真实连接）；
 * 交错控制使用 [HookedSqlDriver] 在指定写语句执行前发出信号并阻塞（不靠 sleep 猜测顺序）；
 * 所有测试带 60s 超时并关闭连接、清理临时目录。
 *
 * 环境：macOS arm64 + NativeSqliteDriver（sqliter 1.3.3 / SQLite 3.54.0 / WAL / busy_timeout=5000）。
 * 预期交错（根据 M2-C 实验 2）：连接 A 先读后写、期间连接 B 已提交 → A 的写语句抛 SQLITE_BUSY（BUSY_SNAPSHOT 517）；
 * Repository 将其识别为 BUSY → 事务回滚 → 重新读取最新状态 → 重新计算 → 第 2 次尝试成功。
 */
class CharacterStateConcurrencySqlTest {

    private val t0 = 1_765_929_600_000L
    private val h = 3_600_000L
    private val d = 86_400_000L

    private fun assertClose(expected: Double, actual: Double, eps: Double = 1e-4, msg: String = "") {
        assertTrue(abs(expected - actual) <= eps, "$msg expected $expected but was $actual")
    }

    // ---------- 交错控制工具 ----------

    /** 在匹配的写语句执行前阻塞一次（reached 发信号；release 由测试放行）。 */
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

    private fun isGuardedGlobal(sql: String) = sql.contains("UPDATE character_state SET") && sql.contains("emotion_json")
    private fun isGuardedAny(sql: String) =
        (sql.contains("UPDATE character_state SET") || sql.contains("UPDATE character_session_state SET")) && sql.contains("emotion_json")
    private fun isConfirmGlobal(sql: String) = sql.contains("UPDATE character_state SET") && sql.contains("anomaly_discarded_ms = anomaly_discarded_ms")

    /** fresh 环境：d0（setup，串行执行后关闭）+ d1、d2 两个独立连接。 */
    private class Env {
        val dir = TempSqliteDir("m2c-cc")
        val d0 = createFileDriver(dir)
        val d1 = createFileDriver(dir)
        val d2 = createFileDriver(dir)
        fun close() {
            runCatching { d1.close() }
            runCatching { d2.close() }
            runCatching { d0.close() }
            dir.close()
        }
    }

    private fun <T> withEnv(block: (Env, CharacterStateRepository, CharacterStateRepository, CharacterStateRepository) -> T): T {
        val env = Env()
        try {
            val setup = CharacterStateRepository(RhodesDatabase(env.d0))
            val a = CharacterStateRepository(RhodesDatabase(env.d1))
            val b = CharacterStateRepository(RhodesDatabase(env.d2))
            return block(env, setup, a, b)
        } finally {
            env.close()
        }
    }

    private fun req(kind: String, energy: Double? = null, social: Double? = null, tension: Double? = null, emotion: Pair<String, Double>? = null, temp: Pair<String, Double>? = null, reset: Boolean = false) =
        StateChangeRequest(
            kind = kind,
            emotionDeltas = emotion?.let { listOf(EmotionDelta(it.first, it.second)) } ?: emptyList(),
            energyDelta = energy,
            socialBatteryDelta = social,
            tensionDelta = tension,
            tempEmotionDeltas = temp?.let { listOf(EmotionDelta(it.first, it.second)) } ?: emptyList(),
            resetToDefaults = reset,
        )

    private fun assertReplayOk(repo: CharacterStateRepository, characterId: String, nowMs: Long, sessionId: String? = null) {
        if (sessionId == null) {
            val r = repo.verifyGlobalConsistency(characterId, nowMs)
            assertTrue(r is ReplayOutcome.Ok, "global replay 应一致：$r")
        } else {
            val r = repo.verifySessionConsistency(characterId, sessionId, nowMs)
            assertTrue(r is ReplayOutcome.Ok, "session replay 应一致：$r")
        }
    }

    // ===================== 初始化 / Bootstrap =====================

    @Test
    fun concurrentInitializeOnTwoConnectionsYieldsOneInitializedOneAlreadyInitialized() = withEnv { env, setup, _, _ ->
        val gate = PauseGate { it.contains("INSERT INTO character_state") }
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        runConcurrentTest {
            val jobA = onWorker { repoA.initialize("c1", t0) }
            gate.reached.await()
            val rb = repoB.initialize("c1", t0) as CharacterStateRepository.InitStateResult.Initialized
            gate.release.complete(Unit)
            val ra = jobA.await() as CharacterStateRepository.InitStateResult.AlreadyInitialized
            assertEquals(1L, ra.state.revision)
            assertEquals(1L, rb.state.revision)
        }
        assertEquals(1L, setup.countEvents("c1", StateScope.GLOBAL), "只能有一条 init 事件")
        assertEquals(1L, setup.getStateRow("c1")!!.revision)
        assertReplayOk(setup, "c1", t0)
    }

    // ===================== Global 并发 =====================

    @Test
    fun concurrentSameFacetUpdatesOnTwoConnectionsLoseNoUpdate() = withEnv { env, setup, _, _ ->
        setup.initialize("c1", t0)
        val gate = PauseGate(::isGuardedGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val recA = RecordingSqliteErrorClassifier()
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA), recA)
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        var resB: CharacterStateRepository.ApplyStateResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1)), nowMs = t0) }
            gate.reached.await()
            resB = repoB.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1)), nowMs = t0)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        assertEquals(listOf(SqliteLockKind.BUSY), recA.seen, "A 第一次尝试必须是真的 SQLITE_BUSY_SNAPSHOT（不是 CAS 0 行）")
        assertTrue(resA is CharacterStateRepository.ApplyStateResult.Applied, "A 经 BUSY→重试后应成功，实际 $resA")
        val a = resA as CharacterStateRepository.ApplyStateResult.Applied
        val b = resB as CharacterStateRepository.ApplyStateResult.Applied
        assertEquals(3L, a.state.revision, "两个 delta 串行化 → rev3（无丢失更新）")
        assertClose(1.0, a.state.energy, eps = 1e-6, msg = "0.8+0.1+0.1")
        val row = setup.getStateRow("c1")!!
        assertEquals(3L, row.revision)
        assertClose(1.0, row.energy, eps = 1e-6)
        assertEquals(3L, setup.countEvents("c1", StateScope.GLOBAL), "init + 2 事件")
        assertReplayOk(setup, "c1", t0)
        assertEquals(2L, b.state.revision)
    }

    @Test
    fun concurrentDifferentFacetsOnTwoConnectionsBothApplied() = withEnv { env, setup, _, _ ->
        setup.initialize("c1", t0)
        val gate = PauseGate(::isGuardedGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        runConcurrentTest {
            val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.SOCIAL_BATTERY_CHANGE, social = 0.1)), nowMs = t0) }
            gate.reached.await()
            val rb = repoB.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1)), nowMs = t0)
            assertTrue(rb is CharacterStateRepository.ApplyStateResult.Applied)
            gate.release.complete(Unit)
            val ra = jobA.await()
            assertTrue(ra is CharacterStateRepository.ApplyStateResult.Applied, "A 重试后应成功：$ra")
        }
        val row = setup.getStateRow("c1")!!
        assertEquals(3L, row.revision)
        assertClose(0.9, row.energy, eps = 1e-6)
        assertClose(0.9, row.socialBattery, eps = 1e-6)
        assertEquals(3L, setup.countEvents("c1", StateScope.GLOBAL))
        val events = setup.getEvents("c1", StateScope.GLOBAL)
        assertEquals(setOf(EventKinds.ENERGY_CHANGE, EventKinds.SOCIAL_BATTERY_CHANGE), events.map { it.kind }.filter { it != EventKinds.INIT }.toSet())
        assertReplayOk(setup, "c1", t0)
    }

    @Test
    fun concurrentSameTurnPhaseKindDedupeAppliesOnce() = withEnv { env, setup, _, _ ->
        setup.initialize("c1", t0)
        val gate = PauseGate(::isGuardedGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        val r = listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.applyGlobal("c1", r, nowMs = t0, phase = EventPhase.PRE, turnId = "turn1") }
            gate.reached.await()
            val rb = repoB.applyGlobal("c1", r, nowMs = t0, phase = EventPhase.PRE, turnId = "turn1")
            assertTrue(rb is CharacterStateRepository.ApplyStateResult.Applied, "B 先提交：$rb")
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        assertTrue(resA is CharacterStateRepository.ApplyStateResult.AlreadyApplied, "A 重试后 dedupe 命中 → AlreadyApplied，实际 $resA")
        val row = setup.getStateRow("c1")!!
        assertEquals(2L, row.revision, "只应用一次")
        assertClose(0.9, row.energy, eps = 1e-6)
        assertEquals(2L, setup.countEvents("c1", StateScope.GLOBAL), "init + 1 事件（无重复）")
        assertReplayOk(setup, "c1", t0)
    }

    @Test
    fun concurrentSameTurnPhaseDifferentKindsYieldsPartialDuplicateWithoutWrite() = withEnv { env, setup, _, _ ->
        setup.initialize("c1", t0)
        val gate = PauseGate(::isGuardedGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        runConcurrentTest {
            val jobA = onWorker {
                repoA.applyGlobal(
                    "c1",
                    listOf(
                        req(EventKinds.ENERGY_CHANGE, energy = 0.1),
                        req(EventKinds.EMOTION_CHANGE, emotion = "joy" to 0.2),
                    ),
                    nowMs = t0, phase = EventPhase.PRE, turnId = "turn2",
                )
            }
            gate.reached.await()
            val rb = repoB.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1)), nowMs = t0, phase = EventPhase.PRE, turnId = "turn2")
            assertTrue(rb is CharacterStateRepository.ApplyStateResult.Applied)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        val partial = resA as CharacterStateRepository.ApplyStateResult.PartialDuplicate
        assertEquals(listOf("emotion_change"), partial.missingKinds)
        assertEquals(1, partial.existingEventIds.size)
        val row = setup.getStateRow("c1")!!
        assertEquals(2L, row.revision, "部分重复不得推进 revision")
        assertClose(0.9, row.energy, eps = 1e-6)
        assertTrue(row.emotion.isEmpty(), "未命中的 emotion 请求不得被写入（本轮不补写）")
        assertEquals(2L, setup.countEvents("c1", StateScope.GLOBAL))
        assertReplayOk(setup, "c1", t0)
    }

    @Test
    fun concurrentResetAndUpdateBothOrdersReplayable() {
        // 顺序 1：update 先提交，reset 后（reset 重试后在最新状态上执行）
        withEnv { env, setup, _, _ ->
            setup.initialize("c1", t0)
            val gate = PauseGate(::isGuardedGlobal)
            val hookedA = HookedSqlDriver(env.d1)
            gate.attach(hookedA)
            val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
            val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
            var resA: CharacterStateRepository.ApplyStateResult? = null
            runConcurrentTest {
                val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.RESET, reset = true)), nowMs = t0) }
                gate.reached.await()
                val rb = repoB.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.2)), nowMs = t0)
                assertTrue(rb is CharacterStateRepository.ApplyStateResult.Applied)
                gate.release.complete(Unit)
                resA = jobA.await()
            }
            val applied = resA as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(3L, applied.state.revision, "rev1 init + rev2 update + rev3 reset")
            assertClose(0.8, applied.state.energy, eps = 1e-6, msg = "reset 后回到默认")
            val events = setup.getEvents("c1", StateScope.GLOBAL)
            assertEquals(listOf(EventKinds.INIT, EventKinds.ENERGY_CHANGE, EventKinds.RESET), events.map { it.kind })
            assertEquals(EventPhase.SYSTEM, events[2].phase)
            assertEquals(EventSource.MANUAL, events[2].source)
            assertEquals(null, events[2].dedupeKey)
            assertReplayOk(setup, "c1", t0)
        }
        // 顺序 2：reset 先提交，update 后（update 重试后在 reset 后的默认状态上应用）
        withEnv { env, setup, _, _ ->
            setup.initialize("c1", t0)
            setup.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.2)), nowMs = t0)
            val gate = PauseGate(::isGuardedGlobal)
            val hookedA = HookedSqlDriver(env.d1)
            gate.attach(hookedA)
            val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
            val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
            var resA: CharacterStateRepository.ApplyStateResult? = null
            runConcurrentTest {
                val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.SOCIAL_BATTERY_CHANGE, social = 0.2)), nowMs = t0) }
                gate.reached.await()
                val rb = repoB.applyGlobal("c1", listOf(req(EventKinds.RESET, reset = true)), nowMs = t0)
                assertTrue(rb is CharacterStateRepository.ApplyStateResult.Applied)
                gate.release.complete(Unit)
                resA = jobA.await()
            }
            val applied = resA as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(4L, applied.state.revision, "init + energy + reset + social")
            assertClose(0.8, applied.state.energy, eps = 1e-6, msg = "reset 后的默认 energy 保持")
            assertClose(1.0, applied.state.socialBattery, eps = 1e-6, msg = "social 0.8+0.2 在 reset 后应用")
            assertReplayOk(setup, "c1", t0)
        }
    }

    @Test
    fun busyRetryExhaustionReturnsExplicitDatabaseBusyWithoutPartialWrite() = withEnv { env, setup, _, _ ->
        setup.initialize("c1", t0)
        // 每次 A 的 guarded UPDATE 之前都暂停；期间 B 提交一次 → A 两次尝试都遇到 BUSY_SNAPSHOT
        val queue = ArrayDeque<Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>>()
        val r1 = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        val r2 = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        queue.addLast(r1); queue.addLast(r2)
        val hookedA = HookedSqlDriver(env.d1)
        hookedA.beforeExecute = { sql ->
            if (isGuardedGlobal(sql)) {
                val next = if (queue.isNotEmpty()) queue.removeFirst() else null
                if (next != null) {
                    next.first.complete(Unit)
                    runBlocking { next.second.await() }
                }
            }
        }
        val recA = RecordingSqliteErrorClassifier()
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA), recA)
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1)), nowMs = t0) }
            r1.first.await()
            assertTrue(repoB.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1)), nowMs = t0) is CharacterStateRepository.ApplyStateResult.Applied)
            r1.second.complete(Unit)
            r2.first.await()
            assertTrue(repoB.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1)), nowMs = t0) is CharacterStateRepository.ApplyStateResult.Applied)
            r2.second.complete(Unit)
            resA = jobA.await()
        }
        val busy = resA as CharacterStateRepository.ApplyStateResult.DatabaseBusy
        assertEquals(listOf(SqliteLockKind.BUSY, SqliteLockKind.BUSY), recA.seen, "两次尝试均为 SQLITE_BUSY；耗尽后返回 DatabaseBusy")
        assertNotNull(busy.cause)
        assertTrue(busy.cause is SQLiteExceptionErrorCode, "DatabaseBusy 保留原始 SQLite 错误，实际 ${busy.cause::class.simpleName}")
        // A 无部分写入；B 的两次更新都在
        val row = setup.getStateRow("c1")!!
        assertEquals(3L, row.revision, "init + B×2；A 失败未推进")
        assertClose(1.0, row.energy, eps = 1e-6)
        assertEquals(3L, setup.countEvents("c1", StateScope.GLOBAL), "A 失败无事件")
        assertReplayOk(setup, "c1", t0)
    }

    // ===================== Session 并发 =====================

    @Test
    fun concurrentSessionSameSessionUpdatesAndIsolation() = withEnv { env, setup, _, _ ->
        setup.initializeSession("c1", "s1", t0)
        setup.initializeSession("c1", "s2", t0)
        val gate = PauseGate(::isGuardedAny)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        runConcurrentTest {
            // A 改 s1 的 temp_emotion（暂停在 UPDATE 前）；B 先改 s2 的 tension，再改 s1 的 tension
            val jobA = onWorker { repoA.applySession("c1", "s1", listOf(req(EventKinds.TEMP_EMOTION_CHANGE, temp = "awkward" to 0.2)), nowMs = t0) }
            gate.reached.await()
            assertTrue(repoB.applySession("c1", "s2", listOf(req(EventKinds.TENSION_CHANGE, tension = 0.3)), nowMs = t0) is CharacterStateRepository.SessionApplyStateResult.Applied)
            assertTrue(repoB.applySession("c1", "s1", listOf(req(EventKinds.TENSION_CHANGE, tension = 0.1)), nowMs = t0) is CharacterStateRepository.SessionApplyStateResult.Applied)
            gate.release.complete(Unit)
            val ra = jobA.await()
            assertTrue(ra is CharacterStateRepository.SessionApplyStateResult.Applied, "A 重试后应成功：$ra")
        }
        val s1 = setup.getSessionStateRow("c1", "s1")!!
        val s2 = setup.getSessionStateRow("c1", "s2")!!
        assertEquals(3L, s1.revision, "s1: init + tension(B) + temp_emotion(A)")
        assertClose(0.1, s1.tension, eps = 1e-6)
        assertClose(0.2, s1.tempEmotion.single().intensity, eps = 1e-6)
        assertEquals(2L, s2.revision, "s2 只被 B 改一次")
        assertClose(0.3, s2.tension, eps = 1e-6)
        assertTrue(s2.tempEmotion.isEmpty(), "不同 session 不互相覆盖")
        assertEquals(null, setup.getStateRow("c1"), "global 表不受 session 写入影响")
        val s1Events = setup.getEvents("c1", StateScope.SESSION, "s1")
        assertEquals(3, s1Events.size)
        assertTrue(s1Events.all { it.scope == StateScope.SESSION && it.sessionId == "s1" })
        assertEquals(2, setup.getEvents("c1", StateScope.SESSION, "s2").size)
        assertReplayOk(setup, "c1", t0, sessionId = "s1")
        assertReplayOk(setup, "c1", t0, sessionId = "s2")
    }

    @Test
    fun concurrentSameSessionInitYieldsSingleInitEvent() = withEnv { env, setup, _, _ ->
        val gate = PauseGate { it.contains("INSERT INTO character_session_state") }
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.InitSessionResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.initializeSession("c1", "s1", t0) }
            gate.reached.await()
            val rb = repoB.initializeSession("c1", "s1", t0)
            assertTrue(rb is CharacterStateRepository.InitSessionResult.Initialized)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        assertTrue(resA is CharacterStateRepository.InitSessionResult.AlreadyInitialized, "实际 $resA")
        assertEquals(1L, setup.getSessionStateRow("c1", "s1")!!.revision)
        assertEquals(1L, setup.countEvents("c1", StateScope.SESSION, "s1"))
        assertReplayOk(setup, "c1", t0, sessionId = "s1")
    }

    @Test
    fun concurrentSessionResetAndUpdateReplayable() = withEnv { env, setup, _, _ ->
        setup.initializeSession("c1", "s1", t0)
        setup.applySession("c1", "s1", listOf(req(EventKinds.TENSION_CHANGE, tension = 0.3)), nowMs = t0)
        val gate = PauseGate(::isGuardedAny)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.SessionApplyStateResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.applySession("c1", "s1", listOf(req(EventKinds.RESET, reset = true)), nowMs = t0) }
            gate.reached.await()
            val rb = repoB.applySession("c1", "s1", listOf(req(EventKinds.TENSION_CHANGE, tension = 0.2)), nowMs = t0)
            assertTrue(rb is CharacterStateRepository.SessionApplyStateResult.Applied)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        val applied = resA as CharacterStateRepository.SessionApplyStateResult.Applied
        assertEquals(4L, applied.state.revision)
        assertClose(0.0, applied.state.tension)
        assertTrue(applied.state.tempEmotion.isEmpty())
        val events = setup.getEvents("c1", StateScope.SESSION, "s1")
        assertEquals(listOf(EventKinds.INIT, EventKinds.TENSION_CHANGE, EventKinds.TENSION_CHANGE, EventKinds.RESET), events.map { it.kind })
        assertReplayOk(setup, "c1", t0, sessionId = "s1")
    }

    // ===================== Global × Session =====================

    @Test
    fun concurrentGlobalAndSessionWritesStayScoped() = withEnv { env, setup, _, _ ->
        setup.initialize("c1", t0)
        setup.initializeSession("c1", "s1", t0)
        val gate = PauseGate { it.contains("UPDATE character_state SET") }
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.1)), nowMs = t0) }
            gate.reached.await()
            val rb = repoB.applySession("c1", "s1", listOf(req(EventKinds.TENSION_CHANGE, tension = 0.2)), nowMs = t0)
            assertTrue(rb is CharacterStateRepository.SessionApplyStateResult.Applied)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        assertTrue(resA is CharacterStateRepository.ApplyStateResult.Applied, "实际 $resA")
        val g = setup.getStateRow("c1")!!
        val s = setup.getSessionStateRow("c1", "s1")!!
        assertEquals(2L, g.revision)
        assertClose(0.9, g.energy, eps = 1e-6)
        assertEquals(2L, s.revision)
        assertClose(0.2, s.tension, eps = 1e-6)
        assertTrue(g.emotion.isEmpty())
        assertReplayOk(setup, "c1", t0)
        assertReplayOk(setup, "c1", t0, sessionId = "s1")
    }

    // ===================== 时间异常并发 =====================

    private fun setupProtected(env: Env, setup: CharacterStateRepository): Long {
        // rev1 init(t0) → rev2 energy+0.2(t0) → rev3 进入保护(t0+31d)：anchor=last=t0, detected=t0+31d
        setup.initialize("c1", t0)
        setup.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.2)), nowMs = t0)
        val r = setup.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.0)), nowMs = t0 + 31 * d)
            as CharacterStateRepository.ApplyStateResult.Applied
        assertTrue(r.enteredProtection)
        assertTrue(r.state.isProtected)
        assertEquals(t0, r.state.anomalyAnchorAt)
        assertEquals(3L, r.state.revision)
        return t0 + 31 * d // protected 写入时刻
    }

    @Test
    fun confirmExitFirstThenConcurrentWriteRecomputesOnNewMetadata() = withEnv { env, setup, _, _ ->
        val protectedAt = setupProtected(env, setup)
        val confirmNow = protectedAt + 1_000
        val gate = PauseGate(::isGuardedGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val recA = RecordingSqliteErrorClassifier()
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA), recA)
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        var confirmRes: CharacterStateRepository.ConfirmAnomalyExitResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = -0.2)), nowMs = confirmNow + h) }
            gate.reached.await() // A 已读出 protected 状态（rev3, anomaly=1, last=t0）
            val c = repoB.confirmTimeAnomalyExit("c1", nowMs = confirmNow)
            confirmRes = c
            assertTrue(c is CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed, "confirm 应成功：$c")
            gate.release.complete(Unit) // A 的旧快照 UPDATE → BUSY_SNAPSHOT → 回滚重读重算
            resA = jobA.await()
        }
        val confirm = confirmRes as CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed
        assertEquals(confirmNow - t0, confirm.discardedDeltaMs)
        val applied = resA as CharacterStateRepository.ApplyStateResult.Applied
        assertEquals(listOf(SqliteLockKind.BUSY), recA.seen, "A 第一次尝试在 confirm 提交后遇 SQLITE_BUSY（元数据已变）")
        assertTrue(!applied.enteredProtection && !applied.autoExitedProtection, "A 重试后读到 normal 状态")
        assertEquals(4L, applied.state.revision, "confirm 不推进 revision；A 为 rev4")
        assertEquals(0, applied.state.timeAnomaly)
        assertEquals(confirmNow + h, applied.state.lastDecayAt, "A 基于 confirm 后的新基准物化 1h")
        assertEquals(h, applied.decaySpanMs)
        assertClose(0.8 + 0.2 * 2.0.pow(-1.0 / 8.0) - 0.2, applied.state.energy, eps = 1e-5, msg = "先在 confirm 后新基准上衰减 1h 再应用 delta")
        assertEquals(confirmNow - t0, applied.state.anomalyDiscardedMs, "confirm 的 discarded 不得被 A 覆盖")
        assertEquals(confirmNow + h, applied.state.updatedAt)
        assertReplayOk(setup, "c1", confirmNow + h)
        // 确认解除未改 facet / 未写事件：事件 = init + 2（energy+0.2、protection write）+ A 的 rev4 事件
        assertEquals(4L, setup.countEvents("c1", StateScope.GLOBAL))
    }

    @Test
    fun writeFirstThenConcurrentConfirmDetectsRevisionMetadataChange() = withEnv { env, setup, _, _ ->
        val protectedAt = setupProtected(env, setup)
        val confirmNow = protectedAt + 5_000
        val gate = PauseGate(::isConfirmGlobal)
        val hookedB = HookedSqlDriver(env.d2)
        gate.attach(hookedB)
        val repoA = CharacterStateRepository(RhodesDatabase(env.d1))
        val repoB = CharacterStateRepository(RhodesDatabase(hookedB))
        var resB: CharacterStateRepository.ConfirmAnomalyExitResult? = null
        runConcurrentTest {
            val jobB = onWorker { repoB.confirmTimeAnomalyExit("c1", nowMs = confirmNow) }
            gate.reached.await() // B 已读出 protected rev3
            val ra = repoA.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = -0.2)), nowMs = protectedAt + 1_000)
            assertTrue(ra is CharacterStateRepository.ApplyStateResult.Applied)
            assertEquals(4L, (ra as CharacterStateRepository.ApplyStateResult.Applied).state.revision)
            gate.release.complete(Unit) // B 的条件 UPDATE（revision=3）遇并发提交 → 重试重读
            resB = jobB.await()
        }
        val confirmed = resB as CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed
        assertEquals(confirmNow - t0, confirmed.discardedDeltaMs, "discarded = confirmNow - last_decay_at(未变)")
        val row = setup.getStateRow("c1")!!
        assertEquals(0, row.timeAnomaly)
        assertEquals(4L, row.revision, "confirm 不推进 revision；A 的 rev4 保留")
        assertClose(0.8, row.energy, eps = 1e-5, msg = "A 的 delta（1.0-0.2）不得丢失")
        assertEquals(protectedAt + 1_000, row.updatedAt, "confirm 不改 updated_at（仍是 A 的写时间）")
        assertEquals(confirmNow, row.lastDecayAt)
        assertEquals(confirmNow - t0, row.anomalyDiscardedMs)
        assertEquals(4L, setup.countEvents("c1", StateScope.GLOBAL), "confirm 不写事件")
        assertReplayOk(setup, "c1", confirmNow)
    }

    @Test
    fun twoConcurrentConfirmsApplyDiscardedOnce() = withEnv { env, setup, _, _ ->
        val protectedAt = setupProtected(env, setup)
        val confirmNow = protectedAt + 2_000
        val gate = PauseGate(::isConfirmGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ConfirmAnomalyExitResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.confirmTimeAnomalyExit("c1", nowMs = confirmNow + 3_000) }
            gate.reached.await()
            val rb = repoB.confirmTimeAnomalyExit("c1", nowMs = confirmNow)
            assertTrue(rb is CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        // A 重试后读到 normal → AlreadyNormal（幂等，不再累计 discarded）
        assertEquals(CharacterStateRepository.ConfirmAnomalyExitResult.AlreadyNormal, resA, "第二次 confirm 应幂等")
        val row = setup.getStateRow("c1")!!
        assertEquals(0, row.timeAnomaly)
        assertEquals(confirmNow - t0, row.anomalyDiscardedMs, "discarded 只累计一次（B 的 delta），不重复")
        assertEquals(confirmNow, row.lastDecayAt)
        assertEquals(3L, row.revision)
        assertEquals(protectedAt, row.updatedAt)
        assertEquals(3L, setup.countEvents("c1", StateScope.GLOBAL))
        assertReplayOk(setup, "c1", confirmNow)
    }

    @Test
    fun confirmVsResetConcurrentKeepsBothEffects() = withEnv { env, setup, _, _ ->
        val protectedAt = setupProtected(env, setup)
        val confirmNow = protectedAt + 500
        val gate = PauseGate(::isGuardedGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.RESET, reset = true)), nowMs = confirmNow) }
            gate.reached.await()
            val rb = repoB.confirmTimeAnomalyExit("c1", nowMs = confirmNow)
            assertTrue(rb is CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        val applied = resA as CharacterStateRepository.ApplyStateResult.Applied
        assertEquals(4L, applied.state.revision)
        assertEquals(0, applied.state.timeAnomaly)
        assertEquals(confirmNow, applied.state.lastDecayAt)
        assertEquals(confirmNow - t0, applied.state.anomalyDiscardedMs, "confirm 的 discarded 保留")
        assertClose(0.8, applied.state.energy, eps = 1e-6)
        assertReplayOk(setup, "c1", confirmNow)
    }

    @Test
    fun writeCrossing72hAutoExitVsConfirmBothOrders() = withEnv { env, setup, _, _ ->
        // 顺序 1：write（now = anchor+72h，本应自动解除）先暂停；confirm 先提交（now=anchor+6h）；
        //         write 重试后读到 normal（confirm 之后的最近基准），按 normal 物化剩余 elapsed。
        val protectedAt = setupProtected(env, setup)
        val confirmNow = t0 + 6 * h
        val writeNow = t0 + 72 * h
        val gate = PauseGate(::isGuardedGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        runConcurrentTest {
            val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.0)), nowMs = writeNow) }
            gate.reached.await()
            val rb = repoB.confirmTimeAnomalyExit("c1", nowMs = confirmNow)
            assertTrue(rb is CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        val applied = resA as CharacterStateRepository.ApplyStateResult.Applied
        assertTrue(!applied.autoExitedProtection && !applied.enteredProtection)
        assertEquals(confirmNow - t0, applied.state.anomalyDiscardedMs)
        assertEquals(24 * h, applied.decaySpanMs, "elapsed = 72h-6h = 66h → span 24h")
        assertEquals(confirmNow + 24 * h, applied.state.lastDecayAt)
        assertEquals(4L, applied.state.revision)
        assertReplayOk(setup, "c1", writeNow)

        // 顺序 2：write 先提交（now=anchor+20h，走路径 1 自动解除）；随后 confirm → AlreadyNormal（不增加 discarded）
        withEnv { env2, setup2, _, _ ->
            setupProtected(env2, setup2)
            val autoExitNow = t0 + 20 * h
            val w = setup2.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.0)), nowMs = autoExitNow)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(w.autoExitedProtection)
            assertEquals(0L, w.state.anomalyDiscardedMs, "自动解除不增加 discarded")
            assertEquals(20 * h, w.decaySpanMs, "now-anchor=20h ≤72h → 自动解除，span=min(20h,24h)=20h")
            assertEquals(t0 + 20 * h, w.state.lastDecayAt)
            assertEquals(0, w.state.timeAnomaly)
            // 自动解除后再 confirm → AlreadyNormal（不再累计 discarded）
            assertEquals(
                CharacterStateRepository.ConfirmAnomalyExitResult.AlreadyNormal,
                setup2.confirmTimeAnomalyExit("c1", nowMs = t0 + 21 * h),
            )
            assertEquals(0L, setup2.getStateRow("c1")!!.anomalyDiscardedMs)
        }
    }

    @Test
    fun concurrentWritesDuringClockRollbackKeepLastDecayAtMonotonic() = withEnv { env, setup, _, _ ->
        setup.initialize("c1", t0)
        setup.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.2)), nowMs = t0) // energy 1.0, last=t0, rev2
        val gate = PauseGate(::isGuardedGlobal)
        val hookedA = HookedSqlDriver(env.d1)
        gate.attach(hookedA)
        val repoA = CharacterStateRepository(RhodesDatabase(hookedA))
        val repoB = CharacterStateRepository(RhodesDatabase(env.d2))
        var resA: CharacterStateRepository.ApplyStateResult? = null
        val future = t0 + h
        runConcurrentTest {
            // A 的 now 早于 t0（时钟回拨）；B 先提交 now=t0+1h
            val jobA = onWorker { repoA.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = -0.2)), nowMs = t0 - h) }
            gate.reached.await()
            val rb = repoB.applyGlobal("c1", listOf(req(EventKinds.ENERGY_CHANGE, energy = 0.0)), nowMs = future)
            assertTrue(rb is CharacterStateRepository.ApplyStateResult.Applied)
            assertEquals(h, (rb as CharacterStateRepository.ApplyStateResult.Applied).decaySpanMs)
            gate.release.complete(Unit)
            resA = jobA.await()
        }
        val applied = resA as CharacterStateRepository.ApplyStateResult.Applied
        assertEquals(0L, applied.decaySpanMs, "A 重试后 now < last_decay_at → elapsed=0, span=0")
        assertEquals(future, applied.state.lastDecayAt, "last_decay_at 不得倒退")
        val decayedEnergy = 0.8 + 0.2 * 2.0.pow(-1.0 / 8.0)
        assertClose(decayedEnergy - 0.2, applied.state.energy, eps = 1e-5, msg = "B 的 1h 衰减后 A 再应用 -0.2")
        assertEquals(4L, applied.state.revision, "rev1 init → rev2 energy+0.2 → rev3 B → rev4 A")
        assertReplayOk(setup, "c1", future)
    }
}
