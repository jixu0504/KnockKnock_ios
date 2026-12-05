package com.rhodes.privatechat.shared.domain.plf

import kotlinx.datetime.Clock

/** 画像概览（设置页「画像概览」用：稳定特征数、置信度分布、情境分布）。 */
data class PlfProfileSummary(
    val ownerId: String,
    val sampleCount: Int,
    val featureCount: Int,
    val stableCount: Int,
    val trendCount: Int,
    val observedCount: Int,
    val rejectedCount: Int,
    val evidenceCount: Int,
    val explicitNegativeCount: Int,
    val categoryCounts: Map<String, Int>,
    val contextCounts: Map<String, Int>,
    val latestObservedAt: Long,
    /** 样本场景分布（task-37：daily/social/combat/story/emotional/unknown）。 */
    val sceneCounts: Map<String, Int> = emptyMap(),
)

/**
 * PLF 门面（设置页 / 4 表面注入方的唯一入口）。
 *
 * 用法：
 * ```kotlin
 * val config = PlfConfig.from(SettingsRepositoryPlfSource(settings))
 * val plf = PlfProfileService(PlfSqlStore(database), config)
 *
 * plf.importPasted(operatorId, text, nowMs = now)            // 设置页粘贴导入
 * plf.importBuiltin(PlfAppleResourceLoader, nowMs = now)     // 内置预置样本
 * val block = plf.retrieveFor(operatorId, motive, text, persona, PlfSurface.MOMENT)
 * block.text                                                  // 空串则不要拼
 * plf.summary(operatorId)                                    // 画像概览
 * plf.evidenceFor(operatorId, "syntactic.length.mean")       // 展开看证据
 * ```
 *
 * 所有方法同步；Bridge 侧请在后台队列调用（DB 写 + 提取统计是纯本机 CPU 操作）。
 */
class PlfProfileService(
    store: PlfStore,
    private val config: PlfConfig = PlfConfig(),
    private val contextLexicon: PlfContextLexicon = PlfContextLexicon.DEFAULT,
) {

    val store: PlfStore = store
    val evidenceIndex: PlfEvidenceIndex = PlfEvidenceIndex(store)
    val extractor: PlfFeatureExtractor = PlfFeatureExtractor(contextLexicon)
    val confidence: PlfConfidence = PlfConfidence(config)
    val rebuilder: PlfRebuilder = PlfRebuilder(store, extractor, confidence, evidenceIndex)
    val ingestor: PlfSampleIngestor = PlfSampleIngestor(store, contextLexicon, rebuilder)
    val retriever: PlfRetriever = PlfRetriever(store, config, contextLexicon)

    fun summary(ownerId: String): PlfProfileSummary {
        val features = store.features(ownerId)
        val categoryCounts = features.groupingBy { it.category.key }.eachCount()
        val contextCounts = features.flatMap { it.contexts }.groupingBy { it }.eachCount()
        val sceneCounts = store.samples(ownerId).map { it.scene }.groupingBy { it }.eachCount()
        val explicitNegatives = features.count {
            it.category == PlfCategory.NEGATIVE && it.origin == PlfOrigin.EXPLICIT_USER
        }
        return PlfProfileSummary(
            ownerId = ownerId,
            sampleCount = store.samples(ownerId).size,
            featureCount = features.size,
            stableCount = features.count { it.status == PlfStatus.STABLE },
            trendCount = features.count { it.status == PlfStatus.TREND },
            observedCount = features.count { it.status == PlfStatus.OBSERVED },
            rejectedCount = features.count { it.status == PlfStatus.REJECTED },
            evidenceCount = store.countEvidence(ownerId),
            explicitNegativeCount = explicitNegatives,
            categoryCounts = categoryCounts,
            contextCounts = contextCounts,
            latestObservedAt = features.maxOfOrNull { it.lastObservedAt } ?: 0L,
            sceneCounts = sceneCounts,
        )
    }

    fun samples(ownerId: String): List<PlfSample> = store.samples(ownerId)

    /** 特征浏览：按维度/情境筛选。 */
    fun features(ownerId: String, category: PlfCategory? = null, context: String? = null): List<PlfFeatureRecord> =
        store.features(ownerId)
            .filter { category == null || it.category == category }
            .filter { context == null || context in it.contexts }
            .sortedWith(
                compareByDescending<PlfFeatureRecord> { it.status == PlfStatus.STABLE }
                    .thenByDescending { it.confidence }
                    .thenBy { it.featureKey },
            )

    fun evidenceFor(ownerId: String, featureKey: String): List<PlfEvidenceRecord> =
        evidenceIndex.forFeature(ownerId, featureKey)

    fun importPasted(
        ownerId: String,
        block: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        provenance: String = PlfProvenance.USER_IMPORT.key,
        confirmed: Boolean = true,
        scene: String? = null,
    ): PlfImportResult = ingestor.importPastedText(ownerId, block, provenance, confirmed, nowMs, scene = scene)

    fun importTexts(
        ownerId: String,
        texts: List<String>,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        provenance: String = PlfProvenance.USER_IMPORT.key,
        confirmed: Boolean = true,
        scene: String? = null,
    ): PlfImportResult = ingestor.importTexts(ownerId, texts, provenance, confirmed, nowMs, scene = scene)

    fun importBuiltin(
        loader: PlfResourceLoader?,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        owners: Set<String>? = null,
    ): List<PlfImportResult> = ingestor.importBuiltin(loader, nowMs, owners)

    /** 直接从爬取规格 v1 JSON 字符串导入（lead 预处理语料灌入用）。 */
    fun importBuiltinFromJson(
        jsonText: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        owners: Set<String>? = null,
    ): List<PlfImportResult> = ingestor.importBuiltinJson(jsonText, nowMs, owners)

    // ---------------- 冷启动 / 人设推断（task-37） ----------------

    fun coldStartSpecJson(): String = PlfColdStart.specJson()

    /** 可选手动校准（explicit_user）。 */
    fun saveColdStart(
        operatorId: String,
        answersJson: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): PlfColdStartResult = PlfColdStart.saveManual(store, operatorId, answersJson, nowMs)

    /** 自动冷启动（按人设套默认口吻预设；origin=inferred，confidence=0.35）。 */
    fun autoColdStart(
        operatorId: String,
        persona: PlfPersonaInference.Input,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): PlfColdStartResult = PlfColdStart.auto(store, operatorId, persona, nowMs)

    /** 幂等自动初始化（画像已有特征 → 直通跳过）。 */
    fun ensureColdStart(
        operatorId: String,
        persona: PlfPersonaInference.Input,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): PlfColdStartResult = PlfColdStart.ensure(store, operatorId, persona, nowMs)

    /** 人设口吻推断（origin=inferred，confidence=0.35）。 */
    fun personaInfer(
        operatorId: String,
        persona: PlfPersonaInference.Input,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): PlfPersonaInference.Result = PlfPersonaInference.apply(store, operatorId, persona, nowMs)

    fun rebuild(ownerId: String, nowMs: Long = Clock.System.now().toEpochMilliseconds()): PlfRebuildResult =
        rebuilder.rebuild(ownerId, nowMs)

    fun deleteSample(ownerId: String, sampleId: Long, nowMs: Long = Clock.System.now().toEpochMilliseconds()): PlfRebuildResult? =
        ingestor.deleteSample(ownerId, sampleId, nowMs)

    fun addExplicitNegative(
        ownerId: String,
        terms: List<String>,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): List<String> = rebuilder.addExplicitNegative(ownerId, terms, nowMs)

    fun removeExplicitNegative(ownerId: String, term: String): Boolean =
        rebuilder.removeExplicitNegative(ownerId, term)

    fun rejectFeature(ownerId: String, featureKey: String, nowMs: Long = Clock.System.now().toEpochMilliseconds()): Boolean =
        rebuilder.rejectFeature(ownerId, featureKey, nowMs)

    fun unrejectFeature(ownerId: String, featureKey: String, nowMs: Long = Clock.System.now().toEpochMilliseconds()): Boolean =
        rebuilder.unrejectFeature(ownerId, featureKey, nowMs)

    fun deleteFeature(ownerId: String, featureKey: String) {
        store.deleteFeature(ownerId, featureKey)
    }

    // ---------------- 生成前检索（B 的 4 表面注入用） ----------------

    fun retrieveFor(
        operatorId: String,
        motive: String,
        text: String,
        persona: String = "",
        surface: PlfSurface = PlfSurface.PRIVATE,
        maxSignature: Int? = null,
        factsPresent: Boolean = true,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        scene: String = PlfScene.DAILY,
    ): PlfPromptBlock {
        // 首次检索到该角色且画像为空 → 按人设自动补一套低置信初值（不需要用户输入）。
        // 失败/无人设时静默跳过，绝不影响本轮生成。
        if (persona.isNotBlank()) {
            runCatching {
                if (store.features(operatorId).isEmpty()) {
                    PlfColdStart.ensure(store, operatorId, PlfPersonaInference.Input(privatePrompt = persona), nowMs)
                }
            }
        }
        return retriever.retrieveFor(
            operatorId = operatorId,
            motive = motive,
            text = text,
            persona = persona,
            surface = surface,
            maxSignature = maxSignature,
            factsPresent = factsPresent,
            nowMs = nowMs,
            scene = scene,
        )
    }

    fun expressionNecessityGate(motive: String, factsPresent: Boolean): Boolean =
        retriever.expressionNecessityGate(motive, factsPresent)

    /** 本周新增特征数/稳定特征数之类的小结（设置页概览与桥接 JSON 都能直接用）。 */
    fun overviewJson(operatorId: String, nowMs: Long = Clock.System.now().toEpochMilliseconds()): String {
        val s = summary(operatorId)
        return buildString {
            append("{")
            append("\"ownerId\":\"").append(operatorId).append("\",")
            append("\"samples\":").append(s.sampleCount).append(",")
            append("\"features\":").append(s.featureCount).append(",")
            append("\"stable\":").append(s.stableCount).append(",")
            append("\"trend\":").append(s.trendCount).append(",")
            append("\"observed\":").append(s.observedCount).append(",")
            append("\"rejected\":").append(s.rejectedCount).append(",")
            append("\"evidence\":").append(s.evidenceCount).append(",")
            append("\"explicitNegatives\":").append(s.explicitNegativeCount).append(",")
            append("\"latestObservedAt\":").append(s.latestObservedAt).append(",")
            append("\"scenes\":{")
            append(s.sceneCounts.entries.sortedBy { it.key }.joinToString(",") { "\"${it.key}\":${it.value}" })
            append("}")
            append("}")
        }
    }
}