package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.model.MemoryLevel
import kotlinx.serialization.json.*

internal enum class CarryEvidence { COMPLETED, PREFERENCE }

internal data class CarryMetadata(
    val evidence: CarryEvidence,
    val subject: String,
    val predicate: String,
    val polarity: String,
    val qualifiers: String,
)

/** Explicit private evidence can cross stories. A high score, a grant, or participation alone
 * never establishes completion or permanence. L2/L3 carry markers are accepted only when their
 * promotion evidence chain is verified by MemoryV2Repository before injection. */
internal fun MemoryItem.crossSessionEvidence(): CarryEvidence? {
    if (sourceKind != MemorySourceKind.PRIVATE_CHAT || sessionId.isBlank() ||
        memoryLevel !in setOf(MemoryLevel.L1, MemoryLevel.L2, MemoryLevel.L3) ||
        !sourceRefId.startsWith("$sessionId:epoch") || !scheduledTime.isNullOrBlank() ||
        !action.isNullOrBlank() || unmetNeed || MemoryPrivacyPolicy.isSensitive(content)) return null
    val data = runCatching { Json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
    fun field(key: String) = (data[key] as? JsonPrimitive)?.contentOrNull
    if (field("content")?.trim() != content.trim() || field("type") != memoryType) return null
    when (memoryLevel) {
        MemoryLevel.L1 -> {
            val ids = data["sourceMessageIds"] as? JsonArray ?: return null
            if (ids.isEmpty() || ids.any { ((it as? JsonPrimitive)?.longOrNull ?: 0L) <= 0L }) return null
        }
        MemoryLevel.L2, MemoryLevel.L3 -> {
            if (field("promoted_to") != memoryLevel.name) return null
            val evidence = data["evidence_ids"] ?: return null
            val ids = when (evidence) {
                is JsonArray -> evidence.mapNotNull { (it as? JsonPrimitive)?.longOrNull }
                is JsonPrimitive -> evidence.content.split(',').mapNotNull(String::trim).mapNotNull(String::toLongOrNull)
                else -> emptyList()
            }
            if (ids.isEmpty() || ids.any { it <= 0L }) return null
        }
        else -> return null
    }
    return crossSessionCarryMetadata(memoryLevel, memoryType, content, data)?.evidence
}

/** Metadata preserved across a promotion only when every cited parent independently proves the
 * same carry category and semantic tuple. This keeps a broad L2/L3 summary from inheriting a
 * cross-session permission from just one convenient parent. */
internal fun promotionCarryMetadata(parents: List<MemoryItem>, targetLevel: MemoryLevel): CarryMetadata? {
    if (parents.isEmpty()) return null
    val expectedParentLevel = when (targetLevel) {
        MemoryLevel.L2 -> MemoryLevel.L1
        MemoryLevel.L3 -> MemoryLevel.L2
        else -> return null
    }
    val values = parents.map { parent ->
        if (parent.memoryLevel != expectedParentLevel) return null
        if (parent.crossSessionEvidence() == null) return null
        val data = runCatching { Json.parseToJsonElement(parent.rawJson) as? JsonObject }.getOrNull() ?: return null
        if ((data["content"] as? JsonPrimitive)?.contentOrNull?.trim() != parent.content.trim() ||
            (data["type"] as? JsonPrimitive)?.contentOrNull != parent.memoryType) return null
        crossSessionCarryMetadata(parent.memoryLevel, parent.memoryType, parent.content, data) ?: return null
    }
    val first = values.first()
    return first.takeIf { values.all { value -> value == first } }
}

/**
 * Read continuity fields according to the persisted level, rather than trusting a raw JSON
 * marker.  `promoted_to` is derived metadata and can be stale or malformed in imported/legacy
 * rows; it must never make an L1 item use the L2/L3 field names (or vice versa).
 */
private fun crossSessionCarryMetadata(
    memoryLevel: MemoryLevel,
    type: String,
    content: String,
    data: JsonObject,
): CarryMetadata? {
    fun field(key: String) = (data[key] as? JsonPrimitive)?.contentOrNull
    val derived = when (memoryLevel) {
        MemoryLevel.L1 -> false
        MemoryLevel.L2, MemoryLevel.L3 -> field("promoted_to") == memoryLevel.name
        else -> return null
    }
    val predicate = field(if (derived) "continuity_predicate" else "predicate") ?: return null
    val subject = field(if (derived) "continuity_subject" else "subject") ?: return null
    val polarity = field(if (derived) "continuity_polarity" else "polarity").orEmpty()
    val continuity = field("continuity")
    val qualifiers = if (derived) field("continuity_qualifiers").orEmpty() else data["qualifiers"]?.toString().orEmpty()
    return when {
        type == "event" && subject == "relationship" && continuity == "completed_together" &&
            predicate !in setOf("plan", "promise") && polarity != "negative" &&
            !pendingEvent.containsMatchIn(content) -> CarryMetadata(CarryEvidence.COMPLETED, subject, predicate, polarity, qualifiers)
        type == "preference_expression" && subject == "user" && continuity == "stable_preference" &&
            predicate in setOf("prefer", "dislike") && !temporaryPreference.containsMatchIn(content) &&
            !temporaryPreference.containsMatchIn(qualifiers) ->
            CarryMetadata(CarryEvidence.PREFERENCE, subject, predicate, polarity, qualifiers)
        else -> null
    }
}

private val pendingEvent = Regex("计划|打算|准备|邀约|约好|正在|还没|尚未|希望|将要|明天|取消|假如|如果")
private val temporaryPreference = Regex("今天|这次|这回|暂时|临时|最近|偶尔|以后再说|这几天|这阵子")

/**
 * The final authorization boundary for a private recall candidate.
 *
 * A normal private chat is session-scoped. A user may explicitly grant a
 * character the right to carry stable, non-sensitive preferences into later
 * sessions; that grant is represented by a monotonically increasing version
 * and is intentionally separate from the character/persona definition.
 */
data class RecallScope(
    val operatorId: String,
    val sessionId: String,
    val stablePreferenceGrantVersion: Long = 0L,
    /** Last message that the request is allowed to know, e.g. when regenerating an old turn. */
    val trustedHistoryUpperMessageId: Long? = null,
) {
    private val hasStableGrant: Boolean get() = stablePreferenceGrantVersion > 0L

    fun allows(
        item: MemoryItem,
        stablePreferenceConfirmed: Boolean = false,
        currentGrantVersion: Long = stablePreferenceGrantVersion,
        latestEvidenceMessageId: Long? = null,
        implicitUse: Boolean = false,
    ): Boolean {
        if (operatorId.isBlank() || sessionId.isBlank()) return false
        if (item.ownerType != "operator" || item.ownerId != operatorId) return false
        if (item.sourceKind != MemorySourceKind.PRIVATE_CHAT) return false
        if (trustedHistoryUpperMessageId != null &&
            (latestEvidenceMessageId == null || latestEvidenceMessageId > trustedHistoryUpperMessageId)) return false
        if (implicitUse && MemoryPrivacyPolicy.isSensitive(item.content)) return false
        if (item.sessionId == sessionId) return true
        if (!hasStableGrant || currentGrantVersion != stablePreferenceGrantVersion ||
            !stablePreferenceConfirmed || !isStablePreference(item) || item.sessionId.isBlank()) return false
        // A grant carries only ordinary preferences. Private-chat extraction marks
        // every item private by default, so the user's explicit same-character
        // grant is the authority to carry this narrow preference class forward.
        // Sensitive content is still rejected above, regardless of the grant.
        return !MemoryPrivacyPolicy.isSensitive(item.content)
    }

    private fun isStablePreference(item: MemoryItem): Boolean =
        item.memoryType.equals("preference_expression", ignoreCase = true) ||
            item.memoryType.equals("stable_preference", ignoreCase = true)
}
