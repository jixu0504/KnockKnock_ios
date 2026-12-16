package com.rhodes.privatechat.shared.domain.persona

/**
 * 0.7.1 人格系统 · **本地情绪触发判断**（纯规则、离线、不调模型）。
 *
 * 用户消息一进来（还没发给模型）先判一次：这句话会让她不高兴（冒犯/贬低/威胁），还是在哄她（道歉/亲近）。
 * 结果有两个用途：
 *  1. 直接喂 [MoodStateMachine.applyReport]（本地判定，不依赖模型自报的【情绪】行）；
 *  2. 在 system 里多一句【本轮情绪触发】，明示模型这轮该往哪个方向演。
 *
 * 返回 null = 没检测到明显信号（普通对话不动现有情绪）。
 */
data class MoodImpulse(
    val intensity: Int,
    val cause: String = "",
    val tab: Boolean = false,
    val kind: Kind = Kind.HOSTILE,
) {
    enum class Kind { HOSTILE, SOOTHING }
}

object UserEmotionTrigger {

    /** 冒犯/贬低/威胁：词 → 权重。命中取权重之和（上限 9），至少 3（进「不悦」档门槛）。 */
    private val hostile: List<Pair<String, Int>> = listOf(
        "没用" to 3, "没什么用" to 3, "废物" to 4, "垃圾" to 4, "恶心" to 4, "滚" to 4, "闭嘴" to 4,
        "讨厌你" to 4, "烦死" to 3, "去死" to 5, "白痴" to 4, "蠢" to 3, "傻" to 3,
        "啰嗦" to 2, "烦人" to 3, "假惺惺" to 3, "装什么" to 3, "你懂什么" to 3,
        "没人" to 2, "靠我" to 2, "养你" to 2,
        "分手" to 3, "删了你" to 3, "拉黑" to 3, "再也不理" to 3, "不想看见你" to 3,
    )

    /** 道歉 / 示好：命中则给一个「降档」的低强度信号（intensity=2）。 */
    private val soothing: List<String> = listOf(
        "对不起", "抱歉", "我错了", "不是真心", "别生气", "别往心里去", "是我不对", "是我不好",
        "喜欢你", "爱你", "很重要", "陪着你", "不走", "抱抱", "抱你", "别难过",
    )

    fun judge(userText: String?): MoodImpulse? {
        val text = userText?.trim().orEmpty()
        if (text.isEmpty()) return null

        val hits = hostile.filter { text.contains(it.first) }
        if (hits.isNotEmpty()) {
            var score = hits.sumOf { it.second }.coerceAtMost(MoodRules.MAX_INTENSITY)
            val bangs = text.count { it == '!' || it == '！' }
            if (bangs >= 2) score = (score + 1).coerceAtMost(MoodRules.MAX_INTENSITY)
            score = score.coerceAtLeast(3)
            val strongest = hits.maxByOrNull { it.second }!!.first
            return MoodImpulse(
                intensity = score,
                cause = "被说「$strongest」".take(15),
                tab = score >= 4,
                kind = MoodImpulse.Kind.HOSTILE,
            )
        }
        if (soothing.any { text.contains(it) }) {
            return MoodImpulse(intensity = 2, cause = "对方道歉/示好", tab = false, kind = MoodImpulse.Kind.SOOTHING)
        }
        return null
    }

    /** 给 system 用的一句「本轮情绪触发」提示（空提示返回 ""）。 */
    fun promptHint(impulse: MoodImpulse?): String {
        if (impulse == null) return ""
        return when (impulse.kind) {
            MoodImpulse.Kind.HOSTILE ->
                "【本轮情绪触发】用户这句话是冲着伤人的（${impulse.cause}）：她这轮应当真的不高兴——句子变短、可以不客气、可以顶回去，" +
                    "不要笑着接住，也不要嘴上说“没事”。"
            MoodImpulse.Kind.SOOTHING ->
                "【本轮情绪触发】用户在道歉或示好（${impulse.cause}）：她可以软下来一点（缓和），但不必立刻完全原谅、不用马上翻篇。"
        }
    }
}
