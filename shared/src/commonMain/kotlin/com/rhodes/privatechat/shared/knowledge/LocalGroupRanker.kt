package com.rhodes.privatechat.shared.knowledge

internal expect fun expandChinese(query: String): Map<String, List<String>>

/** Query-local only. Neighbours contribute relevance, never become prompt content. */
internal class LocalGroupRanker(query: String) {
    private val stop = setOf("周末","平时","明年","今年","昨天","晚上","早上","上午","下午","中午","今晚","怎么","如何","什么","这个","那个","哪里","可以","时候","怎样","有没有","为什么","一下","这里","那里","我们","你们","哪些","还是","现在","知道","请问","需要","能不能","最近","能否","多少","几个","哪个","之前","以后","今天","明天","已经","应该","里面","时间","地方")
    private val terms = mutableMapOf<String, Pair<Int,Double>>()
    private val literal = query.recallSuffix(128)
    // Match split compounds within a short window. Ignore question and function characters.
    private val anchors = literal.filter {
        it in '一'..'鿿' && it !in "我你他她它们的了在与和呢吗啊有没不想能可去来过着要需要会能找让请问谁哪怎什为么何时这那里几多大少好很是把到最比还以得一下上个前后从再都给人看帮知道做就用能向处于"
    }.takeLast(24)
    private val prefixes: Map<Char, List<Int>>
    private companion object {
        // Small, inspectable vocabulary for urban life. No book IDs, questions or answers.
        val asciiTerms = Regex("[a-z0-9_]+")
        val concepts = listOf(
            "钱包 皮夹 皮包 钱夹", "摩托 机车 电单车", "自行车 脚踏车 单车",
            "轮渡 渡轮 渡船 客轮 上船", "铁路 列车 火车 地铁 轨道交通",
            "故障 抛锚 坏掉 损坏", "遗失 丢失 弄丢 丢了 失物", "充电 补能 充能",
            "修理 维修 检修 修复", "医生 大夫 医师", "看病 就诊 诊所 门诊",
            "宠物 毛孩子 萌宠", "接种 防疫 疫苗 预防针", "图书馆 借书 还书 续借",
            "拍照 摄影 照相 摄像", "演奏 音乐会 音乐厅 演出", "订购 预订 预约 预定",
            "礼拜天 星期天 周日 星期日", "营业 开门 开放时间", "歇业 打烊 停业 关门",
            "餐馆 饭馆 餐厅 饭店", "住宿 旅馆 宾馆 旅店 酒店", "吃饭 用餐 就餐",
            "影院 电影院 影城", "录像带 录影带 影带", "兼职 打零工 打工",
            "委托 任务 差事", "报酬 酬金 奖金", "联络 联系 通讯", "商店 店铺 商铺",
            "快递 包裹 快件", "折扣 打折 优惠", "警察 警员 治安官", "出租车 的士 计程车"
        ).map { it.split(' ') }
    }
    init {
        val text = literal.lowercase()
        val expanded = expandChinese(text)
        fun put(word: String, id: Int, weight: Double) {
            if (word.length !in 2..12 || word in stop || !word.all { it.isLetterOrDigit() }) return
            if ((terms[word]?.second ?: 0.0) < weight) terms[word] = id to weight
        }
        expanded.entries.forEachIndexed { id, (word, neighbours) ->
            if (word !in stop) {
                put(word,id,2.0)
                neighbours.forEachIndexed { i, other -> put(other,id,1.25 / (1 + i * 0.045)) }
            }
        }
        text.windowed(2).forEachIndexed { i, gram ->
            // Chinese bigrams can be words. Substrings of an ASCII identifier cannot.
            if (text.recallTermHasBoundaries(i, gram.length)) put(gram, expanded.size+i, 1.5)
        }
        asciiTerms.findAll(text).forEach { term -> put(term.value, expanded.size + term.range.first, 2.0) }
        concepts.forEachIndexed { id, cluster ->
            if (cluster.any { it in text }) cluster.forEach { put(it,-id-1,1.35) }
        }
        prefixes = terms.keys.groupBy { it.first() }.mapValues { (_,keys) -> keys.map { it.length }.distinct() }
    }

    data class Match(val score: Double, val excerpt: String)

    fun rank(body: String): Match {
        // Repeated book titles are metadata, not evidence that an excerpt answers the question.
        val excerpt = if (body.startsWith("知识库：")) body.substringAfter('\n', "") else body
        val bounded = excerpt.recallPrefix(1120)
        if (bounded.length <= 640) return Match(scoreWindow(bounded.lowercase()), bodyText(bounded))
        // Imported chunks can be 1,000 characters; check the trailing evidence
        // and use the matching excerpt as the start of the prompt reference.
        fun window(start: Int): Match {
            var offset = start
            if (offset > 0 && bounded[offset - 1].isRecallIdentifierChar()) {
                while (offset < bounded.length && bounded[offset].isRecallIdentifierChar()) offset++
            }
            val text = bounded.substring(offset).recallPrefix(640).trim()
            return Match(scoreWindow(text.lowercase()), bodyText(text))
        }
        val head = window(0)
        val tail = window(bounded.length - 640)
        return if (tail.score > head.score) tail else head
    }

    fun score(body: String): Double = rank(body).score

    private fun bodyText(text: String) = text.substringAfter("正文：", text).trim()

    private fun scoreWindow(text: String): Double {
        val best = mutableMapOf<Int,Double>()
        for (i in text.indices) for (size in prefixes[text[i]].orEmpty()) {
            if (i+size > text.length || !text.recallTermHasBoundaries(i,size)) continue
            val (id,weight) = terms[text.substring(i,i+size)] ?: continue
            if (weight > (best[id] ?: 0.0)) best[id] = weight
        }
        val weights = best.values.sortedDescending()
        if ((weights.isEmpty() || weights.first() < 1.3) && anchors.length >= 2) {
            // Two different anchors in the same order, close in both question and answer.
            var strongest = 0.0
            for (i in text.indices) {
                val first = anchors.indexOf(text[i])
                if (first < 0) continue
                for (j in i+1..minOf(i+6,text.lastIndex)) {
                    if (text[i] == text[j]) continue
                    val second = anchors.indexOf(text[j],first+1)
                    if (second <= first || second-first > 6) continue
                    if (j == i + 1 && text.substring(i,j+1) !in literal) continue
                    if (text.substring(i,j+1).any { !it.isLetterOrDigit() }) continue
                    val distance = j-i + second-first
                    if (distance <= 8) strongest = maxOf(strongest, 1.2 - distance * 0.05)
                }
            }
            if (strongest > 0) return (strongest + (weights.firstOrNull() ?: 0.0) * 0.35) / (1 + text.length / 400.0)
        }
        if (weights.isEmpty() || (weights.size == 1 && weights.first() < 1.3)) return 0.0
        return weights.take(5).sum() / (1.0 + text.length / 400.0)
    }
}

// A size limit must not turn part of an ASCII identifier into a complete term.
internal fun String.recallSuffix(limit: Int): String {
    var start = (length - limit).coerceAtLeast(0)
    if (start > 0 && this[start - 1].isRecallIdentifierChar()) {
        while (start < length && this[start].isRecallIdentifierChar()) start++
    }
    return substring(start)
}

internal fun String.recallPrefix(limit: Int): String {
    var end = length.coerceAtMost(limit)
    if (end < length && this[end].isRecallIdentifierChar()) {
        while (end > 0 && this[end - 1].isRecallIdentifierChar()) end--
    }
    return substring(0, end)
}
