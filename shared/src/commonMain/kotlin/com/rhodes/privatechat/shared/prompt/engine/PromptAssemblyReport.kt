package com.rhodes.privatechat.shared.prompt.engine

/**
 * 组装预算：字符预算与估算 Token 预算是两个独立维度（不是同一个数）。
 * - [maxChars]：所有纳入段的拼接文本总字符上限。
 * - [maxEstimatedTokens]：同一拼接文本的**估算** token 上限（见 [TokenBudgetEstimator]）。
 * 两个都为 null = 不限制。
 */
data class PromptBudget(
    val maxChars: Int? = null,
    val maxEstimatedTokens: Int? = null,
) {
    val hasLimit: Boolean get() = maxChars != null || maxEstimatedTokens != null
}

/** 单个段的报告行。 */
data class PromptSegmentReport(
    val id: String,
    val category: PromptCategory,
    val priority: Int,
    val required: Boolean,
    val source: String,
    val included: Boolean,
    val chars: Int,
    val estimatedTokens: Int,
    val trimmedChars: Int = 0,
    val skipReason: String? = null,
    val maxChars: Int? = null,
)

/**
 * Prompt 组装报告（调试/审计用）：记录每个段的启用与跳过原因、来源、字符数、估算 token、总内容 hash。
 */
data class PromptAssemblyReport(
    val engine: String = ENGINE_VERSION,
    val type: String,
    val mode: String,
    val segments: List<PromptSegmentReport>,
    val totalChars: Int,
    val totalEstimatedTokens: Int,
    val tokenCounting: String = "estimated",
    val budget: PromptBudget? = null,
    val warnings: List<String> = emptyList(),
    val contentHash: String,
    /** M2-F-08-R1：单次 Prompt 组装耗时（毫秒；诊断/性能观察用，不含模型请求）。 */
    val assemblyDurationMs: Long? = null,
    /** M2-F-08-R3：单次 Prompt 组装耗时高精度原始值（微秒，单调时钟）；旧导出缺省 null。 */
    val assemblyDurationUs: Long? = null,
    /** M2-F-06：稳定消费者路由用关联元数据（只含规整标识，不含正文/私人内容）；旧测试/构造保持 null。 */
    val correlation: PromptAssemblyCorrelation? = null,
    /** M2-F-06：群聊成员人格段边界预算报告（仅群聊 V2 接线时存在；不含正文）。 */
    val memberReport: GroupMemberBudgetReport? = null,
) {
    val includedIds: List<String> get() = segments.filter { it.included }.map { it.id }
    val skippedIds: List<String> get() = segments.filter { !it.included }.map { it.id }

    /** 人看的报告文本（测试与调试面板用）。 */
    fun toText(): String = buildString {
        appendLine("Prompt Assembly Report ($engine)")
        appendLine("type=$type mode=$mode")
        for (s in segments) {
            val mark = if (s.included) "[+]" else "[-]"
            val tail = if (s.included) {
                buildString {
                    append("chars=${s.chars} estimatedTokens=${s.estimatedTokens}")
                    if (s.trimmedChars > 0) append(" trimmed=${s.trimmedChars}")
                }
            } else {
                "skip=${s.skipReason.orEmpty()}"
            }
            val req = if (s.required) " required" else ""
            appendLine("$mark ${s.id.padEnd(20)} ${s.category.name.padEnd(12)} p=${s.priority}$req $tail src=${s.source}")
        }
        val budgetText = budget?.let { b ->
            buildString {
                append("chars=").append(b.maxChars ?: "none")
                append(" estimatedTokens=").append(b.maxEstimatedTokens ?: "none")
            }
        } ?: "none"
        appendLine("totalChars=$totalChars estimatedTokens=$totalEstimatedTokens ($tokenCounting, not exact tokenizer)")
        appendLine("budget=$budgetText")
        append("hash=$contentHash")
        if (warnings.isNotEmpty()) {
            appendLine()
            append("warnings=${warnings.joinToString("; ")}")
        }
    }.trimEnd()

    companion object {
        const val ENGINE_VERSION = "prompt-engine-v2"

        /** FNV-1a 64 位（稳定、跨平台、不依赖 JVM 的 hashCode）。 */
        fun fnv1a64Hex(text: String): String {
            var hash = 0xcbf29ce484222325uL
            for (b in text.encodeToByteArray()) {
                hash = hash xor b.toUByte().toULong()
                hash *= 0x100000001b3uL
            }
            return hash.toString(16).padStart(16, '0')
        }
    }
}
