package com.rhodes.privatechat.shared.domain.plf

/**
 * 证据索引（任务书 §4 Evidence Index）。
 *
 * 每个画像结论都必须能回答：「这条结论是从哪条样本、哪一段原文看出来的？」
 * 写入时机：重建画像时与特征同批写；读取时机：设置页「展开看证据」/ 单测追溯。
 * 约束：excerpt ≤ 40 字（[PlfText.excerptOf] 统一裁剪，保留原始标点与 emoji 形态）。
 */
class PlfEvidenceIndex(private val store: PlfStore) {

    /** 完整证据链（join 出 featureKey）。 */
    fun trail(ownerId: String): List<PlfEvidenceRecord> = store.evidence(ownerId)

    fun forFeature(ownerId: String, featureKey: String): List<PlfEvidenceRecord> =
        store.evidence(ownerId).filter { it.featureKey == featureKey }

    fun count(ownerId: String): Int = store.countEvidence(ownerId)

    /**
     * 健全性检查：哪些特征**没有**证据。
     * 允许没有证据的两类：
     * - `origin = explicit_user`：用户明确要求本身即为证据；
     * - `occurrenceCount = 0`：0 次命中的统计值（如「疑问句占比 0%」）没有可回溯片段。
     * 其余特征缺证据属于缺陷（说明提取器忘了挂 excerpt）。
     */
    fun featureKeysWithoutEvidence(ownerId: String): List<String> {
        val withEvidence = store.evidence(ownerId).map { it.featureKey }.toSet()
        return store.features(ownerId)
            .filter {
                it.origin != PlfOrigin.EXPLICIT_USER &&
                    it.occurrenceCount > 0 &&
                    it.featureKey !in withEvidence
            }
            .map { it.featureKey }
    }

    /** 重建时把草稿证据落库（保留 [keepFeatureKeys] 的人工裁决特征证据不动）。 */
    internal fun write(ownerId: String, drafts: List<PlfFeatureDraft>, keepFeatureKeys: Set<String>, nowMs: Long) {
        val rows = drafts.flatMap { draft ->
            draft.evidence.map { hit ->
                PlfEvidenceWrite(
                    ownerId = ownerId,
                    featureKey = draft.featureKey,
                    sampleId = hit.sampleId,
                    excerpt = PlfText.excerptOf(hit.excerpt),
                    contextTag = hit.contextTag,
                    observedAt = nowMs,
                )
            }
        }
        store.replaceEvidence(ownerId, rows, keepFeatureKeys)
    }
}