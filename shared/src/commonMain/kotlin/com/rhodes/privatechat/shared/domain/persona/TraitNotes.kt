package com.rhodes.privatechat.shared.domain.persona

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * 0.7.0 人格系统 v1 · 性格观察 / 关系事件（T31）。
 *
 * **只采不注入**：搭车 MemoryV2 的 L1 提取（同一次模型调用、同一个 JSON 数组），
 * 模型在数组里额外塞 `type="trait"` / `type="relation"` 的观察项，由本文件摘出来单独落 `operator_traits`；
 * 0.7.0 不把它们喂回提示词，先积累，0.7.1 再做注入。
 *
 * 字段（比 memory 项简单，不要求 SCHEMA 那套）：
 *   {"type":"trait","situation":"什么情况下","behavior":"她会怎么做","evidence":"依据"}
 *   {"type":"relation","situation":"发生了什么","behavior":"关系因此怎么变了","evidence":"依据"}
 */
data class TraitNote(
    val kind: String,          // trait | relation
    val situation: String,
    val behavior: String,
    val evidence: String = "",
    val seenCount: Int = 1,    // 同一观察出现过几次（注入排序用）
    val lastSeenAt: Long = 0,  // 最近一次观察到的时间
)

object TraitNoteParser {
    /** 会被 [TraitNoteParser] 摘走的 type 值；MemoryParseRules 统计「有效项/丢弃项」时要先排除它们。 */
    val KINDS: Set<String> = setOf("trait", "relation")

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    internal fun limit(s: String, max: Int): String =
        s.trim().replace(Regex("\\s+"), " ").take(max)

    /**
     * 从 L1 原始返回（一个 JSON 数组）里摘出观察项。任何异常都吞掉返回空表——
     * 观察项是附加收益，绝不能因为它让记忆提取失败。
     */
    fun parse(raw: String, operatorId: String): List<TraitNote> {
        return runCatching {
            val start = raw.indexOf('[')
            val end = raw.lastIndexOf(']')
            if (start < 0 || end <= start) return emptyList()
            val arr: JsonArray = json.parseToJsonElement(raw.substring(start, end + 1)).jsonArray
            arr.mapNotNull { el -> toNote(el as? JsonObject ?: return@mapNotNull null, operatorId) }
                .distinctBy { "${it.kind}|${it.situation}|${it.behavior}" }
                .take(6)
        }.getOrDefault(emptyList())
    }

    /** 只接受字符串字段：模型写数字/布尔/对象时当空处理，别把 "42" 当成行为描述。 */
    private fun str(obj: JsonObject, key: String): String {
        val el = obj[key] as? JsonPrimitive ?: return ""
        if (!el.isString) return ""
        return el.contentOrNull.orEmpty().trim()
    }

    /** 解析单个观察项；type 不在 KINDS、或缺 situation/behavior 的 → null。 */
    fun toNote(obj: JsonObject, operatorId: String): TraitNote? {
        val kind = str(obj, "type").lowercase()
        if (kind !in KINDS) return null
        val situation = limit(str(obj, "situation"), 40)
        val behavior = limit(str(obj, "behavior"), 60)
        if (situation.isBlank() || behavior.isBlank()) return null
        val evidence = limit(str(obj, "evidence"), 40)
        return TraitNote(kind = kind, situation = situation, behavior = behavior, evidence = evidence)
    }
}
