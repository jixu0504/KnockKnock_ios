package com.rhodes.privatechat.shared.domain.plf

import kotlinx.datetime.Clock

/**
 * 画像重建（任务书 §5 增量学习 + 设计文档 §Phase 4）。
 *
 * `rebuild(ownerId)` 是**幂等**的：同样的样本 + 同样的 nowMs，跑两次得到同样的特征集合、
 * 同样的置信度与状态、同样条数的证据（特征 id / 证据 id 可能变化，语义不变）。
 *
 * 人工裁决保护（不在重建中丢失）：
 * - `origin = explicit_user`：用户明确要求（「我说话就这样」「不要写这种」）；
 * - `status = rejected`：用户否定的特征；
 * - 冷启动自动预设 / 人设推断（`valueJson.extra.source` 命中 [PlfSourceWeight.STICKY_SOURCES]）；
 * 这些不重算、不删除，其证据也保留。
 *
 * 来源权重（task-37）：统计特征的置信度会乘上「贡献样本 provenance 权重」的最大值
 * （explicit 1.0 / builtin 0.9 / user_import 0.8 / inferred 0.5）。
 */
class PlfRebuilder(
    private val store: PlfStore,
    private val extractor: PlfFeatureExtractor = PlfFeatureExtractor(),
    private val confidence: PlfConfidence = PlfConfidence(),
    private val evidenceIndex: PlfEvidenceIndex = PlfEvidenceIndex(store),
) {

    fun rebuild(ownerId: String, nowMs: Long = Clock.System.now().toEpochMilliseconds()): PlfRebuildResult {
        val samples = store.samples(ownerId)
        val existing = store.features(ownerId)
        val preserved = existing.filter { PlfSourceWeight.isSticky(it) }
        val preservedKeys = preserved.map { it.featureKey }.toSet()
        val explicitDisliked = preserved
            .filter { it.category == PlfCategory.NEGATIVE && it.featureKey.startsWith(PlfFeatureKeys.EXPLICIT_NEGATIVE_PREFIX) }
            .map { it.featureKey.removePrefix(PlfFeatureKeys.EXPLICIT_NEGATIVE_PREFIX) }
            .filter { it.isNotBlank() }
            .toSet()

        // 来源权重：同一特征由多条样本支撑时取最可信来源（builtin 0.9 > user_import 0.8 …）
        val weightBySampleId = samples.associate { it.id to PlfSourceWeight.ofProvenance(it.provenance) }

        val extraction = extractor.extract(
            ownerId = ownerId,
            samples = samples,
            // 已入库的情境标签（含 scene:story / scene:unknown 这类显式场景）必须原样保留；
            // 只有缺 scene 标签的老数据才在下面补自动判定。
            contextsBySample = samples.associate { it.id to it.contexts },
            nowMs = nowMs,
            explicitDislikedTerms = explicitDisliked,
        )

        store.transaction {
            // 1) 情境标签回写（重建后设置页看到的就是最新分类；值没变则不写，减少 IO）
            samples.forEach { sample ->
                val newContexts = extraction.sampleContexts[sample.id] ?: return@forEach
                // 老库样本没有 scene:* 标签（task-37 之前入库）：重建时补一次自动判定，
                // 否则「未知场景」老数据会永远豁免场景隔离。
                val withScene = if (PlfScene.tagsOf(newContexts).isEmpty()) {
                    newContexts + PlfScene.tag(PlfScene.classify(sample.text))
                } else {
                    newContexts
                }
                if (withScene != sample.contexts) store.updateSampleContexts(sample.id, withScene)
            }

            // 2) 特征：非人工裁决的全部重算
            val toWrite = extraction.features.filter { it.featureKey !in preservedKeys }
            toWrite.forEach { draft ->
                val previous = existing.firstOrNull { it.featureKey == draft.featureKey }
                val sourceWeight = draft.evidence
                    .mapNotNull { weightBySampleId[it.sampleId] }
                    .maxOrNull()
                    ?: PlfSourceWeight.EXPLICIT_USER
                val result = confidence.evaluate(
                    occurrenceCount = draft.occurrenceCount,
                    sampleCount = draft.sampleCount,
                    contexts = draft.contexts,
                    lastObservedAt = draft.lastObservedAt,
                    nowMs = nowMs,
                    origin = draft.origin,
                    previousStatus = previous?.status,
                    sourceWeight = sourceWeight,
                )
                store.upsertFeature(
                    PlfFeatureRecord(
                        id = previous?.id ?: 0L,
                        ownerId = ownerId,
                        featureKey = draft.featureKey,
                        category = draft.category,
                        name = draft.name,
                        value = draft.value,
                        occurrenceCount = draft.occurrenceCount,
                        sampleCount = draft.sampleCount,
                        contexts = draft.contexts,
                        origin = draft.origin,
                        confidence = result.confidence,
                        status = result.status,
                        firstSeenAt = previous?.firstSeenAt ?: draft.firstSeenAt,
                        lastObservedAt = draft.lastObservedAt,
                        updatedAt = nowMs,
                    ),
                )
            }
            val keepKeys = preservedKeys + toWrite.map { it.featureKey }
            store.deleteFeaturesExcept(ownerId, keepKeys)

            // 3) 证据：非人工裁决特征整批重写
            evidenceIndex.write(ownerId, toWrite, preservedKeys, nowMs)
        }

        val features = store.features(ownerId)
        val contextCounts = features.flatMap { it.contexts }
            .groupingBy { it }
            .eachCount()
        return PlfRebuildResult(
            ownerId = ownerId,
            sampleCount = samples.size,
            featureCount = features.size,
            stableCount = features.count { it.status == PlfStatus.STABLE },
            evidenceCount = store.countEvidence(ownerId),
            contextCounts = contextCounts,
        )
    }

    /**
     * 用户明确否定（任务书 §5：明确用户要求优先于统计推断）。
     * 写入 `negative.explicit.<term>`（origin=explicit_user, status=stable, 不衰减），
     * 重建后同时派生 `lexical.disliked.<term>`，检索时进入「负向约束（全量、强制）」。
     */
    fun addExplicitNegative(
        ownerId: String,
        terms: List<String>,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        rebuild: Boolean = true,
    ): List<String> {
        val keys = mutableListOf<String>()
        store.transaction {
            terms.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { term ->
                val key = PlfFeatureKeys.explicitNegative(term)
                val feature = confidence.explicitNegativeFeature(
                    ownerId = ownerId,
                    featureKey = key,
                    name = "不要用「$term」",
                    nowMs = nowMs,
                    value = PlfFeatureValue(1.0, count = 1, samples = 1, extra = mapOf("term" to term)),
                )
                store.upsertFeature(feature)
                keys += key
            }
        }
        if (rebuild && keys.isNotEmpty()) rebuild(ownerId, nowMs)
        return keys
    }

    /** 撤销一条明确否定（只删 explicit 负向，不动样本）。 */
    fun removeExplicitNegative(ownerId: String, term: String, nowMs: Long = 0L): Boolean {
        val key = PlfFeatureKeys.explicitNegative(term.trim())
        val existing = store.featureByKey(ownerId, key) ?: return false
        store.deleteFeature(ownerId, existing.featureKey)
        return true
    }

    /** 用户否定某条统计特征（不删除，标记 rejected；重建不复活）。 */
    fun rejectFeature(ownerId: String, featureKey: String, nowMs: Long = 0L): Boolean {
        val existing = store.featureByKey(ownerId, featureKey) ?: return false
        store.upsertFeature(existing.copy(status = PlfStatus.REJECTED, confidence = 0.0, updatedAt = nowMs))
        return true
    }

    /** 撤销否定（回到下一次重建的统计口径）。 */
    fun unrejectFeature(ownerId: String, featureKey: String, nowMs: Long = 0L): Boolean {
        val existing = store.featureByKey(ownerId, featureKey) ?: return false
        store.upsertFeature(existing.copy(status = PlfStatus.OBSERVED, updatedAt = nowMs))
        return true
    }
}