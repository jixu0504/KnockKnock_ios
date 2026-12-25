package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.GroupTurnState
import com.rhodes.privatechat.shared.model.PrivateTurnState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModeTransitionPolicyTest {
    @Test
    fun privateModeSwitchCarriesSceneWithoutAdvancingIt() {
        val notice = ModeTransitionPolicy.privateNotice(
            fromMode = "online",
            toMode = "director",
            state = PrivateTurnState(
                location = "外环·改装店门口",
                activity = "并肩等人",
                currentTopic = "约好等铃的消息",
                unresolvedThread = "还没决定是否进店",
                emotion = "期待",
                sceneTime = "昨晚深夜",
            ),
        )

        assertTrue(notice.startsWith(ModeTransitionPolicy.PRIVATE_MARKER))
        assertTrue(notice.contains("剧情时间：昨晚深夜"))
        assertTrue(notice.contains("地点：外环·改装店门口"))
        assertTrue(notice.contains("活动/状态：并肩等人"))
        assertTrue(notice.contains("不要推进") || notice.contains("不代表剧情时间推进"))
        assertTrue(notice.contains("不要因为切换模式而重置地点"))
        assertFalse(notice.contains("第二天早晨"))
    }

    @Test
    fun groupModeSwitchKeepsThreadAndMemberState() {
        val notice = ModeTransitionPolicy.groupNotice(
            fromMode = "offline",
            toMode = "online",
            state = GroupTurnState(
                currentTopic = "今晚去哪里吃饭",
                currentAnchor = "成员正在比较两家店",
                nextFocus = "等待用户选店",
            ),
        )

        assertTrue(notice.startsWith(ModeTransitionPolicy.GROUP_MARKER))
        assertTrue(notice.contains("当前主线：今晚去哪里吃饭"))
        assertTrue(notice.contains("承接点：成员正在比较两家店"))
        assertTrue(notice.contains("未完成事项：等待用户选店"))
        assertTrue(notice.contains("不推进时间"))
    }

    @Test
    fun onlyModeBridgeNoticesAreKeptAfterFailure() {
        val notice = ModeTransitionPolicy.privateNotice("online", "director", PrivateTurnState())
        assertTrue(ModeTransitionPolicy.isPrivateModeNotice(notice))
        assertTrue(ModeTransitionPolicy.isPrivateModeNoticeForMode(notice, "director"))
        assertFalse(ModeTransitionPolicy.isPrivateModeNoticeForMode(notice, "offline"))
        assertFalse(ModeTransitionPolicy.isPrivateModeNotice("【继续指令】只承接上一条"))
        assertFalse(ModeTransitionPolicy.isPrivateModeNotice(""))
    }
}
