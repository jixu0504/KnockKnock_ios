package com.rhodes.privatechat.shared.domain.plf

/**
 * 人设口吻推断（纯本机规则，task-37）。
 *
 * 输入：角色人设文本（`privatePrompt` / `description` / `groupPrompt` / 标题 / 标签）。
 * 输出：`origin=inferred`、**低置信度**（0.7 基调 × inferred 权重 0.5 = **0.35**）、`status=observed`
 * 的口吻特征 + 一组「默认口吻预设答案」，供 [PlfColdStart] 自动生成初值。
 *
 * 原因（产品口径）：用户不会手工填问卷、也不会自己清洗语料，所以冷启动必须自动完成；
 * 人设推断只是**低置信先验**，等真实样本进来后由统计特征覆盖（重建保留但排序靠后）。
 *
 * 不调用任何模型；只做关键词命中（与 `AutoContentStyles.personaVoice` 同源口径，但不改 prompt 层）。
 */
object PlfPersonaInference {

    /** 人设文本载体（Bridge 从 operators 表拼出来；单测可直接构造）。 */
    data class Input(
        val name: String = "",
        val title: String = "",
        val description: String = "",
        val privatePrompt: String = "",
        val groupPrompt: String = "",
        val location: String = "",
        val tags: String = "",
    ) {
        val text: String
            get() = listOf(title, location, tags, description, groupPrompt, privatePrompt)
                .filter { it.isNotBlank() }
                .joinToString("\n")
        val isBlank: Boolean get() = text.isBlank()
    }

    /**
     * 一条口吻特质：
     * - [featureKeys]：人设推断直接写的口吻键（origin=inferred）；
     * - [presetAnswers]：自动冷启动套用的问卷默认答案（questionId → option value）。
     */
    data class Trait(
        val id: String,
        val label: String,
        val keywords: List<String>,
        val featureKeys: List<String>,
        val presetAnswers: Map<String, String>,
    )

    val TRAITS: List<Trait> = listOf(
        Trait(
            id = "terse",
            label = "寡言",
            keywords = listOf("寡言", "话少", "惜字", "不爱说话", "懒得说", "沉默", "少言", "言语简省"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_TERSE),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "short",
                PlfColdStart.QuestionId.PUNCTUATION to "space_break",
                PlfColdStart.QuestionId.EMOJI to "none",
                PlfColdStart.QuestionId.ADDRESS to "none",
                PlfColdStart.QuestionId.COMPLAINT to "low",
                PlfColdStart.QuestionId.SLANG to "none",
                PlfColdStart.QuestionId.ENDING to "no_punct",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "none",
            ),
        ),
        Trait(
            id = "talkative",
            label = "话多",
            keywords = listOf("活泼", "话多", "开朗", "跳脱", "元气", "爱笑", "闹腾", "健谈", "自来熟"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_TALKATIVE),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "medium",
                PlfColdStart.QuestionId.PUNCTUATION to "period",
                PlfColdStart.QuestionId.EMOJI to "often",
                PlfColdStart.QuestionId.ADDRESS to "you",
                PlfColdStart.QuestionId.COMPLAINT to "medium",
                PlfColdStart.QuestionId.SLANG to "sometimes",
                PlfColdStart.QuestionId.ENDING to "natural",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "light",
            ),
        ),
        Trait(
            id = "cold",
            label = "冷淡",
            keywords = listOf("冷淡", "冷酷", "漠然", "无情", "疏离", "理性", "冷静", "面瘫"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_COLD),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "short",
                PlfColdStart.QuestionId.PUNCTUATION to "period",
                PlfColdStart.QuestionId.EMOJI to "none",
                PlfColdStart.QuestionId.ADDRESS to "none",
                PlfColdStart.QuestionId.COMPLAINT to "low",
                PlfColdStart.QuestionId.SLANG to "none",
                PlfColdStart.QuestionId.ENDING to "natural",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "none",
            ),
        ),
        Trait(
            id = "temper",
            label = "暴躁",
            keywords = listOf("暴躁", "易怒", "脾气", "凶", "不耐烦", "毒舌", "暴躁易怒", "口无遮拦"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_TEMPER),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "short",
                PlfColdStart.QuestionId.PUNCTUATION to "space_break",
                PlfColdStart.QuestionId.EMOJI to "none",
                PlfColdStart.QuestionId.ADDRESS to "you",
                PlfColdStart.QuestionId.COMPLAINT to "high",
                PlfColdStart.QuestionId.SLANG to "sometimes",
                PlfColdStart.QuestionId.ENDING to "no_punct",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "none",
            ),
        ),
        Trait(
            id = "precise",
            label = "严谨",
            keywords = listOf("严谨", "认真", "纪律", "军人", "训练", "工程师", "官僚", "按流程", "一丝不苟"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_PRECISE),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "medium",
                PlfColdStart.QuestionId.PUNCTUATION to "period",
                PlfColdStart.QuestionId.EMOJI to "none",
                PlfColdStart.QuestionId.ADDRESS to "none",
                PlfColdStart.QuestionId.COMPLAINT to "low",
                PlfColdStart.QuestionId.SLANG to "none",
                PlfColdStart.QuestionId.ENDING to "natural",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "none",
            ),
        ),
        Trait(
            id = "gentle",
            label = "温柔",
            keywords = listOf("温柔", "体贴", "柔和", "亲切", "照顾", "轻声", "善解人意"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_GENTLE),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "medium",
                PlfColdStart.QuestionId.PUNCTUATION to "period",
                PlfColdStart.QuestionId.EMOJI to "sometimes",
                PlfColdStart.QuestionId.ADDRESS to "you",
                PlfColdStart.QuestionId.COMPLAINT to "low",
                PlfColdStart.QuestionId.SLANG to "none",
                PlfColdStart.QuestionId.ENDING to "natural",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "light",
            ),
        ),
        Trait(
            id = "self_deprecating",
            label = "自嘲",
            keywords = listOf("自嘲", "自卑", "社恐", "内向", "笨拙", "自我否定", "不自信"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_SELF_DEPRECATING),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "short",
                PlfColdStart.QuestionId.PUNCTUATION to "ellipsis",
                PlfColdStart.QuestionId.EMOJI to "none",
                PlfColdStart.QuestionId.ADDRESS to "none",
                PlfColdStart.QuestionId.COMPLAINT to "medium",
                PlfColdStart.QuestionId.SLANG to "none",
                PlfColdStart.QuestionId.ENDING to "rhetorical",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "strong",
            ),
        ),
        Trait(
            id = "proud",
            label = "骄傲",
            keywords = listOf("骄傲", "自信", "张扬", "高傲", "优越", "目中无人", "得意"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_PROUD),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "medium",
                PlfColdStart.QuestionId.PUNCTUATION to "period",
                PlfColdStart.QuestionId.EMOJI to "sometimes",
                PlfColdStart.QuestionId.ADDRESS to "name",
                PlfColdStart.QuestionId.COMPLAINT to "medium",
                PlfColdStart.QuestionId.SLANG to "sometimes",
                PlfColdStart.QuestionId.ENDING to "natural",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "none",
            ),
        ),
        Trait(
            id = "mature",
            label = "成熟",
            keywords = listOf("成熟", "稳重", "年长", "长辈", "靠谱", "老练", "沉稳"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_MATURE),
            presetAnswers = mapOf(
                PlfColdStart.QuestionId.SENTENCE_LENGTH to "medium",
                PlfColdStart.QuestionId.PUNCTUATION to "period",
                PlfColdStart.QuestionId.EMOJI to "none",
                PlfColdStart.QuestionId.ADDRESS to "name",
                PlfColdStart.QuestionId.COMPLAINT to "low",
                PlfColdStart.QuestionId.SLANG to "none",
                PlfColdStart.QuestionId.ENDING to "natural",
                PlfColdStart.QuestionId.SELF_DEPRECATION to "none",
            ),
        ),
        Trait(
            id = "foodie",
            label = "吃货",
            keywords = listOf("吃货", "爱吃", "甜食", "美食", "零食", "贪吃"),
            featureKeys = listOf(PlfFeatureKeys.PERSONA_FOODIE),
            presetAnswers = emptyMap(),
        ),
    )

    data class Result(
        val operatorId: String,
        val traits: List<String> = emptyList(),
        val newKeys: List<String> = emptyList(),
        val updatedCount: Int = 0,
    )

    /** 命中的人设特质（按 [TRAITS] 顺序，供自动冷启动合并预设；后命中覆盖先命中）。 */
    fun detect(input: Input): List<Trait> {
        val text = input.text
        if (text.isBlank()) return emptyList()
        return TRAITS.filter { trait -> trait.keywords.any { text.contains(it) } }
    }

    fun detectText(text: String): List<Trait> = detect(Input(privatePrompt = text))

    /** 人设推断产出的口吻特征（不落库，方便单测）。 */
    fun records(operatorId: String, input: Input, nowMs: Long): List<PlfFeatureRecord> {
        val traits = detect(input)
        if (traits.isEmpty()) return emptyList()
        val traitIds = traits.map { it.id }
        val keys = traits.flatMap { it.featureKeys }.distinct()
        return keys.map { key ->
            PlfFeatureRecord(
                id = 0,
                ownerId = operatorId,
                featureKey = key,
                category = PlfFeatureKeys.categoryOf(key),
                name = PlfFeatureKeys.humanName(key),
                value = PlfFeatureValue(
                    value = PlfSourceWeight.PERSONA_CONFIDENCE,
                    count = 1,
                    samples = 1,
                    extra = mapOf(
                        "source" to PlfSourceWeight.SOURCE_PERSONA_INFER,
                        "traits" to traitIds.joinToString("/"),
                    ),
                ),
                occurrenceCount = 1,
                sampleCount = 1,
                contexts = emptySet(),
                origin = PlfOrigin.INFERRED,
                confidence = PlfSourceWeight.PERSONA_CONFIDENCE,
                status = PlfStatus.OBSERVED,
                firstSeenAt = nowMs,
                lastObservedAt = nowMs,
                updatedAt = nowMs,
            )
        }
    }

    /**
     * 落库：**不覆盖** explicit_user（手动校准优先）；重复调用幂等。
     * 置信度固定 0.35（0.7 基调 × inferred 0.5），status=observed。
     */
    fun apply(store: PlfStore, operatorId: String, input: Input, nowMs: Long): Result {
        val traits = detect(input)
        if (traits.isEmpty()) return Result(operatorId)
        val records = records(operatorId, input, nowMs)
        val written = mutableListOf<String>()
        store.transaction {
            records.forEach { record ->
                val existing = store.featureByKey(operatorId, record.featureKey)
                if (existing != null && existing.origin == PlfOrigin.EXPLICIT_USER) return@forEach
                store.upsertFeature(record)
                written += record.featureKey
            }
        }
        return Result(
            operatorId = operatorId,
            traits = traits.map { it.id },
            newKeys = written,
            updatedCount = written.size,
        )
    }
}