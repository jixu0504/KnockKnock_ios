package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.db.Plf_evidence
import com.rhodes.privatechat.shared.db.Plf_feedback
import com.rhodes.privatechat.shared.db.Plf_features
import com.rhodes.privatechat.shared.db.Plf_samples
import com.rhodes.privatechat.shared.db.RhodesDatabase

/**
 * SQLDelight 实现（4 张 plf_* 表，见 PlfSamples.sq / PlfFeatures.sq / PlfEvidence.sq / PlfFeedback.sq）。
 *
 * 注意：SQLite 3.18 无 UPSERT（与 ImpressionRepository 同一口径），特征按
 * (ownerId, featureKey) 先查后写；重建时先把非人工裁决特征整体重算，因此不需要行级 upsert 语义。
 */
class PlfSqlStore(private val db: RhodesDatabase) : PlfStore {

    private val samples get() = db.plfSamplesQueries
    private val features get() = db.plfFeaturesQueries
    private val evidence get() = db.plfEvidenceQueries
    private val feedback get() = db.plfFeedbackQueries

    override fun <T> transaction(block: () -> T): T = db.transactionWithResult { block() }

    // ---------------- 样本 ----------------

    override fun samples(ownerId: String): List<PlfSample> =
        samples.selectSamplesForOwner(ownerId).executeAsList().map { it.toModel() }

    override fun findSampleByText(ownerId: String, text: String): PlfSample? =
        samples.findSampleByText(ownerId, text).executeAsOneOrNull()?.toModel()

    override fun insertSample(
        ownerId: String,
        text: String,
        contexts: Set<String>,
        provenance: String,
        confirmed: Boolean,
        createdAt: Long,
    ): Long {
        // last_insert_rowid() 是连接作用域：插入与读取必须同事务（与 MomentRepository 同口径）。
        return db.transactionWithResult {
            samples.insertSample(
                ownerId = ownerId,
                text = text,
                contextTags = PlfCsv.toCsv(contexts),
                provenance = provenance,
                confirmed = if (confirmed) 1L else 0L,
                createdAt = createdAt,
            )
            samples.lastInsertedSampleId().executeAsOne()
        }
    }

    override fun updateSampleContexts(sampleId: Long, contexts: Set<String>) {
        samples.updateSampleContextTags(PlfCsv.toCsv(contexts), sampleId)
    }

    override fun softDeleteSample(ownerId: String, sampleId: Long) {
        samples.softDeleteSample(sampleId, ownerId)
    }

    private fun Plf_samples.toModel(): PlfSample = PlfSample(
        id = id,
        ownerId = ownerId,
        text = text,
        contexts = PlfCsv.toSet(contextTags),
        provenance = provenance,
        confirmed = confirmed != 0L,
        createdAt = createdAt,
        deleted = deleted != 0L,
    )

    // ---------------- 特征 ----------------

    override fun features(ownerId: String): List<PlfFeatureRecord> =
        features.selectFeaturesForOwner(ownerId).executeAsList().map { it.toModel() }

    override fun featureByKey(ownerId: String, featureKey: String): PlfFeatureRecord? =
        features.selectFeatureByKey(ownerId, featureKey).executeAsOneOrNull()?.toModel()

    override fun upsertFeature(record: PlfFeatureRecord): Long {
        val existing = features.selectFeatureByKey(record.ownerId, record.featureKey).executeAsOneOrNull()
        return if (existing == null) {
            db.transactionWithResult {
                features.insertFeature(
                    ownerId = record.ownerId,
                    featureKey = record.featureKey,
                    category = record.category.key,
                    name = record.name,
                    valueJson = record.value.toJson(),
                    occurrenceCount = record.occurrenceCount.toLong(),
                    sampleCount = record.sampleCount.toLong(),
                    contexts = PlfCsv.toCsv(record.contexts),
                    origin = record.origin.key,
                    confidence = record.confidence,
                    status = record.status.key,
                    firstSeenAt = record.firstSeenAt,
                    lastObservedAt = record.lastObservedAt,
                    updatedAt = record.updatedAt,
                )
                features.lastInsertedFeatureId().executeAsOne()
            }
        } else {
            features.updateFeatureByKey(
                category = record.category.key,
                name = record.name,
                valueJson = record.value.toJson(),
                occurrenceCount = record.occurrenceCount.toLong(),
                sampleCount = record.sampleCount.toLong(),
                contexts = PlfCsv.toCsv(record.contexts),
                origin = record.origin.key,
                confidence = record.confidence,
                status = record.status.key,
                firstSeenAt = record.firstSeenAt,
                lastObservedAt = record.lastObservedAt,
                updatedAt = record.updatedAt,
                ownerId = record.ownerId,
                featureKey = record.featureKey,
            )
            existing.id
        }
    }

    override fun deleteFeature(ownerId: String, featureKey: String) {
        val existing = features.selectFeatureByKey(ownerId, featureKey).executeAsOneOrNull() ?: return
        evidence.deleteEvidenceForFeature(existing.id)
        features.deleteFeatureByKey(ownerId, featureKey)
    }

    override fun deleteFeaturesExcept(ownerId: String, keepKeys: Set<String>) {
        if (keepKeys.isEmpty()) {
            features.deleteFeaturesForOwner(ownerId)
        } else {
            features.deleteFeaturesExceptKeys(ownerId, keepKeys.toList())
        }
    }

    private fun Plf_features.toModel(): PlfFeatureRecord = PlfFeatureRecord(
        id = id,
        ownerId = ownerId,
        featureKey = featureKey,
        category = PlfCategory.fromKey(category),
        name = name,
        value = PlfFeatureValue.parse(valueJson),
        occurrenceCount = occurrenceCount.toInt(),
        sampleCount = sampleCount.toInt(),
        contexts = PlfCsv.toSet(contexts),
        origin = PlfOrigin.fromKey(origin),
        confidence = confidence,
        status = PlfStatus.fromKey(status),
        firstSeenAt = firstSeenAt,
        lastObservedAt = lastObservedAt,
        updatedAt = updatedAt,
    )

    // ---------------- 证据 ----------------

    override fun replaceEvidence(
        ownerId: String,
        rows: List<PlfEvidenceWrite>,
        keepFeatureKeys: Set<String>,
    ) {
        if (keepFeatureKeys.isEmpty()) {
            evidence.deleteAllEvidenceForOwner(ownerId)
        } else {
            evidence.deleteEvidenceForOwnerExceptFeatureKeys(ownerId, keepFeatureKeys.toList())
        }
        val byKey = features.selectFeaturesForOwner(ownerId).executeAsList()
            .associateBy { it.featureKey }
        rows.forEach { row ->
            val feature = byKey[row.featureKey] ?: return@forEach
            evidence.insertEvidence(
                featureId = feature.id,
                sampleId = row.sampleId,
                excerpt = row.excerpt,
                contextTag = row.contextTag,
                observedAt = row.observedAt,
            )
        }
    }

    override fun evidence(ownerId: String): List<PlfEvidenceRecord> {
        val out = mutableListOf<PlfEvidenceRecord>()
        features.selectFeaturesForOwner(ownerId).executeAsList().forEach { feature ->
            evidence.listEvidenceForFeature(feature.id).executeAsList().forEach { row: Plf_evidence ->
                out += PlfEvidenceRecord(
                    id = row.id,
                    featureId = row.featureId,
                    featureKey = feature.featureKey,
                    sampleId = row.sampleId,
                    excerpt = row.excerpt,
                    contextTag = row.contextTag,
                    observedAt = row.observedAt,
                )
            }
        }
        return out.sortedWith(compareBy({ it.featureKey }, { it.id }))
    }

    override fun countEvidence(ownerId: String): Int =
        features.selectFeaturesForOwner(ownerId).executeAsList().sumOf { feature ->
            evidence.countEvidenceForFeature(feature.id).executeAsOne().toInt()
        }

    // ---------------- 反馈 ----------------

    override fun insertFeedback(feedback: PlfFeedbackWrite): Long {
        val queries = this.feedback
        return db.transactionWithResult {
            queries.insertFeedback(
                ownerId = feedback.ownerId,
                featureKey = feedback.featureKey,
                kind = feedback.kind,
                surface = feedback.surface,
                beforeText = feedback.beforeText,
                afterText = feedback.afterText,
                payload = feedback.payload,
                createdAt = feedback.createdAt,
            )
            queries.lastInsertedFeedbackId().executeAsOne()
        }
    }

    override fun feedback(ownerId: String): List<PlfFeedbackRecord> =
        feedback.listFeedbackForOwner(ownerId).executeAsList().map { row: Plf_feedback ->
            PlfFeedbackRecord(
                id = row.id,
                ownerId = row.ownerId,
                featureKey = row.featureKey,
                kind = row.kind,
                surface = row.surface,
                beforeText = row.beforeText,
                afterText = row.afterText,
                payload = row.payload,
                createdAt = row.createdAt,
            )
        }

    override fun countFeedback(ownerId: String, kind: String): Int =
        feedback.countFeedbackByKind(ownerId, kind).executeAsOne().toInt()
}