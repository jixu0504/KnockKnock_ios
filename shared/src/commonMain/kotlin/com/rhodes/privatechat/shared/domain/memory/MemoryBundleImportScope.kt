package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemorySourceKind

/**
 * Scope gate for reviewed memory bundles.
 *
 * Bundle imports are initially enabled for one existing private chat. An empty
 * session id is intentionally never accepted because it has no auditable chat
 * boundary and must not become a wildcard in a later recall path.
 */
object MemoryBundleImportScope {
    fun privateSessionId(sessionId: String?, members: String?): String? {
        val id = sessionId?.trim().orEmpty()
        val memberList = members?.trim().orEmpty()
        if (id.isBlank() || memberList.isNotBlank()) return null
        if (id.startsWith("group") || id.startsWith("tmpgroup")) return null
        return id
    }

    fun requireTarget(ownerId: String, selectedId: String, session: ChatSession?): String {
        require(ownerId.isNotBlank() && selectedId.isNotBlank() && session != null &&
            session.operatorId == ownerId && session.id == selectedId &&
            privateSessionId(session.id, session.members) == selectedId) {
            "所选私聊不存在或不属于该角色，请重新选择"
        }
        return selectedId
    }

    /** Inspect all matching keys before writing the first row, including expired and archived items. */
    internal fun existingItems(
        ownerId: String,
        sessionId: String,
        bundleId: String,
        rows: List<MemoryItem>,
    ): Map<String, MemoryItem> {
        require(ownerId.isNotBlank() && sessionId.isNotBlank() && bundleId.isNotBlank())
        val prefix = "bundle:$bundleId:"
        val result = mutableMapOf<String, MemoryItem>()
        for (row in rows) {
            if (row.ownerType != "operator" || row.ownerId != ownerId ||
                row.sourceKind != MemorySourceKind.MANUAL_MEMORY || !row.sourceRefId.startsWith(prefix)) continue
            require(row.sessionId.isNotBlank()) { "该记忆包的旧记录尚未绑定私聊，不能自动迁移" }
            require(row.sessionId == sessionId) { "该记忆包已经绑定另一段私聊，请选择原私聊" }
            require(row.sourceActor == "memory_bundle" && row.privacy == "private") {
                "记忆包已有记录的来源或权限不符，已停止导入"
            }
            val key = row.sourceRefId.removePrefix(prefix)
            require(result.put(key, row) == null) { "同一记忆包条目存在多个记录，无法确认印象证据" }
        }
        return result
    }

    /** Only rows verified or created by this import may back its impressions. */
    internal fun requireAcceptedEvidence(sourceIds: List<String>, accepted: Map<String, Long>) {
        require(sourceIds.all { (accepted[it] ?: 0L) > 0L }) { "印象引用的记忆未在本次目标私聊中成功导入" }
    }
}
