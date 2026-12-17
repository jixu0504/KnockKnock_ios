package com.rhodes.privatechat.shared.prompt.engine

import com.rhodes.privatechat.shared.prompt.PromptModuleDefaults
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.prompt.contract.GroupPromptContractText
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M1-D-B · 群聊 Segment 注册表：构建、唯一性、顺序、模式过滤、临时群条件、契约/清单引用、required 保护、映射自检。
 */
class GroupPromptSegmentsTest {

    private val expectedOfflineOrder = listOf(
        "app.foundation", "behavior.base", "scene.mode", "persona.identity", "scene.temp_group",
        "relationship.context", "memory.context", "knowledge.context", "user.profile",
        "voice.plf", "output.contract", "output.narration", "language.mode", "output.checklist",
    )

    private fun settings(): SettingsRepository = SettingsRepository(PromptTestSettings())

    private fun ctx(
        values: Map<String, String> = emptyMap(),
        flags: Map<String, Boolean> = emptyMap(),
        mode: String = "offline",
    ) = PromptAssemblyContext(type = "group", mode = mode, values = values, flags = flags)

    @Test
    fun defaultRegistryBuildsSuccessfullyWithUniqueIds() {
        val registry = GroupPromptSegments.registry()
        val all = registry.all()
        assertEquals(14, all.size)
        assertEquals(14, all.map { it.spec.id }.toSet().size)
        assertEquals(GroupPromptSegments.SPECS.map { it.id }, all.map { it.spec.id })
        // 不注册候选表里“没有独立 system 来源”的 scene.continuity
        assertTrue(all.none { it.spec.id == "scene.continuity" })
        // 所有 spec 都是 group 专用 type（不会把私聊/群聊混用）
        assertTrue(all.all { it.spec.type == "group" })
    }

    @Test
    fun orderIsStableAndSortedByPriority() {
        val registry = GroupPromptSegments.registry()
        assertEquals(expectedOfflineOrder, registry.candidates("group", "offline").map { it.spec.id })
        val priorities = GroupPromptSegments.SPECS.map { it.priority }
        assertEquals(priorities.sorted(), priorities)
        // 同一 registry 多次 candidates 结果一致
        assertEquals(
            registry.candidates("group", "offline").map { it.spec.id },
            registry.candidates("group", "offline").map { it.spec.id },
        )
    }

    @Test
    fun fourModesFilterNarrationCorrectly() {
        val registry = GroupPromptSegments.registry()
        val online = registry.candidates("group", "online").map { it.spec.id }
        val offline = registry.candidates("group", "offline").map { it.spec.id }
        val director = registry.candidates("group", "director").map { it.spec.id }
        assertTrue("output.narration" !in online, "online 模式不得注入旁白协议")
        assertTrue("output.narration" in offline)
        assertTrue("output.narration" in director)
        val expectedOffline = online.toMutableList().apply { add(indexOf("language.mode"), "output.narration") }
        assertEquals(expectedOffline, offline)
        assertEquals(offline, director)
        // online 模式也不出现旁白相关文本（无 narration 段 → 组装系统文本不含【旁白硬规则】）
        val r = PromptAssembler(registry).assemble(
            ctx(
                values = mapOf(
                    "app.foundation" to "F",
                    "persona.identity" to "T",
                    "output.contract" to GroupPromptContractText.unified("online", settings()),
                    "output.narration" to PromptModuleDefaults.narrationProtocol("online"),
                ),
                mode = "online",
            ),
        )
        assertTrue(!r.text.contains("【旁白硬规则】"))
    }

    @Test
    fun autoTemplateModeDoesNotChangeSegmentMode() {
        // Legacy：auto 轮次把真实 mode 传给所有块，只有 templateMode 变成 "auto"
        assertEquals("auto", GroupPromptSegments.templateMode("offline", isAuto = true))
        assertEquals("auto", GroupPromptSegments.templateMode("online", isAuto = true))
        assertEquals("auto", GroupPromptSegments.templateMode("director", isAuto = true))
        assertEquals("offline", GroupPromptSegments.templateMode("offline", isAuto = false))
        val registry = GroupPromptSegments.registry()
        // 实际调用方对 auto 轮次仍用真实 mode 过滤；直接把 "auto" 当 segment mode 不会被当作 offline 或 online
        val autoAsMode = registry.candidates("group", "auto").map { it.spec.id }
        val offline = registry.candidates("group", "offline").map { it.spec.id }
        assertTrue(autoAsMode != offline, "auto 不能被简单当作 offline")
        assertTrue("output.narration" !in autoAsMode)
        // 真实模式为 offline 的 auto 轮 → 段集合与 offline 一致（模板内容由 persona.identity 的 values 决定）
        assertEquals(offline, registry.candidates("group", GroupPromptSegments.templateMode("offline", isAuto = false)).map { it.spec.id })
    }

    @Test
    fun tempGroupSegmentFollowsIsTempGroupFlag() {
        val registry = GroupPromptSegments.registry()
        val baseValues = mapOf(
            "app.foundation" to "F",
            "persona.identity" to "T",
            "output.contract" to "C",
            "scene.temp_group" to "TEMP-CTX",
        )
        val normal = PromptAssembler(registry).assemble(ctx(baseValues))
        assertTrue(!normal.text.contains("TEMP-CTX"))
        assertEquals("condition_false", normal.report.segments.first { it.id == "scene.temp_group" }.skipReason)

        val temp = PromptAssembler(registry).assemble(
            ctx(baseValues, flags = mapOf(GroupPromptSegments.FLAG_IS_TEMP_GROUP to true)),
        )
        assertTrue(temp.text.contains("TEMP-CTX"))
        val idxTemp = temp.text.indexOf("TEMP-CTX")
        assertTrue(temp.text.indexOf("T") < idxTemp && idxTemp < temp.text.indexOf("C"), "临时群块应位于模板之后、契约之前")
        assertEquals(true, temp.report.segments.first { it.id == "scene.temp_group" }.included)
    }

    @Test
    fun outputContractSegmentCarriesGroupPromptContractText() {
        val s = settings()
        val unified = GroupPromptContractText.unified("offline", s)
        val registry = GroupPromptSegments.registry()
        val result = PromptAssembler(registry).assemble(
            ctx(mapOf("output.contract" to unified) + requiredValues(s)),
        )
        val segment = result.segments.first { it.spec.id == "output.contract" }
        assertTrue(segment.included)
        assertEquals(unified, segment.content)
        assertEquals("output.contract", GroupPromptSegments.LEGACY_BLOCK_TO_SEGMENT["groupProtocol(PromptModuleDefaults.outputProtocol(group) / custom)"])
        assertTrue(result.text.contains("【群聊回复格式】"))
        assertTrue(result.text.contains("- 必须先依次输出【群聊回合状态】【当前主线】【用户本轮作用】【本轮承接】【本轮新增推进】【主线状态】【下轮焦点】"))
    }

    @Test
    fun outputChecklistDoesNotRedefineRoundStateFields() {
        val s = settings()
        val checklist = GroupPromptContractText.checklist("offline", s)
        val registry = GroupPromptSegments.registry()
        val result = PromptAssembler(registry).assemble(
            ctx(
                mapOf(
                    "output.contract" to GroupPromptContractText.unified("offline", s),
                    "output.checklist" to checklist,
                ) + requiredValues(s),
            ),
        )
        val segment = result.segments.first { it.spec.id == "output.checklist" }
        assertTrue(segment.included)
        assertEquals(checklist, segment.content)
        assertTrue(!segment.content.contains("必须先依次输出"))
        for (label in listOf("群聊回合状态", "当前主线", "用户本轮作用", "本轮承接", "本轮新增推进", "主线状态", "下轮焦点")) {
            assertTrue(!segment.content.contains("【$label】"), "checklist 不应复述字段标签【$label】")
        }
        // 整个组装文本里字段顺序定义只出现一次（来自 output.contract）
        assertEquals(1, Regex("必须先依次输出").findAll(result.text).count())
    }

    @Test
    fun directorNarrationConstraintOnlyInDirectorMode() {
        val s = settings()
        val registry = GroupPromptSegments.registry()
        val directorValues = requiredValues(s, "director") + mapOf(
            "output.contract" to GroupPromptContractText.unified("director", s),
            "output.narration" to PromptModuleDefaults.narrationProtocol("director"),
        )
        val directorResult = PromptAssembler(registry).assemble(ctx(directorValues, mode = "director"))
        assertEquals(1, Regex("【导演群聊旁白约束】").findAll(directorResult.text).count(), "导演约束只能出现一份（unified 内）")
        // narration 段自身不携带导演约束（避免重复）
        assertTrue(!PromptModuleDefaults.narrationProtocol("director").contains("【导演群聊旁白约束】"))
        // online / offline 协议文本不含导演约束
        assertTrue(!GroupPromptContractText.unified("online", s).contains("【导演群聊旁白约束】"))
        assertTrue(!GroupPromptContractText.unified("offline", s).contains("【导演群聊旁白约束】"))
    }

    @Test
    fun requiredSegmentsAreProtectedFromBudgetTrimming() {
        assertEquals(listOf("app.foundation", "persona.identity", "output.contract"), GroupPromptSegments.REQUIRED_SEGMENT_IDS)
        val registry = GroupPromptSegments.registry()
        val result = PromptAssembler(registry).assemble(
            ctx(
                mapOf(
                    "app.foundation" to "A".repeat(20),
                    "persona.identity" to "B".repeat(20),
                    "output.contract" to "C".repeat(20),
                    "voice.plf" to "P".repeat(50),
                ),
            ),
            PromptBudget(maxChars = 70),
        )
        // 可选段被整体丢弃，required 三段完整保留（未截断）
        assertEquals(listOf("app.foundation", "persona.identity", "output.contract"), result.report.includedIds)
        assertEquals("${"A".repeat(20)}\n\n${"B".repeat(20)}\n\n${"C".repeat(20)}", result.text)
        assertEquals("budget_exceeded", result.report.segments.first { it.id == "voice.plf" }.skipReason)
        assertTrue(result.report.warnings.none { it.startsWith("core_budget_exceeded") })
        // 预算小到只有核心也放不下 → 核心不截断，只出 warning
        val tiny = PromptAssembler(registry).assemble(ctx(mapOf("app.foundation" to "A".repeat(20), "persona.identity" to "B".repeat(20), "output.contract" to "C".repeat(20))), PromptBudget(maxChars = 5))
        assertEquals(64, tiny.text.length)
        assertTrue(tiny.report.warnings.contains("core_budget_exceeded"))
    }

    @Test
    fun noFabricatedContentSources() {
        // 默认 provider 只读 context.values；空上下文时所有段都为空，不编造任何内容
        val registry = GroupPromptSegments.registry()
        val empty = ctx()
        for (reg in registry.all()) {
            assertEquals("", reg.content.content(empty), "段 ${reg.spec.id} 在无内容来源时不应返回硬编码文本")
        }
        val result = PromptAssembler(registry).assemble(empty)
        assertEquals("", result.text)
        assertTrue(result.report.includedIds.isEmpty())
        // 空上下文：普通段 skip=empty；临时群段 condition_false；checklist 因依赖契约缺席 skip=missing_dependency
        assertTrue(result.report.segments.all { it.skipReason in setOf("empty", "condition_false", "missing_dependency:output.contract") })
        assertTrue(result.report.segments.filter { it.id !in setOf("scene.temp_group", "output.checklist") }.all { it.skipReason == "empty" })
        assertEquals("missing_dependency:output.contract", result.report.segments.first { it.id == "output.checklist" }.skipReason)
    }

    @Test
    fun dependencyOnlyWhereRealAndChecklistDependsOnContract() {
        val checklist = GroupPromptSegments.SPECS.first { it.id == GroupPromptSegments.ID_OUTPUT_CHECKLIST }
        assertEquals(listOf("output.contract"), checklist.dependsOn)
        // 其它段没有无意义依赖
        val others = GroupPromptSegments.SPECS.filter { it.id != GroupPromptSegments.ID_OUTPUT_CHECKLIST }
        assertTrue(others.all { it.dependsOn.isEmpty() })
        // 契约缺席时 checklist 以 missing_dependency 跳过
        val registry = GroupPromptSegments.registry()
        val result = PromptAssembler(registry).assemble(ctx(mapOf("output.checklist" to "CL")))
        assertEquals("missing_dependency:output.contract", result.report.segments.first { it.id == "output.checklist" }.skipReason)
        assertTrue(!result.text.contains("CL"))
    }

    @Test
    fun legacyMappingCoversAllSegmentsAndDeclaresNonMigrated() {
        val ids = GroupPromptSegments.SPECS.map { it.id }.toSet()
        val mapped = GroupPromptSegments.LEGACY_BLOCK_TO_SEGMENT.values.filterNotNull().toSet()
        assertEquals(ids, mapped, "每个注册的 Segment 都必须有 Legacy 来源；每个映射必须指向已注册 Segment")
        for ((legacy, segId) in GroupPromptSegments.LEGACY_BLOCK_TO_SEGMENT) {
            if (segId != null) assertTrue(segId in ids, "$legacy → 未注册的 $segId")
            assertTrue(legacy.isNotBlank())
        }
        // 有意不迁移的内容必须被明确登记为 null
        val notMigrated = GroupPromptSegments.LEGACY_BLOCK_TO_SEGMENT.filterValues { it == null }.keys
        for (expected in listOf(
            "groupContinuityBlock+上轮成员情绪(runtime user 消息)",
            "历史消息(AiMessage user/assistant)",
            "GroupRuntimeContext runtime 上下文(AiMessage user)",
            "本轮用户消息/导演指令/userTurnLabel/【本轮续聊任务】",
            "【本轮互动变化】(pendingModeTransition)",
            "成员权限守卫(全员禁言/名册未解析异常)",
        )) {
            assertTrue(expected in notMigrated, "缺少不迁移说明：$expected")
        }
        assertTrue(notMigrated.any { it.contains("scene.continuity") })
        assertNotNull(GroupPromptSegments.LEGACY_BLOCK_TO_SEGMENT["GroupPromptTexts.safetyBoundary"])
        assertNull(GroupPromptSegments.LEGACY_BLOCK_TO_SEGMENT["不存在的块"])
    }

    @Test
    fun systemRegistryExcludesChecklistTailSegment() {
        assertTrue("output.checklist" !in GroupPromptSegments.SYSTEM_SEGMENT_IDS)
        assertEquals(13, GroupPromptSegments.SYSTEM_SEGMENT_IDS.size)
        val systemOnly = GroupPromptSegments.registry(includeChecklist = false)
        assertEquals(GroupPromptSegments.SYSTEM_SEGMENT_IDS, systemOnly.all().map { it.spec.id })
        val result = PromptAssembler(systemOnly).assemble(
            ctx(requiredValues(settings()) + mapOf("output.checklist" to "不应出现")),
        )
        assertTrue(!result.text.contains("不应出现"))
        assertTrue(result.report.segments.none { it.id == "output.checklist" })
    }

    private fun requiredValues(s: SettingsRepository, mode: String = "offline"): Map<String, String> = mapOf(
        "app.foundation" to "【应用保护规则】",
        "persona.identity" to "【群聊模板】",
        "output.contract" to GroupPromptContractText.unified(mode, s),
    )
}
