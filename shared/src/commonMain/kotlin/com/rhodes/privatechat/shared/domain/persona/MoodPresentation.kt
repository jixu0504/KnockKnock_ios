package com.rhodes.privatechat.shared.domain.persona

/**
 * 0.7.0 人格系统 v1 · 表现规则 v0.1（§1.5 / §1.6，问卷定稿）。
 *
 * 只做两件事：
 *  1. [effectiveLimits]：把「用户设置」与「情绪修正表」取 min，得出当轮有效的段数/字数范围；
 *  2. [presentationBlock]：把情绪状态翻译成注入给模型的【怎么表现】（绝不注入数值）。
 */
object MoodPresentation {

    /** 一轮的有效字数/段数范围（对应模板里的 {{DIA_SEG_MIN}} 等 8 个占位符）。 */
    data class Limits(
        val diaSegMin: Int,
        val diaSegMax: Int,
        val diaMin: Int,
        val diaMax: Int,
        val narSegMin: Int,
        val narSegMax: Int,
        val narMin: Int,
        val narMax: Int,
    )

    /** 各情绪的修正表（问卷定稿 v0.1）。CALM 用 base 本身。 */
    private fun moodLimits(label: MoodLabel): Limits? = when (label) {
        MoodLabel.CALM, MoodLabel.MENDING -> null
        MoodLabel.ANNOYED -> Limits(1, 2, 2, 120, 1, 3, 50, 300)
        MoodLabel.ARGUING -> Limits(1, 3, 10, 200, 1, 3, 60, 300)
        MoodLabel.COLD -> Limits(1, 1, 1, 6, 1, 2, 40, 120)
        MoodLabel.BREAKDOWN -> Limits(1, 2, 2, 80, 1, 2, 20, 200)
    }

    /** min(用户设置, 情绪修正) —— **永不突破用户设置的下限/上限**。 */
    fun effectiveLimits(base: Limits, label: MoodLabel): Limits {
        val m = moodLimits(label) ?: return base
        return Limits(
            diaSegMin = minOf(base.diaSegMin, m.diaSegMin),
            diaSegMax = minOf(base.diaSegMax, m.diaSegMax),
            diaMin = minOf(base.diaMin, m.diaMin),   // 下限取 min：情绪可以更短（冷战只回一两个字）
            diaMax = minOf(base.diaMax, m.diaMax),
            narSegMin = minOf(base.narSegMin, m.narSegMin),
            narSegMax = minOf(base.narSegMax, m.narSegMax),
            narMin = minOf(base.narMin, m.narMin),
            narMax = minOf(base.narMax, m.narMax),
        )
    }

    /**
     * 【怎么表现】文案（查表；问卷定稿）。
     * 线上 / 线下差异：崩溃时旁白一句是线下专属（线上没有旁白）。
     */
    fun presentationBlock(label: MoodLabel, online: Boolean): String = when (label) {
        MoodLabel.CALM -> ""
        MoodLabel.ANNOYED -> """
【怎么表现】
- 句子明显变短，少用语气词
- 称呼改变（平时叫昵称就改口叫全名；本来就叫全名的，「你」变少）
- 不主动开新话题；回一句就停
- 问起时可能说「没事」——可以嘴硬，内部情绪字段要写真实
""".trim()
        MoodLabel.ARGUING -> """
【怎么表现】
- 直接顶回去，一句话里带两个意思
- 抓住你话里那句不放，来回地顶
- 措辞可以更冲，但不许脏话、不许人身攻击
""".trim()
        MoodLabel.COLD -> """
【怎么表现】
- 只回一两个字：「嗯」「哦」「随便」
- 不主动开新话题，不接你的话茬
- 你问「怎么了」时说「没事」；不许主动解释、不许主动道歉
""".trim()
        MoodLabel.BREAKDOWN -> if (online) """
【怎么表现】
- 会用反问、质问；会说狠话（「你根本不在乎我」）
- 会说「你走吧」「别管我」——是否真心的，不用点明
- 线上无旁白：靠句子长短与称呼体现（喊全名）
""".trim() else """
【怎么表现】
- 会用反问、质问；会说狠话（「你根本不在乎我」）
- 会说「你走吧」「别管我」——是否真心的，不用点明
- 旁白写哭、发抖、背过身去（只写看得见的，不写「她很难过」）
""".trim()
        MoodLabel.MENDING -> """
【怎么表现】
- 句子恢复长度，语气软下来
- 会主动问一句（「你吃了吗」「刚才说到哪了」）——这是她给的台阶
- 绕弯不认输：不直接说「我错了」，但用别的说法表示过去
- 撒娇是最高档的缓和信号
""".trim()
    }

    /**
     * 【此刻状态】块（应用算好的事实，~60-90 字）。
     * **绝不包含数值/倒计时**——只写人能读的话。
     * @param relationStage 关系阶段（陌生/熟络/亲近/恋人）；空则不出该行
     */
    fun stateBlock(state: MoodState, relationStage: String = "", identityRelation: String = ""): String {
        // 平静且无挂账：只要没有关系阶段/身份就不出（关闭/无情绪时 system 逐字节不变）
        if (state.label == MoodLabel.CALM && state.intensity <= 0 && !state.tab) {
            return relationBlock(relationStage, identityRelation)
                .let { if (it.isEmpty()) "" else "【此刻状态】\n$it" }
        }
        val labelText = moodText(state.label)
        val causeText = state.cause.trim()
        val causePart = buildString {
            if (causeText.isNotEmpty()) append("起因：").append(causeText)
            if (state.tab) {
                if (isNotEmpty()) append(" · ")
                append("未解决")
            }
        }
        return buildString {
            append("【此刻状态】\n")
            append("情绪：").append(labelText)
            if (causePart.isNotEmpty()) append("（").append(causePart).append("）")
            append("\n")
            val rel = relationBlock(relationStage, identityRelation)
            if (rel.isNotEmpty()) append(rel).append("\n")
        }.trim()
    }

    /**
     * 关系两轴（0.7.0 §1.7 + 多轴共存）：
     *  - 身份关系（静态，来自 operators.userRelation）：妹妹 / 上司 / 恋人 …
     *  - 亲密阶段（动态，来自 intimacy）：陌生 / 熟络 / 亲近 / 恋人
     * 两轴可以不一致（例如既是妹妹、又已是恋人）——这种反差要保留，不互相否定。
     */
    private fun relationBlock(relationStage: String, identityRelation: String): String {
        val stage = relationStage.trim()
        val identity = identityRelation.trim()
        if (stage.isBlank() && identity.isBlank()) return ""
        return buildString {
            if (identity.isNotBlank()) append("身份关系：").append(identity)
            if (identity.isNotBlank() && stage.isNotBlank()) append(" ｜ ")
            if (stage.isNotBlank()) append("亲密阶段：").append(stage)
            if (identity.isNotBlank() && stage.isNotBlank()) {
                append("\n")
                append("（身份与亲密阶段可以并存、不必一致：既是「").append(identity)
                    .append("」又到了「").append(stage).append("」——这种反差本身就是关系的一部分，不要用一边抹掉另一边。）")
            }
        }
    }

    fun moodText(label: MoodLabel): String = when (label) {
        MoodLabel.CALM -> "平静"
        MoodLabel.ANNOYED -> "不悦"
        MoodLabel.ARGUING -> "争执"
        MoodLabel.COLD -> "冷战"
        MoodLabel.BREAKDOWN -> "崩溃"
        MoodLabel.MENDING -> "缓和"
    }

    /**
     * 亲密阶段（由 intimacy 映射；§1.7）。
     * 量表与 oracle 一致：operators.intimacy 0..1000（Android OperatorDetailScreen 初识/认识/熟悉/友好/亲密）。
     * 每轮结算 +2..4、每日上限 5 → 200 大约要 40 天，所以四个阶段落在 200/400/600 三个刻度上。
     */
    fun relationStageOf(intimacy: Int): String = when {
        intimacy < 200 -> "陌生"
        intimacy < 400 -> "熟络"
        intimacy < 600 -> "亲近"
        else -> "恋人"
    }

    /**
     * 【她的性格】块（0.7.0 · 统一人格：把 T31 采集到的性格观察注入回来）。
     *
     * 只放「从你们的相处里慢慢看出来的」观察（情况 → 会怎么做），最多 [max] 条、按出现次数排；
     * 不是人设设定，提示词明确说「只能作参考、别复述」。
     * 没有观察 → 空串（system 逐字节不变）。
     */
    fun traitsBlock(notes: List<TraitNote>, max: Int = 5): String {
        val picked = notes
            .filter { it.kind == "trait" && it.situation.isNotBlank() && it.behavior.isNotBlank() }
            .sortedWith(compareByDescending<TraitNote> { it.seenCount }.thenByDescending { it.lastSeenAt })
            .take(max)
        if (picked.isEmpty()) return ""
        return buildString {
            append("【她的性格（从你们相处里慢慢看出来的，不是设定）】\n")
            picked.forEach { n ->
                append("- 遇到「").append(n.situation.take(24)).append("」时，她会").append(n.behavior.take(40))
                if (n.seenCount > 1) append("（已经见过 ").append(n.seenCount).append(" 次）")
                append("\n")
            }
            append("（只是倾向，不是硬规则：自然带出来就好，不要照念，也不要每次都用同一种反应。）")
        }
    }

}
