package com.rhodes.privatechat.shared.domain.plf

/**
 * 情境词库 + 分类器（纯规则、可覆盖）。
 *
 * 任务书 §6：10 个可重叠情境。一条文本可以同时属于多个情境（「跑了五公里，累死了」
 * = exercise + emotional + daily_life），所以分类结果是 Set 而不是单标签。
 *
 * 覆盖方式：`PlfContextLexicon(overrides = mapOf("food" to listOf("烤冷面")))`
 * —— 同名情境覆盖词表，新情境名追加。设置页/资源包接入时无需改本文件。
 */
class PlfContextLexicon(
    overrides: Map<String, List<String>> = emptyMap(),
) {

    private val table: Map<String, List<String>> = run {
        val merged = linkedMapOf<String, List<String>>()
        merged.putAll(DEFAULT_KEYWORDS)
        overrides.forEach { (k, v) -> merged[k] = v }
        merged
    }

    val contexts: Set<String> get() = table.keys

    /**
     * 情境分类：文本关键词命中即命中；动机（motive）只作为同义词补充；
     * persona 只在文本极短（≤10 字）且结果为空时补 1 个角色固定情境，
     * 避免把「人设是军人」误判成每条动态都写训练。
     */
    fun classify(text: String, motive: String = "", persona: String = ""): Set<String> {
        val out = linkedSetOf<String>()
        table.forEach { (context, keywords) ->
            if (keywords.any { it.isNotEmpty() && (text.contains(it) || motive.contains(it)) } ||
                MOTIVE_KEYWORDS[context]?.any { it.isNotEmpty() && motive.contains(it) } == true
            ) {
                out += context
            }
        }

        // 结构启发式：有后果/推进词且句数够，视为故事叙述（否则很多短日记会漏）。
        if (PlfText.sentences(text).size >= 3 && PlfText.containsAny(text, PlfWordLists.CONSEQUENCE)) {
            out += PlfContexts12.STORYTELLING
        }
        // 换行分行 + 多条信息点，按故事/日常处理
        if (text.count { it == '\n' } >= 2) out += PlfContexts12.DAILY_LIFE

        if (out.isEmpty() && persona.isNotBlank()) {
            val personaHit = table.entries.firstOrNull { (_, keywords) ->
                keywords.any { it.isNotEmpty() && persona.contains(it) }
            }
            if (personaHit != null) out += personaHit.key
        }
        // 兜底：绝大多数个人动态都是日常记录；给一个上下文总比检索不到特征好。
        if (out.isEmpty()) out += PlfContexts12.DAILY_LIFE
        return out
    }

    companion object {
        val DEFAULT_KEYWORDS: Map<String, List<String>> = linkedMapOf(
            PlfContexts12.DAILY_LIFE to listOf(
                "今天", "昨天", "早上", "中午", "下午", "晚上", "起来", "起床", "睡", "上班", "下班",
                "回家", "洗澡", "衣服", "天气", "地铁", "通勤", "日常", "刷牙", "打扫", "出门", "买东西",
                "被子", "房间", "路上", "排队",
            ),
            PlfContexts12.FOOD to listOf(
                "吃", "饭", "蛋包饭", "面", "咖啡", "奶茶", "饿", "早餐", "午餐", "晚餐", "夜宵", "宵夜",
                "外卖", "餐厅", "食堂", "零食", "火锅", "烧烤", "甜", "咸", "辣", "喝", "煮", "烤",
                "碗", "菜单", "套餐", "面包", "米饭", "炒饭", "汤",
            ),
            PlfContexts12.EXERCISE to listOf(
                "跑", "练", "健身", "训练", "深蹲", "卧推", "公里", "组", "拉伸", "出汗", "球场",
                "哑铃", "配速", "体能", "跳绳", "步", "心率", "肌肉", "热身", "教练",
            ),
            PlfContexts12.HOBBY to listOf(
                "游戏", "动画", "漫画", "电影", "音乐", "书", "画", "手办", "摄影", "钓鱼", "牌",
                "模型", "追番", "听歌", "小说", "剧", "节目", "演奏", "弹", "画师", "展",
            ),
            PlfContexts12.SOCIAL to listOf(
                "朋友", "同事", "群", "约", "聊天", "一起", "聚会", "见面", "室友", "对象",
                "大家", "谢谢", "哈哈", "发消息", "回消息", "陪我", "带你", "认识",
            ),
            PlfContexts12.COMPLAINT to listOf(
                "烦", "累死", "难受", "气死", "服了", "无语", "破", "坏了", "又", "不想",
                "垃圾", "崩溃", "倒霉", "疯了", "受够", "凭什么", "真行", "离谱", "难顶",
            ),
            PlfContexts12.EMOTIONAL to listOf(
                "开心", "难过", "高兴", "委屈", "害怕", "紧张", "安心", "空落", "孤独", "心情",
                "情绪", "想哭", "失落", "生气", "慌", "感动", "烦", "累", "心疼",
            ),
            PlfContexts12.ACHIEVEMENT to listOf(
                "完成", "搞定", "终于", "第一", "成功", "破纪录", "做完", "过了", "拿下",
                "通关", "赢了", "达标", "进度", "结项", "交差",
            ),
            PlfContexts12.OBSERVATION to listOf(
                "看到", "发现", "好像", "似乎", "感觉", "注意到", "原来", "街上", "窗", "天气",
                "天空", "楼下", "路过", "听见", "味道", "声音", "光",
            ),
            PlfContexts12.STORYTELLING to listOf(
                "因为", "当时", "然后", "后来", "结果", "于是", "那天", "本来", "一开始",
                "事情是", "讲个", "接着", "过了", "等到",
            ),
        )

        /** 动机同义词：动机描述里出现这些词 → 补对应情境（不单独成情境）。 */
        internal val MOTIVE_KEYWORDS: Map<String, List<String>> = mapOf(
            PlfContexts12.DAILY_LIFE to listOf("日常", "随手", "记录", "当下状态"),
            PlfContexts12.OBSERVATION to listOf("照片", "画面", "看到", "观察"),
            PlfContexts12.EMOTIONAL to listOf("深夜", "情绪", "心情"),
            PlfContexts12.SOCIAL to listOf("问候", "存在感", "互动"),
        )

        val DEFAULT = PlfContextLexicon()
    }
}

/**
 * 表达行为分类（任务书 §3.4 的 9 类，规则打分取最高）。
 *
 * 9 类：daily_record / instant_reaction / complaint / self_expression / social_interaction /
 * storytelling / interest_share / emotional_release / info_record。
 * 这是「这条动态在做什么」的单标签分布（情境才是多标签）。
 */
object PlfPragmatic {

    const val DAILY_RECORD = "daily_record"
    const val INSTANT_REACTION = "instant_reaction"
    const val COMPLAINT = "complaint"
    const val SELF_EXPRESSION = "self_expression"
    const val SOCIAL_INTERACTION = "social_interaction"
    const val STORYTELLING = "storytelling"
    const val INTEREST_SHARE = "interest_share"
    const val EMOTIONAL_RELEASE = "emotional_release"
    const val INFO_RECORD = "info_record"

    val ALL: List<String> = listOf(
        DAILY_RECORD, INSTANT_REACTION, COMPLAINT, SELF_EXPRESSION, SOCIAL_INTERACTION,
        STORYTELLING, INTEREST_SHARE, EMOTIONAL_RELEASE, INFO_RECORD,
    )

    val NAMES: Map<String, String> = mapOf(
        DAILY_RECORD to "日常记录",
        INSTANT_REACTION to "即时反应",
        COMPLAINT to "吐槽",
        SELF_EXPRESSION to "自我表达",
        SOCIAL_INTERACTION to "社交互动",
        STORYTELLING to "故事叙述",
        INTEREST_SHARE to "兴趣分享",
        EMOTIONAL_RELEASE to "情绪释放",
        INFO_RECORD to "信息记录",
    )

    private const val KEYWORD_SCORE = 2
    private const val WEAK_SCORE = 1

    /** 单标签分类（确定性：同分按 [ALL] 顺序取先）。 */
    fun classify(text: String): String {
        val scores = linkedMapOf<String, Int>()
        fun add(category: String, score: Int) {
            if (score <= 0) return
            scores[category] = (scores[category] ?: 0) + score
        }

        val len = PlfText.visibleLength(text)
        val sentences = PlfText.sentences(text)
        val contexts = PlfContextLexicon.DEFAULT.classify(text)

        if (PlfContexts12.COMPLAINT in contexts) add(COMPLAINT, KEYWORD_SCORE + 1)
        if (PlfContexts12.EMOTIONAL in contexts) add(EMOTIONAL_RELEASE, KEYWORD_SCORE)
        if (PlfContexts12.SOCIAL in contexts) add(SOCIAL_INTERACTION, KEYWORD_SCORE)
        if (PlfContexts12.HOBBY in contexts) add(INTEREST_SHARE, KEYWORD_SCORE)
        // 日常记录只认**显式**日常/饮食词：情境分类器会给无关键词文本兜底 daily_life，
        // 那个兜底不应该在表达行为打分里凭空加分，否则会压过自我表达/信息记录。
        val dailyKeywords = PlfContextLexicon.DEFAULT_KEYWORDS[PlfContexts12.DAILY_LIFE].orEmpty() +
            PlfContextLexicon.DEFAULT_KEYWORDS[PlfContexts12.FOOD].orEmpty()
        if (PlfText.containsAny(text, dailyKeywords)) add(DAILY_RECORD, KEYWORD_SCORE)

        if (PlfText.containsAny(text, listOf("我觉得", "我想", "我的", "对于我", "对我来说", "我心里"))) {
            add(SELF_EXPRESSION, KEYWORD_SCORE)
        }
        if (PlfText.containsAny(text, PlfWordLists.BACKGROUND) && PlfText.containsAny(text, PlfWordLists.CONSEQUENCE)) {
            add(STORYTELLING, KEYWORD_SCORE + 1)
        }
        if (PlfText.containsAny(text, PlfWordLists.CONSEQUENCE)) add(STORYTELLING, WEAK_SCORE)
        if (sentences.size >= 3) add(STORYTELLING, WEAK_SCORE)
        if (len >= 50) add(STORYTELLING, WEAK_SCORE)

        // 即时反应：极短，或短 + 感叹/问号/emoji
        val emoji = PlfText.emojis(text).size
        if (len <= 8) add(INSTANT_REACTION, KEYWORD_SCORE + 1)
        else if (len <= 14 && (emoji > 0 || text.contains('！') || text.contains('？'))) add(INSTANT_REACTION, KEYWORD_SCORE)

        // 信息记录：时间/地点/价格/数字/通知类词
        val infoSignals = PlfText.matchedTerms(
            text,
            listOf("时间", "地点", "价格", "通知", "记一下", "提醒", "截止", "报名", "地址", "会议", "改到"),
        ).size
        if (infoSignals > 0) add(INFO_RECORD, KEYWORD_SCORE + (if (len >= 20) 1 else 0))
        if (len >= 30 && PlfText.sentences(text).none { PlfText.isFragmentSentence(it) } && infoSignals > 0) {
            add(INFO_RECORD, WEAK_SCORE)
        }

        val best = PlfPragmatic.ALL.maxByOrNull { scores[it] ?: 0 } ?: DAILY_RECORD
        return if ((scores[best] ?: 0) <= 0) DAILY_RECORD else best
    }
}