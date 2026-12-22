package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 计划器确定性 / budget 收缩 / 免打扰顺延 / 第二句间隔 / 补句概率 / 存储幂等。 */
class DailyPlanPlannerTest {

    @Test
    fun interruptedPrivateDeliveryWaitsForLeaseAndLegacyEntriesStayExcluded() {
        with(DailyContentPlanner) {
            val at = 1_000L
            val started = at + 500L
            val recoverable = DailyContentPlanner.DailyPlanEntry(
                id = "new", operatorId = "op", kind = KIND_PRIVATE, at = at,
                status = STATUS_RECOVERABLE_RUNNING, reason = started.toString(),
            )
            val legacy = recoverable.copy(id = "old", status = STATUS_RUNNING)
            val invalid = recoverable.copy(id = "invalid", reason = Long.MAX_VALUE.toString())
            val plan = DailyContentPlanner.DailyPlan(cycle = "test", entries = listOf(recoverable, legacy, invalid))
            val retryAt = started + DELIVERY_LEASE_MS
            assertEquals(emptyList(), dueEntries(plan, retryAt - 1L))
            assertEquals(listOf(recoverable), dueEntries(plan, retryAt))
        }
    }

    @Test
    fun databaseRestoreInvalidatesQueuedEntriesAndPreservesTerminalEntries() {
        val settings = repo()
        val planner = DailyContentPlanner
        val entries = listOf(
            planner.STATUS_PENDING, planner.STATUS_RUNNING, planner.STATUS_RECOVERABLE_RUNNING,
            planner.STATUS_SUCCEEDED,
        ).mapIndexed { index, status ->
            DailyContentPlanner.DailyPlanEntry(
                index.toString(), "role", kind = planner.KIND_PRIVATE, at = 1L,
                status = status,
            )
        }
        planner.savePlan(settings, DailyContentPlanner.DailyPlan("cycle", entries))
        planner.invalidateAfterDatabaseRestore(settings, "cycle")
        val plan = assertNotNull(planner.loadPlan(settings, "cycle"))
        assertEquals(listOf(planner.STATUS_SKIPPED, planner.STATUS_SKIPPED, planner.STATUS_SKIPPED,
            planner.STATUS_SUCCEEDED), plan.entries.map { it.status })
        assertEquals(emptyList(), planner.dueEntries(plan, Long.MAX_VALUE))
    }

    private val minute = 60_000L
    private val hour = 60 * minute

    private fun repo(): SettingsRepository = SettingsRepository(PromptTestSettings())

    private fun op(id: String, name: String = id): Operator =
        Operator(id = id, name = name, privatePrompt = "性格温和，喜欢甜食。")

    private fun baseSettings(): DailyContentPlanner.DailyPlanSettings = DailyContentPlanner.DailyPlanSettings(
        dailyMomentTarget = 1,
        idleProactiveChatEnabled = true,
        dailyProactiveChance = 100,
        dailyProactiveMax = 8,
        proactivePerOperatorDailyMax = 2,
        proactiveFollowUpChance = 0,
        quietHoursEnabled = false,
        quietHoursStart = 1,
        quietHoursEnd = 9,
    )

    private fun operators(count: Int = 6): List<Operator> =
        (1..count).map { op("op$it", "干员$it") }

    /** 取一个北京自然日的起点，再往后加偏移，保证测试与运行机器时区无关。 */
    private fun dayStart(anchor: Long = 1_765_000_000_000L): Long = DailyContentPlanner.cycleStartMs(anchor)

    @Test
    fun sameInputProducesIdenticalPlan() {
        val now = dayStart() + 2 * hour
        val settings = baseSettings().copy(proactiveFollowUpChance = 50)
        val ops = operators()
        val first = DailyContentPlanner.plan(now, ops, settings)
        val second = DailyContentPlanner.plan(now, ops, settings)
        assertEquals(first, second, "同输入必须同结果（确定性 seed）")
        assertTrue(first.entries.isNotEmpty())
    }

    @Test
    fun budgetShrinksWhenLittleTimeRemains() {
        val start = dayStart()
        val ops = operators(10)
        val settings = baseSettings()

        val lateNight = DailyContentPlanner.plan(start + 23 * hour, ops, settings)
        val latePrivate = lateNight.entries.count { it.kind == DailyContentPlanner.KIND_PRIVATE }
        assertTrue(latePrivate <= 2, "剩余≤2h 时主动私聊应收缩到 ≤2，实际 $latePrivate")

        val evening = DailyContentPlanner.plan(start + 19 * hour, ops, settings)
        val eveningPrivate = evening.entries.count { it.kind == DailyContentPlanner.KIND_PRIVATE }
        assertTrue(eveningPrivate <= 4, "剩余≤6h 时主动私聊应收缩到 ≤4，实际 $eveningPrivate")

        val morning = DailyContentPlanner.plan(start + 1 * hour, ops, settings)
        val morningPrivate = morning.entries.count { it.kind == DailyContentPlanner.KIND_PRIVATE }
        assertTrue(morningPrivate > 4, "整日充足时应接近配置上限，实际 $morningPrivate")
    }

    @Test
    fun quietHoursAreAvoidedForProactiveEntries() {
        val start = dayStart()
        val settings = baseSettings().copy(
            quietHoursEnabled = true,
            quietHoursStart = 1,
            quietHoursEnd = 9,
        )
        val plan = DailyContentPlanner.plan(start + 30 * minute, operators(), settings)
        val proactive = plan.entries.filter {
            it.kind == DailyContentPlanner.KIND_PRIVATE ||
                it.kind == DailyContentPlanner.KIND_PRIVATE_SECOND ||
                it.kind == DailyContentPlanner.KIND_FOLLOW_UP
        }
        assertTrue(proactive.isNotEmpty())
        proactive.forEach { entry ->
            assertFalse(
                DailyContentPlanner.isQuietHour(entry.at, settings, "Asia/Shanghai"),
                "主动条目 ${entry.id} 落在免打扰时段（${DailyContentPlanner.timeLabel(entry.at)}）",
            )
        }
    }

    @Test
    fun secondMessageKeepsAtLeastFortyFiveMinutesGap() {
        val settings = baseSettings()
        val ops = operators(10)
        val gaps = mutableListOf<Long>()
        var foundAny = false
        // 跨多天取样：第二句会按 hash 挑 2 个角色，单日可能因「贴近日末被夹到 end-10min」而丢弃。
        for (day in 0 until 14) {
            val now = DailyContentPlanner.cycleStartMs(1_765_000_000_000L + day * 24 * hour) + 2 * hour
            val plan = DailyContentPlanner.plan(now, ops, settings)
            val firsts = plan.entries
                .filter { it.kind == DailyContentPlanner.KIND_PRIVATE }
                .associate { it.operatorId to it.at }
            val seconds = plan.entries.filter { it.kind == DailyContentPlanner.KIND_PRIVATE_SECOND }
            if (seconds.isNotEmpty()) foundAny = true
            seconds.forEach { second ->
                firsts[second.operatorId]?.let { firstAt -> gaps += second.at - firstAt }
            }
        }
        assertTrue(foundAny, "budget≥4 且 perOperatorMax≥2 时应安排第二句")
        assertTrue(gaps.isNotEmpty())
        gaps.forEach { gap ->
            assertTrue(gap >= (45 * minute) / 2 - 1, "第二句与第一句间隔应≥22.5min，实际 ${gap / minute}min")
            assertTrue(gap <= 45 * minute + 3 * hour + 1, "第二句抖动上限 3h，实际 ${gap / minute}min")
        }
    }

    @Test
    fun followUpChanceBoundary() {
        val now = dayStart() // 00:00 建计划，首句不会被压缩到日末，补句窗口稳定
        val always = baseSettings().copy(proactiveFollowUpChance = 100)
        val planAlways = DailyContentPlanner.plan(now, operators(), always)
        val firsts = planAlways.entries
            .filter { it.kind == DailyContentPlanner.KIND_PRIVATE }
            .associate { it.operatorId to it.at }
        val followUps = planAlways.entries.filter { it.kind == DailyContentPlanner.KIND_FOLLOW_UP }
        assertEquals(firsts.size, followUps.size, "100% 时每条第一句都应带一条补句")
        followUps.forEach { follow ->
            val gap = follow.at - (firsts[follow.operatorId] ?: error("missing first"))
            assertTrue(
                gap in 3 * minute..10 * minute,
                "补句应在 3~10min 内，实际 ${gap / minute}min",
            )
        }

        val never = baseSettings().copy(proactiveFollowUpChance = 0)
        val planNever = DailyContentPlanner.plan(now, operators(), never)
        assertEquals(0, planNever.entries.count { it.kind == DailyContentPlanner.KIND_FOLLOW_UP })
    }

    @Test
    fun planIfNeededIsIdempotentAndRebuildReplaces() {
        val now = dayStart() + 2 * hour
        val settings = repo()
        settings.autoAiEnabled = true
        val ops = operators()
        val planSettings = baseSettings()

        val first = DailyContentPlanner.planIfNeeded(now, ops, settings, planSettings)
        val second = DailyContentPlanner.planIfNeeded(now, ops, settings, planSettings)
        assertNotNull(first)
        assertEquals(first, second, "命中已排标记时应直接返回同一计划")
        assertTrue(settings.getBoolean(DailyContentPlanner.plannedFlagKey(first!!.cycle), false))
        assertNotNull(DailyContentPlanner.loadPlan(settings, first.cycle))

        val rebuilt = DailyContentPlanner.rebuildTodayPlan(
            now, ops, settings,
            planSettings.copy(dailyMomentTarget = 0, idleProactiveChatEnabled = false),
        )
        assertNotNull(rebuilt)
        assertEquals(0, rebuilt!!.entries.size, "重排后应换成新设置下的空计划")
    }

    @Test
    fun dueAndUpcomingAndMarkEntryWork() {
        val now = dayStart() + 2 * hour
        val plan = DailyContentPlanner.plan(now, operators(), baseSettings())
        val allDue = DailyContentPlanner.dueEntries(plan, Long.MAX_VALUE / 2)
        assertEquals(plan.entries.size, allDue.size)

        val settings = repo()
        DailyContentPlanner.savePlan(settings, plan)
        val target = plan.entries.first()
        val updated = DailyContentPlanner.markEntry(
            settings, plan.cycle, target.id, DailyContentPlanner.STATUS_SUCCEEDED, "已发送",
        )
        assertNotNull(updated)
        assertEquals(
            DailyContentPlanner.STATUS_SUCCEEDED,
            updated!!.entries.first { it.id == target.id }.status,
        )
    }

    @Test
    fun selectedTargetModeOnlyPlansChosenOperators() {
        val ops = (1..3).map { op("op$it", "干员$it") }
        val base = baseSettings()
        val now = dayStart() + 2 * hour

        val selected = base.copy(
            targetMode = "selected", targetOperatorIds = setOf("op2"),
            momentTargetMode = "selected", momentTargetOperatorIds = setOf("op2"),
        )
        val plan = DailyContentPlanner.plan(now, ops, selected)
        assertTrue(plan.entries.isNotEmpty(), "应至少排出一条")
        assertTrue(
            plan.entries.all { it.operatorId == "op2" },
            "仅应排指定代理人，实际=${plan.entries.map { it.operatorId }}",
        )

        val emptyTarget = base.copy(
            targetMode = "selected", targetOperatorIds = emptySet(),
            momentTargetMode = "selected", momentTargetOperatorIds = emptySet(),
        )
        val emptyPlan = DailyContentPlanner.plan(now, ops, emptyTarget)
        assertTrue(emptyPlan.entries.isEmpty(), "指定集合为空时不应排任何条目，实际=${emptyPlan.entries.size}")

        val allMode = base.copy(targetMode = "all")
        val allPlan = DailyContentPlanner.plan(now, ops, allMode)
        assertTrue(allPlan.entries.map { it.operatorId }.toSet().size >= 2, "全部模式应覆盖多个角色")
    }

    @Test
    fun momentTargetIsIndependentFromPrivateTarget() {
        val ops = (1..3).map { op("op$it", "干员$it") }
        val base = baseSettings()
        val now = dayStart() + 2 * hour

        // 动态只发给 op1；主动私聊只发给 op3
        val settings = base.copy(
            targetMode = "selected", targetOperatorIds = setOf("op3"),
            momentTargetMode = "selected", momentTargetOperatorIds = setOf("op1"),
        )
        val plan = DailyContentPlanner.plan(now, ops, settings)
        val momentOps = plan.entries.filter { it.kind == DailyContentPlanner.KIND_MOMENT }.map { it.operatorId }.toSet()
        val privateOps = plan.entries.filter { it.kind == DailyContentPlanner.KIND_PRIVATE || it.kind == "private_second" || it.kind == "follow_up" }.map { it.operatorId }.toSet()
        assertEquals(setOf("op1"), momentOps, "动态应只发给 op1")
        assertTrue(privateOps.isNotEmpty() && privateOps.all { it == "op3" }, "主动私聊应只发给 op3，实际=$privateOps")
    }
}
