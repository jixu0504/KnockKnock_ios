package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.MemorySourceKind
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemorySourceTimelinePolicyTest {
    @Test
    fun encodedEpochWinsOverMessageTimestampForChatWindows() {
        // A future client timestamp must not make a window from a cleared timeline current.
        assertFalse(
            MemorySourceTimelinePolicy.isCurrent(
                MemorySourceKind.GROUP_CHAT,
                "group_a:epoch4:10-20",
                sourceCreatedAt = 9_000_000L,
                currentEpoch = 5L,
            ),
        )
        assertTrue(
            MemorySourceTimelinePolicy.isCurrent(
                MemorySourceKind.GROUP_CHAT,
                "group_a:epoch5:10-20",
                sourceCreatedAt = 1L,
                currentEpoch = 5L,
            ),
        )
        assertFalse(
            MemorySourceTimelinePolicy.isCurrent(
                MemorySourceKind.PRIVATE_CHAT,
                "session_a:epoch4:10-20",
                sourceCreatedAt = 9_000_000L,
                currentEpoch = 5L,
            ),
        )
    }

    @Test
    fun legacyChatWindowsKeepTimestampFallbackAndNonChatSourcesAreUnaffected() {
        assertFalse(
            MemorySourceTimelinePolicy.isCurrent(
                MemorySourceKind.GROUP_CHAT,
                "legacy-group-window",
                sourceCreatedAt = 100L,
                currentEpoch = 101L,
            ),
        )
        assertTrue(
            MemorySourceTimelinePolicy.isCurrent(
                MemorySourceKind.GROUP_CHAT,
                "legacy-group-window",
                sourceCreatedAt = 101L,
                currentEpoch = 101L,
            ),
        )
        assertTrue(
            MemorySourceTimelinePolicy.isCurrent(
                MemorySourceKind.DIARY,
                "diary_1",
                sourceCreatedAt = 1L,
                currentEpoch = 100L,
            ),
        )
    }
}
