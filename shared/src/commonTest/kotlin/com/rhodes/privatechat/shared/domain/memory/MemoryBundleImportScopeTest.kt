package com.rhodes.privatechat.shared.domain.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemorySourceKind

class MemoryBundleImportScopeTest {
    @Test
    fun acceptsOnlyExistingPrivateSession() {
        assertEquals("session_jiayin", MemoryBundleImportScope.privateSessionId(" session_jiayin ", ""))
        assertNull(MemoryBundleImportScope.privateSessionId("", ""))
        assertNull(MemoryBundleImportScope.privateSessionId(null, null))
    }

    @Test
    fun rejectsGroupAndTemporaryGroupSessions() {
        assertNull(MemoryBundleImportScope.privateSessionId("group_main", "member-a"))
        assertNull(MemoryBundleImportScope.privateSessionId("group_main", ""))
        assertNull(MemoryBundleImportScope.privateSessionId("tmpgroup_1", ""))
        assertNull(MemoryBundleImportScope.privateSessionId("session_jiayin", "member-a"))
    }

    @Test
    fun selectedSessionMustBelongToTheRequestedOperator() {
        val session = ChatSession(
            id = "scene-2", operatorId = "jiayin", operatorName = "嘉音",
            lastMessage = "", lastTime = 0, mode = "director",
            isPinned = false, unreadCount = 0, members = "", rules = "",
            avatarUri = "", mutedMembers = "",
        )
        assertEquals("scene-2", MemoryBundleImportScope.requireTarget("jiayin", "scene-2", session))
        assertFailsWith<IllegalArgumentException> {
            MemoryBundleImportScope.requireTarget("other", "scene-2", session)
        }
    }

    @Test
    fun bundleRowsCannotMoveToAnotherPrivateSession() {
        val row = MemoryItem(
            ownerType = "operator", ownerId = "jiayin",
            memoryLevel = MemoryLevel.L3, memoryType = "event",
            sourceKind = MemorySourceKind.MANUAL_MEMORY,
            sourceRefId = "bundle:b1:m1", sessionId = "scene-1",
            content = "旧剧情", privacy = "private",
            sourceActor = "memory_bundle", sourceTarget = "jiayin",
            createdAt = 1, updatedAt = 1, expiresAt = Long.MAX_VALUE,
        )
        assertFailsWith<IllegalArgumentException> {
            MemoryBundleImportScope.existingItems("jiayin", "scene-2", "b1", listOf(row))
        }
    }

    @Test
    fun onlyAcceptedEvidenceCanBackAnImportedImpression() {
        assertEquals(
            Unit,
            MemoryBundleImportScope.requireAcceptedEvidence(listOf("m1"), mapOf("m1" to 7L)),
        )
        assertFailsWith<IllegalArgumentException> {
            MemoryBundleImportScope.requireAcceptedEvidence(listOf("m1", "m2"), mapOf("m1" to 7L))
        }
    }
}
