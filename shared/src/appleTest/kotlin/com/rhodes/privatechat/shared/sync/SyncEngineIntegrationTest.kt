package com.rhodes.privatechat.shared.sync

import com.rhodes.privatechat.shared.db.DatabaseLocations
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.data.DatabaseMessageMaxIdSource
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.media.MediaStore
import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.security.toNSData
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.Foundation.NSData
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDefaults
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 引擎级同步单测（appleTest，macosArm64Test 会跑）：真 SQLite（含 12 个触发器）+ 内存伪目录，
 * 覆盖 commonTest 测不到的「真 DB 游标回退」与「同 uid 幂等重放」。
 *
 * 说明：这是**单机模拟对端**——伪目录里的 `dev_peer*.jsonl` 由测试手写，模拟另一台设备。
 * 没有真实双机/真实 iCloud 参与。
 */
@OptIn(ExperimentalForeignApi::class)
class SyncEngineIntegrationTest {

    private companion object {
        var counter = 0
    }

    private fun openDb(): Pair<RhodesDatabase, String> {
        val unique = "${platform.posix.getpid()}_${counter++}"
        // macOS 下 NativeSqliteDriver 必须经 basePath 指定可写目录（裸文件名会「unable to open database file」）；
        // createDriverAt 走 sqliter Extended.basePath，且由 schema 自动建表（不要再显式 Schema.create）。
        val dbPath = "${NSTemporaryDirectory()}/sync_engine_test_$unique.db"
        val driver = DatabaseLocations.createDriverAt(dbPath)
        SyncSchema.ensureTriggers(driver)
        return RhodesDatabase(driver) to unique
    }

    private fun engineFor(db: RhodesDatabase, suite: String, dev: String = "test-dev"): Pair<SyncEngine, FakeFolderStore> {
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suite)))
        val allocator = MessageIdAllocator(DatabaseMessageMaxIdSource(db), settings)
        val folder = FakeFolderStore()
        val engine = SyncEngine(db, settings, allocator, MediaSync(FakeMediaStore()), dev)
        return engine to folder
    }

    private fun peerMessageRow(content: String): JsonObject = buildJsonObject {
        put("sessionId", "session_peer")
        put("senderId", "sev")
        put("senderName", "赛维里安")
        put("content", content)
        put("type", "text")
        put("mode", "online")
        put("timestamp", 1767000000000L)
        put("isMe", 0)
    }

    private fun peerLine(uid: String, rev: Long, content: String): String =
        SyncWire.encodeRow("peer", "chat_messages", uid, SyncWire.OP_UPSERT, rev, peerMessageRow(content))

    private fun peerMessageLine(sessionId: String, uid: String, rev: Long, content: String): String {
        val row = buildJsonObject {
            put("sessionId", sessionId)
            put("senderId", "sev")
            put("senderName", "赛维里安")
            put("content", content)
            put("type", "text")
            put("mode", "online")
            put("timestamp", rev)
            put("isMe", 0)
        }
        return SyncWire.encodeRow("peer", "chat_messages", uid, SyncWire.OP_UPSERT, rev, row)
    }

    @Test
    fun pushAndRead_peerRows_applyOnce_andDirtyDrains() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)

        // 本地先发一条消息（触发器应自动进 sync_map）
        db.syncRowsQueries.syncInsertMessage(
            id = 1, sessionId = "session_peer", senderId = "me", senderName = "我",
            content = "本地首发", type = "text", mode = "online", emotion = "", activity = "",
            location = "", narration = "", segmentGroup = "", intimacyChange = 0, timestamp = 100L, isMe = 1,
        )
        assertEquals(1L, SyncMapRepo(db).countDirty(), "本地插入应产生一条脏行")

        engine.run(folder, manual = true)
        assertEquals(0L, SyncMapRepo(db).countDirty(), "追加后脏行应清零")
        val own = folder.text("dev_test-dev.jsonl")
        assertTrue(own.isNotBlank(), "应写出本机日志")
        val ownLines = own.trim('\n').split('\n')
        val decoded = ownLines.map { SyncWire.decode(it) }
        assertTrue(decoded.all { it is DecodeOutcome.Ok }, "本机日志每行都应可解析")
        assertTrue(decoded.any { (it as DecodeOutcome.Ok).line is RowLine }, "至少一条 row 行")
    }

    @Test
    fun idempotentReplay_duplicateUidRows_insertOnlyOnce() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)
        val before = db.chatMessagesQueries.getMessageCount().executeAsOne()

        // 对端文件里同一条 uid 写两遍（幂等：应只落一条）
        folder.put("dev_peer.jsonl", peerLine("uid-dup", 5L, "重复消息") + peerLine("uid-dup", 5L, "重复消息"))
        engine.run(folder, manual = true)

        val after = db.chatMessagesQueries.getMessageCount().executeAsOne()
        assertEquals(before + 1, after, "同 uid 重复行必须只落一条")
        assertNotNull(SyncMapRepo(db).mappingByUid("uid-dup"), "uid 应建立映射")

        // 再跑一轮（无新字节，走游标快路径）：不得重复
        engine.run(folder, manual = true)
        assertEquals(after, db.chatMessagesQueries.getMessageCount().executeAsOne(), "游标已消费，重跑不得重复")
    }

    @Test
    fun cursorFallback_resetsToZero_whenFileShrinks_andReReads() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)

        // 第一版：一条较长内容，把游标推到较大偏移
        val longContent = "长内容".repeat(50)
        folder.put("dev_shrink.jsonl", peerLine("uid-long", 8L, longContent))
        val sizeA = folder.fileSize("dev_shrink.jsonl")
        engine.run(folder, manual = true)
        assertNotNull(SyncMapRepo(db).mappingByUid("uid-long"), "首轮应应用长内容行")
        assertEquals(sizeA, SyncMapRepo(db).cursor("dev_shrink.jsonl"), "游标应推进到文件末尾")

        // 文件被替换成更短的新内容（模拟 iCloud 冲突还原/用户手改）
        folder.put("dev_shrink.jsonl", peerLine("uid-short", 9L, "短"))
        val sizeB = folder.fileSize("dev_shrink.jsonl")
        assertTrue(sizeB < sizeA, "构造前提：新文件必须更短")

        val snapshot = engine.run(folder, manual = true)
        assertNotNull(SyncMapRepo(db).mappingByUid("uid-short"), "缩短后应重置游标并从 0 全量重读，应用新行")
        assertEquals(1L, snapshot.cursorResets, "状态应记一次游标重置")
    }

    // ---------- A：合并远端消息后重算父会话摘要 ----------

    @Test
    fun mergeRemoteMessage_refreshesParentSessionSummary_andPreservesPinned() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)

        db.chatSessionsQueries.insertSession(
            "session_peer", "op1", "赛维里安", "旧摘要", 10L, "online", 1L, 0L, "", "", "", "",
        )
        db.chatSessionsQueries.insertSession(
            "session_other", "op2", "其他", "其他摘要", 20L, "online", 0L, 0L, "", "", "", "",
        )

        // 对端写入两条 session_peer 消息，后者更晚
        folder.put(
            "dev_peer.jsonl",
            peerMessageLine("session_peer", "uid-a", 30L, "第一条") +
                peerMessageLine("session_peer", "uid-b", 40L, "第二条最新"),
        )
        engine.run(folder, manual = true)

        val summary = db.chatSessionsQueries.getSession("session_peer") { _, _, _, lastMessage, lastTime, _, isPinned, _, _, _, _, _ ->
            Triple(lastMessage, lastTime, isPinned)
        }.executeAsOne()
        assertEquals("第二条最新", summary.first, "会话摘要应等于最新消息（文本取前 50 字）")
        assertEquals(40L, summary.second, "会话 lastTime 应等于最新消息 timestamp")
        assertEquals(1L, summary.third, "不得覆盖用户手动置顶")
    }

    @Test
    fun mergeRemoteMessage_reordersLeftPanelByLastTime() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)
        // 两个都未置顶，初始 session_older 更旧
        db.chatSessionsQueries.insertSession("session_older", "op1", "旧", "旧", 10L, "online", 0L, 0L, "", "", "", "")
        db.chatSessionsQueries.insertSession("session_newer", "op2", "新", "新", 20L, "online", 0L, 0L, "", "", "", "")
        folder.put("dev_peer.jsonl", peerMessageLine("session_older", "uid-x", 99L, "最新一条"))
        engine.run(folder, manual = true)

        val ordered = db.chatSessionsQueries.getAllSessions { id, _, _, _, _, _, _, _, _, _, _, _ -> id }.executeAsList()
        assertEquals("session_older", ordered.first(), "合并后按 lastTime 降序，收到最新消息的会话应排到最前")
    }

    // ---------- B：设置键同步（prompt_* / identity） ----------

    @Test
    fun settingsSync_syncsWhitelist_acrossDevices_butSkipsLocalKeys() = runBlocking {
        val folder = FakeFolderStore()
        val (engineA, settingsA) = makeEngine(dev = "devA", folder = folder)
        settingsA.putString("prompt_online_greeting", "甲机问候")
        settingsA.putInt("prompt_online_greeting_version", 5)
        settingsA.putString("user_signature", "甲签名")
        // 本机专属键：不得进入同步日志
        settingsA.putBoolean("sync_enabled", true)
        settingsA.putString("knock.syncFolder.bookmark.ios", "private-bookmark")
        engineA.run(folder, manual = true)

        val ownLog = folder.text("dev_devA.jsonl")
        assertTrue(ownLog.contains("prompt_online_greeting"), "提示词键应写入本机日志")
        assertTrue(ownLog.contains("user_signature"), "身份键应写入本机日志")
        assertFalse(ownLog.contains("sync_enabled"), "同步开关不得同步")
        assertFalse(ownLog.contains("knock.syncFolder"), "bookmark 不得同步")

        val (engineB, settingsB) = makeEngine(dev = "devB", folder = folder)
        engineB.run(folder, manual = true)
        assertEquals("甲机问候", settingsB.getString("prompt_online_greeting", ""), "对端应收到提示词")
        assertEquals(5, settingsB.getInt("prompt_online_greeting_version", 0), "版本号应保持 Int 类型写入")
        assertEquals("甲签名", settingsB.getString("user_signature", ""), "对端应收到用户身份")
    }

    @Test
    fun settingsSync_propagatesDeletion() = runBlocking {
        val folder = FakeFolderStore()
        val (engineA, settingsA) = makeEngine(dev = "devA", folder = folder)
        settingsA.putString("prompt_to_delete", "v1")
        engineA.run(folder, manual = true)

        val (engineB, settingsB) = makeEngine(dev = "devB", folder = folder)
        engineB.run(folder, manual = true)
        assertEquals("v1", settingsB.getString("prompt_to_delete", ""), "首轮应同步到对端")

        settingsA.remove("prompt_to_delete")
        engineA.run(folder, manual = true)
        engineB.run(folder, manual = true)
        assertFalse(settingsB.hasSettingKey("prompt_to_delete"), "删除应作为 kv delete 传播到对端")
    }

    // ---------- 合并丢行回归 ----------

    @Test
    fun applyBatch_oneBadJsonLine_doesNotDropOthers() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)
        val good = (1..10).map { i -> peerMessageLine("session_bulk", "uid-bad-$i", i.toLong(), "第${i}条") }
        // 第 5 行替换成坏 JSON（保留换行，模拟真实的一行坏数据）
        val batch = good.toMutableList().also { it[4] = "{ this is not json\n" }
        folder.put("dev_peer.jsonl", batch.joinToString(""))

        engine.run(folder, manual = true)

        // 其余 9 条必须全部落地
        val applied = (1..10).filter { i -> SyncMapRepo(db).mappingByUid("uid-bad-$i") != null }
        assertEquals(9, applied.size, "坏行只应跳过自己，其余 9 条都应应用；实际=${applied}")
    }

    @Test
    fun applyManyRows_threeChunks_allApplied() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)
        val n = 1200
        val text = buildString {
            for (i in 1..n) append(peerMessageLine("session_bulk", "uid-bulk-$i", i.toLong(), "消息$i"))
        }
        folder.put("dev_bulk.jsonl", text)

        engine.run(folder, manual = true)

        val count = db.chatMessagesQueries.getMessageCount().executeAsOne()
        assertEquals(n.toLong(), count, "1200 条跨 3 个 500 行批次应全部应用")
    }

    @Test
    fun forceFullRescan_recoversRowsWhenCursorAdvancedButNotApplied() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)
        val n = 10
        folder.put(
            "dev_peer.jsonl",
            (1..n).joinToString("") { i -> peerMessageLine("session_bulk", "uid-rec-$i", i.toLong(), "补$i") },
        )
        // 模拟真实故障：游标已前进到末尾，但行从未落地
        SyncMapRepo(db).setCursor("dev_peer.jsonl", folder.fileSize("dev_peer.jsonl"))
        engine.run(folder, manual = true)
        assertEquals(0L, db.chatMessagesQueries.getMessageCount().executeAsOne(), "前提：游标已在末尾，普通同步应快路径跳过")

        // 强制全量重读（cursor 归 0，按 uid 幂等重放）
        engine.run(folder, manual = true, fullRescan = true)
        assertEquals(n.toLong(), db.chatMessagesQueries.getMessageCount().executeAsOne(), "全量重读应补回全部丢行")
    }

    @Test
    fun badLine_holdsCursor_andRecoversOnRetry() = runBlocking {
        val (db, suite) = openDb()
        val (engine, folder) = engineFor(db, suite)
        val good = (1..3).map { i -> peerMessageLine("session_bulk", "uid-h-$i", i.toLong(), "第${i}条") }
        folder.put("dev_peer.jsonl", (good + listOf("{ broken\n")).joinToString(""))

        engine.run(folder, manual = true)
        assertEquals(3, (1..3).count { SyncMapRepo(db).mappingByUid("uid-h-$it") != null }, "3 条好行应应用")
        assertEquals(0L, SyncMapRepo(db).cursor("dev_peer.jsonl"), "有坏行时游标必须停住（不得跳过未应用字节）")

        // 文件被修复/补齐（坏行换成第 4 条好行）→ 重读应全部拿到并推进游标
        folder.put(
            "dev_peer.jsonl",
            (good + peerMessageLine("session_bulk", "uid-h-4", 4L, "第4条")).joinToString(""),
        )
        engine.run(folder, manual = true)
        assertEquals(4, (1..4).count { SyncMapRepo(db).mappingByUid("uid-h-$it") != null }, "重读应补回第 4 条")
        assertEquals(folder.fileSize("dev_peer.jsonl"), SyncMapRepo(db).cursor("dev_peer.jsonl"), "干净后游标应推进到末尾")
    }

    private fun makeEngine(dev: String, folder: FakeFolderStore): Pair<SyncEngine, SettingsRepository> {
        val (db, suite) = openDb()
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suite)))
        val allocator = MessageIdAllocator(DatabaseMessageMaxIdSource(db), settings)
        val engine = SyncEngine(db, settings, allocator, MediaSync(FakeMediaStore()), dev)
        return engine to settings
    }
}

/**
 * 内存伪同步目录（模拟对端 iCloud 目录）：仅实现引擎用到的文件语义，不碰真实磁盘。
 */
private class FakeFolderStore : FolderStore {
    private val files = mutableMapOf<String, ByteArray>()

    fun put(relativePath: String, text: String) {
        files[relativePath] = text.encodeToByteArray()
    }

    fun text(relativePath: String): String = files[relativePath]?.decodeToString().orEmpty()

    override fun ensureAuthorized(): Boolean = true
    override fun requestAccess(): String? = null

    override fun fileSize(relativePath: String): Long = files[relativePath]?.size?.toLong() ?: -1L

    override fun read(relativePath: String, offset: Long): NSData? {
        val bytes = files[relativePath] ?: return null
        if (offset >= bytes.size) return ByteArray(0).toNSData()
        return bytes.copyOfRange(offset.toInt(), bytes.size).toNSData()
    }

    override fun append(relativePath: String, data: NSData): String? {
        val incoming = data.toByteArray()
        files[relativePath] = (files[relativePath] ?: ByteArray(0)) + incoming
        return null
    }

    override fun listFiles(prefix: String): List<String> =
        files.keys.filter { it.startsWith(prefix) && !it.removePrefix(prefix).contains('/') }.sorted()

    override fun copyInto(absolutePath: String, relativePath: String): String? = null

    override fun remove(relativePath: String): String? =
        if (files.remove(relativePath) != null) null else "missing"

    override fun readAll(relativePath: String): NSData? = files[relativePath]?.toNSData()
}

/** 最小伪媒体层：测试里不带图片，所有写入视作成功、读取视作缺失。 */
private class FakeMediaStore : MediaStore {
    override fun ensureDirectories(): List<String> = emptyList()
    override fun readSourceBytes(ref: String): ByteArray? = null
    override fun writeBytes(relativePath: String, bytes: ByteArray): Boolean = true
    override fun readBytes(relativePath: String): ByteArray? = null
    override fun exists(relativePath: String): Boolean = false
    override fun delete(relativePath: String): Boolean = true
    override fun fileUrl(relativePath: String): String = "file:///tmp/$relativePath"
    override fun deleteAbsolutePath(path: String): Boolean = true
}
