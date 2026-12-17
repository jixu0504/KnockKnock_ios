package com.rhodes.privatechat.shared.domain.persona.state

import co.touchlab.sqliter.interop.SQLiteExceptionErrorCode
import co.touchlab.sqliter.interop.SqliteErrorType
import com.rhodes.privatechat.shared.db.AppleSqliteErrorClassifier
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.db.SqliteLockKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * M2-C · 真实驱动实验（可重复运行）——记录 NativeSqliteDriver / sqliter 1.3.3 的实际行为：
 * 1) 默认配置：journal_mode=WAL、busy_timeout=5000、两个 driver 实例 = 两个独立连接。
 * 2) BEGIN DEFERRED 事务「先读后写」遇到并发提交 → 写语句抛 SQLITE_BUSY（BUSY_SNAPSHOT 517 低位=5），
 *    且 sqliter 通过 SQLiteExceptionErrorCode.errorType 暴露错误码（可被分类器识别为 BUSY）。
 * 3) 写锁被另一连接持有时 → busy_timeout 等待，对方提交后写入成功（非立即失败）。
 * 4) 事务 lambda 抛异常 → ROLLBACK。
 * 5) 分类器：非 SQLite 异常 → NONE；SQLITE_BUSY → BUSY。
 *
 * 环境：macOS arm64（NativeSqliteDriver，sqliter 内置 SQLite 3.54.0）；非 JVM/Android。
 */
class SqliteDriverExperimentTest {

    @Test
    fun experimentDriverDefaultsAndIndependentConnections() {
        val env = TempSqliteDir("m2c-exp")
        val d1 = createFileDriver(env)
        val d2 = createFileDriver(env)
        try {
            assertEquals("wal", rawQueryString(d1, "PRAGMA journal_mode")?.lowercase(), "sqliter 默认 journalMode=WAL")
            assertEquals(5000L, rawQueryLong(d1, "PRAGMA busy_timeout"), "sqliter 默认 busyTimeout=5000ms")
            rawSql(d1, "CREATE TABLE probe(x INTEGER NOT NULL)")
            rawSql(d1, "INSERT INTO probe(x) VALUES (1)")
            // 独立连接 d2 能看到 d1 已提交的数据
            assertEquals(1L, rawQueryLong(d2, "SELECT x FROM probe LIMIT 1"))
            rawSql(d2, "UPDATE probe SET x = 2")
            assertEquals(2L, rawQueryLong(d1, "SELECT x FROM probe LIMIT 1"), "d2 的提交对 d1 可见（独立连接同一文件）")
            d1.close()
            // d1 关闭后 d2 仍可读写（连接独立）
            rawSql(d2, "UPDATE probe SET x = 3")
            assertEquals(3L, rawQueryLong(d2, "SELECT x FROM probe LIMIT 1"))
        } finally {
            runCatching { d1.close() }
            runCatching { d2.close() }
            env.close()
        }
    }

    @Test
    fun experimentDeferredUpgradeAfterConcurrentCommitFailsWithBusySnapshot() {
        val env = TempSqliteDir("m2c-exp")
        val d1 = createFileDriver(env)
        val d2 = createFileDriver(env)
        try {
            rawSql(d1, "CREATE TABLE probe(x INTEGER NOT NULL)")
            rawSql(d1, "INSERT INTO probe(x) VALUES (0)")
            val db1 = RhodesDatabase(d1)
            val readDone = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var captured: Throwable? = null
            var d1SawValue: Long = -1
            runConcurrentTest {
                // A（d1 的连接，经 db.transaction 借用 writer 连接）：BEGIN DEFERRED + SELECT 建立读快照 → 等 B 提交 → UPDATE 尝试升级
                val a = onWorker {
                    try {
                        db1.transaction {
                            d1SawValue = rawQueryLong(d1, "SELECT x FROM probe LIMIT 1")
                            runBlocking { readDone.complete(Unit); gate.await() }
                            rawSql(d1, "UPDATE probe SET x = x + 1")
                        }
                    } catch (t: Throwable) {
                        captured = t
                    }
                }
                readDone.await()
                assertEquals(0L, d1SawValue, "A 的读快照看到 x=0")
                // B（d2，独立连接）在 A 持有读快照期间写入并提交
                rawSql(d2, "UPDATE probe SET x = x + 1")
                assertEquals(1L, rawQueryLong(d2, "SELECT x FROM probe LIMIT 1"))
                gate.complete(Unit)
                a.await()
            }
            val err = captured
            assertNotNull(err, "升级为写事务必须失败（不能静默使用陈旧快照写入）")
            assertTrue(err is SQLiteExceptionErrorCode, "sqliter 应以 SQLiteExceptionErrorCode 暴露错误码，实际 ${err::class.simpleName}: ${err.message}")
            val sqliteErr = err as SQLiteExceptionErrorCode
            assertEquals(SqliteErrorType.SQLITE_BUSY, sqliteErr.errorType, "BUSY_SNAPSHOT(517) 低位=5 → errorType SQLITE_BUSY")
            assertEquals(SqliteLockKind.BUSY, AppleSqliteErrorClassifier.classify(err), "分类器应识别为 BUSY")
            // A 的事务已回滚；B 的提交保留
            assertEquals(1L, rawQueryLong(d2, "SELECT x FROM probe LIMIT 1"), "B 的提交不受 A 回滚影响")
            // A 在新事务里可读到最新值并可正常写入
            db1.transaction {
                assertEquals(1L, rawQueryLong(d1, "SELECT x FROM probe LIMIT 1"), "重试后应读到最新快照")
                rawSql(d1, "UPDATE probe SET x = 5")
            }
            assertEquals(5L, rawQueryLong(d2, "SELECT x FROM probe LIMIT 1"))
        } finally {
            runCatching { d1.close() }
            runCatching { d2.close() }
            env.close()
        }
    }

    @Test
    fun experimentBusyHandlerWaitsForWriterLockThenSucceeds() {
        val env = TempSqliteDir("m2c-exp")
        val d1 = createFileDriver(env)
        val d2 = createFileDriver(env)
        try {
            rawSql(d1, "CREATE TABLE probe(x INTEGER NOT NULL)")
            rawSql(d1, "INSERT INTO probe(x) VALUES (0)")
            // d1 持有写锁
            rawSql(d1, "BEGIN IMMEDIATE")
            rawSql(d1, "UPDATE probe SET x = 1")
            val reached = CompletableDeferred<Unit>()
            // d2 的写语句将在执行前发出信号（随后阻塞在 busy handler 等待写锁）
            // 注：HookedSqlDriver 的钩子在 delegate.execute 之前调用；信号发出后主线程延迟提交 d1。
            val hooked = HookedSqlDriver(d2, beforeExecute = { _ -> reached.complete(Unit) })
            var elapsedMs = 0L
            runConcurrentTest {
                val start = kotlin.time.TimeSource.Monotonic.markNow()
                val job = onWorker {
                    // 用包装后的 driver 执行同一条语句（同一连接 d2）
                    hooked.execute(null, "UPDATE probe SET x = x + 10", 0)
                }
                reached.await()
                // 让 d2 真正进入 busy 等待窗口，再提交 d1
                launch(Dispatchers.Default) { delay(200); rawSql(d1, "COMMIT") }
                job.await()
                elapsedMs = start.elapsedNow().inWholeMilliseconds
            }
            assertTrue(elapsedMs >= 100, "d2 应等待持锁方提交后才成功（实测 ${elapsedMs}ms）")
            assertEquals(11L, rawQueryLong(d1, "SELECT x FROM probe LIMIT 1"), "d2 的更新在 d1 提交后成功应用（1 + 10）")
        } finally {
            runCatching { d1.close() }
            runCatching { d2.close() }
            env.close()
        }
    }

    @Test
    fun experimentTransactionLambdaThrowRollsBackAndClassifierDefaults() {
        val env = TempSqliteDir("m2c-exp")
        val driver = createFileDriver(env)
        try {
            rawSql(driver, "CREATE TABLE probe(x INTEGER NOT NULL)")
            val db = RhodesDatabase(driver)
            var threw = false
            try {
                db.transaction {
                    driver.execute(null, "INSERT INTO probe(x) VALUES (1)", 0)
                    throw IllegalStateException("boom")
                }
            } catch (t: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(0L, rawQueryLong(driver, "SELECT COUNT(*) FROM probe"), "事务 lambda 抛异常 → ROLLBACK（无部分写入）")
            // 分类器对非 SQLite 异常 → NONE
            assertEquals(SqliteLockKind.NONE, AppleSqliteErrorClassifier.classify(IllegalStateException("x")))
            assertEquals(SqliteLockKind.NONE, AppleSqliteErrorClassifier.classify(RuntimeException("x")))
            // 真实 SQLITE_CONSTRAINT（UNIQUE 冲突）→ errorType SQLITE_CONSTRAINT，分类器判为 NONE（不可重试）
            rawSql(driver, "CREATE TABLE uq(x INTEGER PRIMARY KEY)")
            rawSql(driver, "INSERT INTO uq(x) VALUES (1)")
            var dup: Throwable? = null
            try {
                rawSql(driver, "INSERT INTO uq(x) VALUES (1)")
            } catch (t: Throwable) {
                dup = t
            }
            val dupErr = dup as SQLiteExceptionErrorCode
            assertEquals(SqliteErrorType.SQLITE_CONSTRAINT, dupErr.errorType)
            assertEquals(SqliteLockKind.NONE, AppleSqliteErrorClassifier.classify(dupErr), "约束错误不得被当作 BUSY/LOCKED")
        } finally {
            driver.close()
            env.close()
        }
    }
}
