@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.domain.persona.state

import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.db.SqliteErrorClassifier
import com.rhodes.privatechat.shared.db.SqliteLockKind
import com.rhodes.privatechat.shared.db.platformSqliteErrorClassifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

/**
 * M2-C · 真实多连接 SQLite 并发测试基础设施（仅 appleTest 使用，与生产代码隔离）。
 *
 * 关键点（M2-C 实验/设计证据）：
 * - NativeSqliteDriver 每个实例持有自己的连接池（sqliter NativeDatabaseConnection）：≥2 个 driver 实例指向
 *   同一个 SQLite 文件 = 两个真实独立的数据库连接（不是 `:memory:`，不是同一连接）。
 * - 文件路径：NativeSqliteDriver 的 `name` 不允许路径分隔符，目录通过 `onConfiguration` 的
 *   `extendedConfig.basePath` 传入（与 DatabaseLocations.createDriverAt 一致）。
 * - 交错控制：不依赖 sleep 猜测顺序，用 [CompletableDeferred] 式信号（kotlinx.coroutines）与 [HookedSqlDriver]
 *   在指定 SQL 语句执行前阻塞。
 */
class TempSqliteDir(prefix: String = "m2c") {
    val path: String = "${NSTemporaryDirectory().trimEnd('/')}/$prefix-${NSUUID().UUIDString}"

    init {
        memScoped {
            val err = alloc<ObjCObjectVar<NSError?>>()
            NSFileManager.defaultManager.createDirectoryAtPath(
                path, withIntermediateDirectories = true, attributes = null, error = err.ptr,
            )
        }
    }

    fun dbPath(name: String = "concurrency.db"): String = "$path/$name"

    fun close() {
        NSFileManager.defaultManager.removeItemAtPath(path, error = null)
    }
}

/** 在某目录下创建一个独立的 NativeSqliteDriver（独立连接）。 */
/**
 * 静默 sqliter 日志（仅测试驱动使用）：默认 WarningLogger 会把每个 SQLite 异常的完整堆栈写到 stdout，
 * 并发测试里大量预期的 SQLITE_BUSY 日志会淹没测试进程输出（本机曾触发 Gradle TeamCity 解析/写 XML 失败）。
 * 只关闭日志，不改变任何 SQLite/事务行为。
 */
private object SilentSqliteLogger : co.touchlab.sqliter.interop.Logger {
    override fun trace(message: String) {}
    override val vActive: Boolean = false
    override fun vWrite(message: String) {}
    override val eActive: Boolean = false
    override fun eWrite(message: String, exception: Throwable?) {}
}

fun createFileDriver(dir: TempSqliteDir, name: String = "concurrency.db"): NativeSqliteDriver =
    NativeSqliteDriver(
        RhodesDatabase.Schema,
        name,
        onConfiguration = { config ->
            config.copy(
                extendedConfig = config.extendedConfig.copy(basePath = dir.path),
                loggingConfig = config.loggingConfig.copy(logger = SilentSqliteLogger),
            )
        },
    )

/**
 * 包装 SqlDriver：在每次 [execute]（INSERT/UPDATE/DELETE/DDL 等写语句）真正执行前调用 [beforeExecute]。
 * 只用于测试交错控制；不改变任何返回值/语义。
 */
class HookedSqlDriver(
    private val delegate: SqlDriver,
    var beforeExecute: ((sql: String) -> Unit)? = null,
) : SqlDriver {
    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = delegate.executeQuery(identifier, sql, mapper, parameters, binders)

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        beforeExecute?.invoke(sql)
        return delegate.execute(identifier, sql, parameters, binders)
    }

    override fun newTransaction(): QueryResult<Transacter.Transaction> = delegate.newTransaction()

    override fun currentTransaction(): Transacter.Transaction? = delegate.currentTransaction()

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) =
        delegate.addListener(*queryKeys, listener = listener)

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) =
        delegate.removeListener(*queryKeys, listener = listener)

    override fun notifyListeners(vararg queryKeys: String) = delegate.notifyListeners(*queryKeys)

    override fun close() = delegate.close()
}

/** 带超时的并发测试壳：确保测试不会永久挂起。 */
fun runConcurrentTest(timeoutMs: Long = 60_000L, block: suspend CoroutineScope.() -> Unit) {
    runBlocking {
        withTimeout(timeoutMs) { block() }
    }
}

/** 在后台线程（Dispatchers.Default）跑一个阻塞操作，返回 Deferred。 */
fun <T> CoroutineScope.onWorker(block: () -> T) = async(Dispatchers.Default) { block() }

/** 读取 PRAGMA 值（文本）。 */
fun rawQueryString(driver: SqlDriver, sql: String): String? =
    driver.executeQuery(null, sql, { cursor ->
        cursor.next()
        QueryResult.Value(cursor.getString(0))
    }, 0).value

fun rawQueryLong(driver: SqlDriver, sql: String): Long =
    driver.executeQuery(null, sql, { cursor ->
        cursor.next()
        QueryResult.Value(cursor.getLong(0) ?: 0L)
    }, 0).value

fun rawSql(driver: SqlDriver, sql: String) {
    driver.execute(null, sql, 0)
}

/**
 * 记录分类结果的分类器包装（测试诊断用）：断言并发交错确实触发了 SQLite BUSY（而不是仅靠结果推断）。
 * 只在单 worker 线程写、测试在 await 之后读。
 */
class RecordingSqliteErrorClassifier(
    private val delegate: SqliteErrorClassifier = platformSqliteErrorClassifier(),
) : SqliteErrorClassifier {
    val seen = ArrayList<SqliteLockKind>()
    override fun classify(throwable: Throwable): SqliteLockKind {
        val k = delegate.classify(throwable)
        seen.add(k)
        return k
    }
}
