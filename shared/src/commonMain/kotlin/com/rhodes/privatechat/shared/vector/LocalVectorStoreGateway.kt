package com.rhodes.privatechat.shared.vector

import com.rhodes.privatechat.shared.domain.memory.MemoryVectorFormatter
import kotlinx.datetime.Clock
import com.rhodes.privatechat.shared.knowledge.GroupKnowledgeQuery

import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.DatabaseDispatcher
import com.rhodes.privatechat.shared.db.RhodesDatabase
import kotlinx.serialization.json.Json
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlin.math.sqrt

class LocalVectorStoreGateway(
    private val wrapper: DatabaseWrapper,
) : VectorStoreGateway {
    data class DiagnosticMetrics(
        val candidateCount: Int,
        val decodedCount: Int,
        val decodeFailures: Int,
        val dimensionMismatches: Int,
        val selectedCount: Int,
        val sqlMs: Long,
        val decodeScoreMs: Long,
    )
    private val db: RhodesDatabase get() = wrapper.database
    private data class RawVectorRow(
        val id: String, val ownerType: String, val ownerId: String, val sourceType: String,
        val sourceId: String, val content: String, val importance: Double, val embeddingJson: String,
        val tags: String, val visibility: String, val embeddingSignature: String, val createdAt: Long, val expiresAt: Long,
        val embeddingBlob: ByteArray?, val embeddingDimension: Long, val embeddingDtype: String,
    )

    private fun rawRow(
        id: String, ownerType: String, ownerId: String, sourceType: String, sourceId: String,
        content: String, importance: Double, embeddingJson: String, tags: String, visibility: String,
        embeddingSignature: String, createdAt: Long, expiresAt: Long,
        embeddingBlob: ByteArray?, embeddingDimension: Long, embeddingDtype: String,
    ) = RawVectorRow(
        id, ownerType, ownerId, sourceType, sourceId, content, importance, embeddingJson, tags, visibility,
        embeddingSignature, createdAt, expiresAt, embeddingBlob, embeddingDimension, embeddingDtype,
    )

    /**
     * 新行优先 float32 BLOB；blob 为空（迁移前旧行）回退 embeddingJson。
     * 返回 null 表示两处都存在但都不可用（计入诊断失败数）；emptyList 表示确实没有向量。
     */
    private fun decodeEmbedding(blob: ByteArray?, dimension: Long, dtype: String, embeddingJson: String): List<Double>? {
        if (blob != null && blob.isNotEmpty()) {
            if (dtype != VectorEmbeddingCodec.DTYPE_FLOAT32) return null
            val decoded = VectorEmbeddingCodec.decode(blob) ?: return null
            return decoded.takeIf { VectorEmbeddingCodec.isUsable(it, dimension.toInt()) }
        }
        return if (embeddingJson.isBlank()) emptyList()
        else runCatching { json.decodeFromString<List<Double>>(embeddingJson) }.getOrDefault(emptyList())
    }

    private fun RawVectorRow.decodedEmbedding(): List<Double>? =
        decodeEmbedding(embeddingBlob, embeddingDimension, embeddingDtype, embeddingJson)

    override suspend fun upsert(memory: VectorMemory) = withContext(DatabaseDispatcher.dispatcher) {
        val embedding = memory.embedding
        // 空向量按“无向量”落 NULL，保持旧 JSON '[]' 语义；BLOB 长度由维度推导，二者始终自洽。
        require(embedding.isEmpty() || VectorEmbeddingCodec.isUsable(embedding)) { "向量维度非法或包含非有限值" }
        val blob = if (embedding.isEmpty()) null else VectorEmbeddingCodec.encode(embedding)
        db.transaction {
        val source = if (memory.originMemoryId > 0) db.memoryItemsQueries.getMemoryItemById(memory.originMemoryId).executeAsOneOrNull() else null
        if (memory.originMemoryId > 0) check(source != null && source.status == "active" && source.content == memory.originContent && source.ownerType == memory.ownerType && source.ownerId == memory.ownerId && source.expiresAt == memory.expiresAt && (source.privacy == null || source.privacy == memory.visibility)) { "原记忆已修改、删除或归档，本次索引未覆盖" }
        db.vectorMemoriesQueries.insertVectorMemoryWithBlob(
            id = memory.id,
            ownerType = memory.ownerType,
            ownerId = memory.ownerId,
            sourceType = memory.sourceType,
            sourceId = memory.sourceId,
            content = memory.content,
            importance = memory.importance,
            embeddingJson = "",
            tags = memory.tags,
            visibility = memory.visibility,
            embeddingSignature = memory.embeddingSignature,
            createdAt = memory.createdAt,
            expiresAt = memory.expiresAt,
            embeddingBlob = blob,
            embeddingDimension = embedding.size.toLong(),
            embeddingDtype = VectorEmbeddingCodec.DTYPE_FLOAT32,
        )
        if (source != null) {
            db.memoryItemsQueries.updateMemoryItemVectorId(memory.id, source.updatedAt, source.id)
            db.memorySourceQueueQueries.refreshSourceVectorCompletion(source.sourceKind, source.sourceRefId)
        }
        }
    }

    override suspend fun search(request: VectorSearchRequest): List<VectorMemory> {
        if (request.ownerType == "knowledge_base") return searchWholeKnowledgeBase(request)
        val (rows, now, sourceKinds) = withContext(DatabaseDispatcher.dispatcher) {
            loadCandidates(request)
        }
        // Keep SQLite serialized, but never make message persistence wait for JSON decoding,
        // cosine scoring, or sorting large candidate sets.
        return withContext(kotlinx.coroutines.Dispatchers.Default) {
            scoreCandidates(rows, request, now, sourceKinds)
        }
    }

    /** Scan bounded vector pages, keep only Top-K. Every chapter participates, not just newest rows. */
    private suspend fun searchWholeKnowledgeBase(request: VectorSearchRequest): List<VectorMemory> {
        val now = request.now.takeIf { it > 0 } ?: Clock.System.now().toEpochMilliseconds()
        var cursor = ""
        var top = emptyList<VectorMemory>()
        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val page = withContext(DatabaseDispatcher.dispatcher) {
                db.vectorMemoriesQueries.getKnowledgeVectorPage(request.ownerId, request.embeddingSignature, now, cursor, 128L, ::rawRow).executeAsList()
            }
            if (page.isEmpty()) break
            val ranked = withContext(kotlinx.coroutines.Dispatchers.Default) { scoreCandidates(page, request, now, request.sourceKinds) }
            top = (top + ranked).sortedWith(
                compareByDescending<VectorMemory> { it.lexicalScore }.thenByDescending { it.similarity }
            ).take(request.limit)
            cursor = page.last().id
            if (page.size < 128) break
        }
        return top
    }

    /** Read-only aggregate timing for diagnostics; never returns record IDs, text, or vectors. */
    suspend fun diagnose(request: VectorSearchRequest): DiagnosticMetrics {
        val sqlStarted = kotlin.time.TimeSource.Monotonic.markNow()
        val (rows, now, sourceKinds) = withContext(DatabaseDispatcher.dispatcher) { loadCandidates(request) }
        val sqlMs = sqlStarted.elapsedNow().inWholeMilliseconds
        val scoreStarted = kotlin.time.TimeSource.Monotonic.markNow()
        var decodedCount = 0
        var failures = 0
        var mismatches = 0
        val results = rows.asSequence()
            .filter { request.sourceTypes.isEmpty() || it.sourceType in request.sourceTypes }
            .filter { sourceKinds.isEmpty() || it.tags.split(',').any { kind -> kind in sourceKinds } }
            .filter { request.visibilities.isEmpty() || it.visibility in request.visibilities }
            .filter { request.embeddingSignature.isBlank() || it.embeddingSignature == request.embeddingSignature }
            .filter { it.expiresAt > now }
            .mapNotNull { row ->
                val rowEmbedding = row.decodedEmbedding()
                if (rowEmbedding == null) failures++
                val embedding = rowEmbedding ?: emptyList()
                if (embedding.isNotEmpty()) decodedCount++
                if (request.queryEmbedding.isNotEmpty() && embedding.isNotEmpty() && request.queryEmbedding.size != embedding.size) {
                    mismatches++
                    return@mapNotNull null
                }
                val score = if (request.queryEmbedding.isNotEmpty() && embedding.isNotEmpty()) cosineSimilarity(request.queryEmbedding, embedding)
                else keywordScore(request.query, row.content) + row.importance * 0.05
                score.takeIf { it >= request.minScore }
            }.toList()
        return DiagnosticMetrics(rows.size, decodedCount, failures, mismatches, results.size.coerceAtMost(request.limit), sqlMs, scoreStarted.elapsedNow().inWholeMilliseconds)
    }

    private fun loadCandidates(request: VectorSearchRequest): Triple<List<RawVectorRow>, Long, List<String>> {
        val now = request.now.takeIf { it > 0L } ?: Clock.System.now().toEpochMilliseconds()
        val minCreatedAt = request.minCreatedAt.coerceAtLeast(0L)
        val sourceKinds = request.sourceKinds.distinct()
        require(request.candidateLimit >= 0) { "candidateLimit must not be negative" }
        val perSourceLimit = if (sourceKinds.isEmpty()) request.candidateLimit else {
            ((request.candidateLimit + sourceKinds.size - 1) / sourceKinds.size).coerceAtLeast(1)
        }
        val rows = if (request.candidateSourceType.isNotBlank() && sourceKinds.isNotEmpty()) {
            sourceKinds.flatMap { sourceKind ->
                db.vectorMemoriesQueries.getVectorCandidatesByOwnerAndSourceTypeAndSourceKind(
                    request.ownerType, request.ownerId, request.candidateSourceType, sourceKind, sourceKind,
                    now, minCreatedAt, request.maxCreatedAt, request.minImportance, request.embeddingSignature,
                    if (request.preferRecentCandidates) 1L else 0L,
                    if (request.preferRecentCandidates) 1L else 0L,
                    perSourceLimit.toLong(),
                    mapper = ::rawRow,
                ).executeAsList()
            }
        } else if (request.candidateSourceType.isNotBlank()) {
            db.vectorMemoriesQueries.getVectorCandidatesByOwnerAndSourceType(
                request.ownerType,
                request.ownerId,
                request.candidateSourceType,
                now,
                minCreatedAt,
                request.maxCreatedAt,
                request.minImportance,
                request.embeddingSignature,
                if (request.preferRecentCandidates) 1L else 0L,
                if (request.preferRecentCandidates) 1L else 0L,
                request.candidateLimit.toLong(),
                mapper = ::rawRow,
            ).executeAsList()
        } else if (request.candidateLimit > 0 && sourceKinds.isNotEmpty()) {
            sourceKinds.flatMap { sourceKind ->
                db.vectorMemoriesQueries.getVectorCandidatesByOwnerAndSourceKind(
                    request.ownerType, request.ownerId, sourceKind, sourceKind, now, minCreatedAt,
                    request.minImportance, request.embeddingSignature, perSourceLimit.toLong(),
                    mapper = ::rawRow,
                ).executeAsList()
            }
        } else if (request.candidateLimit > 0) {
            db.vectorMemoriesQueries.getVectorCandidatesByOwner(
                request.ownerType,
                request.ownerId,
                now,
                minCreatedAt,
                request.minImportance,
                request.embeddingSignature,
                request.candidateLimit.toLong(),
                mapper = ::rawRow,
            ).executeAsList()
        } else {
            db.vectorMemoriesQueries.getVectorMemoriesByOwner(request.ownerType, request.ownerId, ::rawRow).executeAsList()
        }
        return Triple(
            rows.distinctBy { it.id }.let { candidates ->
                if (request.candidateLimit > 0) candidates.take(request.candidateLimit) else candidates
            },
            now,
            sourceKinds,
        )
    }

    private fun scoreCandidates(
        rows: List<RawVectorRow>,
        request: VectorSearchRequest,
        now: Long,
        sourceKinds: List<String>,
    ): List<VectorMemory> {
        val filtered = rows
            .asSequence()
            .filter { row -> request.sourceTypes.isEmpty() || row.sourceType in request.sourceTypes }
            .filter { row ->
                sourceKinds.isEmpty() || row.tags.split(',').any { it in sourceKinds }
            }
            .filter { row -> request.visibilities.isEmpty() || row.visibility in request.visibilities }
            .filter { row -> request.embeddingSignature.isBlank() || row.embeddingSignature == request.embeddingSignature }
            .filter { row -> row.expiresAt > now }
            .toList()
        return filtered
            .mapNotNull { row ->
                val embedding = row.decodedEmbedding() ?: emptyList()
                val score = if (request.queryEmbedding.isNotEmpty() && embedding.isNotEmpty() && request.queryEmbedding.size == embedding.size) {
                    cosineSimilarity(request.queryEmbedding, embedding)
                } else if (request.queryEmbedding.isEmpty() || embedding.isEmpty()) {
                    keywordScore(request.query, row.content) + row.importance * 0.05
                } else {
                    return@mapNotNull null
                }
                // Rank before each page is truncated. Keep the original cosine score intact.
                val exact = if (request.prioritizeGroupTerms && request.ownerType == "knowledge_base")
                    GroupKnowledgeQuery.matchLength(request.query, row.content) else 0
                if (exact == 0 && score < request.minScore) return@mapNotNull null
                VectorMemory(
                    id = row.id,
                    ownerType = row.ownerType,
                    ownerId = row.ownerId,
                    sourceType = row.sourceType,
                    sourceId = row.sourceId,
                    content = row.content,
                    importance = row.importance,
                    embedding = embedding,
                    tags = row.tags,
                    visibility = row.visibility,
                    embeddingSignature = row.embeddingSignature,
                    createdAt = row.createdAt,
                    expiresAt = row.expiresAt,
                    similarity = score,
                    lexicalScore = exact.toDouble(),
                    originMemoryId = MemoryVectorFormatter.originMemoryId(row.id),
                ) to score
            }
            .sortedWith(compareByDescending<Pair<VectorMemory, Double>> { it.first.lexicalScore }.thenByDescending { it.second })
            .take(request.limit)
            .map { it.first }
    }

    override suspend fun listMemories(ownerType: String, ownerId: String): List<VectorMemory> = withContext(DatabaseDispatcher.dispatcher) {
        db.vectorMemoriesQueries.getVectorMemoriesByOwner(ownerType, ownerId).executeAsList().map { row ->
            val embedding = decodeEmbedding(row.embeddingBlob, row.embeddingDimension, row.embeddingDtype, row.embeddingJson) ?: emptyList()
            VectorMemory(
                id = row.id,
                ownerType = row.ownerType,
                ownerId = row.ownerId,
                sourceType = row.sourceType,
                sourceId = row.sourceId,
                content = row.content,
                importance = row.importance,
                embedding = embedding,
                tags = row.tags,
                visibility = row.visibility,
                embeddingSignature = row.embeddingSignature,
                createdAt = row.createdAt,
                expiresAt = row.expiresAt,
                originMemoryId = MemoryVectorFormatter.originMemoryId(row.id),
            )
        }
    }

    override suspend fun delete(memoryId: String) {
        // Kotlin 2.3 起禁止用非 Unit 返回类型重写 Unit 接口方法；原表达式体返回 QueryResult<Long>
        // 但经 VectorStoreGateway 接口调用方始终只见到 Unit，改为块体丢弃结果，行为不变。
        withContext(DatabaseDispatcher.dispatcher) {
            db.vectorMemoriesQueries.deleteVectorMemory(memoryId)
        }
    }

    override suspend fun deleteBySource(ownerType: String, ownerId: String, sourceId: String) {
        withContext(DatabaseDispatcher.dispatcher) {
            db.vectorMemoriesQueries.deleteVectorMemoriesBySource(ownerType, ownerId, sourceId)
        }
    }

    override suspend fun clearOwnerMemory(ownerType: String, ownerId: String) {
        withContext(DatabaseDispatcher.dispatcher) {
            db.vectorMemoriesQueries.deleteVectorMemoriesByOwner(ownerType, ownerId)
        }
    }

    override suspend fun clearAllMemories() {
        withContext(DatabaseDispatcher.dispatcher) {
            db.vectorMemoriesQueries.deleteAllVectorMemories()
        }
    }

    private fun keywordScore(query: String, content: String): Double {
        val queryChars = query.toSet()
        if (queryChars.isEmpty()) return 0.0
        return content.count { it in queryChars }.toDouble() / queryChars.size
    }

    private fun cosineSimilarity(a: List<Double>, b: List<Double>): Double {
        if (a.size != b.size) return 0.0
        val size = a.size
        if (size == 0) return 0.0
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        repeat(size) { index ->
            dot += a[index] * b[index]
            normA += a[index] * a[index]
            normB += b[index] * b[index]
        }
        if (normA == 0.0 || normB == 0.0) return 0.0
        return dot / (sqrt(normA) * sqrt(normB))
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
