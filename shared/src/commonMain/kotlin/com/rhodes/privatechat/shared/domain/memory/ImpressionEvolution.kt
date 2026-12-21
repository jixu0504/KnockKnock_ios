package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile

/** A reversible view over live evidence. No generated assertion is stored as a new fact. */
internal object ImpressionEvolution {
    const val DAY = 86_400_000L
    data class Observation(val source: String, val at: Long, val topic: String)
    data class Reading(val text: String, val stage: String, val confidence: Double, val days: Int) {
        val label get() = if (days == 0) "旧印象 · 近 90 天没有新依据" else "$stage · $days 天有记录"
    }

    fun read(key: String, observations: List<Observation>, now: Long,
             profile: CharacterDefinitionProfile? = null, conflict: Boolean = false, aggregateEvidence: String? = null,
             contrary: List<Long> = emptyList(), protected: Boolean = false): Reading? {
        val fact = MemoryParseRules.parseTopicKey(key) ?: return null
        if (fact.subject.lowercase() !in setOf("用户","user","你","绳匠") || (fact.polarity != "positive" && !(fact.predicate == "dislike" && fact.polarity == "negative"))) return null
        // Do not remove qualifiers such as “不加糖”, or infer a specific preference from a bucket.
        val value = key.substringAfter('|').substringAfter('|').trim()
        if ('|' in value || value.length !in 1..48 ||
            value.any { it in "\r\n【】<>{}" }) return null
        val grouped = value == "汇总"
        if (grouped && (aggregateEvidence.isNullOrBlank() || aggregateEvidence == ImpressionNarrative.unavailable)) return null
        val phrase = when (fact.predicate) {
            "prefer" -> "喜欢$value"
            "dislike" -> "不喜欢$value"
            "study" -> "在学$value"
            "plan" -> "打算$value"
            "promise" -> "答应过「$value」"
            else -> return null
        }
        // Dedup before applying windows so reprocessing old events cannot renew an impression.
        val records = observations.filter { it.topic == key && it.at in 1..now && it.source.isNotBlank() }
            .sortedBy { it.at }.distinctBy { it.source }
        val last = records.lastOrNull()?.at ?: return null
        val recent = records.filter { now - it.at < 90 * DAY }
        val days = recent.map { it.at / DAY }.distinct().size
        fun level(id: String) = profile?.coreTraits?.firstOrNull { it.id == id }?.level
            ?: profile?.socialTraits?.firstOrNull { it.id == id }?.level ?: 0.5
        val guarded = level("reserve") >= 0.7
        val warm = level("warmth") >= 0.7 && !guarded
        if (grouped) {
            // The records may describe different objects. Only the topic can recur.
            val topic = when (fact.predicate) {
                "prefer" -> "你的喜好"
                "dislike" -> "你不喜欢的事"
                "study" -> "你在学的东西"
                "promise" -> "你提过的承诺"
                else -> "你的打算"
            }
            if (recent.isEmpty()) return Reading("关于$topic，我只记得以前的事。", "旧印象", 0.1, 0)
            if (now - last >= 60 * DAY) return Reading("关于$topic，我不确定现在有没有变化。", "近况待确认", 0.3, days)
            if (days < 2 || last - recent.first().at < DAY) return null
            val thought = when {
                guarded -> "这些话得分开看，我不想替你下结论。"
                warm -> "下次聊起来，我想听听你现在的想法。"
                else -> "我还得看当时的情况。"
            }
            return Reading("几次聊到$topic，$thought\n$aggregateEvidence", "反复聊到的话题", 0.5, days)
        }
        if (recent.isEmpty()) return Reading("我记得你以前提过自己$phrase。现在还这样吗？", "旧印象", 0.1, 0)
        if (protected) return Reading("关于「$value」，我会以你确认过的说法为准。", "以人工确认为准", 0.1, days)
        val opposite = contrary.filter { it in 1..now && now - it < 90 * DAY }
        if (opposite.isNotEmpty()) {
            val cutoff = opposite.max()
            fun sustained(times: List<Long>) = times.size >= 2 && times.max() - times.min() >= DAY
            if (sustained(opposite.filter { it > last }))
                return Reading("以前你提过自己$phrase，后来有了不同的说法。", "已发生变化", 0.15, days)
            val newer = recent.filter { it.at > cutoff }
            if (sustained(newer.map { it.at }) && now - last < 60 * DAY)
                return Reading("听你最近几次说起，感觉你现在$phrase。我会先问问你，不按以前的想法来。", "近期变化", 0.6, newer.map { it.at / DAY }.distinct().size)
        }
        if (conflict || opposite.isNotEmpty()) return Reading("关于「$value」，我听过不同的说法。还是先问问你现在怎么想。", "有待确认", 0.25, days)
        if (now - last >= 60 * DAY) {
            return Reading("以前我记得你$phrase。过了这么久，不知道现在还是不是这样。", "近况待确认", 0.35, days)
        }
        if (days < 2 || last - recent.first().at < DAY)
            return Reading("印象里，你好像$phrase。", "初步印象", 0.5, days)
        val lasting = days >= 3 && last - recent.first().at >= 7 * DAY
        val stage = if (lasting) "长期观察" else "最近留意到"
        val opening = if (lasting) "这段时间我慢慢发现，你" else "我留意到，你最近好几次提到自己"
        val thought = when {
            fact.predicate == "promise" -> if (guarded) "我还不知道后来的结果，不想用这件事评价你。" else "我有点在意后来的进展，但不想让问候听起来像催促。"
            lasting && fact.predicate == "study" -> "我猜你挺愿意在这件事上花心思。下次先听听你的进展。"
            lasting && fact.predicate == "plan" -> "这件事似乎对你挺重要。我想先问问你需不需要帮忙。"
            lasting && fact.predicate == "dislike" -> "这可能是你在意的界限，我会尊重你的选择。"
            guarded -> "不过，我不想替你下结论。"
            !warm -> ""
            fact.predicate == "prefer" -> "下次聊到这个，我想听听你最喜欢它哪一点。"
            fact.predicate == "dislike" -> "我会记着，尽量不勉强你。"
            fact.predicate == "study" -> "我有点好奇，你学得怎么样了。"
            else -> "如果你愿意，我想听听你的打算。"
        }
        return Reading("$opening$phrase。$thought", stage, if (lasting) 0.85 else 0.65, days)
    }
}
