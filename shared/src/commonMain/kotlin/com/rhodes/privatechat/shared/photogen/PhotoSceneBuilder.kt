package com.rhodes.privatechat.shared.photogen

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 场景来源（日志 / 自检 / 事件里标注，便于区分「模型抽取」与「本地兜底」）。
 */
object PhotoSceneSources {
    /** 聊天 provider 抽取成功（`SCENE_EXTRACT` 独立辅助调用）。 */
    const val MODEL: String = "model"

    /** 模型调用失败 / 超时 / 输出不合规 → 本地启发式兜底。 */
    const val HEURISTIC: String = "heuristic"

    /** 连兜底素材都没有（极少见）→ 通用日常场景。 */
    const val DEFAULT: String = "default"
}

/**
 * 场景构建结果：`scene`（地点+动作）+ `lighting`（光照）两个短句。
 *
 * 与 lead 实测模板一致：模型只负责这两个短句，其余措辞固定在
 * [PhotoPromptTemplates.I2I_BASE] 里，稳定性靠固定模板。
 *
 * @property text     场景短句（已过隐私清洗，≤40 字，第三人称）
 * @property lighting 光照短句（已过隐私清洗，≤16 字）
 * @property source   [PhotoSceneSources]
 * @property detail   诊断说明（模型耗时/失败原因/命中关键词），只进日志不进提示词
 */
class PhotoScene(
    val text: String,
    val lighting: String,
    val source: String,
    val detail: String,
    /** 0.4.0：由角色人设推出的神态动作（≤30 字；空则由提示词中性兜底）。 */
    val demeanor: String = "",
) {
    val fromModel: Boolean get() = source == PhotoSceneSources.MODEL

    /** 场景 + 光照合并（≤60 字口径；日志/事件里展示）。 */
    val combined: String get() = if (lighting.isBlank()) text else "$text，$lighting"

    override fun toString(): String = "PhotoScene(source=$source, text=$text, lighting=$lighting, detail=$detail)"
}

/** 最近对话取样（生产 = 私聊消息表；单测 = 固定列表）。 */
fun interface PhotoContextProvider {
    suspend fun recentTurns(sessionId: String, limit: Int): List<PhotoDialogueTurn>
}

/**
 * 场景抽取的模型调用（生产 = 聊天 provider 的一次独立请求；单测 = 固定返回值）。
 *
 * 与聊天回合完全解耦：不改聊天提示词、不写 `reply_turns`、不进聊天上下文（计划书 §0 D4 / §4.5）。
 */
fun interface PhotoSceneExtractor {
    suspend fun extract(systemPrompt: String, userPrompt: String): String?
}

/**
 * 场景构建器（0.4.0 P2-2）。
 *
 * 流程（计划书 §4.3 / §4.4）：
 * 1. 取最近 [PhotoPromptTemplates.SCENE_TURNS] 条对话（约 800 字）；
 * 2. 调一次 [PhotoSceneExtractor]（system = `SCENE_EXTRACT`），**总超时 [timeoutMillis]**；
 * 3. 解析「场景 / 光照」两行 → 隐私清洗 + 合规校验；
 * 4. 模型失败/超时/输出不合规 → [heuristicScene] 本地兜底（角色名 + 用户消息里的地点/动作关键词 + 默认光线）。
 *
 * 永不抛业务异常：调用方（[PhotoGenService]）拿到的一定是可用场景。
 */
class PhotoSceneBuilder(
    private val context: PhotoContextProvider,
    private val extractor: PhotoSceneExtractor? = null,
    /** 隐私黑名单（用户昵称 / 真名等），每次调用重新读设置。 */
    private val blockedTerms: () -> List<String> = { emptyList() },
    private val timeoutMillis: Long = PhotoPromptTemplates.SCENE_EXTRACT_TIMEOUT_MS,
) {

    suspend fun build(
        sessionId: String,
        operatorName: String,
        seedText: String = "",
        persona: String = "",
    ): PhotoScene {
        val turns = runCatching { context.recentTurns(sessionId, PhotoPromptTemplates.SCENE_TURNS) }
            .getOrDefault(emptyList())
        val blocked = runCatching { blockedTerms() }.getOrDefault(emptyList())
        val userTexts = turns.filter { !it.fromOperator }.map { it.text } +
            listOfNotNull(seedText.takeIf { it.isNotBlank() })
        val fallback = heuristicScene(operatorName, userTexts)
        // 人设 → 神态兜底（模型抽取失败时也保证照片体现性格）
        val personaDemeanor = PhotoPromptTemplates.heuristicDemeanor(persona)

        val raw = extractFromModel(operatorName, persona, turns)
        if (raw != null) {
            val parsed = parseExtractedScene(raw)
            if (parsed != null) {
                val scene = PhotoPromptTemplates.sanitizeScene(parsed.first, blocked, 40)
                val lighting = PhotoPromptTemplates.sanitizeScene(parsed.second, blocked, 16)
                    .ifBlank { PhotoPromptTemplates.DEFAULT_LIGHTING }
                val demeanor = PhotoPromptTemplates.sanitizeScene(parsed.third, blocked, 30)
                    .ifBlank { personaDemeanor }
                if (!PhotoPromptTemplates.looksUnsafe(scene + lighting, blocked) && scene.isNotBlank()) {
                    return PhotoScene(
                        scene, lighting, PhotoSceneSources.MODEL,
                        "模型抽取成功（${turns.size} 条上下文 / 神态=${if (parsed.third.isBlank()) "人设兜底" else "模型"}）",
                        demeanor,
                    )
                }
            }
            return PhotoScene(
                fallback.first,
                fallback.second,
                fallback.third,
                "模型输出不合规（原始=${raw.take(80)}）→ 本地兜底",
                personaDemeanor,
            )
        }
        return PhotoScene(
            fallback.first,
            fallback.second,
            fallback.third,
            if (extractor == null) "未注入场景抽取器 → 本地兜底" else "模型抽取失败/超时（${timeoutMillis}ms）→ 本地兜底",
            personaDemeanor,
        )
    }

    /** 模型抽取（失败/超时/异常一律 null，绝不阻塞主链路）。 */
    private suspend fun extractFromModel(
        operatorName: String,
        persona: String,
        turns: List<PhotoDialogueTurn>,
    ): String? {
        val extract = extractor ?: return null
        val userPrompt = PhotoPromptTemplates.sceneExtractUser(operatorName, persona, turns)
        return try {
            withTimeoutOrNull(timeoutMillis) {
                extract.extract(PhotoPromptTemplates.SCENE_EXTRACT, userPrompt)?.trim()?.ifBlank { null }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * 解析模型输出：第 1 行 = 场景，第 2 行 = 光照；只有一行时场景取该行、光照走默认。
 *
 * 容错点（模型常犯）：带 `场景：`/`光照：` 前缀、行内用逗号分隔、多输出一行示例。
 * 解析失败（空行/命中「抱歉」等）返回 null，由调用方走兜底。
 */
internal fun parseExtractedScene(raw: String): Triple<String, String, String>? {
    val lines = raw.lines()
        .map { it.trim().removePrefix("-").trim() }
        .filter { it.isNotBlank() }
    if (lines.isEmpty()) return null
    val sceneLine = lines.first()
        .removePrefix("场景：").removePrefix("场景:").removePrefix("第1行：").trim()
    if (sceneLine.isBlank()) return null
    val lightingLine = lines.drop(1).firstOrNull()
        ?.let { it.removePrefix("光照：").removePrefix("光照:").removePrefix("第2行：").trim() }
        .orEmpty()
    val demeanorLine = lines.drop(2).firstOrNull()
        ?.let { it.removePrefix("神态动作：").removePrefix("神态：").removePrefix("第3行：").trim() }
        .orEmpty()
    return Triple(sceneLine, lightingLine, demeanorLine)
}

// ---------------------------------------------------------------------------
// 本地启发式兜底（纯函数，可单测）
// ---------------------------------------------------------------------------

/**
 * 本地兜底场景：`角色名 · 在<地点> · <动作>` + 光照（合计 ≤60 字）。
 *
 * 没有地点/动作关键词时给通用日常场景，保证「照片看起来就是这会儿拍的」这一最低要求不落空
 * （计划书 §3.2 兜底规则）。
 *
 * @return Triple(场景短句, 光照短句, 来源：HEURISTIC 或 DEFAULT)
 */
fun heuristicScene(operatorName: String, userTexts: List<String>): Triple<String, String, String> {
    val name = operatorName.trim().ifBlank { "角色" }
    val corpus = userTexts.joinToString(" ").take(600)
    val location = LOCATION_KEYWORDS.firstOrNull { corpus.contains(it.first) }?.second
    val action = ACTION_KEYWORDS.firstOrNull { corpus.contains(it.first) }?.second
    val light = LIGHT_KEYWORDS.firstOrNull { corpus.contains(it.first) }?.second ?: PhotoPromptTemplates.DEFAULT_LIGHTING

    if (location == null && action == null) {
        return Triple(
            "在明亮的房间里，刚放下手机又举起来自拍",
            PhotoPromptTemplates.DEFAULT_LIGHTING,
            PhotoSceneSources.DEFAULT,
        )
    }
    val scene = buildList {
        add(name)
        location?.let { add("在$it") }
        action?.let { add(it) }
    }.joinToString(" · ").take(40)
    return Triple(scene, light, PhotoSceneSources.HEURISTIC)
}

/** 地点关键词（按优先级；先命中先得，越具体的场景排越前）。 */
private val LOCATION_KEYWORDS: List<Pair<String, String>> = listOf(
    "拉面" to "拉面店吧台前", "面馆" to "面馆", "火锅" to "火锅店", "烧烤" to "烧烤摊",
    "咖啡" to "咖啡馆窗边", "奶茶" to "奶茶店", "便利店" to "便利店门口", "超市" to "超市货架前",
    "酒吧" to "酒吧吧台", "书店" to "书店", "影院" to "电影院", "商场" to "商场中庭",
    "地铁" to "地铁站台", "电车" to "电车站台", "车站" to "车站",
    "公园" to "公园长椅", "街头" to "新艾利都街头", "巷子" to "窄巷", "屋顶" to "天台", "天台" to "天台",
    "海边" to "海边防波堤", "沙滩" to "海边", "河边" to "河边步道",
    "医院" to "医院走廊", "保健室" to "保健室", "诊所" to "诊所",
    "训练" to "训练场", "演武" to "训练场", "健身房" to "健身房",
    "办公室" to "办公室", "治安局" to "治安局前台", "仓库" to "空洞仓库", "空洞" to "空洞边缘",
    "学校" to "学校走廊", "教室" to "教室", "图书馆" to "图书馆",
    "家" to "住处客厅", "房间" to "房间", "卧室" to "卧室", "床上" to "床边", "厨房" to "厨房",
    "浴室" to "浴室外", "阳台" to "阳台", "门口" to "门口",
)

/** 动作关键词。 */
private val ACTION_KEYWORDS: List<Pair<String, String>> = listOf(
    "拉面" to "正挑起一筷子拉面", "吃" to "正吃着东西", "喝" to "端着饮料",
    "加班" to "刚忙完手上的活", "工作" to "在处理工作", "训练" to "刚结束训练",
    "看书" to "低头翻着书", "听歌" to "戴着耳机", "打游戏" to "刚放下手柄",
    "散步" to "慢慢走着", "回家" to "正往住处走", "出门" to "刚走出门",
    "洗澡" to "头发还半湿", "睡" to "刚睡醒", "发呆" to "有点出神",
    "下雨" to "躲在屋檐下", "拍照" to "举着手机", "等" to "在等人",
)

/** 光线关键词。 */
private val LIGHT_KEYWORDS: List<Pair<String, String>> = listOf(
    "深夜" to "头顶冷白灯牌", "夜" to "街灯霓虹", "傍晚" to "金色夕照", "黄昏" to "金色夕照",
    "清晨" to "清晨柔光", "早" to "清晨柔光", "中午" to "正午顶光", "午后" to "午后日光",
    "太阳" to "白天日光", "晴" to "白天日光", "阴" to "阴天漫射光",
    "雨" to "雨天冷灰光", "霓虹" to "霓虹反光", "吊灯" to "暖黄吊灯",
)