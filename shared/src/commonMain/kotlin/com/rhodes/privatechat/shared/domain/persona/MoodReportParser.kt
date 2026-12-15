package com.rhodes.privatechat.shared.domain.persona

/**
 * 0.7.0 人格系统 v1 · `【情绪】` 行解析（模型每轮上报的 delta）。
 *
 * 协议格式（见 PromptModuleDefaults.privateOutputProtocol）：
 *   【情绪】类型=不悦 强度=6 起因=答应的事没做到 挂账=否
 *
 * 解析要宽容（模型可能写成 `类型：不悦`、带引号、多空格、缺字段）；
 * **非法/缺失一律返回 null，由调用方保持原状态（不覆盖）**。
 */
object MoodReportParser {

    private val labelByText: Map<String, MoodLabel> = mapOf(
        "平静" to MoodLabel.CALM,
        "不悦" to MoodLabel.ANNOYED,
        "争执" to MoodLabel.ARGUING,
        "冷战" to MoodLabel.COLD,
        "崩溃" to MoodLabel.BREAKDOWN,
        "缓和" to MoodLabel.MENDING,
        "calm" to MoodLabel.CALM,
        "annoyed" to MoodLabel.ANNOYED,
        "arguing" to MoodLabel.ARGUING,
        "cold" to MoodLabel.COLD,
        "breakdown" to MoodLabel.BREAKDOWN,
        "mending" to MoodLabel.MENDING,
    )

    /**
     * @param line `【情绪】` 标签后的那一行文本（不含标签本身）；也可以传整行含标签
     * @return null = 这一行无法解析（保持原状态）
     */
    fun parse(line: String?): MoodReport? {
        if (line.isNullOrBlank()) return null
        var text = line.trim()
        text = text.removePrefix("【情绪】").removePrefix("[情绪]").trim()
        if (text.isEmpty()) return null

        val fields = mutableMapOf<String, String>()
        // 键=值 / 键：值：用 空格 或 逗号 / 分号 分隔（起因里允许空格，所以按"下一个键"切）
        val keyRegex = Regex("""(类型|强度|起因|挂账)\s*[=:：]\s*""")
        val matches = keyRegex.findAll(text).toList()
        if (matches.isEmpty()) return null
        matches.forEachIndexed { index, m ->
            val key = m.groupValues[1]
            val start = m.range.last + 1
            val end = matches.getOrNull(index + 1)?.range?.first ?: text.length
            val value = text.substring(start, minOf(end, text.length)).trim().trim('"', '“', '”', ',', '，', ';', '；')
            fields[key] = value
        }

        val label = fields["类型"]?.let { labelByText[it.trim()] } ?: return null
        val intensity = fields["强度"]?.trim()?.toIntOrNull()
            ?.coerceIn(0, MoodRules.MAX_INTENSITY) ?: 0
        val cause = fields["起因"].orEmpty().take(40)
        val tab = when (fields["挂账"]?.trim()) {
            "是", "yes", "true", "1", "y" -> true
            else -> false
        }
        return MoodReport(label = label, intensity = intensity, cause = cause, tab = tab)
    }

    /** 从整段模型回复里抓 `【情绪】` 那一行再解析。 */
    fun parseFromReply(raw: String?): MoodReport? {
        if (raw.isNullOrBlank()) return null
        val line = Regex("""[【\[［]\s*情绪\s*[】\]］][^\n]*""").find(raw)?.value ?: return null
        return parse(line)
    }
}
