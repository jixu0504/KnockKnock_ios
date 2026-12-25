package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.GroupTurnState
import com.rhodes.privatechat.shared.model.PrivateTurnState

/**
 * Builds the one-turn bridge that is shown to the model after a chat mode changes.
 *
 * A mode is an expression surface (online text, face-to-face, or director), not a
 * scene reset.  Keeping this rule in one small, platform-neutral policy prevents
 * the iOS bridge and the prompt layer from drifting apart.
 */
object ModeTransitionPolicy {
    const val PRIVATE_MARKER = "【模式切换衔接】"
    const val GROUP_MARKER = "【群聊模式切换衔接】"

    private fun modeLabel(mode: String): String = when (mode.trim().lowercase()) {
        "online" -> "线上文字私聊"
        "offline" -> "面对面互动"
        "director" -> "导演互动"
        else -> mode.trim().ifBlank { "未知模式" }
    }

    private fun short(value: String, fallback: String = "未确认", limit: Int = 100): String =
        value.trim().ifBlank { fallback }.replace(Regex("[\\r\\n]+"), " ").take(limit)

    /** Notice for a private chat.  It intentionally contains no instruction to advance time. */
    fun privateNotice(fromMode: String, toMode: String, state: PrivateTurnState?): String {
        val current = state ?: PrivateTurnState()
        return buildString {
            appendLine(PRIVATE_MARKER)
            appendLine("互动表达方式已从${modeLabel(fromMode)}切换为${modeLabel(toMode)}。")
            appendLine("这只是表达方式切换，不是新场景，也不代表剧情时间推进。")
            appendLine("继续沿用已确认的剧情时间：${short(current.sceneTime)}；地点：${short(current.location)}；活动/状态：${short(current.activity)}。")
            appendLine("保留当前话题：${short(current.currentTopic, "未明确")}; 未完成动作或事项：${short(current.unresolvedThread, "无")}; 心情：${short(current.emotion, "未确认") }。")
            appendLine("不要因为切换模式而重置地点、活动、关系、情绪或未完成动作；除非用户本轮明确改变，否则直接从原状态自然接续。")
            appendLine("不要向用户解释这段内部衔接资料，也不要把模式切换本身写成剧情事件。")
        }.trim()
    }

    /** Notice for a normal group chat.  The group turn state has no scene-time field. */
    fun groupNotice(fromMode: String, toMode: String, state: GroupTurnState?): String {
        val current = state ?: GroupTurnState()
        return buildString {
            appendLine(GROUP_MARKER)
            appendLine("群聊表达方式已从${modeLabel(fromMode)}切换为${modeLabel(toMode)}。")
            appendLine("这只是表现形式切换，不是新场景，不推进时间，也不清空群聊主线或成员情绪。")
            appendLine("继续沿用当前主线：${short(current.currentTopic, "未明确")}; 承接点：${short(current.currentAnchor, "无")}; 未完成事项：${short(current.nextFocus, "无") }。")
            appendLine("成员关系、共享场景、已发生事件和成员心情保持不变；除非用户或群聊内容明确改变，否则直接自然接续。")
            appendLine("不要向用户解释这段内部衔接资料，也不要把模式切换本身写成群聊事件。")
        }.trim()
    }

    fun isPrivateModeNotice(value: String): Boolean = value.trimStart().startsWith(PRIVATE_MARKER)

    /** A notice is only for the destination mode; stale in-flight turns must not consume it. */
    fun privateNoticeForMode(value: String, mode: String): String? {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return null
        // Preserve pre-policy callers/old settings that stored a plain transition sentence.
        // Only the new marked payload carries a destination mode that can be checked.
        return if (!isPrivateModeNotice(trimmed) || "切换为${modeLabel(mode)}。" in trimmed) trimmed else null
    }

    fun groupNoticeForMode(value: String, mode: String): String? {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return null
        return if (!trimmed.startsWith(GROUP_MARKER) || "切换为${modeLabel(mode)}。" in trimmed) trimmed else null
    }

    fun isPrivateModeNoticeForMode(value: String, mode: String): Boolean =
        privateNoticeForMode(value, mode) != null

    fun isGroupModeNoticeForMode(value: String, mode: String): Boolean =
        groupNoticeForMode(value, mode) != null
}
