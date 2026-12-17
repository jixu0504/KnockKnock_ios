package com.rhodes.privatechat.shared.domain.persona.state

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionRepository
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import platform.Foundation.NSUUID

/**
 * M2-B-01 · Character Runtime 状态持久化真实 SQLite 路径测试（appleTest → macosArm64Test）。
 *
 * 覆盖：fresh schema 39（M2-D 起；原 38）/ 迁移 36→37→38→39（数据保留、sqlite_master 差异、重开幂等、单独调用 Schema.migrate）/
 * Repository 初始化原子性 / 只读不写库 / 更新与事件 / 去重 / 非法请求 / 正常衰减（24h 上限、回拨）/
 * 时间异常保护（进入、冻结、自动解除、用户确认解除、拒绝回拨、discarded 累计、单调性）/
 * 条件更新冲突回滚重试 / 会话隔离与独立 revision / 回放一致性 / 非冲突 DB 错误不伪装为 Conflict。
 *
 * 注意：本阶段未做真实多连接并发 / SQLITE_BUSY / 驱动隔离级别验证（归 M2-C）。
 */
class CharacterStateSqlTest {

    private val t0 = 1_765_929_600_000L
    private val h = 3_600_000L
    private val d = 86_400_000L

    private fun newName(): String = "cs_test_${NSUUID().UUIDString}.db"

    private fun assertClose(expected: Double, actual: Double, eps: Double = 1e-6, msg: String = "") {
        assertTrue(abs(expected - actual) <= eps, "$msg expected $expected but was $actual")
    }

    // ---------- SQL helpers ----------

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

    private fun exec(driver: SqlDriver, sql: String, params: List<Any?> = emptyList()) {
        driver.execute(null, sql, params.size) {
            params.forEachIndexed { i, v ->
                when (v) {
                    is String -> bindString(i, v)
                    is Long -> bindLong(i, v)
                    is Int -> bindLong(i, v.toLong())
                    else -> error("unsupported bind: ${v?.let { it::class.simpleName }}")
                }
            }
        }
    }

    private fun seedOperator(driver: SqlDriver, id: String, privatePrompt: String, groupPrompt: String = "群聊原文") {
        exec(
            driver,
            "INSERT INTO operators(id, name, title, privatePrompt, groupPrompt) VALUES (?, ?, ?, ?, ?)",
            listOf(id, "测试角色", "", privatePrompt, groupPrompt),
        )
    }

    private val profileJson = """{"schema_version":1,"identity":{"role":"档案员"}}"""

    private val m2bTables = listOf("character_state", "character_state_events", "character_session_state")
    private val m2bIndexes = listOf(
        "character_state_events_char_created",
        "character_state_events_session_created",
        "character_state_events_char_rev",
        "character_session_state_session",
    )
    private val m2dTables = listOf("behavior_decisions")
    private val m2dIndexes = listOf(
        "behavior_decisions_char_created",
        "behavior_decisions_turn_id",
        "behavior_decisions_session",
        "behavior_decisions_turn_phase_scope",
    )

    /** 构造 v36 形态：删掉 M2-B 与 M2-D 的运行时表（M2-D 38.sqm 建 behavior_decisions）。 */
    private fun dropM2bObjects(driver: SqlDriver) {
        for (t in m2bTables + m2dTables) exec(driver, "DROP TABLE IF EXISTS $t")
        for (i in m2bIndexes + m2dIndexes) exec(driver, "DROP INDEX IF EXISTS $i")
    }

    private fun objectNames(driver: SqlDriver): Set<String> =
        queryStrings(driver, "SELECT type || '|' || name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'").toSet()

    private fun counterRepo(db: RhodesDatabase): CharacterStateRepository {
        var n = 0
        return CharacterStateRepository(db) { "evt_${++n}" }
    }

    // ===================== 1. Schema / Migration =====================

    @Test
    fun freshSchema39HasRuntimeTablesAndIndexes() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            assertEquals(39L, RhodesDatabase.Schema.version, "38 个迁移 + 1 = 39（M2-D 38.sqm）")
            assertEquals(39L, queryLong(driver, "PRAGMA user_version"))
            val tables = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            for (t in m2bTables + m2dTables) assertTrue(t in tables, "缺少表 $t")
            val indexes = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='index'").toSet()
            for (i in m2bIndexes + m2dIndexes) assertTrue(i in indexes, "缺少索引 $i")
            assertTrue("character_definitions" in tables)
        } finally {
            driver.close()
        }
    }

    @Test
    fun migrate36To38PreservesCharacterDefinitionsAndLegacyPrompts() {
        val name = newName()
        val legacyPrivate = "  原始人设：保留空格\n与换行  "
        val legacyGroup = "\n群聊原文  "
        var beforeObjects: Set<String>
        var defProfile: String
        var defHash: String
        val d1 = NativeSqliteDriver(RhodesDatabase.Schema, name)
        try {
            seedOperator(d1, "op_m", legacyPrivate, legacyGroup)
            val db = RhodesDatabase(d1)
            val defRepo = CharacterDefinitionRepository(db)
            val rec = (defRepo.createVersion("op_m", profileJson, nowMs = t0, activate = true) as CharacterDefinitionRepository.CreateResult.Created).record
            defProfile = rec.profileJson
            defHash = rec.privatePromptHash
            // 构造 v36 形态：删掉三张 M2-B 表与索引，user_version=36
            dropM2bObjects(d1)
            exec(d1, "PRAGMA user_version = 36")
            beforeObjects = objectNames(d1)
            assertEquals(36L, queryLong(d1, "PRAGMA user_version"))
        } finally {
            d1.close()
        }
        val d2 = NativeSqliteDriver(RhodesDatabase.Schema, name)
        try {
            assertEquals(39L, queryLong(d2, "PRAGMA user_version"), "36 → 39 自动迁移后 user_version")
            val after = objectNames(d2)
            val expectedNew = setOf(
                "table|character_state",
                "table|character_state_events",
                "table|character_session_state",
                "table|behavior_decisions",
                "index|character_state_events_char_created",
                "index|character_state_events_session_created",
                "index|character_state_events_char_rev",
                "index|character_session_state_session",
                "index|behavior_decisions_char_created",
                "index|behavior_decisions_turn_id",
                "index|behavior_decisions_session",
                "index|behavior_decisions_turn_phase_scope",
            )
            assertEquals(expectedNew, after - beforeObjects, "迁移新增对象应恰为 4 表 + 8 索引")
            assertEquals(beforeObjects, after - expectedNew, "其余原有对象必须保持不变")
            // 既有数据保留（字节级）
            assertEquals(legacyPrivate, queryStrings(d2, "SELECT privatePrompt FROM operators WHERE id='op_m'").single())
            assertEquals(legacyGroup, queryStrings(d2, "SELECT groupPrompt FROM operators WHERE id='op_m'").single())
            val db = RhodesDatabase(d2)
            val defRepo = CharacterDefinitionRepository(db)
            val v1 = defRepo.getVersion("op_m", 1L)!!
            assertEquals(defProfile, v1.profileJson)
            assertEquals(defHash, v1.privatePromptHash)
            assertTrue(defRepo.getActive("op_m") is com.rhodes.privatechat.shared.domain.persona.definition.ActiveDefinitionLookup.Valid)
            // 迁移后状态基础设施可用
            val repo = counterRepo(db)
            assertTrue(repo.initialize("op_m", t0) is CharacterStateRepository.InitStateResult.Initialized)
        } finally {
            d2.close()
        }
    }

    @Test
    fun migrationsRunIndividuallyFrom36To37And37To38() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            seedOperator(driver, "op_i", "原文")
            dropM2bObjects(driver)
            exec(driver, "PRAGMA user_version = 36")
            // 单独执行 36.sqm：36 → 37
            RhodesDatabase.Schema.migrate(driver, 36L, 37L)
            var tables = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            assertTrue("character_state" in tables && "character_state_events" in tables, "36→37 应创建 character_state + events")
            assertTrue("character_session_state" !in tables, "36→37 不应创建 character_session_state")
            val idxAfter37 = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='index'").toSet()
            assertTrue("character_state_events_char_rev" in idxAfter37 && "character_session_state_session" !in idxAfter37)
            // 单独执行 37.sqm：37 → 38
            RhodesDatabase.Schema.migrate(driver, 37L, 38L)
            tables = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            assertTrue("character_session_state" in tables, "37→38 应创建 character_session_state")
            val idxAfter38 = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='index'").toSet()
            assertTrue("character_session_state_session" in idxAfter38)
        } finally {
            driver.close()
        }
    }

    @Test
    fun reopenAfterMigrationIsIdempotent() {
        val name = newName()
        val d1 = NativeSqliteDriver(RhodesDatabase.Schema, name)
        var eventsCount: Long
        var stateRev: Long
        var energy: Double
        try {
            seedOperator(d1, "op_r", "原文R")
            dropM2bObjects(d1)
            exec(d1, "PRAGMA user_version = 36")
        } finally {
            d1.close()
        }
        val d2 = NativeSqliteDriver(RhodesDatabase.Schema, name)
        try {
            assertEquals(39L, queryLong(d2, "PRAGMA user_version"))
            val repo = counterRepo(RhodesDatabase(d2))
            assertTrue(repo.initialize("op_r", t0) is CharacterStateRepository.InitStateResult.Initialized)
            val ap = repo.applyGlobal(
                "op_r",
                listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)),
                nowMs = t0 + 10_000,
            )
            assertTrue(ap is CharacterStateRepository.ApplyStateResult.Applied)
            eventsCount = repo.countEvents("op_r", StateScope.GLOBAL)
            stateRev = repo.getStateRow("op_r")!!.revision
            energy = repo.getStateRow("op_r")!!.energy
        } finally {
            d2.close()
        }
        val d3 = NativeSqliteDriver(RhodesDatabase.Schema, name)
        try {
            assertEquals(39L, queryLong(d3, "PRAGMA user_version"), "重开仍为 39（不重复迁移）")
            val tables = queryStrings(d3, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            for (t in m2bTables) assertTrue(t in tables)
            assertEquals("原文R", queryStrings(d3, "SELECT privatePrompt FROM operators WHERE id='op_r'").single())
            val repo = counterRepo(RhodesDatabase(d3))
            val row = repo.getStateRow("op_r")!!
            assertEquals(stateRev, row.revision)
            assertEquals(energy, row.energy)
            assertEquals(eventsCount, repo.countEvents("op_r", StateScope.GLOBAL))
            assertTrue(repo.initialize("op_r", t0) is CharacterStateRepository.InitStateResult.AlreadyInitialized)
        } finally {
            d3.close()
        }
    }

    // ===================== 2. 初始化 / 读取 =====================

    @Test
    fun initializeWritesStateAndInitEventAtomically() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            val res = repo.initialize("c1", t0) as CharacterStateRepository.InitStateResult.Initialized
            val s = res.state
            assertEquals(1L, s.revision)
            assertEquals(0L, s.lastDecayAt - t0)
            assertEquals(t0, s.updatedAt)
            assertClose(0.8, s.energy)
            assertClose(0.8, s.socialBattery)
            assertTrue(s.emotion.isEmpty() && !s.isProtected)
            assertEquals(0L, s.anomalyDiscardedMs)
            val e = res.event
            assertEquals(EventKinds.INIT, e.kind)
            assertEquals(1L, e.snapshotRev)
            assertEquals(0L, e.decaySpanMs)
            assertEquals("{}", e.beforeJson)
            assertEquals("""{"emotion":[],"energy":0.8,"social_battery":0.8}""", e.afterJson)
            assertEquals(StateScope.GLOBAL, e.scope)
            assertEquals(EventPhase.SYSTEM, e.phase)
            assertEquals(1L, repo.countEvents("c1", StateScope.GLOBAL))

            // 幂等：重复初始化不产生新事件、不改 revision
            val again = repo.initialize("c1", t0 + 5) as CharacterStateRepository.InitStateResult.AlreadyInitialized
            assertEquals(1L, again.state.revision)
            assertEquals(1L, repo.countEvents("c1", StateScope.GLOBAL))
            // 读时衰减不写库；初始化后一小时的读视图
            val view = repo.readGlobal("c1", t0 + h)!!
            assertEquals(1L, view.snapshot.revision)
            assertClose(0.8, view.decayed.energy)
            assertEquals(h, view.effectiveElapsedMs)
        } finally {
            driver.close()
        }
    }

    @Test
    fun applyWritesEventWithDedupeKeyAndDecaySpan() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val now = t0 + 2 * h
            val res = repo.applyGlobal(
                "c1",
                listOf(StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.3, cause = "被夸"), EmotionDelta("sadness", 0.1)))),
                nowMs = now,
                phase = EventPhase.PRE,
                turnId = "t1",
                source = EventSource.RULE,
                decisionId = "d1",
                cause = "pre_turn",
            ) as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(2L, res.state.revision)
            assertEquals(2 * h, res.decaySpanMs, "elapsed=2h → span=min(2h,24h)=2h")
            assertEquals(t0 + 2 * h, res.state.lastDecayAt)
            assertEquals(now, res.state.updatedAt)
            assertEquals(1, res.events.size)
            val e = res.events.single()
            assertEquals(EventKinds.EMOTION_CHANGE, e.kind)
            assertEquals(2L, e.snapshotRev)
            assertEquals(2 * h, e.decaySpanMs)
            assertEquals("global|c1||t1|pre|emotion_change", e.dedupeKey)
            assertEquals("d1", e.decisionId)
            assertEquals("pre_turn", e.cause)
            assertEquals("""{"emotion":[]}""", e.beforeJson)
            assertTrue(e.afterJson.contains("\"joy\"") && e.afterJson.contains("0.3") && !e.afterJson.contains("energy"), "after 只含本 facet：${e.afterJson}")
            val emo = res.state.emotion.associate { it.type to it.intensity }
            assertClose(0.3, emo.getValue("joy"))
            assertClose(0.1, emo.getValue("sadness"))
            // 事件读回（getEvents / getEventsForRevision 一致）
            assertEquals(2, repo.getEvents("c1", StateScope.GLOBAL).size)
            assertEquals(1, repo.getEventsForRevision("c1", StateScope.GLOBAL, "", 2L).size)
            assertNotNull(repo.findEventByDedupeKey("global|c1||t1|pre|emotion_change"))
            assertEquals(res.state, repo.getStateRow("c1"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun dedupeReturnsAlreadyAppliedAndDoesNotWrite() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val req = listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1))
            val first = repo.applyGlobal("c1", req, nowMs = t0 + 100, phase = EventPhase.PRE, turnId = "t1")
            assertTrue(first is CharacterStateRepository.ApplyStateResult.Applied)
            val eventsAfterFirst = repo.countEvents("c1", StateScope.GLOBAL)
            val revAfterFirst = repo.getStateRow("c1")!!.revision
            // 同 turn/phase/kind → dedupe 命中 → 幂等 no-op
            val second = repo.applyGlobal("c1", req, nowMs = t0 + 200, phase = EventPhase.PRE, turnId = "t1")
            assertTrue(second is CharacterStateRepository.ApplyStateResult.AlreadyApplied, "应 AlreadyApplied，实际 $second")
            assertEquals((first as CharacterStateRepository.ApplyStateResult.Applied).events.map { it.eventId }, second.eventIds)
            assertEquals(revAfterFirst, repo.getStateRow("c1")!!.revision, "dedupe 命中不得推进 revision")
            assertEquals(eventsAfterFirst, repo.countEvents("c1", StateScope.GLOBAL), "dedupe 命中不得新增事件")
            // 不同 phase → 不同 dedupe key → 可再写
            val third = repo.applyGlobal("c1", req, nowMs = t0 + 300, phase = EventPhase.POST, turnId = "t1")
            assertTrue(third is CharacterStateRepository.ApplyStateResult.Applied)
            assertEquals(revAfterFirst + 1, repo.getStateRow("c1")!!.revision)
            // 无 turnId → dedupe_key 为 NULL，重复写入不被去重
            val a = repo.applyGlobal("c1", req, nowMs = t0 + 400, phase = EventPhase.PRE, turnId = "")
            val b = repo.applyGlobal("c1", req, nowMs = t0 + 500, phase = EventPhase.PRE, turnId = "")
            assertTrue(a is CharacterStateRepository.ApplyStateResult.Applied && b is CharacterStateRepository.ApplyStateResult.Applied)
            assertTrue((a as CharacterStateRepository.ApplyStateResult.Applied).events.single().dedupeKey == null)
        } finally {
            driver.close()
        }
    }

    @Test
    fun invalidRequestsRejectedWithoutAnyWrite() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            // Decision-01：首次写自动 bootstrap；但无效请求必须整体回滚（不留下 init 快照/事件）
            val invalidFirst = repo.applyGlobal("missing", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.5)), t0)
            assertEquals("STEP_DELTA_EXCEEDED", (invalidFirst as CharacterStateRepository.ApplyStateResult.InvalidRequest).code)
            assertTrue(repo.getStateRow("missing") == null, "无效首次写不得留下快照行")
            assertEquals(0L, repo.countEvents("missing", StateScope.GLOBAL), "无效首次写不得留下 init 事件")
            repo.initialize("c1", t0)
            val before = repo.getStateRow("c1")!!

            val badKind = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = "hack", energyDelta = 0.1)), t0 + 1)
            assertTrue(badKind is CharacterStateRepository.ApplyStateResult.InvalidRequest)
            val tooBig = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.5)), t0 + 1)
            assertEquals("STEP_DELTA_EXCEEDED", (tooBig as CharacterStateRepository.ApplyStateResult.InvalidRequest).code)
            val conflict = repo.applyGlobal(
                "c1",
                listOf(
                    StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1),
                    StateChangeRequest(kind = EventKinds.ENERGY_AND_BATTERY_CHANGE, energyDelta = 0.1, socialBatteryDelta = 0.1),
                ),
                t0 + 1,
            )
            assertEquals("FACET_CONFLICT", (conflict as CharacterStateRepository.ApplyStateResult.InvalidRequest).code)
            // session-only kind 在 global 被拒
            val wrongScope = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.1)), t0 + 1)
            assertTrue(wrongScope is CharacterStateRepository.ApplyStateResult.InvalidRequest)
            val badPhase = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), t0 + 1, phase = "weird")
            assertTrue(badPhase is CharacterStateRepository.ApplyStateResult.InvalidRequest)

            assertEquals(before, repo.getStateRow("c1"), "非法请求不得改快照")
            assertEquals(1L, repo.countEvents("c1", StateScope.GLOBAL), "非法请求不得写事件")
        } finally {
            driver.close()
        }
    }

    // ===================== 3. 时间衰减 / 保护 =====================

    @Test
    fun normalDecayCapsSpanAt24hAndClockRollbackDoesNotDecay() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            // t0：energy 0.8 + 0.2 = 1.0（span 0）
            val boosted = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), t0 + 1)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertClose(1.0, boosted.state.energy)
            assertEquals(t0 + 1, boosted.state.lastDecayAt)

            // t0+1 + 48h：elapsed=48h，span 封顶 24h → 0.8 + 0.2*2^(-24/8) = 0.825
            val now = t0 + 1 + 48 * h
            val res = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), now)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(24 * h, res.decaySpanMs)
            assertClose(0.825, res.state.energy, msg = "span 24h 衰减")
            assertEquals(t0 + 1 + 24 * h, res.state.lastDecayAt, "last_decay_at += span（余量留到下次写入）")
            assertEquals(24 * h, res.events.single().decaySpanMs)

            // 时间回拨：now < last_decay_at → elapsed=0，span=0，不再衰减
            val back = t0 + 10 * h
            val rb = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), back)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(0L, rb.decaySpanMs)
            assertClose(0.825, rb.state.energy)
            assertEquals(t0 + 1 + 24 * h, rb.state.lastDecayAt, "回拨不得让 last_decay_at 倒退")
            // 读视图同样不衰减、倒退不扣
            val view = repo.readGlobal("c1", back)!!
            assertEquals(0L, view.effectiveElapsedMs)
            assertClose(0.825, view.decayed.energy)
            // 读不写库
            assertEquals(rb.state, repo.getStateRow("c1"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun longOfflineEntersProtectionAndFreezesDecay() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), t0 + 1)
            val before = repo.getStateRow("c1")!!
            val now = t0 + 1 + 31 * d
            val res = repo.applyGlobal(
                "c1",
                listOf(StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.2)))),
                now,
            ) as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(res.enteredProtection)
            assertEquals(0L, res.decaySpanMs, "进入保护当次 span=0（冻结衰减）")
            assertEquals(CharacterStateDefaults.PROTECTED, res.state.timeAnomaly)
            assertEquals(before.lastDecayAt, res.state.anomalyAnchorAt, "anchor = 进入时的 last_decay_at")
            assertEquals(now, res.state.anomalyDetectedAt)
            assertEquals(before.lastDecayAt, res.state.lastDecayAt, "保护期间 last_decay_at 不推进")
            assertClose(1.0, res.state.energy, msg = "保护期间不衰减")
            assertEquals(now, res.state.updatedAt)
            assertEquals(before.revision + 1, res.state.revision, "非时间状态变化仍正常提交")
            assertEquals(0L, res.state.anomalyDiscardedMs)
            assertEquals(0L, res.events.single().decaySpanMs)

            // 保护期间继续写入：仍冻结、仍保护、anchor 不变
            val res2 = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = -0.1)), now + h)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(0L, res2.decaySpanMs)
            assertTrue(res2.state.isProtected)
            assertEquals(before.lastDecayAt, res2.state.anomalyAnchorAt)
            assertClose(0.9, res2.state.energy, msg = "delta 正常应用，但没有时间衰减")
            assertEquals(before.revision + 2, res2.state.revision)
            // 读视图：protected → effectiveElapsed 0
            val view = repo.readGlobal("c1", now + 5 * d)!!
            assertEquals(0L, view.effectiveElapsedMs)
            assertClose(0.9, view.decayed.energy)
        } finally {
            driver.close()
        }
    }

    @Test
    fun autoExitFromProtectionAppliesNormalSpanAfterClockRestored() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), t0 + 1)
            // 进入保护（anchor = t0+1，last_decay_at = t0+1）
            val entered = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), t0 + 1 + 31 * d)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(entered.enteredProtection)

            // 时钟纠正到 anchor + 10h（≤72h）→ 自动解除并按 normal 物化 span=min(10h,24h)
            val fixedNow = t0 + 1 + 10 * h
            val res = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), fixedNow)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(res.autoExitedProtection)
            assertEquals(0, res.state.timeAnomaly, "自动解除保护态")
            assertEquals(0L, res.state.anomalyAnchorAt)
            assertEquals(0L, res.state.anomalyDetectedAt)
            assertEquals(10 * h, res.decaySpanMs)
            assertClose(0.8 + 0.2 * 2.0.pow(-10.0 / 8.0), res.state.energy, msg = "自动解除按 normal 衰减")
            assertEquals(t0 + 1 + 10 * h, res.state.lastDecayAt)
            assertEquals(10 * h, res.events.single().decaySpanMs)
            assertEquals(0L, res.state.anomalyDiscardedMs, "自动解除不增加 anomaly_discarded_ms")
        } finally {
            driver.close()
        }
    }

    @Test
    fun autoExitBoundaryIs72hFromAnchor() {
        // anchor + 72h 整 → 允许自动解除；anchor + 72h + 1ms → 仍保护
        fun protect(driver: SqlDriver): CharacterStateRepository {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val r = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), t0 + 31 * d)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(r.enteredProtection)
            assertEquals(t0, r.state.anomalyAnchorAt)
            return repo
        }
        val dA = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = protect(dA)
            val res = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), t0 + 72 * h)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(res.autoExitedProtection, "now - anchor == 72h 应允许自动解除")
            assertEquals(24 * h, res.decaySpanMs, "72h 跨度按 24h 上限物化")
        } finally {
            dA.close()
        }
        val dB = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = protect(dB)
            val res = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), t0 + 72 * h + 1)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(!res.autoExitedProtection && res.state.isProtected, "超过 72h 不自动解除")
            assertEquals(0L, res.decaySpanMs)
            assertEquals(t0, res.state.lastDecayAt)
        } finally {
            dB.close()
        }
    }

    @Test
    fun userConfirmExitIsMetadataOnlyAndIdempotent() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), t0 + 1)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.3)))), t0 + 1 + 31 * d)
            val before = repo.getStateRow("c1")!!
            assertTrue(before.isProtected)
            val eventsBefore = repo.countEvents("c1", StateScope.GLOBAL)
            val now = t0 + 1 + 31 * d + 5_000
            val res = repo.confirmTimeAnomalyExit("c1", nowMs = now)
            val c = res as CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed
            val expectedDelta = now - before.lastDecayAt
            assertEquals(expectedDelta, c.discardedDeltaMs)
            assertEquals(now, c.lastDecayAtAfter)
            assertEquals(before.anomalyDiscardedMs + expectedDelta, c.anomalyDiscardedMsTotal)
            val after = repo.getStateRow("c1")!!
            assertEquals(0, after.timeAnomaly)
            assertEquals(0L, after.anomalyAnchorAt)
            assertEquals(0L, after.anomalyDetectedAt)
            assertEquals(before.revision, after.revision, "确认解除不推进 revision")
            assertEquals(before.updatedAt, after.updatedAt, "确认解除不修改 updated_at")
            assertEquals(before.emotion, after.emotion, "确认解除不改 facet（emotion）")
            assertEquals(before.energy, after.energy)
            assertEquals(before.socialBattery, after.socialBattery)
            assertEquals(now, after.lastDecayAt, "last_decay_at = now（重新建立时间基准）")
            assertEquals(before.anomalyDiscardedMs + expectedDelta, after.anomalyDiscardedMs, "anomaly_discarded_ms 累加")
            assertEquals(eventsBefore, repo.countEvents("c1", StateScope.GLOBAL), "确认解除不写 StateEvent")
            // 重复确认 → 幂等 no-op，不重复累计
            val again = repo.confirmTimeAnomalyExit("c1", nowMs = now + 10_000)
            assertEquals(CharacterStateRepository.ConfirmAnomalyExitResult.AlreadyNormal, again)
            assertEquals(after, repo.getStateRow("c1"))
            // 回放仍一致
            val check = repo.verifyGlobalConsistency("c1", nowMs = now)
            assertTrue(check is ReplayOutcome.Ok, "确认解除后回放应一致：$check")
        } finally {
            driver.close()
        }
    }

    @Test
    fun confirmRefusedWhenClockBehindLastDecayAt() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), t0 + 31 * d)
            val before = repo.getStateRow("c1")!!
            assertTrue(before.isProtected)
            val refused = repo.confirmTimeAnomalyExit("c1", nowMs = before.lastDecayAt - 1)
            assertEquals(CharacterStateRepository.ConfirmAnomalyExitResult.RefusedClockBehind, refused, "now < last_decay_at 必须拒绝")
            assertEquals(before, repo.getStateRow("c1"), "拒绝时所有字段保持不变（禁止 max() 绕过）")
            // 时钟纠正到 == last_decay_at → 允许，discarded 增量 0
            val ok = repo.confirmTimeAnomalyExit("c1", nowMs = before.lastDecayAt)
            val c = ok as CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed
            assertEquals(0L, c.discardedDeltaMs)
            assertEquals(before.lastDecayAt, c.lastDecayAtAfter)
            assertEquals(before.anomalyDiscardedMs, c.anomalyDiscardedMsTotal)
            assertEquals(0, repo.getStateRow("c1")!!.timeAnomaly)
            // 对不存在角色 → NotFound
            assertEquals(CharacterStateRepository.ConfirmAnomalyExitResult.NotFound, repo.confirmTimeAnomalyExit("missing", nowMs = t0))
        } finally {
            driver.close()
        }
    }

    @Test
    fun discardedAccumulatesAcrossEpisodesAndLastDecayAtIsMonotonic() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val lastSeen = ArrayList<Long>()
            lastSeen += repo.getStateRow("c1")!!.lastDecayAt

            // 第一次保护 → 确认解除
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), t0 + 31 * d)
            lastSeen += repo.getStateRow("c1")!!.lastDecayAt
            val now1 = t0 + 31 * d + 1000
            val c1 = repo.confirmTimeAnomalyExit("c1", nowMs = now1) as CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed
            assertEquals(now1 - t0, c1.discardedDeltaMs)
            lastSeen += repo.getStateRow("c1")!!.lastDecayAt

            // 第二次保护（从 now1 起 31 天后）→ 确认解除
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), now1 + 31 * d)
            lastSeen += repo.getStateRow("c1")!!.lastDecayAt
            val now2 = now1 + 31 * d + 7_000
            val c2 = repo.confirmTimeAnomalyExit("c1", nowMs = now2) as CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed
            assertEquals(now2 - now1, c2.discardedDeltaMs)
            assertEquals(c1.anomalyDiscardedMsTotal + (now2 - now1), c2.anomalyDiscardedMsTotal, "discarded 只累计用户确认解除放弃的非负跨度")
            lastSeen += repo.getStateRow("c1")!!.lastDecayAt
            // last_decay_at 全程单调不减
            for (i in 1 until lastSeen.size) {
                assertTrue(lastSeen[i] >= lastSeen[i - 1], "last_decay_at 必须单调不减：$lastSeen")
            }
            assertEquals(0, repo.getStateRow("c1")!!.timeAnomaly)
        } finally {
            driver.close()
        }
    }

    // ===================== 4. 条件更新 / 回滚 / 重试 =====================

    @Test
    fun conditionalUpdateFailureRollsBackWholeTransactionAndRetries() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val before = repo.getStateRow("c1")!!
            // 让 rev 1 → 2 的条件 UPDATE 被数据库忽略（模拟并发 CAS 未命中的「可识别冲突」）
            exec(
                driver,
                "CREATE TRIGGER block_state_upd BEFORE UPDATE ON character_state WHEN OLD.revision = 1 AND NEW.revision = 2 BEGIN SELECT RAISE(IGNORE); END",
            )
            val now = t0 + h
            val res = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), now, turnId = "t1")
            assertEquals(CharacterStateRepository.ApplyStateResult.Conflict, res, "条件 UPDATE 0 行 → 重试耗尽 → Conflict")
            // 整个事务回滚：快照与事件都不得部分提交
            assertEquals(before, repo.getStateRow("c1"), "冲突后快照必须保持不变")
            assertEquals(1L, repo.countEvents("c1", StateScope.GLOBAL), "冲突后不得残留事件（含回滚）")
            // 冲突源移除后重试即可成功（重新读取并重算）
            exec(driver, "DROP TRIGGER block_state_upd")
            val ok = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), now, turnId = "t1")
                as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(2L, ok.state.revision)
            assertClose(0.9, ok.state.energy)
            assertEquals(2, repo.countEvents("c1", StateScope.GLOBAL))
        } finally {
            driver.close()
        }
    }

    @Test
    fun nonConflictDatabaseErrorIsNotReportedAsConflict() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            exec(driver, "DROP TABLE character_state")
            val res = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), t0 + 1)
            assertTrue(res is CharacterStateRepository.ApplyStateResult.DatabaseError, "真实 DB 故障应 DatabaseError，实际 $res")
            assertNotNull((res as CharacterStateRepository.ApplyStateResult.DatabaseError).cause.message)
            val conf = repo.confirmTimeAnomalyExit("c1", nowMs = t0 + 1)
            assertTrue(conf is CharacterStateRepository.ConfirmAnomalyExitResult.DatabaseError)
        } finally {
            driver.close()
        }
    }

    // ===================== 5. 会话级状态 =====================

    @Test
    fun sessionStateIsIsolatedFromGlobalAndHasOwnRevision() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            // 未初始化的会话：只读返回默认内存态（revision=0，不写库）
            val defaultView = repo.readSession("c1", "ghost", t0)
            assertEquals(0L, defaultView.snapshot.revision)
            assertTrue(repo.getSessionStateRow("c1", "ghost") == null, "默认读不得写库")
            val initS1 = repo.initializeSession("c1", "s1", t0) as CharacterStateRepository.InitSessionResult.Initialized
            assertEquals(1L, initS1.state.revision)
            assertEquals(0.0, initS1.state.tension)
            assertEquals(EventKinds.INIT, initS1.event.kind)
            assertEquals(StateScope.SESSION, initS1.event.scope)
            assertEquals("s1", initS1.event.sessionId)
            assertEquals("""{"tension":0.0,"temp_emotion":[]}""", initS1.event.afterJson)
            repo.initializeSession("c1", "s2", t0)

            val res = repo.applySession(
                "c1", "s1",
                listOf(
                    StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.3),
                    StateChangeRequest(kind = EventKinds.TEMP_EMOTION_CHANGE, tempEmotionDeltas = listOf(EmotionDelta("awkward", 0.3))),
                ),
                nowMs = t0 + 10_000,
                phase = EventPhase.PRE,
                turnId = "t1",
            ) as CharacterStateRepository.SessionApplyStateResult.Applied
            assertEquals(2L, res.state.revision)
            assertClose(0.3, res.state.tension)
            assertEquals(listOf("awkward"), res.state.tempEmotion.map { it.type })
            assertClose(0.3, res.state.tempEmotion.single().intensity)
            assertEquals(2, res.events.size, "同 revision 两个不同 kind 事件")
            assertEquals(setOf(EventKinds.TENSION_CHANGE, EventKinds.TEMP_EMOTION_CHANGE), res.events.map { it.kind }.toSet())
            assertTrue(res.events.all { it.snapshotRev == 2L && it.scope == StateScope.SESSION && it.sessionId == "s1" })
            assertEquals("session|c1|s1|t1|pre|tension_change", res.events.first { it.kind == EventKinds.TENSION_CHANGE }.dedupeKey)
            // 全局与会话互相隔离
            assertEquals(1L, repo.getStateRow("c1")!!.revision, "会话写不得改全局 revision")
            assertEquals(1L, repo.getSessionStateRow("c1", "s2")!!.revision, "s2 不受 s1 影响")
            // 事件范围隔离：全局 scope 只有 1 条 init；s1 会话 = init + 2 条；s2 会话 = 仅 init
            assertEquals(1L, repo.countEvents("c1", StateScope.GLOBAL))
            assertEquals(3L, repo.countEvents("c1", StateScope.SESSION, "s1"))
            assertEquals(1L, repo.countEvents("c1", StateScope.SESSION, "s2"))
            // 会话读视图：30min 后 tension 减半，快照不变
            val view = repo.readSession("c1", "s1", t0 + 10_000 + 30 * 60_000)!!
            assertClose(0.15, view.decayed.tension)
            assertClose(0.3, view.snapshot.tension)
            // 会话去重
            val dup = repo.applySession("c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.3)), t0 + 20_000, phase = EventPhase.PRE, turnId = "t1")
            assertTrue(dup is CharacterStateRepository.SessionApplyStateResult.AlreadyApplied)
            assertEquals(2L, repo.getSessionStateRow("c1", "s1")!!.revision)
        } finally {
            driver.close()
        }
    }

    @Test
    fun sessionTimeProtectionAndConfirmExit() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initializeSession("c1", "s1", t0)
            val res = repo.applySession(
                "c1", "s1",
                listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.2)),
                nowMs = t0 + 31 * d,
            ) as CharacterStateRepository.SessionApplyStateResult.Applied
            assertTrue(res.enteredProtection)
            assertEquals(0L, res.decaySpanMs)
            assertEquals(t0, res.state.anomalyAnchorAt)
            assertClose(0.2, res.state.tension)
            val revBefore = res.state.revision
            val updatedBefore = res.state.updatedAt
            val now = t0 + 31 * d + 100
            val c = repo.confirmTimeAnomalyExit("c1", sessionId = "s1", nowMs = now) as CharacterStateRepository.ConfirmAnomalyExitResult.Confirmed
            assertEquals(now - t0, c.discardedDeltaMs)
            val after = repo.getSessionStateRow("c1", "s1")!!
            assertEquals(0, after.timeAnomaly)
            assertEquals(now, after.lastDecayAt)
            assertEquals(revBefore, after.revision)
            assertEquals(updatedBefore, after.updatedAt)
            assertEquals(c.discardedDeltaMs, after.anomalyDiscardedMs)
            // 会话回放一致
            val check = repo.verifySessionConsistency("c1", "s1", nowMs = now)
            assertTrue(check is ReplayOutcome.Ok, "session 回放应一致：$check")
            // sessionId == null 对全局生效、不影响会话；对未初始化 → NotFound
            assertEquals(CharacterStateRepository.ConfirmAnomalyExitResult.NotFound, repo.confirmTimeAnomalyExit("c1", sessionId = null, nowMs = now))
        } finally {
            driver.close()
        }
    }

    // ===================== 6. 回放 / 一致性 =====================

    @Test
    fun multiRevisionReplayMatchesSnapshotAndDetectsCorruption() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            // rev2：同 revision 两个事件（energy_change + social_battery_change）
            repo.applyGlobal(
                "c1",
                listOf(
                    StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1),
                    StateChangeRequest(kind = EventKinds.SOCIAL_BATTERY_CHANGE, socialBatteryDelta = 0.1),
                ),
                nowMs = t0 + 1,
                phase = EventPhase.PRE,
                turnId = "t1",
            )
            // rev3：9 小时后（span=9h）加情绪
            repo.applyGlobal(
                "c1",
                listOf(StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.3)))),
                nowMs = t0 + 1 + 9 * h,
                phase = EventPhase.POST,
                turnId = "t1",
            )
            val now = t0 + 1 + 9 * h
            val ok = repo.verifyGlobalConsistency("c1", nowMs = now)
            assertTrue(ok is ReplayOutcome.Ok, "回放应一致：$ok")
            ok as ReplayOutcome.Ok
            assertEquals(3L, ok.lastRevision)
            val snap = repo.getStateRow("c1")!!
            // 同 revision 的两个事件只共用一次衰减（rev2 span=1ms；rev3 span=9h 只衰减一次）
            // 基线能量 = 0.8 + 0.1 * 2^(-9h/8h)（若每个事件各衰减一次会得到更小值）
            val expectedBaselineEnergy = 0.8 + 0.1 * 2.0.pow(-9.0 / 8.0)
            val expectedBaselineBattery = 0.85 + (0.9 - 0.85) * 2.0.pow(-9.0 / 2.0)
            assertClose(expectedBaselineEnergy, ok.baseline.energy, eps = 1e-4)
            assertClose(expectedBaselineBattery, ok.baseline.socialBattery, eps = 1e-4)
            assertClose(0.3, ok.baseline.emotion.single().intensity)
            assertClose(snap.energy, ok.current.energy)
            assertClose(snap.socialBattery, ok.current.socialBattery)
            // 读时视图（再过 8h）与回放 current 一致：0.8 + 0.1 * 2^(-17h/8h)
            val later = t0 + 1 + 17 * h
            val ok2 = repo.verifyGlobalConsistency("c1", nowMs = later) as ReplayOutcome.Ok
            assertClose(0.8 + 0.1 * 2.0.pow(-17.0 / 8.0), ok2.current.energy, eps = 1e-4)
            // 篡改快照 → 回放不一致（不静默跳过、不自动覆盖）
            exec(driver, "UPDATE character_state SET energy = 0.5 WHERE character_id = 'c1'")
            val bad = repo.verifyGlobalConsistency("c1", nowMs = later)
            assertEquals(ReplayErrorCode.SNAPSHOT_MISMATCH, (bad as ReplayOutcome.Failed).error.code)
            assertEquals(0.5, repo.getStateRow("c1")!!.energy, "回放失败不得改写快照")
            // 未初始化返回 null
            assertTrue(repo.verifyGlobalConsistency("nope", nowMs = later) == null)
        } finally {
            driver.close()
        }
    }

    // ===================== 7. M2-B-Fix-01 增补 =====================

    // ---- Fix-01：reset 回放（真实 SQL 路径）----

    @Test
    fun globalResetReplaysAndResetEventMetadataIsNormalized() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), t0 + h, phase = EventPhase.PRE, turnId = "t1")
            val resetRes = repo.applyGlobal(
                "c1", listOf(StateChangeRequest(kind = EventKinds.RESET, resetToDefaults = true)), t0 + 2 * h,
                phase = EventPhase.PRE, turnId = "t9", source = EventSource.RULE, decisionId = "d9",
            ) as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(3L, resetRes.state.revision, "reset 推进 revision")
            assertClose(0.8, resetRes.state.energy)
            assertClose(0.8, resetRes.state.socialBattery)
            assertTrue(resetRes.state.emotion.isEmpty())
            assertEquals(h, resetRes.decaySpanMs, "reset 事务仍按 normal 物化 span=1h")
            assertEquals(1, resetRes.events.size)
            val e = resetRes.events.single()
            assertEquals(EventKinds.RESET, e.kind)
            assertEquals(EventPhase.SYSTEM, e.phase, "reset phase 强制 system")
            assertEquals(EventSource.MANUAL, e.source, "reset source 强制 manual")
            assertEquals(null, e.dedupeKey, "reset dedupe_key 恒 NULL")
            assertEquals("", e.turnId)
            assertEquals("", e.decisionId)
            assertEquals(3L, e.snapshotRev)
            assertEquals(h, e.decaySpanMs)
            assertTrue(e.beforeJson.contains("emotion") && e.beforeJson.contains("energy") && e.beforeJson.contains("social_battery"),
                "reset before 含 scope 全部 facet: ${e.beforeJson}")
            assertEquals("""{"emotion":[],"energy":0.8,"social_battery":0.8}""", e.afterJson)
            // 回放一致
            val check = repo.verifyGlobalConsistency("c1", nowMs = t0 + 2 * h)
            assertTrue(check is ReplayOutcome.Ok, "reset 后回放应一致：$check")
            check as ReplayOutcome.Ok
            assertEquals(3L, check.lastRevision)
            assertClose(0.8, check.baseline.energy)
            // reset 之后继续写并可回放
            val after = repo.applyGlobal(
                "c1", listOf(StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.3)))),
                t0 + 3 * h, phase = EventPhase.POST, turnId = "t9",
            ) as CharacterStateRepository.ApplyStateResult.Applied
            assertEquals(4L, after.state.revision)
            assertClose(0.3, after.state.emotion.single().intensity)
            val check2 = repo.verifyGlobalConsistency("c1", nowMs = t0 + 3 * h)
            assertTrue(check2 is ReplayOutcome.Ok, "reset 后继续写入仍应一致：$check2")
            assertEquals(4L, (check2 as ReplayOutcome.Ok).lastRevision)
            assertClose(0.8, check2.baseline.energy, msg = "基线 energy 应为 reset 后的 0.8")
            assertClose(0.3, check2.baseline.emotion.single().intensity)
            // reset 可重复（dedupe_key 为 NULL → 不被去重跳过）
            val reset2 = repo.applyGlobal(
                "c1", listOf(StateChangeRequest(kind = EventKinds.RESET, resetToDefaults = true)),
                t0 + 4 * h, phase = EventPhase.PRE, turnId = "t9",
            )
            assertTrue(reset2 is CharacterStateRepository.ApplyStateResult.Applied, "第二次 reset 不应被 dedupe 跳过：$reset2")
            assertEquals(5L, (reset2 as CharacterStateRepository.ApplyStateResult.Applied).state.revision)
            assertTrue(repo.verifyGlobalConsistency("c1", nowMs = t0 + 4 * h) is ReplayOutcome.Ok)
        } finally {
            driver.close()
        }
    }

    @Test
    fun sessionResetReplaysAndMetadataIsNormalized() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initializeSession("c1", "s1", t0)
            repo.applySession("c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.3)), t0 + 60_000, phase = EventPhase.PRE, turnId = "t1")
            val resetRes = repo.applySession(
                "c1", "s1", listOf(StateChangeRequest(kind = EventKinds.RESET, resetToDefaults = true)), t0 + 120_000,
                phase = EventPhase.POST, turnId = "t1", source = EventSource.MODEL,
            ) as CharacterStateRepository.SessionApplyStateResult.Applied
            assertEquals(3L, resetRes.state.revision)
            assertClose(0.0, resetRes.state.tension)
            assertTrue(resetRes.state.tempEmotion.isEmpty())
            val e = resetRes.events.single()
            assertEquals(EventKinds.RESET, e.kind)
            assertEquals(EventPhase.SYSTEM, e.phase)
            assertEquals(EventSource.MANUAL, e.source)
            assertEquals(null, e.dedupeKey)
            assertEquals("", e.turnId)
            assertEquals(StateScope.SESSION, e.scope)
            assertEquals("s1", e.sessionId)
            assertEquals("""{"tension":0.0,"temp_emotion":[]}""", e.afterJson)
            val check = repo.verifySessionConsistency("c1", "s1", t0 + 120_000)
            assertTrue(check is ReplayOutcome.Ok, "session reset 回放应一致：$check")
            assertEquals(3L, (check as ReplayOutcome.Ok).lastRevision)
            // reset 之后继续写
            val after = repo.applySession(
                "c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TEMP_EMOTION_CHANGE, tempEmotionDeltas = listOf(EmotionDelta("awkward", 0.2)))),
                t0 + 180_000, phase = EventPhase.POST, turnId = "t2",
            ) as CharacterStateRepository.SessionApplyStateResult.Applied
            assertEquals(4L, after.state.revision)
            val check2 = repo.verifySessionConsistency("c1", "s1", t0 + 180_000)
            assertTrue(check2 is ReplayOutcome.Ok, "reset 后继续写入仍应一致：$check2")
            assertEquals(4L, (check2 as ReplayOutcome.Ok).lastRevision)
            assertClose(0.2, check2.baseline.tempEmotion.single().intensity)
        } finally {
            driver.close()
        }
    }

    // ---- Fix-02：读取衰减口径 ----

    @Test
    fun readUsesFullElapsedWithout24hCapOrFreeze() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val last = t0 + 1
            val boosted = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), last)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertClose(1.0, boosted.state.energy)
            assertEquals(last, boosted.state.lastDecayAt)
            val rowBefore = repo.getStateRow("c1")!!
            val eventsBefore = repo.countEvents("c1", StateScope.GLOBAL)

            // normal +48h：全量 48h 衰减（不是 24h 上限）
            val v48 = repo.readGlobal("c1", last + 48 * h)
            assertEquals(48 * h, v48.effectiveElapsedMs)
            assertClose(0.8 + 0.2 * 2.0.pow(-48.0 / 8.0), v48.decayed.energy, msg = "读时按 48h 全量衰减")
            assertClose(1.0, v48.snapshot.energy, msg = "快照仍是存值 1.0")
            assertTrue(!v48.wouldEnterProtection)
            // normal +30d 整：仍 normal（不 > 30d），全量衰减
            val at30d = last + 30 * d
            val v30 = repo.readGlobal("c1", at30d)
            assertEquals(30 * d, v30.effectiveElapsedMs)
            assertTrue(!v30.wouldEnterProtection, "elapsed == 30d 不应标记进入保护")
            assertClose(0.8 + 0.2 * 2.0.pow(-(30.0 * d) / (8.0 * h)), v30.decayed.energy, msg = "读时 30d 全量衰减")
            // normal +30d+1ms：wouldEnterProtection=true（诊断），但读视图仍全量衰减，不冻结
            val v30p = repo.readGlobal("c1", at30d + 1)
            assertTrue(v30p.wouldEnterProtection, "elapsed > 30d 仅作诊断标记")
            assertEquals(30 * d + 1, v30p.effectiveElapsedMs)
            assertClose(0.8 + 0.2 * 2.0.pow(-(30.0 * d + 1.0) / (8.0 * h)), v30p.decayed.energy, msg = "读时不因 >30d 冻结")
            // 读取完全只读
            assertEquals(rowBefore, repo.getStateRow("c1"), "读取不得改快照")
            assertEquals(eventsBefore, repo.countEvents("c1", StateScope.GLOBAL), "读取不得写事件")
        } finally {
            driver.close()
        }
    }

    @Test
    fun protectedReadDoesNotPrematurelyAutoExitAndIsReadOnly() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), t0 + 1)
            val entered = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.0)), t0 + 1 + 31 * d)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(entered.enteredProtection)
            val rowBefore = repo.getStateRow("c1")!!
            val eventsBefore = repo.countEvents("c1", StateScope.GLOBAL)
            // 此时读一个「写路径满足自动解除」的时刻（now = anchor + 10h ≤ 72h）
            val v = repo.readGlobal("c1", t0 + 1 + 10 * h)
            assertTrue(v.snapshot.isProtected && v.decayed.isProtected, "读不得提前解除保护")
            assertEquals(0L, v.effectiveElapsedMs, "protected → effective_elapsed=0")
            assertClose(1.0, v.decayed.energy, msg = "protected 冻结，返回存值")
            assertTrue(!v.wouldEnterProtection)
            // anchor + 72h + 1ms：同样冻结
            val v2 = repo.readGlobal("c1", t0 + 1 + 72 * h + 1)
            assertEquals(0L, v2.effectiveElapsedMs)
            assertClose(1.0, v2.decayed.energy)
            // 读取完全只读
            assertEquals(rowBefore, repo.getStateRow("c1"), "protected 读取不得改快照/解除保护")
            assertEquals(eventsBefore, repo.countEvents("c1", StateScope.GLOBAL), "protected 读取不得写事件")
            // 会话读口径一致（protected 冻结）
            repo.initializeSession("c1", "s1", t0)
            val sEntered = repo.applySession("c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.3)), t0 + 31 * d)
                as CharacterStateRepository.SessionApplyStateResult.Applied
            assertTrue(sEntered.enteredProtection)
            val sv = repo.readSession("c1", "s1", t0 + 10 * h)
            assertEquals(0L, sv.effectiveElapsedMs)
            assertTrue(sv.decayed.isProtected)
            assertClose(0.3, sv.decayed.tension)
        } finally {
            driver.close()
        }
    }

    @Test
    fun readDefaultStateWhenMissingIsReadOnly() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            val g = repo.readGlobal("c1", t0)
            assertEquals(0L, g.snapshot.revision)
            assertEquals(t0, g.snapshot.lastDecayAt)
            assertClose(0.8, g.snapshot.energy)
            assertClose(0.8, g.snapshot.socialBattery)
            assertTrue(g.snapshot.emotion.isEmpty())
            assertEquals(g.snapshot, g.decayed)
            assertEquals(0L, g.effectiveElapsedMs)
            assertTrue(!g.wouldEnterProtection)
            assertEquals(null, repo.getStateRow("c1"), "默认读不得写库")
            assertEquals(0L, repo.countEvents("c1", StateScope.GLOBAL))

            val s = repo.readSession("c1", "s1", t0)
            assertEquals(0L, s.snapshot.revision)
            assertEquals(t0, s.snapshot.lastDecayAt)
            assertClose(0.0, s.snapshot.tension)
            assertTrue(s.snapshot.tempEmotion.isEmpty())
            assertEquals(s.snapshot, s.decayed)
            assertEquals(null, repo.getSessionStateRow("c1", "s1"), "默认读不得写库")
        } finally {
            driver.close()
        }
    }

    @Test
    fun readMatchesReplayCurrentForNormalState() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.2)), t0 + 1)
            val later = t0 + 1 + 20 * h
            val read = repo.readGlobal("c1", later)
            val replay = repo.verifyGlobalConsistency("c1", nowMs = later)
            assertTrue(replay is ReplayOutcome.Ok, "回放应一致：$replay")
            replay as ReplayOutcome.Ok
            assertClose(replay.current.energy, read.decayed.energy, msg = "Read 与 Replay current 口径一致")
            assertEquals(read.effectiveElapsedMs, 20 * h)
            assertClose(0.8 + 0.2 * 2.0.pow(-20.0 / 8.0), read.decayed.energy)
        } finally {
            driver.close()
        }
    }

    // ---- Fix-03：部分去重 ----

    @Test
    fun partialDuplicateIsRejectedWithoutAnyWrite() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initialize("c1", t0)
            val first = repo.applyGlobal(
                "c1",
                listOf(
                    StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1),
                    StateChangeRequest(kind = EventKinds.SOCIAL_BATTERY_CHANGE, socialBatteryDelta = 0.1),
                ),
                nowMs = t0 + 100, phase = EventPhase.PRE, turnId = "t1",
            )
            assertTrue(first is CharacterStateRepository.ApplyStateResult.Applied)
            val rowAfterFirst = repo.getStateRow("c1")!!
            val eventsAfterFirst = repo.countEvents("c1", StateScope.GLOBAL)
            val revAfterFirst = rowAfterFirst.revision
            // 第二次：energy（已存在）+ emotion（不存在）→ 部分重复冲突
            val second = repo.applyGlobal(
                "c1",
                listOf(
                    StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1),
                    StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.2))),
                ),
                nowMs = t0 + 200, phase = EventPhase.PRE, turnId = "t1",
            )
            assertTrue(second is CharacterStateRepository.ApplyStateResult.PartialDuplicate, "应为 PartialDuplicate，实际 $second")
            second as CharacterStateRepository.ApplyStateResult.PartialDuplicate
            assertEquals(listOf("emotion_change"), second.missingKinds)
            assertEquals(1, second.existingEventIds.size)
            // 不得写入任何状态/事件、不得推进 revision
            assertEquals(rowAfterFirst, repo.getStateRow("c1"), "部分重复不得改快照")
            assertEquals(revAfterFirst, repo.getStateRow("c1")!!.revision)
            assertEquals(eventsAfterFirst, repo.countEvents("c1", StateScope.GLOBAL), "部分重复不得写事件")
            // 全部命中 → AlreadyApplied
            val dup = repo.applyGlobal(
                "c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)),
                nowMs = t0 + 300, phase = EventPhase.PRE, turnId = "t1",
            )
            assertTrue(dup is CharacterStateRepository.ApplyStateResult.AlreadyApplied, "应 AlreadyApplied，实际 $dup")
            assertEquals(revAfterFirst, repo.getStateRow("c1")!!.revision)
            // 全部未命中（新 turn）→ 正常写入
            val fresh = repo.applyGlobal(
                "c1", listOf(StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.2)))),
                nowMs = t0 + 400, phase = EventPhase.PRE, turnId = "t2",
            )
            assertTrue(fresh is CharacterStateRepository.ApplyStateResult.Applied, "新 turn 应正常写入，实际 $fresh")
            assertEquals(revAfterFirst + 1, repo.getStateRow("c1")!!.revision)
        } finally {
            driver.close()
        }
    }

    @Test
    fun partialDuplicateSessionIsRejectedWithoutAnyWrite() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            repo.initializeSession("c1", "s1", t0)
            val first = repo.applySession(
                "c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.1)),
                nowMs = t0 + 100, phase = EventPhase.PRE, turnId = "t1",
            )
            assertTrue(first is CharacterStateRepository.SessionApplyStateResult.Applied)
            val rowAfterFirst = repo.getSessionStateRow("c1", "s1")!!
            val eventsAfterFirst = repo.countEvents("c1", StateScope.SESSION, "s1")
            val second = repo.applySession(
                "c1", "s1",
                listOf(
                    StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.1),
                    StateChangeRequest(kind = EventKinds.TEMP_EMOTION_CHANGE, tempEmotionDeltas = listOf(EmotionDelta("awkward", 0.2))),
                ),
                nowMs = t0 + 200, phase = EventPhase.PRE, turnId = "t1",
            )
            assertTrue(second is CharacterStateRepository.SessionApplyStateResult.PartialDuplicate, "应为 PartialDuplicate，实际 $second")
            assertEquals(listOf("temp_emotion_change"), (second as CharacterStateRepository.SessionApplyStateResult.PartialDuplicate).missingKinds)
            assertEquals(rowAfterFirst, repo.getSessionStateRow("c1", "s1"))
            assertEquals(eventsAfterFirst, repo.countEvents("c1", StateScope.SESSION, "s1"))
            val dup = repo.applySession(
                "c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.1)),
                nowMs = t0 + 300, phase = EventPhase.PRE, turnId = "t1",
            )
            assertTrue(dup is CharacterStateRepository.SessionApplyStateResult.AlreadyApplied)
            val fresh = repo.applySession(
                "c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TEMP_EMOTION_CHANGE, tempEmotionDeltas = listOf(EmotionDelta("awkward", 0.2)))),
                nowMs = t0 + 400, phase = EventPhase.PRE, turnId = "t2",
            )
            assertTrue(fresh is CharacterStateRepository.SessionApplyStateResult.Applied)
        } finally {
            driver.close()
        }
    }

    // ---- Decision-01：首次写自动 bootstrap ----

    @Test
    fun firstGlobalWriteBootstrapsSnapshotAndInitEventInSameTransaction() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            val res = repo.applyGlobal(
                "c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), nowMs = t0,
                phase = EventPhase.PRE, turnId = "t1",
            ) as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(res.bootstrapped)
            assertEquals(2L, res.state.revision, "init=rev1，随后本次请求=rev2")
            assertClose(0.9, res.state.energy)
            assertEquals(t0, res.state.lastDecayAt)
            assertEquals(t0, res.state.updatedAt)
            val events = repo.getEvents("c1", StateScope.GLOBAL)
            assertEquals(2, events.size)
            assertEquals(EventKinds.INIT, events[0].kind)
            assertEquals(1L, events[0].snapshotRev)
            assertEquals(0L, events[0].decaySpanMs)
            assertEquals("{}", events[0].beforeJson)
            assertEquals("""{"emotion":[],"energy":0.8,"social_battery":0.8}""", events[0].afterJson)
            assertEquals(EventPhase.SYSTEM, events[0].phase)
            assertEquals(EventSource.SYSTEM, events[0].source)
            assertEquals(EventKinds.ENERGY_CHANGE, events[1].kind)
            assertEquals(2L, events[1].snapshotRev)
            assertEquals("global|c1||t1|pre|energy_change", events[1].dedupeKey)
            assertEquals(1, res.events.size, "Applied.events = 本次 revision（rev2）的事件；init 在 rev1，需经 getEvents 读取")
            // 回放一致
            val check = repo.verifyGlobalConsistency("c1", nowMs = t0)
            assertTrue(check is ReplayOutcome.Ok, "自动 bootstrap 后回放应一致：$check")
            assertEquals(2L, (check as ReplayOutcome.Ok).lastRevision)
            assertClose(0.9, check.baseline.energy)
        } finally {
            driver.close()
        }
    }

    @Test
    fun firstSessionWriteBootstrapsSessionSnapshotAndInitEvent() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            val res = repo.applySession(
                "c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.2)),
                nowMs = t0, phase = EventPhase.PRE, turnId = "t1",
            ) as CharacterStateRepository.SessionApplyStateResult.Applied
            assertTrue(res.bootstrapped)
            assertEquals(2L, res.state.revision)
            assertClose(0.2, res.state.tension)
            val events = repo.getEvents("c1", StateScope.SESSION, "s1")
            assertEquals(2, events.size)
            assertEquals(EventKinds.INIT, events[0].kind)
            assertEquals(StateScope.SESSION, events[0].scope)
            assertEquals("s1", events[0].sessionId)
            assertEquals(1L, events[0].snapshotRev)
            assertEquals(EventKinds.TENSION_CHANGE, events[1].kind)
            assertEquals(2L, events[1].snapshotRev)
            // 全局未被触碰
            assertEquals(null, repo.getStateRow("c1"))
            assertEquals(0L, repo.countEvents("c1", StateScope.GLOBAL))
            val check = repo.verifySessionConsistency("c1", "s1", nowMs = t0)
            assertTrue(check is ReplayOutcome.Ok, "session 自动 bootstrap 后回放应一致：$check")
        } finally {
            driver.close()
        }
    }

    @Test
    fun firstResetBootstrapsInitRevisionThenSeparateResetRevision() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            val res = repo.applyGlobal(
                "c1", listOf(StateChangeRequest(kind = EventKinds.RESET, resetToDefaults = true)),
                nowMs = t0, phase = EventPhase.PRE, turnId = "t9",
            ) as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(res.bootstrapped)
            assertEquals(2L, res.state.revision, "首次 reset：init=rev1 + reset=rev2")
            assertClose(0.8, res.state.energy)
            val events = repo.getEvents("c1", StateScope.GLOBAL)
            assertEquals(2, events.size)
            assertEquals(EventKinds.INIT, events[0].kind)
            assertEquals(1L, events[0].snapshotRev)
            val resetEv = events[1]
            assertEquals(EventKinds.RESET, resetEv.kind)
            assertEquals(2L, resetEv.snapshotRev)
            assertEquals(EventPhase.SYSTEM, resetEv.phase)
            assertEquals(EventSource.MANUAL, resetEv.source)
            assertEquals(null, resetEv.dedupeKey)
            assertEquals("""{"emotion":[],"energy":0.8,"social_battery":0.8}""", resetEv.beforeJson)
            assertEquals("""{"emotion":[],"energy":0.8,"social_battery":0.8}""", resetEv.afterJson)
            val check = repo.verifyGlobalConsistency("c1", nowMs = t0)
            assertTrue(check is ReplayOutcome.Ok, "首次 reset bootstrap 后回放应一致：$check")
            assertEquals(2L, (check as ReplayOutcome.Ok).lastRevision)
        } finally {
            driver.close()
        }
    }

    @Test
    fun invalidFirstWriteRollsBackBootstrapCompletely() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            val bad = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.5)), t0)
            assertEquals("STEP_DELTA_EXCEEDED", (bad as CharacterStateRepository.ApplyStateResult.InvalidRequest).code)
            assertEquals(null, repo.getStateRow("c1"), "无效首次写不得留下快照")
            assertEquals(0L, repo.countEvents("c1", StateScope.GLOBAL), "无效首次写不得留下 init 事件")
            val badKind = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = "hack", energyDelta = 0.1)), t0)
            assertTrue(badKind is CharacterStateRepository.ApplyStateResult.InvalidRequest)
            assertEquals(null, repo.getStateRow("c1"))
            assertEquals(0L, repo.countEvents("c1", StateScope.GLOBAL))
            // 无效首次写后仍可正常 bootstrap
            val ok = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), t0)
            assertTrue(ok is CharacterStateRepository.ApplyStateResult.Applied && (ok as CharacterStateRepository.ApplyStateResult.Applied).bootstrapped)
            assertEquals(2L, (ok as CharacterStateRepository.ApplyStateResult.Applied).state.revision)

            // 会话同样：无效首次写整体回滚
            val badS = repo.applySession("c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.5)), t0)
            assertTrue(badS is CharacterStateRepository.SessionApplyStateResult.InvalidRequest)
            assertEquals(null, repo.getSessionStateRow("c1", "s1"))
            assertEquals(0L, repo.countEvents("c1", StateScope.SESSION, "s1"))
            val badKindS = repo.applySession("c1", "s1", listOf(StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.1)))), t0)
            assertTrue(badKindS is CharacterStateRepository.SessionApplyStateResult.InvalidRequest, "global kind 在 session 应被拒")
            assertEquals(null, repo.getSessionStateRow("c1", "s1"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun explicitInitializeThenApplyUsesNormalPathAndStaysIdempotent() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, newName())
        try {
            val repo = counterRepo(RhodesDatabase(driver))
            assertTrue(repo.initialize("c1", t0) is CharacterStateRepository.InitStateResult.Initialized)
            val res = repo.applyGlobal("c1", listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)), t0 + 10)
                as CharacterStateRepository.ApplyStateResult.Applied
            assertTrue(!res.bootstrapped, "显式 initialize 后写入不再 bootstrap")
            assertEquals(2L, res.state.revision)
            assertEquals(2, repo.getEvents("c1", StateScope.GLOBAL).size)
            // 显式 initialize 仍幂等
            val again = repo.initialize("c1", t0 + 20)
            assertTrue(again is CharacterStateRepository.InitStateResult.AlreadyInitialized)
            assertEquals(2L, (again as CharacterStateRepository.InitStateResult.AlreadyInitialized).state.revision)
            assertEquals(2, repo.getEvents("c1", StateScope.GLOBAL).size)
            // 会话同理
            assertTrue(repo.initializeSession("c1", "s1", t0) is CharacterStateRepository.InitSessionResult.Initialized)
            val sres = repo.applySession("c1", "s1", listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.1)), t0 + 10)
                as CharacterStateRepository.SessionApplyStateResult.Applied
            assertTrue(!sres.bootstrapped)
            assertEquals(2L, sres.state.revision)
            assertTrue(repo.initializeSession("c1", "s1", t0 + 20) is CharacterStateRepository.InitSessionResult.AlreadyInitialized)
        } finally {
            driver.close()
        }
    }
}
