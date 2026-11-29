package com.rhodes.privatechat.shared.photogen

/**
 * 角色照片生成 · 独立提示词模板（0.4.0 / 决策 D4 的「零聊天提示词改动」方案）。
 *
 * 为什么要独立一个 object（计划书 §4.3 / §0 D4）：
 * - 照片提示词与聊天回合提示词**用途不同、版本节奏不同**；混进 `PromptTemplates` 会牵动
 *   47 件聊天金样与 strict 计数（27/7/13），属于「动已完成部分」；
 * - 因此本文件自带 [VERSION]，且**不纳入 `GoldenPromptTest` 清单**（不进三棵树、不改 manifest）；
 * - `SCENE_EXTRACT` 只用于一次**独立辅助调用**（把最近 6 轮摘要发给聊天模型，要它回场景+光照），
 *   不改聊天回合模板、不参与聊天上下文、不落 `reply_turns`。
 *
 * 主路径（计划书 §4.2b 实测结论）：`wan2.5-i2i-preview` + **双参考图**
 *   - 图像1 = 角色头像（锁身份，必须是该角色本人）；
 *   - 图像2 = 内置风格图（锁「绝区零 3D cel-shading + 自拍构图」）。
 *
 * [I2I_BASE] 是 **lead 用真实 Key 实测调通并验证身份保真度的最终模板**（2026-11-29）：
 * 希希芙（金发红瞳蝴蝶结）与 11 号（银发金瞳黄外套）身份全部还原，自拍构图/环境/手指无畸形。
 * 证据：`/tmp/photostyle/final-*.png`（拉面店吧台暖黄吊灯 / 老城庭院金色夕照 / 商业街白天日光）。
 * **不要自行改写这段措辞**——稳定性来自固定模板 + 只替换 3 个槽位。
 */
object PhotoPromptTemplates {

    /** 本模板版本号（独立于聊天模板；每次改文案 +1，便于报告/审计定位）。 */
    const val VERSION: Int = 3

    /** 角色名槽位（渲染时替换）。 */
    const val CHARACTER_SLOT: String = "{character_name}"

    /** 场景槽位（由 `SCENE_EXTRACT` 或本地兜底产出，≤40 字）。 */
    const val SCENE_SLOT: String = "{scene}"

    /** 光照槽位（由 `SCENE_EXTRACT` 或本地兜底产出，≤16 字）。 */
    const val LIGHTING_SLOT: String = "{lighting}"

    /** 0.4.0：神态/动作槽位 —— 由**角色人设**推出的「她此刻会怎么站、怎么看镜头、什么表情」。 */
    const val DEMEANOR_SLOT: String = "{demeanor}"

    /** 人设摘要注入上限（避免把人设全文塞进提示词）。 */
    const val PERSONA_MAX_CHARS: Int = 260

    /** 神态槽位上限。 */
    const val DEMEANOR_MAX_CHARS: Int = 40

    /** 场景抽取的输入条数上限（计划书 §3.3「最近 6 轮对话原文」）。 */
    const val SCENE_TURNS: Int = 6

    /** 场景 + 光照合计字数上限（计划书 §3.2：≤60 字，第三人称）。 */
    const val SCENE_MAX_CHARS: Int = 60

    /** 场景抽取辅助调用的超时（计划书 §4.3：8s；超时即走本地启发式兜底）。 */
    const val SCENE_EXTRACT_TIMEOUT_MS: Long = 8_000L

    /**
     * 图生图主提示词（**实测验证版，逐字使用，勿改写**）。
     *
     * 0.4.0 VERSION 3：新增 **神态/动作槽位**（由角色人设驱动），让照片体现角色本人的性格，
     * 而不是通用的「表情自然放松」摆拍。
     *
     * 结构固定为：两张参考图的语义分工 → 生成请求 → 场景 → 人设神态 → 画面要求 → 光照 → 禁止项。
     * 负面词已内嵌在「禁止：…」一行，网关的 `negativeHint` 可传空串避免重复。
     */
    val I2I_BASE: String = """
画面分两部分参考：
图1 是这位角色的官方设定立绘 —— 只取她的长相、发色发型、瞳色、服装与配饰，不要照搬图1的站姿与纯黑背景。
图2 是《绝区零》游戏内的一张「手机自拍」截图 —— 只取它的 3D 卡通渲染画风、自拍构图方式、镜头透视与环境表现。

请生成：$CHARACTER_SLOT 用手机自拍的一张照片。
场景：$SCENE_SLOT
画面要求：
- 竖幅 3:4，上半身入镜，人物位于画面右侧偏中，头部在上三分之一；
- 她的一只手臂从画面下方伸向镜头（自拍视角），另一只手可以做手势或拿东西；
- 背景是完整可见的游戏场景（建筑、招牌、道具、地面），景深轻微、环境清晰；
- 姿态与表情要**体现这个角色的性格**：$DEMEANOR_SLOT（这是她本人的习惯神态，不是通用摆拍；不要夸张变形，也不要变成另一个人）；
- 画风严格对齐图2：3D 卡通渲染（cel-shading）、干净的色块与柔和的明暗过渡、头发高光成带状、眼睛分层次高光；
- 光照$LIGHTING_SLOT。

禁止：写实真人照、真人皮肤质感、纯色或空白背景、影棚白底、证件照构图、多人、文字水印、logo、畸形手指、过度暴露。
    """.trimIndent()

    /**
     * 单独可复用的负面提示词（与 [I2I_BASE] 末尾「禁止：…」同义）。
     *
     * 默认**不**再传给网关（`negativeHint` 传空串），避免同一段负面词被拼两遍；
     * 保留常量是给「用其他供应商模板/需要独立 negative_prompt 通道」的场景兜底。
     */
    const val NEGATIVE: String =
        "写实真人照, 真人皮肤质感, 纯色背景, 空白背景, 影棚白底, 证件照构图, " +
            "多人, 文字水印, logo, 畸形手指, 过度暴露"

    /**
     * 场景抽取模板（独立辅助调用）。
     *
     * 只让模型输出 **`scene` + `lighting` 两个短句**（其余措辞固定在 [I2I_BASE] 里），
     * 稳定性靠固定模板，不靠每次重写整段 prompt。
     *
     * 隐私纪律 §3.3：禁止出现用户昵称/真名/电话/地址；指代用户一律用「对话者」。
     */
    val SCENE_EXTRACT: String = """
你是照片场景抽取助手。你会看到**某个角色的性格人设摘要**与**最近几轮聊天记录**，请据此推断：角色此刻所在的地点与正在做的事、光线、以及**她此刻的表情与姿态**。

只需要输出三行，不要任何解释、引号或多余内容：
第 1 行：场景（地点 + 正在做的事，中文，≤40 字，第三人称，角色名直接用，用户一律写「对话者」）
第 2 行：光照（≤16 字，例如「暖黄吊灯」「白天日光」「霓虹夜景」）
第 3 行：神态动作（≤30 字，写**她按自己的性格**会怎么站着/看镜头/笑或绷着脸/手里小动作，例如「懒散地托腮，眼神带点漫不经心」）

硬性要求：
1. **神态动作必须来自人设**：人设说她冷淡就写成疏离、说她元气就写成雀跃、说她毒舌就写成似笑非笑，不要写成通用可爱摆拍；
2. 优先使用聊天里刚出现的细节（食物、物件、天气、时间），让照片看起来「就是这会儿拍的」；
3. **禁止**出现用户昵称、真实姓名、电话、住址、身份证号；
4. 聊天内容与场景无关时，按角色身份给一个日常可信的场景，不要编造危险／亲密／暴露场景。

输出示例：
拉面店吧台前，正挑起一筷子拉面
暖黄吊灯
嘴里还塞着面，抬眼瞥镜头，唇角带点得意的笑
    """.trimIndent()

    /** 内置风格参考图（与 `ios/KnockKnock/Resources/PhotoStyleRefs/` 文件名一一对应）。 */
    object StyleRefs {
        /** 庭院版：适合古风 / 街巷 / 傍晚场景（金色夕照）。 */
        const val COURTYARD: String = "style_selfie_courtyard"

        /** 街道版：适合现代街区 / 日间场景；**匹配不到时的默认值**。 */
        const val STREET: String = "style_selfie_street"

        val all: List<String> = listOf(COURTYARD, STREET)
    }

    /**
     * 渲染图生图主提示词（只替换 3 个槽位，其余逐字保留）。
     *
     * @param characterName 角色名（如「希希芙」）
     * @param scene         场景短句（已过 [sanitizeScene]；空则用日常兜底）
     * @param lighting      光照短句（空则用「室内冷白光」）
     */
    fun i2iPrompt(
        characterName: String,
        scene: String,
        lighting: String,
        demeanor: String = "",
    ): String {
        val name = characterName.trim().ifBlank { "角色" }
        val situation = scene.trim().take(40).ifBlank { "在明亮的室内举着手机自拍" }
        val light = lighting.trim().take(16).ifBlank { DEFAULT_LIGHTING }
        // 神态槽位为空时给一句中性兜底，避免提示词出现空槽位导致模型自由发挥
        val mood = demeanor.trim().take(DEMEANOR_MAX_CHARS)
            .ifBlank { "按她平时的性格自然地看镜头，带一点生活感" }
        return I2I_BASE
            .replace(CHARACTER_SLOT, name)
            .replace(SCENE_SLOT, situation)
            .replace(LIGHTING_SLOT, light)
            .replace(DEMEANOR_SLOT, mood)
            .trim()
            .also { rendered ->
                // 防御：槽位必须全部替换（留着占位符等于把模板语法发给服务商）
                check(
                    !rendered.contains(CHARACTER_SLOT) && !rendered.contains(SCENE_SLOT) &&
                        !rendered.contains(LIGHTING_SLOT) && !rendered.contains(DEMEANOR_SLOT),
                ) {
                    "照片提示词残留未替换槽位"
                }
            }
    }

    /**
     * 渲染场景抽取的 user 消息（system = [SCENE_EXTRACT]）。
     *
     * @param operatorName 当前角色名
     * @param turns 最近 6 条对话（时间正序）；空表示没有上下文，模型只按角色身份给日常场景
     */
    fun sceneExtractUser(
        operatorName: String,
        persona: String = "",
        turns: List<PhotoDialogueTurn> = emptyList(),
    ): String {
        val name = operatorName.trim().ifBlank { "角色" }
        val personaDigest = personaDigest(persona)
        if (turns.isEmpty()) {
            return buildString {
                appendLine("角色：$name")
                if (personaDigest.isNotBlank()) {
                    appendLine("性格人设摘要：")
                    appendLine(personaDigest)
                }
                appendLine("最近对话：（暂无）")
                append("请给出场景、光照与神态动作三行。")
            }
        }
        val transcript = turns.joinToString("\n") { turn ->
            val speaker = if (turn.fromOperator) name else "对话者"
            "$speaker：${turn.text.trim().take(200)}"
        }
        return buildString {
            appendLine("角色：$name")
            if (personaDigest.isNotBlank()) {
                appendLine("性格人设摘要（神态动作必须体现这些特征）：")
                appendLine(personaDigest)
            }
            appendLine("最近对话：")
            appendLine(transcript)
            append("请给出场景、光照与神态动作三行（场景 ≤40 字，光照 ≤16 字，神态 ≤30 字）。")
        }
    }

    /**
     * 人设摘要：从角色 privatePrompt 里挑出**最能决定神态/语气**的部分（≤[PERSONA_MAX_CHARS]）。
     *
     * 人设原文通常含大段剧情与关系描述，全量塞进提示词既贵又容易跑偏；这里优先取
     * 「口头禅/关键词」「雷区」「说话风格」「性格」相关片段，再补开头一两句总述。
     */
    fun personaDigest(persona: String): String {
        val raw = persona.trim().replace(Regex("\\s+"), " ")
        if (raw.isBlank()) return ""
        val markers = listOf("口头禅", "关键词", "雷区", "说话风格", "性格", "语气", "称呼")
        val picked = mutableListOf<String>()
        raw.split('。', '；', '\n').forEach { segment ->
            val s = segment.trim()
            if (s.isEmpty()) return@forEach
            if (markers.any { s.contains(it) } && picked.size < 4) picked += s
        }
        // 没有命中关键词片段时，退回开头总述
        val head = raw.take(120)
        val digest = if (picked.isNotEmpty()) picked.joinToString("；") else head
        return digest.take(PERSONA_MAX_CHARS).trim()
    }

    /**
     * 人设 → 神态动作的**本地兜底**（模型抽取失败时用，保证照片仍体现性格）。
     *
     * 用关键词表把常见性格词映射成镜头可执行的姿态/表情描述；命中多个按权重取最靠前的 2 条。
     */
    fun heuristicDemeanor(persona: String): String {
        if (persona.isBlank()) return ""
        val rules: List<Pair<List<String>, String>> = listOf(
            listOf("冷淡", "冷肃", "疏离", "寡言", "话很少", "不多话") to "神情克制、视线略偏，站姿挺直不靠近镜头",
            listOf("毒舌", "讽刺", "敬语", "客服") to "似笑非笑地歪头看镜头，指尖轻抵下唇",
            listOf("元气", "开朗", "活泼", "雀跃", "爱笑") to "笑得很开、身体略前倾，做个小手势",
            listOf("傲娇", "任性", "嘴硬") to "下巴微抬、眼神偏向一边，唇角憋着笑",
            listOf("认真", "严谨", "专員", "秩序") to "腰背笔直、表情专注，一手自然垂放",
            listOf("懒散", "困", "睡", "松懈") to "肩膀松下来、半眯着眼，像刚睡醒",
            listOf("羞", "腼腆", "内敛") to "视线略微躲闪、手不自觉摸了下发梢",
            listOf("凶", "暴", "危险", "杀意") to "眼神锐利直视镜头，姿态压得很低",
            listOf("食物", "吃", "饿", "蛋包饭", "拉面") to "嘴里还塞着东西，抬眼瞥镜头",
        )
        val hits = rules.filter { (keys, _) -> keys.any { persona.contains(it) } }.map { it.second }
        return hits.take(2).joinToString("；")
    }

    /**
     * 场景隐私清洗 + 长度收敛（隐私纪律 §3.3，**不依赖模型自觉**）。
     *
     * 依次处理：去换行/引号/「场景：」前缀 → 屏蔽敏感词（昵称/真名）→ 长数字串 → 住址句式 →
     * 第二人称「你/妳/您」→ 压缩空白、去尾部标点、截断。
     *
     * 纯函数，可在 commonTest 直接断言「输出不含用户昵称/电话/地址」。
     */
    fun sanitizeScene(raw: String, blockedTerms: List<String> = emptyList(), maxChars: Int = SCENE_MAX_CHARS): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        text = text.replace(Regex("[\\r\\n]+"), " ")
            .replace(Regex("^[\\s\"'“”「」【】]+"), "")
            .replace(Regex("[\\s\"'“”「」【】]+$"), "")
        text = text.removePrefix("场景：").removePrefix("场景:").removePrefix("情境：").removePrefix("情境:")

        for (term in blockedTerms) {
            val word = term.trim()
            if (word.length < 2) continue
            text = text.replace(word, USER_PLACEHOLDER, ignoreCase = true)
        }

        text = text.replace(ADDRESS_CLAUSE, "在室内")
        text = text.replace(LONG_DIGITS, "…")
        text = text.replace(SECOND_PERSON, USER_PLACEHOLDER)
        text = text.replace(Regex("\\s{2,}"), " ")
        text = text.trim().trimEnd('。', '，', ',', '.', '；', ';', '、')
        return text.take(maxChars)
    }

    /**
     * 按场景内容挑一张内置风格参考图（lead 口径：可先关键字粗匹配，匹配不到默认街道图）。
     *
     * 庭院版（古风/街巷/傍晚/夕照/木质/庭院）→ `style_selfie_courtyard`；
     * 其余（现代街区/日间/霓虹/夜）→ `style_selfie_street`。
     */
    fun styleRefNameFor(scene: String): String {
        val probe = (scene + " " + "").lowercase()
        return if (COURTYARD_MARKERS.any { probe.contains(it) }) StyleRefs.COURTYARD else StyleRefs.STREET
    }

    /** 场景里是否还残留明显的隐私/技术痕迹（兜底校验：命中则不采用模型输出）。 */
    fun looksUnsafe(scene: String, blockedTerms: List<String> = emptyList()): Boolean {
        if (scene.isBlank()) return true
        if (scene.length > SCENE_MAX_CHARS) return true
        if (scene.contains("抱歉") || scene.contains("无法") || scene.contains("作为AI")) return true
        if (LONG_DIGITS.containsMatchIn(scene)) return true
        if (blockedTerms.any { it.trim().length >= 2 && scene.contains(it.trim(), ignoreCase = true) }) return true
        return false
    }

    /** 用户指代占位（计划书 §3.3：场景里需要指代用户时用「画面外的对话者」）。 */
    const val USER_PLACEHOLDER: String = "画面外的对话者"

    /** 光照兜底（`SCENE_EXTRACT` 不可用且本地无语境关键词时）。 */
    const val DEFAULT_LIGHTING: String = "室内冷白光"

    private val SECOND_PERSON = Regex("你|妳|您|\\byou\\b|\\byour\\b", RegexOption.IGNORE_CASE)
    private val LONG_DIGITS = Regex("\\b\\d{7,}\\b")

    /** 「住在 XX 小区 / XX 路 XX 号 / XX 街」→ 去掉住址细节。 */
    private val ADDRESS_CLAUSE = Regex(
        "(?:住在|家在|地址是?|位于)[^，。；,.\\s]{0,12}?(?:小区|大厦|公寓|路|街|巷|弄|号|楼|栋)",
    )

    /** 命中即用庭院版风格图（其余默认街道版）。 */
    private val COURTYARD_MARKERS: List<String> = listOf(
        "庭院", "院子", "街巷", "古风", "木质", "和风", "老城", "庙", "亭", "塔",
        "傍晚", "黄昏", "夕阳", "夕照", "日落", "golden hour",
    )
}

/**
 * 场景抽取的输入单元：一条对话消息（时间正序）。
 *
 * @param fromOperator true = 角色自己说的话（渲染成角色名），false = 用户/对话者
 */
class PhotoDialogueTurn(
    val fromOperator: Boolean,
    val text: String,
)