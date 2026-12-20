package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.KnowledgeBaseRepository
import com.rhodes.privatechat.shared.db.*
import com.rhodes.privatechat.shared.knowledge.KnowledgeBaseContextBuilder
import com.rhodes.privatechat.shared.model.KnowledgeBase
import com.rhodes.privatechat.shared.model.OperatorKnowledgeBaseAssignment
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.rhodes.privatechat.shared.vector.*
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUUID
import kotlin.test.*

class GroupIndexPageTest {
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
