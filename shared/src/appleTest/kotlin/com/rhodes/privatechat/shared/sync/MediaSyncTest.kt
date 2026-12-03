package com.rhodes.privatechat.shared.sync

import com.rhodes.privatechat.shared.db.DatabaseLocations
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.data.DatabaseMessageMaxIdSource
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.media.MediaRepository
import com.rhodes.privatechat.shared.domain.media.MediaStore
import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.security.toNSData
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.Foundation.NSData
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDefaults
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 图片跨设备同步（task-11）：伪远端写入「带图消息」+ 同步目录里有图 → 本地缺 → 合并后按需
 * 下载到独立目录 media-synced → `MediaRepository.resolve` 命中；本机发图 → 上传到同步目录。
 *
 * 单机模拟对端：伪目录手写 peer 文件与图片字节，无真实双机/iCloud。
 */
@OptIn(ExperimentalForeignApi::class)
class MediaSyncTest {

    private companion object {
        var counter = 0
        const val MEDIA_ID = "media/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.png"
        const val MEDIA_NAME = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.png"
    }

    private fun openDb(): Pair<RhodesDatabase, String> {
        val unique = "${platform.posix.getpid()}_${counter++}"
        val driver = DatabaseLocations.createDriverAt("${NSTemporaryDirectory()}/media_sync_test_$unique.db")
        SyncSchema.ensureTriggers(driver)
        return RhodesDatabase(driver) to unique
    }

    private fun imageMessageLine(content: String): String {
        val row = buildJsonObject {
            put("sessionId", "session_img")
            put("senderId", "sev")
            put("senderName", "赛维里安")
            put("content", content)
            put("type", "image")
            put("mode", "online")
            put("timestamp", 1767000000000L)
            put("isMe", 0)
        }
        return SyncWire.encodeRow("peer", "chat_messages", "uid-img-1", SyncWire.OP_UPSERT, 1L, row)
    }

    @Test
    fun remoteImage_isDownloadedToMediaSynced_andResolves() = runBlocking {
        val (db, suite) = openDb()
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suite)))
        val allocator = MessageIdAllocator(DatabaseMessageMaxIdSource(db), settings)
        val store = MediaSyncFakeStore()
        val mediaSync = MediaSync(store, MediaRepository(store))
        val engine = SyncEngine(db, settings, allocator, mediaSync, "test-dev")
        val folder = MediaSyncFakeFolder()

        val imageBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7)
        folder.put("media/$MEDIA_NAME", imageBytes) // 对端已上传到同步目录
        folder.put("dev_peer.jsonl", imageMessageLine("看这张图 $MEDIA_ID"))

        // 前提：本地主 media 与 media-synced 都没有
        assertEquals(null, MediaRepository(store).resolve(MEDIA_ID))

        engine.run(folder, manual = true)

        // 合并后按需下载到 media-synced，resolve 命中
        assertTrue(store.existsSynced("media/$MEDIA_NAME"), "远端图片应被下载到 media-synced")
        val resolved = MediaRepository(store).resolve(MEDIA_ID)
        assertNotNull(resolved, "resolve 应回退命中 media-synced")
        assertTrue(resolved.contains("media-synced"), "解析路径应来自 media-synced：$resolved")
        assertEquals(1L, db.chatMessagesQueries.getMessageCount().executeAsOne(), "带图消息本身应落地")
    }

    @Test
    fun localImage_isUploadedToSyncFolder() = runBlocking {
        val (db, suite) = openDb()
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suite)))
        val allocator = MessageIdAllocator(DatabaseMessageMaxIdSource(db), settings)
        val store = MediaSyncFakeStore()
        val mediaSync = MediaSync(store, MediaRepository(store))
        val engine = SyncEngine(db, settings, allocator, mediaSync, "test-dev")
        val folder = MediaSyncFakeFolder()

        // 本机在主 media 根已有一张图（ingest 落点 images/media/<uuid>.ext）
        store.writeBytes("images/$MEDIA_ID", byteArrayOf(9, 8, 7, 6))
        folder.sourceBytes = { absolute -> store.readBytes(absolute.removePrefix("/media/")) }
        // 本机发一条带图消息（触发器自动进 sync_map 脏行）
        db.syncRowsQueries.syncInsertMessage(
            id = 1, sessionId = "session_img", senderId = "me", senderName = "我",
            content = "我发的图 $MEDIA_ID", type = "image", mode = "online", emotion = "", activity = "",
            location = "", narration = "", segmentGroup = "", intimacyChange = 0, timestamp = 1767000000000L, isMe = 1,
        )

        engine.run(folder, manual = true)

        assertTrue(folder.fileSize("media/$MEDIA_NAME") >= 0L, "本机图片应上传到同步目录同名路径")
    }

    @Test
    fun clearSynced_thenResolveMisses_andCanRefetch() = runBlocking {
        val (db, suite) = openDb()
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suite)))
        val allocator = MessageIdAllocator(DatabaseMessageMaxIdSource(db), settings)
        val store = MediaSyncFakeStore()
        val mediaSync = MediaSync(store, MediaRepository(store))
        val engine = SyncEngine(db, settings, allocator, mediaSync, "test-dev")
        val folder = MediaSyncFakeFolder()
        folder.put("media/$MEDIA_NAME", byteArrayOf(1, 1, 1))
        folder.put("dev_peer.jsonl", imageMessageLine("图 $MEDIA_ID"))
        engine.run(folder, manual = true)
        assertNotNull(MediaRepository(store).resolve(MEDIA_ID))

        mediaSync.clearSynced()
        assertEquals(null, MediaRepository(store).resolve(MEDIA_ID), "清理后应再次缺失")

        // 渲染期按需拉回
        assertTrue(mediaSync.ensureSynced(MEDIA_ID, folder))
        assertNotNull(MediaRepository(store).resolve(MEDIA_ID), "按需拉回后应再次可解析")
        Unit
    }

    @Test
    fun historicalImage_isBackfilledToSyncFolder_onFirstSync() = runBlocking {
        val (db, suite) = openDb()
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suite)))
        val allocator = MessageIdAllocator(DatabaseMessageMaxIdSource(db), settings)
        val store = MediaSyncFakeStore()
        val mediaSync = MediaSync(store, MediaRepository(store))
        val engine = SyncEngine(db, settings, allocator, mediaSync, "test-dev")
        val folder = MediaSyncFakeFolder()
        folder.sourceBytes = { absolute -> store.readBytes(absolute.removePrefix("/media/")) }

        // 历史消息：本机主 media 有图，但该消息早已作为干净行推送过（dirty=0），从未上传过图片
        store.writeBytes("images/$MEDIA_ID", byteArrayOf(4, 4, 4))
        db.syncRowsQueries.syncInsertMessage(
            id = 1, sessionId = "session_img", senderId = "me", senderName = "我",
            content = "历史图 $MEDIA_ID", type = "image", mode = "online", emotion = "", activity = "",
            location = "", narration = "", segmentGroup = "", intimacyChange = 0, timestamp = 1767000000000L, isMe = 1,
        )
        SyncMapRepo(db).markPushed("chat_messages", "1", 5L, "old-dev")

        engine.run(folder, manual = true)
        assertTrue(folder.fileSize("media/$MEDIA_NAME") >= 0L, "首次同步应回填上传历史图片")
    }
}

/** 内存伪 MediaStore：主 media 根 + media-synced 两个独立映射。 */
private class MediaSyncFakeStore : MediaStore {
    private val main = mutableMapOf<String, ByteArray>()
    private val synced = mutableMapOf<String, ByteArray>()

    override fun ensureDirectories(): List<String> = emptyList()
    override fun readSourceBytes(ref: String): ByteArray? = null
    override fun writeBytes(relativePath: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        main[relativePath] = bytes
        return true
    }
    override fun readBytes(relativePath: String): ByteArray? = main[relativePath]
    override fun exists(relativePath: String): Boolean = main.containsKey(relativePath)
    override fun delete(relativePath: String): Boolean { main.remove(relativePath); return true }
    override fun fileUrl(relativePath: String): String = "file:///media/$relativePath"
    override fun deleteAbsolutePath(path: String): Boolean = true

    override fun writeSyncedBytes(relativePath: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        synced[relativePath] = bytes
        return true
    }
    override fun existsSynced(relativePath: String): Boolean = synced.containsKey(relativePath)
    override fun fileUrlSynced(relativePath: String): String = "file:///media-synced/$relativePath"
    override fun deleteAllSynced(): Boolean { synced.clear(); return true }
    override fun syncedDirectorySizeBytes(): Long = synced.values.sumOf { it.size.toLong() }
}

/** 内存伪同步目录。 */
private class MediaSyncFakeFolder : FolderStore {
    private val files = mutableMapOf<String, ByteArray>()
    var sourceBytes: ((String) -> ByteArray?)? = null
    fun put(relativePath: String, bytes: ByteArray) { files[relativePath] = bytes }
    fun put(relativePath: String, text: String) { files[relativePath] = text.encodeToByteArray() }

    override fun ensureAuthorized(): Boolean = true
    override fun requestAccess(): String? = null
    override fun fileSize(relativePath: String): Long = files[relativePath]?.size?.toLong() ?: -1L
    override fun read(relativePath: String, offset: Long): NSData? {
        val bytes = files[relativePath] ?: return null
        if (offset >= bytes.size) return ByteArray(0).toNSData()
        return bytes.copyOfRange(offset.toInt(), bytes.size).toNSData()
    }
    override fun append(relativePath: String, data: NSData): String? {
        files[relativePath] = (files[relativePath] ?: ByteArray(0)) + data.toByteArray()
        return null
    }
    override fun listFiles(prefix: String): List<String> =
        files.keys.filter { it.startsWith(prefix) && !it.removePrefix(prefix).contains('/') }.sorted()
    override fun copyInto(absolutePath: String, relativePath: String): String? {
        val bytes = sourceBytes?.invoke(absolutePath) ?: return "no-source"
        files[relativePath] = bytes
        return null
    }
    override fun remove(relativePath: String): String? = if (files.remove(relativePath) != null) null else "missing"
    override fun readAll(relativePath: String): NSData? = files[relativePath]?.toNSData()
}
