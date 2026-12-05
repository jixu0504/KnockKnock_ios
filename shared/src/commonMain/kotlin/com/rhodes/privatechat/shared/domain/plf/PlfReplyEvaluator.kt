package com.rhodes.privatechat.shared.domain.plf

/**
 * 反 AI 味评估器（设计文档 §3.2 / 任务书 §3.7）。
 *
 * 纯规则、**不调用模型**：复用 [PlfFeatureExtractor.detectNegative] 的 13 个检测器，
 * 把命中结果分成两类：
 * - **硬失败**：[PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY]（无依据数字/细节）
 *   与 [PlfFeatureKeys.NEGATIVE_INVENTED_RELATIONSHIP]（虚构人物关系）。命中即判失败。
 * - **软命中**：其余（强行包袱 / 套话结尾 / 网络语堆积 / 情绪过载…）。只记录反馈，不阻断。
 *
 * 失败处理（设计文档 §3.2）：优先**删句**，不替换成另一种修辞；同一请求最多重生成 1 次。
 */
data class PlfNegativeFinding(
    val featureKey: String,
    /** 命中的原文片段（数字/称呼/整段等）。 */
    val snippet: String,
    val hard: Boolean,
)

/** 一条回复的评估结果。 */
data class PlfReplyEvaluation(
    val findings: List<PlfNegativeFinding> = emptyList(),
) {
    val hardFindings: List<PlfNegativeFinding> get() = findings.filter { it.hard }
    val hardFailed: Boolean get() = hardFindings.isNotEmpty()
    val hardKeys: List<String> get() = hardFindings.map { it.featureKey }.distinct()
    val allKeys: List<String> get() = findings.map { it.featureKey }.distinct()

    /** 硬命中的原文片段（可能以 `/` 连接多个词）。 */
    val blockingSnippets: List<String> get() = hardFindings.map { it.snippet }.filter { it.isNotBlank() }
}

object PlfReplyEvaluator {

    /** 硬失败检测器。 */
    val HARD_KEYS: Set<String> = setOf(
        PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY,
        PlfFeatureKeys.NEGATIVE_INVENTED_RELATIONSHIP,
    )

    /** 评估一段待发布文本（动态 / 主动消息 / 任何角色输出）。 */
    fun evaluate(text: String, extractor: PlfFeatureExtractor = PlfFeatureExtractor()): PlfReplyEvaluation {
        val clean = text.trim()
        if (clean.isEmpty()) return PlfReplyEvaluation()
        val hits = extractor.detectNegative(
            text = clean,
            sentences = PlfText.sentences(clean),
            emojis = PlfText.emojis(clean),
            causalTermCount = PlfText.matchedTerms(clean, PlfWordLists.CAUSAL).size,
        )
        return PlfReplyEvaluation(
            findings = hits.map { (key, snippet) -> PlfNegativeFinding(key, snippet, key in HARD_KEYS) },
        )
    }

    /**
     * 硬失败后的重生成提示（追加到 system / 重试消息里）。
     * 明确要求「删除这些细节」，且**不得替换成另一种修辞**。
     */
    fun retryHint(evaluation: PlfReplyEvaluation): String {
        if (!evaluation.hardFailed) return ""
        val terms = evaluation.blockingSnippets.joinToString("、")
        return buildString {
            append("【必须修正：上一版出现了没有本轮事实依据的内容】\n")
            append("以下具体细节/人物关系在本轮上下文里找不到依据：")
            append(terms.ifBlank { "（见上文）" })
            append("。\n")
            append("请重写：直接删除包含这些内容的整句，不要换成别的修辞或换一种说法补回来；")
            append("没有依据的数字、次数、称呼、共同经历一律不写。")
        }
    }

    /**
     * 兜底：按句删除命中硬规则片段的句子（不替换修辞）。
     * - 先把片段按 `/` 拆开（如称呼检测可能给出 `长官/老板`）；
     * - 保留不含任何硬片段的句子，按原句尾标点拼回；
     * - 无法定位片段（或删后为空）时返回空串，调用方应回退到非生成内容，绝不输出编造细节。
     */
    fun stripHardSentences(text: String, evaluation: PlfReplyEvaluation): String {
        if (!evaluation.hardFailed) return text
        val terms = evaluation.blockingSnippets
            .flatMap { it.split('/') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (terms.isEmpty()) return text
        val sentences = PlfText.sentences(text)
        if (sentences.isEmpty()) return if (terms.any { text.contains(it) }) "" else text
        val kept = sentences.filter { sentence -> terms.none { term -> sentence.text.contains(term) } }
        if (kept.size == sentences.size) {
            // 片段跨越句边界（如空格分句的整段命中）：整段都不可信，返回空让调用方兜底。
            return if (terms.any { text.contains(it) }) "" else text
        }
        return kept.joinToString("") { it.text + it.endMark }.trim()
    }
}
