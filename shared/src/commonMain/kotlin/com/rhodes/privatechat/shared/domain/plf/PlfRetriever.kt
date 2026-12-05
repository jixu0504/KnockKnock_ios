package com.rhodes.privatechat.shared.domain.plf

import kotlinx.datetime.Clock

/**
 * 情境化检索（任务书 §7 / 设计文档 §3.3）。
 *
 * 铁律：
 * - **绝不整份画像拼进 system prompt**；只输出 ≤ 约 200 token 的紧凑块（[MAX_BLOCK_CHARS]）；
 * - 负向约束**全量、强制**排在最前（用户明确否定的表达优先于任何统计推断）；
 * - 情境特征最多 [PlfConfig.contextFeatureLimit]（默认 4）条；
 * - 全局稳定「标志」最多 `max_signature_features_per_post`（默认 2）条，且**不要求用满**；
 * - 私聊/群聊默认只带「交际口径」（句长 / 语气 / 标点）特征，动态/主动消息才用情境 + 标志
 *   （设计文档 Phase 5 表格）。
 */
class PlfRetriever(
    private val store: PlfStore,
    private val config: PlfConfig = PlfConfig(),
    private val contextLexicon: PlfContextLexicon = PlfContextLexicon.DEFAULT,
) {

    /** 生成前的情境识别；允许重叠（任务书 §6）。 */
    fun classifyContexts(motive: String, text: String, persona: String = ""): Set<String> =
        contextLexicon.classify(text = text, motive = motive, persona = persona)

    /** 便捷入口：一次完成情境识别 + 检索。 */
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
    ): PlfPromptBlock = retrieve(
        PlfRetrieveRequest(
            operatorId = operatorId,
            contexts = classifyContexts(motive, text, persona),
            scene = scene,
            surface = surface,
            maxSignature = maxSignature,
            motive = motive,
            factsPresent = factsPresent,
            nowMs = nowMs,
        ),
    )

    fun retrieve(
        operatorId: String,
        contexts: Set<String>,
        maxSignature: Int = config.maxSignatureFeatures,
        surface: PlfSurface = PlfSurface.PRIVATE,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        factsPresent: Boolean = true,
        scene: String = PlfScene.DAILY,
    ): PlfPromptBlock = retrieve(
        PlfRetrieveRequest(
            operatorId = operatorId,
            contexts = contexts,
            scene = scene,
            surface = surface,
            maxSignature = maxSignature,
            factsPresent = factsPresent,
            nowMs = nowMs,
        ),
    )

    fun retrieve(request: PlfRetrieveRequest): PlfPromptBlock {
        val cfg = config.sanitized()
        if (!cfg.enabled || !cfg.surfaceEnabled(request.surface)) {
            return PlfPromptBlock.DISABLED.copy(contexts = request.contexts)
        }
        val gateOpen = expressionNecessityGate(request.motive, request.factsPresent)
        val all = store.features(request.operatorId).filter { it.status != PlfStatus.REJECTED }

        val negatives = negativeConstraintsOf(all)
        // 私聊/群聊只带交际口径，条数上限沿用设计文档「少量」（≤4；冷启动初值也够显示句长/标点/称呼/emoji）
        val contextLimit = if (request.surface == PlfSurface.PRIVATE || request.surface == PlfSurface.GROUP) {
            minOf(cfg.contextFeatureLimit, 4)
        } else {
            cfg.contextFeatureLimit
        }
        val communicationOnly = request.surface == PlfSurface.PRIVATE || request.surface == PlfSurface.GROUP
        val currentScene = PlfScene.normalize(request.scene)
        val semantic = { f: PlfFeatureRecord -> f.contexts.filterNot { PlfScene.isSceneTag(it) }.toSet() }
        val contextFeatures = all
            .asSequence()
            .filter { it.category != PlfCategory.NEGATIVE }
            .filter { !communicationOnly || PlfFeatureKeys.isCommunicationKey(it.featureKey) }
            // 场景隔离：日常类场景排除「只来自 story/unknown 样本」的特征
            .filter { PlfScene.allowedFor(currentScene, PlfScene.tagsOf(it.contexts)) }
            .filter { f -> semantic(f).let { it.isEmpty() || it.any { c -> c in request.contexts } } }
            .filter { it.featureKey !in negatives.map { n -> n.featureKey } }
            .sortedWith(
                compareByDescending<PlfFeatureRecord> { it.confidence }
                    .thenBy { PlfSourceWeight.originRank(it.origin) }
                    .thenBy { PlfFeatureKeys.communicationPriority(it.featureKey) }
                    .thenByDescending { it.occurrenceCount }
                    .thenBy { it.featureKey },
            )
            .take(contextLimit)
            .toList()

        val signatureLimit = if (communicationOnly) 0 else {
            (request.maxSignature ?: cfg.maxSignatureFeatures).coerceAtLeast(0)
        }
        val usedKeys = negatives.map { it.featureKey }.toSet() + contextFeatures.map { it.featureKey }
        val signatures = all
            .asSequence()
            .filter { it.status == PlfStatus.STABLE }
            .filter { PlfFeatureKeys.isSignatureKey(it.featureKey) }
            .filter { it.featureKey !in usedKeys }
            .filter { PlfScene.allowedFor(currentScene, PlfScene.tagsOf(it.contexts)) }
            .filter { f -> semantic(f).let { it.isEmpty() || it.any { c -> c in request.contexts } } }
            .sortedWith(
                compareByDescending<PlfFeatureRecord> { semantic(it).isEmpty() }
                    .thenByDescending { it.confidence }
                    .thenBy { PlfSourceWeight.originRank(it.origin) }
                    .thenByDescending { it.occurrenceCount }
                    .thenBy { it.featureKey },
            )
            .take(signatureLimit)
            .toList()

        val text = renderBlock(
            contexts = request.contexts,
            negatives = negatives,
            contextFeatures = contextFeatures,
            signatures = signatures,
            gateOpen = gateOpen,
            signatureLimit = signatureLimit,
        )
        return PlfPromptBlock(
            text = text,
            enabled = text.isNotBlank(),
            contexts = request.contexts,
            negativeKeys = negatives.map { it.featureKey },
            contextFeatureKeys = contextFeatures.map { it.featureKey },
            signatureKeys = signatures.map { it.featureKey },
            necessityGateOpen = gateOpen,
        )
    }

    /** 负向约束：用户明确否定（origin=explicit_user）+ 明确不喜欢的用词；全量。 */
    fun negativeConstraints(operatorId: String): List<PlfFeatureRecord> =
        negativeConstraintsOf(store.features(operatorId).filter { it.status != PlfStatus.REJECTED })

    private fun negativeConstraintsOf(features: List<PlfFeatureRecord>): List<PlfFeatureRecord> {
        val explicit = features.filter {
            it.category == PlfCategory.NEGATIVE && it.origin == PlfOrigin.EXPLICIT_USER &&
                it.featureKey.startsWith(PlfFeatureKeys.EXPLICIT_NEGATIVE_PREFIX)
        }
        val explicitTerms = explicit
            .map { it.featureKey.removePrefix(PlfFeatureKeys.EXPLICIT_NEGATIVE_PREFIX) }
            .toSet()
        // lexical.disliked.<term> 与 negative.explicit.<term> 是同一件事的两种投影：
        // 已有明确否定时不再重复输出（否则 prompt 里会出现两条一样的「不要用「x」」）。
        val disliked = features.filter {
            it.featureKey.startsWith("lexical.disliked.") && it.origin == PlfOrigin.EXPLICIT_USER &&
                it.featureKey.removePrefix("lexical.disliked.") !in explicitTerms
        }
        return (explicit + disliked)
            .distinctBy { it.featureKey }
            .sortedBy { it.featureKey }
    }

    /**
     * 表达必要性闸门（任务书 §7 `expression_necessity_gate`）：
     * - 返回 true = 可以正常表达；
     * - 返回 false = 允许不生成文字 / 只生成极短表达。
     * 触发条件：没有本轮事实 + 动机属于「纯存在感 / 问候 / 报备 / 无内容」或动机为空。
     * 配置项 `plf_necessity_gate_enabled=false` 时恒为 true（关闭闸门）。
     */
    fun expressionNecessityGate(motive: String, factsPresent: Boolean): Boolean {
        if (!config.sanitized().necessityGateEnabled) return true
        if (factsPresent) return true
        val m = motive.trim()
        if (m.isEmpty()) return false
        val presenceOnly = listOf("存在感", "问候", "问好", "打卡", "报备", "无内容", "随便说", "没话找话")
        return presenceOnly.none { m.contains(it) }
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    private fun renderBlock(
        contexts: Set<String>,
        negatives: List<PlfFeatureRecord>,
        contextFeatures: List<PlfFeatureRecord>,
        signatures: List<PlfFeatureRecord>,
        gateOpen: Boolean,
        signatureLimit: Int,
    ): String {
        if (negatives.isEmpty() && contextFeatures.isEmpty() && signatures.isEmpty()) return ""
        val lines = mutableListOf<String>()
        lines += HEADER

        if (negatives.isNotEmpty()) {
            lines += "负向约束（必须避免）："
            negatives.forEach { lines += "- ${constraintText(it)}" }
        }
        if (!gateOpen) {
            lines += "【本次允许只写极短一句或不说，不要为了填内容加东西】"
        }
        if (contextFeatures.isNotEmpty()) {
            val label = contexts.mapNotNull { PlfContextLabels.of(it) }.take(2).joinToString("、")
            lines += if (label.isBlank()) "本情境习惯：" else "本情境习惯（$label）："
            contextFeatures.forEach { lines += "- ${featureLine(it)}" }
        }
        if (signatures.isNotEmpty()) {
            lines += "稳定标志（最多 $signatureLimit 条，不必全用）："
            signatures.forEach { lines += "- ${it.name}" }
        }
        lines += FOOTER

        // 字符预算：从尾部（稳定标志 → 情境特征）往前砍，负向约束永不砍。
        var text = lines.joinToString("\n")
        while (text.length > MAX_BLOCK_CHARS && signatures.isNotEmpty()) {
            text = trimLastItem(text, "稳定标志")
        }
        while (text.length > MAX_BLOCK_CHARS && contextFeatures.isNotEmpty()) {
            text = trimLastItem(text, "本情境")
        }
        return text
    }

    private fun trimLastItem(text: String, sectionPrefix: String): String {
        val lines = text.lines().toMutableList()
        val sectionIdx = lines.indexOfFirst { it.startsWith(sectionPrefix) }
        if (sectionIdx < 0) return text
        var lastItem = -1
        var i = sectionIdx + 1
        while (i < lines.size && lines[i].startsWith("- ")) {
            lastItem = i
            i++
        }
        if (lastItem < 0) return text
        lines.removeAt(lastItem)
        if (lastItem - 1 == sectionIdx) lines.removeAt(sectionIdx)
        return lines.joinToString("\n")
    }

    private fun constraintText(feature: PlfFeatureRecord): String =
        if (feature.featureKey.startsWith(PlfFeatureKeys.EXPLICIT_NEGATIVE_PREFIX)) {
            val term = feature.featureKey.removePrefix(PlfFeatureKeys.EXPLICIT_NEGATIVE_PREFIX)
            "不要用「$term」"
        } else if (feature.featureKey.startsWith("lexical.disliked.")) {
            val term = feature.featureKey.removePrefix("lexical.disliked.")
            "不要用「$term」"
        } else {
            feature.name
        }

    private fun featureLine(feature: PlfFeatureRecord): String {
        val hint = hintOf(feature)
        return if (hint.isBlank()) feature.name else "${feature.name}（$hint）"
    }

    /** 把数值转成一句人话（避免把 raw ratio 直接塞进 prompt）。 */
    fun hintOf(feature: PlfFeatureRecord): String {
        // 冷启动偏好 / 人设推断的键本身就是完整人话（「偏好短句」「容易先自嘲」），不再挂数值尾巴。
        val key = feature.featureKey
        if (key.startsWith("syntactic.length.pref_") ||
            (key.startsWith("orthographic.") && (key.endsWith("_habit") || key.startsWith("orthographic.emoji_habit."))) ||
            key.startsWith("lexical.address_mode.") ||
            key.startsWith("lexical.slang_habit.") ||
            key.startsWith("pragmatic.complaint_level.") ||
            key.startsWith("discourse.ending_habit.") ||
            key.startsWith("emotional.self_deprecation_level.") ||
            key.startsWith("syntactic.persona_") ||
            key.startsWith("emotional.persona_") ||
            key.startsWith("discourse.persona_") ||
            key.startsWith("pragmatic.persona_")
        ) {
            return ""
        }
        val v = feature.value.value
        return when {
            feature.featureKey == PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN -> "平均 ${v.toInt()} 字"
            feature.featureKey == PlfFeatureKeys.SYNTACTIC_LENGTH_MEDIAN -> "中位 ${v.toInt()} 字"
            feature.featureKey == PlfFeatureKeys.SYNTACTIC_LENGTH_P25 -> "P25 ${v.toInt()} 字"
            feature.featureKey == PlfFeatureKeys.SYNTACTIC_LENGTH_P75 -> "P75 ${v.toInt()} 字"
            feature.featureKey == PlfFeatureKeys.DISCOURSE_CAUSAL -> "每句约 ${PlfFeatureValue.round4(v * 100.0) / 100} 个因果词"
            feature.featureKey.endsWith("_ratio") ||
                feature.featureKey.contains("ratio") -> "占比 ${(v * 100).toInt()}%"
            else -> {
                val count = feature.value.count
                when {
                    count > 0 -> "出现 $count 次"
                    v > 0.0 -> "出现率 ${(v * 100).toInt()}%"
                    else -> ""
                }
            }
        }
    }

    private companion object {
        /** 紧凑块字符上限（中文 ≈1 token/字，≈200 token 的设计目标）。 */
        const val MAX_BLOCK_CHARS = 320

        const val HEADER = "【语言指纹·本人表达证据（参考即可，不强制照搬）】"
        const val FOOTER = "不要为了展示风格而堆砌这些特征；没有依据的细节一律不写。"
    }
}

/** 情境中文名（prompt 标题与设置页共用）。 */
object PlfContextLabels {
    private val map = mapOf(
        PlfContexts12.DAILY_LIFE to "日常",
        PlfContexts12.FOOD to "饮食",
        PlfContexts12.EXERCISE to "训练",
        PlfContexts12.HOBBY to "兴趣",
        PlfContexts12.SOCIAL to "社交",
        PlfContexts12.COMPLAINT to "吐槽",
        PlfContexts12.EMOTIONAL to "情绪",
        PlfContexts12.ACHIEVEMENT to "成就",
        PlfContexts12.OBSERVATION to "观察",
        PlfContexts12.STORYTELLING to "叙事",
    )

    fun of(context: String): String? = map[context]
}