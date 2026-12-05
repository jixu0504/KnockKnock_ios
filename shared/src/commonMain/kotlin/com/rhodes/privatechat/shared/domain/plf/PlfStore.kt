package com.rhodes.privatechat.shared.domain.plf

/**
 * PLF 存储窄接口。
 *
 * 存在的理由：
 * 1. 入库/重建/检索全部只依赖这 10 个操作，业务逻辑可以脱离 SQLDelight 单测（[PlfMemoryStore]）；
 * 2. 生产实现 [PlfSqlStore] 只负责 SQL 映射，数据库迁移/索引改动不会扩散到算法层；
 * 3. 后续接入 iCloud 同步/备份时，只需实现同一接口。
 *
 * 线程模型：**全部同步**。调用方（Bridge/设置页）负责切后台调度 ——
 * 与 `ImpressionRepository` 的 suspend 风格不同，PLF 的操作是纯本机小批量（几十~几百行）。
 */
interface PlfStore {

    fun <T> transaction(block: () -> T): T

    // ---------------- 样本 ----------------

    /** 未删除样本，按 id 升序。 */
    fun samples(ownerId: String): List<PlfSample>

    fun findSampleByText(ownerId: String, text: String): PlfSample?

    fun insertSample(
        ownerId: String,
        text: String,
        contexts: Set<String>,
        provenance: String,
        confirmed: Boolean,
        createdAt: Long,
    ): Long

    fun updateSampleContexts(sampleId: Long, contexts: Set<String>)

    fun softDeleteSample(ownerId: String, sampleId: Long)

    // ---------------- 特征 ----------------

    fun features(ownerId: String): List<PlfFeatureRecord>

    fun featureByKey(ownerId: String, featureKey: String): PlfFeatureRecord?

    /** 按 (ownerId, featureKey) 覆盖写；返回落库行 id。 */
    fun upsertFeature(record: PlfFeatureRecord): Long

    /** 删除该 owner 下不在 [keepKeys] 里的特征（重建用；保留人工裁决）。 */
    fun deleteFeaturesExcept(ownerId: String, keepKeys: Set<String>)

    /** 删除单条特征及其证据（设置页「纠错/删除」）。 */
    fun deleteFeature(ownerId: String, featureKey: String)

    // ---------------- 证据 ----------------

    /**
     * 重建证据：先删掉该 owner 下「不属于 [keepFeatureKeys]」的特征的证据，再插入 [rows]。
     * rows 的 featureKey 解析不到特征时静默丢弃（避免悬空证据）。
     */
    fun replaceEvidence(ownerId: String, rows: List<PlfEvidenceWrite>, keepFeatureKeys: Set<String>)

    /** join 出 featureKey 的完整证据链（设置页「展开看证据」/单测追溯）。 */
    fun evidence(ownerId: String): List<PlfEvidenceRecord>

    fun countEvidence(ownerId: String): Int

    // ---------------- 反馈 ----------------

    fun insertFeedback(feedback: PlfFeedbackWrite): Long

    fun feedback(ownerId: String): List<PlfFeedbackRecord>

    fun countFeedback(ownerId: String, kind: String): Int
}

/** CSV 与 Set 的互转（contexts / contextTags 列口径）。 */
object PlfCsv {
    fun toCsv(values: Set<String>): String =
        values.filter { it.isNotBlank() }.joinToString(",")

    fun toSet(csv: String): Set<String> =
        if (csv.isBlank()) emptySet() else csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

/**
 * 测试/预览用内存实现（commonTest 里也用它，不需要 SQLite 驱动就能跑完整流程）。
 * 生产不要用：它的「事务」只是直通，失败不会回滚。
 */
class PlfMemoryStore : PlfStore {

    private var nextSampleId = 1L
    private var nextFeatureId = 1L
    private var nextEvidenceId = 1L
    private var nextFeedbackId = 1L

    private val sampleRows = mutableListOf<PlfSample>()
    private val featureRows = mutableListOf<PlfFeatureRecord>()
    private val evidenceRows = mutableListOf<PlfEvidenceRecord>()
    private val feedbackRows = mutableListOf<PlfFeedbackRecord>()

    override fun <T> transaction(block: () -> T): T = block()

    override fun samples(ownerId: String): List<PlfSample> =
        sampleRows.filter { it.ownerId == ownerId && !it.deleted }.sortedBy { it.id }

    override fun findSampleByText(ownerId: String, text: String): PlfSample? =
        sampleRows.firstOrNull { it.ownerId == ownerId && !it.deleted && it.text == text }

    override fun insertSample(
        ownerId: String,
        text: String,
        contexts: Set<String>,
        provenance: String,
        confirmed: Boolean,
        createdAt: Long,
    ): Long {
        val id = nextSampleId++
        sampleRows += PlfSample(
            id = id,
            ownerId = ownerId,
            text = text,
            contexts = contexts,
            provenance = provenance,
            confirmed = confirmed,
            createdAt = createdAt,
        )
        return id
    }

    override fun updateSampleContexts(sampleId: Long, contexts: Set<String>) {
        val idx = sampleRows.indexOfFirst { it.id == sampleId }
        if (idx >= 0) sampleRows[idx] = sampleRows[idx].copy(contexts = contexts)
    }

    override fun softDeleteSample(ownerId: String, sampleId: Long) {
        val idx = sampleRows.indexOfFirst { it.id == sampleId && it.ownerId == ownerId }
        if (idx >= 0) sampleRows[idx] = sampleRows[idx].copy(deleted = true)
    }

    override fun features(ownerId: String): List<PlfFeatureRecord> =
        featureRows.filter { it.ownerId == ownerId }.sortedBy { it.id }

    override fun featureByKey(ownerId: String, featureKey: String): PlfFeatureRecord? =
        featureRows.firstOrNull { it.ownerId == ownerId && it.featureKey == featureKey }

    override fun upsertFeature(record: PlfFeatureRecord): Long {
        val idx = featureRows.indexOfFirst { it.ownerId == record.ownerId && it.featureKey == record.featureKey }
        return if (idx < 0) {
            val id = nextFeatureId++
            featureRows += record.copy(id = id)
            id
        } else {
            val id = featureRows[idx].id
            featureRows[idx] = record.copy(id = id)
            id
        }
    }

    override fun deleteFeaturesExcept(ownerId: String, keepKeys: Set<String>) {
        featureRows.removeAll { it.ownerId == ownerId && it.featureKey !in keepKeys }
    }

    override fun deleteFeature(ownerId: String, featureKey: String) {
        val target = featureRows.firstOrNull { it.ownerId == ownerId && it.featureKey == featureKey } ?: return
        featureRows.remove(target)
        evidenceRows.removeAll { it.featureId == target.id }
    }

    override fun replaceEvidence(
        ownerId: String,
        rows: List<PlfEvidenceWrite>,
        keepFeatureKeys: Set<String>,
    ) {
        val ownerIds = featureRows.filter { it.ownerId == ownerId }.map { it.id }.toSet()
        val keepIds = featureRows
            .filter { it.ownerId == ownerId && it.featureKey in keepFeatureKeys }
            .map { it.id }
            .toSet()
        evidenceRows.removeAll { it.featureId in ownerIds && it.featureId !in keepIds }
        val byKey = featureRows.filter { it.ownerId == ownerId }.associateBy { it.featureKey }
        rows.forEach { row ->
            val feature = byKey[row.featureKey] ?: return@forEach
            evidenceRows += PlfEvidenceRecord(
                id = nextEvidenceId++,
                featureId = feature.id,
                featureKey = feature.featureKey,
                sampleId = row.sampleId,
                excerpt = row.excerpt,
                contextTag = row.contextTag,
                observedAt = row.observedAt,
            )
        }
    }

    override fun evidence(ownerId: String): List<PlfEvidenceRecord> {
        val featureIds = featureRows.filter { it.ownerId == ownerId }.map { it.id }.toSet()
        return evidenceRows.filter { it.featureId in featureIds }
            .sortedWith(compareBy({ it.featureKey }, { it.id }))
    }

    override fun countEvidence(ownerId: String): Int = evidence(ownerId).size

    override fun insertFeedback(feedback: PlfFeedbackWrite): Long {
        val id = nextFeedbackId++
        feedbackRows += PlfFeedbackRecord(
            id = id,
            ownerId = feedback.ownerId,
            featureKey = feedback.featureKey,
            kind = feedback.kind,
            surface = feedback.surface,
            beforeText = feedback.beforeText,
            afterText = feedback.afterText,
            payload = feedback.payload,
            createdAt = feedback.createdAt,
        )
        return id
    }

    override fun feedback(ownerId: String): List<PlfFeedbackRecord> =
        feedbackRows.filter { it.ownerId == ownerId }.sortedByDescending { it.id }

    override fun countFeedback(ownerId: String, kind: String): Int =
        feedbackRows.count { it.ownerId == ownerId && it.kind == kind }
}