package com.rhodes.privatechat.shared.domain.plf

/** PLF 单测共用夹具（内存 store，不需要 SQLite 驱动即可跑通全流程）。 */
object PlfTestSupport {

    const val OP = "zzz001"
    const val NOW = 1_800_000_000_000L
    const val DAY_MS = 86_400_000L

    fun sample(id: Long, text: String, ownerId: String = OP): PlfSample =
        PlfSample(
            id = id,
            ownerId = ownerId,
            text = text,
            contexts = PlfContextLexicon.DEFAULT.classify(text),
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = true,
            createdAt = NOW,
        )

    fun samples(vararg texts: String): List<PlfSample> =
        texts.mapIndexed { index, text -> sample(index + 1L, text) }

    fun service(store: PlfStore = PlfMemoryStore(), config: PlfConfig = PlfConfig()): PlfProfileService =
        PlfProfileService(store, config)

    fun PlfExtractionResult.byKey(): Map<String, PlfFeatureDraft> =
        features.associateBy { it.featureKey }

    fun PlfExtractionResult.requireFeature(key: String): PlfFeatureDraft =
        byKey()[key] ?: error("缺少特征 $key；实际有：${features.map { it.featureKey }}")

    fun PlfProfileService.ingest(vararg texts: String, nowMs: Long = NOW): PlfImportResult =
        ingestor.importTexts(
            ownerId = OP,
            texts = texts.toList(),
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = true,
            nowMs = nowMs,
        )

    /** 断言近似相等（避免浮点噪声）。 */
    fun assertClose(expected: Double, actual: Double, tolerance: Double = 0.001, message: String = "") {
        kotlin.test.assertTrue(
            kotlin.math.abs(expected - actual) <= tolerance,
            "期望 $expected ± $tolerance，实际 $actual $message",
        )
    }
}