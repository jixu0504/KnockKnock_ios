@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.db.QueryResult
import com.rhodes.privatechat.shared.db.DatabaseLocations
import com.rhodes.privatechat.shared.db.RhodesDatabase
import platform.Foundation.NSUUID
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSLog
import platform.Foundation.dataWithBytes
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile

internal enum class BackupColdRestoreResult { NONE, APPLIED, INVALID, COPY_FAILED }

/**
 * 备份桥（最小可用版）：真实 DB 文件的导出 + 两阶段恢复。
 *
 * 设计（详见 ios-port/specs/ios-bridge-spec.md）：
 * - export：把 Application Support/rhodes.db 复制到调用方给定路径，进度 0.0→1.0；
 * - restore：**两阶段**。先把备份文件校验后复制到 `rhodes.db.restore-pending`，
 *   下次冷启动时 [IosAppGraph] 在打开数据库之前把 pending 文件换入；
 *   运行中数据库连接不会被打断（SQLite 在线替换会损坏，故不冒险）。
 * - 已知限制：导出是文件级复制，不做 WAL checkpoint/一致性快照；
 *   完整恢复执行器（BackupRestoreCoordinator 的 24 步流程）留 Phase 3 接线。
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "BackupBridge")
class BackupBridge internal constructor(
    private val dbPath: String,
    private val workScope: CoroutineScope,
    private val mainScope: CoroutineScope,
) {
    fun databasePath(): String = dbPath

    fun pendingRestorePath(): String = pendingPath(dbPath)

    fun hasPendingRestore(): Boolean = IosFileSupport.exists(pendingPath(dbPath))

    fun exportToFile(destinationPath: String, onProgress: (BackupProgressDto) -> Unit) {
        workScope.launch {
            try {
                report(onProgress, "prepare", 0.0, "准备导出")
                if (!IosFileSupport.exists(dbPath)) {
                    report(onProgress, "failed", 0.0, "数据库文件不存在")
                    return@launch
                }
                IosFileSupport.ensureParentDirectory(destinationPath)
                report(onProgress, "copy", 0.3, "复制数据库快照")
                val copied = IosFileSupport.copyFile(dbPath, destinationPath)
                if (!copied) {
                    report(onProgress, "failed", 1.0, "复制失败（磁盘/权限）")
                    return@launch
                }
                report(onProgress, "verify", 0.9, "校验 SQLite 头")
                val valid = IosFileSupport.looksLikeSqlite(destinationPath)
                if (!valid) {
                    report(onProgress, "failed", 1.0, "导出文件不是合法 SQLite")
                    return@launch
                }
                report(onProgress, "done", 1.0, "导出完成")
            } catch (t: Throwable) {
                report(onProgress, "failed", 1.0, "导出异常")
            }
        }
    }

    fun restoreFromFile(sourcePath: String, onProgress: (BackupProgressDto) -> Unit) {
        workScope.launch {
            try {
                report(onProgress, "prepare", 0.0, "准备恢复")
                if (!IosFileSupport.exists(sourcePath)) {
                    report(onProgress, "failed", 0.0, "备份文件不存在")
                    return@launch
                }
                report(onProgress, "verify", 0.3, "校验 SQLite 头")
                if (!IosFileSupport.looksLikeSqlite(sourcePath)) {
                    report(onProgress, "failed", 0.3, "备份文件不是合法 SQLite")
                    return@launch
                }
                val pending = pendingPath(dbPath)
                IosFileSupport.ensureParentDirectory(pending)
                report(onProgress, "copy", 0.6, "写入待恢复文件")
                if (!IosFileSupport.copyFile(sourcePath, pending)) {
                    report(onProgress, "failed", 1.0, "写入待恢复文件失败")
                    return@launch
                }
                report(onProgress, "staged", 1.0, "已暂存，重启 App 后生效（冷启动前换入）")
            } catch (t: Throwable) {
                report(onProgress, "failed", 1.0, "恢复异常")
            }
        }
    }

    private fun report(onProgress: (BackupProgressDto) -> Unit, stage: String, progress: Double, message: String) {
        mainScope.launch { runCatching { onProgress(BackupProgressDto(stage, progress, message)) } }
    }

    companion object {
        internal fun pendingPath(dbPath: String): String = "$dbPath.restore-pending"

        /**
         * 冷启动换入（在 [IosAppGraph] 打开数据库之前调用）。
         * 返回冷启动阶段的实际结果，供恢复报告使用。
         */
        internal fun restoreAtColdLaunch(dbPath: String): BackupColdRestoreResult {
            val pending = pendingPath(dbPath)
            if (!IosFileSupport.exists(pending)) return BackupColdRestoreResult.NONE
            val incoming = IosFileSupport.readBytes(pending) ?: return BackupColdRestoreResult.INVALID
            if (!IosFileSupport.hasHeader(incoming) || incoming.size < 100) return BackupColdRestoreResult.INVALID
            // SQLite stores user_version as a big-endian 32-bit integer. A version-zero
            // foreign database must not be initialized as an empty KnockKnock store.
            val version = (60..63).fold(0L) { v, i -> (v shl 8) or (incoming[i].toLong() and 255L) }
            if (version !in 1L..RhodesDatabase.Schema.version) return BackupColdRestoreResult.INVALID
            val probe = "$dbPath.verify-" + NSUUID().UUIDString
            try {
                if (!IosFileSupport.writeBytes(probe, incoming)) return BackupColdRestoreResult.COPY_FAILED
                val driver = DatabaseLocations.createDriverAt(probe)
                try {
                    val valid = driver.executeQuery(null, "PRAGMA quick_check(1)", { cursor ->
                        QueryResult.Value(cursor.next().value && cursor.getString(0) == "ok")
                    }, 0).value
                    if (!valid) return BackupColdRestoreResult.INVALID
                    // Prepare against migrated tables even when there are zero rows.
                    for (table in listOf("operators", "chat_sessions", "chat_messages", "memory_items",
                        "impressions", "knowledge_bases", "knowledge_base_chunks", "character_definitions")) {
                        driver.executeQuery(null, "SELECT * FROM $table LIMIT 0", { cursor ->
                            cursor.next()
                            QueryResult.Value(Unit)
                        }, 0)
                    }
                } finally {
                    driver.close()
                }
            } catch (_: Exception) {
                return BackupColdRestoreResult.INVALID
            } finally {
                listOf("", "-wal", "-shm", "-journal").forEach { IosFileSupport.deleteIfExists(probe + it) }
            }
            // writeBytes uses NSData's atomic write. Keep the existing main file and its
            // WAL available until the incoming snapshot has replaced the main file.
            val applied = runCatching { IosFileSupport.writeBytes(dbPath, incoming) }.getOrDefault(false)
            if (!applied) {
                NSLog("[IosBridge][Backup] replacement failed")
                return BackupColdRestoreResult.COPY_FAILED
            }
            // This runs before any driver opens the database. Discard sidecars from
            // the previous database and then consume the pending file.
            IosFileSupport.deleteIfExists("$dbPath-wal")
            IosFileSupport.deleteIfExists("$dbPath-shm")
            IosFileSupport.deleteIfExists(pending)
            NSLog("[IosBridge][Backup] pending restore applied")
            return BackupColdRestoreResult.APPLIED
        }
    }
}

/** 最小 Foundation 文件工具（避免为 demo 引入额外 IO 依赖）。 */
internal object IosFileSupport {
    private val fileManager: NSFileManager get() = NSFileManager.defaultManager

    fun exists(path: String): Boolean = fileManager.fileExistsAtPath(path)

    fun ensureParentDirectory(filePath: String) {
        val parent = filePath.substringBeforeLast('/', "")
        if (parent.isEmpty()) return
        if (!exists(parent)) {
            fileManager.createDirectoryAtPath(parent, withIntermediateDirectories = true, attributes = null, error = null)
        }
    }

    fun readBytes(path: String): ByteArray? {
        val data = NSData.dataWithContentsOfFile(path) ?: return null
        val length = data.length.toInt()
        if (length <= 0) return ByteArray(0)
        return data.bytes?.readBytes(length)
    }

    fun writeBytes(path: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) {
            return NSData.dataWithBytes(null, 0.convert()).writeToFile(path, atomically = true)
        }
        return bytes.usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), bytes.size.convert()).writeToFile(path, atomically = true)
        }
    }

    fun copyFile(source: String, destination: String): Boolean {
        val bytes = readBytes(source) ?: return false
        return writeBytes(destination, bytes)
    }

    fun deleteIfExists(path: String): Boolean {
        if (!exists(path)) return false
        return fileManager.removeItemAtPath(path, error = null)
    }

    /** SQLite 文件头 `SQLite format 3\0`。 */
    fun looksLikeSqlite(path: String): Boolean {
        return readBytes(path)?.let { hasHeader(it) } ?: false
    }

    fun hasHeader(head: ByteArray): Boolean {
        if (head.size < 16) return false
        val expected = "SQLite format 3\u0000"
        for (index in expected.indices) {
            if (head[index] != expected[index].code.toByte()) return false
        }
        return true
    }
}
