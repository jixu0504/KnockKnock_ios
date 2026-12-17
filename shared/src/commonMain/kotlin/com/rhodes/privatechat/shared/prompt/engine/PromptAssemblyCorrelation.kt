package com.rhodes.privatechat.shared.prompt.engine

/**
 * M2-F-06 · Prompt 装配报告的安全关联元数据（只含受规整的标识，不含 Prompt 正文/私人内容/SQL/路径）。
 * 用于稳定消费者把报告按 (surface, sessionId, turnId) 路由到对应轮次，避免共享 assembler 的 lastAssemblyReport 并发覆盖。
 */
data class PromptAssemblyCorrelation(
    val surface: String,
    val sessionId: String,
    val turnId: String,
    val mode: String,
    val templateMode: String,
    val isAuto: Boolean = false,
    val isTempGroup: Boolean = false,
) {
    companion object {
        private fun sanitize(value: String, maxLen: Int = 128): String {
            val out = buildString {
                for (ch in value.take(maxLen * 2)) {
                    append(if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-' || ch == ':' || ch == '.') ch else '_')
                    if (length >= maxLen) break
                }
            }
            return out
        }

        fun of(
            surface: String,
            sessionId: String,
            turnId: String,
            mode: String,
            templateMode: String = mode,
            isAuto: Boolean = false,
            isTempGroup: Boolean = false,
        ): PromptAssemblyCorrelation = PromptAssemblyCorrelation(
            surface = if (surface == "group") "group" else sanitize(surface, 16),
            sessionId = sanitize(sessionId),
            turnId = sanitize(turnId),
            mode = sanitize(mode, 32),
            templateMode = sanitize(templateMode, 32),
            isAuto = isAuto,
            isTempGroup = isTempGroup,
        )
    }
}

/** 稳定装配报告消费者端口（同步、非阻塞；实现必须线程安全/不抛异常/不落库/不记录正文）。 */
fun interface PromptAssemblySink {
    fun publish(report: PromptAssemblyReport)

    companion object {
        val NONE: PromptAssemblySink = PromptAssemblySink { }
    }
}

/** 安全投递：sink 异常不影响 Prompt 组装/聊天；不重抛、不记录异常 message。 */
fun publishPromptAssemblyReport(sink: PromptAssemblySink, report: PromptAssemblyReport) {
    if (sink === PromptAssemblySink.NONE) return
    try {
        sink.publish(report)
    } catch (_: Exception) {
    }
}

/** M2-F-06 · 群聊成员人格段的边界预算报告（只含稳定块名/长度/状态，不含正文、人设、印象或成员姓名）。 */
data class GroupMemberReport(
    val characterId: String,
    val rawChars: Int,
    val finalChars: Int,
    val keptBlocks: List<String>,
    val droppedBlocks: List<String>,
    val status: String,
    val reason: String? = null,
) {
    companion object {
        const val STATUS_FULL = "full"
        const val STATUS_TRUNCATED = "truncated"
        const val STATUS_MIN_ONLY = "min_only"
        const val STATUS_SKIPPED_EMPTY = "skipped_empty"
    }
}

data class GroupMemberBudgetReport(
    val budgetChars: Int,
    val headerChars: Int,
    val memberCount: Int,
    val rawChars: Int,
    val finalChars: Int,
    val trimmedChars: Int,
    val reason: String? = null,
    val members: List<GroupMemberReport> = emptyList(),
) {
    companion object {
        const val REASON_WITHIN_BUDGET = "within_budget"
        const val REASON_MEMBER_BUDGET_APPLIED = "member_budget_applied"
        const val REASON_TOTAL_BELOW_MINIMUM = "total_budget_below_minimum"
    }
}
