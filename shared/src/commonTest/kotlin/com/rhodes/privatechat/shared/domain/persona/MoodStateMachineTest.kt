package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MoodStateMachineTest {

    private fun state(
        label: MoodLabel = MoodLabel.CALM,
        intensity: Int = 0,
        cause: String = "",
        setAt: Long = 0L,
        tab: Boolean = false,
        candidate: MoodLabel = MoodLabel.CALM,
        streak: Int = 0,
    ) = MoodState(
        operatorId = "op-1",
        label = label,
        intensity = intensity,
        cause = cause,
        setAt = setAt,
        tab = tab,
        escalationCandidate = candidate,
        escalationStreak = streak,
    )

    @Test
    fun calm_escalates_to_annoyed_after_two_rounds() {
        val first = MoodStateMachine.applyReport(state(), MoodReport(intensity = 4, cause = "迟到"), now = 100L)
        assertEquals(MoodLabel.CALM, first.state.label)
        assertEquals(MoodLabel.ANNOYED, first.state.escalationCandidate)
        assertEquals(1, first.state.escalationStreak)
        assertTrue(first.events.none { it.kind == "escalate" })

        val second = MoodStateMachine.applyReport(first.state, MoodReport(intensity = 4, cause = "迟到"), now = 200L)
        assertEquals(MoodLabel.ANNOYED, second.state.label)
        assertEquals(4, second.state.intensity)
        assertEquals(200L, second.state.setAt)
        assertEquals(MoodLabel.CALM, second.state.escalationCandidate)
        assertEquals(0, second.state.escalationStreak)
        assertTrue(second.events.any { it.kind == "escalate" && it.fromLabel == MoodLabel.CALM && it.toLabel == MoodLabel.ANNOYED })
    }

    @Test
    fun annoyed_escalates_to_arguing_after_two_rounds() {
        val st = state(label = MoodLabel.ANNOYED, intensity = 4, setAt = 100L)
        val first = MoodStateMachine.applyReport(st, MoodReport(intensity = 6, cause = "顶嘴"), now = 200L)
        assertEquals(MoodLabel.ANNOYED, first.state.label)
        assertEquals(MoodLabel.ARGUING, first.state.escalationCandidate)
        assertEquals(1, first.state.escalationStreak)

        val second = MoodStateMachine.applyReport(first.state, MoodReport(intensity = 6, cause = "顶嘴"), now = 300L)
        assertEquals(MoodLabel.ARGUING, second.state.label)
        assertEquals(6, second.state.intensity)
        assertTrue(second.events.any { it.kind == "escalate" && it.toLabel == MoodLabel.ARGUING })
    }

    @Test
    fun single_round_escalates_at_most_one_level() {
        val first = MoodStateMachine.applyReport(state(), MoodReport(intensity = 9, cause = "爆炸"), now = 100L)
        assertEquals(MoodLabel.CALM, first.state.label)
        assertEquals(MoodLabel.ANNOYED, first.state.escalationCandidate)

        val second = MoodStateMachine.applyReport(first.state, MoodReport(intensity = 9, cause = "爆炸"), now = 200L)
        assertEquals(MoodLabel.ANNOYED, second.state.label)

        val third = MoodStateMachine.applyReport(second.state, MoodReport(intensity = 9, cause = "爆炸"), now = 300L)
        // 再次升级只能到 ARGUING，不能直接跳 COLD/BREAKDOWN
        assertEquals(MoodLabel.ANNOYED, third.state.label)
        assertEquals(MoodLabel.ARGUING, third.state.escalationCandidate)
    }

    @Test
    fun below_threshold_does_not_escalate() {
        // CALM 收到强度 2（低于 ANNOYED 门槛 3）→ 不升档
        val low = MoodStateMachine.applyReport(state(), MoodReport(intensity = 2), now = 100L)
        assertEquals(MoodLabel.CALM, low.state.label)
        assertEquals(0, low.state.intensity)

        // ANNOYED 收到强度 5（低于 ARGUING 门槛 6）→ 保持 ANNOYED
        val st = state(label = MoodLabel.ANNOYED, intensity = 4, setAt = 100L)
        val r1 = MoodStateMachine.applyReport(st, MoodReport(intensity = 5, cause = "不爽"), now = 200L)
        assertEquals(MoodLabel.ANNOYED, r1.state.label)
        assertEquals(MoodLabel.CALM, r1.state.escalationCandidate)
        val r2 = MoodStateMachine.applyReport(r1.state, MoodReport(intensity = 5, cause = "不爽"), now = 300L)
        assertEquals(MoodLabel.ANNOYED, r2.state.label)
        assertTrue(r2.events.none { it.kind == "escalate" })
    }

    @Test
    fun tick_halves_intensity_after_one_half_life() {
        val start = 1_000_000L
        val st = state(label = MoodLabel.ANNOYED, intensity = 8, setAt = start)
        val half = MoodRules.halfLifeMs(MoodLabel.ANNOYED)
        val tr = MoodStateMachine.tick(st, start + half)
        // 8 * 2^-1 = 4，仍 >= ANNOYED 门槛 3，不降档
        assertEquals(MoodLabel.ANNOYED, tr.state.label)
        assertEquals(4, tr.state.intensity)
        assertTrue(tr.events.isEmpty())
    }

    @Test
    fun tick_decays_below_threshold_and_drops_one_level() {
        val start = 1_000_000L
        val st = state(label = MoodLabel.ARGUING, intensity = 8, setAt = start)
        val half = MoodRules.halfLifeMs(MoodLabel.ARGUING)
        val tr = MoodStateMachine.tick(st, start + half)
        // 8 * 0.5 = 4 < ARGUING 门槛 6 → downFrom(ARGUING) = MENDING
        assertEquals(MoodLabel.MENDING, tr.state.label)
        assertEquals(4, tr.state.intensity)
        assertEquals(start + half, tr.state.setAt)
        assertTrue(tr.events.any { it.kind == "decay" && it.fromLabel == MoodLabel.ARGUING && it.toLabel == MoodLabel.MENDING })
    }

    @Test
    fun tick_does_not_decay_while_tab_or_calm_or_zero() {
        val start = 1_000_000L
        val tabbed = state(label = MoodLabel.ANNOYED, intensity = 8, setAt = start, tab = true)
        val tabResult = MoodStateMachine.tick(tabbed, start + 100L * 3_600_000L)
        assertEquals(tabbed, tabResult.state)
        assertTrue(tabResult.events.isEmpty())

        val calm = state(label = MoodLabel.CALM, intensity = 5, setAt = start)
        assertEquals(calm, MoodStateMachine.tick(calm, start + 100L * 3_600_000L).state)

        val zero = state(label = MoodLabel.ANNOYED, intensity = 0, setAt = start)
        assertEquals(zero, MoodStateMachine.tick(zero, start + 100L * 3_600_000L).state)
    }

    @Test
    fun intensity_le_2_deescalates_to_calm() {
        val st = state(label = MoodLabel.ANNOYED, intensity = 5, cause = "迟到", setAt = 100L)
        val tr = MoodStateMachine.applyReport(st, MoodReport(intensity = 2, cause = "道歉"), now = 200L)
        assertEquals(MoodLabel.CALM, tr.state.label)
        assertEquals(0, tr.state.intensity)
        assertEquals(200L, tr.state.setAt)
        assertTrue(tr.events.any { it.kind == "deescalate" && it.fromLabel == MoodLabel.ANNOYED && it.toLabel == MoodLabel.CALM })
    }

    @Test
    fun arguing_with_intensity_3_drops_to_mending() {
        val st = state(label = MoodLabel.ARGUING, intensity = 6, setAt = 100L)
        val tr = MoodStateMachine.applyReport(st, MoodReport(intensity = 3, cause = "软化"), now = 200L)
        assertEquals(MoodLabel.MENDING, tr.state.label)
        assertEquals(3, tr.state.intensity)
        assertTrue(tr.events.any { it.kind == "deescalate" && it.fromLabel == MoodLabel.ARGUING && it.toLabel == MoodLabel.MENDING })
    }

    @Test
    fun mending_with_intensity_le_2_returns_to_calm() {
        val st = state(label = MoodLabel.MENDING, intensity = 3, setAt = 100L)
        val tr = MoodStateMachine.applyReport(st, MoodReport(intensity = 2), now = 200L)
        assertEquals(MoodLabel.CALM, tr.state.label)
        assertEquals(0, tr.state.intensity)
    }

    @Test
    fun tab_set_only_when_report_tab_true() {
        // report.tab == false 不改 tab
        val st = state(label = MoodLabel.ANNOYED, intensity = 4, tab = true, setAt = 100L)
        val keep = MoodStateMachine.applyReport(st, MoodReport(intensity = 4, cause = "还是不爽", tab = false), now = 200L)
        assertTrue(keep.state.tab)
        assertTrue(keep.events.none { it.kind == "tab_clear" || it.kind == "tab_set" })

        // report.tab == true 从 false 置 true 并发 tab_set
        val fromFalse = state(label = MoodLabel.ANNOYED, intensity = 4, tab = false, setAt = 100L)
        val set = MoodStateMachine.applyReport(fromFalse, MoodReport(intensity = 4, cause = "没解决", tab = true), now = 200L)
        assertTrue(set.state.tab)
        assertTrue(set.events.any { it.kind == "tab_set" })

        // 已经是 true，再报 true 不重复发 tab_set
        val already = MoodStateMachine.applyReport(set.state, MoodReport(intensity = 4, cause = "没解决", tab = true), now = 300L)
        assertTrue(already.state.tab)
        assertTrue(already.events.none { it.kind == "tab_set" })
    }

    @Test
    fun tab_cleared_only_on_calm_or_mending_with_tab_clear_event() {
        // 仍在 ANNOYED：挂账保留
        val st = state(label = MoodLabel.ANNOYED, intensity = 5, cause = "吵架", tab = true, setAt = 100L)
        val stillAnnoyed = MoodStateMachine.applyReport(st, MoodReport(intensity = 5, cause = "还在气", tab = true), now = 200L)
        assertEquals(MoodLabel.ANNOYED, stillAnnoyed.state.label)
        assertTrue(stillAnnoyed.state.tab)
        assertTrue(stillAnnoyed.events.none { it.kind == "tab_clear" })

        // 降到 CALM：自动清挂账 + tab_clear
        val toCalm = MoodStateMachine.applyReport(st, MoodReport(intensity = 1, cause = "算了"), now = 300L)
        assertEquals(MoodLabel.CALM, toCalm.state.label)
        assertFalse(toCalm.state.tab)
        assertTrue(toCalm.events.any { it.kind == "tab_clear" })

        // 降到 MENDING：自动清挂账 + tab_clear
        val arguing = state(label = MoodLabel.ARGUING, intensity = 6, cause = "争执", tab = true, setAt = 100L)
        val toMending = MoodStateMachine.applyReport(arguing, MoodReport(intensity = 3, cause = "放缓"), now = 200L)
        assertEquals(MoodLabel.MENDING, toMending.state.label)
        assertFalse(toMending.state.tab)
        assertTrue(toMending.events.any { it.kind == "tab_clear" })

        // 仍在 CALM 时收到 tab=true（例如第一轮冒犯还没升档）：挂账要保留，不能被立刻清掉
        val calmWithTab = state(label = MoodLabel.CALM, intensity = 0, tab = false)
        val edge = MoodStateMachine.applyReport(calmWithTab, MoodReport(intensity = 1, cause = "没事", tab = true), now = 100L)
        assertEquals(MoodLabel.CALM, edge.state.label)
        assertTrue(edge.state.tab)
        assertTrue(edge.events.any { it.kind == "tab_set" })
        assertTrue(edge.events.none { it.kind == "tab_clear" })
    }

    @Test
    fun mending_escalating_to_annoyed_on_level_match() {
        val st = state(label = MoodLabel.MENDING, intensity = 2, setAt = 100L)
        val tr = MoodStateMachine.applyReport(st, MoodReport(intensity = 4, cause = "又提起来"), now = 200L)
        assertEquals(MoodLabel.ANNOYED, tr.state.label)
        assertEquals(4, tr.state.intensity)
        assertTrue(tr.events.any { it.kind == "enter" && it.fromLabel == MoodLabel.MENDING && it.toLabel == MoodLabel.ANNOYED })
    }

    @Test
    fun repair_reduces_intensity_and_clears_tab() {
        val st = state(label = MoodLabel.ARGUING, intensity = 7, cause = "吵架", tab = true, setAt = 100L)
        val tr = MoodStateMachine.repair(st, now = 200L, reduceTo = 2)
        assertEquals(MoodLabel.MENDING, tr.state.label)
        assertEquals(2, tr.state.intensity)
        assertFalse(tr.state.tab)
        assertTrue(tr.events.any { it.kind == "repair" })
        assertTrue(tr.events.any { it.kind == "tab_clear" })
    }
}
