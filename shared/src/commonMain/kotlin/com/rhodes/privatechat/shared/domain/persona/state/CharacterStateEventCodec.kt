package com.rhodes.privatechat.shared.domain.persona.state

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * 状态事件 before_json / after_json 的 facet 级编解码（§6.4 A：局部值对象，非完整快照）。
 *
 * 支持的 facet 键（白名单）：
 * - emotion        : EmotionEntry 数组
 * - energy         : 0..1 数值
 * - social_battery : 0..1 数值
 * - tension        : 0..1 数值
 * - temp_emotion   : EmotionEntry 数组
 *
 * 纯函数；不读写数据库、不调模型。不合法 JSON/未知键/越界值 → 返回错误字符串（不抛异常）。
 */

/** facet 的强类型值。 */
sealed interface FacetValue {
    data class EmotionList(val entries: List<EmotionEntry>) : FacetValue
    data class Num(val value: Double) : FacetValue
}

object CharacterStateEventCodec {

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private val emotionListSerializer = ListSerializer(EmotionEntry.serializer())

    val KNOWN_FACETS: Set<String> = setOf(
        Facets.EMOTION, Facets.ENERGY, Facets.SOCIAL_BATTERY, Facets.TENSION, Facets.TEMP_EMOTION,
    )

    /** facet → 类型判定（emotion / temp_emotion 为条目数组；其余为数值）。 */
    fun isListFacet(facet: String): Boolean = facet == Facets.EMOTION || facet == Facets.TEMP_EMOTION

    /** 将一组 facet 值编码为 JSON object 字符串（只含 keys 指定的键；keys 为空 → "{}"）。 */
    fun encode(facets: Map<String, FacetValue>, keys: Set<String>): String {
        val obj = buildJsonObject {
            for (k in keys) {
                val v = facets[k] ?: continue
                when (v) {
                    is FacetValue.EmotionList -> put(k, buildJsonArray {
                        for (e in v.entries) add(json.encodeToJsonElement(EmotionEntry.serializer(), e))
                    })
                    is FacetValue.Num -> put(k, v.value)
                }
            }
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    /** 解码事件 json → facet map。错误返回 [DecodeResult.Failure]（含原因，不抛异常）。 */
    sealed interface DecodeResult {
        data class Ok(val facets: Map<String, FacetValue>) : DecodeResult
        data class Failure(val code: ReplayErrorCode, val detail: String) : DecodeResult
    }

    fun decode(jsonText: String): DecodeResult {
        val obj: JsonObject = try {
            json.parseToJsonElement(jsonText).jsonObject
        } catch (t: Throwable) {
            return DecodeResult.Failure(ReplayErrorCode.JSON_INVALID, "not a JSON object: ${t.message}")
        }
        val out = LinkedHashMap<String, FacetValue>()
        for ((k, el) in obj) {
            when {
                !KNOWN_FACETS.contains(k) -> return DecodeResult.Failure(
                    ReplayErrorCode.INVALID_FACETS, "unknown facet key: $k",
                )
                isListFacet(k) -> {
                    val entries = parseEntries(el)
                        ?: return DecodeResult.Failure(ReplayErrorCode.JSON_INVALID, "invalid emotion array for $k")
                    out[k] = FacetValue.EmotionList(entries)
                }
                else -> {
                    val d = (el as? JsonPrimitive)?.doubleOrNull
                        ?: return DecodeResult.Failure(ReplayErrorCode.JSON_INVALID, "invalid number for $k")
                    if (d.isNaN() || d < 0.0 || d > 1.0) {
                        return DecodeResult.Failure(ReplayErrorCode.INVALID_FACETS, "$k out of range [0,1]: $d")
                    }
                    out[k] = FacetValue.Num(d)
                }
            }
        }
        return DecodeResult.Ok(out)
    }

    private fun parseEntries(el: JsonElement): List<EmotionEntry>? {
        val arr = el as? JsonArray ?: return null
        val out = ArrayList<EmotionEntry>(arr.size)
        for (item in arr) {
            val e = try {
                json.decodeFromJsonElement(EmotionEntry.serializer(), item)
            } catch (t: Throwable) {
                return null
            }
            if (e.type.isBlank() || e.intensity.isNaN() || e.intensity < 0.0 || e.intensity > 1.0) return null
            out.add(e)
        }
        return out
    }

    /** 全局状态 → facet 全量映射。 */
    fun facetsOfGlobal(state: CharacterState): Map<String, FacetValue> = linkedMapOf(
        Facets.EMOTION to FacetValue.EmotionList(state.emotion),
        Facets.ENERGY to FacetValue.Num(state.energy),
        Facets.SOCIAL_BATTERY to FacetValue.Num(state.socialBattery),
    )

    /** 会话状态 → facet 全量映射。 */
    fun facetsOfSession(state: CharacterSessionState): Map<String, FacetValue> = linkedMapOf(
        Facets.TENSION to FacetValue.Num(state.tension),
        Facets.TEMP_EMOTION to FacetValue.EmotionList(state.tempEmotion),
    )

    /** 把 facet map 写回全局状态的副本（只改 keys 指定的 facet）。 */
    fun withGlobalFacets(state: CharacterState, facets: Map<String, FacetValue>, keys: Set<String>): CharacterState {
        var s = state
        if (Facets.EMOTION in keys) {
            val v = facets[Facets.EMOTION] as? FacetValue.EmotionList ?: error("missing emotion facet")
            s = s.copy(emotion = v.entries)
        }
        if (Facets.ENERGY in keys) {
            val v = facets[Facets.ENERGY] as? FacetValue.Num ?: error("missing energy facet")
            s = s.copy(energy = v.value)
        }
        if (Facets.SOCIAL_BATTERY in keys) {
            val v = facets[Facets.SOCIAL_BATTERY] as? FacetValue.Num ?: error("missing social_battery facet")
            s = s.copy(socialBattery = v.value)
        }
        return s
    }

    fun withSessionFacets(state: CharacterSessionState, facets: Map<String, FacetValue>, keys: Set<String>): CharacterSessionState {
        var s = state
        if (Facets.TENSION in keys) {
            val v = facets[Facets.TENSION] as? FacetValue.Num ?: error("missing tension facet")
            s = s.copy(tension = v.value)
        }
        if (Facets.TEMP_EMOTION in keys) {
            val v = facets[Facets.TEMP_EMOTION] as? FacetValue.EmotionList ?: error("missing temp_emotion facet")
            s = s.copy(tempEmotion = v.entries)
        }
        return s
    }
}
