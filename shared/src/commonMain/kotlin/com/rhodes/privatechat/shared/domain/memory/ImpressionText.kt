package com.rhodes.privatechat.shared.domain.memory

/**
 * 印象 → 提示词文本的纯函数格式化（0.7.1 §3.4）。
 *
 * 输入是 `impressions` 表的行（active/frozen），输出注入 `{{LONG_TERM_IMPRESSION}}` 的文本块；
 * rejected 行永不出现。排序与去重都在这里完成，保证同一事实只出现一次且稳定优先。
 */
object ImpressionText {

    /** 单行印象（与 `impressions` 表字段对齐的最小切片）。 */
    data class Line(
        val value: String,
        val layer: String,
        val confidence: Double,
        val updatedAt: Long,
        val status: String,
    )

    /**
     * 排序：layer 深（long_term 0 / ongoing 1 / interaction 2）→ confidence 降序 → updatedAt 降序；
     * 去重（value 去空白后归一）；取前 max（默认 5）；每行 "- " + value.take(180)；
     * 非空时加头 "【该角色对用户的长期稳定印象】\n"；空表返回 ""。
     */
    fun format(lines: List<Line>, max: Int = 5): String {
        if (max <= 0) return ""
        val ranked = lines
            .asSequence()
            .filter { it.status != "rejected" }
            .filter { it.value.isNotBlank() }
            .sortedWith(
                compareBy<Line> { layerRank(it.layer) }
                    .thenByDescending { it.confidence }
                    .thenByDescending { it.updatedAt },
            )
            .toList()
        val seen = mutableSetOf<String>()
        val picked = mutableListOf<Line>()
        for (line in ranked) {
            val key = normalize(line.value)
            if (key.isEmpty() || !seen.add(key)) continue
            picked += line
            if (picked.size >= max) break
        }
        if (picked.isEmpty()) return ""
        val body = picked.joinToString("\n") { "- ${it.value.trim().take(180)}" }
        return "【该角色对用户的长期稳定印象】\n$body"
    }

    private fun layerRank(layer: String): Int = when (layer) {
        "long_term" -> 0
        "ongoing" -> 1
        "interaction" -> 2
        else -> 3
    }

    /** 去空白后归一（比较时忽略空格/换行差异）。 */
    private fun normalize(value: String): String = value.filterNot { it.isWhitespace() }
}
