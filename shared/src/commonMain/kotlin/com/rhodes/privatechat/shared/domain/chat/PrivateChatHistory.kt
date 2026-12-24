package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock

/** Clears one private timeline, without changing the character, relationship settings or knowledge. */
class PrivateChatHistory(private val repo: ChatRepository, private val settings: SettingsRepository) {
    suspend fun clear(sessionId: String) {
        val session = requireNotNull(repo.getSession(sessionId)) { "会话不存在" }
        require(session.operatorId.isNotBlank() && session.members.isBlank() &&
            !sessionId.startsWith("group") && !sessionId.startsWith("tmpgroup")) { "仅支持清空角色私聊" }
        ConversationTimeline.edit(sessionId) {
            // A failed database transaction may cancel old maintenance, but leaves the chat intact.
            settings.advanceMemoryTimelineEpoch(sessionId)
            withContext(NonCancellable) {
                repo.clearPrivateChatHistory(sessionId)
                settings.putSessionRestartAt(sessionId, Clock.System.now().toEpochMilliseconds())
                settings.clearPrivateTurnState(sessionId)
                settings.clearPendingPrivateModeTransition(sessionId)
                settings.putSessionMessageCounter(sessionId, 0)
                for (key in listOf("archive_note_", "archive_private_recall_ready_",
                    "rolling_summary_status_", "summary_cursor_session_", "memory_extraction_cursor_session_")) settings.remove(key + sessionId)
            }
        }
    }
}
