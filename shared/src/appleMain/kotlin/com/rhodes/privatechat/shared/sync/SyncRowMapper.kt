package com.rhodes.privatechat.shared.sync

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.sync.SyncWire.int
import com.rhodes.privatechat.shared.sync.SyncWire.text
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 业务行 ↔ JSON 行对象的互转（计划书 v1.1 §5.2 / §6.3）。
 *
 * 只处理四张表，字段清单与建表顺序一致；本地自增 `id` **不出现在行对象里**（§5.2），
 * 因为它在两台设备上必然不同——跨设备身份是 `uid`（影子表）而不是主键。
 *
 * 例外：`chat_sessions.id` 与 `operators.id` 是业务稳定的 TEXT，整行同步时保留（§3 F5）；
 * `relationships` 的身份是 `(operatorId, relatedOperatorId)` 唯一索引，id 同样不出行。
 */
internal class SyncRowMapper(private val db: RhodesDatabase) {

    private val rows get() = db.syncRowsQueries

    // ---------- 读：本地行 → 行对象 ----------

    fun encode(tbl: String, localKey: String): JsonObject? = when (tbl) {
        TBL_MESSAGES -> encodeMessage(localKey.toLongOrNull() ?: return null)
        TBL_SESSIONS -> encodeSession(localKey)
        TBL_OPERATORS -> encodeOperator(localKey)
        TBL_RELATIONSHIPS -> encodeRelationship(localKey.toLongOrNull() ?: return null)
        else -> null
    }

    fun rowExists(tbl: String, localKey: String): Boolean = encode(tbl, localKey) != null

    private fun encodeMessage(id: Long): JsonObject? =
        rows.syncMessage(id) { msgId, sessionId, senderId, senderName, content, type, mode, emotion, activity,
                               location, narration, segmentGroup, intimacyChange, timestamp, isMe -> 
            buildJsonObject {
                put("sessionId", sessionId)
                put("senderId", senderId)
                put("senderName", senderName)
                put("content", content)
                put("type", type)
                put("mode", mode)
                put("emotion", emotion)
                put("activity", activity)
                put("location", location)
                put("narration", narration)
                put("segmentGroup", segmentGroup)
                put("intimacyChange", intimacyChange)
                put("timestamp", timestamp)
                put("isMe", isMe)
            }
        }.executeAsOneOrNull()

    private fun encodeSession(id: String): JsonObject? =
        rows.syncSession(id) { sid, operatorId, operatorName, lastMessage, lastTime, mode, isPinned,
                               unreadCount, members, rules, avatarUri, mutedMembers ->
            buildJsonObject {
                put("id", sid)
                put("operatorId", operatorId)
                put("operatorName", operatorName)
                put("lastMessage", lastMessage)
                put("lastTime", lastTime)
                put("mode", mode)
                put("isPinned", isPinned)
                put("unreadCount", unreadCount)
                put("members", members)
                put("rules", rules)
                put("avatarUri", avatarUri)
                put("mutedMembers", mutedMembers)
            }
        }.executeAsOneOrNull()

    private fun encodeOperator(id: String): JsonObject? =
        rows.syncOperator(id) { oid, name, title, description, gender, avatarUri, location, activity, emotion,
                                intimacy, privatePrompt, groupPrompt, memoryInjection, userRelation, lmb, attack,
                                defense, meldPref, activityLevel, voiceName, voiceSpeed, voicePitch ->
            buildJsonObject {
                put("id", oid)
                put("name", name)
                put("title", title)
                put("description", description)
                put("gender", gender)
                put("avatarUri", avatarUri)
                put("location", location)
                put("activity", activity)
                put("emotion", emotion)
                put("intimacy", intimacy)
                put("privatePrompt", privatePrompt)
                put("groupPrompt", groupPrompt)
                put("memoryInjection", memoryInjection)
                put("userRelation", userRelation)
                put("lmb", lmb)
                put("attack", attack)
                put("defense", defense)
                put("meldPref", meldPref)
                put("activityLevel", activityLevel)
                put("voiceName", voiceName)
                put("voiceSpeed", voiceSpeed)
                put("voicePitch", voicePitch)
            }
        }.executeAsOneOrNull()

    private fun encodeRelationship(id: Long): JsonObject? =
        rows.syncRelationship(id) { relId, operatorId, relatedOperatorId, relatedOperatorName, type,
                                    intimacy, isPreset, note ->
            buildJsonObject {
                put("operatorId", operatorId)
                put("relatedOperatorId", relatedOperatorId)
                put("relatedOperatorName", relatedOperatorName)
                put("type", type)
                put("intimacy", intimacy)
                put("isPreset", isPreset)
                put("note", note)
            }
        }.executeAsOneOrNull()

    // ---------- 写：行对象 → 本地行 ----------

    /** 更新已存在的行。返回 false 表示本地行已不在（调用方按「插入」处理）。 */
    fun update(tbl: String, localKey: String, row: JsonObject): Boolean = when (tbl) {
        TBL_MESSAGES -> updateMessage(localKey.toLongOrNull() ?: return false, row)
        TBL_SESSIONS -> upsertSession(row).let { true }
        TBL_OPERATORS -> upsertOperator(row).let { true }
        TBL_RELATIONSHIPS -> updateRelationship(localKey.toLongOrNull() ?: return false, row)
        else -> false
    }

    /** 插入一条远端行，返回本地 key（`local_key` 文本）。 */
    fun insert(tbl: String, row: JsonObject, newMessageId: () -> Long): String? = when (tbl) {
        TBL_MESSAGES -> {
            val id = newMessageId()
            insertMessage(id, row)
            id.toString()
        }
        TBL_SESSIONS -> upsertSession(row)
        TBL_OPERATORS -> upsertOperator(row)
        TBL_RELATIONSHIPS -> upsertRelationship(row)
        else -> null
    }

    private fun updateMessage(id: Long, row: JsonObject): Boolean {
        if (rows.syncMessage(id) { _, _, _, _, _, _, _, _, _, _, _, _, _, _, _ -> id }.executeAsOneOrNull() == null) {
            return false
        }
        rows.syncUpdateMessage(
            sessionId = row.text("sessionId").orEmpty(),
            senderId = row.text("senderId").orEmpty(),
            senderName = row.text("senderName").orEmpty(),
            content = row.text("content").orEmpty(),
            type = row.text("type") ?: "text",
            mode = row.text("mode") ?: "online",
            emotion = row.text("emotion").orEmpty(),
            activity = row.text("activity").orEmpty(),
            location = row.text("location").orEmpty(),
            narration = row.text("narration").orEmpty(),
            segmentGroup = row.text("segmentGroup").orEmpty(),
            intimacyChange = row.int("intimacyChange"),
            timestamp = row.int("timestamp"),
            isMe = row.int("isMe"),
            id = id,
        )
        return true
    }

    private fun insertMessage(id: Long, row: JsonObject) {
        rows.syncInsertMessage(
            id = id,
            sessionId = row.text("sessionId").orEmpty(),
            senderId = row.text("senderId").orEmpty(),
            senderName = row.text("senderName").orEmpty(),
            content = row.text("content").orEmpty(),
            type = row.text("type") ?: "text",
            mode = row.text("mode") ?: "online",
            emotion = row.text("emotion").orEmpty(),
            activity = row.text("activity").orEmpty(),
            location = row.text("location").orEmpty(),
            narration = row.text("narration").orEmpty(),
            segmentGroup = row.text("segmentGroup").orEmpty(),
            intimacyChange = row.int("intimacyChange"),
            timestamp = row.int("timestamp"),
            isMe = row.int("isMe"),
        )
    }

    /**
     * 会话整行 LWW，但 `lastMessage` / `lastTime` 额外加「取更晚」守卫（§6.3）：
     * 旧设备把自己那份过期摘要写回来时，不能把更新的摘要覆盖掉。
     */
    private fun upsertSession(row: JsonObject): String {
        val id = row.text("id").orEmpty()
        val existing = rows.syncSession(id) { sid, _, _, lastMessage, lastTime, _, _, _, _, _, _, _ ->
            Pair(lastMessage, lastTime)
        }.executeAsOneOrNull()
        val incomingLastTime = row.int("lastTime")
        val keepExistingPreview = existing != null && existing.second > incomingLastTime
        rows.syncUpsertSession(
            id = id,
            operatorId = row.text("operatorId").orEmpty(),
            operatorName = row.text("operatorName").orEmpty(),
            lastMessage = if (keepExistingPreview) existing.first else row.text("lastMessage").orEmpty(),
            lastTime = if (keepExistingPreview) existing.second else incomingLastTime,
            mode = row.text("mode") ?: "online",
            isPinned = row.int("isPinned"),
            unreadCount = row.int("unreadCount"),
            members = row.text("members").orEmpty(),
            rules = row.text("rules").orEmpty(),
            avatarUri = row.text("avatarUri").orEmpty(),
            mutedMembers = row.text("mutedMembers").orEmpty(),
        )
        return id
    }

    private fun upsertOperator(row: JsonObject): String {
        val id = row.text("id").orEmpty()
        rows.syncUpsertOperator(
            id = id,
            name = row.text("name").orEmpty(),
            title = row.text("title").orEmpty(),
            description = row.text("description").orEmpty(),
            gender = row.text("gender").orEmpty(),
            avatarUri = row.text("avatarUri").orEmpty(),
            location = row.text("location") ?: "宿舍",
            activity = row.text("activity") ?: "休息",
            emotion = row.text("emotion") ?: "平静",
            intimacy = row.int("intimacy"),
            privatePrompt = row.text("privatePrompt").orEmpty(),
            groupPrompt = row.text("groupPrompt").orEmpty(),
            memoryInjection = row.text("memoryInjection").orEmpty(),
            userRelation = row.text("userRelation").orEmpty(),
            lmb = row.int("lmb", 10000),
            attack = row.double("attack", 0.5),
            defense = row.double("defense", 0.5),
            meldPref = row.text("meldPref") ?: "medium",
            activityLevel = row.double("activityLevel", 0.5),
            voiceName = row.text("voiceName").orEmpty(),
            voiceSpeed = row.text("voiceSpeed").orEmpty(),
            voicePitch = row.text("voicePitch").orEmpty(),
        )
        return id
    }

    private fun updateRelationship(id: Long, row: JsonObject): Boolean {
        if (rows.syncRelationship(id) { rid, _, _, _, _, _, _, _ -> rid }.executeAsOneOrNull() == null) return false
        rows.syncUpdateRelationship(
            operatorId = row.text("operatorId").orEmpty(),
            relatedOperatorId = row.text("relatedOperatorId").orEmpty(),
            relatedOperatorName = row.text("relatedOperatorName").orEmpty(),
            type = row.text("type") ?: "friend",
            intimacy = row.int("intimacy"),
            isPreset = row.int("isPreset"),
            note = row.text("note").orEmpty(),
            id = id,
        )
        return true
    }

    private fun upsertRelationship(row: JsonObject): String? {
        val operatorId = row.text("operatorId").orEmpty()
        val relatedOperatorId = row.text("relatedOperatorId").orEmpty()
        if (operatorId.isEmpty() || relatedOperatorId.isEmpty()) return null
        val existingId = localIdAfterNatural(operatorId, relatedOperatorId)
        if (existingId != null) {
            // 自然键已存在：就地更新，保住本地 id（sync_map 的 local_key 因此不变）。
            rows.syncUpdateRelationship(
                operatorId = operatorId,
                relatedOperatorId = relatedOperatorId,
                relatedOperatorName = row.text("relatedOperatorName").orEmpty(),
                type = row.text("type") ?: "friend",
                intimacy = row.int("intimacy"),
                isPreset = row.int("isPreset"),
                note = row.text("note").orEmpty(),
                id = existingId,
            )
            return existingId.toString()
        }
        rows.syncInsertRelationship(
            operatorId = operatorId,
            relatedOperatorId = relatedOperatorId,
            relatedOperatorName = row.text("relatedOperatorName").orEmpty(),
            type = row.text("type") ?: "friend",
            intimacy = row.int("intimacy"),
            isPreset = row.int("isPreset"),
            note = row.text("note").orEmpty(),
        )
        return localIdAfterNatural(operatorId, relatedOperatorId)?.toString()
    }

    private fun localIdAfterNatural(operatorId: String, relatedOperatorId: String): Long? =
        rows.syncRelationshipNatural(operatorId, relatedOperatorId) { id, _, _, _, _, _, _, _ -> id }
            .executeAsOneOrNull()

    fun delete(tbl: String, localKey: String) {
        when (tbl) {
            TBL_MESSAGES -> localKey.toLongOrNull()?.let { rows.syncDeleteMessage(it) }
            TBL_SESSIONS -> rows.syncDeleteSession(localKey)
            TBL_OPERATORS -> rows.syncDeleteOperator(localKey)
            TBL_RELATIONSHIPS -> localKey.toLongOrNull()?.let { rows.syncDeleteRelationship(it) }
        }
    }

    // ---------- 会话摘要重算（合并消息后父会话的 lastMessage/lastTime） ----------

    fun latestMessage(sessionId: String): LatestMessage? =
        rows.sessionLatestMessage(sessionId) { id, _, _, senderName, content, type, _, _, _, _, _, _, _, timestamp, _ ->
            LatestMessage(id = id, senderName = senderName, content = content, type = type, timestamp = timestamp)
        }.executeAsOneOrNull()

    fun messageSessionId(id: Long): String? = rows.sessionIdForMessage(id).executeAsOneOrNull()

    fun updateSessionSummary(sessionId: String, lastMessage: String, lastTime: Long) {
        rows.syncUpdateSessionSummary(lastMessage = lastMessage, lastTime = lastTime, id = sessionId)
    }

    companion object {
        const val TBL_MESSAGES = "chat_messages"
        const val TBL_SESSIONS = "chat_sessions"
        const val TBL_OPERATORS = "operators"
        const val TBL_RELATIONSHIPS = "relationships"
    }
}

private fun JsonObject.double(key: String, default: Double): Double =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: default

/** 会话最新一条消息的精简视图（只用于重算会话摘要）。 */
internal data class LatestMessage(
    val id: Long,
    val senderName: String,
    val content: String,
    val type: String,
    val timestamp: Long,
)