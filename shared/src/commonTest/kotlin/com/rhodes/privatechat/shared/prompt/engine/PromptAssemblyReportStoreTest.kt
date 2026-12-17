package com.rhodes.privatechat.shared.prompt.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M2-F-08-R1-02 · 生产 PromptAssemblyReport 稳定消费者（并发关联/统计/有界/敏感排除）。 */
class PromptAssemblyReportStoreTest {

    private fun report(
        turnId: String,
        surface: String = "private",
        sessionId: String = "s1",
        mode: String = "offline",
        isAuto: Boolean = false,
        isTemp: Boolean = false,
    ): PromptAssemblyReport {
        val c = PromptAssemblyCorrelation.of(surface, sessionId, turnId, mode, if (isAuto) "auto" else mode, isAuto, isTemp)
        return PromptAssemblyReport(
            type = if (surface == "group") "group" else "private",
            mode = mode,
            segments = listOf(
                PromptSegmentReport("app.foundation", PromptCategory.FOUNDATION, 10, true, "fixed", true, 100, 30, 0, maxChars = null),
                PromptSegmentReport("memory.context", PromptCategory.MEMORY, 60, false, "memory", false, 0, 0, 0, skipReason = "budget_exceeded", maxChars = 500),
                PromptSegmentReport("output.narration", PromptCategory.OUTPUT, 92, false, "fixed", true, 80, 24, 20, maxChars = 80),
            ),
            totalChars = 180, totalEstimatedTokens = 54, warnings = listOf("optional_trimmed", "budget_applied"),
            contentHash = "hash", correlation = c,
        )
    }

    @Test
    fun publishesAndRoutesByCorrelationPreservingSkipWarningTrimStats() {
        val store = PromptAssemblyReportStore(maxReports = 8)
        val r1 = report("private:s1:1", surface = "private", sessionId = "s1")
        val r2 = report("group:g1:2", surface = "group", sessionId = "g1", mode = "offline", isAuto = true)
        store.publish(r1)
        store.publish(r2)
        assertEquals(2, store.snapshot().size)
        assertEquals(r1, store.latestFor("private", "s1", "private:s1:1"))
        assertEquals(r2, store.latestFor("group", "g1", "group:g1:2"))
        assertNull(store.latestFor("private", "s1", "missing"))
        assertEquals(r2, store.latest())
        // 统计字段完整保留
        val got = assertNotNull(store.latestFor("group", "g1", "group:g1:2"))
        assertTrue(got.skippedIds.contains("memory.context"))
        assertEquals("budget_exceeded", got.segments.first { it.id == "memory.context" }.skipReason)
        assertEquals(20, got.segments.first { it.id == "output.narration" }.trimmedChars)
        assertEquals(listOf("optional_trimmed", "budget_applied"), got.warnings)
        assertEquals(180, got.totalChars)
        assertEquals(54, got.totalEstimatedTokens)
        assertTrue(got.correlation?.isAuto == true)
        // toText 不泄漏正文/关联 id
        assertTrue(!got.toText().contains("group:g1:2") && !got.toText().contains("g1"))
        // 按 turn 查询返回对应报告（多个 surface 同 turn 也不串）
        assertEquals(listOf(r1), store.latestForTurn("private:s1:1"))
    }

    @Test
    fun concurrentPublishesDoNotLoseOrMixReportsAndStoreIsBounded() = runBlocking {
        val store = PromptAssemblyReportStore(maxReports = 128)
        val inputs = (0 until 40).map { i ->
            report(
                turnId = "t$i",
                surface = if (i % 2 == 0) "private" else "group",
                sessionId = if (i % 2 == 0) "s1" else "g$i",
                isAuto = i % 3 == 0,
            )
        }
        inputs.map { r -> async(Dispatchers.Default) { store.publish(r) } }.awaitAll()
        val snap = store.snapshot()
        assertEquals(40, snap.size)
        assertEquals(40, snap.map { it.correlation?.turnId }.toSet().size)
        for (r in inputs) {
            val c = r.correlation!!
            assertEquals(r, store.latestFor(c.surface, c.sessionId, c.turnId), "并发报告串号/丢失：${c.turnId}")
            assertEquals(r.correlation?.isAuto, store.latestFor(c.surface, c.sessionId, c.turnId)?.correlation?.isAuto)
        }
        val bounded = PromptAssemblyReportStore(maxReports = 5)
        inputs.forEach { bounded.publish(it) }
        assertEquals(5, bounded.snapshot().size)
        assertEquals(listOf("t35", "t36", "t37", "t38", "t39"), bounded.snapshot().map { it.correlation?.turnId })
        bounded.clear()
        assertTrue(bounded.snapshot().isEmpty())
    }

    @Test
    fun diagnosticsJsonIsSanitizedCorrelatedAndIncludesBudgetTimingStats() {
        val store = PromptAssemblyReportStore(maxReports = 4)
        val c = PromptAssemblyCorrelation.of(
            surface = "group", sessionId = "session_secret_abc", turnId = "turn_secret_xyz",
            mode = "offline", templateMode = "auto", isAuto = true, isTempGroup = true,
        )
        val r = PromptAssemblyReport(
            type = "group", mode = "offline",
            segments = listOf(
                PromptSegmentReport("app.foundation", PromptCategory.FOUNDATION, 10, true, "fixed", true, 120, 40, 0, maxChars = null),
                PromptSegmentReport("memory.context", PromptCategory.MEMORY, 60, false, "memory", false, 0, 0, 0, skipReason = "budget_exceeded", maxChars = 600),
                PromptSegmentReport("group.member.context", PromptCategory.PERSONA, 65, false, "persona", true, 900, 300, 200, maxChars = 1100),
            ),
            totalChars = 1020, totalEstimatedTokens = 340, warnings = listOf("optional_trimmed"),
            contentHash = "deadbeefcafebabe", assemblyDurationMs = 17L, assemblyDurationUs = 17_000L, correlation = c,
            memberReport = GroupMemberBudgetReport(
                budgetChars = 1100, headerChars = 60, memberCount = 2, rawChars = 3000, finalChars = 1100, trimmedChars = 1900,
                reason = GroupMemberBudgetReport.REASON_MEMBER_BUDGET_APPLIED,
                members = listOf(
                    GroupMemberReport("阿米娅", 1500, 550, listOf("traits", "canon"), listOf("impression"), GroupMemberReport.STATUS_TRUNCATED, GroupMemberBudgetReport.REASON_MEMBER_BUDGET_APPLIED),
                ),
            ),
        )
        store.publish(r)
        val json = store.diagnosticsJson()
        val hashSession = "s_" + PromptAssemblyReport.fnv1a64Hex("session_secret_abc").take(8)
        val hashTurn = "t_" + PromptAssemblyReport.fnv1a64Hex("turn_secret_xyz").take(8)
        val hashChar = "m_" + PromptAssemblyReport.fnv1a64Hex("阿米娅").take(8)
        for (expected in listOf(
            "\"surface\":\"group\"", "\"mode\":\"offline\"", "\"templateMode\":\"auto\"",
            "\"isAuto\":true", "\"isTempGroup\":true", "\"durationMs\":17", "\"durationUs\":17000", "\"totalChars\":1020",
            "\"totalEstimatedTokens\":340", "\"contentHash\":\"deadbeefcafebabe\"",
            "\"id\":\"memory.context\"", "\"skipReason\":\"budget_exceeded\"", "\"trimmedChars\":200",
            "\"warnings\":[\"optional_trimmed\"]", "\"budgetChars\":1100", "\"memberCount\":2",
            hashSession, hashTurn, hashChar, "\"status\":\"truncated\"",
        )) assertTrue(json.contains(expected), "诊断 JSON 缺少/格式异常：$expected")
        for (secret in listOf("session_secret_abc", "turn_secret_xyz", "阿米娅", "Prompt 正文", "api_key", "/Users/")) {
            assertTrue(!json.contains(secret), "诊断 JSON 泄漏敏感/完整标识：$secret")
        }
        assertTrue(json.startsWith("["))
        // 限条数
        repeat(5) { store.publish(r) }
        val limited = store.diagnosticsJson(limit = 2)
        assertEquals(2, Regex("\"engine\"").findAll(limited).count())
    }

    @Test
    fun sinkExceptionIsolationAndSafePayloadNeverContainPromptContent() {
        // 自定义 sink 抛异常时 publishPromptAssemblyReport 不抛
        val throwing = PromptAssemblySink { throw IllegalStateException("boom secret") }
        publishPromptAssemblyReport(throwing, report("t"))
        // 正常 store 的报告对象不含正文/密钥占位
        val store = PromptAssemblyReportStore()
        store.publish(report("private:s1:9"))
        val r = assertNotNull(store.latest())
        val text = r.toString() + r.toText() + r.correlation.toString() + r.memberReport.toString()
        for (secret in listOf("password", "api_key", "sk-", "SELECT ", "/Users/", "chat_messages")) {
            assertTrue(!text.contains(secret), "报告不得含敏感内容：$secret")
        }
    }
}
