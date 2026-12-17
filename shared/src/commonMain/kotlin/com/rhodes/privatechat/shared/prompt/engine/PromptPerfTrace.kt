package com.rhodes.privatechat.shared.prompt.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * M2-F-08-R3：Legacy / V2 双侧 Prompt 构建性能样本（内存、有界、脱敏）。
 *
 * - 由生产 PrivatePromptAssembler / GroupPromptAssembler 在**每次成功构建**后记录，Legacy 与 V2 均记录；
 * - 只含 engine/surface/mode/auto/temp 标志、单调时钟微秒耗时（Prompt 构建全程、V2 段组装、Persona pre）、
 *   system/total 字符与估算 token；不含正文/记忆/密钥/路径/完整 sessionId/turnId；
 * - 只做观察，不改变 Prompt 内容、不参与预算决策；记录失败不影响聊天。
 */
data class PromptPerfSample(
    val engine: String,
    val surface: String,
    val mode: String,
    val isAuto: Boolean,
    val isTempGroup: Boolean,
    val sessionId: String,
    val turnId: String,
    val promptBuildUs: Long,
    val segmentAssemblyUs: Long?,
    val personaPreUs: Long?,
    val systemChars: Int,
    val totalChars: Int,
    val estimatedTokens: Int,
)

class PromptPerfTraceStore(private val maxSamples: Int = 128) {
    init {
        require(maxSamples > 0) { "maxSamples must be > 0" }
    }

    private val _samples = MutableStateFlow<List<PromptPerfSample>>(emptyList())

    fun record(sample: PromptPerfSample) {
        _samples.update { old -> (old + sample).takeLast(maxSamples) }
    }

    fun snapshot(): List<PromptPerfSample> = _samples.value

    fun clear() {
        _samples.value = emptyList()
    }

    private fun shortTag(prefix: String, raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return prefix + PromptAssemblyReport.fnv1a64Hex(raw).take(8)
    }

    /** 脱敏 JSON（最近 [limit] 条旧→新）；session/turn 仅短哈希标签，无正文/私人内容。 */
    fun diagnosticsJson(limit: Int = 60): String {
        val take = limit.coerceAtLeast(1)
        val arr = buildJsonArray {
            for (s in _samples.value.takeLast(take)) {
                add(buildJsonObject {
                    put("engine", s.engine)
                    put("surface", s.surface)
                    put("mode", s.mode)
                    put("isAuto", s.isAuto)
                    put("isTempGroup", s.isTempGroup)
                    put("sessionTag", shortTag("s_", s.sessionId))
                    put("turnTag", shortTag("t_", s.turnId))
                    put("promptBuildUs", s.promptBuildUs)
                    put("segmentAssemblyUs", s.segmentAssemblyUs ?: -1L)
                    put("personaPreUs", s.personaPreUs ?: -1L)
                    put("systemChars", s.systemChars)
                    put("totalChars", s.totalChars)
                    put("estimatedTokens", s.estimatedTokens)
                })
            }
        }
        return arr.toString()
    }
}

/** 进程级诊断样本收集器（仅 Beta 诊断页读取；不参与业务逻辑）。 */
object PromptPerfTrace {
    private val store = PromptPerfTraceStore()

    fun record(sample: PromptPerfSample) {
        runCatching { store.record(sample) }
    }

    fun diagnosticsJson(limit: Int = 60): String = store.diagnosticsJson(limit)

    fun clear() {
        store.clear()
    }
}
