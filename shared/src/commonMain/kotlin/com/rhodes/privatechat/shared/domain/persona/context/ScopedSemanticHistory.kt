package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.chat.ModelOutputCodec
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession

/** Allow only visible dialogue before this message, in the same private timeline and mode. */
internal object ScopedSemanticHistory {
    fun build(
        event: PersonaTurnEvent,
        session: ChatSession,
        source: ChatMessage,
        messages: List<ChatMessage>,
        restartAt: Long,
        codec: ModelOutputCodec,
    ): List<SemanticContextLine> {
        if (event.phase != DecisionPhase.PRE || event.surface != "private" || event.isAuto ||
            event.cause != "private_send" || session.members.isNotBlank() ||
            session.id != event.sessionId || session.operatorId != event.characterId ||
            source.sessionId != session.id || source.id.toString() != event.persistedMessageId ||
            source.mode != event.mode || source.mode !in setOf("online", "offline", "director") ||
            !source.isMe || source.type != "text" || source.timestamp < restartAt) return emptyList()
        return messages.asSequence().filter {
            it.sessionId == session.id && it.mode == source.mode && it.id < source.id &&
                it.timestamp >= restartAt && it.timestamp <= source.timestamp &&
                (it.isMe || it.senderId.isBlank() || it.senderId == event.characterId) &&
                (it.type == "text" || (!it.isMe && it.type == "ai_json"))
        }.sortedWith(compareBy({ it.timestamp }, { it.id })).mapNotNull { message ->
            val text = if (message.type == "ai_json") {
                codec.normalize(message.content).segments.orEmpty()
                    .filter { it.type.equals("dialogue", true) }.joinToString("\n") { it.content }
            } else message.content
            text.trim().takeIf { it.isNotEmpty() }?.let {
                SemanticContextLine(if (message.isMe) "user" else "assistant", it.take(200))
            }
        }.toList().takeLast(4)
    }
}
