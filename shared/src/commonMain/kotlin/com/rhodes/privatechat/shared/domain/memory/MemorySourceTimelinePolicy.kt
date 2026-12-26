package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.MemorySourceKind

/** Validates queued chat extraction against the exact timeline epoch captured at enqueue time. */
internal object MemorySourceTimelinePolicy {
    fun isCurrent(
        sourceKind: MemorySourceKind,
        sourceRefId: String,
        sourceCreatedAt: Long,
        currentEpoch: Long,
    ): Boolean {
        if (sourceKind != MemorySourceKind.PRIVATE_CHAT && sourceKind != MemorySourceKind.GROUP_CHAT) return true
        val encodedEpoch = sourceRefId.substringAfter(":epoch", "").substringBefore(':').toLongOrNull()
        // New chat windows always carry an epoch. Keep timestamp fallback for legacy queue rows.
        return encodedEpoch?.let { it == currentEpoch } ?: (currentEpoch <= sourceCreatedAt)
    }
}
