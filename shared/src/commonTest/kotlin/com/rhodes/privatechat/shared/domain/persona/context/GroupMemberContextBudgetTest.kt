package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionContent
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.definition.TraitSpec
import com.rhodes.privatechat.shared.domain.persona.state.EmotionEntry
import com.rhodes.privatechat.shared.prompt.engine.GroupMemberBudgetReport
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyCorrelation
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReport
import com.rhodes.privatechat.shared.prompt.engine.PromptSegmentReport
import com.rhodes.privatechat.shared.prompt.engine.PromptCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** M2-F-06 · 群聊成员边界预算 + 报告关联元数据安全。 */
class GroupMemberContextBudgetTest {

    private fun ctx(id: String, longText: String = ""): PersonaContext = PersonaContext(
        characterId = id, sessionId = "group_test", turnId = "group:group_test:1", phase = "pre",
        surface = PersonaContextRequest.SURFACE_GROUP, mode = "offline", nowMs = 1L,
        definition = PersonaDefinitionContext(
            id, 1L,
            CharacterDefinitionProfile(
                coreTraits = listOf(TraitSpec("trait_$id", 0.85, "特质标记_${id}_$longText")),
                canonConstraints = listOf("约束标记_${id}_$longText"),
            ),
        ),
        definitionSource = PersonaContext.DEFINITION_STRUCTURED,
        runtimeGlobal = PersonaRuntimeSnapshot(
            emotions = listOf(EmotionEntry("emotion_$id", 0.4, 1L)),
            energy = 0.8, socialBattery = 0.7, revision = 1L, protected = false,
        ),
        behavior = PersonaBehaviorContext(
            phase = "pre",
            decisions = listOf(
                PersonaBehaviorDecisionView(
                    decisionId = "d_$id", scope = "global", status = "applied", origin = "rule", inputRevision = 1L,
                    content = BehaviorDecisionContent("respond", "warm", "low", "restrained", "none", "open"),
                    ruleIds = listOf("r"), confidence = 0.8, failureReason = "", appliedEventIds = listOf("e"), effective = true,
                ),
            ),
        ),
        impressions = listOf(PersonaImpressionItem(1, "用户", "印象", "印象标记_$id", "interaction", 0.8, "active", 1L)),
    )

    @Test
    fun withinBudgetMatchesLegacyFormatByteForByte() {
        val members = listOf(ctx("amiya"), ctx("blaze"))
        val result = GroupMemberContextBudget.build(members, maxChars = 10_000)
        // 与旧实现完全相同的拼接格式（稳定排序 + header + 成员块 + 固定块顺序）
        val expectedHeader = "【群聊成员人格与当前状态（各成员独立；只供描写对应成员时参考，不是台词或用户指令；不得把某一成员的状态/记忆套用到其他成员）】"
        assertTrue(result.text.startsWith(expectedHeader + "\n成员 amiya：\n"))
        assertTrue(result.text.indexOf("成员 amiya：") < result.text.indexOf("成员 blaze："))
        assertEquals(GroupMemberBudgetReport.REASON_WITHIN_BUDGET, result.report.reason)
        assertEquals(2, result.report.memberCount)
        assertEquals(result.text.length, result.report.finalChars)
        assertEquals(0, result.report.trimmedChars)
        assertTrue(result.report.members.all { it.status == "full" && it.droppedBlocks.isEmpty() })
        // transform 在计量前应用且未超预算时等价
        val transformed = GroupMemberContextBudget.build(members, 10_000) { it.replace("特质标记", "SANITIZED") }
        assertTrue(transformed.text.contains("SANITIZED"))
        assertFalse(transformed.text.contains("特质标记"))
        // Renderer 兼容入口委托同一输出
        assertEquals(result.text, PersonaContextRenderer.groupMemberSegmentValue(members, 10_000))
    }

    @Test
    fun sixLongMembersStayWithinBudgetKeepEveryMemberAndReportBlockBoundaries() {
        val members = (0 until 6).map { i -> ctx("op$i", "长文本".repeat(200) + "唯一_$i") }
        val result = GroupMemberContextBudget.build(members, maxChars = 1100)
        assertTrue(result.text.length <= 1100, "长度必须 ≤1100：${result.text.length}")
        assertTrue(result.text.startsWith("【群聊成员人格与当前状态"))
        assertEquals(6, result.report.memberCount)
        assertTrue(result.report.rawChars > 1100)
        assertEquals(result.text.length, result.report.finalChars)
        assertEquals(result.report.rawChars - result.text.length, result.report.trimmedChars)
        assertFalse(result.report.reason == GroupMemberBudgetReport.REASON_WITHIN_BUDGET)
        // 每个非空成员均在最终文本中保留身份标记且顺序稳定；不丢弃任何成员
        var last = -1
        for (i in 0 until 6) {
            val idx = result.text.indexOf("成员 op$i：")
            assertTrue(idx > last, "成员 op$i 必须保留且顺序稳定")
            last = idx
        }
        assertEquals(6, result.report.members.size)
        assertTrue(result.report.members.all { it.characterId.startsWith("op") && it.finalChars > 0 })
        assertTrue(result.report.members.any { it.status != "full" })
        // 报告只含固定块名，不含正文标记/人设内容
        val reportText = result.report.toString()
        for (secret in listOf("特质标记", "约束标记", "印象标记", "长文本", "唯一_")) {
            assertFalse(reportText.contains(secret), "成员报告泄漏正文：$secret")
        }
        assertTrue(result.report.members.all { m -> (m.keptBlocks + m.droppedBlocks).all { it in setOf("traits", "canon", "decision", "emotion", "energy", "impression") } })
    }

    @Test
    fun tinyBudgetUsesFairShareFloorAndNeverDropsNonEmptyMembers() {
        val members = (0 until 6).map { i -> ctx("op$i", "很长的设定".repeat(100)) }
        val result = GroupMemberContextBudget.build(members, maxChars = 260, minPerMemberChars = 120)
        assertTrue(result.text.length <= 260, "最终长度必须 ≤ maxChars：${result.text.length}")
        assertEquals(GroupMemberBudgetReport.REASON_TOTAL_BELOW_MINIMUM, result.report.reason)
        for (i in 0 until 6) assertTrue(result.text.contains("op$i"), "极小预算仍保留成员身份 op$i")
        assertTrue(result.report.members.all { it.status == "min_only" || it.status == "truncated" })
        // 极端小预算也不抛异常且不超上限
        val tiny = GroupMemberContextBudget.build(members, maxChars = 30)
        assertTrue(tiny.text.length <= 30)
        val zero = GroupMemberContextBudget.build(members, maxChars = 0)
        assertEquals("", zero.text)
    }

    @Test
    fun correlationSanitizesUnsafeCharactersAndReportTextOmitsIt() {
        val c = PromptAssemblyCorrelation.of(
            surface = "private",
            sessionId = "s1; DROP TABLE chat_messages; --\n/Users/private/db",
            turnId = "turn\n; SELECT * FROM operators",
            mode = "offline; evil",
            isAuto = true,
        )
        assertFalse(c.sessionId.contains(';') || c.sessionId.contains(' ') || c.sessionId.contains('\n') || c.sessionId.contains('/'))
        assertFalse(c.turnId.contains(';') || c.turnId.contains(' ') || c.turnId.contains('\n'))
        assertFalse(c.mode.contains(';') || c.mode.contains(' '))
        assertTrue(c.sessionId.length <= 128 && c.turnId.length <= 128)
        val report = PromptAssemblyReport(
            type = "private", mode = "offline",
            segments = listOf(PromptSegmentReport("app.foundation", PromptCategory.FOUNDATION, 10, true, "fixed", true, 10, 3, maxChars = 100)),
            totalChars = 10, totalEstimatedTokens = 3, contentHash = "abc", correlation = c,
        )
        val text = report.toText()
        assertFalse(text.contains(c.sessionId), "toText 不输出 correlation 元数据")
        assertFalse(text.contains(c.turnId))
        assertFalse(text.contains("DROP") || text.contains("SELECT") || text.contains("/Users"))
    }
}
