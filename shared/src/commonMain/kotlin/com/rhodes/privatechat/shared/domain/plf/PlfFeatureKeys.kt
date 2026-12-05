package com.rhodes.privatechat.shared.domain.plf

/**
 * PLF featureKey 命名表（稳定键，落库 + 检索 + 设置页共用）。
 *
 * 命名规则：`<category>.<子域>.<项>`，动态项把具体词放在最后一段：
 *   lexical.particle.啊 / lexical.phrase.真的 / orthographic.punct.， / negative.explicit.套话
 * 同一 owner 下 featureKey 唯一；重建画像按 key 覆盖，不会产生重复行。
 */
object PlfFeatureKeys {

    // ---------------- Lexical ----------------

    const val LEXICAL_CODE_SWITCHING = "lexical.code_switching_ratio"
    const val LEXICAL_POSSESSIVE = "lexical.possessive_expression_ratio"

    fun particle(term: String): String = "lexical.particle.$term"
    fun slang(term: String): String = "lexical.slang.$term"
    fun phrase(term: String): String = "lexical.phrase.$term"
    fun disliked(term: String): String = "lexical.disliked.$term"

    // ---------------- 冷启动 / 人设（task-37） ----------------

    /**
     * 冷启动「偏好」键：与统计键分开命名（`syntactic.length.pref_*` ≠ `syntactic.length.mean`），
     * 这样手动校准/自动预设不会被画像重建的统计覆盖，也不会冒充测量值。
     */
    fun lengthPref(bucket: String): String = "syntactic.length.pref_$bucket"
    fun punctuationHabit(kind: String): String = "orthographic.${kind}_habit"
    fun emojiHabit(level: String): String = "orthographic.emoji_habit.$level"
    fun addressMode(mode: String): String = "lexical.address_mode.$mode"
    fun complaintLevel(level: String): String = "pragmatic.complaint_level.$level"
    fun slangHabit(level: String): String = "lexical.slang_habit.$level"
    fun endingHabit(kind: String): String = "discourse.ending_habit.$kind"
    fun selfDeprecationLevel(level: String): String = "emotional.self_deprecation_level.$level"

    /** 人设推断（口吻基调）键：origin=inferred、低置信，重建保留。 */
    const val PERSONA_TERSE = "syntactic.persona_terse"
    const val PERSONA_TALKATIVE = "syntactic.persona_talkative"
    const val PERSONA_PRECISE = "syntactic.persona_precise"
    const val PERSONA_COLD = "emotional.persona_cold"
    const val PERSONA_TEMPER = "emotional.persona_temper"
    const val PERSONA_GENTLE = "emotional.persona_gentle"
    const val PERSONA_SELF_DEPRECATING = "emotional.persona_self_deprecating"
    const val PERSONA_PROUD = "emotional.persona_proud"
    const val PERSONA_MATURE = "discourse.persona_mature"
    const val PERSONA_FOODIE = "pragmatic.persona_foodie"

    // ---------------- Syntactic ----------------

    const val SYNTACTIC_LENGTH_MEAN = "syntactic.length.mean"
    const val SYNTACTIC_LENGTH_MEDIAN = "syntactic.length.median"
    const val SYNTACTIC_LENGTH_P25 = "syntactic.length.p25"
    const val SYNTACTIC_LENGTH_P75 = "syntactic.length.p75"
    const val SYNTACTIC_SHORT_RATIO = "syntactic.short_ratio"
    const val SYNTACTIC_MID_RATIO = "syntactic.mid_ratio"
    const val SYNTACTIC_LONG_RATIO = "syntactic.long_ratio"
    const val SYNTACTIC_FRAGMENT_RATIO = "syntactic.fragment_ratio"
    const val SYNTACTIC_SUBJECT_OMISSION = "syntactic.subject_omission_ratio"
    const val SYNTACTIC_FIRST_PERSON = "syntactic.first_person_ratio"
    const val SYNTACTIC_REPEAT = "syntactic.repeat_structure_ratio"
    const val SYNTACTIC_COORDINATION = "syntactic.coordination_ratio"
    const val SYNTACTIC_QUESTION = "syntactic.question_ratio"
    const val SYNTACTIC_EXCLAMATION = "syntactic.exclamation_ratio"
    const val SYNTACTIC_STATEMENT = "syntactic.statement_ratio"

    // ---------------- Orthographic ----------------

    const val ORTHOGRAPHIC_TERMINAL_PERIOD = "orthographic.terminal_period_ratio"
    const val ORTHOGRAPHIC_TERMINAL_ANY = "orthographic.terminal_any_ratio"
    const val ORTHOGRAPHIC_SPACE_BREAK = "orthographic.space_break_ratio"
    const val ORTHOGRAPHIC_NEWLINE = "orthographic.newline_ratio"
    const val ORTHOGRAPHIC_BRACKET = "orthographic.bracket_ratio"
    const val ORTHOGRAPHIC_EMOJI = "orthographic.emoji.ratio"
    const val ORTHOGRAPHIC_EMOJI_END = "orthographic.emoji.position.end"
    const val ORTHOGRAPHIC_EMOJI_START = "orthographic.emoji.position.start"

    fun punct(mark: Char): String = "orthographic.punct.$mark"
    fun emojiType(type: String): String = "orthographic.emoji.$type"

    // ---------------- Pragmatic ----------------

    fun pragmatic(category: String): String = "pragmatic.$category"

    // ---------------- Emotional ----------------

    const val EMOTIONAL_DIRECT = "emotional.direct"
    const val EMOTIONAL_BODY = "emotional.body_sensation"
    const val EMOTIONAL_SELF_DEPRECATION = "emotional.self_deprecation"
    const val EMOTIONAL_IRONY = "emotional.irony"
    const val EMOTIONAL_EXAGGERATION = "emotional.exaggeration"
    const val EMOTIONAL_ABSURD = "emotional.absurd"
    const val EMOTIONAL_PLAIN = "emotional.plain"
    const val EMOTIONAL_UNDERSTATEMENT = "emotional.understatement"
    const val EMOTIONAL_HIDDEN = "emotional.hidden"

    // ---------------- Discourse ----------------

    const val DISCOURSE_BACKGROUND = "discourse.background_intro"
    const val DISCOURSE_CAUSAL = "discourse.causal_density"
    const val DISCOURSE_DETAIL = "discourse.detail_selection"
    const val DISCOURSE_NARRATIVE_COMPLETION = "discourse.narrative_completion_tendency"
    const val DISCOURSE_TOPIC_JUMP = "discourse.topic_jump"

    fun opening(kind: String): String = "discourse.opening.$kind"
    fun closing(kind: String): String = "discourse.closing.$kind"

    // ---------------- Negative ----------------

    const val NEGATIVE_FORCED_PUNCHLINE = "negative.forced_punchline"
    const val NEGATIVE_THREE_PART_JOKE = "negative.three_part_joke"
    const val NEGATIVE_FORCED_HUMOR = "negative.forced_humor"
    const val NEGATIVE_UNSUPPORTED_SPECIFICITY = "negative.unsupported_specificity"
    const val NEGATIVE_INVENTED_RELATIONSHIP = "negative.invented_relationship"
    const val NEGATIVE_OVER_EXPLANATION = "negative.over_explanation"
    const val NEGATIVE_OVER_STYLIZATION = "negative.over_stylization"
    const val NEGATIVE_FORCED_POSITIVITY = "negative.forced_positivity"
    const val NEGATIVE_LIFE_LESSON = "negative.life_lessons_ending"
    const val NEGATIVE_GENERIC_ENDING = "negative.generic_ending"
    const val NEGATIVE_EXCESSIVE_SLANG = "negative.excessive_slang"
    const val NEGATIVE_REPEATED_TEMPLATE = "negative.repeated_sentence_template"
    const val NEGATIVE_EMOTIONAL_OVERSTATEMENT = "negative.emotional_overstatement"

    /** 用户明确否定的表达：`negative.explicit.<term>`。 */
    fun explicitNegative(term: String): String = "negative.explicit.$term"
    const val EXPLICIT_NEGATIVE_PREFIX = "negative.explicit."

    /** 内置负向检测器清单（与设计文档 §3.2 的 10 个检测器 + 任务书 §3.7 的三段式对齐）。 */
    val NEGATIVE_DETECTORS: List<String> = listOf(
        NEGATIVE_FORCED_PUNCHLINE,
        NEGATIVE_THREE_PART_JOKE,
        NEGATIVE_FORCED_HUMOR,
        NEGATIVE_UNSUPPORTED_SPECIFICITY,
        NEGATIVE_INVENTED_RELATIONSHIP,
        NEGATIVE_OVER_EXPLANATION,
        NEGATIVE_OVER_STYLIZATION,
        NEGATIVE_FORCED_POSITIVITY,
        NEGATIVE_LIFE_LESSON,
        NEGATIVE_GENERIC_ENDING,
        NEGATIVE_EXCESSIVE_SLANG,
        NEGATIVE_REPEATED_TEMPLATE,
        NEGATIVE_EMOTIONAL_OVERSTATEMENT,
    )

    // ------------------------------------------------------------------
    // 分类 / 人话名 / 标志性
    // ------------------------------------------------------------------

    fun categoryOf(featureKey: String): PlfCategory = when {
        featureKey.startsWith("lexical.") -> PlfCategory.LEXICAL
        featureKey.startsWith("syntactic.") -> PlfCategory.SYNTACTIC
        featureKey.startsWith("orthographic.") -> PlfCategory.ORTHOGRAPHIC
        featureKey.startsWith("pragmatic.") -> PlfCategory.PRAGMATIC
        featureKey.startsWith("emotional.") -> PlfCategory.EMOTIONAL
        featureKey.startsWith("discourse.") -> PlfCategory.DISCOURSE
        featureKey.startsWith("negative.") -> PlfCategory.NEGATIVE
        else -> PlfCategory.LEXICAL
    }

    private val STATIC_NAMES: Map<String, String> = mapOf(
        LEXICAL_CODE_SWITCHING to "中英混排",
        LEXICAL_POSSESSIVE to "私人化表达（我的/我家…）",
        SYNTACTIC_LENGTH_MEAN to "平均长度（字）",
        SYNTACTIC_LENGTH_MEDIAN to "长度中位数（字）",
        SYNTACTIC_LENGTH_P25 to "长度 P25（字）",
        SYNTACTIC_LENGTH_P75 to "长度 P75（字）",
        SYNTACTIC_SHORT_RATIO to "短句（≤8 字）占比",
        SYNTACTIC_MID_RATIO to "中句（9~25 字）占比",
        SYNTACTIC_LONG_RATIO to "长句（≥26 字）占比",
        SYNTACTIC_FRAGMENT_RATIO to "碎片句率",
        SYNTACTIC_SUBJECT_OMISSION to "主语省略率",
        SYNTACTIC_FIRST_PERSON to "自称「我」出现率",
        SYNTACTIC_REPEAT to "重复/叠词结构率",
        SYNTACTIC_COORDINATION to "并列结构率",
        SYNTACTIC_QUESTION to "疑问句占比",
        SYNTACTIC_EXCLAMATION to "感叹句占比",
        SYNTACTIC_STATEMENT to "陈述句占比",
        ORTHOGRAPHIC_TERMINAL_PERIOD to "句尾句号率",
        ORTHOGRAPHIC_TERMINAL_ANY to "句尾有标点率",
        ORTHOGRAPHIC_SPACE_BREAK to "空格断句率",
        ORTHOGRAPHIC_NEWLINE to "换行分句率",
        ORTHOGRAPHIC_BRACKET to "括号使用率",
        ORTHOGRAPHIC_EMOJI to "emoji 使用率",
        ORTHOGRAPHIC_EMOJI_END to "emoji 收尾倾向",
        ORTHOGRAPHIC_EMOJI_START to "emoji 开头倾向",
        EMOTIONAL_DIRECT to "直接情绪表达",
        EMOTIONAL_BODY to "身体感受表达",
        EMOTIONAL_SELF_DEPRECATION to "自嘲",
        EMOTIONAL_IRONY to "反讽",
        EMOTIONAL_EXAGGERATION to "夸张",
        EMOTIONAL_ABSURD to "荒诞化",
        EMOTIONAL_PLAIN to "平淡陈述",
        EMOTIONAL_UNDERSTATEMENT to "轻描淡写",
        EMOTIONAL_HIDDEN to "情绪隐藏",
        DISCOURSE_BACKGROUND to "背景交代",
        DISCOURSE_CAUSAL to "因果密度",
        DISCOURSE_DETAIL to "细节选择（具体量词/颜色/时间）",
        DISCOURSE_NARRATIVE_COMPLETION to "完整叙事倾向",
        DISCOURSE_TOPIC_JUMP to "话题跳转",
        NEGATIVE_FORCED_PUNCHLINE to "强行包袱",
        NEGATIVE_THREE_PART_JOKE to "三段式段子",
        NEGATIVE_FORCED_HUMOR to "强行幽默",
        NEGATIVE_UNSUPPORTED_SPECIFICITY to "无依据细节/数字",
        NEGATIVE_INVENTED_RELATIONSHIP to "虚构人物关系",
        NEGATIVE_OVER_EXPLANATION to "过度解释",
        NEGATIVE_OVER_STYLIZATION to "过度修饰",
        NEGATIVE_FORCED_POSITIVITY to "强行正能量",
        NEGATIVE_LIFE_LESSON to "人生感悟结尾",
        NEGATIVE_GENERIC_ENDING to "套话结尾",
        NEGATIVE_EXCESSIVE_SLANG to "网络流行语堆积",
        NEGATIVE_REPEATED_TEMPLATE to "重复句式",
        NEGATIVE_EMOTIONAL_OVERSTATEMENT to "情绪过载",
        PERSONA_TERSE to "寡言：句子短、能省则省",
        PERSONA_TALKATIVE to "话多：分句多、节奏快",
        PERSONA_PRECISE to "严谨：用事实和数字说话",
        PERSONA_COLD to "语气冷淡：少用情绪词",
        PERSONA_TEMPER to "语气冲：短句、反问多",
        PERSONA_GENTLE to "语气轻、会注意细节",
        PERSONA_SELF_DEPRECATING to "容易先自嘲",
        PERSONA_PROUD to "语气自带自信",
        PERSONA_MATURE to "语气稳、不追热点",
        PERSONA_FOODIE to "容易把话题拐到吃的",
    )

    private val PRAGMATIC_NAMES: Map<String, String> = mapOf(
        PlfPragmatic.DAILY_RECORD to "常写日常记录",
        PlfPragmatic.INSTANT_REACTION to "常写即时反应",
        PlfPragmatic.COMPLAINT to "常写吐槽",
        PlfPragmatic.SELF_EXPRESSION to "常做自我表达",
        PlfPragmatic.SOCIAL_INTERACTION to "常做社交互动",
        PlfPragmatic.STORYTELLING to "常写故事叙述",
        PlfPragmatic.INTEREST_SHARE to "常分享兴趣",
        PlfPragmatic.EMOTIONAL_RELEASE to "常做情绪释放",
        PlfPragmatic.INFO_RECORD to "常做信息记录",
    )

    private val EMOJI_TYPE_NAMES: Map<String, String> = mapOf(
        "face" to "表情脸",
        "gesture" to "手势",
        "symbol" to "符号",
        "object" to "物件",
        "food" to "食物",
        "animal" to "动物",
        "transport" to "交通",
        "flag" to "旗帜",
        "other" to "其他",
    )

    private val OPENING_NAMES: Map<String, String> = mapOf(
        "time" to "时间开头",
        "action" to "动作开头",
        "emotion" to "情绪开头",
        "person" to "人称开头",
        "address" to "称呼开头",
        "noun" to "名词开头",
    )

    private val CLOSING_NAMES: Map<String, String> = mapOf(
        "period" to "句号收尾",
        "exclamation" to "感叹收尾",
        "question" to "问号收尾",
        "ellipsis" to "省略号收尾",
        "particle" to "语气词收尾",
        "none" to "无标点收尾",
        "emoji" to "emoji 收尾",
    )

    /** 人话名（注入 prompt 时用的就是它）。动态键按后缀生成。 */
    fun humanName(featureKey: String): String {
        STATIC_NAMES[featureKey]?.let { return it }
        PRAGMATIC_NAMES[featureKey.removePrefix("pragmatic.")]?.let { return it }
        return when {
            featureKey.startsWith("syntactic.length.pref_") -> when (featureKey.removePrefix("syntactic.length.pref_")) {
                "short" -> "偏好短句（一句话说完）"
                "medium" -> "偏好中等长度（一两句）"
                "long" -> "偏好长句（多句）"
                else -> "偏好句长"
            }
            featureKey.startsWith("orthographic.emoji_habit.") -> when (featureKey.removePrefix("orthographic.emoji_habit.")) {
                "none" -> "不用 emoji"
                "often" -> "常用 emoji"
                else -> "偶尔用 emoji"
            }
            featureKey.startsWith("orthographic.") && featureKey.endsWith("_habit") -> when (featureKey.removePrefix("orthographic.").removeSuffix("_habit")) {
                "period" -> "习惯用句号收尾"
                "space_break" -> "习惯用空格断句"
                "ellipsis" -> "习惯用省略号"
                else -> "标点习惯"
            }
            featureKey.startsWith("lexical.address_mode.") -> when (featureKey.removePrefix("lexical.address_mode.")) {
                "you" -> "称呼对方「你」"
                "name" -> "叫对方的名字"
                "nickname" -> "用外号称呼对方"
                else -> "基本不称呼对方"
            }
            featureKey.startsWith("pragmatic.complaint_level.") -> when (featureKey.removePrefix("pragmatic.complaint_level.")) {
                "low" -> "很少吐槽"
                "high" -> "经常吐槽"
                else -> "偶尔吐槽"
            }
            featureKey.startsWith("lexical.slang_habit.") -> when (featureKey.removePrefix("lexical.slang_habit.")) {
                "none" -> "不用网络流行语"
                "often" -> "常用网络流行语"
                else -> "偶尔用网络流行语"
            }
            featureKey.startsWith("discourse.ending_habit.") -> when (featureKey.removePrefix("discourse.ending_habit.")) {
                "natural" -> "结尾自然收住"
                "no_punct" -> "结尾常不加标点"
                "rhetorical" -> "结尾常用反问"
                else -> "结尾习惯"
            }
            featureKey.startsWith("emotional.self_deprecation_level.") -> when (featureKey.removePrefix("emotional.self_deprecation_level.")) {
                "none" -> "不自嘲"
                "strong" -> "常自嘲"
                else -> "偶尔自嘲"
            }
            featureKey.startsWith("lexical.particle.") -> "常用语气词「${featureKey.removePrefix("lexical.particle.")}」"
            featureKey.startsWith("lexical.slang.") -> "常用网络语「${featureKey.removePrefix("lexical.slang.")}」"
            featureKey.startsWith("lexical.phrase.") -> "常用说法「${featureKey.removePrefix("lexical.phrase.")}」"
            featureKey.startsWith("lexical.disliked.") -> "不爱用的词「${featureKey.removePrefix("lexical.disliked.")}」"
            featureKey.startsWith("orthographic.punct.") -> "常用标点「${featureKey.removePrefix("orthographic.punct.")}」"
            featureKey.startsWith("orthographic.emoji.") -> {
                val type = featureKey.removePrefix("orthographic.emoji.")
                when {
                    type == "ratio" -> "emoji 使用率"
                    type.startsWith("position.") -> "emoji 位置倾向"
                    else -> "常用 emoji：${EMOJI_TYPE_NAMES[type] ?: type}"
                }
            }
            featureKey.startsWith("discourse.opening.") -> {
                val kind = featureKey.removePrefix("discourse.opening.")
                "开头习惯：${OPENING_NAMES[kind] ?: kind}"
            }
            featureKey.startsWith("discourse.closing.") -> {
                val kind = featureKey.removePrefix("discourse.closing.")
                "结尾习惯：${CLOSING_NAMES[kind] ?: kind}"
            }
            featureKey.startsWith("negative.explicit.") -> "用户明确否定「${featureKey.removePrefix("negative.explicit.")}」"
            else -> featureKey
        }
    }

    /**
     * 「明显风格标志」范围（设计文档 §3.3：max_signature_features_per_post 只限制主动调用的标志特征）。
     * 句长/标点/占比这类「交际口径」不算标志；口头禅、emoji、情绪/叙事习惯才算。
     */
    fun isSignatureKey(featureKey: String): Boolean =
        featureKey.startsWith("syntactic.persona_") ||
            featureKey.startsWith("lexical.address_mode.") ||
            featureKey.startsWith("lexical.slang_habit.") ||
            featureKey.startsWith("orthographic.emoji_habit.") ||
            featureKey.startsWith("discourse.ending_habit.") ||
            featureKey.startsWith("emotional.self_deprecation_level.") ||
            featureKey.startsWith("lexical.particle.") ||
            featureKey.startsWith("lexical.slang.") ||
            featureKey.startsWith("lexical.phrase.") ||
            featureKey.startsWith("orthographic.emoji.") ||
            featureKey.startsWith("emotional.") ||
            featureKey.startsWith("discourse.") ||
            featureKey.startsWith("pragmatic.")

    /**
     * 交际口径特征的基础优先级（越小越先注入）：
     * 句长 → 标点 → 称呼 → emoji → 网络语/语气词 → 吐槽 → 结尾 → 自嘲 → 人设口吻 → 其它。
     * 冷启动只有低置信偏好时，检索器靠它保证先给「句长/标点」这类最核心的交际口径。
     */
    fun communicationPriority(featureKey: String): Int = when {
        featureKey.startsWith("syntactic.length.pref_") || featureKey == SYNTACTIC_LENGTH_MEAN -> 0
        (featureKey.startsWith("orthographic.") && featureKey.endsWith("_habit")) ||
            featureKey.startsWith("orthographic.punct.") ||
            featureKey == ORTHOGRAPHIC_TERMINAL_PERIOD ||
            featureKey == ORTHOGRAPHIC_TERMINAL_ANY ||
            featureKey == ORTHOGRAPHIC_SPACE_BREAK ||
            featureKey == ORTHOGRAPHIC_NEWLINE -> 1
        featureKey.startsWith("lexical.address_mode.") -> 2
        featureKey.startsWith("orthographic.emoji_habit.") || featureKey.startsWith("orthographic.emoji.") -> 3
        featureKey.startsWith("lexical.slang_habit.") || featureKey.startsWith("lexical.particle.") -> 4
        featureKey.startsWith("pragmatic.complaint_level.") -> 5
        featureKey.startsWith("discourse.ending_habit.") || featureKey.startsWith("discourse.closing.") -> 6
        featureKey.startsWith("emotional.self_deprecation_level.") -> 7
        featureKey.startsWith("syntactic.persona_") || featureKey.startsWith("emotional.persona_") ||
            featureKey.startsWith("discourse.persona_") || featureKey.startsWith("pragmatic.persona_") -> 8
        else -> 9
    }

    /** 私聊/群聊默认只带「交际口径」特征（设计文档 Phase 5 表格）。 */
    fun isCommunicationKey(featureKey: String): Boolean =
        featureKey.startsWith("syntactic.") ||
            featureKey.startsWith("lexical.address_mode.") ||
            featureKey.startsWith("lexical.slang_habit.") ||
            featureKey.startsWith("pragmatic.complaint_level.") ||
            featureKey.startsWith("discourse.ending_habit.") ||
            featureKey.startsWith("emotional.self_deprecation_level.") ||
            (featureKey.startsWith("orthographic.") && featureKey.endsWith("_habit")) ||
            featureKey.startsWith("orthographic.emoji_habit.") ||
            featureKey.startsWith("orthographic.punct.") ||
            featureKey == ORTHOGRAPHIC_TERMINAL_PERIOD ||
            featureKey == ORTHOGRAPHIC_TERMINAL_ANY ||
            featureKey == ORTHOGRAPHIC_SPACE_BREAK ||
            featureKey == ORTHOGRAPHIC_NEWLINE ||
            featureKey == ORTHOGRAPHIC_BRACKET ||
            featureKey.startsWith("lexical.particle.") ||
            featureKey.startsWith("lexical.slang.")
}