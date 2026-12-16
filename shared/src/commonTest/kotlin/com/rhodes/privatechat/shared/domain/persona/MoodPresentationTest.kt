package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MoodPresentationTest {

    @Test
    fun mood_text_names() {
        assertEquals("平静", MoodPresentation.moodText(MoodLabel.CALM))
        assertEquals("不悦", MoodPresentation.moodText(MoodLabel.ANNOYED))
        assertEquals("争执", MoodPresentation.moodText(MoodLabel.ARGUING))
        assertEquals("冷战", MoodPresentation.moodText(MoodLabel.COLD))
        assertEquals("崩溃", MoodPresentation.moodText(MoodLabel.BREAKDOWN))
        assertEquals("缓和", MoodPresentation.moodText(MoodLabel.MENDING))
    }

    @Test
    fun presentation_block_calm_is_empty() {
        assertEquals("", MoodPresentation.presentationBlock(MoodLabel.CALM, online = true))
        assertEquals("", MoodPresentation.presentationBlock(MoodLabel.CALM, online = false))
    }

    @Test
    fun presentation_blocks_do_not_leak_scores_and_differ_online_offline() {
        MoodLabel.entries.filter { it != MoodLabel.CALM }.forEach { label ->
            val block = MoodPresentation.presentationBlock(label, online = true)
            assertTrue(block.contains("【怎么表现】"), "missing header for $label")
            assertFalse(block.contains("强度"), "should not contain score word for $label")
        }
        val online = MoodPresentation.presentationBlock(MoodLabel.BREAKDOWN, online = true)
        val offline = MoodPresentation.presentationBlock(MoodLabel.BREAKDOWN, online = false)
        assertTrue(online != offline)
        assertTrue(online.contains("无旁白"))
        assertTrue(offline.contains("旁白"))
    }

    @Test
    fun state_block_calm_without_relation_is_empty() {
        val calm = MoodState(operatorId = "op-1")
        assertEquals("", MoodPresentation.stateBlock(calm))
    }

    @Test
    fun state_block_calm_with_relation_shows_relation() {
        val calm = MoodState(operatorId = "op-1")
        val block = MoodPresentation.stateBlock(calm, relationStage = "亲近", identityRelation = "妹妹")
        assertTrue(block.startsWith("【此刻状态】"))
        assertTrue(block.contains("身份关系：妹妹"))
        assertTrue(block.contains("亲密阶段：亲近"))
    }

    @Test
    fun traits_block_orders_by_seen_count_then_last_seen_and_formats() {
        val notes = listOf(
            TraitNote(kind = "trait", situation = "被夸时", behavior = "嘴上否认", seenCount = 2, lastSeenAt = 100L),
            TraitNote(kind = "trait", situation = "加班晚归", behavior = "留了饭", seenCount = 5, lastSeenAt = 50L),
            TraitNote(kind = "trait", situation = "聊到工作时", behavior = "认真追问", seenCount = 2, lastSeenAt = 300L),
        )
        val block = MoodPresentation.traitsBlock(notes, max = 2)
        assertTrue(block.startsWith("【她的性格（从你们相处里慢慢看出来的，不是设定）】"), block)
        assertTrue(block.contains("- 遇到「加班晚归」时，她会留了饭（见过 5 次）"), block)
        assertTrue(block.contains("- 遇到「聊到工作时」时，她会认真追问（见过 2 次）"), block)
        assertTrue(block.contains("（只是倾向，不是硬规则：自然带出来就好，不要照念。）"), block)
        assertTrue(!block.contains("被夸时"), block)
    }

    @Test
    fun traits_block_empty_or_non_trait_returns_empty() {
        assertEquals("", MoodPresentation.traitsBlock(emptyList()))
        assertEquals(
            "",
            MoodPresentation.traitsBlock(
                listOf(TraitNote(kind = "other", situation = "被夸时", behavior = "嘴上否认", seenCount = 3))
            ),
        )
    }

    @Test
    fun state_block_mood_with_cause_and_tab() {
        val st = MoodState(
            operatorId = "op-1",
            label = MoodLabel.ANNOYED,
            intensity = 5,
            cause = "迟到",
            tab = true,
        )
        val block = MoodPresentation.stateBlock(st, relationStage = "熟络")
        assertTrue(block.contains("【此刻状态】"))
        assertTrue(block.contains("情绪：不悦"))
        assertTrue(block.contains("起因：迟到"))
        assertTrue(block.contains("未解决"))
        assertTrue(block.contains("亲密阶段：熟络"))
        assertFalse(block.contains("强度"))
    }
}
