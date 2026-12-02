package com.rhodes.privatechat.shared.sync

import app.cash.sqldelight.db.SqlDriver

/**
 * 同步触发器的运行时安装（12 个：4 张业务表 × INSERT/UPDATE/DELETE）。
 *
 * 为什么不用「只在 33.sqm 里建触发器」：
 * SQLDelight 的 fresh 安装走 `Schema.create()`（只执行 `.sq` 里的建表语句），**不执行迁移**；
 * 而 `.sq` 里写 `CREATE TRIGGER` 会因为 NEW/OLD 伪表无法解析而生成失败（sqlite_3_18 方言实测）。
 * 因此：建表放 `.sq` + `33.sqm` 两处（fresh 与升级各走一条），触发器在建库后由本对象幂等安装。
 * `IF NOT EXISTS` 使重复调用无副作用，`33.sqm` 里同一份 DDL 用于已有库升级，两条路径结果一致。
 */
object SyncSchema {

    /** 与 33.sqm 逐字一致；改一处必须同步改另一处（有单测比对两者语句集合）。 */
    val TRIGGERS: List<String> = listOf(
        // ---------- chat_messages ----------
        """
        CREATE TRIGGER IF NOT EXISTS sync_msg_ins AFTER INSERT ON chat_messages
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            INSERT OR IGNORE INTO sync_map(tbl, local_key, local_id, uid, applied_rev, applied_dev, dirty, deleted, changed_at)
            VALUES ('chat_messages', CAST(NEW.id AS TEXT), NEW.id, lower(hex(randomblob(16))), 0, '', 1, 0, strftime('%s', 'now') * 1000);
            UPDATE sync_map SET dirty = 1, deleted = 0, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'chat_messages' AND local_key = CAST(NEW.id AS TEXT);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS sync_msg_upd AFTER UPDATE ON chat_messages
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            INSERT OR IGNORE INTO sync_map(tbl, local_key, local_id, uid, applied_rev, applied_dev, dirty, deleted, changed_at)
            VALUES ('chat_messages', CAST(NEW.id AS TEXT), NEW.id, lower(hex(randomblob(16))), 0, '', 1, 0, strftime('%s', 'now') * 1000);
            UPDATE sync_map SET dirty = 1, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'chat_messages' AND local_key = CAST(NEW.id AS TEXT);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS sync_msg_del AFTER DELETE ON chat_messages
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            UPDATE sync_map SET deleted = 1, dirty = 1, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'chat_messages' AND local_key = CAST(OLD.id AS TEXT);
        END
        """.trimIndent(),

        // ---------- chat_sessions ----------
        """
        CREATE TRIGGER IF NOT EXISTS sync_sess_ins AFTER INSERT ON chat_sessions
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            INSERT OR IGNORE INTO sync_map(tbl, local_key, local_id, uid, applied_rev, applied_dev, dirty, deleted, changed_at)
            VALUES ('chat_sessions', NEW.id, 0, lower(hex(randomblob(16))), 0, '', 1, 0, strftime('%s', 'now') * 1000);
            UPDATE sync_map SET dirty = 1, deleted = 0, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'chat_sessions' AND local_key = NEW.id;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS sync_sess_upd AFTER UPDATE ON chat_sessions
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            INSERT OR IGNORE INTO sync_map(tbl, local_key, local_id, uid, applied_rev, applied_dev, dirty, deleted, changed_at)
            VALUES ('chat_sessions', NEW.id, 0, lower(hex(randomblob(16))), 0, '', 1, 0, strftime('%s', 'now') * 1000);
            UPDATE sync_map SET dirty = 1, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'chat_sessions' AND local_key = NEW.id;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS sync_sess_del AFTER DELETE ON chat_sessions
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            UPDATE sync_map SET deleted = 1, dirty = 1, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'chat_sessions' AND local_key = OLD.id;
        END
        """.trimIndent(),

        // ---------- operators ----------
        """
        CREATE TRIGGER IF NOT EXISTS sync_op_ins AFTER INSERT ON operators
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            INSERT OR IGNORE INTO sync_map(tbl, local_key, local_id, uid, applied_rev, applied_dev, dirty, deleted, changed_at)
            VALUES ('operators', NEW.id, 0, lower(hex(randomblob(16))), 0, '', 1, 0, strftime('%s', 'now') * 1000);
            UPDATE sync_map SET dirty = 1, deleted = 0, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'operators' AND local_key = NEW.id;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS sync_op_upd AFTER UPDATE ON operators
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            INSERT OR IGNORE INTO sync_map(tbl, local_key, local_id, uid, applied_rev, applied_dev, dirty, deleted, changed_at)
            VALUES ('operators', NEW.id, 0, lower(hex(randomblob(16))), 0, '', 1, 0, strftime('%s', 'now') * 1000);
            UPDATE sync_map SET dirty = 1, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'operators' AND local_key = NEW.id;
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS sync_op_del AFTER DELETE ON operators
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            UPDATE sync_map SET deleted = 1, dirty = 1, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'operators' AND local_key = OLD.id;
        END
        """.trimIndent(),

        // ---------- relationships ----------
        """
        CREATE TRIGGER IF NOT EXISTS sync_rel_ins AFTER INSERT ON relationships
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            INSERT OR IGNORE INTO sync_map(tbl, local_key, local_id, uid, applied_rev, applied_dev, dirty, deleted, changed_at)
            VALUES ('relationships', CAST(NEW.id AS TEXT), NEW.id, lower(hex(randomblob(16))), 0, '', 1, 0, strftime('%s', 'now') * 1000);
            UPDATE sync_map SET dirty = 1, deleted = 0, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'relationships' AND local_key = CAST(NEW.id AS TEXT);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS sync_rel_upd AFTER UPDATE ON relationships
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            INSERT OR IGNORE INTO sync_map(tbl, local_key, local_id, uid, applied_rev, applied_dev, dirty, deleted, changed_at)
            VALUES ('relationships', CAST(NEW.id AS TEXT), NEW.id, lower(hex(randomblob(16))), 0, '', 1, 0, strftime('%s', 'now') * 1000);
            UPDATE sync_map SET dirty = 1, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'relationships' AND local_key = CAST(NEW.id AS TEXT);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS sync_rel_del AFTER DELETE ON relationships
        WHEN (SELECT value FROM sync_state WHERE key = 'paused') IS NOT '1'
        BEGIN
            UPDATE sync_map SET deleted = 1, dirty = 1, changed_at = strftime('%s', 'now') * 1000
            WHERE tbl = 'relationships' AND local_key = CAST(OLD.id AS TEXT);
        END
        """.trimIndent(),
    )

    /**
     * 幂等安装：每个建库路径调用一次即可。
     *
     * 刻意不加「装过一次就跳过」的静态标志：同一进程里测试会开多个库，
     * 标志会让第二个库没有触发器。12 条 `IF NOT EXISTS` 的开销可忽略。
     */
    fun ensureTriggers(driver: SqlDriver) {
        TRIGGERS.forEach { sql -> driver.execute(null, sql, 0) }
    }
}