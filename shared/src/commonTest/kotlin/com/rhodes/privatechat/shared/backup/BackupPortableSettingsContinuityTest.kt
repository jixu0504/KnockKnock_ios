package com.rhodes.privatechat.shared.backup

import com.rhodes.privatechat.shared.backup.wire.BackupFullSettingsRestorer
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupPortableSettingsContinuityTest {
    private class Repository : BackupRestoreRepository {
        private val operators = listOf(Operator("role-a", "角色 A"), Operator("role-b", "角色 B"))
        private val sessions = listOf(
            ChatSession("chat-a", "role-a", "角色 A"),
            ChatSession("chat-b", "role-a", "角色 A"),
            ChatSession("chat-other-role", "role-b", "角色 B"),
        )

        override suspend fun getAllOperatorsSync() = operators
        override suspend fun getAllSessionsSync() = sessions
        override suspend fun runRestoreTransaction(block: RhodesDatabase.() -> Unit) {
            error("not used by portable settings tests")
        }
    }

    @Test
    fun unsetMemorySwitchesPreserveDefaultsAndInheritanceAfterFullRestore() = runBlocking {
        val repository = Repository()
        val restorer = BackupFullSettingsRestorer()
        val snapshot = restorer.snapshot(repository, SettingsRepository(PromptTestSettings()))
        assertFalse("memory_v2_enabled" in snapshot)
        assertFalse("private_recall_manual_memory" in snapshot)
        val target = SettingsRepository(PromptTestSettings())
        target.memoryV2Enabled = false
        target.privateRecallManualMemory = false
        target.groupMemoryCopyToMembersEnabled = true
        restorer.clearForRestore(repository, target)
        restorer.apply(target, snapshot)

        assertTrue(target.memoryV2Enabled)
        assertTrue(target.privateRecallManualMemory)
        assertTrue(target.privateMemoryGenerationEnabled)
        assertTrue(target.privateMemoryPromotionEnabled)
        assertFalse(target.groupMemoryCopyToMembersEnabled)
        assertTrue(target.momentMemoryGenerationEnabled)
        assertTrue(target.momentCommentMemoryGenerationEnabled)
        target.momentMemoryV2Enabled = false
        assertFalse(target.momentMemoryGenerationEnabled)
        assertFalse(target.momentCommentMemoryGenerationEnabled)
    }

    @Test
    fun explicitMemorySwitchesRoundTripAndRollbackRestoresAbsence() = runBlocking {
        val repository = Repository()
        val restorer = BackupFullSettingsRestorer()
        val source = SettingsRepository(PromptTestSettings())
        source.memoryV2Enabled = false
        source.privateRecallManualMemory = false
        source.momentMemoryV2Enabled = false
        source.momentCommentMemoryGenerationEnabled = true
        val snapshot = restorer.snapshot(repository, source)
        assertEquals("b:false", snapshot["memory_v2_enabled"])
        assertEquals("b:false", snapshot["private_recall_manual_memory"])
        assertEquals("b:true", snapshot["moment_comment_memory_generation_enabled"])

        val target = SettingsRepository(PromptTestSettings())
        val previous = restorer.snapshot(repository, target)
        restorer.apply(target, snapshot)
        assertFalse(target.memoryV2Enabled)
        assertFalse(target.privateRecallManualMemory)
        assertFalse(target.momentMemoryGenerationEnabled)
        assertTrue(target.momentCommentMemoryGenerationEnabled)
        restorer.rollback(target, previous, snapshot)
        assertFalse(target.hasSettingKey("memory_v2_enabled"))
        assertTrue(target.memoryV2Enabled)
        assertTrue(target.privateRecallManualMemory)
        assertTrue(target.momentMemoryGenerationEnabled)
        target.momentMemoryV2Enabled = false
        assertFalse(target.momentCommentMemoryGenerationEnabled)
    }

    @Test
    fun backupRoundTripsGrantAndChatScopedContinuityWithoutLeakingIntoOtherChats() = runBlocking {
        val repository = Repository()
        val source = SettingsRepository(PromptTestSettings())
        val grant = source.grantStablePreferenceAuthorization("role-a")
        source.setSessionContinuity("chat-a", "inherit_long_term", "older-chat")
        source.setSessionContinuity("chat-b", "new_scene")
        val portable = BackupPortableSettings()
        val snapshot = portable.snapshot(repository, source)

        assertEquals("s:$grant", snapshot["memory_stable_preference_grant_role-a"])
        assertEquals("l:$grant", snapshot["memory_stable_preference_grant_generation_role-a"])
        assertEquals("s:inherit_long_term", snapshot["session_continuity_mode_chat-a"])
        assertEquals("s:older-chat", snapshot["session_continuity_source_chat-a"])

        val restored = SettingsRepository(PromptTestSettings())
        portable.apply(restored, snapshot)
        assertEquals(grant, restored.stablePreferenceAuthorizationVersion("role-a"))
        assertEquals("inherit_long_term", restored.sessionContinuityMode("chat-a"))
        assertEquals("older-chat", restored.sessionContinuitySource("chat-a"))

        val restorer = BackupFullSettingsRestorer(portable)
        val chatsOnly = restorer.select(snapshot, full = false, restoredSessionIds = setOf("chat-a"))
        assertTrue("session_continuity_mode_chat-a" in chatsOnly)
        assertFalse("session_continuity_mode_chat-b" in chatsOnly)
        assertFalse("memory_stable_preference_grant_role-a" in chatsOnly,
            "聊天单项恢复不得 silently import a new authorization grant")
        restorer.clearSessionContinuity(restored, setOf("chat-a"))
        assertEquals("", restored.sessionContinuityMode("chat-a"))
        assertEquals("", restored.sessionContinuitySource("chat-a"))
    }

    @Test
    fun fullRestorePreservesRevocationGenerationSoOldRequestsStayInvalid() = runBlocking {
        val repository = Repository()
        val source = SettingsRepository(PromptTestSettings())
        val original = source.grantStablePreferenceAuthorization("role-a")
        source.revokeStablePreferenceAuthorization("role-a")
        val snapshot = BackupPortableSettings().snapshot(repository, source)
        val restored = SettingsRepository(PromptTestSettings())
        BackupPortableSettings().apply(restored, snapshot)

        assertEquals(0L, restored.stablePreferenceAuthorizationVersion("role-a"))
        assertEquals(original, restored.getLong("memory_stable_preference_grant_generation_role-a", 0L))
        assertTrue(restored.grantStablePreferenceAuthorization("role-a") > original)
    }
}
