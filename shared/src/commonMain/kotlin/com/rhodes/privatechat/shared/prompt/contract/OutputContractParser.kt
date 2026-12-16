package com.rhodes.privatechat.shared.prompt.contract

/**
 * 解析结果：只描述「模型这一轮输出了哪些协议字段」。
 * 独立于旧业务响应模型（OfflineModeResponse 等），由适配器负责转换。
 *
 * @param fields 协议里全部非 legacyOnly 字段的值（缺失的已填 defaultValue；legacyOnly 字段缺失为 ""）
 * @param presentFields 模型实际输出了的字段 id（含 MARKER 与 legacyOnly）
 * @param appearanceOrder 字段在原始文本里的实际出现顺序（按标签下标排序，不做任何重排）
 * @param contentStartIndex 首个可见内容标签在原文里的下标（null = 没有可见内容标签）
 */
data class ParsedOutput(
    val contractId: String,
    val fields: Map<String, String>,
    val presentFields: Set<String>,
    val appearanceOrder: List<String>,
    val contentStartIndex: Int?,
    val raw: String,
) {
    fun get(id: String): String = fields[id].orEmpty()

    fun isPresent(id: String): Boolean = id in presentFields

    /** 10 字段格式里缺失的必填字段（不含 legacyOnly）；只用于诊断/测试，不用于拦截。 */
    fun missingRequired(contract: OutputContract): List<String> =
        contract.contractFields.filter { it.required && it.id !in presentFields }.map { it.id }

    /** [OutputContract] 规定的字段顺序（与模型实际输出无关）。 */
    fun contractOrder(contract: OutputContract): List<String> = contract.fields.map { it.id }

    /**
     * 乱序检测：拿 [appearanceOrder]（实际出现顺序）与 [OutputContract] 的契约顺序比较，
     * 返回「出现位置早于某个已出现字段、但契约里排在它后面」的字段 id。缺失字段不参与比较。
     */
    fun orderViolations(contract: OutputContract): List<String> {
        val index = contract.fields.withIndex().associate { (i, f) -> f.id to i }
        var highest = -1
        val bad = mutableListOf<String>()
        for (id in appearanceOrder) {
            val i = index[id] ?: continue
            if (i < highest) bad.add(id)
            if (i > highest) highest = i
        }
        return bad
    }
}

/**
 * 按 [OutputContract] 解析模型回复里的协议字段。
 *
 * 规则：
 * - 只解析「首个可见内容标签之前」的头部区域（【旁白】/【台词】/【发言人…】之后一律不当作字段），
 *   防止台词里出现的类似标签文本被误识别。
 * - 标签写在行首或同一行内都可以；值写在同一行，遇下一个「【」或换行结束。
 * - 标签可用中文冒号或英文冒号，也可以不带冒号；值可以为空。
 * - 缺失字段填 [OutputField.defaultValue]（不得编造剧情）；ENUM 非法值回退到默认值。
 * - 同一标签重复出现时取第一次。
 */
object OutputContractParser {

    fun stripFences(raw: String): String =
        raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()

    fun parsePrivate(raw: String): ParsedOutput = parse(OutputContract.PRIVATE, raw)

    fun parseGroup(raw: String): ParsedOutput = parse(OutputContract.GROUP, raw)

    fun parse(contract: OutputContract, raw: String): ParsedOutput {
        val text = stripFences(raw)
        val contentStart = firstContentIndex(contract, text)
        val header = if (contentStart >= 0) text.substring(0, contentStart) else text

        // 先收集所有命中（含标签在文本里的真实下标），按下标排序得到实际出现顺序。
        val hits = mutableListOf<Triple<OutputField, String, Int>>()
        for (field in contract.fields) {
            val hit = captureField(header, field.label) ?: continue
            hits.add(Triple(field, hit.first, hit.second))
        }
        // appearanceOrder = 按标签在文本里的真实下标排序（保留模型实际输出顺序，不重排成契约顺序）。
        hits.sortBy { it.third }
        val appearanceOrder = hits.map { it.first.id }
        val seen = LinkedHashMap<String, String>()
        for ((field, value, _) in hits) {
            if (field.id !in seen) seen[field.id] = value
        }

        val fields = LinkedHashMap<String, String>()
        for (field in contract.fields) {
            val rawValue = seen[field.id]
            fields[field.id] = when {
                field.type == OutputFieldType.MARKER -> ""
                rawValue != null -> normalizeValue(field, rawValue)
                field.legacyOnly -> ""
                else -> field.defaultValue
            }
        }
        val present = appearanceOrder.toSet()
        return ParsedOutput(
            contractId = contract.id,
            fields = fields,
            presentFields = present,
            appearanceOrder = appearanceOrder,
            contentStartIndex = contentStart.takeIf { it >= 0 },
            raw = text,
        )
    }

    private fun normalizeValue(field: OutputField, rawValue: String): String {
        var v = rawValue.trim()
        if (field.type == OutputFieldType.ENUM && v.isNotEmpty() && v !in field.allowedValues) {
            v = field.defaultValue
        }
        if (field.maxChars != null && v.length > field.maxChars) v = v.take(field.maxChars)
        return v
    }

    /** 首个可见内容标签（旁白/台词/发言人…）在文本里的下标；没有返回 -1。 */
    private fun firstContentIndex(contract: OutputContract, text: String): Int {
        var best = -1
        for (label in contract.contentLabels) {
            val re = Regex("【\\s*${Regex.escape(label)}\\s*[：:]?\\s*】")
            val m = re.find(text) ?: continue
            val idx = m.range.first
            if (best < 0 || idx < best) best = idx
        }
        for (prefix in contract.contentLabelPrefixes) {
            val re = Regex("【\\s*${Regex.escape(prefix)}\\s*[：:：]")
            val m = re.find(text) ?: continue
            val idx = m.range.first
            if (best < 0 || idx < best) best = idx
        }
        return best
    }

    /** 在头部区域找 `【label】` 并取值；返回 (值, 标签在 header 里的下标)；找不到返回 null。 */
    private fun captureField(header: String, label: String): Pair<String, Int>? {
        val tagRe = Regex("【\\s*${Regex.escape(label)}\\s*[：:]?\\s*】")
        val m = tagRe.find(header) ?: return null
        var start = m.range.last + 1
        if (start < header.length && (header[start] == '：' || header[start] == ':')) start++
        while (start < header.length && header[start] == ' ') start++
        var end = start
        while (end < header.length && header[end] != '\n' && header[end] != '【') end++
        return header.substring(start, end).trim() to m.range.first
    }
}
