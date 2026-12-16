package com.rhodes.privatechat.shared.domain.persona

/**
 * 0.7.1 人格系统 · 情绪表现文案（计划书 §3.2）。
 *
 * 只负责把情绪状态翻译成注入给模型的文本块（绝不注入数值/分数）。
 * traits 块留到 P3。
 */
object MoodPresentation {

    /**
     * 【此刻状态】块（应用算好的事实）。
     * **绝不包含数值/倒计时**——只写人能读的话。
     * @param relationStage 关系阶段（陌生/熟络/亲近/恋人）；空则不出该行
     * @param identityRelation 身份关系（来自 operators.userRelation）；空则不出
     */
    fun stateBlock(
        state: MoodState,
        relationStage: String = "",
        identityRelation: String = "",
    ): String {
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
     * 关系两轴：
     *  - 身份关系（静态，来自 operators.userRelation）：妹妹 / 上司 / 恋人 …
     *  - 亲密阶段（动态）：陌生 / 熟络 / 亲近 / 恋人
     * 两轴可以不一致——这种反差要保留，不互相否定。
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
                    .append("」又到了「").append(stage)
                    .append("」——这种反差本身就是关系的一部分，不要用一边抹掉另一边。）")
            }
        }
    }

    /**
     * 【怎么表现】文案（六态各一套；CALM 返回空串）。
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
     * 【她的性格】块（P3 性格观察）：只输出 kind=="trait" 的观察，
     * 按 seenCount desc / lastSeenAt desc 取前 max 条；没有观察返回空串。
     * 写明「只是倾向，不是硬规则」，避免模型把它当设定照念。
     */
    fun traitsBlock(notes: List<TraitNote>, max: Int = 5): String {
        val picked = notes
            .filter { it.kind == "trait" && it.situation.isNotBlank() && it.behavior.isNotBlank() }
            .sortedWith(
                compareByDescending<TraitNote> { it.seenCount }
                    .thenByDescending { it.lastSeenAt }
            )
            .take(max.coerceAtLeast(0))
        if (picked.isEmpty()) return ""
        return buildString {
            append("【她的性格（从你们相处里慢慢看出来的，不是设定）】")
            picked.forEach { note ->
                append("\n- 遇到「").append(note.situation.trim()).append("」时，她会")
                    .append(note.behavior.trim()).append("（见过 ").append(note.seenCount).append(" 次）")
            }
            append("\n（只是倾向，不是硬规则：自然带出来就好，不要照念。）")
        }
    }

    /** 情绪中文名。 */
    /**
     * 关系张力（由情绪强度导出，0~9 → 无/低/中/高）。只用于展示；不进提示词、不加新状态。
     */
    fun tensionText(state: MoodState): String = when {
        state.label == MoodLabel.CALM && state.intensity <= 0 -> "无"
        state.intensity >= 6 -> "高"
        state.intensity >= 3 -> "中"
        else -> "低"
    }

    fun moodText(label: MoodLabel): String = when (label) {
        MoodLabel.CALM -> "平静"
        MoodLabel.ANNOYED -> "不悦"
        MoodLabel.ARGUING -> "争执"
        MoodLabel.COLD -> "冷战"
        MoodLabel.BREAKDOWN -> "崩溃"
        MoodLabel.MENDING -> "缓和"
    }
}
