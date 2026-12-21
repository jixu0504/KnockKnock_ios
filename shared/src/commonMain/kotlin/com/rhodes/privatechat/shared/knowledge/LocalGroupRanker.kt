package com.rhodes.privatechat.shared.knowledge

internal expect fun expandChinese(query: String): Map<String, List<String>>

/** Query-local only. Neighbours contribute relevance, never become prompt content. */
internal class LocalGroupRanker(query: String) {
    private val stop = setOf("怎么","如何","什么","这个","那个","哪里","可以","时候","怎样","有没有","为什么","一下","这里","那里","我们","你们","哪些","还是","现在","知道","请问","需要","能不能","最近","能否","多少","几个","哪个","之前","以后","今天","明天","已经","应该","里面","时间","地方")
    private val terms = mutableMapOf<String, Pair<Int,Double>>()
    private val prefixes: Map<Char, List<Int>>
    private companion object {
        // Small, inspectable vocabulary for urban life. No book IDs, questions or answers.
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
        val text = query.takeLast(128).lowercase()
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
        text.windowed(2).forEachIndexed { i, gram -> put(gram, expanded.size+i, 1.5) }
        concepts.forEachIndexed { id, cluster ->
            if (cluster.any { it in text }) cluster.forEach { put(it,-id-1,1.35) }
        }
        prefixes = terms.keys.groupBy { it.first() }.mapValues { (_,keys) -> keys.map { it.length }.distinct() }
    }

    fun score(body: String): Double {
        val text = body.take(640).lowercase()
        val best = mutableMapOf<Int,Double>()
        for (i in text.indices) for (size in prefixes[text[i]].orEmpty()) {
            if (i+size > text.length) continue
            val (id,weight) = terms[text.substring(i,i+size)] ?: continue
            if (weight > (best[id] ?: 0.0)) best[id] = weight
        }
        val weights = best.values.sortedDescending()
        if (weights.isEmpty() || (weights.size == 1 && weights.first() < 1.3)) return 0.0
        return weights.take(5).sum() / (1.0 + text.length / 400.0)
    }
}
