package com.rhodes.privatechat.shared.data

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemorySourceKind
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Regression coverage for the reviewed memory-bundle importer.
 *
 * The importer must write impression/evidence atomically, make retries idempotent,
 * and reject evidence that belongs to a different operator.
 */
class MemoryBundleImportEvidenceTest {
    private val owner = "synthetic-role"
    private val bundle = "jiayin-reviewed-v1"

    private fun fixture(body: suspend (RhodesDatabase, MemoryV2Repository, ImpressionRepository) -> Unit) = runBlocking {
        val driver = NativeSqliteDriver(
            RhodesDatabase.Schema,
            "memory-bundle-import-evidence",
            onConfiguration = { it.copy(inMemory = true) },
        )
        try {
            val database = RhodesDatabase(driver)
            val wrapper = DatabaseWrapper().also { it.injectForTest(database) }
            body(database, MemoryV2Repository(wrapper), ImpressionRepository(database))
        } finally {
            driver.close()
        }
    }

    private fun bundleMemory(ownerId: String, sourceId: String, content: String) = MemoryItem(
        ownerType = "operator",
        ownerId = ownerId,
        memoryLevel = MemoryLevel.L3,
        memoryType = "event",
        sourceKind = MemorySourceKind.MANUAL_MEMORY,
        sourceRefId = "bundle:$bundle:$sourceId",
        sessionId = "",
        content = content,
        privacy = "private",
        sourceActor = "memory_bundle",
        sourceTarget = ownerId,
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_000_000L,
        expiresAt = Long.MAX_VALUE,
    )

    private suspend fun import(
        repository: ImpressionRepository,
        memorySourceIds: List<String>,
    ) = repository.insertImportedWithEvidenceIfAbsent(
        ownerType = "operator",
        ownerId = owner,
        characterId = owner,
        layer = "long_term",
        subject = "user",
        predicate = "trusts",
        value = "嘉音",
        polarity = "positive",
        factKey = "bundle:$bundle:impression-1",
        bundleId = bundle,
        memorySourceIds = memorySourceIds,
        confidence = 0.9,
        tone = "positive",
        firstSeenAt = 1_700_000_000_000L,
        lastConfirmedAt = 1_700_000_000_000L,
        now = 1_700_000_000_000L,
    )

    @Test
    fun firstImportLinksEvidenceAndRetryDoesNotDuplicateIt() = fixture { database, memory, impressions ->
        memory.insertMemoryItem(bundleMemory(owner, "m1", "用户信任嘉音"))

        val first = import(impressions, listOf("m1"))
        assertTrue(first.inserted)
        assertEquals(1L, database.impressionsQueries.listAllForOwner("operator", owner).executeAsList().single().evidenceCount)
        assertEquals(1L, database.impressionEvidenceQueries.countForImpression(first.id).executeAsOne())

        val retry = import(impressions, listOf("m1"))
        assertEquals(first.id, retry.id)
        assertEquals(false, retry.inserted)
        assertEquals(1L, database.impressionEvidenceQueries.countForImpression(first.id).executeAsOne())
        assertEquals(1L, database.impressionsQueries.listAllForOwner("operator", owner).executeAsList().single().evidenceCount)
    }

    @Test
    fun retryCanBackfillASecondDeclaredEvidenceRow() = fixture { database, memory, impressions ->
        memory.insertMemoryItem(bundleMemory(owner, "m1", "证据一"))
        memory.insertMemoryItem(bundleMemory(owner, "m2", "证据二"))

        val first = import(impressions, listOf("m1"))
        val retry = import(impressions, listOf("m1", "m2"))
        assertEquals(first.id, retry.id)
        assertEquals(false, retry.inserted)
        assertEquals(2L, database.impressionEvidenceQueries.countForImpression(first.id).executeAsOne())
        assertEquals(2L, database.impressionsQueries.listAllForOwner("operator", owner).executeAsList().single().evidenceCount)
    }

    @Test
    fun evidenceCannotCrossOperatorBoundary() = fixture { _, memory, impressions ->
        memory.insertMemoryItem(bundleMemory("other-role", "m1", "别的角色证据"))

        assertFailsWith<IllegalStateException> { import(impressions, listOf("m1")) }
    }

    @Test
    fun duplicateEvidenceSourceIdsAreRejectedBeforeWriting() = fixture { database, memory, impressions ->
        memory.insertMemoryItem(bundleMemory(owner, "m1", "证据一"))

        assertFailsWith<IllegalArgumentException> { import(impressions, listOf("m1", "m1")) }
        assertEquals(0L, database.impressionsQueries.countAll("operator").executeAsOne())
        assertEquals(0L, database.impressionEvidenceQueries.countForImpression(1).executeAsOne())
    }
}
