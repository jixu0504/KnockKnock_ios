package com.rhodes.privatechat.shared.db

/**
 * M2-C · SQLite 锁错误分类（平台适配接口）。
 *
 * 目的：把「SQLite 锁错误（BUSY/LOCKED）」与「revision 条件冲突（StateConflictException）」、
 * 以及「其它数据库/运行时异常（DatabaseError）」分开处理：
 * - BUSY  ：可能由并发写/快照升级失败导致，允许有限重试（退出旧事务 → 重新读取 → 重新计算）。
 * - LOCKED：同连接/共享缓存层面的锁（本项目的单连接事务模型下意味着误用），**不重试**。
 * - NONE  ：不是可识别的 SQLite 锁错误（普通 DatabaseError 路径，不重试）。
 *
 * 实现按平台提供（[platformSqliteErrorClassifier]）：
 * - Apple（NativeSqliteDriver / sqliter 1.3.3）：`co.touchlab.sqliter.interop.SQLiteExceptionErrorCode.errorType`
 *   读取 `sqlite3_step`/`sqlite3_exec` 返回的错误码低位字节（BUSY_SNAPSHOT=517 → 5 → SQLITE_BUSY）。
 * - 其它平台（当前项目无 JVM/Android target）：Noop 分类器（一律 NONE）。
 *
 * 已知限制（M2-C 证据）：sqliter 的 query 路径（`ActualSqliteStatement.step()`）对 BUSY/LOCKED 自带
 * 50×1ms 重试循环，耗尽后抛的是**不带错误码的** `SQLiteException`（sqlException 未传 err）→ 本分类器
 * 只能判为 NONE（不重试、按 DatabaseError 返回、保留 cause）。不使用异常 message 字符串匹配来假装识别。
 */
enum class SqliteLockKind {
    NONE,
    BUSY,
    LOCKED,
}

interface SqliteErrorClassifier {
    fun classify(throwable: Throwable): SqliteLockKind
}

object NoopSqliteErrorClassifier : SqliteErrorClassifier {
    override fun classify(throwable: Throwable): SqliteLockKind = SqliteLockKind.NONE
}

/** 返回当前平台的 SQLite 锁错误分类器（commonMain 声明，appleMain 提供 actual）。 */
expect fun platformSqliteErrorClassifier(): SqliteErrorClassifier
