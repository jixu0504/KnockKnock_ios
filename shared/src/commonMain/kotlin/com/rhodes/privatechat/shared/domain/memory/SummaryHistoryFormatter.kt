package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.ChatMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Converts stored chat rows to factual summary input without exposing reply-state JSON or narration style. */
internal object SummaryHistoryFormatter {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun format(message: ChatMessage, userName: String): String? {
        if (message.type in setOf("system", "send_failed", "gift_reply_failed")) return null
        val speaker = if (message.isMe) userName.trim().ifBlank { "用户" }
        else message.senderName.trim().ifBlank { "角色" }
        val extractedDialogue = if (!message.isMe && message.type == "ai_json") extractSpokenText(message.content) else null
        val body = when {
            message.isMe -> when (message.type) {
                "text" -> message.content
                "image" -> "发送了一张图片"
                "emoji" -> "发送了一个表情"
                "gift_hidden" -> "送来一份礼物"
                else -> return null
            }
            message.type == "ai_json" -> extractedDialogue?.text
            message.type == "text" -> message.content
            else -> null
        }?.let(::normalizeText)?.takeIf { it.isNotBlank() } ?: return null

        val limit = if (message.isMe) 380 else 220
        val prefix = if (extractedDialogue?.speakerAware == true) "" else "$speaker："
        return "$prefix${body.take(limit)}"
    }

    private data class ExtractedDialogue(val text: String, val speakerAware: Boolean)

    private fun extractSpokenText(raw: String): ExtractedDialogue? = runCatching {
        val root = json.parseToJsonElement(raw)
        val entries: JsonArray? = when (root) {
            is JsonArray -> root
            is JsonObject -> root["segments"] as? JsonArray ?: root["messages"] as? JsonArray
            else -> null
        }
        val speakerAware = root is JsonArray || (root as? JsonObject)?.get("messages") is JsonArray
        if (entries != null) {
            val spoken = entries.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                if (item["recalled"]?.jsonPrimitive?.contentOrNull.equals("true", ignoreCase = true)) return@mapNotNull null
                val speaker = item["speaker"]?.jsonPrimitive?.contentOrNull
                    ?: item["sender"]?.jsonPrimitive?.contentOrNull
                val type = item["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (type.equals("narration", true) || speaker == "旁白") return@mapNotNull null
                val content = item["content"]?.jsonPrimitive?.contentOrNull
                    ?: item["message"]?.jsonPrimitive?.contentOrNull
                    ?: item["text"]?.jsonPrimitive?.contentOrNull
                content?.let { if (speakerAware && !speaker.isNullOrBlank()) "$speaker：$it" else it }
            }.mapNotNull { normalizeText(it).takeIf(String::isNotBlank) }
            spoken.takeIf { it.isNotEmpty() }?.joinToString(" ")?.let { ExtractedDialogue(it, speakerAware) }
        } else {
            val obj = root as? JsonObject ?: return@runCatching null
            obj["dialogue"]?.jsonPrimitive?.contentOrNull?.let(::normalizeText)
                ?.takeIf(String::isNotBlank)
                ?.let { ExtractedDialogue(it, false) }
        }
    }.getOrNull()

    private fun normalizeText(value: String): String = value
        .replace(Regex("^\\s*【(?:台词|台詞)(?:[：:])?】\\s*"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
}
