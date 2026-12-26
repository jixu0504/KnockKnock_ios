package com.rhodes.privatechat.shared.prompt.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * M2-F-08-R1/R2 · 稳定的生产 PromptAssemblyReport 消费者（内存、安全、并发安全）。
 *
 * - 只保存 [PromptAssemblyReport]（不含 Prompt 正文/私人记忆/密钥/路径；correlation 规整）；
 * - 通过 StateFlow.update（原子 CAS）追加，最多保留 [maxReports] 条；并发回合按
 *   (surface, sessionId, turnId) 查询，不互相覆盖；
 * - publish 永不抛出（异常由外层隔离，本类内部也不做 IO/不写库/不落日志正文）；
 * - 生产私有聊 / 群聊 Wiring 默认各持有一个实例并注入 assemblySink；
 * - [diagnosticsJson] 为 Beta 专用诊断界面提供脱敏 JSON（session/turn/character 仅短哈希标签，不输出完整标识/正文）。
 */
class PromptAssemblyReportStore(private val maxReports: Int = 64) : PromptAssemblySink {
    init {
        require(maxReports > 0) { "maxReports must be > 0" }
    }

    private val _reports = MutableStateFlow<List<PromptAssemblyReport>>(emptyList())
    val reports: StateFlow<List<PromptAssemblyReport>> = _reports.asStateFlow()

    override fun publish(report: PromptAssemblyReport) {
        _reports.update { old -> (old + report).takeLast(maxReports) }
    }

    fun snapshot(): List<PromptAssemblyReport> = _reports.value

    fun latestFor(surface: String, sessionId: String, turnId: String): PromptAssemblyReport? =
        _reports.value.lastOrNull { r ->
            val c = r.correlation
            c != null && c.surface == surface && c.sessionId == sessionId && c.turnId == turnId
        }

    fun latestForTurn(turnId: String): List<PromptAssemblyReport> =
        _reports.value.filter { it.correlation?.turnId == turnId }

    fun latest(): PromptAssemblyReport? = _reports.value.lastOrNull()

    fun clear() {
        _reports.value = emptyList()
    }

    /** 短哈希标签：仅 8 位十六进制，不输出完整 session/turn/character 标识。 */
    private fun shortTag(prefix: String, raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return prefix + PromptAssemblyReport.fnv1a64Hex(raw).take(8)
    }

    /**
     * 诊断面板只需要知道受控的原因枚举；不能把 assembler/provider 返回的任意 warning 原样带出。
     * 生产 warning 允许带 segment id，因此仅保留原因前缀，避免误把正文、URL 或 provider payload 写入诊断。
     */
    private fun safeWarning(raw: String): String = when {
        raw == "optional_trimmed" -> raw
        raw == "budget_applied" -> raw
        raw == "core_budget_exceeded" -> raw
        raw.startsWith("condition_failed:") -> "condition_failed"
        raw.startsWith("provider_failed:") -> "provider_failed"
        raw.startsWith("required_segment_exceeds_max_chars:") -> "required_segment_exceeds_max_chars"
        else -> "warning"
    }

    /**
     * 脱敏 JSON（最近 [limit] 条，按时间顺序旧→新）：供 Beta 诊断 UI / 本地导出。
     * 只包含 surface/mode/turn 标签/耗时/字符与估算 token/hash/段统计/warnings/成员预算固定块名；
     * 不含 Prompt 正文、聊天正文、记忆、密钥、路径、完整 sessionId 或成员姓名。
     */
    fun diagnosticsJson(limit: Int = 30): String {
        val take = limit.coerceAtLeast(1)
        val items = _reports.value.takeLast(take)
        val arr = buildJsonArray {
            for (r in items) {
                val c = r.correlation
                add(buildJsonObject {
                    put("engine", r.engine)
                    put("type", r.type)
                    put("mode", r.mode)
                    put("surface", c?.surface ?: r.type)
                    put("sessionTag", shortTag("s_", c?.sessionId))
                    put("turnTag", shortTag("t_", c?.turnId))
                    put("templateMode", c?.templateMode ?: r.mode)
                    put("isAuto", c?.isAuto ?: false)
                    put("isTempGroup", c?.isTempGroup ?: false)
                    put("durationMs", r.assemblyDurationMs ?: -1L)
                    put("durationUs", r.assemblyDurationUs ?: -1L)
                    put("totalChars", r.totalChars)
                    put("totalEstimatedTokens", r.totalEstimatedTokens)
                    put("contentHash", r.contentHash)
                    put("includedCount", r.segments.count { it.included })
                    put("skippedCount", r.segments.count { !it.included })
                    put("trimmedCount", r.segments.count { it.trimmedChars > 0 })
                    put("warnings", buildJsonArray { r.warnings.forEach { add(JsonPrimitive(safeWarning(it))) } })
                    put("segments", buildJsonArray {
                        for (s in r.segments) {
                            add(buildJsonObject {
                                put("id", s.id)
                                put("category", s.category.name)
                                put("required", s.required)
                                put("included", s.included)
                                put("chars", s.chars)
                                put("estimatedTokens", s.estimatedTokens)
                                put("trimmedChars", s.trimmedChars)
                                put("maxChars", s.maxChars ?: -1)
                                put("skipReason", s.skipReason?.take(80) ?: "")
                            })
                        }
                    })
                    val mb = r.memberReport
                    if (mb != null) {
                        put("memberReport", buildJsonObject {
                            put("budgetChars", mb.budgetChars)
                            put("memberCount", mb.memberCount)
                            put("rawChars", mb.rawChars)
                            put("finalChars", mb.finalChars)
                            put("trimmedChars", mb.trimmedChars)
                            put("reason", mb.reason ?: "")
                            put("members", buildJsonArray {
                                for (m in mb.members) {
                                    add(buildJsonObject {
                                        put("characterTag", shortTag("m_", m.characterId))
                                        put("status", m.status)
                                        put("rawChars", m.rawChars)
                                        put("finalChars", m.finalChars)
                                        put("keptBlocks", buildJsonArray { m.keptBlocks.forEach { add(JsonPrimitive(it)) } })
                                        put("droppedBlocks", buildJsonArray { m.droppedBlocks.forEach { add(JsonPrimitive(it)) } })
                                        put("reason", m.reason ?: "")
                                    })
                                }
                            })
                        })
                    }
                })
            }
        }
        return arr.toString()
    }
}
