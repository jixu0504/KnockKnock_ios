package com.rhodes.privatechat.shared.knowledge

/** Read-only dictionary. No user data in the index, no remote embedding and no chat history cache. */
internal class PrivateGlossary private constructor(internal val entries: List<Entry>) {
    data class Entry(val id: String, val name: String, val aliases: List<String>, val description: String)

    private val terms = buildMap<String, Entry> {
        for (entry in this@PrivateGlossary.entries) for (word in entry.aliases + entry.name) {
            val key = normalize(word)
            require(key.length >= 2 && put(key, entry) == null) { "Invalid or ambiguous glossary term" }
        }
    }

    private data class Match(val offset: Int, val term: String, val entry: Entry)

    // Only explicit, short follow-ups may reuse a previous user turn. Never search an assistant reply.
    internal fun recall(current: String, previousUser: String = ""): List<Entry> {
        val now = normalize(current)
        if (now.isBlank() || excluded.containsMatchIn(now)) return emptyList()
        val follow = followUp.matches(now)
        val query = if (follow) normalize(previousUser) else now
        if (query.isEmpty() || excluded.containsMatchIn(query)) return emptyList()
        val explicit = topic.containsMatchIn(query)
        val asking = definition.containsMatchIn(query)
        val hits = mutableListOf<Match>()
        for ((term, entry) in terms) {
            val start = findTerm(query, term)
            if (start < 0) continue
            if (!explicit && term in everyday && !directQuestion(query, start, term)) continue
            if (!explicit && (term in ambiguous || (!asking && query != term && term !in direct && !term.endsWith("吻") && !term.endsWith("体位")))) continue
            hits += Match(start, term, entry)
        }
        // Prefer the most specific phrase, e.g. reverse cowgirl over cowgirl, even inside a sentence.
        val selected = mutableListOf<Match>()
        for (hit in hits.sortedByDescending { it.term.length }) {
            if (selected.any { it.entry == hit.entry ||
                    (it.offset < hit.offset + hit.term.length && hit.offset < it.offset + it.term.length) }) continue
            selected += hit
            if (selected.size == 3) break
        }
        return selected.sortedBy { it.offset }.map { it.entry }
    }

    fun reference(current: String, previousUser: String): String {
        val blocks = recall(current, previousUser).map {
            KnowledgeBaseRecallPolicy.escapeReferenceText("- ${it.name} · ${it.aliases.joinToString("、")}。 ${it.description}")
        }
        return if (blocks.isEmpty()) "" else KnowledgeBaseRecallPolicy.wrapReference(
            listOf("成年伴侣术语，仅解释含义，不代表任何人的意愿、偏好或共同经历。") + blocks
        )
    }

    companion object {
        private val whitespace = Regex("\\s+")
        private fun normalize(text: String) = text.takeLast(1500).trim().lowercase().replace('－', '-')
            .replace('‑', '-').replace(whitespace, " ")
        private fun Char.latinOrDigit() = this in 'a'..'z' || this in '0'..'9'
        private fun findTerm(text: String, term: String): Int {
            var offset = text.indexOf(term)
            while (offset >= 0) {
                val left = term.first().latinOrDigit() && text.getOrNull(offset - 1)?.latinOrDigit() == true
                val right = term.last().latinOrDigit() && text.getOrNull(offset + term.length)?.latinOrDigit() == true
                if (!left && !right) return offset
                offset = text.indexOf(term, offset + 1)
            }
            return -1
        }
        private fun directQuestion(query: String, start: Int, term: String): Boolean {
            val before = query.substring(0, start).trimEnd()
            val after = query.substring(start + term.length).trimStart()
            return (before.isEmpty() && definition.find(after)?.range?.first == 0) ||
                (definition.containsMatchIn(before) && after.trim('？', '?', '。').isEmpty())
        }
        private val everyday = setOf("拉手", "吹箫", "站立式", "莲花式", "轻啄", "角色扮演",
            "亲脸", "敬称", "声音辨识", "眼神提示", "横坐", "打屁股", "揉肩",
            "感官体验", "奖励游戏", "角色切换", "请求许可", "赞许", "握手相伴", "仪式与规矩")
        private val followUp = Regex("(?:那|所以)?(?:这个|那个|刚才那个|刚才的词|这个词|它)(?:具体)?(?:是什么意思|什么意思|怎么理解|指什么|是什么)[？?。]*")
        private val excluded = Regex("未成年|未满十八|未满18|小学生|初中生|不要再|别再|别聊|不想聊|不要解释|乐器|笛子|瑜伽|游泳|任天堂|游戏机|编程|球赛|公交车|车票|便当店")
        private val topic = Regex("亲密关系|亲密行为|亲密互动|伴侣之间|情侣之间|接吻|亲吻|吻法|性行为|性生活|性交|性姿势|体位|调情|情趣|床笫|主从关系|bdsm")
        private val definition = Regex("什么意[思义]|是什么|什么叫|什么是|指什么|怎么理解|解释|区别|含义|哪种|哪一种|怎么叫|怎么称呼|具体指|科普|介绍一下|的意思|what (is|does)|mean(s|ing)?\\b")
        private val ambiguous = setOf("cat", "switch", "switching", "top", "bottom", "scene", "protocol",
            "rp", "69", "sub", "dom", "眼罩", "表扬", "场次", "仪式感")
        private val direct = setOf("法式接吻", "勺式", "六九式", "反向骑乘位", "传教士式", "正向骑乘位",
            "女上位", "上位骑乘", "后入式", "french kiss", "butterfly kiss", "reverse cowgirl")

        fun parse(tsv: String): PrivateGlossary {
            val lines = tsv.trim().lines()
            require(lines.first() == "id\tname\taliases\tdescription")
            val id = Regex("[A-Z][0-9]{2}")
            val rows = lines.drop(1).map { line ->
                val cols = line.split('\t')
                require(cols.size == 4 && cols.none { it.isBlank() } && line.length <= 320 && id.matches(cols[0]))
                Entry(cols[0], cols[1], cols[2].split('、'), cols[3])
            }
            require(rows.isNotEmpty() && rows.distinctBy { it.id }.size == rows.size)
            return PrivateGlossary(rows)
        }
    }
}
