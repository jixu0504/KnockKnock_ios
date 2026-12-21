package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 主动消息的**纯函数**提示词构造器（H4-A1）。
 *
 * 只负责把「角色 + 最近对话 + 记忆 + 关系」拼成一组 system/user 消息，
 * 不做 IO、不读设置、不调模型，因此可在 commonTest 里直接断言提示词内容。
 *
 * 红线（对应计划书 §3.3）：
 * - 生成内容必须是**角色本人**临时想起对方才发的，不能暴露背后有调度/程序在发起；
 * - 因此提示词里刻意不出现任何与「被安排 / 被提醒 / 由程序发起」相关的字眼（测试会断言）。
 * - 输出为 `OfflineModeResponse` 的 JSON 段结构（`segments`），只含一段 `dialogue`。
 */
object ProactiveMessageComposer {

    /** 送入提示词的最近消息条数上限。 */
    const val MAX_RECENT_MESSAGES = 6

    const val KIND_PRIVATE = "private"
    const val KIND_FOLLOW_UP = "follow_up"

    data class Input(
        val operator: Operator,
        /** 最近若干条消息（时间正序；内部只取最后 [MAX_RECENT_MESSAGES] 条）。 */
        val recentMessages: List<ChatMessage> = emptyList(),
        val shortTermSummary: String? = null,
        val longTermImpression: String? = null,
        val relationshipLabel: String = "",
        val userName: String = "绳匠",
        val nowLabel: String = "",
        val kind: String = KIND_PRIVATE,
        /** 补一句时，角色上一条已发出的台词（避免复读）。 */
        val previousProactiveText: String = "",
        /** 文风键：A/B/C（见 AutoContentStyles.Proactive*）。 */
        val styleKey: String = "A",
        val soloActivity: String? = null,
    )

    data class Prompt(val system: String, val user: String) {
        fun asMessages(): List<Pair<String, String>> = listOf("system" to system, "user" to user)
    }

    fun compose(input: Input, plfSuffix: String = ""): Prompt {
        val op = input.operator
        val name = op.name.ifBlank { "干员" }
        val title = op.title.trim().let { if (it.isBlank()) "" else "（$it）" }
        val persona = op.privatePrompt.ifBlank { op.description }.ifBlank { "话不多，但对熟人很自然。" }
        val relationship = input.relationshipLabel.ifBlank { op.userRelation.ifBlank { "还不太熟" } }

        val system = buildString {
            appendLine("你现在就是${name}${title}本人，正在用自己的手机和${input.userName}私聊。")
            appendLine("你不是客服、不是助手，也不是在完成什么任务；你只是在想起对方之后，顺手发一条自己的消息。")
            appendLine()
            appendLine("【说话方式】")
            appendLine("- 用${name}的口吻说话，贴合下面的性格设定，可以有自己的情绪、喜好和小脾气。")
            appendLine("- 可以提到你眼下正在做的事、刚冒出来的念头，或你们之前聊过的一件小事。")
            appendLine("- 只写一到两句话，口语、自然、有画面感，不写长篇大论。")
            appendLine("- 不要解释你为什么会在这个时候开口，也不要让人看出这条消息是被安排或被提醒之后发出的。")
            appendLine("- 不要自称助手、机器人或提示音，也不要为打扰道歉。")
            appendLine("- 不要重复你上一条已经说过的话。")
            appendLine("- 不要求有趣、不设计包袱、不升华；可以只是随口一句甚至没什么信息量。")
            appendLine("- 不编造数字、称呼、共同经历与消费记录；没有依据就不写。")
            appendLine("- 不强行使用网络流行语。")
            appendLine()
            appendLine("【${name}的性格与人设】")
            appendLine(persona)
            appendLine()
            appendLine("【你和${input.userName}的关系】")
            appendLine("$relationship（好感度 ${op.intimacy}）")
            appendLine()
            appendLine(com.rhodes.privatechat.shared.prompt.AutoContentStyles.proactiveBlock(input.styleKey))
            appendLine()
            appendLine(com.rhodes.privatechat.shared.prompt.AutoContentStyles.personaVoice(name, persona))
            // PLF（运行时追加，不进模板）：开关关闭时 plfSuffix 为空串 → system 逐字节不变。
            if (plfSuffix.isNotBlank()) {
                appendLine()
                appendLine(plfSuffix)
            }
        }.trimEnd()

        val historyLines = input.recentMessages
            .filter { it.type != "system" }
            .takeLast(MAX_RECENT_MESSAGES)
            .mapNotNull { message ->
                val text = visibleText(message.content).trim()
                if (text.isBlank()) null else {
                    val speaker = if (message.isMe) input.userName else name
                    "$speaker：$text"
                }
            }
            .joinToString("\n")
            .ifBlank { "（你们还没怎么聊过，可以从你此刻在做的事聊起）" }

        val memoryBlock = buildString {
            val summary = input.shortTermSummary?.trim().orEmpty()
            val impression = input.longTermImpression?.trim().orEmpty()
            if (summary.isNotBlank()) appendLine("最近的印象：$summary")
            if (impression.isNotBlank()) appendLine("你对${input.userName}的长期印象：$impression")
            if (summary.isBlank() && impression.isBlank()) append("（暂时没有更多记忆，按当下心情自然开口即可）")
        }.trim()

        val user = buildString {
            appendLine("【你们最近的聊天】")
            appendLine(historyLines)
            appendLine()
            appendLine("【你还记得的事】")
            appendLine(memoryBlock)
            if (input.kind == KIND_PRIVATE && !input.soloActivity.isNullOrBlank()) {
                appendLine("【自己刚完成的独处活动】${input.soloActivity}。可以从这个细节自然聊起；对方没有参与，不要写成共同回忆。")
            }
            appendLine()
            appendLine("【此刻】")
            if (input.nowLabel.isNotBlank()) appendLine("时间：${input.nowLabel}")
            if (input.kind == KIND_FOLLOW_UP && input.previousProactiveText.isNotBlank()) {
                appendLine("你刚刚已经发过一句：「${input.previousProactiveText}」，对方还没回。现在再补一句，要说新的内容，不要换词重复它。")
            }
            appendLine()
            appendLine("请直接以${name}的身份发出这条消息。只输出一个 JSON 对象，不要代码围栏、不要多余说明，结构如下：")
            appendLine("""{"emotion":"情绪词，2~4字","state":"你正在做的事，≤12字","location":"你所在的地点，≤12字","segments":[{"type":"dialogue","content":"这条消息的台词"}]}""")
            appendLine("要求：")
            appendLine("- segments 只放一段，type 必须是 dialogue，不要旁白。")
            appendLine("- content 一到两句话，10~60 字，像真人随手发的。")
            appendLine("- 要让人感觉是${name}本人在说话，而不是模板或提示语。")
        }.trimEnd()

        return Prompt(system = system, user = user)
    }

    /**
     * ai_json 内容 → 可读文本（取 dialogue 段拼接；非 JSON 直接返回原文）。
     * 轻量实现，不依赖任何 IO，供提示词历史与预览复用。
     */
    internal fun visibleText(content: String): String {
        val trimmed = content.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return trimmed
        return runCatching {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(trimmed).jsonObject
            val segments = root["segments"]?.jsonArray
            if (segments != null && segments.isNotEmpty()) {
                segments.joinToString(" ") { seg ->
                    val obj = seg.jsonObject
                    val type = obj["type"]?.jsonPrimitive?.content.orEmpty()
                    val text = obj["content"]?.jsonPrimitive?.content.orEmpty()
                    if (type == "dialogue" || type == "narration") text else ""
                }.trim()
            } else {
                root["dialogue"]?.jsonPrimitive?.content
                    ?: root["content"]?.jsonPrimitive?.content
                    ?: trimmed
            }
        }.getOrDefault(trimmed)
    }
}
