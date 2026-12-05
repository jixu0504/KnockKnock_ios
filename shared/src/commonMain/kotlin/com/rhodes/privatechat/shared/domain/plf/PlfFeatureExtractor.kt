package com.rhodes.privatechat.shared.domain.plf

/**
 * 单条样本的本机分析快照（七维提取的中间结果，纯数据，可在单测里逐项断言）。
 */
data class PlfSampleAnalysis(
    val sampleId: Long,
    val text: String,
    val contexts: Set<String>,
    val charLength: Int,
    val sentences: List<PlfSentence>,
    val fragmentRatio: Double,
    val hasFirstPerson: Boolean,
    val question: Boolean,
    val exclamation: Boolean,
    val punctuation: Map<Char, Int>,
    val emojis: List<PlfEmoji>,
    val spaceBreak: Boolean,
    val newline: Boolean,
    val bracket: Boolean,
    val terminalChar: Char?,
    val pragmatic: String,
    /** 命中的情绪维度（direct/body/self_deprecation/irony/exaggeration/absurd/plain/understatement/hidden）。 */
    val emotional: Set<String>,
    /** 情绪维度 → 命中词（供证据与 Prompt 附加信息）。 */
    val emotionalTerms: Map<String, List<String>>,
    val background: Boolean,
    val causalCount: Int,
    val detailMatched: Boolean,
    val narrativeComplete: Boolean,
    val topicJump: Boolean,
    /** 负向检测器 key → 触发片段（用于证据）。 */
    val negativeHits: Map<String, String>,
    val repeatStructure: Boolean,
    val coordination: Boolean,
)

/** 提取产物：特征草稿 + 每条样本的情境 + 命中的负向检测器。 */
data class PlfExtractionResult(
    val features: List<PlfFeatureDraft>,
    val sampleContexts: Map<Long, Set<String>>,
    val negativeDetectors: Set<String>,
    val sampleCount: Int,
)

/**
 * 七维语言特征提取器（**纯函数、零模型调用**，任务书 §3 / 设计文档 §3.1）。
 *
 * | 维度 | 说明 |
 * |---|---|
 * | Lexical | 语气词、网络语、CJK 2~4 字高频词/短语、中英混排、私人化表达、不喜欢用词 |
 * | Syntactic | 长度均值/中位数/P25/P75、短中长分布、碎片句率、主语省略率、重复/并列、疑问/陈述/感叹 |
 * | Orthographic | 标点频率、句尾句号率、空格断句、换行、括号、emoji 类型/频率/位置 |
 * | Pragmatic | 9 类表达行为分布（规则打分，取最高） |
 * | Emotional | 直接情绪/身体感受/自嘲/反讽/夸张/荒诞/平淡/轻描淡写/情绪隐藏（并记录情境） |
 * | Discourse | 背景交代、因果密度、细节选择、narrative_completion_tendency、话题跳转、开头/结尾习惯 |
 * | Negative | 13 个内置检测器（任务书 §3.7 的 9 条 + 设计文档 §3.2 的检测器口径） |
 *
 * 提取器不读库、不写库：由 [PlfRebuilder] 负责落库与置信度。
 */
class PlfFeatureExtractor(
    private val contextLexicon: PlfContextLexicon = PlfContextLexicon.DEFAULT,
    private val particleWords: List<String> = PlfWordLists.PARTICLES,
    private val slangWords: List<String> = PlfWordLists.SLANG,
) {

    /** 每条特征最多保留的证据条数（避免 100 样本 × 110 特征把证据表撑爆）。 */
    private val evidenceLimit = 6

    fun extract(
        ownerId: String,
        samples: List<PlfSample>,
        contextsBySample: Map<Long, Set<String>> = emptyMap(),
        nowMs: Long = 0L,
        explicitDislikedTerms: Set<String> = emptySet(),
    ): PlfExtractionResult {
        val analyses = samples.map { sample ->
            val contexts = contextsBySample[sample.id]?.takeIf { it.isNotEmpty() }
                ?: contextLexicon.classify(sample.text)
            analyze(sample, contexts)
        }
        val features = mutableListOf<PlfFeatureDraft>()
        features += lexicalFeatures(analyses, nowMs)
        features += syntacticFeatures(analyses, nowMs)
        features += orthographicFeatures(analyses, nowMs)
        features += pragmaticFeatures(analyses, nowMs)
        features += emotionalFeatures(analyses, nowMs)
        features += discourseFeatures(analyses, nowMs)
        features += negativeFeatures(analyses, nowMs)
        features += explicitDislikedFeatures(explicitDislikedTerms, analyses, nowMs)

        return PlfExtractionResult(
            features = features,
            sampleContexts = analyses.associate { it.sampleId to it.contexts },
            negativeDetectors = analyses.flatMap { it.negativeHits.keys }.toSet(),
            sampleCount = analyses.size,
        )
    }

    /** 单条样本分析（公开给单测：提取正确性可以按维度逐项断言）。 */
    fun analyze(sample: PlfSample, contexts: Set<String>? = null): PlfSampleAnalysis {
        val text = sample.text
        val resolvedContexts = contexts?.takeIf { it.isNotEmpty() } ?: contextLexicon.classify(text)
        val sentences = PlfText.sentences(text)
        val emojis = PlfText.emojis(text)
        val punct = linkedMapOf<Char, Int>()
        for (ch in text) {
            if (PlfText.isPunct(ch)) punct[ch] = (punct[ch] ?: 0) + 1
        }
        val fragments = sentences.count { PlfText.isFragmentSentence(it) }
        val emotionalTerms = emotionalTermsOf(text)
        val emotional = emotionalTerms.keys
        val background = PlfText.containsAny(text, PlfWordLists.BACKGROUND)
        val causal = PlfText.matchedTerms(text, PlfWordLists.CAUSAL)
        val consequence = PlfText.containsAny(text, PlfWordLists.CONSEQUENCE)
        val terminal = PlfText.lastVisibleChar(text)

        return PlfSampleAnalysis(
            sampleId = sample.id,
            text = text,
            contexts = resolvedContexts,
            charLength = PlfText.visibleLength(text),
            sentences = sentences,
            fragmentRatio = if (sentences.isEmpty()) 0.0 else fragments.toDouble() / sentences.size,
            hasFirstPerson = text.contains('我'),
            question = sentences.any { it.endMark == "？" || it.endMark == "?" },
            exclamation = sentences.any { it.endMark == "！" || it.endMark == "!" },
            punctuation = punct,
            emojis = emojis,
            spaceBreak = text.contains(' ') && PlfText.spacedSegments(text).size >= 2,
            newline = text.contains('\n'),
            bracket = PlfText.containsAny(text, listOf("（", "(", "【", "[", "「", "《")),
            terminalChar = terminal,
            pragmatic = PlfPragmatic.classify(text),
            emotional = emotional,
            emotionalTerms = emotionalTerms,
            background = background,
            causalCount = causal.sumOf { PlfText.countOccurrences(text, it) },
            detailMatched = PlfText.containsAny(text, PlfWordLists.DETAIL_MARKERS) || text.any { it.isDigit() },
            narrativeComplete = background && consequence && sentences.size >= 2,
            topicJump = PlfText.containsAny(text, PlfWordLists.TOPIC_JUMP),
            negativeHits = detectNegative(text, sentences, emojis, causal.size),
            repeatStructure = PlfText.hasRepeatStructure(text),
            coordination = PlfText.hasCoordination(text),
        )
    }

    // ==================================================================
    // Lexical
    // ==================================================================

    private fun lexicalFeatures(analyses: List<PlfSampleAnalysis>, nowMs: Long): List<PlfFeatureDraft> {
        if (analyses.isEmpty()) return emptyList()
        val out = mutableListOf<PlfFeatureDraft>()
        val total = analyses.size

        // 语气词 / 网络语：逐词一条特征（命中 1 次也记，但样本数少 → observed）。
        for (term in particleWords + slangWords) {
            val hits = analyses.filter { it.text.contains(term) }
            if (hits.isEmpty()) continue
            val key = if (term in particleWords) PlfFeatureKeys.particle(term) else PlfFeatureKeys.slang(term)
            val occurrences = analyses.sumOf { PlfText.countOccurrences(it.text, term) }
            val positions = linkedMapOf<String, Int>()
            hits.forEach { a ->
                var from = 0
                while (true) {
                    val idx = a.text.indexOf(term, from)
                    if (idx < 0) break
                    val pos = PlfText.positionOf(a.text, idx)
                    positions[pos] = (positions[pos] ?: 0) + 1
                    from = idx + term.length
                }
            }
            val dominant = positions.entries.maxByOrNull { it.value }?.key ?: "mid"
            out += draft(
                key = key,
                category = PlfCategory.LEXICAL,
                value = PlfFeatureValue(
                    value = PlfText.ratio(hits.size, total),
                    count = occurrences,
                    samples = hits.size,
                    extra = positions.mapValues { it.value.toString() } + mapOf("position" to dominant),
                ),
                occurrenceCount = occurrences,
                sampleCount = hits.size,
                analyses = hits,
                term = term,
                nowMs = nowMs,
                origin = PlfOrigin.OBSERVED,
            )
        }

        // CJK 2~4 字高频词/短语：文档频率 + 出现次数排名，只留可能成为「说法」的候选。
        val stats = linkedMapOf<String, NgramStat>()
        for (a in analyses) {
            for (n in 2..4) {
                for (term in PlfText.ngrams(a.text, n)) {
                    if (term in PlfWordLists.NGRAM_BLACKLIST) continue
                    if (term.all { it in PlfWordLists.FUNCTION_CHARS }) continue
                    val st = stats.getOrPut(term) { NgramStat(term, n) }
                    st.occurrences++
                    if (st.sampleIds.add(a.sampleId)) st.samples++
                }
            }
        }
        val minSamples = if (total <= 1) 1 else 2
        val ranked = stats.values
            .filter { it.samples >= minSamples && it.occurrences >= 2 }
            .sortedWith(
                compareByDescending<NgramStat> { it.samples * 10 + it.occurrences }
                    .thenBy { it.term },
            )
        val picked = mutableSetOf<String>()
        val limits = mapOf(2 to 10, 3 to 8, 4 to 6)
        for ((n, limit) in limits) {
            ranked.filter { it.n == n }.take(limit).forEach { picked += it.term }
        }
        picked.forEach { term ->
            val st = stats.getValue(term)
            val hits = analyses.filter { it.sampleId in st.sampleIds }
            out += draft(
                key = PlfFeatureKeys.phrase(term),
                category = PlfCategory.LEXICAL,
                value = PlfFeatureValue(
                    value = PlfText.ratio(st.samples, total),
                    count = st.occurrences,
                    samples = st.samples,
                    extra = mapOf("length" to st.n.toString()),
                ),
                occurrenceCount = st.occurrences,
                sampleCount = st.samples,
                analyses = hits,
                term = term,
                nowMs = nowMs,
                origin = PlfOrigin.OBSERVED,
            )
        }

        // 中英混排
        val latinHits = analyses.filter { PlfText.hasLatinLetter(it.text) && PlfText.hasCjk(it.text) }
        if (latinHits.isNotEmpty()) {
            out += draft(
                key = PlfFeatureKeys.LEXICAL_CODE_SWITCHING,
                category = PlfCategory.LEXICAL,
                value = PlfFeatureValue(PlfText.ratio(latinHits.size, total), latinHits.size, latinHits.size),
                occurrenceCount = latinHits.size,
                sampleCount = latinHits.size,
                analyses = latinHits,
                nowMs = nowMs,
                origin = PlfOrigin.OBSERVED,
            )
        }

        // 私人化表达（「我的 / 我家 / 我们 / 我这儿」类领属）
        val possessiveTerms = listOf("我的", "我家", "我们", "我这儿", "我那头", "我这")
        val possessiveHits = analyses.filter { PlfText.containsAny(it.text, possessiveTerms) }
        if (possessiveHits.isNotEmpty()) {
            out += draft(
                key = PlfFeatureKeys.LEXICAL_POSSESSIVE,
                category = PlfCategory.LEXICAL,
                value = PlfFeatureValue(PlfText.ratio(possessiveHits.size, total), possessiveHits.size, possessiveHits.size),
                occurrenceCount = possessiveHits.size,
                sampleCount = possessiveHits.size,
                analyses = possessiveHits,
                nowMs = nowMs,
                origin = PlfOrigin.OBSERVED,
            )
        }
        return out
    }

    // ==================================================================
    // Syntactic
    // ==================================================================

    private fun syntacticFeatures(analyses: List<PlfSampleAnalysis>, nowMs: Long): List<PlfFeatureDraft> {
        if (analyses.isEmpty()) return emptyList()
        val out = mutableListOf<PlfFeatureDraft>()
        val total = analyses.size
        val lengths = analyses.map { it.charLength }
        fun ratioFeature(key: String, hits: List<PlfSampleAnalysis>) {
            out += draft(
                key = key,
                category = PlfCategory.SYNTACTIC,
                value = PlfFeatureValue(PlfText.ratio(hits.size, total), hits.size, hits.size),
                occurrenceCount = hits.size,
                sampleCount = hits.size,
                analyses = hits,
                nowMs = nowMs,
                origin = PlfOrigin.OBSERVED,
            )
        }
        fun statFeature(key: String, value: Double) {
            out += draft(
                key = key,
                category = PlfCategory.SYNTACTIC,
                value = PlfFeatureValue(value, total, total),
                occurrenceCount = total,
                sampleCount = total,
                analyses = analyses,
                nowMs = nowMs,
                origin = PlfOrigin.OBSERVED,
            )
        }

        statFeature(PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN, PlfText.mean(lengths))
        statFeature(PlfFeatureKeys.SYNTACTIC_LENGTH_MEDIAN, PlfText.median(lengths))
        statFeature(PlfFeatureKeys.SYNTACTIC_LENGTH_P25, PlfText.percentile(lengths, 25.0))
        statFeature(PlfFeatureKeys.SYNTACTIC_LENGTH_P75, PlfText.percentile(lengths, 75.0))
        ratioFeature(PlfFeatureKeys.SYNTACTIC_SHORT_RATIO, analyses.filter { it.charLength <= 8 })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_MID_RATIO, analyses.filter { it.charLength in 9..25 })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_LONG_RATIO, analyses.filter { it.charLength >= 26 })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_FRAGMENT_RATIO, analyses.filter { it.fragmentRatio > 0.0 })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_SUBJECT_OMISSION, analyses.filter { !it.hasFirstPerson })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_FIRST_PERSON, analyses.filter { it.hasFirstPerson })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_REPEAT, analyses.filter { it.repeatStructure })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_COORDINATION, analyses.filter { it.coordination })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_QUESTION, analyses.filter { it.question })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_EXCLAMATION, analyses.filter { it.exclamation })
        ratioFeature(PlfFeatureKeys.SYNTACTIC_STATEMENT, analyses.filter { !it.question && !it.exclamation })
        return out
    }

    // ==================================================================
    // Orthographic
    // ==================================================================

    private fun orthographicFeatures(analyses: List<PlfSampleAnalysis>, nowMs: Long): List<PlfFeatureDraft> {
        if (analyses.isEmpty()) return emptyList()
        val out = mutableListOf<PlfFeatureDraft>()
        val total = analyses.size

        // 标点频率：按覆盖样本数排序取前 10 个标点。
        val markStats = linkedMapOf<Char, MutableList<PlfSampleAnalysis>>()
        val markCounts = linkedMapOf<Char, Int>()
        analyses.forEach { a ->
            a.punctuation.forEach { (mark, count) ->
                markStats.getOrPut(mark) { mutableListOf() } += a
                markCounts[mark] = (markCounts[mark] ?: 0) + count
            }
        }
        markStats.entries
            .sortedByDescending { it.value.size }
            .take(10)
            .forEach { (mark, hits) ->
                out += draft(
                    key = PlfFeatureKeys.punct(mark),
                    category = PlfCategory.ORTHOGRAPHIC,
                    value = PlfFeatureValue(
                        PlfText.ratio(hits.size, total),
                        markCounts[mark] ?: hits.size,
                        hits.size,
                        extra = mapOf("per_sample" to (PlfText.ratio(markCounts[mark] ?: 0, total)).toString()),
                    ),
                    occurrenceCount = markCounts[mark] ?: hits.size,
                    sampleCount = hits.size,
                    analyses = hits,
                    nowMs = nowMs,
                    origin = PlfOrigin.OBSERVED,
                )
            }

        fun ratioFeature(key: String, hits: List<PlfSampleAnalysis>, extra: Map<String, String> = emptyMap()) {
            out += draft(
                key = key,
                category = PlfCategory.ORTHOGRAPHIC,
                value = PlfFeatureValue(PlfText.ratio(hits.size, total), hits.size, hits.size, extra),
                occurrenceCount = hits.size,
                sampleCount = hits.size,
                analyses = hits,
                nowMs = nowMs,
                origin = PlfOrigin.OBSERVED,
            )
        }

        ratioFeature(PlfFeatureKeys.ORTHOGRAPHIC_TERMINAL_PERIOD, analyses.filter { it.terminalChar == '。' })
        ratioFeature(
            PlfFeatureKeys.ORTHOGRAPHIC_TERMINAL_ANY,
            analyses.filter { it.terminalChar?.let { c -> c in PlfText.SENTENCE_END_MARKS } == true },
        )
        ratioFeature(PlfFeatureKeys.ORTHOGRAPHIC_SPACE_BREAK, analyses.filter { it.spaceBreak })
        ratioFeature(PlfFeatureKeys.ORTHOGRAPHIC_NEWLINE, analyses.filter { it.newline })
        ratioFeature(PlfFeatureKeys.ORTHOGRAPHIC_BRACKET, analyses.filter { it.bracket })

        // emoji：总使用率 + 类型 + 位置
        val emojiHits = analyses.filter { it.emojis.isNotEmpty() }
        if (emojiHits.isNotEmpty()) {
            ratioFeature(
                PlfFeatureKeys.ORTHOGRAPHIC_EMOJI,
                emojiHits,
                extra = mapOf("total" to emojiHits.sumOf { it.emojis.size }.toString()),
            )
            val byType = linkedMapOf<String, MutableList<PlfSampleAnalysis>>()
            val typeCounts = linkedMapOf<String, Int>()
            emojiHits.forEach { a ->
                a.emojis.forEach { e ->
                    byType.getOrPut(e.type) { mutableListOf() } += a
                    typeCounts[e.type] = (typeCounts[e.type] ?: 0) + 1
                }
            }
            byType.forEach { (type, hits) ->
                val distinct = hits.distinctBy { it.sampleId }
                ratioFeature(
                    PlfFeatureKeys.emojiType(type),
                    distinct,
                    extra = mapOf("count" to (typeCounts[type] ?: distinct.size).toString()),
                )
            }
            ratioFeature(
                PlfFeatureKeys.ORTHOGRAPHIC_EMOJI_END,
                emojiHits.filter { a -> a.emojis.any { it.atEnd } },
            )
            ratioFeature(
                PlfFeatureKeys.ORTHOGRAPHIC_EMOJI_START,
                emojiHits.filter { a -> a.emojis.any { it.atStart } },
            )
        }
        return out
    }

    // ==================================================================
    // Pragmatic
    // ==================================================================

    private fun pragmaticFeatures(analyses: List<PlfSampleAnalysis>, nowMs: Long): List<PlfFeatureDraft> {
        if (analyses.isEmpty()) return emptyList()
        val out = mutableListOf<PlfFeatureDraft>()
        val total = analyses.size
        val grouped = analyses.groupBy { it.pragmatic }
        PlfPragmatic.ALL.forEach { category ->
            val hits = grouped[category] ?: return@forEach
            out += draft(
                key = PlfFeatureKeys.pragmatic(category),
                category = PlfCategory.PRAGMATIC,
                value = PlfFeatureValue(PlfText.ratio(hits.size, total), hits.size, hits.size),
                occurrenceCount = hits.size,
                sampleCount = hits.size,
                analyses = hits,
                nowMs = nowMs,
                origin = PlfOrigin.INFERRED,
            )
        }
        return out
    }

    // ==================================================================
    // Emotional
    // ==================================================================

    private fun emotionalTermsOf(text: String): Map<String, List<String>> {
        val out = linkedMapOf<String, List<String>>()
        fun put(dim: String, terms: List<String>) {
            if (terms.isNotEmpty()) out[dim] = terms
        }
        put("direct", PlfText.matchedTerms(text, PlfWordLists.DIRECT_EMOTION))
        put("body", PlfText.matchedTerms(text, PlfWordLists.BODY_SENSATION))
        put("self_deprecation", PlfText.matchedTerms(text, PlfWordLists.SELF_DEPRECATION))
        put("irony", PlfText.matchedTerms(text, PlfWordLists.IRONY_MARKERS))
        put("exaggeration", PlfText.matchedTerms(text, PlfWordLists.EXAGGERATION))
        put("absurd", PlfText.matchedTerms(text, PlfWordLists.ABSURD))
        put("understatement", PlfText.matchedTerms(text, PlfWordLists.UNDERSTATEMENT))

        val direct = out["direct"].orEmpty()
        val hidden = PlfText.matchedTerms(text, PlfWordLists.EMOTION_HIDING)
        if (hidden.isNotEmpty() && direct.isEmpty()) out["hidden"] = hidden
        val plain = direct.isEmpty() &&
            out["exaggeration"].isNullOrEmpty() &&
            out["absurd"].isNullOrEmpty() &&
            PlfText.emojis(text).isEmpty() &&
            !text.contains('！') && !text.contains('!')
        if (plain) out["plain"] = emptyList()
        return out
    }

    private fun emotionalFeatures(analyses: List<PlfSampleAnalysis>, nowMs: Long): List<PlfFeatureDraft> {
        if (analyses.isEmpty()) return emptyList()
        val out = mutableListOf<PlfFeatureDraft>()
        val total = analyses.size
        val keys = listOf(
            "direct" to PlfFeatureKeys.EMOTIONAL_DIRECT,
            "body" to PlfFeatureKeys.EMOTIONAL_BODY,
            "self_deprecation" to PlfFeatureKeys.EMOTIONAL_SELF_DEPRECATION,
            "irony" to PlfFeatureKeys.EMOTIONAL_IRONY,
            "exaggeration" to PlfFeatureKeys.EMOTIONAL_EXAGGERATION,
            "absurd" to PlfFeatureKeys.EMOTIONAL_ABSURD,
            "plain" to PlfFeatureKeys.EMOTIONAL_PLAIN,
            "understatement" to PlfFeatureKeys.EMOTIONAL_UNDERSTATEMENT,
            "hidden" to PlfFeatureKeys.EMOTIONAL_HIDDEN,
        )
        for ((dim, key) in keys) {
            val hits = analyses.filter { dim in it.emotional }
            if (hits.isEmpty()) continue
            val topTerms = hits.flatMap { it.emotionalTerms[dim].orEmpty() }
                .groupingBy { it }.eachCount()
                .entries.sortedByDescending { it.value }
                .take(3).joinToString("/") { it.key }
            out += draft(
                key = key,
                category = PlfCategory.EMOTIONAL,
                value = PlfFeatureValue(
                    value = PlfText.ratio(hits.size, total),
                    count = hits.size,
                    samples = hits.size,
                    extra = if (topTerms.isBlank()) emptyMap() else mapOf("terms" to topTerms),
                ),
                occurrenceCount = hits.size,
                sampleCount = hits.size,
                analyses = hits,
                term = hits.firstNotNullOfOrNull { it.emotionalTerms[dim]?.firstOrNull() },
                nowMs = nowMs,
                origin = PlfOrigin.INFERRED,
            )
        }
        return out
    }

    // ==================================================================
    // Discourse
    // ==================================================================

    private fun discourseFeatures(analyses: List<PlfSampleAnalysis>, nowMs: Long): List<PlfFeatureDraft> {
        if (analyses.isEmpty()) return emptyList()
        val out = mutableListOf<PlfFeatureDraft>()
        val total = analyses.size
        fun ratioFeature(
            key: String,
            hits: List<PlfSampleAnalysis>,
            extra: Map<String, String> = emptyMap(),
            countOverride: Int = hits.size,
        ) {
            out += draft(
                key = key,
                category = PlfCategory.DISCOURSE,
                value = PlfFeatureValue(PlfText.ratio(hits.size, total), countOverride, hits.size, extra),
                occurrenceCount = countOverride,
                sampleCount = hits.size,
                analyses = hits,
                nowMs = nowMs,
                origin = PlfOrigin.INFERRED,
            )
        }

        ratioFeature(PlfFeatureKeys.DISCOURSE_BACKGROUND, analyses.filter { it.background })
        ratioFeature(PlfFeatureKeys.DISCOURSE_TOPIC_JUMP, analyses.filter { it.topicJump })

        val causalTotal = analyses.sumOf { it.causalCount }
        val sentenceTotal = analyses.sumOf { it.sentences.size }.coerceAtLeast(1)
        out += draft(
            key = PlfFeatureKeys.DISCOURSE_CAUSAL,
            category = PlfCategory.DISCOURSE,
            value = PlfFeatureValue(PlfText.ratio(causalTotal, sentenceTotal), causalTotal, total),
            occurrenceCount = causalTotal,
            sampleCount = total,
            analyses = analyses,
            nowMs = nowMs,
            origin = PlfOrigin.INFERRED,
        )
        ratioFeature(PlfFeatureKeys.DISCOURSE_DETAIL, analyses.filter { it.detailMatched })
        ratioFeature(
            PlfFeatureKeys.DISCOURSE_NARRATIVE_COMPLETION,
            analyses.filter { it.narrativeComplete },
            extra = mapOf("complete" to analyses.count { it.narrativeComplete }.toString()),
        )

        // 开头习惯：取前 2 个可见字判断，按命中样本数取前 2 类。
        val openings = linkedMapOf<String, MutableList<PlfSampleAnalysis>>()
        analyses.forEach { a ->
            val lead = PlfText.leadingVisible(a.text, 4)
            val kind = PlfWordLists.OPENING_KINDS.entries.firstOrNull { (_, words) ->
                words.any { it.isNotEmpty() && lead.startsWith(it) }
            }?.key ?: "noun"
            openings.getOrPut(kind) { mutableListOf() } += a
        }
        openings.entries.sortedByDescending { it.value.size }.take(2).forEach { (kind, hits) ->
            out += draft(
                key = PlfFeatureKeys.opening(kind),
                category = PlfCategory.DISCOURSE,
                value = PlfFeatureValue(PlfText.ratio(hits.size, total), hits.size, hits.size),
                occurrenceCount = hits.size,
                sampleCount = hits.size,
                analyses = hits,
                nowMs = nowMs,
                origin = PlfOrigin.INFERRED,
            )
        }

        // 结尾习惯：emoji > 标点 > 语气词 > 无标点，取前 2 类。
        val closings = linkedMapOf<String, MutableList<PlfSampleAnalysis>>()
        analyses.forEach { a ->
            val kind = when {
                a.emojis.any { it.atEnd } -> "emoji"
                a.terminalChar == '。' || a.terminalChar == '.' -> "period"
                a.terminalChar == '！' || a.terminalChar == '!' -> "exclamation"
                a.terminalChar == '？' || a.terminalChar == '?' -> "question"
                a.terminalChar == '…' -> "ellipsis"
                a.terminalChar != null && a.terminalChar.toString().let {
                    it in listOf("啊", "吧", "呢", "了", "嘛", "呀", "哦")
                } -> "particle"
                else -> "none"
            }
            closings.getOrPut(kind) { mutableListOf() } += a
        }
        closings.entries.sortedByDescending { it.value.size }.take(2).forEach { (kind, hits) ->
            out += draft(
                key = PlfFeatureKeys.closing(kind),
                category = PlfCategory.DISCOURSE,
                value = PlfFeatureValue(PlfText.ratio(hits.size, total), hits.size, hits.size),
                occurrenceCount = hits.size,
                sampleCount = hits.size,
                analyses = hits,
                nowMs = nowMs,
                origin = PlfOrigin.INFERRED,
            )
        }
        return out
    }

    // ==================================================================
    // Negative
    // ==================================================================

    private fun negativeFeatures(analyses: List<PlfSampleAnalysis>, nowMs: Long): List<PlfFeatureDraft> {
        if (analyses.isEmpty()) return emptyList()
        val out = mutableListOf<PlfFeatureDraft>()
        val total = analyses.size
        PlfFeatureKeys.NEGATIVE_DETECTORS.forEach { detector ->
            val hits = analyses.filter { detector in it.negativeHits }
            if (hits.isEmpty()) return@forEach
            val excerpts = hits.map {
                PlfEvidenceHit(it.sampleId, PlfText.excerptOf(it.text), it.contexts.firstOrNull() ?: "")
            }.take(evidenceLimit)
            out += PlfFeatureDraft(
                featureKey = detector,
                category = PlfCategory.NEGATIVE,
                name = PlfFeatureKeys.humanName(detector),
                value = PlfFeatureValue(
                    value = PlfText.ratio(hits.size, total),
                    count = hits.size,
                    samples = hits.size,
                    extra = mapOf("hitSamples" to hits.size.toString()),
                ),
                occurrenceCount = hits.size,
                sampleCount = hits.size,
                contexts = hits.flatMap { it.contexts }.toSet(),
                origin = PlfOrigin.INFERRED,
                evidence = excerpts,
                firstSeenAt = nowMs,
                lastObservedAt = nowMs,
            )
        }
        return out
    }

    /**
     * 内置负向检测器（规则式，全部可在单测里造样本命中）。
     * 返回 detectorKey → 触发片段（证据用）。
     */
    fun detectNegative(
        text: String,
        sentences: List<PlfSentence>,
        emojis: List<PlfEmoji>,
        causalTermCount: Int,
    ): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val visible = PlfText.visibleLength(text)
        val segments = PlfText.spacedSegments(text)

        // 1) 强行包袱：空格分三段、末段短、且用「又是/结果/然后」这类起包袱的词开头。
        if (segments.size == 3 && PlfText.visibleLength(segments.last()) <= 10 &&
            PlfText.containsAny(text, listOf("又是", "结果", "然后", "怎么"))
        ) {
            out[PlfFeatureKeys.NEGATIVE_FORCED_PUNCHLINE] = segments.last()
        }

        // 2) 三段式段子：空格断成恰好 3 段（含整句仍然成立的短段）。
        if (segments.size == 3) {
            out[PlfFeatureKeys.NEGATIVE_THREE_PART_JOKE] = segments.joinToString(" ")
        }

        // 3) 强行幽默：短文本里堆 ≥2 个幽默标记。
        val humor = PlfText.matchedTerms(text, listOf("笑死", "哈哈", "绷不住", "乐死", "绝了", "好耶"))
        if (humor.size >= 2 && visible <= 40) {
            out[PlfFeatureKeys.NEGATIVE_FORCED_HUMOR] = humor.joinToString("/")
        }

        // 4) 无依据具体细节 / 数字（任务书反例必须命中）。
        val countPattern = Regex(
            "第?[0-9一二三四五六七八九十百千零两]+\\s*(碗|次|天|个|杯|公里|斤|块|元|岁|遍|轮|包|袋|瓶|盘|份)",
        )
        val countMatch = countPattern.find(text)
        val hasImmediateEvidence = PlfText.containsAny(
            text,
            listOf("今天", "今早", "刚刚", "刚才", "这次", "本轮", "昨天", "前天", "生日那天"),
        )
        if (countMatch != null && !hasImmediateEvidence) {
            out[PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY] = countMatch.value
        }

        // 5) 虚构人物关系：出现需要上下文支撑的称呼词。
        val addresses = PlfText.matchedTerms(text, PlfWordLists.ADDRESS_TERMS)
        if (addresses.isNotEmpty()) {
            out[PlfFeatureKeys.NEGATIVE_INVENTED_RELATIONSHIP] = addresses.joinToString("/")
        }

        // 6) 过度解释：因果词 ≥2 且句子多、篇幅长。
        if (causalTermCount >= 2 && sentences.size >= 3 && visible >= 60) {
            out[PlfFeatureKeys.NEGATIVE_OVER_EXPLANATION] = "causal=$causalTermCount,sentences=${sentences.size}"
        }

        // 7) 过度修饰：比喻框架 ≥2，或比喻框架 + 的 ≥4。
        val stylistic = PlfText.matchedTerms(text, PlfWordLists.OVER_STYLIZATION)
        if (stylistic.size >= 2 || (stylistic.isNotEmpty() && PlfText.countOccurrences(text, "的") >= 4)) {
            out[PlfFeatureKeys.NEGATIVE_OVER_STYLIZATION] = stylistic.joinToString("/")
        }

        // 8) 强行正能量
        val positivity = PlfText.matchedTerms(text, PlfWordLists.FORCED_POSITIVITY)
        if (positivity.isNotEmpty()) {
            out[PlfFeatureKeys.NEGATIVE_FORCED_POSITIVITY] = positivity.joinToString("/")
        }

        val lastSentence = sentences.lastOrNull()?.text.orEmpty()
        // 9) 人生感悟结尾
        val lesson = PlfText.matchedTerms(lastSentence, PlfWordLists.LIFE_LESSON)
        if (lesson.isNotEmpty()) {
            out[PlfFeatureKeys.NEGATIVE_LIFE_LESSON] = lesson.joinToString("/")
        }
        // 10) 套话结尾
        val tail = PlfText.leadingVisible(lastSentence, 4)
        if (tail.isNotEmpty() && PlfWordLists.GENERIC_TAILS.any { tail.startsWith(it) }) {
            out[PlfFeatureKeys.NEGATIVE_GENERIC_ENDING] = tail
        }

        // 11) 网络语堆积：同一条里 ≥3 个不同的网络语。
        val slang = PlfText.matchedTerms(text, PlfWordLists.SLANG)
        if (slang.size >= 3) {
            out[PlfFeatureKeys.NEGATIVE_EXCESSIVE_SLANG] = slang.joinToString("/")
        }

        // 12) 重复句式：相邻两句前两字相同（同一模板复用）。
        if (sentences.size >= 2) {
            val leads = sentences.map { PlfText.leadingVisible(it.text, 2) }
            if (leads.size >= 2 && leads.zipWithNext().any { (a, b) -> a.length >= 2 && a == b }) {
                out[PlfFeatureKeys.NEGATIVE_REPEATED_TEMPLATE] = leads.joinToString("/")
            }
        }

        // 13) 情绪过载：叠感叹号 / 多个感叹句 / 夸张词堆叠。
        val exclamations = text.count { it == '！' || it == '!' }
        val exaggeration = PlfText.matchedTerms(text, PlfWordLists.EXAGGERATION)
        if (exclamations >= 3 || text.contains("！！") || (exaggeration.size >= 2 && emojis.isNotEmpty())) {
            out[PlfFeatureKeys.NEGATIVE_EMOTIONAL_OVERSTATEMENT] = "exclamations=$exclamations,exaggeration=${exaggeration.size}"
        }
        return out
    }

    // ==================================================================
    // Explicit disliked（用户明确否定 → 高优先级，直接 stable）
    // ==================================================================

    private fun explicitDislikedFeatures(
        terms: Set<String>,
        analyses: List<PlfSampleAnalysis>,
        nowMs: Long,
    ): List<PlfFeatureDraft> = terms.filter { it.isNotBlank() }.map { term ->
        val hits = analyses.filter { it.text.contains(term) }
        PlfFeatureDraft(
            featureKey = PlfFeatureKeys.disliked(term),
            category = PlfCategory.LEXICAL,
            name = PlfFeatureKeys.humanName(PlfFeatureKeys.disliked(term)),
            value = PlfFeatureValue(
                value = PlfText.ratio(hits.size, analyses.size),
                count = hits.size,
                samples = hits.size,
                extra = mapOf("source" to "explicit_user"),
            ),
            occurrenceCount = hits.size,
            sampleCount = hits.size,
            contexts = hits.flatMap { it.contexts }.toSet(),
            origin = PlfOrigin.EXPLICIT_USER,
            evidence = hits.map {
                PlfEvidenceHit(it.sampleId, PlfText.excerptForTerm(it.text, term), it.contexts.firstOrNull() ?: "")
            }.take(evidenceLimit),
            firstSeenAt = nowMs,
            lastObservedAt = nowMs,
        )
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private fun draft(
        key: String,
        category: PlfCategory,
        value: PlfFeatureValue,
        occurrenceCount: Int,
        sampleCount: Int,
        analyses: List<PlfSampleAnalysis>,
        term: String? = null,
        nowMs: Long,
        origin: PlfOrigin,
    ): PlfFeatureDraft {
        val contexts = analyses.flatMap { it.contexts }.toSet()
        val evidence = analyses
            .distinctBy { it.sampleId }
            .take(evidenceLimit)
            .map { a ->
                val excerpt = if (term != null) PlfText.excerptForTerm(a.text, term) else PlfText.excerptOf(a.text)
                PlfEvidenceHit(a.sampleId, excerpt, a.contexts.firstOrNull() ?: "")
            }
        return PlfFeatureDraft(
            featureKey = key,
            category = category,
            name = PlfFeatureKeys.humanName(key),
            value = value.copy(samples = value.samples.coerceAtLeast(0)),
            occurrenceCount = occurrenceCount,
            sampleCount = sampleCount,
            contexts = contexts,
            origin = origin,
            evidence = evidence,
            firstSeenAt = nowMs,
            lastObservedAt = nowMs,
        )
    }

    private data class NgramStat(
        val term: String,
        val n: Int,
    ) {
        var occurrences: Int = 0
        var samples: Int = 0
        val sampleIds: MutableSet<Long> = mutableSetOf()
    }
}