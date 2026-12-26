package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.*
import com.rhodes.privatechat.shared.db.*
import com.rhodes.privatechat.shared.domain.chat.*
import com.rhodes.privatechat.shared.domain.memory.crossSessionEvidence
import com.rhodes.privatechat.shared.domain.memory.ImpressionDraft
import com.rhodes.privatechat.shared.model.*
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.*
import kotlinx.datetime.Clock
import kotlin.test.*

class PrivateChatHistoryNativeTest {
    private class Env(val driver: NativeSqliteDriver) {
        val db = RhodesDatabase(driver)
        val wrapper = DatabaseWrapper().also { it.injectForTest(db) }
        val settings = SettingsRepository(PromptTestSettings()).apply { vectorProviderMode = "local" }
        val repo = ChatRepository(wrapper, settings)
        val now = Clock.System.now().toEpochMilliseconds()
        suspend fun seed(): ChatSession {
            repo.insertOperator(Operator("qa_clear", "测试角色", privatePrompt = "保留人设", userRelation = "朋友"))
            return repo.getOrCreateSession("qa_clear", "测试角色")
        }
        suspend fun memory(session: String, marker: String, level: MemoryLevel = MemoryLevel.L1): Long =
            repo.memoryV2.insertMemoryItem(MemoryItem(ownerType = "operator", ownerId = "qa_clear", sessionId = session,
                memoryLevel = level, memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT,
                sourceRefId = "$session:epoch0:1-2", content = "星砂档案 $marker", importance = 95,
                privacy = "private", createdAt = now, updatedAt = now))
        suspend fun impression(memory: Long, marker: String): Long {
            val id = ImpressionRepository(db).upsert(ImpressionDraft("operator", "qa_clear", "qa_clear", "interaction",
                subject = "用户", predicate = "看法", value = marker, factKey = marker, confidence = .9, evidenceCount = 1), now)
            db.impressionEvidenceQueries.link(id, memory, 1.0, now)
            return id
        }
    }
    private fun environment(body: suspend Env.() -> Unit) = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "private-clear-synthetic", onConfiguration = { it.copy(inMemory = true) })
        try { Env(driver).body() } finally { driver.close() }
    }

    @Test fun deletingOneMemoryClearsItsSourceAndOnlyRejectsUnsupportedImpressions() = environment {
        val session = seed()
        val removed = memory(session.id, "FORGET_SINGLE")
        val kept = memory(session.id, "KEEP_SINGLE")
        val unsupported = impression(removed, "FORGET_IMPRESSION")
        val supported = impression(removed, "KEEP_SUPPORTED_IMPRESSION")
        db.impressionEvidenceQueries.link(supported, kept, 1.0, now)
        val child = memory(session.id, "DERIVED_SINGLE", MemoryLevel.L2)
        repo.memoryV2.insertMemoryLink(MemoryLink(parentMemoryId = removed, childMemoryId = child, linkType = "merge", createdAt = now))
        val derived = impression(child, "FORGET_DERIVED")
        val window = MemorySourceItem(
            sourceKind = MemorySourceKind.PRIVATE_CHAT,
            ownerType = "operator",
            ownerId = session.operatorId,
            sourceRefId = "${session.id}:epoch0:1-2",
            contentText = "synthetic private source",
            timestamp = now,
            createdAt = now,
        )
        val source = repo.insertMemorySource(window)
        val claim = MemoryV2Repository.SourceClaim(source, assertNotNull(repo.claimMemorySource(source, now)))
        val late = repo.memoryV2.getActiveMemoryItemsByIds(listOf(removed), now).single().copy(id = 0)
        val other = repo.insertMemorySource(window.copy(ownerId = "other"))

        repo.deleteMemoryItem(removed)

        assertNull(db.memoryItemsQueries.getMemoryItemById(removed).executeAsOneOrNull())
        assertNotNull(db.memoryItemsQueries.getMemoryItemById(kept).executeAsOneOrNull())
        assertNull(db.memorySourceQueueQueries.getMemorySourceStatus(source).executeAsOneOrNull())
        assertNull(repo.claimMemorySource(source, now + 1))
        assertNull(repo.memoryV2.insertMemoryItemIfAbsent(late, now, claim))
        assertNotNull(repo.claimMemorySource(other, now))
        val replay = repo.insertMemorySource(window.copy(contentText = "reformatted old window"))
        assertTrue(repo.isMemorySourceFinished(replay))
        assertNull(repo.claimMemorySource(replay, now))
        val next = window.copy(sourceRefId = "${session.id}:epoch0:3-4")
        val nextId = repo.insertMemorySource(next)
        val nextClaim = MemoryV2Repository.SourceClaim(nextId, assertNotNull(repo.claimMemorySource(nextId, now)))
        assertNull(repo.memoryV2.insertMemoryItemIfAbsent(late, now, nextClaim))
        assertNotNull(repo.memoryV2.insertMemoryItemIfAbsent(late.copy(sourceRefId = next.sourceRefId), now, nextClaim))
        assertEquals("rejected", db.impressionsQueries.selectImpressionById(derived).executeAsOne().status)
        assertEquals(0L, db.impressionsQueries.selectImpressionById(unsupported).executeAsOne().evidenceCount)
        assertEquals(0L, db.impressionEvidenceQueries.countForImpression(unsupported).executeAsOne())
        assertEquals(1L, db.impressionEvidenceQueries.countForImpression(supported).executeAsOne())
        assertEquals("rejected", db.impressionsQueries.selectImpressionById(unsupported).executeAsOne().status)
        assertEquals("active", db.impressionsQueries.selectImpressionById(supported).executeAsOne().status)
    }

    @Test fun reviewedMemoryBundleImportIsRecallableOnlyInItsTargetPrivateChat() = environment {
        val first = seed()
        val second = first.copy(id = "bundle_second_private")
        repo.insertSession(second)
        val callbackScope = CoroutineScope(currentCoroutineContext())
        val bridge = MemoryBridge(repo, settings, callbackScope, callbackScope)
        suspend fun targets(): List<SessionDto> {
            val result = CompletableDeferred<List<SessionDto>>()
            bridge.listBundleTargets(first.operatorId) { rows, error ->
                if (error != null) result.completeExceptionally(IllegalStateException(error))
                else result.complete(rows)
            }
            return result.await()
        }
        val available = targets()
        assertEquals(setOf(first.id, second.id), available.map { it.id }.toSet())
        val prepared = CompletableDeferred<MemoryBundleImportTicket>()
        bridge.prepareBundleImport(first.operatorId, second.id, "native-import-qa") { ticket, error ->
            if (error != null || ticket == null) prepared.completeExceptionally(IllegalStateException(error ?: "no ticket"))
            else prepared.complete(ticket)
        }
        val ticket = prepared.await()
        val imported = CompletableDeferred<MemoryBundleItemResultDto>()
        bridge.importBundleItem(ticket, "marker-1", "我们一起完成了白鲸灯塔拼图", "L1", 85, .95, "event", Long.MAX_VALUE) { row, error ->
            if (error != null || row == null) imported.completeExceptionally(IllegalStateException(error ?: "no row"))
            else imported.complete(row)
        }
        assertTrue(imported.await().inserted)
        (1..16).forEach { index -> memory(first.id, "不相关的纸风车样本$index") }
        val pipeline = com.rhodes.privatechat.shared.domain.memory.MemoryV2Pipeline(
            repo, settings, com.rhodes.privatechat.shared.network.AIService(), userNicknameProvider = { "合成用户" },
        )
        val query = "白鲸灯塔拼图"
        val destination = pipeline.buildPrivateChatMemoryContext(first.operatorId, query, sessionId = second.id)
        val unrelated = pipeline.buildPrivateChatMemoryContext(first.operatorId, query, sessionId = first.id)
        assertTrue("白鲸灯塔拼图" in destination, "导入项应进入目标私聊的常规召回")
        assertTrue(unrelated.isBlank(), "同角色其他私聊不得召回导入项")
        settings.setMemoryInjectionAllowed("private_chat", "MANUAL_MEMORY", false)
        assertTrue(pipeline.buildPrivateChatMemoryContext(first.operatorId, query, sessionId = second.id).isBlank())
        settings.setMemoryInjectionAllowed("private_chat", "MANUAL_MEMORY", true)
        val epochBeforeClear = settings.getMemoryTimelineEpoch(second.id)
        PrivateChatHistory(repo, settings).clear(second.id)
        assertTrue(settings.getMemoryTimelineEpoch(second.id) > epochBeforeClear)
        val stale = CompletableDeferred<String?>()
        bridge.importBundleItem(ticket, "late", "迟到导入", "L1", 70, .9, "event", Long.MAX_VALUE) { _, error -> stale.complete(error) }
        assertNotNull(stale.await(), "清空目标时间线后，旧 ticket 必须失效")
        assertTrue(pipeline.buildPrivateChatMemoryContext(first.operatorId, query, sessionId = second.id).isBlank())
    }

    @Test fun completedExperiencePromotedToL2IsInheritedOnlyByExplicitLongTermContinuity() = environment {
        val source = seed()
        val inherited = source.copy(id = "inherit_completed_experience")
        val fresh = source.copy(id = "fresh_scene_without_inheritance")
        repo.insertSession(inherited)
        repo.insertSession(fresh)
        settings.setSessionContinuity(inherited.id, "inherit_long_term", source.id)
        settings.setSessionContinuity(fresh.id, "new_scene")

        val sourceRef = "${source.id}:epoch0:1-2"
        val sourceContent = "我们已经一起去过光映广场"
        val rootId = repo.memoryV2.insertMemoryItem(MemoryItem(
            ownerType = "operator", ownerId = source.operatorId, memoryLevel = MemoryLevel.L1,
            memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT,
            sourceRefId = sourceRef, sessionId = source.id, content = sourceContent, privacy = "private",
            importance = 82, createdAt = now, updatedAt = now, status = "archived",
            rawJson = """{"type":"event","content":"$sourceContent","subject":"relationship","predicate":"visit","polarity":"positive","continuity":"completed_together","sourceMessageIds":[1,2]}""",
        ))
        val derivedContent = "我们共同完成过一次光映广场的同行经历"
        val derivedId = repo.memoryV2.insertMemoryItem(MemoryItem(
            ownerType = "operator", ownerId = source.operatorId, memoryLevel = MemoryLevel.L2,
            memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT,
            sourceRefId = sourceRef, sessionId = source.id, content = derivedContent, privacy = "private",
            importance = 82, createdAt = now, updatedAt = now, topicKey = "event:visit",
            rawJson = """{"type":"event","content":"$derivedContent","topic_key":"event:visit","evidence_count":1,"evidence_ids":"$rootId","promoted_to":"L2","source_levels":"L1","last_evidence_at":$now,"source_kinds":"PRIVATE_CHAT","continuity":"completed_together","continuity_subject":"relationship","continuity_predicate":"visit","continuity_polarity":"positive","continuity_qualifiers":""}""",
        ))
        repo.memoryV2.insertMemoryLink(MemoryLink(parentMemoryId = rootId, childMemoryId = derivedId, createdAt = now))
        (1..16).forEach { index -> memory(source.id, "UNRELATED_CROSS_SESSION_$index") }
        val storedDerived = repo.memoryV2.getActiveMemoryItemsByIds(listOf(derivedId), now).single()
        assertEquals(com.rhodes.privatechat.shared.domain.memory.CarryEvidence.COMPLETED, storedDerived.crossSessionEvidence())
        assertEquals(setOf(derivedId), repo.memoryV2.verifiedPrivateRecallIds(
            listOf(storedDerived), source.operatorId, inherited.id, useItemSessionAsEvidenceScope = true,
            evidenceIdsFrom = { com.rhodes.privatechat.shared.domain.memory.MemoryParseRules(
                settings, { it }, { now }, { "用户" },
            ).evidenceIdsFrom(it) },
        ))
        val pipeline = com.rhodes.privatechat.shared.domain.memory.MemoryV2Pipeline(
            repo, settings, com.rhodes.privatechat.shared.network.AIService(), userNicknameProvider = { "合成用户" },
        )
        val inheritedContext = pipeline.buildPrivateChatMemoryContext(source.operatorId, "光映广场", sessionId = inherited.id)
        assertTrue(derivedContent in inheritedContext, "继承长期认识应召回有完整证据链的已完成共同经历")
        assertTrue(pipeline.buildPrivateChatMemoryContext(source.operatorId, "光映广场", sessionId = fresh.id).isBlank(),
            "新剧情不得自动继承旧剧情的共同经历")
    }

    @Test fun clearsMessagesAndDerivedContextButPreservesOtherChatsPersonaAndBooks() = environment {
        val session = seed()
        val other = session.copy(id = "another_private_session")
        repo.sessions.insertSession(other)
        val group = session.copy(id = "group_clear_guard", members = "qa_clear,qa_other")
        repo.sessions.insertSession(group)
        repo.sendMessage(session.id, ChatMessage(1, session.id, senderName = "用户", content = "OLD_MESSAGE", isMe = true, timestamp = now))
        repo.sendMessage(other.id, ChatMessage(2, other.id, senderName = "用户", content = "KEEP_MESSAGE", isMe = true, timestamp = now))
        repo.sendMessage(group.id, ChatMessage(3, group.id, senderName = "用户", content = "KEEP_GROUP", isMe = true, timestamp = now))
        val root = memory(session.id, "OLD_MEMORY")
        val child = memory("", "OLD_DERIVED", MemoryLevel.L3)
        val keep = memory(other.id, "KEEP_MEMORY")
        repo.memoryV2.insertMemoryLink(MemoryLink(parentMemoryId = root, childMemoryId = child, linkType = "merge", createdAt = now))
        val oldImpression = impression(root, "OLD_IMPRESSION")
        val derivedImpression = impression(child, "OLD_DERIVED_IMPRESSION")
        val keepImpression = impression(keep, "KEEP_IMPRESSION")
        // An unrelated archived memory must not cause its impression to be touched.
        val unrelated = memory(other.id, "KEEP_ARCHIVED")
        repo.memoryV2.archiveMemoryItem(unrelated, now)
        val unrelatedImpression = impression(unrelated, "KEEP_ARCHIVED_IMPRESSION")
        repo.saveMemory(Memory(sessionId = session.id, operatorId = session.operatorId, type = MemoryType.SHORT_TERM, content = "OLD_SUMMARY", createdAt = now))
        repo.saveChatArchive(ChatArchive("old_archive", session.id, session.operatorId, "OLD_ARCHIVE", mode = "online", messagesJson = "[]", createdAt = now))
        repo.saveChatHistorySegment(ChatHistorySegment("old_segment", session.id, "OLD_SEGMENT", "test", "[]", now))
        repo.knowledgeBases.save(KnowledgeBase("keep_book", "KEEP_BOOK", "星砂档案 KEEP_KNOWLEDGE", createdAt = now, updatedAt = now), emptyList())
        settings.putPrivateTurnState(session.id, PrivateTurnState(currentTopic = "OLD_TOPIC", location = "OLD_LOCATION"))
        settings.putString("archive_note_${session.id}", "OLD_NOTE")
        settings.putPendingPrivateModeTransition(session.id, "OLD_TRANSITION")
        settings.putSessionMessageCounter(session.id, 99)
        settings.putSummaryCursor(session.id, 50)
        settings.putMemoryExtractionCursor(session.id, 50)
        val vectors = com.rhodes.privatechat.shared.vector.LocalVectorStoreGateway(wrapper)
        suspend fun vector(id: String, ownerType: String, owner: String, source: String, origin: Long = 0L, content: String = id) =
            vectors.upsert(com.rhodes.privatechat.shared.vector.VectorMemory(id, ownerType, owner, "PRIVATE_CHAT", source,
                content, originMemoryId = origin, originContent = "星砂档案 OLD_MEMORY", visibility = "private"))
        vector("old_legacy", "operator", session.operatorId, session.id)
        vector("old_linked", "operator", session.operatorId, "${session.id}:epoch0:1-2", root, "星砂档案 OLD_MEMORY")
        vector("keep_collision", "knowledge_base", "keep_book", session.id)
        vector("keep_other_chat", "operator", session.operatorId, other.id)
        val opBefore = repo.getOperator(session.operatorId)
        PrivateChatHistory(repo, settings).clear(session.id)
        assertEquals(0L, repo.countMessages(session.id))
        assertEquals("KEEP_MESSAGE", repo.getMessagesSync(other.id).single().content)
        assertEquals("KEEP_GROUP", repo.getMessagesSync(group.id).single().content)
        assertNull(repo.getShortTermMemory(session.id))
        assertTrue(repo.getChatArchives(session.id).isEmpty())
        assertTrue(repo.getChatHistorySegments(session.id).isEmpty())
        assertEquals("", repo.getSession(session.id)?.lastMessage)
        assertEquals(0, repo.getSession(session.id)?.unreadCount)
        assertEquals(opBefore, repo.getOperator(session.operatorId))
        assertEquals("KEEP_BOOK", repo.knowledgeBases.getAll().single().name)
        assertEquals(listOf("keep_other_chat"), vectors.listMemories("operator", session.operatorId).map { it.id })
        assertEquals(listOf("keep_collision"), vectors.listMemories("knowledge_base", "keep_book").map { it.id })
        val items = repo.memoryV2.getAllMemoryItems()
        assertFalse(items.any { it.id == root })
        assertEquals("archived", items.single { it.id == child }.status)
        assertEquals("active", items.single { it.id == keep }.status)
        val impressions = ImpressionRepository(db)
        assertEquals("rejected", impressions.getById(oldImpression)?.status)
        assertEquals("rejected", impressions.getById(derivedImpression)?.status)
        assertTrue(db.impressionsQueries.historyForImpression(oldImpression).executeAsList().any { it.action == "chat_history_cleared" })
        assertEquals(0L, db.impressionEvidenceQueries.countForImpression(oldImpression).executeAsOne())
        assertEquals("active", impressions.getById(keepImpression)?.status)
        assertEquals("active", impressions.getById(unrelatedImpression)?.status)
        assertNull(settings.getPrivateTurnState(session.id))
        assertEquals("", settings.getString("archive_note_${session.id}", ""))
        assertEquals("", settings.getPendingPrivateModeTransition(session.id))
        assertEquals(0, settings.getSessionMessageCounter(session.id))
        assertEquals(0L, settings.getSummaryCursor(session.id))
        assertEquals(0L, settings.getMemoryExtractionCursor(session.id))
        assertTrue(settings.getMemoryTimelineEpoch(session.id) > 0)
        PrivateChatHistory(repo, settings).clear(session.id) // Idempotent, no synthetic system message.
        assertEquals(0L, repo.countMessages(session.id))
    }

    @Test fun fullProductionRequestsExcludeDeletedCanariesAcrossBothEnginesAndAllModes() = environment {
        val session = seed()
        repo.sendMessage(session.id, ChatMessage(1, session.id, senderName = "用户", content = "星砂档案 OLD_MESSAGE", isMe = true, timestamp = now))
        memory(session.id, "OLD_MEMORY")
        val evidence = memory(session.id, "OLD_IMPRESSION_EVIDENCE")
        impression(evidence, "OLD_IMPRESSION")
        repo.saveMemory(Memory(sessionId = session.id, operatorId = session.operatorId, type = MemoryType.SHORT_TERM, content = "OLD_SUMMARY", createdAt = now))
        settings.putPrivateTurnState(session.id, PrivateTurnState(currentTopic = "OLD_TOPIC", location = "OLD_LOCATION"))
        settings.putString("archive_note_${session.id}", "OLD_NOTE")
        val book = "clear_keep_book"
        repo.knowledgeBases.save(KnowledgeBase(book, "测试知识", "星砂档案 KEEP_KNOWLEDGE", createdAt = now, updatedAt = now),
            listOf(KnowledgeBaseChunk("clear_chunk", book, 0, content = "星砂档案 KEEP_KNOWLEDGE", sourceHeading = "星砂档案", userKeywords = "星砂档案", createdAt = now, updatedAt = now)))
        repo.knowledgeBases.replaceAssignments(session.operatorId, listOf(OperatorKnowledgeBaseAssignment(session.operatorId, book)))
        val wiring = PrivatePromptWiring(repo, wrapper, settings)
        assertEquals(1, wiring.knowledgeBase.indexBook(book).succeeded)
        fun body(messages: List<AiMessage>) = messages.joinToString("\n") { it.content }
        val before = body(wiring.debugBuildPrompt(session, "星砂档案"))
        for (marker in listOf("OLD_MESSAGE", "OLD_SUMMARY", "OLD_TOPIC", "OLD_NOTE", "OLD_IMPRESSION")) assertTrue(marker in before, marker)
        PrivateChatHistory(repo, settings).clear(session.id)
        // New wiring simulates a subsequent launch, using the same persisted database/settings.
        val reopened = PrivatePromptWiring(ChatRepository(wrapper, settings), wrapper, settings)
        for (v2 in listOf(false, true)) for (mode in listOf("online", "offline", "director")) {
            settings.promptEngineV2Enabled = v2
            val request = body(reopened.debugBuildPrompt(session.copy(mode = mode), "星砂档案"))
            assertFalse("OLD_" in request, "$v2/$mode")
            assertTrue("KEEP_KNOWLEDGE" in request, "$v2/$mode knowledge")
            assertTrue("保留人设" in request)
        }
    }

    @Test fun rejectsGroupsAndMissingSessionsWithoutChangingTheirData() = environment {
        val session = seed().copy(id = "group_private_guard", members = "qa_clear,other")
        repo.sessions.insertSession(session)
        repo.sendMessage(session.id, ChatMessage(1, session.id, senderName = "用户", content = "KEEP", isMe = true, timestamp = now))
        assertFailsWith<IllegalArgumentException> { PrivateChatHistory(repo, settings).clear(session.id) }
        assertFailsWith<IllegalArgumentException> { PrivateChatHistory(repo, settings).clear("missing") }
        assertEquals(1L, repo.countMessages(session.id))
        assertEquals(0L, settings.getMemoryTimelineEpoch(session.id))
    }

    @Test fun transactionFailureRollsBackMessageMemoryAndImpressionChanges() = environment {
        val session = seed()
        repo.sendMessage(session.id, ChatMessage(1, session.id, senderName = "用户", content = "KEEP", isMe = true, timestamp = now))
        val root = memory(session.id, "KEEP_ON_FAILURE")
        val impression = impression(root, "KEEP_IMPRESSION")
        settings.putPrivateTurnState(session.id, PrivateTurnState(currentTopic = "KEEP_TOPIC"))
        driver.execute(null, "CREATE TRIGGER fail_private_clear BEFORE DELETE ON chat_messages BEGIN SELECT RAISE(ABORT, 'synthetic'); END", 0)
        assertNotNull(runCatching { PrivateChatHistory(repo, settings).clear(session.id) }.exceptionOrNull())
        assertEquals(1L, repo.countMessages(session.id))
        assertEquals("active", repo.memoryV2.getAllMemoryItems().single().status)
        assertEquals("active", ImpressionRepository(db).getById(impression)?.status)
        assertEquals("KEEP_TOPIC", settings.getPrivateTurnState(session.id)?.currentTopic)
        assertEquals(0L, settings.getSessionRestartAt(session.id))
    }

    @Test fun delayedDerivedCommitCannotRepopulateAClearedTimeline() = environment {
        val session = seed()
        val epoch = settings.getMemoryTimelineEpoch(session.id)
        PrivateChatHistory(repo, settings).clear(session.id)
        val stale = ConversationTimeline.ifCurrent(settings, session.id, epoch) { memory(session.id, "STALE") }
        assertNull(stale)
        assertTrue(repo.memoryV2.getAllMemoryItems().isEmpty())
        assertNotNull(ConversationTimeline.ifCurrent(settings, session.id, settings.getMemoryTimelineEpoch(session.id)) { memory(session.id, "NEW") })
        assertEquals(1, repo.memoryV2.getAllMemoryItems().size)
    }
    @Test fun promotionFinishingAfterClearCannotRecreateDeletedMemories() = environment {
        val session = seed()
        val parents = (1..3).map { index -> repo.memoryV2.insertMemoryItem(MemoryItem(
            ownerType = "operator", ownerId = session.operatorId, sessionId = session.id,
            memoryLevel = MemoryLevel.L1, memoryType = "preference_expression", sourceKind = MemorySourceKind.PRIVATE_CHAT,
            sourceRefId = "${session.id}:epoch0:$index", content = "OLD_PARENT_$index 柠檬茶", privacy = "private",
            topicKey = "fact:positive:user|prefer|柠檬茶", importance = 90, createdAt = now, updatedAt = now)) }
        val pipeline = com.rhodes.privatechat.shared.domain.memory.MemoryV2Pipeline(repo, settings,
            com.rhodes.privatechat.shared.network.AIService(), userNicknameProvider = { "合成用户" })
        var requested = false
        pipeline.maybePromotePrivateMemory(session.operatorId, session.id, 3, 3) { _, _ ->
            requested = true
            PrivateChatHistory(repo, settings).clear(session.id)
            """[{"type":"preference_expression","content":"STALE_DERIVED 柠檬茶","evidence_ids":[${parents.joinToString(",")}]}]"""
        }
        assertTrue(requested)
        assertTrue(repo.memoryV2.getAllMemoryItems().isEmpty())
    }

    @Test fun prefetchedDeletedMessagesCannotBecomeANewExtractionWindow() = environment {
        val session = seed()
        val old = ChatMessage(1, session.id, senderName = "用户", content = "我养了一只叫星砂的猫", isMe = true,
            timestamp = now + 3_600_000L) // A future device timestamp cannot defeat clearing.
        repo.sendMessage(session.id, old)
        PrivateChatHistory(repo, settings).clear(session.id)
        val pipeline = com.rhodes.privatechat.shared.domain.memory.MemoryV2Pipeline(repo, settings,
            com.rhodes.privatechat.shared.network.AIService(), userNicknameProvider = { "合成用户" })
        assertFalse(pipeline.ingestPrivateChat(session.id, session.operatorId, session.operatorName, listOf(old), 1))
        assertTrue(repo.memoryV2.claimPendingSources(now + 10_000L, 10).isEmpty())
        assertTrue(repo.memoryV2.getAllMemoryItems().isEmpty())
    }

    @Test fun importedMemoryWindowFiltersBeforeLimitAndBoundsRetryEvidence() = environment {
        val session = seed()
        val types = listOf("text", "system", "send_failed", "gift_reply_failed", "text", "system", "ai_json", "text")
        types.forEachIndexed { index, type ->
            repo.messages.restoreMessage(ChatMessage(index + 1L, session.id, senderName = "合成用户",
                content = "item-$index", type = type, isMe = type != "ai_json", timestamp = now + index))
        }
        suspend fun window(cursor: Long, end: Long = Long.MAX_VALUE) =
            repo.messages.getMemoryWindow(session.id, cursor, now + 1L, 2L, end).map { it.id }
        assertEquals(listOf(5L, 7L), window(0))
        assertEquals(listOf(5L), window(0, 6))
        assertEquals(listOf(8L), window(7))
        assertTrue(window(8).isEmpty())
        assertEquals(8, repo.getMessagesAfterCursor(session.id, 0, 0, 10).size)
    }

    @Test fun retryWindowRespectsBackoffLeaseAndStaleWorkerAcrossChatKinds() = environment {
        val session = seed()
        for (kind in listOf(MemorySourceKind.PRIVATE_CHAT, MemorySourceKind.GROUP_CHAT)) {
            val group = kind == MemorySourceKind.GROUP_CHAT
            val timeline = if (group) "group_retry" else session.id
            val id = repo.insertMemorySource(MemorySourceItem(sourceKind = kind,
                ownerType = if (group) "group" else "operator", ownerId = if (group) timeline else session.operatorId,
                sourceRefId = "$timeline:epoch0:1-2", contentText = "SYNTHETIC", timestamp = now, createdAt = now))
            val first = assertNotNull(repo.claimMemorySource(id, now))
            repo.retryMemorySource(id, first, now + 10000, "offline")
            assertTrue(repo.memoryV2.claimPendingSources(now + 9999, 1).isEmpty())
            val (retry, second) = repo.memoryV2.claimPendingSources(now + 10000, 1, leaseMs = 100).single()
            assertEquals(id, retry.id)
            assertEquals(1, retry.retryCount)
            assertTrue(repo.memoryV2.claimPendingSources(now + 10099, 1).isEmpty())
            val (resumed, third) = repo.memoryV2.claimPendingSources(now + 10100, 1).single()
            assertEquals(1, resumed.retryCount)
            assertNotEquals(second, third)
            repo.completeMemorySource(id, second)
            repo.retryMemorySource(id, second, now, "stale")
            assertFalse(repo.memoryV2.isMemorySourceFinished(id))
            repo.completeMemorySource(id, third)
            assertTrue(repo.memoryV2.isMemorySourceFinished(id))
            assertTrue(repo.memoryV2.claimPendingSources(now + 1000000, 1).isEmpty())
        }
    }

    @Test fun queuedOldEpochIsRejectedEvenWhenItsTimestampIsNewerThanClear() = environment {
        val session = seed()
        PrivateChatHistory(repo, settings).clear(session.id)
        val source = repo.insertMemorySource(MemorySourceItem(sourceKind = MemorySourceKind.PRIVATE_CHAT,
            ownerType = "operator", ownerId = session.operatorId, sourceRefId = "${session.id}:epoch0:1-2",
            contentText = "STALE_QUEUE", timestamp = now + 3_600_000L, createdAt = now + 3_600_000L))
        val pipeline = com.rhodes.privatechat.shared.domain.memory.MemoryV2Pipeline(repo, settings,
            com.rhodes.privatechat.shared.network.AIService(), userNicknameProvider = { "合成用户" })
        assertEquals(0, pipeline.retryPendingSources())
        assertEquals("skipped", db.memorySourceQueueQueries.getMemorySourceStatus(source).executeAsOne().status)
        assertTrue(repo.memoryV2.getAllMemoryItems().isEmpty())
    }

}
