package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.PrivateTurnState
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SceneTimePolicyTest {
    private fun state(sceneTime: String = "昨晚深夜") = PrivateTurnState(
        location = "卧室",
        activity = "牵手",
        sceneTime = sceneTime,
        sceneTimeBasis = "上一轮已确认",
    )

    @Test
    fun realTimeGapDoesNotAdvanceSceneTime() {
        val result = SceneTimePolicy.resolve(state(), "继续牵着你的手，小声和你说话")
        assertEquals("昨晚深夜", result.sceneTime)
        assertFalse(result.advanced)
    }

    @Test
    fun explicitSecondDayAdvancesSceneTime() {
        val result = SceneTimePolicy.resolve(state(), "现在进入第二天早晨，但我们还坐在床边")
        assertTrue(result.advanced)
        assertTrue(result.sceneTime.contains("第二天早晨"))
        assertEquals("用户明确推进剧情时间", result.basis)
    }

    @Test
    fun explicitSkipTimeIsAccepted() {
        val result = SceneTimePolicy.resolve(state(), "跳过两小时，继续刚才的话题")
        assertTrue(result.advanced)
        assertTrue(result.sceneTime.contains("跳过两小时"))
    }

    @Test
    fun storesOnlySceneMarkerInsteadOfWholeUserSentence() {
        val result = SceneTimePolicy.resolve(state(), "现在进入第二天早晨，但我们还坐在床边牵手")
        assertEquals("第二天早晨", result.sceneTime)
        assertFalse(result.sceneTime.contains("床边"))
    }

    @Test
    fun plansHypothesesQuestionsAndReportedSpeechDoNotAdvance() {
        val samples = listOf(
            "如果进入第二天早晨，我们再继续这个话题",
            "准备明天早晨出门",
            "明天早晨吗？",
            "她说进入第二天早晨",
            "等到晚上再聊",
            "我想在下午见你",
        )
        samples.forEach { text ->
            val result = SceneTimePolicy.resolve(state(), text)
            assertEquals("昨晚深夜", result.sceneTime, text)
            assertFalse(result.advanced, text)
        }
    }

    @Test
    fun negationDoesNotAdvance() {
        val samples = listOf(
            "不要进入第二天早晨",
            "我还没进入第二天",
            "不想跳过两小时",
            "不是进入第二天，只是说说而已",
        )
        samples.forEach { text ->
            val result = SceneTimePolicy.resolve(state(), text)
            assertEquals("昨晚深夜", result.sceneTime, text)
            assertFalse(result.advanced, text)
        }
    }

    @Test
    fun explicitAdvanceStillWinsOverNeutralSceneDescription() {
        val result = SceneTimePolicy.resolve(state(), "好，那就进入第二天早晨。我们仍然坐在床边")
        assertEquals("第二天早晨", result.sceneTime)
        assertTrue(result.advanced)
    }

    @Test
    fun onlineModeNeverWritesSceneTimeEvenWhenTextContainsExplicitAdvance() {
        val result = SceneTimePolicy.resolve(state(), "现在进入第二天早晨", mode = "online")
        assertEquals("昨晚深夜", result.sceneTime)
        assertFalse(result.advanced)
    }

    @Test
    fun oldSerializedStateUsesSafeDefaultsForSceneClock() {
        val oldJson = """
            {"emotion":"平静","location":"卧室","activity":"牵手","updatedAt":42,
             "currentTopic":"未结束的话题","unresolvedThread":"无","pendingAction":"无",
             "userIntentAnalysis":"","userTurnType":"","currentAnchor":"","turnAdvance":"","threadStatus":"继续"}
        """.trimIndent().replace("\n", "")
        val restored = Json.decodeFromString<PrivateTurnState>(oldJson)
        assertEquals("未确认", restored.sceneTime)
        assertEquals("", restored.sceneTimeBasis)
    }

    @Test
    fun sceneClockDoesNotDependOnRealTimeGapOrApplicationRestart() {
        val gaps = listOf("10分钟后继续牵手", "1小时后继续牵手", "跨过午夜继续牵手", "隔了一天继续牵手", "一周后继续牵手")
        gaps.forEach { text ->
            val result = SceneTimePolicy.resolve(state("昨晚深夜"), text)
            assertEquals("昨晚深夜", result.sceneTime, text)
            assertFalse(result.advanced, text)
        }
        val restored = Json.decodeFromString<PrivateTurnState>("""{"sceneTime":"昨晚深夜","sceneTimeBasis":"上一轮已确认"}""")
        val afterRestart = SceneTimePolicy.resolve(restored, "继续原来的话题")
        assertEquals("昨晚深夜", afterRestart.sceneTime)
        assertFalse(afterRestart.advanced)
    }

    @Test
    fun promptContextSeparatesRealAndSceneTime() {
        val context = SceneTimePolicy.promptContext(state(), "director", "2026-12-25 09:00（上午）")
        assertTrue(context.contains("现实时间（仅元数据）：2026-12-25 09:00（上午）"))
        assertTrue(context.contains("当前剧情时间：昨晚深夜"))
        assertTrue(context.contains("不等于剧情时间推进"))
        assertTrue(context.contains("不得因为现实时间变了就补写睡觉"))
    }

    @Test
    fun onlineModeDoesNotInventSceneClock() {
        val context = SceneTimePolicy.promptContext(state(), "online", "2026-12-25 09:00（上午）")
        assertTrue(context.contains("仅用于消息记录"))
        assertFalse(context.contains("当前剧情时间："))
    }
}
