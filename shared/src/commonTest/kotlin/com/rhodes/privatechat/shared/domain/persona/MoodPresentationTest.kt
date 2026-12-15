package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MoodPresentationTest {

    private val base = MoodPresentation.Limits(
        diaSegMin = 1, diaSegMax = 3, diaMin = 10, diaMax = 300,
        narSegMin = 1, narSegMax = 3, narMin = 50, narMax = 300,
    )

    @Test
    fun calmKeepsBaseLimits() {
        assertEquals(base, MoodPresentation.effectiveLimits(base, MoodLabel.CALM))
        assertEquals(base, MoodPresentation.effectiveLimits(base, MoodLabel.MENDING))
    }

    @Test
    fun coldAllowsOneToSixCharLine() {
        val l = MoodPresentation.effectiveLimits(base, MoodLabel.COLD)
        assertEquals(1, l.diaSegMax)
        assertEquals(1, l.diaMin)
        assertEquals(6, l.diaMax)
        assertEquals(2, l.narSegMax)
        assertEquals(120, l.narMax)
    }

    @Test
    fun breakdownKeepsNarration() {
        val l = MoodPresentation.effectiveLimits(base, MoodLabel.BREAKDOWN)
        assertEquals(1, l.narSegMin, "每轮至少 1 段旁白（不放开下限）")
        assertEquals(2, l.narSegMax)
        assertEquals(20, l.narMin)
        assertEquals(200, l.narMax)
        assertEquals(80, l.diaMax)
    }

    @Test
    fun neverExceedsUserSmallerSettings() {
        val small = MoodPresentation.Limits(
            diaSegMin = 1, diaSegMax = 1, diaMin = 20, diaMax = 60,
            narSegMin = 1, narSegMax = 1, narMin = 80, narMax = 100,
        )
        val l = MoodPresentation.effectiveLimits(small, MoodLabel.ARGUING)
        assertEquals(1, l.diaSegMax)
        assertEquals(60, l.diaMax, "上限不超过用户设置")
        assertEquals(1, l.narSegMax)
        assertEquals(100, l.narMax)
    }

    @Test
    fun presentationBlockNeverLeaksNumbers() {
        for (label in MoodLabel.entries) {
            val text = MoodPresentation.presentationBlock(label, online = true) +
                MoodPresentation.presentationBlock(label, online = false)
            assertTrue(!text.contains("强度=") && !text.contains("强度:"), "$label 不应注入数值")
        }
    }

    @Test
    fun stateBlockHasNoNumbersOrCountdown() {
        val s = MoodState(
            operatorId = "op1", label = MoodLabel.COLD, intensity = 7,
            cause = "答应的事没做到", tab = true, setAt = 1000L,
        )
        val text = MoodPresentation.stateBlock(s, relationStage = "熟络")
        assertTrue(text.contains("冷战"))
        assertTrue(text.contains("答应的事没做到"))
        assertTrue(text.contains("未解决"))
        assertTrue(text.contains("熟络"))
        assertTrue(!text.contains("7"))
        assertTrue(!text.contains("衰减") && !text.contains("还剩"))
    }

    @Test
    fun calmStateBlockIsEmpty() {
        assertEquals("", MoodPresentation.stateBlock(MoodState(operatorId = "op1")))
    }

    @Test
    fun relationStageMapping() {
        // 0..1000 量表（与 oracle 一致）
        assertEquals("陌生", MoodPresentation.relationStageOf(0))
        assertEquals("熟络", MoodPresentation.relationStageOf(200))
        assertEquals("亲近", MoodPresentation.relationStageOf(400))
        assertEquals("恋人", MoodPresentation.relationStageOf(600))
        assertEquals("恋人", MoodPresentation.relationStageOf(1000))
    }
}

class MoodRelationAxesTest {

    @Test
    fun identityAndStageCoexistWithContrast() {
        val s = MoodState(operatorId = "op1", label = MoodLabel.CALM)
        val block = MoodPresentation.stateBlock(s, relationStage = "恋人", identityRelation = "妹妹")
        assertTrue(block.contains("身份关系：妹妹"))
        assertTrue(block.contains("亲密阶段：恋人"))
        assertTrue(block.contains("并存"), "明确允许身份与亲密阶段不一致")
        assertTrue(block.contains("反差"))
    }

    @Test
    fun onlyStageShowsWhenNoIdentity() {
        val s = MoodState(operatorId = "op1")
        val block = MoodPresentation.stateBlock(s, relationStage = "熟络", identityRelation = "")
        assertTrue(block.contains("亲密阶段：熟络"))
        assertTrue(!block.contains("身份关系"))
        assertTrue(!block.contains("反差"))
    }

    @Test
    fun onlyIdentityShowsWhenCalm() {
        val s = MoodState(operatorId = "op1")
        val block = MoodPresentation.stateBlock(s, relationStage = "", identityRelation = "姐姐")
        assertTrue(block.contains("身份关系：姐姐"))
        assertTrue(!block.contains("情绪"))
    }

    @Test
    fun traitsBlockRendersTopObservationsAndStaysEmptyWhenNone() {
        assertEquals("", MoodPresentation.traitsBlock(emptyList()))

        val notes = listOf(
            TraitNote(kind = "trait", situation = "被夸时", behavior = "先否认，再转移话题", seenCount = 1, lastSeenAt = 10),
            TraitNote(kind = "trait", situation = "被冷落时", behavior = "嘴上说随便，其实一直看手机", seenCount = 3, lastSeenAt = 20),
            TraitNote(kind = "relation", situation = "吵架后", behavior = "冷战一阵", seenCount = 9, lastSeenAt = 30),
        )
        val block = MoodPresentation.traitsBlock(notes)
        assertTrue(block.contains("【她的性格"))
        assertTrue(block.contains("遇到「被冷落时」时，她会嘴上说随便") || block.contains("被冷落时"))
        assertTrue(block.contains("（已经见过 3 次）"))
        // relation 观察不进「性格」块
        assertTrue(!block.contains("吵架后"))
        // 出现次数多的排前面
        assertTrue(block.indexOf("被冷落时") < block.indexOf("被夸时"))
    }

}
