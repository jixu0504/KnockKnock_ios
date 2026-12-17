package com.rhodes.privatechat.shared.prompt.engine

import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M1-B · 报告文本、Token 估算器、Prompt Engine V2 开关（默认 false）。
 */
class PromptAssemblyReportTest {

    @Test
    fun tokenEstimatorMatchesLegacyFormulaAndIsLabelledEstimated() {
        val e = TokenBudgetEstimator()
        assertEquals(0, e.estimatedTokens(""))
        assertEquals(6, e.estimatedTokens("hello")) // 5*1.2 = 6.0
        assertEquals(4, e.estimatedTokens("你好")) // 4*1.2 = 4.8 → 4
        assertEquals(3, e.estimatedTokens("a你")) // 3*1.2 = 3.6 → 3
    }

    @Test
    fun reportTextListsIncludedSkippedAndEstimateMarker() {
        val reg = PromptRegistry()
        reg.register(
            PromptSegmentSpec("app.foundation", PromptCategory.FOUNDATION, priority = 10, required = true),
            PromptSegmentContent { "FOUNDATION" },
        )
        reg.register(
            PromptSegmentSpec("memory.context", PromptCategory.MEMORY, priority = 60),
            PromptSegmentContent { "" },
        )
        reg.register(
            PromptSegmentSpec("persona.identity", PromptCategory.PERSONA, priority = 20, required = true),
            PromptSegmentContent { "IDENTITY" },
        )
        val result = PromptAssembler(reg, TokenBudgetEstimator()).assemble(
            PromptAssemblyContext(type = "private", mode = "offline"),
            PromptBudget(maxChars = 4000, maxEstimatedTokens = 6000),
        )
        val text = result.report.toText()
        assertTrue(text.startsWith("Prompt Assembly Report (prompt-engine-v2)"))
        assertTrue(text.contains("type=private mode=offline"))
        assertTrue(text.contains("[+] app.foundation"))
        assertTrue(text.contains("required"))
        assertTrue(text.contains("src=builtin"))
        assertTrue(text.contains("[-] memory.context"))
        assertTrue(text.contains("skip=empty"))
        assertTrue(text.contains("totalChars="))
        assertTrue(text.contains("estimatedTokens="))
        assertTrue(text.contains("(estimated, not exact tokenizer)"))
        assertTrue(text.contains("budget=chars=4000 estimatedTokens=6000"))
        assertTrue(text.contains("hash="))
        assertTrue(!text.contains("warnings="))
    }

    @Test
    fun reportTextIncludesWarningsWhenPresent() {
        val reg = PromptRegistry()
        reg.register(
            PromptSegmentSpec("a.core", PromptCategory.FOUNDATION, priority = 10, required = true),
            PromptSegmentContent { "ABCDEFGHIJ" },
        )
        val result = PromptAssembler(reg, TokenBudgetEstimator()).assemble(
            PromptAssemblyContext(type = "private", mode = "online"),
            PromptBudget(maxChars = 3),
        )
        val text = result.report.toText()
        assertTrue(text.contains("warnings=core_budget_exceeded"))
        assertEquals(listOf("a.core"), result.report.includedIds)
        assertTrue(result.report.skippedIds.isEmpty())
    }

    @Test
    fun fnv1a64HexMatchesKnownVectorsAndIsStable() {
        assertEquals("a430d84680aabd0b", PromptAssemblyReport.fnv1a64Hex("hello"))
        assertEquals("af63dc4c8601ec8c", PromptAssemblyReport.fnv1a64Hex("a"))
        assertEquals(PromptAssemblyReport.fnv1a64Hex("同样的输入"), PromptAssemblyReport.fnv1a64Hex("同样的输入"))
        assertEquals(16, PromptAssemblyReport.fnv1a64Hex("").length)
    }

    @Test
    fun promptEngineV2FlagDefaultsToTrueAndCanBeToggled() {
        val repo = SettingsRepository(PromptTestSettings())
        assertTrue(repo.promptEngineV2Enabled, "Prompt Engine V2 现为正式功能，默认开启")
        assertTrue(PromptAssembler.isEnabled(repo))
        assertEquals("prompt_engine_v2_enabled", PromptAssembler.FLAG_KEY)
        assertTrue(PromptAssembler.DEFAULT_ENABLED)

        repo.promptEngineV2Enabled = false
        assertFalse(repo.promptEngineV2Enabled)
        assertFalse(PromptAssembler.isEnabled(repo))
    }
}
