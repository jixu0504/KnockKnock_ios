package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemorySourceKind

object MemoryVectorFormatter {
    fun content(item: MemoryItem): String {
        if (item.sourceKind == MemorySourceKind.MANUAL_MEMORY) return "[手动记忆] ${item.content}"
        val time = item.eventTime?.takeIf { it.isNotBlank() }
            ?: item.scheduledTime?.takeIf { it.isNotBlank() }?.let { "约定 $it" }
            ?: item.createdAt.takeIf { it > 0 }?.let { timestamp -> beijingDate(timestamp) }.orEmpty()
        val source = when (item.sourceKind) {
            MemorySourceKind.PRIVATE_CHAT -> "私聊"
            MemorySourceKind.GROUP_CHAT -> "群聊"
            MemorySourceKind.MOMENT -> "动态"
            MemorySourceKind.MOMENT_COMMENT -> "评论"
            MemorySourceKind.DIARY -> "日记"
            MemorySourceKind.SELF_ACTIVITY -> "角色独处经历"
            MemorySourceKind.MANUAL_MEMORY -> "手动记忆"
        }
        return "[$time·$source] ${item.content}"
    }

    /** 从向量 id 还原记忆行 id（`memory_v2_..._l1_7` / `manual_memory_operator_..._7`）。 */
    fun originMemoryId(vectorId: String): Long = vectorId.substringAfterLast('_').toLongOrNull() ?: 0L

    fun vectorId(item: MemoryItem): String = if (item.sourceKind == MemorySourceKind.MANUAL_MEMORY) {
        "manual_memory_operator_${item.ownerId}_${item.id}"
    } else {
        "memory_v2_${item.ownerType}_${item.ownerId}_${item.memoryLevel.name.lowercase()}_${item.id}"
    }

    fun sourceType(item: MemoryItem): String = if (item.sourceKind == MemorySourceKind.MANUAL_MEMORY) {
        "manual_memory"
    } else {
        "memory_v2_${item.memoryLevel.name.lowercase()}"
    }

    fun tags(item: MemoryItem): String = listOf(item.memoryLevel.name, item.memoryType, item.sourceKind.name).joinToString(",")
}
