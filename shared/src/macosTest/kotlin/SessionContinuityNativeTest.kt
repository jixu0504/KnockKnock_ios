package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.backup.chatimport.ChatRepositoryMarkdownImportAdapter
import com.rhodes.privatechat.shared.backup.chatimport.MarkdownChatImporter
import com.rhodes.privatechat.shared.backup.chatimport.MarkdownChatParser
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.model.PrivateTurnState
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.*
import kotlin.test.*

class SessionContinuityNativeTest {
    private class Env(driver: NativeSqliteDriver, scope: CoroutineScope) {
        val store = PromptTestSettings()
        val settings = SettingsRepository(store)
        val repo = ChatRepository(DatabaseWrapper().also { it.injectForTest(RhodesDatabase(driver)) }, settings)
        val bridge = RoleBridge(repo, settings, scope, scope)
        val role = "scene_qa"
        suspend fun open(mode: String, source: String = "") = bridge.openPrivateChat(role, mode, source)
    }

    private fun environment(body: suspend Env.() -> Unit) = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "scene-qa", onConfiguration = { it.copy(inMemory = true) })
        try {
            val env = Env(driver, this)
            env.repo.insertOperator(Operator(env.role, "测试角色"))
            env.body()
        } finally {
            driver.close()
        }
    }

    @Test fun rapidCreationPreservesStableFirstChatAndAllOtherScenes() = environment {
        val ids = coroutineScope { List(3) { async { open("new_scene") } }.awaitAll() }
        assertEquals(3, ids.toSet().size)
        assertTrue("session_$role" in ids)
        assertEquals(ids.toSet(), bridge.privateChatSources(role).map { it.id }.toSet())
        for (id in ids) {
            assertEquals("new_scene", settings.sessionContinuityMode(id))
            assertEquals("", settings.sessionContinuitySource(id))
        }
    }

    @Test fun resumeImportedChatOrInheritedScenePreservesTheirIndependentState() = environment {
        val first = open("new_scene")
        val second = open("new_scene")
        val importer = MarkdownChatImporter(ChatRepositoryMarkdownImportAdapter(repo))
        val document = MarkdownChatParser().parse("用户：测试问题\n测试角色：导入回复", userName = "用户")
        val result = importer.import(document, targetOperatorId = role, targetSessionId = second)
        assertEquals(2, result.insertedMessages)
        repo.updateSessionMode(second, "director")
        settings.putPrivateTurnState(second, PrivateTurnState(currentTopic = "导入对话"))
        settings.hiddenIds = setOf(second)
        val before = assertNotNull(repo.getSession(second))
        val inherited = open("inherit_long_term", second)
        assertNotEquals(second, inherited)
        assertEquals(0L, repo.countMessages(first))
        assertEquals(0L, repo.countMessages(inherited))
        assertNull(settings.getPrivateTurnState(inherited))
        assertEquals(setOf(first, second, inherited), bridge.privateChatSources(role).map { it.id }.toSet())
        assertEquals(second, open("continue_original", second))
        assertEquals(before, repo.getSession(second))
        assertEquals("导入回复", repo.getMessagesSync(second).last().content)
        assertEquals("导入对话", settings.getPrivateTurnState(second)?.currentTopic)
        assertEquals(inherited, open("continue_original", inherited))
        val reread = SettingsRepository(store)
        assertEquals("inherit_long_term", reread.sessionContinuityMode(inherited))
        assertEquals(second, reread.sessionContinuitySource(inherited))
        repo.clearPrivateChatHistory(inherited)
        assertEquals("", reread.sessionContinuityMode(inherited))
        assertEquals("", reread.sessionContinuitySource(inherited))
        val deleted = open("inherit_long_term", second)
        repo.deleteSession(deleted)
        assertEquals("", reread.sessionContinuityMode(deleted))
        assertEquals("", reread.sessionContinuitySource(deleted))
        assertEquals(2L, repo.countMessages(second))
        assertFailsWith<IllegalArgumentException> { open("continue_original", deleted) }
    }

    @Test fun invalidSourcesCannotCreateChatsOrModifyExistingOnes() = environment {
        val valid = open("new_scene")
        val template = ChatSession("group_stale", role, "测试角色")
        val invalid = listOf(template, template.copy(id = "tmpgroup_backup"),
            template.copy(id = "multi", members = "a,b"), template.copy(id = "other", operatorId = "other"))
        invalid.forEach { repo.insertSession(it) }
        assertEquals(listOf(valid), bridge.privateChatSources(role).map { it.id })
        val before = repo.getAllSessionsSync().toSet()
        for (source in invalid.map { it.id } + listOf("", "missing")) {
            for (mode in listOf("inherit_long_term", "continue_original")) {
                assertFailsWith<IllegalArgumentException> { open(mode, source) }
            }
        }
        assertFailsWith<IllegalArgumentException> { open("new_scene", valid) }
        assertEquals(before, repo.getAllSessionsSync().toSet())
    }

    @Test fun freshSceneDoesNotReuseAnOrphanedSceneSnapshotOrForeignId() = environment {
        val stable = "session_$role"
        settings.putPrivateTurnState(stable, PrivateTurnState(currentTopic = "旧剧情"))
        val clean = open("new_scene")
        assertNotEquals(stable, clean)
        assertNull(settings.getPrivateTurnState(clean))
        repo.deleteSession(clean)
        val foreign = ChatSession(stable, "other", "其他角色")
        repo.insertSession(foreign)
        assertNotEquals(stable, open("new_scene"))
        assertEquals(foreign, repo.getSession(stable))
    }
}
