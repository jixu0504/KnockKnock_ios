package com.rhodes.privatechat.shared.prompt

/**
 * 自动内容的「文风方案」（0.6.0）。
 *
 * 需求：自动动态与主动消息要像真人日常，避免流水账 / 工作报告腔；动态不必围绕用户，
 * 角色可以正常分享自己的心情与生活。这里提供 3 套可选文风，用户可在设置里切换。
 *
 * 纯字符串常量，便于单测与前端预览。
 */
object AutoContentStyles {

    const val KEY_MOMENT_STYLE = "moment_style"
    const val KEY_PROACTIVE_STYLE = "proactive_style"

    /** 动态文风：A 随手一记 / B 小情绪吐槽 / C 生活片段分享。 */
    object MomentA {
        const val NAME = "极简记录"
        const val BLOCK = """
【文风：极简记录】
- 通常 1~8 字，最多两个信息点。
- 只写当下最直接的状态或事实，不解释、不评价、不铺垫。
- 不追求可爱、不追求有趣、不设计结尾。
"""
    }

    object MomentB {
        const val NAME = "日常记录"
        const val BLOCK = """
【文风：日常记录（默认）】
- 通常 10~25 字，1~2 句，用空格断开。
- 像随手记一笔：可能只是一个画面、一个动作、一句事实。
- 不主动加评论、不加反转、不加包袱、不升华。
- 如果没什么可说，就写得更短；不要为了填满字数而补充内容。
"""
    }

    object MomentC {
        const val NAME = "碎碎念"
        const val BLOCK = """
【文风：碎碎念】
- 30~60 字，3~4 行短句分行；只在确有情绪波动或具体小事时使用。
- 允许语义不闭合、临时改口、重复半句；但不要设计包袱。
- 可以没有结论，写完就停。
"""
    }

    /** 主动消息文风：A 随口一句 / B 分享当下 / C 半句关心。 */
    object ProactiveA {
        const val NAME = "随口一句"
        const val BLOCK = """
【MessageStyle：随口一句】
- 一两句，像突然想起对方就随手发的，不解释为什么现在发。
- 不寒暄、不报备、不总结；不要"在吗""忙不忙"这种空话开场。
"""
    }

    object ProactiveB {
        const val NAME = "分享当下"
        const val BLOCK = """
【MessageStyle：分享当下】
- 从你此刻正在做的事、看到的东西、冒出来的念头起头，顺带问对方一句。
- 允许和对方无关；重点是自然、有画面。
- 不要列举，不要写"今天做了A、B、C"。
"""
    }

    object ProactiveC {
        const val NAME = "半句关心"
        const val BLOCK = """
【MessageStyle：半句关心】
- 语气亲一些：提醒、惦记、轻微吐槽式的关心都行，但别腻、别说教。
- 可以带一点你自己的情绪或小请求。
- 不要连续追问，不要写成客服回复。
"""
    }

    val momentOptions: List<Pair<String, String>> = listOf(
        "A" to MomentA.NAME, "B" to MomentB.NAME, "C" to MomentC.NAME,
    )
    val proactiveOptions: List<Pair<String, String>> = listOf(
        "A" to ProactiveA.NAME, "B" to ProactiveB.NAME, "C" to ProactiveC.NAME,
    )

    fun momentBlock(styleKey: String): String = when (styleKey.uppercase()) {
        "B" -> MomentB.BLOCK
        "C" -> MomentC.BLOCK
        else -> MomentA.BLOCK
    }

    fun proactiveBlock(styleKey: String): String = when (styleKey.uppercase()) {
        "B" -> ProactiveB.BLOCK
        "C" -> ProactiveC.BLOCK
        else -> ProactiveA.BLOCK
    }

    /** 从 settings 读取（默认 A）。 */
    fun momentStyleKey(settings: com.rhodes.privatechat.shared.settings.SettingsRepository): String =
        settings.getString(KEY_MOMENT_STYLE, "B").ifBlank { "B" }

    fun proactiveStyleKey(settings: com.rhodes.privatechat.shared.settings.SettingsRepository): String =
        settings.getString(KEY_PROACTIVE_STYLE, "B").ifBlank { "B" }

    // ------------------------------------------------------------------
    // 0.6.1 生活流颗粒度规则（需求方给定，动态生成必挂）
    // ------------------------------------------------------------------

    /** 通用规则（0.6.3 修订）：目标是「自然发生的表达」，不是「像真人的有趣文案」。 */
    const val MOMENT_RULES: String = """
【最高原则】
真正需要模拟的不是「一个人如何写出有趣的动态」，而是「一个人在什么情况下会想发出这样一条动态」。
因此：不要为了显得真实而制造趣味；不要为了显得像人而设计人格。
- 可以不幽默、不完整、没有主题、没有结尾；可以只有一个信息点。
- 不要每条都承担「写作任务」：允许某条动态毫无修辞、毫无情绪、没什么信息价值。
- 不要每条都试图证明发布者是个有趣的人。

【§1 禁止强制制造笑点】
- 不要求包袱，不主动为普通事件加反转，不刻意找喜剧结尾。
- 不为了幽默而增加与事件无关的信息；不要求每条都体现鲜明人格。
- 允许平铺直叙事实，不加评价。（小例子：「又是蛋包饭 这个月第二十七碗 账记长官头上」这种三段式段子=反面样本，除非上下文真的发生了这些事，否则不写。）
- 幽默只能是表达者当下自然冒出来的，不能是每次必须完成的任务。

【§2 禁止无依据的私人细节】
以下必须有历史上下文/明确事实支持，否则不得出现：
- 具体时间、数字、次数（如「第27碗」「三点」）
- 姓名、昵称、称呼（如「长官」「那个谁」的具体指代）
- 私人关系、共同经历
- 消费记录、生活习惯
- 用户的口头禅
- 尚未发生的个人经历
没有证据就不补充；宁可含糊，也不要编。

【§3 降低修辞密度】
默认减少：三段式段子、刻意反转、排比对仗、人为夸张、无关比喻、强行自嘲、人为语气词、刻意设计的最后一句。
允许只有一句话、没有明确结尾、没有任何修辞。

【§4 自然表达冗余（不要句句精简、句句有用）】
允许自然重复、口语补充、临时改口、语义不完全闭合、省略主语、突然结束、没有明显信息价值的日常记录。
但不得刻意制造语病、错别字、无意义混乱。

【§5 不强制网络流行语】
「绷不住了 / 绝了 / 笑死 / 有品 / 狠狠爱了 / 属于是」这类词，只有符合该角色长期说话习惯时才可用；
不得为了真人感随机加入；用不用由角色习惯决定，不由风格模板决定。

【阶段一：表达动机】由系统给出「本次动机」；动机不明确时，允许只记录事实。
【阶段二：语境提取】只使用本轮提示里真实提供的材料（记忆/近况/照片/角色资料）；没有的材料不补。
【阶段三：自然表达】用最少的必要语言说完当前内容；不主动增加人生感悟、包袱、人格标签、情绪总结、额外背景、无依据数字。
【阶段四：AI 味自检（输出前在心里过一遍，发现问题就删，不要继续润色）】
1) 是否为了搞笑构造了三段式？
2) 是否杜撰了具体信息？
3) 是否每条都有某种修辞？
4) 是否为了展示性格硬塞口头禅？
5) 是否出现突兀的称呼？
6) 是否在普通事件后强行加总结或反转？
7) 是否为了「完整」补了没发生过的内容？
任何一项命中 → 删掉那部分，再输出。
"""

    /** 由本机推断「本次表达动机」（不调用模型）。 */
    fun inferMotive(triggerKind: String, hasImage: Boolean, guide: String, hour: Int): String {
        val g = guide.trim()
        return when {
            hasImage -> "分享照片/一个画面（重点写你看到的，不必解释）"
            g.isNotEmpty() -> "按用户给的方向记录（只作为选材，不要照抄成对用户说话）"
            hour in 0..5 -> "深夜的一点当下状态（允许很短、允许没头没尾）"
            triggerKind == "manual" -> "随手记录（可以只有一个信息点）"
            else -> "日常记录（动机可以不明确；允许不完整）"
        }
    }
    /** 长度档位（长尾分布：30% 极简 / 50% 常规 / 20% 碎碎念）。 */
    enum class LengthBucket(val min: Int, val max: Int, val note: String) {
        FRAGMENT(1, 8, "极简碎片：一个词或一句短状态即可，例如「困死」「又下雨了」"),
        SLICE(10, 25, "常规记录：1~2 句，用空格断句；可以只有一个信息点"),
        RANT(30, 60, "碎碎念：3~4 行短句分行（仅在确有情绪或具体小事时）；不要求有结论"),
    }

    /** 按 30/50/20 概率确定长度档位（用稳定哈希，保证同一帖子重算一致）。 */
    fun lengthBucket(seed: String): LengthBucket {
        var h: UInt = 2_166_136_261u
        for (b in seed.encodeToByteArray()) { h = h xor b.toUInt(); h *= 16_777_619u }
        val p = (h % 100u).toInt()
        return when {
            p < 30 -> LengthBucket.FRAGMENT
            p < 80 -> LengthBucket.SLICE
            else -> LengthBucket.RANT
        }
    }

    fun lengthInstruction(bucket: LengthBucket): String =
        "【字数】${bucket.min}~${bucket.max} 字。${bucket.note}。不要为了凑字数加内容。"

    /** 常见 AI 腔结尾词（用于生成后的兜底裁剪）。 */
    val BANNED_TAIL_PREFIXES: List<String> = listOf(
        "希望", "生活", "努力", "原来", "其实", "有时候", "也许", "至少", "加油", "总之", "最后",
    )

    /** 生成后兜底裁剪：去 #话题#、【标题】、Markdown 列表，去掉结尾升华句与多余空行。 */
    fun sanitizeMoment(raw: String): String {
        var text = raw.trim()
        text = text.replace(Regex("#[^#\n]{1,24}#"), " ")
        text = text.replace(Regex("【[^】\n]{1,24}】"), " ")
        text = text.replace(Regex("^\\s*\\d+[.、]\\s*", RegexOption.MULTILINE), "")
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var end = lines.size
        while (end > 0) {
            val last = lines[end - 1]
            if (BANNED_TAIL_PREFIXES.any { last.startsWith(it) }) end-- else break
        }
        return lines.take(end).joinToString("\n").trim()
    }

    // ------------------------------------------------------------------
    // 0.6.2 角色口吻个性化（纯本机规则，不调用模型）
    // ------------------------------------------------------------------

    /**
     * 从角色人设文本里提炼「口吻倾向」——关键词命中即追加对应的写法约束。
     * 全部在设备端完成（纯字符串判断），生成动态/消息时只额外附带这段说明，
     * **不会为此多调用一次 provider**。
     */
    fun personaVoice(name: String, persona: String): String {
        val p = persona
        fun has(vararg keys: String) = keys.any { p.contains(it) }
        val traits = mutableListOf<String>()

        if (has("寡言", "话少", "冷淡", "沉默", "惜字", "不爱说话", "懒得说")) {
            traits += "句子更短，能省则省；常以名词/动词开头，少用语气词；不解释，不寒暄。"
        }
        if (has("活泼", "话多", "开朗", "跳脱", "元气", "爱笑", "闹腾")) {
            traits += "分句多、节奏快；可带语气词和轻微夸张；偶尔自我打岔。"
        }
        if (has("暴躁", "易怒", "脾气", "凶", "不耐烦", "毒舌")) {
            traits += "语气冲，短句和反问多；吐槽直接；不耐烦时句子更碎。"
        }
        if (has("严谨", "理性", "冷静", "认真", "军人", "纪律", "训练")) {
            traits += "用事实和数字说话；少用形容词；语气平，句子干净利落。"
        }
        if (has("温柔", "体贴", "柔和", "亲切", "照顾")) {
            traits += "语气轻，句子稍长一点；会注意到细节；不抢话，不夸张。"
        }
        if (has("自嘲", "自卑", "社恐", "内向", "笨拙")) {
            traits += "容易自嘲或先否定自己；句子常留半截；遇到夸奖会转移话题。"
        }
        if (has("骄傲", "自信", "张扬", "高傲", "优越")) {
            traits += "带一点理所当然的自信；喜欢下判断；偶尔轻蔑地短评一句。"
        }
        if (has("成熟", "稳重", "年长", "长辈", "靠谱")) {
            traits += "语气稳，不追热点；句尾常收得住，不用力。"
        }
        if (has("吃货", "爱吃", "甜食", "美食", "零食")) {
            traits += "容易把话题拐到吃的；对食物细节（口感、分量、价格）更敏感。"
        }
        if (traits.isEmpty()) {
            traits += "按人设里最突出的那一条说话；宁可少写，也别写成通用旁白。"
        }
        return buildString {
            appendLine("【${name}的口吻（本机规则提炼，务必体现在句子里）】")
            traits.forEach { appendLine("- $it") }
            appendLine("- 这里只是「语言习惯」，不是表演人格：不要为了显得有性格而加包袱、口头禅或固定句式。")
            appendLine("- 称呼、数字、经历都必须来自本轮材料；没有依据就不写。")
            appendLine("- 宁可平淡，也不要刻意设计一句「很像${name}」的金句。")
        }.trimEnd()
    }

    /** 由 Operator 直接组装（commonMain 里 operator 数据可用）。 */
    fun personaVoice(operator: com.rhodes.privatechat.shared.model.Operator): String =
        personaVoice(
            name = operator.name.ifBlank { "角色" },
            persona = operator.privatePrompt.ifBlank { operator.description }.ifBlank { operator.groupPrompt },
        )

}
