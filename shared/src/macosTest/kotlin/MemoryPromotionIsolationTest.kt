package com.rhodes.privatechat.shared.domain.memory

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemoryLink
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.network.AIService
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemoryPromotionIsolationTest {
    private val topic = "fact:positive:user|prefer|柠檬茶"
    private val role = "synthetic-role"
    private val first = "private-one"
    private val second = "private-two"

    private fun fixture(run: suspend (ChatRepository, MemoryV2Pipeline) -> Unit) = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "promotion-isolation", onConfiguration = { it.copy(inMemory = true) })
        try {
            val wrapper = DatabaseWrapper().also { it.injectForTest(RhodesDatabase(driver)) }
            val settings = SettingsRepository(PromptTestSettings())
            val repository = ChatRepository(wrapper, settings)
            repository.insertSession(ChatSession(first, role, "合成角色"))
            repository.insertSession(ChatSession(second, role, "合成角色"))
            val pipeline = MemoryV2Pipeline(repository, settings, AIService(), userNicknameProvider = { "合成用户" })
            run(repository, pipeline)
        } finally {
            driver.close()
        }
    }

    private fun evidence(
        session: String, marker: String, level: MemoryLevel = MemoryLevel.L1, status: String = "active",
        kind: MemorySourceKind = MemorySourceKind.PRIVATE_CHAT, rawJson: String = "",
    ) = MemoryItem(ownerType = "operator", ownerId = role, memoryLevel = level, memoryType = "preference_expression",
        sourceKind = kind, sessionId = session, sourceRefId = "$session:synthetic:$marker", content = marker, privacy = "private",
        importance = 55, createdAt = 1_700_000_000_000L, updatedAt = 1_700_000_000_000L,
        topicKey = topic, status = status, rawJson = rawJson)

    @Test fun privatePromotionDoesNotCombineTwoShortSessionsOrOtherSources() = fixture { repo, pipeline ->
        suspend fun insert(session: String, marker: String, kind: MemorySourceKind = MemorySourceKind.PRIVATE_CHAT) =
            repo.memoryV2.insertMemoryItem(evidence(session, marker, kind = kind))

        val firstId = insert(first, "ONLY_FIRST_1")
        insert(second, "ONLY_SECOND_1")
        insert(second, "ONLY_SECOND_2")
        insert(first, "OTHER_SOURCE", MemorySourceKind.GROUP_CHAT)
        insert("", "UNSCOPED")
        val requests = mutableListOf<String>()
        suspend fun promote(session: String) = pipeline.maybePromotePrivateMemory(role, session, 20, 3) { messages, type ->
            val body = messages.joinToString("\n") { it.content }
            requests += type
            assertTrue("ONLY_FIRST_1" in body && "ONLY_FIRST_2" in body && "ONLY_FIRST_3" in body)
            assertFalse("ONLY_SECOND" in body || "OTHER_SOURCE" in body || "UNSCOPED" in body)
            """[{"type":"preference_expression","content":"FIRST_DERIVED 柠檬茶","evidence_ids":[$firstId]}]"""
        }
        promote("")
        promote(first)
        promote(second)
        assertTrue(requests.isEmpty())

        insert(first, "ONLY_FIRST_2")
        insert(first, "ONLY_FIRST_3")
        promote(first)
        assertEquals(listOf("MemoryL2"), requests)
        val child = repo.memoryV2.getActiveMemoryItemsByLevel("operator", role, MemoryLevel.L2, 1_700_000_000_001L).single()
        assertEquals(first, child.sessionId)
        assertEquals(MemorySourceKind.PRIVATE_CHAT, child.sourceKind)
        assertTrue("FIRST_DERIVED" in child.content)
        assertEquals(child.id, repo.memoryV2.getMemoryLinksByParent(firstId).single().childMemoryId)
        repo.memoryV2.invalidateDerivedBySession(first)
        assertTrue(repo.memoryV2.getActiveMemoryItemsByLevel("operator", role, MemoryLevel.L2, 1_700_000_000_001L).isEmpty())
    }

    @Test fun longTermPromotionVerifiesHistoricalParentsIncludingArchivedRows() = fixture { repo, pipeline ->
        suspend fun parent(session: String, marker: String) =
            repo.memoryV2.insertMemoryItem(evidence(session, marker, status = "archived"))
        suspend fun child(marker: String, parents: List<Long>, link: Boolean = true): Long {
            val raw = """{"evidence_ids":"${parents.joinToString(",")}"}"""
            val id = repo.memoryV2.insertMemoryItem(evidence(first, marker, MemoryLevel.L2, rawJson = raw))
            if (link) parents.forEach { repo.memoryV2.insertMemoryLink(MemoryLink(parentMemoryId = it, childMemoryId = id)) }
            return id
        }
        val clean = (1..3).map { child("VERIFIED_L2_$it", listOf(parent(first, "PARENT_$it"))) }
        child("MIXED_OLD_L2", listOf(parent(first, "LOCAL_PARENT"), parent(second, "FOREIGN_PARENT")))
        child("UNLINKED_OLD_L2", listOf(parent(first, "RESTORE_PARENT")), link = false)
        val requests = mutableListOf<String>()
        pipeline.maybePromotePrivateMemory(role, first, 20, 3) { messages, type ->
            val body = messages.joinToString("\n") { it.content }
            requests += type
            assertTrue((1..3).all { "VERIFIED_L2_$it" in body })
            assertFalse("MIXED_OLD_L2" in body || "UNLINKED_OLD_L2" in body || "FOREIGN_PARENT" in body)
            """[{"type":"preference_expression","content":"SCOPED_LONG_TERM 柠檬茶","evidence_ids":[${clean.joinToString(",")}]}]"""
        }
        assertEquals(listOf("MemoryL3"), requests)
        assertTrue("SCOPED_LONG_TERM" in pipeline.buildPrivateStableImpression(role, sessionId = first))
        assertTrue(pipeline.buildPrivateStableImpression(role, sessionId = second).isEmpty())
    }
}
