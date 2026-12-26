package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import com.rhodes.privatechat.shared.domain.chat.InMemoryChatStore
import com.rhodes.privatechat.shared.domain.chat.PrivatePromptAssembler
import com.rhodes.privatechat.shared.domain.chat.PromptBuildRequest
import com.rhodes.privatechat.shared.domain.chat.TestChatClock
import com.rhodes.privatechat.shared.domain.chat.UserProfileView
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionContent
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.definition.IdentitySection
import com.rhodes.privatechat.shared.domain.persona.definition.TraitSpec
import com.rhodes.privatechat.shared.domain.persona.definition.ValueSpec
import com.rhodes.privatechat.shared.domain.persona.state.EmotionEntry
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.prompt.engine.PromptAssembler as PromptEngineV2Assembler
import com.rhodes.privatechat.shared.prompt.engine.PrivatePromptSegments
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M2-E · 私聊 Prompt Segment 集成测试（V2 开关 / Legacy 兼容 / Persona 段绑定 / Provider 降级）。
 */
class PersonaContextPromptIntegrationTest {

    private val t0 = 1_765_929_600_000L
    private lateinit var store: InMemoryChatStore
    private lateinit var settingsStore: PromptTestSettings
    private lateinit var settings: SettingsRepository
    private lateinit var clock: TestChatClock
    private lateinit var session: ChatSession
    private val rawLegacyPrompt = "RAW_LEGACY_PRIVATE_PROMPT_SHOULD_APPEAR_ONCE"

    @BeforeTest
    fun setUp() = runBlocking {
        store = InMemoryChatStore()
        settingsStore = PromptTestSettings()
        settings = SettingsRepository(settingsStore)
        clock = TestChatClock()
        store.seedOperator(Operator(id = "op1", name = "角色甲", privatePrompt = rawLegacyPrompt, userRelation = "搭档"))
        session = ChatSession(id = "sess_1", operatorId = "op1", operatorName = "角色甲", mode = "online")
        store.seedSession(session)
    }

    private fun sampleContext(turnId: String = "turn_p") = PersonaContext(
        characterId = "op1",
        sessionId = "sess_1",
        turnId = turnId,
        phase = "pre",
        surface = "private",
        mode = "online",
        nowMs = t0,
        definition = PersonaDefinitionContext(
            characterId = "op1",
            version = 1L,
            profile = CharacterDefinitionProfile(
                identity = IdentitySection(role = "干员"),
                coreTraits = listOf(TraitSpec(id = "warmth", level = 0.7, note = "对朋友热忱")),
                values = listOf(ValueSpec(value = "保护同伴", priority = 1, note = "优先于任务")),
                canonConstraints = listOf("不会主动伤害同伴"),
            ),
        ),
        definitionSource = PersonaContext.DEFINITION_STRUCTURED,
        runtimeGlobal = PersonaRuntimeSnapshot(
            emotions = listOf(EmotionEntry(type = "joy", intensity = 0.3, startedAt = t0)),
            energy = 0.8, socialBattery = 0.7, revision = 2L, protected = false,
        ),
        runtimeSession = PersonaSessionSnapshot(tension = 0.1, tempEmotions = emptyList(), revision = 1L, protected = false),
        behavior = PersonaBehaviorContext(
            phase = "pre",
            decisions = listOf(
                PersonaBehaviorDecisionView(
                    decisionId = "d_1", scope = "global", status = "applied", origin = "rule", inputRevision = 2L,
                    content = BehaviorDecisionContent("respond", "warm", "low", "restrained", "none", "open"),
                    ruleIds = listOf("affection_warmth"), confidence = 0.8, failureReason = "",
                    appliedEventIds = listOf("e_1"), effective = true,
                ),
            ),
        ),
        impressions = listOf(
            PersonaImpressionItem(1, "用户", "喜欢", "红茶", "interaction", 0.8, "active", t0),
        ),
    )

    private fun assembler(
        provider: PersonaPromptContextProvider = PersonaPromptContextProvider.NONE,
        v2: Boolean,
    ): PrivatePromptAssembler {
        settingsStore.putBoolean(PromptEngineV2Assembler.FLAG_KEY, v2)
        return PrivatePromptAssembler(
            store = store,
            settings = settings,
            codec = DefaultReplyCodec(),
            clock = clock,
            userProfileProvider = { UserProfileView("绳匠", "未知", "无") },
            personaContextProvider = provider,
        )
    }

    private fun request(turnId: String = "turn_p") = PromptBuildRequest(
        session = session, userContent = "你好呀", mode = "online", turnId = turnId,
    )

    @Test
    fun v2FlagDefaultsTrueAndLegacyPathNeverCallsPersonaProvider() = runBlocking {
        assertEquals(true, settings.promptEngineV2Enabled, "Prompt Engine V2 现为正式功能，默认开启")
        var calls = 0
        val provider = PersonaPromptContextProvider { calls++; sampleContext() }
        val legacy = assembler(provider, v2 = false)
        val messages = legacy.build(request())
        assertEquals(0, calls, "Legacy 路径不得调用 PersonaContextProvider（不重复注入）")
        assertNull(legacy.lastPersonaContext)
        assertNull(legacy.lastAssemblyReport)
        val system = messages.first { it.role == "system" }.content
        assertFalse(system.contains("【角色人格倾向"), "Legacy system 不含新 Persona 段：$system")
        assertFalse(system.contains("【本轮行为决策"))
        // 与无 provider 的纯 Legacy 输出逐字节一致
        val baseline = assembler(PersonaPromptContextProvider.NONE, v2 = false).build(request())
        assertEquals(baseline.first { it.role == "system" }.content, system)
        assertEquals(1, Regex(Regex.escape(rawLegacyPrompt)).findAll(system).count(), "原有 Legacy privatePrompt 通道保持唯一一次")
    }

    @Test
    fun v2WithPersonaProviderBindsSegmentsInStablePriorityOrder() = runBlocking {
        var captured: PersonaContextRequest? = null
        val provider = PersonaPromptContextProvider { req -> captured = req; sampleContext(turnId = req.turnId) }
        val wired = assembler(provider, v2 = true)
        val system = wired.build(request("turn_xyz")).first { it.role == "system" }.content
        val req = assertNotNull(captured)
        assertEquals("op1", req.characterId)
        assertEquals("sess_1", req.sessionId)
        assertEquals("turn_xyz", req.turnId, "Provider 必须拿到真实 turnId")
        assertEquals("pre", req.phase)
        assertEquals(PersonaContextRequest.SURFACE_PRIVATE, req.surface)
        assertEquals("online", req.mode)

        val report = assertNotNull(wired.lastAssemblyReport)
        assertEquals(
            listOf(
                "app.foundation", "behavior.base", "persona.identity",
                "persona.traits", "persona.values", "persona.canon",
                "behavior.decision", "state.emotion", "state.energy", "impression.context",
                "output.contract", "language.mode",
            ),
            report.includedIds,
            "Persona 新段按 priority 稳定插入，原有 7 段位置不变",
        )
        assertEquals(setOf("output.narration", "voice.plf"), report.skippedIds.toSet(), "online 模式无旁白协议；未接线 PLF 时 voice.plf 为空")
        assertTrue(report.warnings.isEmpty())

        // 各段内容进入 system 且位置正确
        val idxIdentity = system.indexOf("persona") // 仅在报告里；这里按内容断言顺序
        val idxTraits = system.indexOf("【角色人格倾向")
        val idxValues = system.indexOf("【角色价值观")
        val idxCanon = system.indexOf("【角色原作事实约束")
        val idxBehavior = system.indexOf("【本轮行为决策")
        val idxEmotion = system.indexOf("【角色当前情绪状态")
        val idxEnergy = system.indexOf("【角色当前精力状态")
        val idxImpression = system.indexOf("【已知印象")
        val idxOutput = system.indexOf("【输出协议")
        assertTrue(idxTraits > 0 && idxValues > idxTraits && idxCanon > idxValues && idxBehavior > idxCanon &&
            idxEmotion > idxBehavior && idxEnergy > idxEmotion && idxImpression > idxEnergy, "段顺序必须稳定递增")
        assertTrue(idxOutput < 0 || idxImpression < idxOutput, "Persona 段在输出协议之前")
        assertTrue(system.contains("warmth") && system.contains("偏高") && system.contains("对朋友热忱"))
        assertTrue(system.contains("保护同伴"))
        assertTrue(system.contains("不会主动伤害同伴"))
        assertTrue(system.contains("温和关切") && system.contains("自然回应用户"))
        assertTrue(system.contains("joy 0.3"))
        assertTrue(system.contains("精力：0.8"))
        assertTrue(system.contains("红茶"))
        assertTrue(system.contains("会话张力：0.1"))
        // 同一内容不出现两次
        assertEquals(1, Regex("warmth").findAll(system).count())
        assertEquals(1, Regex(Regex.escape(rawLegacyPrompt)).findAll(system).count(), "原始 privatePrompt 只由既有协议通道注入一次")
        // 重跑输出逐字节稳定
        val again = wired.build(request("turn_xyz")).first { it.role == "system" }.content
        assertEquals(system, again)
    }

    @Test
    fun v2WithoutPersonaProviderKeepsOriginalSevenSegmentRegistryUnchanged() = runBlocking {
        val plain = assembler(PersonaPromptContextProvider.NONE, v2 = true)
        plain.build(request())
        val report = assertNotNull(plain.lastAssemblyReport)
        assertEquals(
            listOf("app.foundation", "behavior.base", "persona.identity", "output.contract", "language.mode"),
            report.includedIds,
        )
        assertTrue(report.skippedIds.containsAll(listOf("voice.plf", "output.narration")))
        assertNull(plain.lastPersonaContext)
    }

    @Test
    fun providerFailureFallsBackSafelyToBaseV2PromptAndWiredRegistrySkipsPersonaSegments() = runBlocking {
        val baseline = assembler(PersonaPromptContextProvider.NONE, v2 = true).build(request()).first { it.role == "system" }.content
        val failing = assembler(PersonaPromptContextProvider { throw IllegalStateException("builder crashed /secret/path") }, v2 = true)
        val system = failing.build(request()).first { it.role == "system" }.content
        assertEquals(baseline, system, "Provider 失败必须回退到与基础 V2 相同的 system（不破坏聊天）")
        assertNull(failing.lastPersonaContext)
        val report = assertNotNull(failing.lastAssemblyReport)
        assertEquals(
            PrivatePromptSegments.SPECS.map { it.id }.filter { it == "app.foundation" || it == "behavior.base" || it == "persona.identity" || it == "output.contract" || it == "language.mode" },
            report.includedIds, "基础可用段仍完整（online/未接线 PLF 下 narration/voice.plf 为空）",
        )
        val personaSkipped = report.segments.filter { it.id in PersonaContextPromptSegments.PRIVATE_SPECS.map { s -> s.id } }
        assertEquals(7, personaSkipped.size)
        assertTrue(personaSkipped.all { !it.included && it.skipReason == "empty" })
        assertFalse(system.contains("secret/path") || system.contains("builder crashed"))
    }

    @Test
    fun partialProviderContextRendersOnlyNonEmptySegments() = runBlocking {
        // Legacy 回退（无结构化 Definition）+ 无运行时状态 → persona/state 段为空被跳过，仅保留 impression 等有值段
        val ctx = PersonaContext(
            characterId = "op1", sessionId = "sess_1", turnId = "turn_p", phase = "pre",
            surface = "private", mode = "online", nowMs = t0,
            definitionSource = PersonaContext.DEFINITION_LEGACY_FALLBACK,
            impressions = listOf(PersonaImpressionItem(1, "用户", "喜欢", "红茶", "interaction", 0.8, "active", t0)),
        )
        val wired = assembler(PersonaPromptContextProvider { ctx }, v2 = true)
        val system = wired.build(request()).first { it.role == "system" }.content
        val report = assertNotNull(wired.lastAssemblyReport)
        assertEquals(
            listOf("app.foundation", "behavior.base", "persona.identity", "impression.context", "output.contract", "language.mode"),
            report.includedIds,
        )
        val skipped = report.segments.filter { it.id in setOf("persona.traits", "persona.values", "persona.canon", "behavior.decision", "state.emotion", "state.energy") }
        assertTrue(skipped.all { !it.included && it.skipReason == "empty" })
        assertFalse(system.contains("【角色人格倾向"))
        assertTrue(system.contains("红茶"))
    }

    @Test
    fun personaSegmentContentIsTruncatedWithinPerSegmentBudgetAndNeverIncludesDiagnostics() = runBlocking {
        val longNote = "很长的备注".repeat(200)
        val ctx = sampleContext().copy(
            definition = PersonaDefinitionContext(
                "op1", 1L,
                CharacterDefinitionProfile(coreTraits = listOf(TraitSpec("warmth", 0.7, longNote))),
            ),
            diagnostics = listOf("memory_read_failed:IllegalStateException", "SQLITE_ERROR at /Users/private/db"),
        )
        val wired = assembler(PersonaPromptContextProvider { ctx }, v2 = true)
        val report = assertNotNull(wired.build(request()).let { wired.lastAssemblyReport })
        val segment = report.segments.first { it.id == "persona.traits" }
        assertTrue(segment.included)
        // persona.traits has its own 900-character budget; 520 is the
        // impression.context budget and must not be applied across segments.
        assertTrue(segment.chars <= 900, "persona.traits chars=${segment.chars} 不得超过 maxChars")
        val system = wired.build(request()).first { it.role == "system" }.content
        assertFalse(system.contains("SQLITE_ERROR") || system.contains("memory_read_failed") || system.contains("/Users/private"))
    }
}
