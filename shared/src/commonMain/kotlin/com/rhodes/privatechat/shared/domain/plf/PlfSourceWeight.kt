package com.rhodes.privatechat.shared.domain.plf

/**
 * 样本来源权重（2026-12-05 产品口径，lead 确认）。
 *
 * `explicit_user 1.0 > builtin/voice 0.9 > user_import 0.8 > inferred 0.5`
 *
 * 落点：
 * - 统计特征：重建时取「贡献样本 provenance 权重的最大值」，乘进 [PlfConfidence] 的置信度；
 * - 冷启动自动预设 / 人设推断：无样本，直接按 inferred = 0.5 折算
 *   （例如人设基调 0.7 × 0.5 = 0.35，对应任务书「confidence 0.3~0.4」）；
 * - 检索排序：同置信度时 explicit_user 结论优先，inferred 最后。
 */
object PlfSourceWeight {

    const val EXPLICIT_USER = 1.0
    const val CONFIRMED = 0.9
    const val USER_IMPORT = 0.8
    const val PERSONA_MATERIAL = 0.6
    const val INFERRED = 0.5

    /** 人设基调 → 乘 inferred 权重后的最终置信度（0.35）。 */
    const val PERSONA_BASE = 0.7
    const val PERSONA_CONFIDENCE = PERSONA_BASE * INFERRED

    /** 自动冷启动预设的置信度（与 persona 同档，0.3~0.4 区间）。 */
    const val AUTO_COLD_START_CONFIDENCE = 0.35

    /** 可被重建保留的「非样本来源」特征标记（写在 valueJson.extra.source）。 */
    const val SOURCE_AUTO_COLD_START = "auto_cold_start"
    const val SOURCE_MANUAL_COLD_START = "cold_start_manual"
    const val SOURCE_PERSONA_INFER = "persona_infer"

    val STICKY_SOURCES: Set<String> = setOf(
        SOURCE_AUTO_COLD_START,
        SOURCE_MANUAL_COLD_START,
        SOURCE_PERSONA_INFER,
    )

    fun ofProvenance(provenance: String): Double = when (provenance) {
        PlfProvenance.USER_CONFIRMED.key, PlfProvenance.BUILTIN.key -> CONFIRMED
        PlfProvenance.USER_IMPORT.key -> USER_IMPORT
        PlfProvenance.PERSONA_MATERIAL.key -> PERSONA_MATERIAL
        else -> EXPLICIT_USER
    }

    /** 重建时把 provenance 权重乘进置信度。 */
    fun apply(baseConfidence: Double, sourceWeight: Double): Double =
        PlfFeatureValue.round4(baseConfidence.coerceIn(0.0, 1.0) * sourceWeight.coerceIn(0.0, 1.0))

    /** 排序用的来源优先级：explicit_user 0 → observed 1 → inferred 2（越小越优先）。 */
    fun originRank(origin: PlfOrigin): Int = when (origin) {
        PlfOrigin.EXPLICIT_USER -> 0
        PlfOrigin.OBSERVED -> 1
        PlfOrigin.INFERRED -> 2
    }

    fun sourceOf(feature: PlfFeatureRecord): String = feature.value.extra["source"].orEmpty()

    /** 重建保护：用户明确要求 / 人工否决 / 冷启动预设 / 人设推断都不被统计重算删掉。 */
    fun isSticky(feature: PlfFeatureRecord): Boolean =
        feature.origin == PlfOrigin.EXPLICIT_USER ||
            feature.status == PlfStatus.REJECTED ||
            sourceOf(feature) in STICKY_SOURCES
}