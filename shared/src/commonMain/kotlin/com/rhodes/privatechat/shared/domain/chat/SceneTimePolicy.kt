package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.PrivateTurnState

/** 剧情时间与现实时间的最小边界。 */
internal object SceneTimePolicy {
    /**
     * 只接受能证明“现在就把剧情往前推”的句式。
     *
     * 现实时间和剧情时间解耦的关键不是把所有时间词都忽略，而是拒绝把
     * 计划、假设、提问、转述和否定当成已经发生的转场。这里故意使用本地
     * 规则，避免为每轮对话增加一次模型调用。
     */
    private val explicitAdvance = listOf(
        Regex("(?:现在|此刻|那就|好[，,]?那就)?(?:进入|到了|到达|来到|回到|开始进入|切到|转到)(?:了)?[^，。！？!?]{0,20}(?:第二天|第三天|次日|下一天|明天|早晨|早上|上午|中午|下午|傍晚|晚上|深夜|午夜)"),
        Regex("(?:现在|此刻|那就|好[，,]?那就)?(?:第二天|第三天|次日|下一天)(?:的)?(?:清晨|早晨|早上|上午|中午|下午|傍晚|晚上|深夜|午夜)?"),
        Regex("(?:现在是|已经是|时间来到|剧情时间来到)(?:了)?[^，。！？!?]{0,20}(?:第二天|第三天|次日|下一天|明天|清晨|早晨|早上|上午|中午|下午|傍晚|晚上|深夜|午夜)"),
        Regex("(?:天亮了?|天已经亮了|天黑了?|夜深了?)"),
        Regex("(?:过了|经过|跳过|快进)(?:了)?[^，。！？!?]{0,20}(?:分钟|小时|一会儿|一阵子|一段时间|几天|数天|一夜)"),
        Regex("(?:让时间|把时间|将剧情时间)(?:推进|跳到|快进|移到)[^，。！？!?]{0,24}"),
    )

    private val sceneMarkers = listOf(
        Regex("(?:第二天|第三天|次日|下一天|明天)(?:的)?(?:清晨|早晨|早上|上午|中午|下午|傍晚|晚上|深夜|午夜)?"),
        Regex("(?:清晨|早晨|早上|上午|中午|下午|傍晚|晚上|深夜|午夜)"),
        Regex("(?:天亮了?|天已经亮了|天黑了?|夜深了?)"),
    )

    /** 这些词把后面的时间词降级为计划、假设、提问或转述。 */
    private val nonOccurrencePrefixes = listOf(
        "如果", "假如", "要是", "等到", "等我们", "等你", "等他", "等她",
        "计划", "准备", "打算", "希望", "想在", "想等", "以后", "下次",
        "明天再", "明早再", "改天再", "是不是", "是否", "会不会", "难道",
        "别", "不要", "不用", "没必要", "不想", "不愿", "不会", "不能", "不必", "不是", "还没", "尚未",
    )

    private val reportedPrefixes = listOf("他说", "她说", "你说", "听说", "有人说", "消息说")

    data class Resolution(val sceneTime: String, val basis: String, val advanced: Boolean)

    fun resolve(previous: PrivateTurnState?, userText: String, mode: String = "director"): Resolution {
        val prior = previous?.sceneTime?.trim().orEmpty().ifBlank { "未确认" }
        val priorBasis = previous?.sceneTimeBasis?.trim().orEmpty().ifBlank { "未确认" }
        if (mode != "offline" && mode != "director") {
            return Resolution(prior, priorBasis, false)
        }
        val evidence = userText.trim().replace(Regex("\\s+"), " ")
            .split(Regex("[。！？!?；;\\n]+"))
            .asSequence()
            .map(String::trim)
            .filter(String::isNotBlank)
            .mapNotNull(::explicitEvidence)
            .firstOrNull()
        return if (evidence != null) Resolution(evidence, "用户明确推进剧情时间", true)
        else Resolution(prior, priorBasis, false)
    }

    private fun explicitEvidence(sentence: String): String? {
        val text = sentence.trim().trimStart('，', ',', '、', '：', ':')
        if (text.isBlank()) return null
        if (nonOccurrencePrefixes.any { text.startsWith(it) }) return null
        if (reportedPrefixes.any { text.startsWith(it) }) return null
        if (text.contains("问：") || text.contains("问道") || text.contains("提到")) return null
        // “明天早晨吗”“是不是第二天”是提问，不是场景切换。
        if (text.endsWith("吗") || text.endsWith("呢") || text.contains("是否") || text.contains("是不是")) return null

        val match = explicitAdvance.firstNotNullOfOrNull { it.find(text) } ?: return null
        val matchStart = match.range.first
        val before = text.substring(0, matchStart)
        if (nonOccurrencePrefixes.any { before.endsWith(it) }) return null
        if (reportedPrefixes.any { before.endsWith(it) }) return null

        // “明天再继续”“想在晚上见面”已由前缀规则覆盖；这层处理句中转述/条件从句。
        val blocked = listOf("如果", "假如", "要是", "等到", "除非", "希望", "计划", "准备", "打算", "想在")
        if (blocked.any { before.contains(it) }) return null

        // “我还没进入第二天”“不想跳过两小时”等否定表达必须保持原场景。
        if (listOf("还没", "尚未", "不想", "不愿", "不会", "不能", "不必", "不是", "未进入")
                .any { before.contains(it) }) return null

        // 状态里只保存可复用的时间短语，不把整段用户叙述写入下一轮 prompt。
        val marker = sceneMarkers.firstNotNullOfOrNull { it.find(text, match.range.first) }
        if (marker != null && marker.range.first >= match.range.first) {
            return marker.value.removeSuffix("了").ifBlank { marker.value }
        }
        return match.value
            .replace(Regex("^(?:现在|此刻|那就|好[，,]?那就)"), "")
            .trim()
            .take(40)
            .ifBlank { null }
    }

    fun promptContext(state: PrivateTurnState?, mode: String, realTime: String): String {
        if (mode != "offline" && mode != "director") {
            return "现实消息时间：$realTime\n当前为线上私聊；现实消息时间仅用于消息记录，不构成剧情时间。"
        }
        val scene = state?.sceneTime?.trim().orEmpty().ifBlank { "未确认" }
        return buildString {
            appendLine("现实时间（仅元数据）：$realTime")
            appendLine("当前剧情时间：$scene")
            append("剧情时间规则：现实消息发送时间、退出应用、锁屏、设备重启、跨日和长时间未使用，都不等于剧情时间推进。")
            append("除非用户明确要求推进/跳过时间，或当前剧情内容已经明确完成自然转场，否则沿用上一条已确认的剧情时间和场景；")
            append("不得因为现实时间变了就补写睡觉、起床、离开、完成活动或进入第二天等未发生事件。")
        }
    }
}
