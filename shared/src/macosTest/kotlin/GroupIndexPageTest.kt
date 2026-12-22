package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.data.KnowledgeBaseRepository
import com.rhodes.privatechat.shared.db.*
import com.rhodes.privatechat.shared.domain.chat.group.GroupOptionalContext
import com.rhodes.privatechat.shared.knowledge.KnowledgeBaseContextBuilder
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.KnowledgeBase
import com.rhodes.privatechat.shared.model.OperatorKnowledgeBaseAssignment
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.rhodes.privatechat.shared.vector.*
import com.russhwolf.settings.NSUserDefaultsSettings
import com.russhwolf.settings.ObservableSettings
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUUID
import kotlin.test.*

class GroupIndexPageTest {
    @Test fun groupRecallDropsResultWhenSurfacePermissionIsRevokedDuringLookup() = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "qa-group-recall-grant", onConfiguration = { it.copy(inMemory = true) })
        val suite = "test.group-recall-grant." + NSUUID().UUIDString
        val defaults = NSUserDefaults(suiteName = suite)
        try {
            val db = DatabaseWrapper().also { it.injectForTest(RhodesDatabase(driver)) }
            val backing = NSUserDefaultsSettings(defaults)
            var revokeKey: String? = null
            var revokedAfterInitialCheck = false
            val settings = SettingsRepository(object : ObservableSettings by backing {
                override fun getString(key: String, defaultValue: String): String {
                    if (key == "vector_provider_mode") {
                        revokeKey?.let { revoked ->
                            // The builder reads its embedding settings after the source has
                            // captured its allowed book IDs. No sleep, network or timing race.
                            backing.putBoolean(revoked, false)
                            revokeKey = null
                            revokedAfterInitialCheck = true
                        }
                    }
                    return backing.getString(key, defaultValue)
                }
            })
            val repo = ChatRepository(db, settings)
            val groupId = "group_revocation"
            val bookId = "book"
            val query = "银湾在哪"
            val store = LocalVectorStoreGateway(db)
            val vectors = MemoryVectorService(settings, store)
            val signature = vectors.currentEmbeddingSignature()
            repo.insertSession(ChatSession(groupId, groupId, "合成群"))
            repo.knowledgeBases.save(KnowledgeBase(bookId, "地点", "", indexStatus = "ready",
                indexedEmbeddingSignature = signature, createdAt = 1, updatedAt = 1), emptyList())
            store.upsert(VectorMemory("item", "knowledge_base", bookId, "chunk", "item",
                "关键词：银湾\n正文：SYNTHETIC_MARKER", embedding = vectors.embedForDiagnostics(query),
                embeddingSignature = signature))
            val source = GroupRecallSource(repo, db, settings)
            assertTrue(source.saveBooks(groupId, listOf(bookId)))
            suspend fun lookup() = source.scopedBlock(groupId, GroupOptionalContext.KNOWLEDGE_RECALL,
                query, emptyList(), "", "")
            assertContains(lookup(), "SYNTHETIC_MARKER")
            for (key in listOf("knowledge_base_group_chat", "knowledge_base_surface_${bookId}_group_chat")) {
                backing.putBoolean(key, true)
                revokeKey = key
                revokedAfterInitialCheck = false
                assertEquals("", lookup())
                assertTrue(revokedAfterInitialCheck)
                backing.putBoolean(key, true)
                assertContains(lookup(), "SYNTHETIC_MARKER")
            }
        } finally {
            driver.close()
            defaults.removePersistentDomainForName(suite)
        }
    }

    @Test fun exactAliasSurvivesPageAndGrantRemoval() = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "qa-pages", onConfiguration = { it.copy(inMemory = true) })
        val suite = "test.pages." + NSUUID().UUIDString
        val defaults = NSUserDefaults(suiteName = suite)
        try {
            val db = DatabaseWrapper().also { it.injectForTest(RhodesDatabase(driver)) }
            val repo = KnowledgeBaseRepository(db)
            val store = LocalVectorStoreGateway(db)
            val settings = SettingsRepository(NSUserDefaultsSettings(defaults)).apply { vectorProviderMode = "local" }
            val vectors = MemoryVectorService(settings, store)
            val signature = vectors.currentEmbeddingSignature()
            val query = "银湾在哪"
            val strong = vectors.embedForDiagnostics(query)
            val weak = strong.map { -it }
            val principal = "group-knowledge:group_a"
            repo.save(KnowledgeBase("book","地点","",indexStatus="ready",indexedEmbeddingSignature=signature,createdAt=1,updatedAt=1), emptyList())
            repo.replaceAssignments(principal,listOf(OperatorKnowledgeBaseAssignment(principal,"book")))
            repeat(135) { i ->
                val id = "item" + i.toString().padStart(3, '0')
                val body = if (i == 134) "关键词：银湾\n正文：TARGET" + "甲".repeat(2000) else "正文：OTHER$i"
                store.upsert(VectorMemory(id,"knowledge_base","book","chunk",id,body,
                    embedding = if (i == 134) weak else strong, embeddingSignature = signature))
            }
            val builder = KnowledgeBaseContextBuilder(repo,vectors)
            suspend fun lookup() = builder.forOperatorRecall(principal, query, 4, 1400, setOf("book"),
                perBookResults = 10, prioritizeGroupTerms = true).text
            val result = lookup()
            assertTrue("TARGET" in result && "OTHER" !in result)
            assertTrue(result.length <= 1400 && result.endsWith("【知识库资料结束】"))
            repo.replaceAssignments(principal, emptyList())
            assertEquals("无", lookup())
        } finally {
            driver.close()
            defaults.removePersistentDomainForName(suite)
        }
    }
}
