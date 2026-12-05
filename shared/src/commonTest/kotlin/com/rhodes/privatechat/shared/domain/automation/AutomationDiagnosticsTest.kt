package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 计划诊断 JSON 字段（设置页「计划诊断」子页消费）。 */
class AutomationDiagnosticsTest {

    private val now = 1_765_000_000_000L

    private fun repo(): SettingsRepository = SettingsRepository(PromptTestSettings()).apply {
        autoAiEnabled = true
        dailyProactiveMax = 8
        proactivePerOperatorDailyMax = 2
    }

    @Test
    fun diagnosticsExposePlanStatusesAndBudget() {
        val settings = repo()
        val cycle = DailyContentPlanner.cycleId(now)
        val plan = DailyContentPlanner.DailyPlan(
            cycle = cycle,
            entries = listOf(
                DailyContentPlanner.DailyPlanEntry("private:op1:0", "op1", "阿米娅", DailyContentPlanner.KIND_PRIVATE, now - 60_000, DailyContentPlanner.STATUS_SUCCEEDED, "已发送"),
                DailyContentPlanner.DailyPlanEntry("private:op2:0", "op2", "陈", DailyContentPlanner.KIND_PRIVATE, now + 60_000),
                DailyContentPlanner.DailyPlanEntry("followUp:op2", "op2", "陈", DailyContentPlanner.KIND_FOLLOW_UP, now + 120_000, DailyContentPlanner.STATUS_SKIPPED, "quiet_after_user:刚说过话"),
            ),
        )
        DailyContentPlanner.savePlan(settings, plan)
        settings.putInt(DailyContentPlanner.sentCountKey(cycle), 3)

        val json = AutomationDiagnostics.toJson(settings, now)
        val root = Json.parseToJsonElement(json).jsonObject

        assertEquals(cycle, root["cycle"]!!.jsonPrimitive.content)
        assertEquals(true, root["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, root["planned"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(3, root["entryCount"]!!.jsonPrimitive.int)

        val counts = root["counts"]!!.jsonObject
        assertEquals(1, counts["pending"]!!.jsonPrimitive.int)
        assertEquals(1, counts["succeeded"]!!.jsonPrimitive.int)
        assertEquals(1, counts["skipped"]!!.jsonPrimitive.int)

        val budget = root["budget"]!!.jsonObject
        assertEquals(3, budget["sentToday"]!!.jsonPrimitive.int)
        assertEquals(8, budget["dailyMax"]!!.jsonPrimitive.int)
        assertEquals(2, budget["perOperatorMax"]!!.jsonPrimitive.int)

        val entries = root["entries"]!!.jsonArray
        assertEquals(3, entries.size)
        val skipped = entries.first { it.jsonObject["status"]!!.jsonPrimitive.content == DailyContentPlanner.STATUS_SKIPPED }
        assertTrue(skipped.jsonObject["reason"]!!.jsonPrimitive.content.contains("quiet_after_user"))
        assertTrue(skipped.jsonObject["atLabel"]!!.jsonPrimitive.content.isNotBlank())
    }

    @Test
    fun summaryJsonHasCycleAndByKind() {
        val plan = DailyContentPlanner.DailyPlan(
            cycle = "2026-12-05",
            entries = listOf(
                DailyContentPlanner.DailyPlanEntry("moment:a:0", "a", "A", DailyContentPlanner.KIND_MOMENT, now),
                DailyContentPlanner.DailyPlanEntry("private:b:0", "b", "B", DailyContentPlanner.KIND_PRIVATE, now),
            ),
        )
        val root = Json.parseToJsonElement(AutomationDiagnostics.summaryJson(plan)).jsonObject
        assertEquals("2026-12-05", root["cycle"]!!.jsonPrimitive.content)
        assertEquals(2, root["entryCount"]!!.jsonPrimitive.int)
        val byKind = root["byKind"]!!.jsonObject
        assertEquals(1, byKind[DailyContentPlanner.KIND_MOMENT]!!.jsonPrimitive.int)
        assertEquals(1, byKind[DailyContentPlanner.KIND_PRIVATE]!!.jsonPrimitive.int)
    }
}
