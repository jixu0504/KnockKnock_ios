package com.rhodes.privatechat.shared.domain.chat

/**
 * 0.7.1 人格系统 · 私聊 system 的「人格状态槽位」（槽位 3）。
 *
 * 返回的文本会紧跟在 `protocol` 模板层之后、`tagProtocol` 之前，作为独立一段拼进 system。
 * 关闭人格开关时由宿主返回空串（或直接不接端口 = 默认 [NONE]），此时 system 与 0.6.0 逐字节一致。
 *
 * 内容（由宿主实现）：`【此刻状态】`（情绪 · 起因 · 挂账 ｜ 身份关系）、`【怎么表现】`（当前情绪档的说话方式）、
 * `【她的性格】`（性格观察 top N，倾向参考）。
 */
fun interface MoodPromptPort {
    fun systemBlock(operatorId: String, sessionId: String, mode: String, userText: String): String

    companion object {
        val NONE: MoodPromptPort = MoodPromptPort { _, _, _, _ -> "" }
    }
}
