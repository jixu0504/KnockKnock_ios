package com.rhodes.privatechat.shared.sync

import com.rhodes.privatechat.shared.domain.media.MediaRepository
import com.rhodes.privatechat.shared.domain.media.MediaStore
import com.rhodes.privatechat.shared.files.MediaStoreIos
import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.sync.SyncWire.text
import kotlinx.serialization.json.JsonObject

/**
 * 媒体搬运（计划书 v1.1 §6.4；task-11 接通图片）。
 *
 * 搬运的是**媒体 ID**，不是本地路径：本地 `media/<uuid>.<ext>` ↔ 同步目录 `media/<uuid>.<ext>`。
 * 只搬 `media/` 前缀：内置头像（数字 `1..147`）、备份导入的 `local-image/<sha24>`、远程 URL
 * 都不跨设备传（§6.4「源文件」行）。
 *
 * - 上传（本机图）：消息行里出现的 mediaId，本地主 media 有而同步目录没有 → 复制过去。
 * - 下载（对端图）：本地主 media 与 media-synced 都没有 → 从同步目录复制到**独立目录**
 *   `Application Support/media-synced/media/<uuid>.<ext>`（用户要求单独存放，便于整目录清理）。
 *   `MediaRepository.resolve` 会在主 media 根之后回退查 media-synced，因此渲染直接可用。
 *
 * 落盘一律经 [MediaStore]（C5：媒体只经 MediaRepository/MediaStore 层，Swift 不碰）。
 */
class MediaSync(
    private val store: MediaStore = MediaStoreIos(),
    private val repository: MediaRepository = MediaRepository(store),
) {

    private val pending = LinkedHashSet<String>()

    /** 从一条 upsert 行里收集媒体 ID（只有 chat_messages 会带）。 */
    fun collect(row: JsonObject) {
        collectContent(row.text("content"))
    }

    /** 从任意文本里收集媒体 ID（历史回填用）。 */
    fun collectContent(content: String?) {
        if (content.isNullOrEmpty()) return
        MEDIA_ID.findAll(content).forEach { match ->
            val id = match.value
            if (id.startsWith(MediaRepository.MEDIA_ID_PREFIX)) pending += id
        }
    }

    /**
     * 把本轮收集到的媒体双向搬运：本地有 → 上传到同步目录；本地缺 → 从同步目录下载到 media-synced。
     * 返回本轮成功搬运的数量（上传 + 下载）。
     */
    fun flush(folder: FolderStore): Int {
        var moved = 0
        for (id in pending) {
            val ok = if (hasMainMedia(id)) upload(id, folder) else download(id, folder)
            if (ok) moved += 1
        }
        pending.clear()
        return moved
    }

    /** 上传本机媒体到同步目录；已存在则跳过。返回是否新复制。 */
    fun upload(mediaId: String, folder: FolderStore): Boolean {
        val name = remoteName(mediaId) ?: return false
        val remotePath = REMOTE_PREFIX + name
        if (folder.fileSize(remotePath) >= 0L) return false // §6.4：已存在则跳过
        val localUrl = repository.resolve(mediaId) ?: return false
        val absolute = localUrl.removePrefix("file://")
        return folder.copyInto(absolute, remotePath) == null
    }

    /** 本地主 media 根是否已有该文件（不含 media-synced，用于区分「本机图」与「对端图」）。 */
    fun hasMainMedia(mediaId: String): Boolean {
        val name = remoteName(mediaId) ?: return false
        // 主 media 各搜索目录是否存在（与 resolve 相同布局，但不查 media-synced）
        val id = "media/$name"
        for (dir in MAIN_DIRS) {
            if (store.exists("$dir/$id")) return true
        }
        return false
    }

    /** 本地（主 media 或 media-synced）是否已可解析该媒体。 */
    fun hasLocal(mediaId: String): Boolean = repository.resolve(mediaId) != null

    /**
     * 按需下载：本地主 media 与 media-synced 都没有时，把同步目录 `media/<uuid>.<ext>` 复制到
     * `media-synced/media/<uuid>.<ext>`。成功（或已存在）返回 true。
     */
    fun ensureSynced(mediaId: String, folder: FolderStore?): Boolean {
        if (repository.resolve(mediaId) != null) return true
        if (folder == null) return false
        return download(mediaId, folder)
    }

    private fun download(mediaId: String, folder: FolderStore): Boolean {
        val name = remoteName(mediaId) ?: return false
        val rel = REMOTE_PREFIX + name
        if (store.existsSynced(rel)) return true
        val data = folder.readAll(rel) ?: return false
        val bytes = data.toByteArray()
        if (bytes.isEmpty()) return false
        return store.writeSyncedBytes(rel, bytes) && store.existsSynced(rel)
    }

    /** 清理整个 media-synced（下次渲染会再次按需拉回）。 */
    fun clearSynced(): Boolean = store.deleteAllSynced()

    /** media-synced 目录占用字节数（设置页展示）。 */
    fun syncedMediaBytes(): Long = store.syncedDirectorySizeBytes()

    /** 远端相对路径的媒体文件名（`media/<uuid>.<ext>` → `<uuid>.<ext>`）；非法 ID 返回 null。 */
    private fun remoteName(mediaId: String): String? {
        if (!mediaId.startsWith(MediaRepository.MEDIA_ID_PREFIX)) return null
        val name = mediaId.removePrefix(MediaRepository.MEDIA_ID_PREFIX)
        if (name.isEmpty() || name.contains('/') || name.contains("..")) return null
        return name
    }

    companion object {
        const val REMOTE_PREFIX = "media/"

        /** 主 media 根下的搜索目录（与 MediaRepository.searchDirsFor 的非音频顺序一致）。 */
        private val MAIN_DIRS = listOf("images", "chat_images", "voice", "newspapers")

        /** `media/<uuid>.<ext>`：36 位 UUID + 扩展名（契约 12 的正式值域）。 */
        private val MEDIA_ID = Regex("media/[0-9a-fA-F-]{36}\\.[A-Za-z0-9]+")
    }
}
