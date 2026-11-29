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
    const val VERSION: Int = 2

    /** 角色名槽位（渲染时替换）。 */
    const val CHARACTER_SLOT: String = "{character_name}"

    /** 场景槽位（由 `SCENE_EXTRACT` 或本地兜底产出，≤40 字）。 */
    const val SCENE_SLOT: String = "{scene}"

    /** 光照槽位（由 `SCENE_EXTRACT` 或本地兜底产出，≤16 字）。 */
    const val LIGHTING_SLOT: String = "{lighting}"

    /** 场景抽取的输入条数上限（计划书 §3.3「最近 6 轮对话原文」）。 */
    const val SCENE_TURNS: Int = 6

    /** 场景 + 光照合计字数上限（计划书 §3.2：≤60 字，第三人称）。 */
    const val SCENE_MAX_CHARS: Int = 60

    /** 场景抽取辅助调用的超时（计划书 §4.3：8s；超时即走本地启发式兜底）。 */
    const val SCENE_EXTRACT_TIMEOUT_MS: Long = 8_000L

    /**
     * 图生图主提示词（**实测验证版，逐字使用，勿改写**）。
     *
     * 结构固定为：两张参考图的语义分工 → 生成请求 → 场景/画面要求 → 光照 → 禁止项。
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
- 表情自然放松、带生活感，不要证件照式的端正站姿；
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
你是照片场景抽取助手。你会看到某个角色与用户的最近几轮聊天记录，请据此推断**角色此刻所在的地点、正在做的事、光线**。

只需要输出两行，不要任何解释、引号或多余内容：
第 1 行：场景（地点 + 正在做的事，中文，≤40 字，第三人称，角色名直接用，用户一律写「对话者」）
第 2 行：光照（≤16 字，例如「暖黄吊灯」「白天日光」「霓虹夜景」）

硬性要求：
1. 优先使用聊天里刚出现的细节（食物、物件、天气、时间），让照片看起来「就是这会儿拍的」；
2. **禁止**出现用户昵称、真实姓名、电话、住址、身份证号；
3. 聊天内容与场景无关时，按角色身份给一个日常可信的场景，不要编造危险／亲密／暴露场景。

输出示例：
拉面店吧台前，正挑起一筷子拉面
暖黄吊灯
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
    fun i2iPrompt(characterName: String, scene: String, lighting: String): String {
        val name = characterName.trim().ifBlank { "角色" }
        val situation = scene.trim().take(40).ifBlank { "在明亮的室内举着手机自拍" }
        val light = lighting.trim().take(16).ifBlank { DEFAULT_LIGHTING }
        return I2I_BASE
            .replace(CHARACTER_SLOT, name)
            .replace(SCENE_SLOT, situation)
            .replace(LIGHTING_SLOT, light)
            .trim()
            .also { rendered ->
                // 防御：槽位必须全部替换（留着占位符等于把模板语法发给服务商）
                check(!rendered.contains(CHARACTER_SLOT) && !rendered.contains(SCENE_SLOT) && !rendered.contains(LIGHTING_SLOT)) {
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
    fun sceneExtractUser(operatorName: String, turns: List<PhotoDialogueTurn>): String {
        val name = operatorName.trim().ifBlank { "角色" }
        if (turns.isEmpty()) return "角色：$name\n最近对话：（暂无）\n请给出场景与光照两行。"
        val transcript = turns.joinToString("\n") { turn ->
            val speaker = if (turn.fromOperator) name else "对话者"
            "$speaker：${turn.text.trim().take(200)}"
        }
        return buildString {
            appendLine("角色：$name")
            appendLine("最近对话：")
            appendLine(transcript)
            append("请给出场景与光照两行（场景 ≤40 字，光照 ≤16 字）。")
        }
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