package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemorySourceKind
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecallScopeTest {
    private val scope = RecallScope("operator-a", "session-a")
    private val granted = RecallScope("operator-a", "session-a", stablePreferenceGrantVersion = 1L)

    private fun item(
        session: String,
        type: String = "event",
        privacy: String = "shared",
        content: String = "普通内容",
        owner: String = "operator-a",
    ) = MemoryItem(
        ownerType = "operator", ownerId = owner, memoryLevel = MemoryLevel.L1,
        memoryType = type, sourceKind = MemorySourceKind.PRIVATE_CHAT,
        sourceRefId = "test:$session:$type", sessionId = session, content = content,
        privacy = privacy, expiresAt = Long.MAX_VALUE,
    )

    @Test fun currentSessionRemainsVisibleWithoutGrant() {
        assertTrue(scope.allows(item("session-a")))
        assertFalse(scope.allows(item("session-b")))
    }

    @Test fun grantCarriesOnlyOrdinaryStablePreferences() {
        assertTrue(granted.allows(item("session-b", type = "preference_expression", content = "喜欢柠檬茶"), stablePreferenceConfirmed = true))
        assertFalse(granted.allows(item("session-b", type = "preference_expression", content = "喜欢柠檬茶")))
        assertFalse(granted.allows(item("session-b", type = "event", content = "我们去了六分街")))
        assertFalse(granted.allows(item("session-b", type = "preference_expression", privacy = "private", content = "秘密偏好")))
        assertFalse(granted.allows(item("session-b", type = "preference_expression", content = "这是秘密偏好")))
    }

    @Test fun grantDoesNotCrossOperatorOrSourceBoundary() {
        assertFalse(granted.allows(item("session-b", type = "preference_expression", owner = "operator-b")))
        assertFalse(granted.allows(item("session-b", type = "preference_expression").copy(sourceKind = MemorySourceKind.GROUP_CHAT)))
    }

    @Test fun revokedOrReplacedGrantCannotAuthorizeAnOldRequest() {
        val preference = item("session-b", type = "stable_preference")
        assertFalse(granted.allows(preference, stablePreferenceConfirmed = true, currentGrantVersion = 0L))
        assertFalse(granted.allows(preference, stablePreferenceConfirmed = true, currentGrantVersion = 2L))
    }

    @Test fun trustedUpperBoundRejectsFutureOrUnprovenEvidence() {
        val bounded = scope.copy(trustedHistoryUpperMessageId = 100L)
        assertTrue(bounded.allows(item("session-a"), latestEvidenceMessageId = 100L))
        assertFalse(bounded.allows(item("session-a"), latestEvidenceMessageId = 101L))
        assertFalse(bounded.allows(item("session-a")))
    }

    @Test fun sensitiveMemoryCannotBeUsedImplicitlyEvenInOriginalSession() {
        assertFalse(scope.allows(item("session-a", content = "用户说这是秘密"), implicitUse = true))
        assertTrue(scope.allows(item("session-a", content = "用户喜欢柠檬茶"), implicitUse = true))
    }
}
