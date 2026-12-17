package com.rhodes.privatechat.shared.prompt.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * M2-F-08-R1 · 稳定的生产 PromptAssemblyReport 消费者（内存、安全、并发安全）。
 *
 * - 只保存 [PromptAssemblyReport]（已 guarantees 不含 Prompt 正文/私人记忆/密钥/路径；correlation 规整）；
 * - 通过 StateFlow.update（原子 CAS）追加，最多保留 [maxReports] 条；并发回合按
 *   (surface, sessionId, turnId) 查询，不互相覆盖；
 * - publish 永不抛出（异常由外层隔离，本类内部也不做 IO/不写库/不落日志正文）；
 * - 生产私有聊 / 群聊 Wiring 默认各持有一个实例并注入 assemblySink。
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
}
