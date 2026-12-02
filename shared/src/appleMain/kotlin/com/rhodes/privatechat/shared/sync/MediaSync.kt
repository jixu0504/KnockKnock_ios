package com.rhodes.privatechat.shared.sync

import com.rhodes.privatechat.shared.domain.media.MediaRepository
import com.rhodes.privatechat.shared.domain.media.MediaStore
import com.rhodes.privatechat.shared.files.MediaStoreIos
import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.sync.SyncWire.text
import kotlinx.serialization.json.JsonObject

/**
 * 媒体搬运（计划书 v1.1 §6.4）。
 *
 * 搬运的是**媒体 ID**，不是本地路径：本地 `media/<uuid>.<ext>` → 同步目录 `media/<uuid>.<ext>`。
 * 只搬 `media/` 前缀：内置头像（数字 `1..147`）、备份导入的 `local-image/<sha24>`、远程 URL
 * 都不跨设备传（§6.4「源文件」行）。
 *
 * 上传：本轮同步推送的行里出现过的 mediaId，本地有文件而目录里没有 → 复制过去（协调写）。
 * 下载：懒加载——渲染时本地缺文件才调用 [ensureLocal]，由 `SyncBridge` 暴露给 Swift。
 * 落盘一律经 [MediaStore]（C5：媒体只经 MediaRepository/MediaStore 层，Swift 不碰）。
 */
class MediaSync(
    private val store: MediaStore = MediaStoreIos(),
    private val repository: MediaRepository = MediaRepository(store),
) {

    private val pending = LinkedHashSet<String>()

    /** 从一条 upsert 行里收集媒体 ID（只有 chat_messages 会带）。 */
    fun collect(row: JsonObject) {
        val content = row.text("content") ?: return
        if (content.isEmpty()) return
        MEDIA_ID.findAll(content).forEach { match ->
            val id = match.value
            if (id.startsWith(MediaRepository.MEDIA_ID_PREFIX)) pending += id
        }
    }

    /** 把本轮收集到的媒体复制到同步目录；已存在则跳过。返回复制数量。 */
    fun flush(folder: FolderStore): Int {
        var copied = 0
        for (id in pending) {
            if (upload(id, folder)) copied += 1
        }
        pending.clear()
        return copied
    }

    fun upload(mediaId: String, folder: FolderStore): Boolean {
        val name = remoteName(mediaId) ?: return false
        val remotePath = REMOTE_PREFIX + name
        if (folder.fileSize(remotePath) >= 0L) return false // §6.4：已存在同尺寸则跳过（此处按存在性跳过）
        val localUrl = repository.resolve(mediaId) ?: return false
        val absolute = localUrl.removePrefix("file://")
        return folder.copyInto(absolute, remotePath) == null
    }

    /** 本地是否已经有这个媒体文件。 */
    fun hasLocal(mediaId: String): Boolean = repository.resolve(mediaId) != null

    /**
     * 懒加载：本地缺文件时把同步目录里的 `media/<uuid>.<ext>` 复制到本地 media 根。
     * 返回本地 `file://` URL；失败返回 null（UI 显示「图片待下载」占位，可重试）。
     */
    fun ensureLocal(mediaId: String, folder: FolderStore): String? {
        repository.resolve(mediaId)?.let { return it }
        val name = remoteName(mediaId) ?: return null
        val data = folder.readAll(REMOTE_PREFIX + name) ?: return null
        val bytes = data.toByteArray()
        if (bytes.isEmpty()) return null
        // 落点与 MediaRepository.ingest 一致：<category>/media/<uuid>.<ext>；非音频首选 images/
        val relative = "images/$mediaId"
        if (!store.writeBytes(relative, bytes)) return null
        return repository.resolve(mediaId)
    }

    /** 远端相对路径的媒体文件名（`media/<uuid>.<ext>` → `<uuid>.<ext>`）；非法 ID 返回 null。 */
    private fun remoteName(mediaId: String): String? {
        if (!mediaId.startsWith(MediaRepository.MEDIA_ID_PREFIX)) return null
        val name = mediaId.removePrefix(MediaRepository.MEDIA_ID_PREFIX)
        if (name.isEmpty() || name.contains('/') || name.contains("..")) return null
        return name
    }

    /** 把字节交给本地媒体层（供移植/测试复用的最小写入路径）。 */
    fun writeLocal(mediaId: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return store.writeBytes("images/$mediaId", bytes)
    }

    companion object {
        const val REMOTE_PREFIX = "media/"

        /** `media/<uuid>.<ext>`：36 位 UUID + 扩展名（契约 12 的正式值域）。 */
        private val MEDIA_ID = Regex("media/[0-9a-fA-F-]{36}\\.[A-Za-z0-9]+")
    }
}
