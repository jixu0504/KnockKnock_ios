package com.rhodes.privatechat.shared.domain.persona.definition

/**
 * M2-A · 规则型人格草稿抽取（纯函数；**不调 LLM**、不读数据库、不写任何东西）。
 *
 * 边界（任务书 §七 + 设计文档 §4.3）：
 * - 只从原始 `privatePrompt` 生成**有损草稿**（source=extracted）；草稿只是数据，必须经
 *   [CharacterDefinitionCodec.parse] 校验，且只有**显式调用** `CharacterDefinitionRepository.createVersion(..., activate=true)`
 *   才能发布为 active；本工具永远不会自行发布、不会覆盖原文、不会自动在角色加载时被调用。
 * - 无法归类/过长的原文全部保留在 `unstructuredNotes`（不丢失），原文本身永远在 operators.privatePrompt 里原样保留。
 * - 输出确定性：同一输入 → 同一输出（无随机、无时间戳）。
 */
object CharacterDefinitionDraftExtractor {

    private const val MAX_ROLE_CHARS = 60
    private const val MAX_HASH_LINE = 120
    private const val MAX_BACKGROUND = 6
    private const val MAX_CANON = 8
    private const val MAX_NOTES = 12
    private const val MAX_TRAIT = 6
    private const val MAX_VALUE = 6

    // 规则关键词（仅作为启发式草稿；不代表准确语义理解）
    private val traitKeywords = listOf(
        "温柔" to "warmth", "冷淡" to "coldness", "傲娇" to "tsundere", "活泼" to "liveliness",
        "沉默" to "reticence", "理性" to "rationality", "冲动" to "impulsiveness", "独立" to "independence",
        "黏人" to "clinginess", "强势" to "assertiveness", "胆小" to "timidity", "认真" to "conscientiousness",
        "开朗" to "cheerfulness", "悲观" to "pessimism", "狡猾" to "cunning", "直率" to "frankness",
    )
    private val valueKeywords = listOf("价值观", "重视", "坚持", "原则", "信仰", "绝不", "相信")
    private val canonKeywords = listOf("原作", "设定", "严禁", "禁止", "绝不", "不能", "不可", "必须", "不得", "身份是")

    private fun cleanLine(raw: String): String =
        raw.trim().trimStart('-', '*', '•', '·', '#', ' ', '\t').trim()

    private fun clip(s: String, max: Int): String = if (s.length <= max) s else s.take(max - 1).trimEnd() + "…"

    /** 草稿结果：便于调用方先预览再决定是否发布。 */
    data class Draft(val profile: CharacterDefinitionProfile, val extractedFromChars: Int)

    fun extractDraft(privatePrompt: String): Draft {
        val lines = privatePrompt.split('\n')
            .map(::cleanLine)
            .filter { it.isNotBlank() && it.length >= 2 }
        val role = lines.firstOrNull()?.let { clip(it, MAX_ROLE_CHARS) } ?: ""
        val rest = if (lines.isNotEmpty()) lines.drop(1) else emptyList()

        val background = mutableListOf<String>()
        val canon = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val traitHits = LinkedHashMap<String, TraitSpec>()
        val valueHits = LinkedHashMap<String, ValueSpec>()

        rest.forEach { line ->
            val clipped = clip(line, MAX_HASH_LINE)
            when {
                canonKeywords.any { line.contains(it) } && canon.size < MAX_CANON -> canon += clipped
                valueKeywords.any { line.contains(it) } && valueHits.size < MAX_VALUE -> {
                    val key = clipped
                    if (key !in valueHits) valueHits[key] = ValueSpec(value = clipped, priority = valueHits.size + 1)
                }
                else -> {
                    if (background.size < MAX_BACKGROUND) background += clipped
                    else if (notes.size < MAX_NOTES) notes += clipped
                    else if (notes.isNotEmpty()) notes[notes.lastIndex] = clip(notes.last() + " " + clipped, MAX_HASH_LINE)
                }
            }
        }
        // 特征关键词扫描覆盖全部行（含首行角色名）
        lines.forEach { line ->
            traitKeywords.forEach { (word, id) ->
                if (line.contains(word) && traitHits.size < MAX_TRAIT && id !in traitHits) {
                    traitHits[id] = TraitSpec(id = id, level = 0.6, note = clip("原文提到「$word」", 80))
                }
            }
        }

        val profile = CharacterDefinitionProfile(
            schemaVersion = CharacterDefinitionCodec.CURRENT_SCHEMA_VERSION,
            identity = IdentitySection(role = role, background = background),
            coreTraits = traitHits.values.toList(),
            values = valueHits.values.toList(),
            socialTraits = emptyList(),
            behavioralPatterns = emptyList(),
            canonConstraints = canon,
            speechProfileRef = "",
            unstructuredNotes = notes,
            extraDimensions = emptyList(),
        )
        return Draft(profile = profile, extractedFromChars = privatePrompt.length)
    }

    /** 草稿 → 规范化 JSON（未发布；由调用方显式 createVersion 才入库）。 */
    fun encodeDraft(draft: Draft): String = CharacterDefinitionCodec.encode(draft.profile)
}
