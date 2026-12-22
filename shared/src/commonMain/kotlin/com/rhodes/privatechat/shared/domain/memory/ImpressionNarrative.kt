package com.rhodes.privatechat.shared.domain.memory

internal object ImpressionNarrative {
    const val unavailable = "暂时没有足够的记录说明这条印象。"
    fun aggregate(key: String, value: String) = value.trim() == MemoryParseRules.CONSOLIDATION_OBJECT ||
        (key.startsWith("fact:") && key.endsWith("|汇总"))

    fun resolve(value: String, edited: Boolean, frozen: Boolean, texts: List<String>): String =
        if ((edited || frozen) && value.isNotBlank() && value.trim() != MemoryParseRules.CONSOLIDATION_OBJECT) value
        else fromEvidence(texts)

    // For the UI only: keep source conditions attached to their own observation.
    fun withConditions(text: String, key: String): String {
        val parts = key.split('|')
        if (MemoryParseRules.parseTopicKey(key) == null || parts.size != 4 || !parts[3].startsWith("q="))
            return text
        val qualifiers = parts[3].substringAfter("q=").split(',')
            .map(String::trim).filter { it.isNotBlank() && it.length <= 40 && it.none(Char::isISOControl) }
            .distinct().filterNot { it in text }.take(4)
        if (qualifiers.isEmpty()) return text
        return "$text（条件：${qualifiers.joinToString("、")}）"
    }

    // Conservative paraphrases, never infer motives or turn a promise into an event.
    fun perspective(subject: String, predicate: String, value: String, polarity: String, tentative: Boolean): String? {
        if (value.isBlank() || value == "汇总") return null
        if (polarity == "negative" && predicate != "dislike") return "关于「$value」的记录是否定表述，含义还需确认。"
        if (subject.lowercase() !in setOf("用户", "你", "user", "绳匠")) return null
        val phrase = when (predicate) {
            "prefer" -> "喜欢$value"
            "dislike" -> "不喜欢$value"
            "study" -> "在学$value"
            "plan" -> "打算$value"
            "promise" -> "答应过$value"
            "own" -> "有$value"
            else -> return null
        }
        return if (tentative) "印象里，你好像$phrase" else "我记得，你$phrase"
    }

    fun fromEvidence(texts: List<String>): String = texts.asSequence()
        .map { it.trim().replace(Regex("\\s+"), " ") }
        .filter { it.isNotBlank() && !it.endsWith("汇总") && !it.startsWith("fact:") &&
            !it.startsWith("{") && !it.startsWith("relationship", ignoreCase = true) }
        .distinct().take(2)
        .joinToString("\n") { if (it.length > 160) it.take(159) + "…" else it }
        .ifBlank { unavailable }
}
