package com.rhodes.privatechat.shared.db

import co.touchlab.sqliter.interop.SQLiteExceptionErrorCode
import co.touchlab.sqliter.interop.SqliteErrorType

/**
 * M2-C · Apple（NativeSqliteDriver / sqliter 1.3.3）的 SQLite 锁错误分类实现。
 *
 * 证据（sqliter 1.3.3 源码）：
 * - `SQLiteExceptionErrorCode(message, config, errorCode)`：`errorType = SqliteErrorType.values().find { it.code == (errorCode and 0xff) }`；
 *   `SQLITE_BUSY`/`SQLITE_LOCKED` 在枚举表内（5 / 6）。
 * - 写语句与 BEGIN/COMMIT/ROLLBACK（`executeNonQuery` / `sqlite3_exec`）在失败时带 err 抛出 ErrorCode 子类；
 *   SQLITE_BUSY_SNAPSHOT(517) 的低位字节 = 5 → 归类为 SQLITE_BUSY。
 * - 未知/扩展码（低位不在枚举内）时 `errorType` 会抛 IllegalArgumentException → 本分类器捕获并视为 NONE。
 * - query 路径（step() 自带 50×1ms 重试）耗尽后抛不带错误码的普通 SQLiteException → NONE（见接口 KDoc 限制）。
 */
object AppleSqliteErrorClassifier : SqliteErrorClassifier {
    override fun classify(throwable: Throwable): SqliteLockKind {
        if (throwable !is SQLiteExceptionErrorCode) return SqliteLockKind.NONE
        val type = try {
            throwable.errorType
        } catch (t: Throwable) {
            return SqliteLockKind.NONE
        }
        return when (type) {
            SqliteErrorType.SQLITE_BUSY -> SqliteLockKind.BUSY
            SqliteErrorType.SQLITE_LOCKED -> SqliteLockKind.LOCKED
            else -> SqliteLockKind.NONE
        }
    }
}

actual fun platformSqliteErrorClassifier(): SqliteErrorClassifier = AppleSqliteErrorClassifier
