package com.rhodes.privatechat.shared.domain.persona

/**
 * 0.7.1 人格系统 · `【情绪】` 行解析（模型每轮上报的 delta）。
 *
 * 协议格式：
 *   【情绪】强度=6 起因=答应的事没做到 挂账=是
 *
 * 解析要宽容（模型可能写成 `强度：6`、带【情绪】前缀、多空格、缺 起因）；
 * **缺 强度 / 非法一律返回 null，由调用方保持原状态（不覆盖）**。
 * intensity 夹到 0..9。
 */
object MoodReportParser {

    private val keyRegex = Regex("""(强度|起因|挂账)\s*[=:：]\s*""")

    private val prefixRegex = Regex("""^[【\[［]\s*情绪\s*[】\]］]\s*""")

    private val quoteChars = charArrayOf('"', '“', '”', '\'', ',', '，', ';', '；', '、')

    /**
     * @param line `【情绪】` 标签后的那一行文本（不含标签本身）；也可以传整行含标签
     * @return null = 这一行无法解析（保持原状态）
     */
    fun parse(line: String?): MoodReport? {
        if (line.isNullOrBlank()) return null
        val text = prefixRegex.replaceFirst(line.trim(), "").trim()
        if (text.isEmpty()) return null

        val matches = keyRegex.findAll(text).toList()
        if (matches.isEmpty()) return null

        val fields = mutableMapOf<String, String>()
        matches.forEachIndexed { index, m ->
            val key = m.groupValues[1]
            val start = m.range.last + 1
            val end = matches.getOrNull(index + 1)?.range?.first ?: text.length
            if (start <= end) {
                val value = text.substring(start, minOf(end, text.length))
                    .trim()
                    .trim(*quoteChars)
                fields[key] = value
            }
        }

        val intensity = fields["强度"]?.trim()?.toIntOrNull() ?: return null
        val cause = fields["起因"].orEmpty().trim().take(40)
        val tab = when (fields["挂账"]?.trim()?.lowercase()) {
            "是", "yes", "true", "1", "y" -> true
            else -> false
        }
        return MoodReport(
            intensity = intensity.coerceIn(0, MoodRules.MAX_INTENSITY),
            cause = cause,
            tab = tab,
        )
    }

    /** 从整段模型回复里抓 `【情绪】` 那一行再解析。 */
    fun parseFromReply(raw: String?): MoodReport? {
        if (raw.isNullOrBlank()) return null
        val line = Regex("""[【\[［]\s*情绪\s*[】\]］][^\n]*""").find(raw)?.value ?: return null
        return parse(line)
    }
}
