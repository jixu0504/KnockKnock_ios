package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.*
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.memory.ImpressionDraft
import com.rhodes.privatechat.shared.domain.persona.context.PersonaContextSourceRequest
import com.rhodes.privatechat.shared.model.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ImpressionProtectionTest {
    private val key = "fact:positive:user|prefer|汇总"
    private val draft = ImpressionDraft("operator", "a", layer = "ongoing", predicate = "prefer",
        value = "汇总", factKey = key, confidence = 0.8)
    private fun testDb(body: suspend (RhodesDatabase, ImpressionRepository) -> Unit) = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "qa-impressions", onConfiguration = { it.copy(inMemory = true) })
        try {
            val db = RhodesDatabase(driver)
            body(db, ImpressionRepository(db))
        } finally { driver.close() }
    }

    @Test fun protectHumanDecisions() = testDb { _, repo ->
        val id = repo.upsert(draft.copy(value = "原文"), 1)
        suspend fun rebuild(expected: String) {
            assertEquals(id, repo.upsert(draft.copy(value = "自动内容"), 5))
            assertEquals(expected, repo.listAllForOwner("operator", "a").single().value)
        }
        assertTrue(repo.setStatus("operator", "a", key, "frozen", 2))
        rebuild("原文")
        assertTrue(repo.setStatus("operator", "a", key, "active", 6))
        assertTrue(repo.edit(id, "人工更正", 7))
        rebuild("人工更正")
        assertTrue(repo.setStatus("operator", "a", key, "rejected", 8))
        rebuild("人工更正")
        assertTrue(repo.listForCharacter("operator", "a", "a").isEmpty())
        assertTrue(repo.undoReject(id, 9))
        rebuild("人工更正")
    }

    @Test fun onlyCurrentPrivateEvidence() = testDb { db, repo ->
        val memory = MemoryV2Repository(DatabaseWrapper().also { it.injectForTest(db) })
        val evidence = ImpressionEvidenceRepository(db)
        val id = repo.upsert(draft, 1)
        suspend fun seed(text: String, owner: String = "a", session: String = "one", expires: Long = Long.MAX_VALUE) {
            val mid = memory.insertMemoryItem(MemoryItem(ownerType = "operator", ownerId = owner,
                memoryLevel = MemoryLevel.L3, memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT,
                sessionId = session, content = text, expiresAt = expires))
            evidence.link(id, mid)
        }
        seed("你喜欢柠檬茶")
        seed("过期", expires = 1)
        seed("另一位", owner = "b")
        seed("另一段", session = "two")
        val request = PersonaContextSourceRequest("a", "one", "t", "pre", "private", "online", "")
        val source = operaImpressionsSource(db)
        assertEquals("你喜欢柠檬茶", source.load(request).single().value)
        assertTrue(source.load(request.copy(surface = "group", groupMemberIds = setOf("a"))).isEmpty())
        assertTrue(source.load(request.copy(sessionId = "three")).isEmpty())
        evidence.unlink(id)
        assertTrue(source.load(request).isEmpty())
    }

    @Test fun reviewedBundleImpressionUsesOnlyItsPrivateManualEvidence() = testDb { db, repo ->
        val memory = MemoryV2Repository(DatabaseWrapper().also { it.injectForTest(db) })
        val evidence = ImpressionEvidenceRepository(db)
        val key = "bundle:bundle-a:item-1"
        val id = repo.upsert(
            draft.copy(
                factKey = key,
                subject = "用户",
                predicate = "prefer",
                value = "柠檬茶",
                evidenceCount = 1,
            ),
            10,
        )
        val memoryId = memory.insertMemoryItem(
            MemoryItem(
                ownerType = "operator",
                ownerId = "a",
                memoryLevel = MemoryLevel.L1,
                memoryType = "preference_expression",
                sourceKind = MemorySourceKind.MANUAL_MEMORY,
                sourceRefId = key,
                sessionId = "one",
                content = "用户喜欢柠檬茶",
                createdAt = 10,
                updatedAt = 10,
                expiresAt = Long.MAX_VALUE,
            ),
        )
        evidence.link(id, memoryId)
        val source = operaImpressionsSource(db)
        val request = PersonaContextSourceRequest("a", "one", "t", "pre", "private", "online", "")
        assertEquals("柠檬茶", source.load(request).single().value)
        assertTrue(source.load(request.copy(sessionId = "two")).isEmpty())
        assertTrue(source.load(request.copy(surface = "group", groupMemberIds = setOf("a"))).isEmpty())
    }

    @Test fun privateImpressionChangesWithEvidence() = testDb { db, repo ->
        val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
        val memory = MemoryV2Repository(DatabaseWrapper().also { it.injectForTest(db) })
        val evidence = ImpressionEvidenceRepository(db)
        val topic = "fact:positive:user|prefer|柠檬茶"
        val id = repo.upsert(draft.copy(subject = "user", value = "柠檬茶", factKey = topic, evidenceCount = 3), now)
        val source = operaImpressionsSource(db)
        val req = PersonaContextSourceRequest("a", "one", "t", "pre", "private", "online", "")
        for (age in listOf(100, 9, 4, 0)) {
            val time = now - age * 86400000L
            evidence.link(id, memory.insertMemoryItem(MemoryItem(ownerType = "operator", ownerId = "a",
                memoryLevel = MemoryLevel.L2, memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT,
                sourceRefId = "s$age", sessionId = "one", topicKey = topic, content = "测试$age",
                createdAt = time, updatedAt = time, expiresAt = Long.MAX_VALUE)))
            if (age == 100) assertTrue(source.load(req).isEmpty())
        }
        assertEquals("长期观察", source.load(req).single().predicate)
        assertTrue(source.load(req.copy(sessionId = "two")).isEmpty())
        assertTrue(source.load(req.copy(surface = "group", groupMemberIds = setOf("a"))).isEmpty())
        assertTrue(repo.edit(id, "更正", now + 1))
        assertEquals("更正", source.load(req).single().value)
        evidence.unlink(id)
        assertTrue(source.load(req).isEmpty())
    }

    @Test fun outsidePageAndOtherSession() = testDb { db, repo ->
        val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
        val memory = MemoryV2Repository(DatabaseWrapper().also { it.injectForTest(db) })
        val evidence = ImpressionEvidenceRepository(db)
        suspend fun seed(like: Boolean, age: Int, session: String = "one"): Long {
            val verb = if (like) "prefer" else "dislike"
            val sign = if (like) "positive" else "negative"
            val topic = "fact:$sign:user|$verb|柠檬茶"
            val time = now - age * 86400000L
            val id = repo.upsert(draft.copy(subject="user", predicate=verb, polarity=sign, value="柠檬茶", factKey=topic, evidenceCount=1),time)
            evidence.link(id,memory.insertMemoryItem(MemoryItem(ownerType="operator",ownerId="a",
                memoryLevel=MemoryLevel.L2,memoryType="event",sourceKind=MemorySourceKind.PRIVATE_CHAT,
                sourceRefId="s$age",sessionId=session,topicKey=topic,content="测试$age",createdAt=time,updatedAt=time,expiresAt=Long.MAX_VALUE)))
            return id
        }
        val old = seed(true,12)
        val current = seed(false,4)
        suspend fun page() = repo.readings(repo.listAllForOwner("operator","a").filter { it.id == current },
            repo.visibleEvidence(listOf(current),now),emptySet(),now,"one").getValue(current).stage
        assertEquals("有待确认",page())
        seed(false,1)
        seed(true,0,"two")
        assertEquals("近期变化",page())
        val req = PersonaContextSourceRequest("a","one","t","pre","private","online","")
        val source = operaImpressionsSource(db)
        assertTrue("不喜欢" in source.load(req).single().value)
        assertTrue(repo.setStatus("operator","a","fact:positive:user|prefer|柠檬茶","frozen",now))
        assertEquals("以人工确认为准",page())
        evidence.unlink(old)
        assertEquals("最近留意到",page())
    }
}
