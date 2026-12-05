package com.rhodes.privatechat.shared.domain.plf

import kotlin.math.pow
import kotlin.math.round

/**
 * 置信度与学习状态（设计文档 §2.3 + 任务书 §5）。
 *
 * 公式：
 * ```
 * confidence = min(1, occurrence / max(4, sampleCount)) × decay(age)
 * decay      = 0.5 ^ (ageDays / halfLifeDays)        // halfLife 默认 90 天，可配 30d / off
 * status     = sampleCount < observeMin  → observed
 *              sampleCount ≥ trendMin    → trend
 *              sampleCount ≥ stableMin 且 ≥3 个独立样本 → stable
 * ```
 *
 * 硬规则：
 * - `origin = explicit_user`（用户明确说「我说话就这样 / 不要写这种」）→ **直接 stable、不衰减**；
 * - 衰减只降 confidence，**不删除**长期稳定特征（任务书 §5）；
 * - 人工裁决 `rejected` 不会被重建复活（重建时由 [PlfRebuilder] 保留）；
 * - 阈值全部可配（[PlfConfig]）。
 */
class PlfConfidence(private val config: PlfConfig = PlfConfig()) {

    private val DAY_MS = 86_400_000L

    data class Result(
        val confidence: Double,
        val status: PlfStatus,
    )

    /**
     * @param occurrenceCount 原始出现次数
     * @param sampleCount 覆盖样本数
     * @param contexts 该特征覆盖的情境数（stable 需要多情境/多样本证据）
     * @param lastObservedAt 最近一次观察到的时间（时间衰减基准）
     * @param origin 结论来源
     * @param previousStatus 已落库状态（用于保留 rejected 裁决）
     * @param sourceWeight 样本来源权重（explicit 1.0 / builtin 0.9 / user_import 0.8 / inferred 0.5），
     *   乘进最终置信度（task-37：来源权重在置信度里体现）
     */
    fun evaluate(
        occurrenceCount: Int,
        sampleCount: Int,
        contexts: Set<String>,
        lastObservedAt: Long,
        nowMs: Long,
        origin: PlfOrigin,
        previousStatus: PlfStatus? = null,
        sourceWeight: Double = PlfSourceWeight.EXPLICIT_USER,
    ): Result {
        if (previousStatus == PlfStatus.REJECTED) {
            return Result(confidence = 0.0, status = PlfStatus.REJECTED)
        }
        if (origin == PlfOrigin.EXPLICIT_USER) {
            return Result(confidence = 1.0, status = PlfStatus.STABLE)
        }

        val cfg = config.sanitized()
        val status = when {
            sampleCount >= cfg.stableMin && sampleCount >= MIN_STABLE_SAMPLES -> PlfStatus.STABLE
            sampleCount >= cfg.trendMin -> PlfStatus.TREND
            else -> PlfStatus.OBSERVED
        }
        val denominator = maxOf(4, sampleCount).toDouble()
        val base = (occurrenceCount.toDouble() / denominator).coerceIn(0.0, 1.0)
        val decay = decayFactor(lastObservedAt, nowMs)
        val confidence = round(base * decay * sourceWeight.coerceIn(0.0, 1.0) * 10_000.0) / 10_000.0
        return Result(confidence = confidence, status = status)
    }

    /** 时间衰减因子；[PlfConfig.halfLifeDays] 为 null（off）或数据缺失时返回 1.0。 */
    fun decayFactor(lastObservedAt: Long, nowMs: Long): Double {
        val halfLife = config.halfLifeDays() ?: return 1.0
        if (lastObservedAt <= 0L || nowMs <= lastObservedAt) return 1.0
        val ageDays = (nowMs - lastObservedAt).toDouble() / DAY_MS
        return 0.5.pow(ageDays / halfLife)
    }

    /**
     * 用户明确否定 → 直接写一条 `origin=explicit_user, status=stable, confidence=1` 的负向约束。
     * 这是任务书 §5「明确用户要求优先于统计推断」的落地点。
     */
    fun explicitNegativeFeature(
        ownerId: String,
        featureKey: String,
        name: String,
        nowMs: Long,
        contexts: Set<String> = emptySet(),
        value: PlfFeatureValue = PlfFeatureValue(1.0, count = 1, samples = 1),
    ): PlfFeatureRecord = PlfFeatureRecord(
        id = 0,
        ownerId = ownerId,
        featureKey = featureKey,
        category = PlfCategory.NEGATIVE,
        name = name,
        value = value,
        occurrenceCount = 1,
        sampleCount = 1,
        contexts = contexts,
        origin = PlfOrigin.EXPLICIT_USER,
        confidence = 1.0,
        status = PlfStatus.STABLE,
        firstSeenAt = nowMs,
        lastObservedAt = nowMs,
        updatedAt = nowMs,
    )

    private companion object {
        /** 设计文档 §2.3：stable 至少要有 3 个独立样本（即便 stableMin 配得很小）。 */
        const val MIN_STABLE_SAMPLES = 3
    }
}