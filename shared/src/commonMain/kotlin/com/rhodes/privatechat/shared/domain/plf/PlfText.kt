package com.rhodes.privatechat.shared.domain.plf

import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * PLF 文本原语（纯函数，零模型、零平台依赖）。
 *
 * 红线（任务书 §3.3）：全部基于**原始文本**统计，标点 / emoji / 换行 / 空格一律保留，
 * 本文件只做「读出来」不做「规范化」。摘录（excerpt）是唯一被压成单行的产物，
 * 因为它要进 prompt 与设置页列表。
 */

const val PLF_EXCERPT_MAX = 40

/** 一条句子的切分结果：正文不含尾标点；endMark 为空串表示句尾无标点。 */
data class PlfSentence(
    val text: String,
    val endMark: String = "",
    val terminated: Boolean = false,
) {
    val visibleLength: Int get() = PlfText.visibleLength(text)
}

/** 一个 emoji（含类型与位置，供「Emoji 类型/频率/位置」统计）。 */
data class PlfEmoji(
    val token: String,
    val type: String,
    val startIndex: Int,
    val atStart: Boolean,
    val atEnd: Boolean,
)

object PlfText {

    private val CJK_RANGES = listOf(
        0x3400 to 0x4DBF,
        0x4E00 to 0x9FFF,
        0xF900 to 0xFAFF,
        0x20000 to 0x2A6DF,
    )

    private val TERMINATORS = setOf('。', '！', '？', '!', '?', '…', '～', '~')
    private val CLAUSE_SEPARATORS = setOf('；', ';')

    /** 标点集合（统计频率用；顺序无关）。 */
    val PUNCTUATION_MARKS: List<Char> = listOf(
        '。', '，', '、', '！', '？', '；', '：', '…', '～', '·',
        '「', '」', '『', '』', '（', '）', '【', '】', '《', '》', '〈', '〉',
        '“', '”', '‘', '’', '—', '－', ',', '.', '!', '?', ';', ':', '\'', '"',
        '(', ')', '[', ']', '{', '}', '~', '-',
    )

    /** 句尾可能出现的标点（判定「句尾句号率 / 句尾有标点率」）。 */
    val SENTENCE_END_MARKS: List<Char> = listOf(
        '。', '！', '？', '!', '?', '…', '～', '~', '；', ';', '，', ',', '、', '：', ':',
    )

    /** 只用于「碎片句近似」的谓语 / 动词标记（不追求语言学完备，只求稳定可测）。 */
    val VERB_MARKERS: List<String> = listOf(
        "是", "在", "有", "要", "想", "去", "来", "吃", "喝", "看", "说", "做", "给", "让",
        "觉得", "感觉", "搞", "弄", "走", "坐", "睡", "买", "写", "听", "知道", "喜欢", "等",
        "开始", "变成", "跑", "练", "玩", "笑", "哭", "累", "困", "饿", "冷", "热", "忙",
    )

    fun isCjk(ch: Char): Boolean {
        val cp = ch.code
        return CJK_RANGES.any { (a, b) -> cp in a..b }
    }

    fun isWhitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t' || ch == '\u3000'

    fun isPunct(ch: Char): Boolean = ch in PUNCTUATION_MARKS

    fun visibleLength(text: String): Int {
        var n = 0
        for (ch in text) if (!isWhitespace(ch)) n++
        return n
    }

    fun ratio(part: Int, total: Int): Double = if (total <= 0) 0.0 else part.toDouble() / total
    fun ratio(part: Long, total: Long): Double = if (total <= 0L) 0.0 else part.toDouble() / total.toDouble()

    fun ratioOf(samples: Int, total: Int): Double = ratio(samples, total)

    /** 平均值（保留 2 位小数）。 */
    fun mean(values: List<Int>): Double {
        if (values.isEmpty()) return 0.0
        return round(values.sum().toDouble() / values.size * 100.0) / 100.0
    }

    /** 中位数。 */
    fun median(values: List<Int>): Double = percentile(values, 50.0)

    /** 分位数（线性插值，与常见统计口径一致）。 */
    fun percentile(values: List<Int>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        if (sorted.size == 1) return sorted[0].toDouble()
        val rank = (p / 100.0) * (sorted.size - 1)
        val lower = rank.toInt()
        val upper = min(lower + 1, sorted.size - 1)
        val weight = rank - lower
        val v = sorted[lower] * (1.0 - weight) + sorted[upper] * weight
        return round(v * 100.0) / 100.0
    }

    /**
     * 句子切分：
     * - 句末标点（。！？!?…～~）连写算一个结尾（「！！！」不拆成 3 句）；
     * - 换行 / 分号切成「无句尾标点」的句子（碎片句统计需要这个信号）；
     * - ASCII '.' 只有当左右都不是数字时才作句末（保留「3.5」这类数字）。
     */
    fun sentences(text: String): List<PlfSentence> {
        val out = mutableListOf<PlfSentence>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val isDigitDot = ch == '.' &&
                i > 0 && i + 1 < text.length && text[i - 1].isDigit() && text[i + 1].isDigit()
            if (ch in TERMINATORS || (ch == '.' && !isDigitDot)) {
                var end = i
                while (end + 1 < text.length && text[end + 1] == ch && ch != '.') end++
                val body = text.substring(start, i).trim()
                val mark = text.substring(i, end + 1)
                if (body.isNotEmpty()) out += PlfSentence(body, mark, true)
                i = end + 1
                start = i
                continue
            }
            if (ch == '\n' || ch == '\r' || ch in CLAUSE_SEPARATORS) {
                val body = text.substring(start, i).trim()
                if (body.isNotEmpty()) out += PlfSentence(body, if (ch in CLAUSE_SEPARATORS) ch.toString() else "", false)
                i += 1
                start = i
                continue
            }
            i++
        }
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) out += PlfSentence(tail, "", false)
        return out
    }

    /** 句子总数（含碎片句）。 */
    fun sentenceCount(text: String): Int = sentences(text).size

    /** 碎片句近似：句尾无标点，或句子过短且没有任何动词标记。 */
    fun isFragmentSentence(sentence: PlfSentence): Boolean {
        if (!sentence.terminated) return true
        val body = sentence.text
        if (visibleLength(body) <= 6) {
            return VERB_MARKERS.none { body.contains(it) }
        }
        return false
    }

    /** 按空白切段（用于「三段式段子」「空格断句」判定）。 */
    fun spacedSegments(text: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (ch in text) {
            if (isWhitespace(ch)) {
                if (current.isNotEmpty()) {
                    out += current.toString()
                    current.clear()
                }
            } else {
                current.append(ch)
            }
        }
        if (current.isNotEmpty()) out += current.toString()
        return out
    }

    /** 出现次数（非重叠计数）。 */
    fun countOccurrences(text: String, term: String): Int {
        if (term.isEmpty() || text.isEmpty()) return 0
        var count = 0
        var from = 0
        while (true) {
            val idx = text.indexOf(term, from)
            if (idx < 0) break
            count++
            from = idx + term.length
        }
        return count
    }

    fun containsAny(text: String, terms: Collection<String>): Boolean =
        terms.any { it.isNotEmpty() && text.contains(it) }

    fun matchedTerms(text: String, terms: Collection<String>): List<String> =
        terms.filter { it.isNotEmpty() && text.contains(it) }

    /** 句中位置：前三字 = start，后三字 = end，其余 mid。 */
    fun positionOf(text: String, index: Int): String {
        val len = text.length
        return when {
            index <= 2 -> "start"
            index >= len - 3 -> "end"
            else -> "mid"
        }
    }

    /** 中英混排：同一句里既有 CJK 又有拉丁字母。 */
    fun hasLatinLetter(text: String): Boolean =
        text.any { it in 'a'..'z' || it in 'A'..'Z' }

    fun hasCjk(text: String): Boolean = text.any { isCjk(it) }

    /** 取 CJK 连续片段（含长度 1 的片段，供 n-gram / 语气词统计）。 */
    fun cjkRuns(text: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (ch in text) {
            if (isCjk(ch)) {
                current.append(ch)
            } else if (current.isNotEmpty()) {
                out += current.toString()
                current.clear()
            }
        }
        if (current.isNotEmpty()) out += current.toString()
        return out
    }

    /** 滑窗 n-gram（n = 2..4 常用）。 */
    fun ngrams(text: String, n: Int): List<String> {
        val runs = cjkRuns(text)
        val out = mutableListOf<String>()
        for (run in runs) {
            if (run.length < n) continue
            var i = 0
            while (i + n <= run.length) {
                out += run.substring(i, i + n)
                i++
            }
        }
        return out
    }

    /** 叠词 / 重复结构近似：相邻两字相同（如「慢慢」「好好」）或同一 2-gram 出现 ≥2 次。 */
    fun hasRepeatStructure(text: String): Boolean {
        var i = 1
        while (i < text.length) {
            val a = text[i - 1]
            val b = text[i]
            if (a == b && isCjk(a)) return true
            i++
        }
        val bigrams = ngrams(text, 2)
        val seen = mutableSetOf<String>()
        for (bg in bigrams) {
            if (!seen.add(bg)) return true
        }
        return false
    }

    /** 并列结构近似：顿号 ≥2，或同时出现「和/跟/还有」类连接词与顿号。 */
    fun hasCoordination(text: String): Boolean {
        val dunhao = countOccurrences(text, "、")
        if (dunhao >= 2) return true
        if (dunhao >= 1 && containsAny(text, listOf("和", "跟", "还有", "以及", "或者"))) return true
        return false
    }

    // ------------------------------------------------------------------
    // Emoji
    // ------------------------------------------------------------------

    private fun codePointAt(text: String, index: Int): Pair<Int, Int> {
        val ch = text[index]
        if (ch.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
            val cp = 0x10000 + ((ch.code - 0xD800) shl 10) + (text[index + 1].code - 0xDC00)
            return cp to 2
        }
        return ch.code to 1
    }

    /**
     * emoji 类型：face / gesture / food / animal / transport / symbol / object / flag / other。
     * 只覆盖高频区段，不做 Unicode 全表（本模块的目标是可测的风格信号，不是字体渲染）。
     */
    fun emojiType(cp: Int): String? = when {
        cp in 0x1F600..0x1F64F -> "face"
        cp in 0x1F910..0x1F93F -> "face"
        cp in 0x1F970..0x1F97F -> "face"
        cp in 0x263A..0x263A || cp == 0x2639 -> "face"
        cp in 0x1F44A..0x1F450 -> "gesture"
        cp in 0x1F590..0x1F596 -> "gesture"
        cp in 0x1F918..0x1F91F -> "gesture"
        cp in 0x1F930..0x1F93F -> "gesture"
        cp in 0x270A..0x270D -> "gesture"
        cp in 0x1F32D..0x1F37F -> "food"
        cp in 0x1F950..0x1F96F -> "food"
        cp in 0x1F400..0x1F43F -> "animal"
        cp in 0x1F980..0x1F9AE -> "animal"
        cp in 0x1F680..0x1F6FF -> "transport"
        cp in 0x1F1E6..0x1F1FF -> "flag"
        cp in 0x1F300..0x1F5FF -> "object"
        cp in 0x1F900..0x1F9FF -> "face"
        cp in 0x1F000..0x1F02F -> "symbol"
        cp in 0x1F170..0x1F189 -> "symbol"
        cp in 0x2600..0x27BF -> "symbol"
        cp in 0x2B00..0x2BFF -> "symbol"
        cp in 0x1F3FB..0x1F3FF -> null // 肤色修饰，跟随前一个 emoji，不单独计数
        cp == 0xFE0F || cp == 0x200D -> null
        else -> null
    }

    fun emojis(text: String): List<PlfEmoji> {
        val out = mutableListOf<PlfEmoji>()
        var i = 0
        while (i < text.length) {
            val (cp, width) = codePointAt(text, i)
            val type = emojiType(cp)
            if (type != null) {
                val before = text.substring(0, i).trim()
                val after = text.substring(min(i + width, text.length)).trim()
                out += PlfEmoji(
                    token = text.substring(i, min(i + width, text.length)),
                    type = type,
                    startIndex = i,
                    atStart = before.isEmpty(),
                    atEnd = after.isEmpty(),
                )
            }
            i += width
        }
        return out
    }

    // ------------------------------------------------------------------
    // 摘录
    // ------------------------------------------------------------------

    /** 把命中片段压成单行（换行 / 连续空白 → 一个空格），保留原始标点与 emoji。 */
    fun collapseWhitespace(text: String): String {
        val sb = StringBuilder()
        var lastWasSpace = false
        for (ch in text) {
            if (isWhitespace(ch)) {
                if (!lastWasSpace && sb.isNotEmpty()) sb.append(' ')
                lastWasSpace = true
            } else {
                sb.append(ch)
                lastWasSpace = false
            }
        }
        return sb.toString().trim()
    }

    /** 取 [start] 前后 [radius] 字的片段，单行、≤ [PLF_EXCERPT_MAX] 字。 */
    fun excerptAround(
        text: String,
        start: Int,
        end: Int = start + 1,
        radius: Int = 10,
        max: Int = PLF_EXCERPT_MAX,
    ): String {
        if (text.isEmpty()) return ""
        val from = max(0, start - radius)
        val to = min(text.length, max(end, start + 1) + radius)
        val raw = text.substring(from, to)
        val collapsed = collapseWhitespace(raw)
        return if (collapsed.length <= max) collapsed else collapsed.substring(0, max).trimEnd()
    }

    /** 整条样本的摘录（≤40 字，单行）。 */
    fun excerptOf(text: String, max: Int = PLF_EXCERPT_MAX): String {
        val collapsed = collapseWhitespace(text)
        return if (collapsed.length <= max) collapsed else collapsed.substring(0, max).trimEnd()
    }

    /** 第一条命中 [term] 的摘录；没命中时回落成整条样本摘录。 */
    fun excerptForTerm(text: String, term: String, max: Int = PLF_EXCERPT_MAX): String {
        val idx = text.indexOf(term)
        if (idx < 0) return excerptOf(text, max)
        return excerptAround(text, idx, idx + term.length, radius = 10, max = max)
    }

    /** 句尾最后一个可见字符。 */
    fun lastVisibleChar(text: String): Char? {
        var i = text.length - 1
        while (i >= 0) {
            val ch = text[i]
            if (!isWhitespace(ch)) return ch
            i--
        }
        return null
    }

    /** 开头前 [n] 个可见字符。 */
    fun leadingVisible(text: String, n: Int): String {
        val sb = StringBuilder()
        for (ch in text) {
            if (isWhitespace(ch)) continue
            sb.append(ch)
            if (sb.length >= n) break
        }
        return sb.toString()
    }
}