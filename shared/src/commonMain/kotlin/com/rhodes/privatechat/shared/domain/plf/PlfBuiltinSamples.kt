package com.rhodes.privatechat.shared.domain.plf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 内置预置样本入口（2026-12-05 产品决策）。
 *
 * 样本来源只有两种：①设置页粘贴导入 ②内置预置样本。**没有**「把 AI 输出收为样本」的按钮。
 * 本文件负责从 `plf_builtin_samples.json` 读官方素材（台词 / 语音 / 剧情文本）：
 * - 资源路径：`shared/src/commonMain/resources/plf_builtin_samples.json`
 *   （iOS 真机/模拟器需由 App target 把该文件加入 Copy Bundle Resources，
 *    读不到时静默为空 —— PLF 降级为「只用用户粘贴的样本」，不报错、不阻塞启动）
 * - 入库 provenance = `builtin`、confirmed = true（官方素材，不属于「AI 未确认输出」）
 * - 解析失败/文件缺失一律返回空列表（宁可不学，也不能污染画像）
 *
 * JSON 结构（两种都接受：根数组，或根对象带 `bundles`），与爬取规格 v1 对齐：
 * ```json
 * {
 *   "version": 1,
 *   "bundles": [
 *     { "operatorId": "zzz001", "source": "voice", "scene": "daily",
 *       "texts": ["今天的委托收工了 回去睡一会儿", "..."] }
 *   ]
 * }
 * ```
 * source 取值：official_dialog | voice | story | event | social_post（仅作溯源标记）。
 * 兼容：v2 原始交付（`{"roles":[{"operatorId","source","lines":[...]}]}`）、
 * `{"zzz001":["台词", ...]}` 极简 map；没有 operatorId 的条目跳过（由 lead 先做名称映射）。
 * scene 取值：daily|social|combat|story|emotional|unknown；**缺省 = 逐行自动判定**
 * （[PlfScene.classify]）；显式 "" / "unknown" = 保守（检索时按 story 处理，不用于日常）。
 * 合并口径：同角色 + 同 scene（含「自动」这一档）合并成一个 bundle。
 */
object PlfBuiltinSamples {

    const val RESOURCE_NAME = "plf_builtin_samples.json"

    const val SOURCE_OFFICIAL_DIALOG = "official_dialog"
    const val SOURCE_VOICE = "voice"
    const val SOURCE_STORY = "story"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 从资源加载（loader 为空/读不到/解析失败 → 空列表）。 */
    fun load(loader: PlfResourceLoader?): List<PlfBuiltinBundle> {
        if (loader == null) return emptyList()
        val raw = try {
            loader.read(RESOURCE_NAME)
        } catch (_: Throwable) {
            null
        }
        return parse(raw)
    }

    /**
     * 解析 JSON。任何结构问题都只跳过坏条目；整份坏掉 → 空列表（不抛异常）。
     * 文本保持原样（只去掉行首行尾空白），不做标点规范化。
     */
    fun parse(raw: String?): List<PlfBuiltinBundle> {
        if (raw.isNullOrBlank()) return emptyList()
        val root = try {
            json.parseToJsonElement(raw)
        } catch (_: Throwable) {
            return emptyList()
        }
        val items: List<JsonObject> = when (root) {
            is JsonArray -> root.mapNotNull { it as? JsonObject }
            is JsonObject -> {
                val bundles = (root["bundles"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                val roles = (root["roles"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                when {
                    !bundles.isNullOrEmpty() -> bundles
                    !roles.isNullOrEmpty() -> roles
                    // 兜底：{"zzz001": ["台词1","台词2"], ...}（lead 手工整理的极简格式）
                    else -> root.entries.mapNotNull { (operatorId, value) ->
                        val lines = (value as? JsonArray)
                            ?.mapNotNull { (it as? JsonPrimitive)?.content }
                            ?: return@mapNotNull null
                        JsonObject(
                            mapOf(
                                "operatorId" to JsonPrimitive(operatorId),
                                "texts" to JsonArray(lines.map { JsonPrimitive(it) }),
                            ),
                        )
                    }
                }
            }
            else -> emptyList()
        }
        // key = operatorId|scene（scene=null 表示「自动判定」档；同档合并、不同档分开）
        val byKey = linkedMapOf<String, PlfBuiltinBundle>()
        items.forEach { item ->
            val operatorId = (item["operatorId"] as? JsonPrimitive)?.content?.trim().orEmpty()
            if (operatorId.isEmpty()) return@forEach
            val source = (item["source"] as? JsonPrimitive)?.content?.trim().orEmpty()
                .ifEmpty { SOURCE_OFFICIAL_DIALOG }
            // 缺字段 → null（自动判定）；显式给了（含空串 / unknown）→ 按给定值保守处理
            val sceneElement = item["scene"]
            val scene = if (sceneElement == null) null else PlfScene.normalize((sceneElement as? JsonPrimitive)?.content)
            // v1 用 texts；v2（爬取原始交付）用 lines —— 两种都接受
            val rawLines = (item["texts"] as? JsonArray) ?: (item["lines"] as? JsonArray)
            val texts = rawLines
                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            if (texts.isEmpty()) return@forEach
            val key = operatorId + "|" + (scene ?: "auto")
            val existing = byKey[key]
            byKey[key] = if (existing == null) {
                PlfBuiltinBundle(operatorId, source, texts, scene)
            } else {
                existing.copy(texts = (existing.texts + texts).distinct())
            }
        }
        return byKey.values.toList()
    }
}

/** 内置样本包：一个角色 + 一个场景档 + 一批官方文本。 */
data class PlfBuiltinBundle(
    val operatorId: String,
    val source: String,
    val texts: List<String>,
    /** null = 逐行自动判定；否则是规范化后的 scene。 */
    val scene: String? = null,
)

/**
 * 资源读取窄接口。生产实现：[PlfAppleResourceLoader]（appleMain，NSBundle）；
 * 单测/预览可直接塞字符串（或实现一个内存 loader）。
 */
fun interface PlfResourceLoader {
    fun read(name: String): String?
}