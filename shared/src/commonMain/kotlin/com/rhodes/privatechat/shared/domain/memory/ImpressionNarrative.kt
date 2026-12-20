package com.rhodes.privatechat.shared.domain.memory

internal object ImpressionNarrative {
    const val unavailable = "暂时没有足够的记录说明这条印象。"
    fun fromEvidence(texts: List<String>): String = texts.asSequence()
        .map { it.trim().replace(Regex("\\s+"), " ") }
        .filter { it.isNotBlank() && !it.endsWith("汇总") && !it.startsWith("fact:") &&
            !it.startsWith("{") && !it.startsWith("relationship", ignoreCase = true) }
        .distinct().take(2)
        .joinToString("\n") { if (it.length > 160) it.take(159) + "…" else it }
        .ifBlank { unavailable }
}
