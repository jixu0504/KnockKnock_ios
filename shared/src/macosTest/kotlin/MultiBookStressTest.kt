package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.KnowledgeBaseRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.knowledge.KnowledgeBaseContextBuilder
import com.rhodes.privatechat.shared.model.KnowledgeBase
import com.rhodes.privatechat.shared.model.OperatorKnowledgeBaseAssignment
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.rhodes.privatechat.shared.vector.*
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.*
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUUID
import kotlin.test.*
import kotlin.time.TimeSource

class MultiBookStressTest {
    @Test fun twelveBookScopeBudgetAndConcurrency() = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "multi-qa", onConfiguration = { it.copy(inMemory = true) })
        val suite = "test.multibook." + NSUUID().UUIDString
        val defaults = NSUserDefaults(suiteName = suite)
        try {
            val db = DatabaseWrapper().also { it.injectForTest(RhodesDatabase(driver)) }
            val repo = KnowledgeBaseRepository(db)
            val store = LocalVectorStoreGateway(db)
            val settings = SettingsRepository(NSUserDefaultsSettings(defaults)).apply { vectorProviderMode = "local" }
            val vectors = MemoryVectorService(settings, store)
            val signature = vectors.currentEmbeddingSignature()
            val principal = "group-knowledge:group_qa"
            val books = (0..11).map { "book" + it.toString().padStart(2, '0') }
            val decoy = vectors.embedForDiagnostics("银湾码头")
            val target = decoy.map { -it }
            for (id in books + "denied") {
                repo.save(KnowledgeBase(id,id,"",indexStatus="ready",indexedEmbeddingSignature=signature,createdAt=1,updatedAt=1),emptyList())
                repeat(135) { n ->
                    val key = id + n.toString().padStart(3, '0')
                    val body = when (n) {
                        134 -> "章节：东港$id\n关键词：银湾$id、同名港口\n正文：MATCH-$id"
                        else -> "正文：普通记录$n"
                    }
                    store.upsert(VectorMemory(key,"knowledge_base",id,"chunk",key,body,
                        embedding=if (n == 134) target else decoy,embeddingSignature=signature))
                }
            }
            suspend fun grant(ids: List<String>) = repo.replaceAssignments(principal,ids.mapIndexed { i,id ->
                OperatorKnowledgeBaseAssignment(principal,id,sortOrder=i)
            })
            grant(books)
            val builder = KnowledgeBaseContextBuilder(repo,vectors)
            suspend fun lookup(query: String, allowed: Set<String> = books.toSet()) =
                builder.forOperatorRecall(principal,query,4,1400,allowed,perBookResults=10,prioritizeGroupTerms=true)
            suspend fun checkBook(i: Int): Long {
                val id = books[i % books.size]
                val start = TimeSource.Monotonic.markNow()
                val result = lookup(if (i % 24 < 12) "东港$id" else "银湾$id")
                val elapsed = start.elapsedNow().inWholeMilliseconds
                assertEquals(listOf(id), result.hits.map { it.book })
                assertTrue("MATCH-$id" in result.text && result.text.length <= 1400 && "denied" !in result.text)
                return elapsed
            }
            val shared = lookup("同名港口")
            assertEquals(books.take(4), shared.hits.map { it.book })
            val serial = (0..35).map { checkBook(it) }.sorted()
            val concurrent = (0..5).flatMap { batch ->
                (0..3).map { async(Dispatchers.Default) { checkBook(batch * 4 + it) } }.awaitAll()
            }.sorted()
            grant(books.dropLast(1))
            assertTrue("MATCH-book11" !in lookup("银湾book11").text)
            assertTrue("MATCH-book00" !in lookup("东港book00",books.drop(1).toSet()).text)
            assertTrue("MATCH-denied" !in lookup("银湾denied",setOf("denied")).text)
            grant(emptyList())
            assertEquals("无",lookup("同名港口").text)
            println("multibook offline books=12 rows=1755 serial_n=36 p50_ms=${serial[17]} p95_ms=${serial[34]} concurrency=4 n=24 p50_ms=${concurrent[11]} p95_ms=${concurrent[22]}")
        } finally {
            driver.close()
            defaults.removePersistentDomainForName(suite)
        }
    }
}
