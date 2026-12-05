package com.rhodes.privatechat.shared.domain.plf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 冷启动（task-37，产品口径 2026-12-05 更新）。
 *
 * 两种入口：
 * 1. **自动**（默认，不需要用户任何输入）：[auto] / [ensure] —— 按角色人设套用默认口吻预设，
 *    `origin=inferred`（**不伪装成 explicit_user**）、confidence=0.35、status=observed；
 *    首次检索到该角色且画像为空时由 [PlfProfileService.retrieveFor] 自动触发。
 * 2. **可选手动校准**（[saveManual]，UI 标注「可选」）：用户点了就写 `origin=explicit_user,
 *    status=stable, confidence=1.0`，优先级最高；同题换选项覆盖（幂等），未答题目保留自动初值。
 *
 * 特征键与问卷一一对应（见 [Question.featureKey]），全部落在
 * lexical / syntactic / orthographic / pragmatic / emotional / discourse 维度里，
 * 检索器无需特殊逻辑即可直接用（并且 `hintOf` 不再追加数值尾巴，本身就是人话）。
 */
object PlfColdStart {

    const val VERSION = 1

    object QuestionId {
        const val SENTENCE_LENGTH = "sentence_length"
        const val PUNCTUATION = "punctuation"
        const val EMOJI = "emoji"
        const val ADDRESS = "address"
        const val COMPLAINT = "complaint"
        const val SLANG = "slang"
        const val ENDING = "ending"
        const val SELF_DEPRECATION = "self_deprecation"
    }

    data class Option(
        val value: String,
        val label: String,
        val hint: String,
        val featureKey: String,
    )

    data class Question(
        val id: String,
        val title: String,
        val prompt: String,
        val options: List<Option>,
    ) {
        val multiSelect: Boolean get() = false
        val keys: Set<String> get() = options.map { it.featureKey }.toSet()
    }

    val QUESTIONS: List<Question> = listOf(
        Question(
            id = QuestionId.SENTENCE_LENGTH,
            title = "句长偏好",
            prompt = "这个角色一句话通常多长？",
            options = listOf(
                Option("short", "短句", "一个词到一句话", PlfFeatureKeys.lengthPref("short")),
                Option("medium", "中等", "一到两句", PlfFeatureKeys.lengthPref("medium")),
                Option("long", "长句", "多句连写", PlfFeatureKeys.lengthPref("long")),
            ),
        ),
        Question(
            id = QuestionId.PUNCTUATION,
            title = "标点习惯",
            prompt = "断句和收尾更常见的样子？",
            options = listOf(
                Option("period", "句号收尾", "句子写完整，用句号", PlfFeatureKeys.punctuationHabit("period")),
                Option("space_break", "空格断句", "用空格把话断开", PlfFeatureKeys.punctuationHabit("space_break")),
                Option("ellipsis", "省略号", "常用省略号拖着", PlfFeatureKeys.punctuationHabit("ellipsis")),
            ),
        ),
        Question(
            id = QuestionId.EMOJI,
            title = "emoji 习惯",
            prompt = "说话时用 emoji 吗？",
            options = listOf(
                Option("none", "不用", "基本不用表情", PlfFeatureKeys.emojiHabit("none")),
                Option("sometimes", "偶尔", "偶尔带一个", PlfFeatureKeys.emojiHabit("sometimes")),
                Option("often", "常用", "经常用表情", PlfFeatureKeys.emojiHabit("often")),
            ),
        ),
        Question(
            id = QuestionId.ADDRESS,
            title = "称呼方式",
            prompt = "怎么称呼对话的人？",
            options = listOf(
                Option("you", "「你」", "直接叫你", PlfFeatureKeys.addressMode("you")),
                Option("name", "名字", "叫名字", PlfFeatureKeys.addressMode("name")),
                Option("nickname", "外号", "用外号/昵称", PlfFeatureKeys.addressMode("nickname")),
                Option("none", "不称呼", "直接说事", PlfFeatureKeys.addressMode("none")),
            ),
        ),
        Question(
            id = QuestionId.COMPLAINT,
            title = "吐槽频率",
            prompt = "日常会吐槽吗？",
            options = listOf(
                Option("low", "低", "很少吐槽", PlfFeatureKeys.complaintLevel("low")),
                Option("medium", "中", "偶尔吐槽", PlfFeatureKeys.complaintLevel("medium")),
                Option("high", "高", "经常吐槽", PlfFeatureKeys.complaintLevel("high")),
            ),
        ),
        Question(
            id = QuestionId.SLANG,
            title = "网络语",
            prompt = "用网络流行语吗？",
            options = listOf(
                Option("none", "不用", "不用网络语", PlfFeatureKeys.slangHabit("none")),
                Option("sometimes", "偶尔", "偶尔跟一下", PlfFeatureKeys.slangHabit("sometimes")),
                Option("often", "常用", "经常用", PlfFeatureKeys.slangHabit("often")),
            ),
        ),
        Question(
            id = QuestionId.ENDING,
            title = "结尾习惯",
            prompt = "一句话通常怎么收尾？",
            options = listOf(
                Option("natural", "自然收", "说完就停", PlfFeatureKeys.endingHabit("natural")),
                Option("no_punct", "无标点", "结尾不加标点", PlfFeatureKeys.endingHabit("no_punct")),
                Option("rhetorical", "反问", "常用反问收尾", PlfFeatureKeys.endingHabit("rhetorical")),
            ),
        ),
        Question(
            id = QuestionId.SELF_DEPRECATION,
            title = "自嘲倾向",
            prompt = "会拿自己开玩笑吗？",
            options = listOf(
                Option("none", "不自嘲", "很少自嘲", PlfFeatureKeys.selfDeprecationLevel("none")),
                Option("light", "偶尔", "偶尔自嘲一句", PlfFeatureKeys.selfDeprecationLevel("light")),
                Option("strong", "明显", "常拿自己开玩笑", PlfFeatureKeys.selfDeprecationLevel("strong")),
            ),
        ),
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 无特质角色也有一套「中性」自动初值（低置信，样本进来后被统计覆盖）。 */
    val NEUTRAL_ANSWERS: Map<String, String> = mapOf(
        QuestionId.SENTENCE_LENGTH to "medium",
        QuestionId.PUNCTUATION to "period",
        QuestionId.EMOJI to "sometimes",
        QuestionId.ADDRESS to "you",
        QuestionId.COMPLAINT to "medium",
        QuestionId.SLANG to "sometimes",
        QuestionId.ENDING to "natural",
        QuestionId.SELF_DEPRECATION to "light",
    )

    fun questionOf(id: String): Question? = QUESTIONS.firstOrNull { it.id == id }
    fun optionOf(questionId: String, value: String): Option? =
        questionOf(questionId)?.options?.firstOrNull { it.value == value.trim() }

    fun allFeatureKeys(): Set<String> = QUESTIONS.flatMap { it.keys }.toSet()

    // ------------------------------------------------------------------
    // 规格 JSON（plf-ui 渲染 / 检索器读）
    // ------------------------------------------------------------------

    fun specJson(): String = buildJsonObject {
        put("version", VERSION)
        put("optional", true)
        put("note", "可选手动校准；不填也能用（ensureColdStart 会按人设自动生成初值）")
        put("questions", buildJsonArray {
            QUESTIONS.forEach { q ->
                add(buildJsonObject {
                    put("id", q.id)
                    put("title", q.title)
                    put("prompt", q.prompt)
                    put("multiSelect", q.multiSelect)
                    put("options", buildJsonArray {
                        q.options.forEach { o ->
                            add(buildJsonObject {
                                put("value", o.value)
                                put("label", o.label)
                                put("hint", o.hint)
                                put("featureKey", o.featureKey)
                                put("name", PlfFeatureKeys.humanName(o.featureKey))
                            })
                        }
                    })
                })
            }
        })
    }.toString()

    // ------------------------------------------------------------------
    // 手动校准（可选）
    // ------------------------------------------------------------------

    /**
     * 解析答案 JSON：接受
     * - `{"sentence_length":"short", ...}`（扁平，推荐）
     * - `{"answers": {...}}`
     * - `{"answers":[{"id":"sentence_length","value":"short"}]}`
     */
    fun parseAnswers(answersJson: String): Map<String, String> {
        val root = runCatching { json.parseToJsonElement(answersJson) }.getOrNull() ?: return emptyMap()
        fun fromObject(obj: JsonObject): Map<String, String> =
            obj.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.content?.let { k to it } }.toMap()
        return when (root) {
            is JsonObject -> {
                val nested = root["answers"]
                when (nested) {
                    is JsonObject -> fromObject(nested)
                    is JsonArray -> nested.mapNotNull { it as? JsonObject }.mapNotNull { item ->
                        val id = (item["id"] as? JsonPrimitive)?.content
                        val value = (item["value"] as? JsonPrimitive)?.content
                        if (id.isNullOrBlank() || value.isNullOrBlank()) null else id to value
                    }.toMap()
                    else -> fromObject(root)
                }
            }
            else -> emptyMap()
        }
    }

    /**
     * 手动校准（可选）：写入 `origin=explicit_user, status=stable, confidence=1.0`；
     * 同题换选项时删掉旧选项键（幂等）；未答题目保留已有自动初值。
     */
    fun saveManual(store: PlfStore, operatorId: String, answersJson: String, nowMs: Long): PlfColdStartResult {
        val answers = parseAnswers(answersJson)
        if (answers.isEmpty()) {
            return PlfColdStartResult(operatorId = operatorId, ok = false, mode = MODE_MANUAL, error = "答案为空或 JSON 无法解析")
        }
        var saved = 0
        var removed = 0
        val keys = mutableListOf<String>()
        store.transaction {
            QUESTIONS.forEach { question ->
                val rawValue = answers[question.id] ?: return@forEach
                val option = question.options.firstOrNull { it.value == rawValue.trim() } ?: return@forEach
                // 同题的旧选项键（无论手动还是自动）先删掉，保证换答案幂等
                question.keys.filter { it != option.featureKey }.forEach { key ->
                    if (store.featureByKey(operatorId, key) != null) {
                        store.deleteFeature(operatorId, key)
                        removed++
                    }
                }
                store.upsertFeature(
                    PlfFeatureRecord(
                        id = 0,
                        ownerId = operatorId,
                        featureKey = option.featureKey,
                        category = PlfFeatureKeys.categoryOf(option.featureKey),
                        name = PlfFeatureKeys.humanName(option.featureKey),
                        value = PlfFeatureValue(
                            1.0, count = 1, samples = 1,
                            extra = mapOf(
                                "source" to PlfSourceWeight.SOURCE_MANUAL_COLD_START,
                                "question" to question.id,
                                "answer" to option.value,
                            ),
                        ),
                        occurrenceCount = 1,
                        sampleCount = 1,
                        contexts = emptySet(),
                        origin = PlfOrigin.EXPLICIT_USER,
                        confidence = 1.0,
                        status = PlfStatus.STABLE,
                        firstSeenAt = nowMs,
                        lastObservedAt = nowMs,
                        updatedAt = nowMs,
                    ),
                )
                saved++
                keys += option.featureKey
            }
        }
        return PlfColdStartResult(operatorId, ok = true, mode = MODE_MANUAL, saved = saved, removed = removed, keys = keys)
    }

    // ------------------------------------------------------------------
    // 自动预设（默认路径，无用户输入）
    // ------------------------------------------------------------------

    /** 人设 → 默认答案（后命中的特质覆盖先命中；没有可用特质时用中性预设）。 */
    fun presetAnswers(input: PlfPersonaInference.Input): Pair<Map<String, String>, List<String>> {
        val traits = PlfPersonaInference.detect(input)
        if (traits.isEmpty()) return NEUTRAL_ANSWERS to emptyList()
        val merged = LinkedHashMap<String, String>()
        traits.forEach { merged.putAll(it.presetAnswers) }
        // 特质只覆盖部分题目时，用中性预设补齐（避免画像缺一大块）
        NEUTRAL_ANSWERS.forEach { (k, v) -> if (k !in merged) merged[k] = v }
        return merged to traits.map { it.id }
    }

    /**
     * 自动冷启动：[origin=inferred, status=observed, confidence=0.35]。
     * 不覆盖 `explicit_user`（手动校准优先，计入 skipped）；重复调用幂等。
     */
    fun auto(store: PlfStore, operatorId: String, input: PlfPersonaInference.Input, nowMs: Long): PlfColdStartResult {
        val (answers, traitIds) = presetAnswers(input)
        var wrote = 0
        var skipped = 0
        val keys = mutableListOf<String>()
        store.transaction {
            QUESTIONS.forEach { question ->
                val value = answers[question.id] ?: return@forEach
                val option = question.options.firstOrNull { it.value == value } ?: return@forEach
                // 手动校准优先：该题只要有一条 explicit_user 答案，自动预设整题跳过（避免同题两条冲突）
                val manuallyAnswered = question.keys.any { key ->
                    store.featureByKey(operatorId, key)?.origin == PlfOrigin.EXPLICIT_USER
                }
                if (manuallyAnswered) {
                    skipped++
                    return@forEach
                }
                // 同题的其它选项：只清理自动来源的（不动手动校准）
                question.keys.filter { it != option.featureKey }.forEach { key ->
                    val other = store.featureByKey(operatorId, key) ?: return@forEach
                    if (PlfSourceWeight.sourceOf(other) in PlfSourceWeight.STICKY_SOURCES &&
                        other.origin == PlfOrigin.INFERRED
                    ) {
                        store.deleteFeature(operatorId, key)
                    }
                }
                store.upsertFeature(
                    PlfFeatureRecord(
                        id = 0,
                        ownerId = operatorId,
                        featureKey = option.featureKey,
                        category = PlfFeatureKeys.categoryOf(option.featureKey),
                        name = PlfFeatureKeys.humanName(option.featureKey),
                        value = PlfFeatureValue(
                            PlfSourceWeight.AUTO_COLD_START_CONFIDENCE, count = 1, samples = 1,
                            extra = mapOf(
                                "source" to PlfSourceWeight.SOURCE_AUTO_COLD_START,
                                "question" to question.id,
                                "answer" to option.value,
                                "traits" to traitIds.joinToString("/"),
                            ),
                        ),
                        occurrenceCount = 1,
                        sampleCount = 1,
                        contexts = emptySet(),
                        origin = PlfOrigin.INFERRED,
                        confidence = PlfSourceWeight.AUTO_COLD_START_CONFIDENCE,
                        status = PlfStatus.OBSERVED,
                        firstSeenAt = nowMs,
                        lastObservedAt = nowMs,
                        updatedAt = nowMs,
                    ),
                )
                wrote++
                keys += option.featureKey
            }
        }
        return PlfColdStartResult(
            operatorId = operatorId,
            ok = true,
            mode = MODE_AUTO,
            wrote = wrote,
            skipped = skipped,
            traits = traitIds,
            keys = keys,
        )
    }

    /**
     * 幂等入口（Bridge「自动初始化该角色」按钮 / 首次检索兜底）：
     * 画像已有任何特征 → 直接跳过；否则等价 [auto]。
     */
    fun ensure(store: PlfStore, operatorId: String, input: PlfPersonaInference.Input, nowMs: Long): PlfColdStartResult {
        val existing = store.features(operatorId)
        if (existing.isNotEmpty()) {
            return PlfColdStartResult(operatorId = operatorId, ok = true, mode = MODE_NONE, skipped = 1)
        }
        return auto(store, operatorId, input, nowMs)
    }

    const val MODE_NONE = "none"
    const val MODE_AUTO = "auto"
    const val MODE_MANUAL = "manual"
}

/** 冷启动结果（Bridge 转 JSON；saved/removed 属于手动，wrote/skipped 属于自动）。 */
data class PlfColdStartResult(
    val operatorId: String,
    val ok: Boolean,
    val mode: String = PlfColdStart.MODE_NONE,
    val saved: Int = 0,
    val removed: Int = 0,
    val wrote: Int = 0,
    val skipped: Int = 0,
    val traits: List<String> = emptyList(),
    val keys: List<String> = emptyList(),
    val error: String = "",
)