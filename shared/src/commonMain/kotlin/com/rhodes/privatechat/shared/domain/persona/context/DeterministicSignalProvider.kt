package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorSignal
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalSources
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes

/**
 * 正式版 V2：无模型调用的确定性关键词信号（本地规则信号，source=rule）。
 *
 * 仅扫描用户本轮文本的短关键词，输出受约束的 BehaviorSignal（type 白名单、confidence 0.7~0.8、
 * 无参数、source=rule），交给既有的 BehaviorSignalGate / 规则层产出情绪与行为变化；
 * 不会连接网络、不会把用户文本传出本机，也不会让任何信号直接写状态（仍经 StateUpdater/Repository）。
 * 未匹配任何关键词时返回空列表（按普通对话处理，只走基础对话消耗）。
 */
class DeterministicSignalProvider : PersonaSignalProvider {
    override suspend fun signals(event: PersonaTurnEvent): List<BehaviorSignal> {
        if (event.phase != DecisionPhase.PRE) return emptyList()
        val text = event.userText.trim()
        if (text.isEmpty()) return emptyList()
        val lower = text.lowercase()
        val ordered = listOf(
            SignalTypes.USER_INSULT to (listOf("滚", "傻逼", "笨蛋", "闭嘴", "讨厌你", "废物", "去死", "烦死了") to 0.8),
            SignalTypes.USER_APOLOGY to (listOf("对不起", "抱歉", "我错了", "sorry") to 0.8),
            SignalTypes.USER_AFFECTION to (listOf("喜欢你", "爱你", "想你", "抱抱", "亲亲", "么么", "最好了") to 0.8),
            SignalTypes.USER_GRATITUDE to (listOf("谢谢", "感谢", "多谢", "thanks", "thank you") to 0.8),
            SignalTypes.USER_DISTRESS to (listOf("难过", "伤心", "想哭", "难受", "压力大", "焦虑", "痛苦", "好累") to 0.7),
            SignalTypes.USER_PLAYFUL to (listOf("哈哈", "嘻嘻", "开玩笑", "逗你", "嘿嘿", "😂", "lol") to 0.7),
        )
        val out = ArrayList<BehaviorSignal>()
        for ((type, rule) in ordered) {
            val (keywords, confidence) = rule
            if (keywords.any { keyword -> matches(lower, keyword) }) {
                out.add(
                    BehaviorSignal(
                        type = type,
                        confidence = confidence,
                        source = SignalSources.RULE,
                        params = emptyMap(),
                        issuedAtMs = event.nowMs,
                        validUntilMs = null,
                    )
                )
            }
        }
        return out.take(4)
    }

    private fun matches(text: String, word: String): Boolean {
        var start = 0
        while (start < text.length) {
            val at = text.indexOf(word, start)
            if (at < 0) return false
            start = at + word.length
            if (word.first() in 'a'..'z' &&
                (text.getOrNull(at - 1)?.let { it in 'a'..'z' } == true || text.getOrNull(start)?.let { it in 'a'..'z' } == true)) continue
            if (word == "滚" && (text.getOrNull(start)?.let { it in "动烫筒轮雪球水" } == true ||
                    text.getOrNull(at - 1)?.let { it in "翻摇打" } == true)) continue
            if (!negated.containsMatchIn(text.substring(maxOf(0, at - 8), at))) return true
        }
        return false
    }

    private val negated = Regex("(?:不|没|没有|并非|不是|从未|别|不要|不会|不能|not |never )(?:再|真的|很|那么|会|想|说|觉得|一点也)?$")
}
