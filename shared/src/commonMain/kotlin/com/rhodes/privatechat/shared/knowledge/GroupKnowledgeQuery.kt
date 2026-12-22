package com.rhodes.privatechat.shared.knowledge

import com.rhodes.privatechat.shared.model.ChatMessage

internal object GroupKnowledgeQuery {
    private val greetings = setOf("早", "早安", "晚安", "你好", "在吗", "你们在吗", "谢谢", "哈哈", "好的", "收到", "嗯", "好")
    private val follow = Regex("^(那(里|边|个地方|它|这个|这个地方)|它|这个|上面那个|刚才说的|怎么去|在哪|然后呢|还有呢|继续说)")
    private val delimiters = Regex("[,，、;；|/]")
    private fun clean(s: String) = s.trim().trimEnd('?', '？', '!', '！', '。', '~', '～')

    fun needsHistory(text: String, auto: Boolean) = auto || follow.containsMatchIn(clean(text))

    fun compose(text: String, auto: Boolean, group: String, restart: Long, excluded: Set<Long>,
                history: List<ChatMessage>): String {
        val current = if (auto) "" else clean(text)
        if (!auto && (current.isBlank() || current in greetings)) return ""
        if (!needsHistory(current, auto)) return current.takeLast(320)
        val previous = history.asReversed().asSequence()
            .filter { it.sessionId == group && it.timestamp >= restart && it.type == "text" && it.id !in excluded }
            .take(4).map { clean(it.content) }
            .firstOrNull { it.length >= 2 && it !in greetings && it != current && !follow.containsMatchIn(it) }
        return listOfNotNull(previous?.takeLast(160), current.take(160)).filter { it.isNotEmpty() }.joinToString("\n")
    }

    // Match only explicit metadata or labelled aliases, never arbitrary instructions in the body.
    fun matchLength(query: String, indexed: String): Int =
        indexed.lineSequence().take(12).map { it.trim().trimStart('-', '*', ' ') }
            .filter { it.startsWith("章节：") || it.startsWith("关键词：") || it.startsWith("别名：") || it.startsWith("俗称：") }
            .flatMap { it.substringAfter('：').split(delimiters).asSequence() }
            .map { it.trim() }.filter { it.length in 2..64 && it !in greetings && query.containsRecallTerm(it) }
            .maxOfOrNull { it.length } ?: 0
}

// An ASCII alias can be adjacent to Chinese prose, but cannot be a fragment of
// another identifier: for example the “AT” transit stop is not the “CAT” shop.
internal fun Char.isRecallIdentifierChar(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

internal fun String.recallTermHasBoundaries(start: Int, size: Int): Boolean {
    val end = start + size
    return (!this[start].isRecallIdentifierChar() || getOrNull(start - 1)?.isRecallIdentifierChar() != true) &&
        (!this[end - 1].isRecallIdentifierChar() || getOrNull(end)?.isRecallIdentifierChar() != true)
}

private fun String.containsRecallTerm(term: String): Boolean {
    var index = indexOf(term, ignoreCase = true)
    while (index >= 0) {
        if (recallTermHasBoundaries(index, term.length)) return true
        index = indexOf(term, index + 1, ignoreCase = true)
    }
    return false
}
