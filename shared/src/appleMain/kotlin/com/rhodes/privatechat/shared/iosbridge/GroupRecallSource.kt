package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.domain.chat.group.GroupContextSource
import com.rhodes.privatechat.shared.domain.chat.group.GroupOptionalContext
import com.rhodes.privatechat.shared.knowledge.KnowledgeBaseContextBuilder
import com.rhodes.privatechat.shared.knowledge.KnowledgeBaseRecallPolicy
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.model.OperatorKnowledgeBaseAssignment
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.rhodes.privatechat.shared.vector.LocalVectorStoreGateway
import com.rhodes.privatechat.shared.vector.MemoryVectorService
import kotlinx.datetime.Clock

internal class GroupRecallSource(
    private val repo: ChatRepository,
    wrapper: DatabaseWrapper,
    private val settings: SettingsRepository,
) : GroupContextSource {
    private val vectors = MemoryVectorService(settings, LocalVectorStoreGateway(wrapper))
    private val knowledge = KnowledgeBaseContextBuilder(repo.knowledgeBases, vectors)

    private fun principal(groupId: String) = "group-knowledge:$groupId"

    private suspend fun isOrdinaryGroup(id: String): Boolean =
        id.startsWith("group_") && repo.getSession(id)?.operatorId == id

    suspend fun bookIds(groupId: String): List<String> =
        if (!isOrdinaryGroup(groupId)) emptyList() else repo.knowledgeBases.getAssignments(principal(groupId))
            .filter { it.enabled }.map { it.knowledgeBaseId }

    suspend fun saveBooks(groupId: String, bookIds: List<String>): Boolean {
        if (!isOrdinaryGroup(groupId)) return false
        val allowed = repo.knowledgeBases.getAll().mapTo(mutableSetOf()) { it.id }
        val selected = bookIds.distinct()
        if (selected.size > 12 || !allowed.containsAll(selected)) return false
        repo.knowledgeBases.replaceAssignments(principal(groupId), selected.mapIndexed { order, id ->
            OperatorKnowledgeBaseAssignment(principal(groupId), id, sortOrder = order)
        })
        return true
    }

    override suspend fun scopedBlock(
        groupId: String,
        block: GroupOptionalContext,
        requestText: String,
        members: List<Operator>,
        groupPlotSummary: String,
        groupSummary: String,
    ): String {
        if (block !in setOf(GroupOptionalContext.GROUP_MEMORY, GroupOptionalContext.KNOWLEDGE_BINDINGS,
            GroupOptionalContext.KNOWLEDGE_RECALL) || !isOrdinaryGroup(groupId)) return ""
        if (block == GroupOptionalContext.GROUP_MEMORY) return memory(groupId, requestText)
        if (!settings.isKnowledgeBaseEnabled("group_chat")) return ""
        val ids = bookIds(groupId).filter { settings.isKnowledgeBaseEnabledForBook(it, "group_chat") }.toSet()
        if (ids.isEmpty()) return ""
        if (block == GroupOptionalContext.KNOWLEDGE_BINDINGS) return "bound"
        val recalled = knowledge.forOperatorRecall(
            operatorId = principal(groupId),
            query = requestText,
            maxEntries = 4,
            maxChars = 1400,
            allowedBookIds = ids,
            perBookResults = 10,
            prioritizeGroupTerms = true,
        ).text
        // The builder rechecks database assignments and the index signature. Surface
        // permissions are settings, so discard the assembled block if one changed.
        return recalled.takeIf {
            settings.isKnowledgeBaseEnabled("group_chat") &&
                ids.all { id -> settings.isKnowledgeBaseEnabledForBook(id, "group_chat") }
        }.orEmpty()
    }

    private suspend fun memory(groupId: String, query: String): String {
        if (!settings.memoryV2Enabled || query.isBlank()) return ""
        val now = Clock.System.now().toEpochMilliseconds()
        val candidates = vectors.recall("group", groupId, query, limit = 12, minScore = 0.0, now = now)
        // A long exact phrase can be diluted by the rest of a short chat turn.
        val phrases = query.takeLast(320).split('，', '。', '？', ',', '?', '\n').map { it.trim() }.filter { it.length >= 4 }
        val strong = candidates.filter { it.similarity >= 0.25 }.mapTo(mutableSetOf()) { it.originMemoryId }
        val ids = candidates.mapNotNull { it.originMemoryId.takeIf { id -> id > 0 } }.distinct()
        val active = repo.memoryV2.getActiveMemoryItemsByIds(ids, now).associateBy { it.id }
        val restartAt = settings.getSessionRestartAt(groupId)
        return ids.asSequence().mapNotNull(active::get).filter {
            it.ownerType == "group" && it.ownerId == groupId && it.sessionId == groupId &&
                it.sourceKind == MemorySourceKind.GROUP_CHAT && it.createdAt >= restartAt && it.content.isNotBlank() &&
                (it.id in strong || phrases.any { phrase -> it.content.contains(phrase) })
        }.take(4).joinToString("\n") { "- ${KnowledgeBaseRecallPolicy.escapeReferenceText(it.content.take(200))}" }
    }
}
