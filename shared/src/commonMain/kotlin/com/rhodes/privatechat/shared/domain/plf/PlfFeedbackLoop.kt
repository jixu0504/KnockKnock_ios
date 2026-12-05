package com.rhodes.privatechat.shared.domain.plf

import kotlin.math.round

/**
 * Phase 6 反馈闭环（设计文档 §Phase 6 / 任务书 §5）。
 *
 * 只做两件事：
 * 1. 把「用户否掉上一版」落到 `plf_feedback(kind=reject, surface=…)`；
 * 2. **同一特征累计 2 次负向 → confidence × 0.6**（每再累计 2 次再降一档，避免一次误否就归零）。
 *
 * 红线：`origin=explicit_user`（用户明确要求）与 `status=rejected`（人工否决）的置信度**不动**。
 * 本类同步、纯本机；调用方（ChatEngine 端口 / Bridge）负责线程。
 */
class PlfFeedbackLoop(private val store: PlfStore) {

    data class Outcome(
        val recorded: Int,
        val downgradedFeatureKeys: List<String>,
    )

    /**
     * @param featureKeys 上一版被评估器命中的特征键（可为空；空时仍记一条 surface 级 reject 行）
     * @return 记录条数与本次实际降权的特征键
     */
    fun recordReject(
        ownerId: String,
        surface: PlfSurface,
        previousReply: String,
        nextReply: String,
        featureKeys: List<String>,
        nowMs: Long,
    ): Outcome {
        if (ownerId.isBlank()) return Outcome(0, emptyList())
        val keys = featureKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        var recorded = 0
        val rows = if (keys.isEmpty()) listOf("") else keys
        rows.forEach { key ->
            store.insertFeedback(
                PlfFeedbackWrite(
                    ownerId = ownerId,
                    featureKey = key,
                    kind = KIND_REJECT,
                    surface = surface.key,
                    beforeText = previousReply.take(MAX_TEXT),
                    afterText = nextReply.take(MAX_TEXT),
                    payload = "{}",
                    createdAt = nowMs,
                ),
            )
            recorded++
        }

        val downgraded = mutableListOf<String>()
        keys.forEach { key ->
            val feature = store.featureByKey(ownerId, key) ?: return@forEach
            if (feature.origin == PlfOrigin.EXPLICIT_USER || feature.status == PlfStatus.REJECTED) return@forEach
            val rejects = store.feedback(ownerId).count { it.featureKey == key && it.kind == KIND_REJECT }
            // 累计 2/4/6… 次各降一档（首次降权门槛 = 2）。
            if (rejects >= DOWNGRADE_EVERY && rejects % DOWNGRADE_EVERY == 0) {
                val next = round(feature.confidence * DOWNGRADE_FACTOR * 10_000.0) / 10_000.0
                store.upsertFeature(feature.copy(confidence = next, updatedAt = nowMs))
                downgraded += key
            }
        }
        return Outcome(recorded, downgraded)
    }

    companion object {
        const val KIND_REJECT = "reject"
        const val DOWNGRADE_FACTOR = 0.6
        const val DOWNGRADE_EVERY = 2
        private const val MAX_TEXT = 500
    }
}
