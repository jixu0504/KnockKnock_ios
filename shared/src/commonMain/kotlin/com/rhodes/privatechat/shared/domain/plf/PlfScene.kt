package com.rhodes.privatechat.shared.domain.plf

/**
 * 场景分档（零 schema 变更：写在样本 `contextTags` 的 `scene:<x>` 标签里）。
 *
 * 背景（`docs/plf-角色语料爬取规格-v1.md`）：爬到的官方台词大多是严肃剧情对白，
 * **语形可学，内容可弃**。剧情/战斗台词的形式特征只允许用于剧情/战斗场景，
 * 日常生成必须排除 `scene:story`；`unknown` 保守按 story 处理（不用于日常）。
 *
 * 标签规则：
 * - 样本入库时写入 `scene:daily|social|combat|story|emotional|unknown`；
 * - 特征 `contexts` 是所属样本情境的并集，所以会同时带语义情境（food/daily_life…）与 scene 标签；
 * - 检索时把 scene 标签从「语义情境」里剥离出去，单独做场景闸门（[allowedFor]）；
 * - 没有 scene 标签的老数据/纯统计特征不设限（兼容旧库）。
 */
object PlfScene {

    const val DAILY = "daily"
    const val SOCIAL = "social"
    const val COMBAT = "combat"
    const val STORY = "story"
    const val EMOTIONAL = "emotional"
    const val UNKNOWN = "unknown"

    const val TAG_PREFIX = "scene:"

    val ALL: List<String> = listOf(DAILY, SOCIAL, COMBAT, STORY, EMOTIONAL, UNKNOWN)

    /** 当前场景属于「日常类」→ 排除 story/unknown 特征。 */
    val DAILY_LIKE: Set<String> = setOf(DAILY, SOCIAL, EMOTIONAL, UNKNOWN)

    /** 特征场景属于「剧情类」→ 日常类当前场景不可用。 */
    val STORY_LIKE: Set<String> = setOf(STORY, UNKNOWN)

    private val ALIASES: Map<String, String> = mapOf(
        "daily" to DAILY, "日常" to DAILY, "日常生活" to DAILY, "day" to DAILY,
        "social" to SOCIAL, "社交" to SOCIAL, "互动" to SOCIAL,
        "combat" to COMBAT, "战斗" to COMBAT, "任务" to COMBAT, "batch" to COMBAT,
        "story" to STORY, "剧情" to STORY, "主线" to STORY, "严肃" to STORY,
        "emotional" to EMOTIONAL, "情绪" to EMOTIONAL, "情感" to EMOTIONAL,
        "unknown" to UNKNOWN, "" to UNKNOWN, "none" to UNKNOWN, "未知" to UNKNOWN,
    )

    fun normalize(raw: String?): String {
        val key = raw?.trim()?.lowercase() ?: return UNKNOWN
        return ALIASES[key] ?: if (key in ALL) key else UNKNOWN
    }

    fun tag(scene: String): String = TAG_PREFIX + normalize(scene)

    fun isSceneTag(context: String): Boolean = context.startsWith(TAG_PREFIX)

    /** 从特征/样本 contexts 里取出 scene 集合（去掉前缀）。 */
    fun tagsOf(contexts: Set<String>): Set<String> =
        contexts.filter { isSceneTag(it) }.map { normalize(it.removePrefix(TAG_PREFIX)) }.toSet()

    /** 展示用主场景（多场景时按 [ALL] 顺序取第一个；没有 scene 标签 → unknown）。 */
    fun sceneOf(contexts: Set<String>): String {
        val tags = tagsOf(contexts)
        return ALL.firstOrNull { it in tags } ?: UNKNOWN
    }

    /**
     * 场景闸门：
     * - 当前场景 = daily/social/emotional/unknown → 只排除「全部标签都是 story/unknown」的特征；
     * - 当前场景 = story/combat → 全部允许（剧情/战斗场景可以借用日常语形）；
     * - 特征没有 scene 标签（老数据/纯统计）→ 不设限。
     */
    fun allowedFor(currentScene: String, featureScenes: Set<String>): Boolean {
        val current = normalize(currentScene)
        if (current !in DAILY_LIKE) return true
        if (featureScenes.isEmpty()) return true
        return !featureScenes.all { it in STORY_LIKE }
    }

    // ------------------------------------------------------------------
    // 自动场景分类（规则式，供 lead 的预处理脚本对齐口径 / 无 scene 语料兜底）
    // ------------------------------------------------------------------

    private val COMBAT_WORDS = listOf(
        "敌人", "攻击", "掩护", "撤退", "撤离", "警戒", "火力", "开火", "目标", "小心", "危险",
        "包围", "支援", "弹药", "护盾", "战斗", "上膛", "击中", "战术", "迎击", "冲锋", "锁定",
        "掩护我", "后撤", "防守", "阵型", "以太适性", "侵蚀",
    )

    private val STORY_WORDS = listOf(
        "新艾利都", "空洞", "以太", "绳匠", "代理人", "邦布", "治安局", "裂隙", "星见雅",
        "法厄同", "牺牲", "命运", "真相", "局势", "档案", "计划", "组织", "世界", "记忆",
        "契约", "传闻", "预言", "旧时代", "灾变", "终末",
    )

    private val FORMAL_WORDS = listOf(
        "务必", "记住", "告知", "汇报", "命令", "请求", "确认", "授权", "报告", "立即", "必须",
        "请您", "保重", "不可", "禁止", "必要时",
    )

    private val SOCIAL_WORDS = listOf(
        "你", "您", "谢谢", "抱歉", "一起", "等我", "好吗", "要不要", "陪我", "回头聊",
        "在吗", "早上好", "晚安", "辛苦了", "麻烦你", "拜托",
    )

    /**
     * 单条文本的场景判定（优先级 combat → story → emotional → social → daily → unknown）。
     *
     * 判定规则刻意保守：拿不准 → unknown（检索时按 story 处理，不用于日常生成）。
     * 与爬取规格 §5 的判定表对齐：吃穿住行/闲聊/抱怨 → daily；互动/关心 → social；
     * 明显情绪 → emotional；战斗/任务/指令 → combat；主线/设定/严肃对白 → story。
     */
    fun classify(text: String): String {
        val t = text.trim()
        if (t.isEmpty()) return UNKNOWN
        val len = PlfText.visibleLength(t)

        val combat = PlfText.matchedTerms(t, COMBAT_WORDS)
        val story = PlfText.matchedTerms(t, STORY_WORDS)
        val formal = PlfText.matchedTerms(t, FORMAL_WORDS)
        val social = PlfText.matchedTerms(t, SOCIAL_WORDS)
        // 「麻烦你了」里的「烦」不是情绪表达；剔除这类被合成词吞掉的情绪词。
        val emotional = PlfText.matchedTerms(t, PlfWordLists.DIRECT_EMOTION).filterNot { term ->
            term == "烦" && (t.contains("麻烦") || t.contains("繁琐"))
        }
        val exclamations = t.count { it == '！' || it == '!' }

        // 1) 战斗/任务指令
        if (combat.size >= 2) return COMBAT
        if (combat.isNotEmpty() && (formal.isNotEmpty() || len <= 24)) return COMBAT

        // 2) 主线 / 设定 / 严肃对白（专名密度高，或正式措辞多）
        if (story.size >= 2) return STORY
        if (story.isNotEmpty() && (formal.isNotEmpty() || len >= 28)) return STORY
        if (formal.size >= 2 && len >= 20) return STORY

        // 3) 明显情绪
        if (emotional.size >= 2 || (emotional.isNotEmpty() && exclamations >= 2)) return EMOTIONAL
        if (emotional.isNotEmpty() && len <= 16 && PlfContexts12.COMPLAINT in PlfContextLexicon.DEFAULT.classify(t)) {
            return EMOTIONAL
        }

        // 4) 社交互动
        if (social.size >= 2) return SOCIAL
        if (social.isNotEmpty() && (t.contains('？') || t.contains('?') || len <= 12)) return SOCIAL

        // 5) 吃穿住行 / 闲聊 / 抱怨小事
        //    注意：不能用 PlfContextLexicon.classify 的结果判断——它会给无关键词文本兜底
        //    daily_life，那样 unknown 永远不会出现（保守策略就失效了）。这里只认显式关键词。
        val dailyKeywords = PlfContextLexicon.DEFAULT_KEYWORDS[PlfContexts12.DAILY_LIFE].orEmpty() +
            PlfContextLexicon.DEFAULT_KEYWORDS[PlfContexts12.FOOD].orEmpty()
        if (PlfText.containsAny(t, dailyKeywords)) return DAILY
        if (PlfText.containsAny(t, PlfContextLexicon.DEFAULT_KEYWORDS[PlfContexts12.COMPLAINT].orEmpty())) return DAILY
        if (PlfText.containsAny(t, PlfContextLexicon.DEFAULT_KEYWORDS[PlfContexts12.OBSERVATION].orEmpty())) return DAILY
        if (len <= 15) return DAILY
        return UNKNOWN
    }
}