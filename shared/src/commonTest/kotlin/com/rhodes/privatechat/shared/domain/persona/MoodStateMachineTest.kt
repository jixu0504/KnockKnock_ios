package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MoodStateMachineTest {

    private val hour = 3_600_000L
    private fun state(
        label: MoodLabel = MoodLabel.CALM,
        intensity: Int = 0,
        setAt: Long = 0L,
        tab: Boolean = false,
        candidate: MoodLabel = MoodLabel.CALM,
        streak: Int = 0,
    ) = MoodState(
        operatorId = "op1",
        label = label,
        intensity = intensity,
        cause = "",
        setAt = setAt,
        tab = tab,
        escalationCandidate = candidate,
        escalationStreak = streak,
    )

    // ---- 升级：要连续两轮达标，单轮最多升一档 ----

    @Test
    fun escalateNeedsTwoConsecutiveRounds() {
        val now = 1_000_000L
        val first = MoodStateMachine.applyReport(state(), MoodReport(MoodLabel.ANNOYED, 5), now)
        assertEquals(MoodLabel.CALM, first.state.label, "第一轮不升档")
        assertEquals(1, first.state.escalationStreak)

        val second = MoodStateMachine.applyReport(
            first.state, MoodReport(MoodLabel.ANNOYED, 5), now + 1000,
        )
        assertEquals(MoodLabel.ANNOYED, second.state.label, "第二轮才升")
        assertEquals(0, second.state.escalationStreak)
        assertTrue(second.events.any { it.kind == "escalate" })
    }

    @Test
    fun singleRoundCannotJumpTwoLevels() {
        val now = 1_000_000L
        // 直接报 breakdown(9)：只允许候选到 annoyed（当前 +1 档）
        val r1 = MoodStateMachine.applyReport(state(), MoodReport(MoodLabel.BREAKDOWN, 9), now)
        assertEquals(MoodLabel.CALM, r1.state.label)
        val r2 = MoodStateMachine.applyReport(r1.state, MoodReport(MoodLabel.BREAKDOWN, 9), now + 1000)
        assertEquals(MoodLabel.ANNOYED, r2.state.label, "单轮最多升一档")
    }

    @Test
    fun belowThresholdDoesNotEscalate() {
        val now = 1_000_000L
        val r = MoodStateMachine.applyReport(state(), MoodReport(MoodLabel.COLD, 5), now)
        assertEquals(MoodLabel.CALM, r.state.label)
        assertEquals(0, r.state.escalationStreak, "未达门槛不计连续")
    }

    // ---- 衰减：按真实时间，且挂账时不衰减 ----

    @Test
    fun decayHalvesAfterOneHalfLife() {
        val t0 = 10 * hour
        val s = state(MoodLabel.ANNOYED, 8, setAt = t0)
        val out = MoodStateMachine.tick(s, t0 + 6 * hour) // annoyed 半衰期 6h
        assertEquals(4, out.state.intensity)
        assertEquals(MoodLabel.ANNOYED, out.state.label, "4 仍在 annoyed 门槛(3)之上")
    }

    @Test
    fun decayDropsBelowThresholdDeescalates() {
        val t0 = 10 * hour
        val s = state(MoodLabel.ANNOYED, 8, setAt = t0)
        val out = MoodStateMachine.tick(s, t0 + 12 * hour) // 剩 2
        assertEquals(MoodLabel.CALM, out.state.label)
        assertTrue(out.events.any { it.kind == "decay" })
    }

    @Test
    fun tabPausesDecay() {
        val t0 = 10 * hour
        val s = state(MoodLabel.COLD, 8, setAt = t0, tab = true)
        val out = MoodStateMachine.tick(s, t0 + 48 * hour)
        assertEquals(8, out.state.intensity, "挂账期间不衰减")
        assertEquals(MoodLabel.COLD, out.state.label)
    }

    // ---- 降档 ----

    @Test
    fun reportEmptyOrZeroDeescalatesOneStep() {
        val now = 1_000_000L
        val s = state(MoodLabel.COLD, 8, setAt = now)
        val out = MoodStateMachine.applyReport(s, MoodReport(null, 0), now + 1000)
        assertEquals(MoodLabel.MENDING, out.state.label)
    }

    // ---- 挂账 ----

    @Test
    fun tabSetStaysUntilRepair() {
        val now = 1_000_000L
        val s = state(MoodLabel.ANNOYED, 4, setAt = now)
        val r = MoodStateMachine.applyReport(s, MoodReport(MoodLabel.ANNOYED, 4, tab = true), now + 1000)
        assertTrue(r.state.tab)
        assertEquals(MoodLabel.ANNOYED, r.state.label)
    }

    @Test
    fun repairClearsTabAndReducesIntensity() {
        val now = 1_000_000L
        val s = state(MoodLabel.COLD, 8, setAt = now, tab = true)
        val out = MoodStateMachine.repair(s, now + 1000, reduceTo = 4)
        assertFalse(out.state.tab, "修复清挂账")
        assertEquals(MoodLabel.MENDING, out.state.label, "4 低于 cold 门槛 7 → 降档")
        assertTrue(out.events.any { it.kind == "tab_clear" })
    }

    @Test
    fun repairWithoutEnoughReductionKeepsLabel() {
        val now = 1_000_000L
        val s = state(MoodLabel.COLD, 8, setAt = now)
        val out = MoodStateMachine.repair(s, now + 1000, reduceTo = 7)
        assertEquals(MoodLabel.COLD, out.state.label)
    }

    @Test
    fun sameLabelHighIntensityEscalatesAfterTwoRounds() {
        val now = 1_000_000L
        val annoyed = state(label = MoodLabel.ANNOYED, intensity = 4, setAt = now)
        // 模型仍写「不悦」，但强度写到了 6（= 争执门槛）
        val r1 = MoodStateMachine.applyReport(annoyed, MoodReport(MoodLabel.ANNOYED, 6, cause = "被骂机器人"), now + 1000)
        assertEquals(MoodLabel.ANNOYED, r1.state.label, "第一轮只记候选")
        assertEquals(MoodLabel.ARGUING, r1.state.escalationCandidate)
        val r2 = MoodStateMachine.applyReport(r1.state, MoodReport(MoodLabel.ANNOYED, 6, cause = "被骂机器人"), now + 2000)
        assertEquals(MoodLabel.ARGUING, r2.state.label, "第二轮升到争执")
        assertTrue(r2.events.any { it.kind == "escalate" })
    }

}
