package com.rhodes.privatechat.shared.sync

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.db.Sync_map
import kotlin.time.Clock

/**
 * 影子表 / 运行态 / 冲突留痕的读写（计划书 v1.1 §6.1、§5.4、§6.2）。
 *
 * 所有跨设备的「身份与顺序」都在这里：uid 映射（脏行扫描）、字节偏移游标、Lamport 计数、
 * `paused` 守卫。引擎只调本类，不直接写这三张表，保证单一来源（§13 R9）。
 */
class SyncMapRepo(private val db: RhodesDatabase) {

    private val mapQueries get() = db.syncMapQueries
    private val stateQueries get() = db.syncStateQueries
    private val conflictQueries get() = db.syncConflictQueries

    // ---------- 影子表 ----------

    fun dirtyRows(limit: Long): List<Sync_map> = mapQueries.dirtyRows(limit).executeAsList()

    fun mappingByUid(uid: String): Sync_map? = mapQueries.mappingByUid(uid).executeAsOneOrNull()

    fun mappingForRow(tbl: String, localKey: String): Sync_map? =
        mapQueries.mappingForRow(tbl, localKey).executeAsOneOrNull()

    fun insertMapping(
        tbl: String,
        localKey: String,
        localId: Long,
        uid: String,
        appliedRev: Long,
        appliedDev: String,
        dirty: Boolean,
        deleted: Boolean,
        changedAt: Long = now(),
    ) {
        mapQueries.insertMapping(
            tbl = tbl,
            local_key = localKey,
            local_id = localId,
            uid = uid,
            applied_rev = appliedRev,
            applied_dev = appliedDev,
            dirty = if (dirty) 1L else 0L,
            deleted = if (deleted) 1L else 0L,
            changed_at = changedAt,
        )
    }

    fun markPushed(tbl: String, localKey: String, rev: Long, dev: String) {
        mapQueries.markPushed(
            applied_rev = rev,
            applied_dev = dev,
            changed_at = now(),
            tbl = tbl,
            local_key = localKey,
        )
    }

    fun deleteMapping(tbl: String, localKey: String) = mapQueries.deleteMapping(tbl, localKey)

    /** 历史行补 uid（首次升级到 0.5.0）。返回补出来的行数近似值（SQL 不回报逐条计数）。 */
    fun backfillAll() {
        mapQueries.backfillMessages()
        mapQueries.backfillSessions()
        mapQueries.backfillOperators()
        mapQueries.backfillRelationships()
    }

    fun countDirty(): Long = mapQueries.countDirty().executeAsOne()

    fun countMapped(tbl: String): Long = mapQueries.countMapped(tbl).executeAsOne()

    fun countAllMapped(): Long = SyncWire.TABLES.sumOf { countMapped(it) }

    fun countTombstones(): Long = mapQueries.countTombstones().executeAsOne()

    // ---------- 运行态 ----------

    fun state(key: String): String? = stateQueries.readState(key).executeAsOneOrNull()

    fun putState(key: String, value: String) {
        stateQueries.writeState(key, value)
    }

    fun lamport(): Long = state(key = KEY_LAMPORT)?.toLongOrNull() ?: 0L

    fun setLamport(value: Long) = putState(KEY_LAMPORT, value.toString())

    fun cursor(dev: String): Long = state("$KEY_CURSOR_PREFIX$dev")?.toLongOrNull() ?: 0L

    fun setCursor(dev: String, offset: Long) = putState("$KEY_CURSOR_PREFIX$dev", offset.toString())

    /** 强制全量重读用：清空所有对端游标（下轮从 0 重放整份日志，按 uid 幂等）。 */
    fun resetAllCursors() {
        allStateKeys().filter { it.startsWith(KEY_CURSOR_PREFIX) }.forEach { removeState(it) }
    }

    fun isSeeded(dev: String): Boolean = state("$KEY_SEEDED_PREFIX$dev") == "1"

    fun markSeeded(dev: String) = putState("$KEY_SEEDED_PREFIX$dev", "1")

    /**
     * `paused` 守卫（§6.1）：'1' 时 12 个触发器全部静默。
     * 只允许在读入远端行/备份恢复这两种批量写场景里短暂置位，且必须包在事务里复位。
     */
    fun setPaused(paused: Boolean) = putState(KEY_PAUSED, if (paused) "1" else "0")

    fun isPaused(): Boolean = state(KEY_PAUSED) == "1"

    fun allStateKeys(): List<String> = stateQueries.allKeys().executeAsList()

    fun removeState(key: String) = stateQueries.deleteState(key)

    // ---------- 设置键（kv）影子：值为规范字符串，rev/dev 与 Lamport/LWW 同源 ----------

    fun kvShadowValue(key: String): String? = state(KEY_KV_VAL + key)

    fun kvShadowRev(key: String): Pair<Long, String>? {
        val raw = state(KEY_KV_REV + key) ?: return null
        val sep = raw.indexOf('|')
        if (sep < 0) return null
        val rev = raw.substring(0, sep).toLongOrNull() ?: return null
        return rev to raw.substring(sep + 1)
    }

    fun setKvShadow(key: String, value: String?, rev: Long, dev: String) {
        if (value == null) removeState(KEY_KV_VAL + key) else putState(KEY_KV_VAL + key, value)
        putState(KEY_KV_REV + key, "$rev|$dev")
    }

    /** 所有已登记影子的设置键（含本地已删除、仅有 rev 的键）。 */
    fun kvShadowKeys(): List<String> =
        allStateKeys().filter { it.startsWith(KEY_KV_REV) }.map { it.removePrefix(KEY_KV_REV) }

    // ---------- 冲突留痕 ----------

    fun addConflict(uid: String, tbl: String, localRev: Long, remoteRev: Long, resolution: String) {
        conflictQueries.insertConflict(uid, tbl, localRev, remoteRev, resolution, now())
    }

    fun recentConflicts(limit: Long): List<SyncConflictDto> =
        conflictQueries.recentConflicts(limit) { _, uid, tbl, localRev, remoteRev, resolution, at ->
            SyncConflictDto(uid, tbl, localRev, remoteRev, resolution, at)
        }.executeAsList()

    fun countConflicts(): Long = conflictQueries.countConflicts().executeAsOne()

    fun clearConflicts() = conflictQueries.clearConflicts()

    companion object {
        const val KEY_LAMPORT = "lamport"
        const val KEY_PAUSED = "paused"
        const val KEY_CURSOR_PREFIX = "cursor."
        const val KEY_SEEDED_PREFIX = "seeded."
        const val KEY_DEVICE_NAME = "sync_device_name"
        const val KEY_ENABLED = "sync_enabled"
        const val KEY_MEDIA_SINCE_DAYS = "sync_media_since_days"
        const val KEY_KV_VAL = "kv.val."
        const val KEY_KV_REV = "kv.rev."

        fun now(): Long = Clock.System.now().toEpochMilliseconds()
    }
}