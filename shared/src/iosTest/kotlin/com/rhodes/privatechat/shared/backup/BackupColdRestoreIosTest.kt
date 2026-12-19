package com.rhodes.privatechat.shared.backup

import app.cash.sqldelight.db.SqlDriver
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseLocations
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.chat.PromptBuildRequest
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.definition.ResolvedPersonaSource
import com.rhodes.privatechat.shared.iosbridge.BackupBridge
import com.rhodes.privatechat.shared.iosbridge.BackupColdRestoreResult
import com.rhodes.privatechat.shared.iosbridge.IosFileSupport
import com.rhodes.privatechat.shared.iosbridge.KnowledgeBaseBridge
import com.rhodes.privatechat.shared.iosbridge.KnowledgeBaseStatusDto
import com.rhodes.privatechat.shared.iosbridge.PrivatePromptWiring
import com.rhodes.privatechat.shared.iosbridge.PersonaRecallDeviceFixture
import com.rhodes.privatechat.shared.model.KnowledgeBase
import com.rhodes.privatechat.shared.model.KnowledgeBaseChunk
import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.model.OperatorKnowledgeBaseAssignment
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import kotlin.coroutines.resume
import kotlin.test.*

class BackupColdRestoreIosTest {
    @Test
    fun oldFullBackupSurvivesStagingReplacementAndMigration() = runBlocking {
        val directory = NSTemporaryDirectory() + "restore-qa-" + NSUUID().UUIDString
        val source = "$directory/source.db"
        val target = "$directory/target.db"
        val backup = DatabaseLocations.createDriverAt(source)
        val database = RhodesDatabase(backup)
        val wrapper = DatabaseWrapper().also { it.injectForTest(database) }
        val repo = ChatRepository(wrapper)
        repo.insertOperator(Operator(id = "restore-role", name = "合成档案员", privatePrompt = "合成旧版设定"))
        val session = repo.getOrCreateSession("restore-role", "合成档案员")
        repo.memoryV2.insertMemoryItem(MemoryItem(
            ownerType = "operator", ownerId = "restore-role", sessionId = session.id,
            memoryLevel = MemoryLevel.L1, memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT,
            sourceRefId = session.id, content = "紫晶航路档案 合成记忆标记", importance = 80, privacy = "private",
            createdAt = 100, updatedAt = 100,
        ))
        backup.sql("INSERT INTO impressions(ownerType,ownerId,characterId,factKey,subject,predicate,value) VALUES ('operator','restore-role','restore-role','qa','合成访客','习惯','合成印象')")
        repo.knowledgeBases.save(
            KnowledgeBase("restore-book", "合成知识库", "合成知识", indexStatus = "ready",
                indexedEmbeddingSignature = "synthetic-old-signature", createdAt = 100, updatedAt = 100),
            listOf(KnowledgeBaseChunk("restore-chunk", "restore-book", 0, content = "紫晶航路档案 合成知识标记",
                indexedAt = 100, createdAt = 100, updatedAt = 100)),
        )
        repo.knowledgeBases.replaceAssignments("restore-role", listOf(
            OperatorKnowledgeBaseAssignment("restore-role", "restore-book"),
        ))
        // Model the source schema preceding Persona tables.
        for (table in listOf("character_definitions", "character_state", "character_state_events", "character_session_state", "behavior_decisions")) {
            backup.sql("DROP TABLE IF EXISTS $table")
        }
        backup.sql("PRAGMA user_version=35")
        backup.close()
        val originalBytes = assertNotNull(IosFileSupport.readBytes(source))

        val old = DatabaseLocations.createDriverAt(target)
        old.sql("INSERT INTO impressions(ownerType,ownerId,factKey) VALUES ('operator','old-target','old')")
        old.close()

        val staged = coroutineScope {
            val bridge = BackupBridge(target, this, this)
            withTimeout(5_000) {
                suspendCancellableCoroutine { continuation ->
                    bridge.restoreFromFile(source) { progress ->
                        if (progress.stage in setOf("staged", "failed")) continuation.resume(progress.stage)
                    }
                }
            }
        }
        assertEquals("staged", staged)
        assertEquals(BackupColdRestoreResult.APPLIED, BackupBridge.restoreAtColdLaunch(target))
        assertFalse(IosFileSupport.exists(BackupBridge.pendingPath(target)))
        assertContentEquals(originalBytes, IosFileSupport.readBytes(source))

        val restoredDriver = DatabaseLocations.createDriverAt(target)
        try {
            val restoredDb = RhodesDatabase(restoredDriver)
            val restoredWrapper = DatabaseWrapper().also { it.injectForTest(restoredDb) }
            val settings = SettingsRepository(NSUserDefaultsSettings(
                NSUserDefaults(suiteName = "backup-recall-test-" + NSUUID().UUIDString),
            ))
            val restored = ChatRepository(restoredWrapper, settings)
            assertEquals("紫晶航路档案 合成记忆标记", restored.memoryV2.getAllMemoryItems().single().content)
            assertEquals(1L, restoredDb.impressionsQueries.countAll("operator").executeAsOne())
            assertEquals("紫晶航路档案 合成知识标记", restored.knowledgeBases.getChunks("restore-book").single().content)
            assertEquals("restore-book", restored.knowledgeBases.getAssignments("restore-role").single().knowledgeBaseId)
            assertEquals("合成旧版设定",
                assertIs<ResolvedPersonaSource.LegacyFallback>(CharacterDefinitionResolver(restoredDb).resolve("restore-role")).privatePrompt)
            val wiring = PrivatePromptWiring(restored, restoredWrapper, settings)
            suspend fun status(): KnowledgeBaseStatusDto = coroutineScope {
                val bridge = KnowledgeBaseBridge(restored, restoredWrapper, settings, this, this)
                withTimeout(5_000) {
                    suspendCancellableCoroutine { continuation ->
                        bridge.status("restore-book") { result, _ -> continuation.resume(assertNotNull(result)) }
                    }
                }
            }
            suspend fun prompt(id: String): String {
                val restoredSession = assertNotNull(restored.getSession(id))
                return wiring.promptAssembler.build(
                    PromptBuildRequest(restoredSession, "紫晶航路档案", mode = "online"),
                ).joinToString("\n") { it.content }
            }

            assertEquals(
                "KNOWLEDGE books=1 chunks=1 ready=0 stale=1 pending=0 mode=local",
                PersonaRecallDeviceFixture.auditKnowledgeIndexes(restored, restoredWrapper, settings),
            )
            assertEquals("needs_reindex", status().indexStatus)
            assertEquals(0, status().indexedChunkCount)
            assertFalse("合成知识标记" in prompt(session.id))
            assertEquals(1, wiring.memoryV2.repairMemoryIndex().repaired)
            assertEquals(1, wiring.knowledgeBase.indexBook("restore-book").succeeded)
            assertEquals(
                "KNOWLEDGE books=1 chunks=1 ready=1 stale=0 pending=0 mode=local",
                PersonaRecallDeviceFixture.auditKnowledgeIndexes(restored, restoredWrapper, settings),
            )
            assertEquals("ready", status().indexStatus)
            assertEquals(1, status().indexedChunkCount)

            restored.insertOperator(Operator(id = "other-role", name = "合成对照角色"))
            val other = restored.getOrCreateSession("other-role", "合成对照角色")
            for (v2 in listOf(false, true)) {
                settings.promptEngineV2Enabled = v2
                val recalled = prompt(session.id)
                assertTrue("合成旧版设定" in recalled, "旧人设未进入请求")
                assertTrue("合成知识标记" in recalled, "已授权知识正文未进入请求")
                assertTrue("合成记忆标记" in recalled, "未召回恢复后的记忆")
                if (v2) assertTrue("合成印象" in recalled, "有效印象未进入 V2 请求")
                val control = prompt(other.id)
                assertFalse("合成知识标记" in control || "合成记忆标记" in control || "合成印象" in control)
            }
        } finally {
            restoredDriver.close()
        }
    }

    @Test
    fun invalidPendingFileLeavesExistingDatabaseUntouched() {
        val path = NSTemporaryDirectory() + "restore-invalid-" + NSUUID().UUIDString + ".db"
        val driver = DatabaseLocations.createDriverAt(path)
        driver.sql("INSERT INTO impressions(ownerType,ownerId,factKey) VALUES ('operator','keep','keep')")
        driver.close()
        val original = assertNotNull(IosFileSupport.readBytes(path))
        assertEquals(BackupColdRestoreResult.NONE, BackupBridge.restoreAtColdLaunch(path))
        assertTrue(IosFileSupport.writeBytes(BackupBridge.pendingPath(path), "invalid".encodeToByteArray()))
        assertEquals(BackupColdRestoreResult.INVALID, BackupBridge.restoreAtColdLaunch(path))
        assertContentEquals(original, IosFileSupport.readBytes(path))
    }

    private fun SqlDriver.sql(statement: String) {
        execute(null, statement, 0)
    }
}
