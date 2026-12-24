package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.platformSynchronized
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes timeline changes with derived-data commits. Never hold this lock during model calls. */
internal object ConversationTimeline {
    private val lock = Any()
    private val sessions = mutableMapOf<String, Mutex>()

    suspend fun <T> edit(sessionId: String, block: suspend () -> T): T =
        platformSynchronized(lock) { sessions.getOrPut(sessionId) { Mutex() } }.withLock { block() }

    suspend fun <T> ifCurrent(settings: SettingsRepository, sessionId: String, epoch: Long, block: suspend () -> T): T? =
        edit(sessionId) {
            if (settings.getMemoryTimelineEpoch(sessionId) == epoch) block() else null
        }
}
