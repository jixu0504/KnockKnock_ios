package com.rhodes.privatechat.shared.prompt.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M1-B · PromptAssembler：排序、过滤、条件、依赖、单段上限、总预算、核心段保护、报告。
 */
class PromptAssemblerTest {

    private val estimator = TokenBudgetEstimator()

    private fun registryWith(vararg specs: Pair<PromptSegmentSpec, String>): PromptRegistry {
        val r = PromptRegistry()
        for ((spec, content) in specs) {
            r.register(spec, PromptSegmentContent { content })
        }
        return r
    }

    private fun ctx(values: Map<String, String> = emptyMap(), flags: Map<String, Boolean> = emptyMap()) =
        PromptAssemblyContext(type = "private", mode = "offline", values = values, flags = flags)

    @Test
    fun assemblesInPriorityOrderWithSeparatorAndConsistentReport() {
        val reg = registryWith(
            PromptSegmentSpec("c.last", PromptCategory.MEMORY, priority = 30) to "CCC",
            PromptSegmentSpec("a.first", PromptCategory.FOUNDATION, priority = 10) to "AAA",
            PromptSegmentSpec("b.second", PromptCategory.PERSONA, priority = 20) to "BBB",
        )
        val result = PromptAssembler(reg, estimator).assemble(ctx())
        assertEquals("AAA\n\nBBB\n\nCCC", result.text)
        assertEquals(listOf("a.first", "b.second", "c.last"), result.report.includedIds)
        assertEquals(3, result.report.segments.size)
        assertEquals(result.text.length, result.report.totalChars)
        assertEquals(estimator.estimatedTokens(result.text), result.report.totalEstimatedTokens)
        assertEquals("estimated", result.report.tokenCounting)
        assertEquals(PromptAssemblyReport.fnv1a64Hex(result.text), result.report.contentHash)
        assertTrue(result.report.warnings.isEmpty())
    }

    @Test
    fun skipsConditionFalseEmptyAndMissingDependencySegments() {
        val reg = PromptRegistry()
        reg.register(
            PromptSegmentSpec("a.cond", PromptCategory.SCENE, priority = 10, condition = PromptSegmentCondition { false }),
            PromptSegmentContent { "COND" },
        )
        reg.register(
            PromptSegmentSpec("b.dep", PromptCategory.SCENE, priority = 20, dependsOn = listOf("a.cond")),
            PromptSegmentContent { "DEP" },
        )
        reg.register(PromptSegmentSpec("c.empty", PromptCategory.SCENE, priority = 30), PromptSegmentContent { "   " })
        reg.register(PromptSegmentSpec("d.ok", PromptCategory.SCENE, priority = 40), PromptSegmentContent { "OK" })

        val result = PromptAssembler(reg, estimator).assemble(ctx())
        assertEquals("OK", result.text)
        val byId = result.report.segments.associateBy { it.id }
        assertEquals("condition_false", byId["a.cond"]?.skipReason)
        assertEquals("missing_dependency:a.cond", byId["b.dep"]?.skipReason)
        assertEquals("empty", byId["c.empty"]?.skipReason)
        assertEquals(listOf("d.ok"), result.report.includedIds)
        assertEquals(listOf("a.cond", "b.dep", "c.empty"), result.report.skippedIds)
    }

    @Test
    fun satisfiedDependencyIsIncluded() {
        val reg = registryWith(
            PromptSegmentSpec("a.base", PromptCategory.FOUNDATION, priority = 10) to "A",
            PromptSegmentSpec("b.dep", PromptCategory.PERSONA, priority = 20, dependsOn = listOf("a.base")) to "B",
        )
        val result = PromptAssembler(reg, estimator).assemble(ctx())
        assertEquals("A\n\nB", result.text)
        assertTrue(result.report.warnings.isEmpty())
    }

    @Test
    fun deprecatedDependencyOnLaterPriorityIsReportedAsMissing() {
        // 依赖只能指向更早优先级的段
        val reg = registryWith(
            PromptSegmentSpec("b.early", PromptCategory.PERSONA, priority = 10, dependsOn = listOf("c.late")) to "B",
            PromptSegmentSpec("c.late", PromptCategory.MEMORY, priority = 20) to "C",
        )
        val result = PromptAssembler(reg, estimator).assemble(ctx())
        assertEquals("C", result.text)
        assertEquals("missing_dependency:c.late", result.report.segments.first { it.id == "b.early" }.skipReason)
    }

    @Test
    fun modeAndTypeFilteredSegmentsAreNotInReport() {
        val reg = PromptRegistry()
        reg.register(PromptSegmentSpec("a.all", PromptCategory.SCENE, priority = 10), PromptSegmentContent { "ALL" })
        reg.register(
            PromptSegmentSpec("b.offlineOnly", PromptCategory.SCENE, priority = 20, modes = setOf("offline")),
            PromptSegmentContent { "OFF" },
        )
        reg.register(
            PromptSegmentSpec("c.groupOnly", PromptCategory.SCENE, priority = 30, type = "group"),
            PromptSegmentContent { "GRP" },
        )
        val result = PromptAssembler(reg, estimator).assemble(PromptAssemblyContext(type = "private", mode = "online"))
        assertEquals("ALL", result.text)
        assertEquals(listOf("a.all"), result.report.segments.map { it.id })
    }

    @Test
    fun budgetDropsOptionalSegmentsFromLowestPriorityFirst() {
        val reg = registryWith(
            PromptSegmentSpec("a.core", PromptCategory.FOUNDATION, priority = 10, required = true) to "CORE",
            PromptSegmentSpec("b.opt1", PromptCategory.PERSONA, priority = 20) to "OPT1",
            PromptSegmentSpec("c.opt2", PromptCategory.MEMORY, priority = 30) to "OPT2",
        )
        // 全部：CORE\n\nOPT1\n\nOPT2 = 4+2+4+2+4 = 16 字符；预算 13 → 丢 c.opt2（16-6=10 ≤ 13）
        val result = PromptAssembler(reg, estimator).assemble(ctx(), PromptBudget(maxChars = 13))
        assertEquals("CORE\n\nOPT1", result.text)
        val byId = result.report.segments.associateBy { it.id }
        assertEquals(true, byId["a.core"]?.included)
        assertEquals(true, byId["b.opt1"]?.included)
        assertEquals(false, byId["c.opt2"]?.included)
        assertEquals("budget_exceeded", byId["c.opt2"]?.skipReason)
        assertTrue(result.report.warnings.isEmpty())
        assertEquals(13, result.report.budget?.maxChars)
    }

    @Test
    fun budgetDropsSeveralOptionalSegmentsUntilFit() {
        val reg = registryWith(
            PromptSegmentSpec("a.core", PromptCategory.FOUNDATION, priority = 10, required = true) to "CORE",
            PromptSegmentSpec("b.opt1", PromptCategory.PERSONA, priority = 20) to "OPT1",
            PromptSegmentSpec("c.opt2", PromptCategory.MEMORY, priority = 30) to "OPT2",
        )
        // 预算 10："CORE\n\nOPT1" 恰好 10 字符 → 两个都保留
        val fit = PromptAssembler(reg, estimator).assemble(ctx(), PromptBudget(maxChars = 10))
        assertEquals("CORE\n\nOPT1", fit.text)
        // 预算 9："CORE\n\nOPT1"（10）超出 → 再丢 b.opt1，只剩核心段
        val result = PromptAssembler(reg, estimator).assemble(ctx(), PromptBudget(maxChars = 9))
        assertEquals("CORE", result.text)
        assertEquals(listOf("a.core"), result.report.includedIds)
        assertEquals("budget_exceeded", result.report.segments.first { it.id == "b.opt1" }.skipReason)
        assertEquals("budget_exceeded", result.report.segments.first { it.id == "c.opt2" }.skipReason)
    }

    @Test
    fun coreSegmentsAreNeverDroppedOrTruncatedByBudget() {
        val reg = registryWith(
            PromptSegmentSpec("a.core", PromptCategory.FOUNDATION, priority = 10, required = true, maxChars = 3) to "CORETEXT",
            PromptSegmentSpec("b.opt", PromptCategory.MEMORY, priority = 20) to "OPTIONAL",
        )
        val result = PromptAssembler(reg, estimator).assemble(ctx(), PromptBudget(maxChars = 2))
        // 核心段原样保留（不被 maxChars=3 截断，也不因预算=2 被丢弃）
        assertTrue(result.text.startsWith("CORETEXT"))
        val core = result.report.segments.first { it.id == "a.core" }
        assertEquals(true, core.included)
        assertEquals(8, core.chars)
        assertEquals(0, core.trimmedChars)
        assertTrue(result.report.warnings.contains("required_segment_exceeds_max_chars:a.core"))
        assertTrue(result.report.warnings.contains("core_budget_exceeded"))
        val opt = result.report.segments.first { it.id == "b.opt" }
        assertFalse(opt.included)
        assertEquals("budget_exceeded", opt.skipReason)
    }

    @Test
    fun optionalSegmentOverMaxCharsIsTrimmedAndReported() {
        val reg = registryWith(
            PromptSegmentSpec("a.opt", PromptCategory.MEMORY, priority = 10, maxChars = 5) to "0123456789",
        )
        val result = PromptAssembler(reg, estimator).assemble(ctx())
        assertEquals("01234", result.text)
        val row = result.report.segments.first { it.id == "a.opt" }
        assertEquals(5, row.chars)
        assertEquals(5, row.trimmedChars)
        assertEquals(5, row.maxChars)
    }

    @Test
    fun estimatedTokenBudgetIsEnforcedSeparatelyFromCharBudget() {
        val reg = registryWith(
            PromptSegmentSpec("a.core", PromptCategory.FOUNDATION, priority = 10, required = true) to "核心",
            PromptSegmentSpec("b.opt", PromptCategory.MEMORY, priority = 20) to "可选内容",
        )
        // 全部文本 = "核心\n\n可选内容"：字符 6+2+4=... 非 ASCII 每字权重 2 → 估算 token > 6
        val full = PromptAssembler(reg, estimator).assemble(ctx())
        val fullTokens = full.report.totalEstimatedTokens
        val result = PromptAssembler(reg, estimator).assemble(ctx(), PromptBudget(maxEstimatedTokens = fullTokens - 1))
        assertEquals("核心", result.text)
        assertEquals(null, result.report.budget?.maxChars)
        assertTrue(result.report.budget?.maxEstimatedTokens == fullTokens - 1)
    }

    @Test
    fun searchActualValuesFlowThroughDefaultRegistry() {
        val reg = PromptRegistry.default()
        val result = PromptAssembler(reg, estimator).assemble(
            PromptAssemblyContext(
                type = "private",
                mode = "offline",
                values = mapOf(
                    "app.foundation" to "FOUNDATION",
                    "persona.identity" to "IDENTITY",
                    "memory.context" to "MEMORY",
                    "output.contract" to "CONTRACT",
                ),
            ),
        )
        assertEquals("FOUNDATION\n\nIDENTITY\n\nMEMORY\n\nCONTRACT", result.text)
        assertEquals(
            listOf("app.foundation", "persona.identity", "memory.context", "output.contract"),
            result.report.includedIds,
        )
        // 其余 13 个语义段因内容为空被跳过
        assertEquals(13, result.report.skippedIds.size)
        assertTrue(result.report.segments.filter { !it.included }.all { it.skipReason == "empty" })
    }
}
