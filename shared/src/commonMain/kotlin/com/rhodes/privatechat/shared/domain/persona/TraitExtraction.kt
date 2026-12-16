package com.rhodes.privatechat.shared.domain.persona

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 0.7.1 人格系统 · 性格观察（P3）。
 *
 * 从一段私聊窗口里让模型找 0~4 条「情境 → 行为倾向」观察；解析保持宽容，
 * 任何解析失败都返回空列表，绝不抛异常影响记忆主流程。
 */
object TraitPrompt {
    fun build(recentText: String): String = """
你是观察员，从下面这段对话里找出 0~4 条『这个角色面对用户时的情境→行为倾向』观察。
只输出 JSON，格式只能为：
{"traits":[{"situation":"不超过12字的触发情境","behavior":"不超过24字的她会怎么做"}]}
没有就返回空数组 {"traits":[]}。
只写对话里有依据的，不写泛泛的性格形容词，不要复述原句。

对话：
${recentText.trim()}
""".trim()
}

object TraitParser {
    private const val MAX_SITUATION = 24
    private const val MAX_BEHAVIOR = 40
    private const val MAX_TRAITS = 5

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(raw: String): List<TraitNote> {
        return runCatching { parseInternal(raw) }.getOrDefault(emptyList())
    }

    private fun parseInternal(raw: String): List<TraitNote> {
        if (raw.isBlank()) return emptyList()
        val cleaned = raw
            .replace(Regex("```[a-zA-Z]*"), "")
            .replace("```", "")
            .trim()
        if (cleaned.isEmpty()) return emptyList()

        val candidates = buildList {
            val objStart = cleaned.indexOf('{')
            val objEnd = cleaned.lastIndexOf('}')
            if (objStart >= 0 && objEnd > objStart) {
                add(cleaned.substring(objStart, objEnd + 1))
            }
            val arrStart = cleaned.indexOf('[')
            val arrEnd = cleaned.lastIndexOf(']')
            if (arrStart >= 0 && arrEnd > arrStart) {
                add(cleaned.substring(arrStart, arrEnd + 1))
            }
        }

        for (candidate in candidates) {
            val parsed = runCatching { json.parseToJsonElement(candidate) }.getOrNull() ?: continue
            val array: JsonArray = when (parsed) {
                is JsonObject -> parsed["traits"] as? JsonArray ?: continue
                is JsonArray -> parsed
                else -> continue
            }
            val notes = array.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val situation = obj["situation"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val behavior = obj["behavior"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                if (situation.isEmpty() || behavior.isEmpty()) return@mapNotNull null
                TraitNote(
                    kind = "trait",
                    situation = situation.take(MAX_SITUATION),
                    behavior = behavior.take(MAX_BEHAVIOR),
                )
            }
            return notes
                .distinctBy { it.situation to it.behavior }
                .take(MAX_TRAITS)
        }
        return emptyList()
    }
}
