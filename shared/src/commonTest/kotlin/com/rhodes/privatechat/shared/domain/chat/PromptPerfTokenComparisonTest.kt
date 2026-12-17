package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.domain.chat.group.DefaultGroupPromptAssembler
import com.rhodes.privatechat.shared.domain.chat.group.GroupChatEngineConfig
import com.rhodes.privatechat.shared.domain.chat.group.GroupEngineHarness
import com.rhodes.privatechat.shared.domain.chat.group.GroupOptionalContext
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildRequest
import com.rhodes.privatechat.shared.domain.chat.group.groupMemory
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionContent
import com.rhodes.privatechat.shared.domain.persona.context.GroupPersonaMember
import com.rhodes.privatechat.shared.domain.persona.context.GroupPersonaPromptContextProvider
import com.rhodes.privatechat.shared.domain.persona.context.GroupPersonaPromptRequest
import com.rhodes.privatechat.shared.domain.persona.context.GroupPersonaPromptResult
import com.rhodes.privatechat.shared.domain.persona.context.PersonaBehaviorContext
import com.rhodes.privatechat.shared.domain.persona.context.PersonaBehaviorDecisionView
import com.rhodes.privatechat.shared.domain.persona.context.PersonaContext
import com.rhodes.privatechat.shared.domain.persona.context.PersonaContextRequest
import com.rhodes.privatechat.shared.domain.persona.context.PersonaDefinitionContext
import com.rhodes.privatechat.shared.domain.persona.context.PersonaImpressionItem
import com.rhodes.privatechat.shared.domain.persona.context.PersonaPromptContextProvider
import com.rhodes.privatechat.shared.domain.persona.context.PersonaRuntimeSnapshot
import com.rhodes.privatechat.shared.domain.persona.context.PersonaSessionSnapshot
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.definition.TraitSpec
import com.rhodes.privatechat.shared.domain.persona.definition.ValueSpec
import com.rhodes.privatechat.shared.domain.persona.state.EmotionEntry
import com.rhodes.privatechat.shared.domain.plf.PlfPromptPort
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReport
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblySink
import com.rhodes.privatechat.shared.prompt.engine.TokenBudgetEstimator
import kotlinx.coroutines.runBlocking
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * M2-F-08-R1-03 · Legacy / V2 性能与 Token 对照 harness（只做确定性采样与记录，不设性能阈值）。
 *
 * 覆盖：私聊 3 模式 / 富上下文 / 长 PersonaContext / 历史裁剪；普通群 / 自动群 / 临时群 /
 * 6 成员长 PersonaContext（成员预算截断）/ 多 OptionalSource / 历史裁剪 / 预算耗尽跳过可选块；
 * 以及 sink 异常、Persona Provider 失败、预算降级等非阻塞语义。
 *
 * 输出：每条指标一行 `PERF_METRIC|case=...|engine=legacy|metric=...|value=...`，由测试运行器 stdout
 * 捕获。Token 均使用 [TokenBudgetEstimator] 估算（不是精确 tokenizer）。
 * 所有延迟只是测试宿主上的参考采样，不能替代真机/发布包性能结论。
 */
class PromptPerfTokenComparisonTest {

    private val samples = 7

    // ------------------------------------------------------------------
    // Case 描述
    // ------------------------------------------------------------------

    private data class PrivateCase(
        val mode: String = "offline",
        val richContext: Boolean = false,
        val persona: Boolean = false,
        val longPersona: Boolean = false,
        val truncateHistory: Boolean = false,
    )

    private data class GroupCase(
        val groupId: String = GroupEngineHarness.GROUP_ID,
        val mode: String = "offline",
        val isAuto: Boolean = false,
        val autoSpeak: Boolean = false,
        val requestText: String = "你们在吗？",
        val members: List<Operator> = GroupEngineHarness.defaultOperators(),
        val richContext: Boolean = false,
        val persona: Boolean = false,
        val longPersona: Boolean = false,
        val tempGroup: Boolean = false,
        val truncateHistory: Boolean = false,
        val budgetDegraded: Boolean = false,
    )

    private class PrivateFixture(
        val session: ChatSession,
        val assembler: PrivatePromptAssembler,
        val reports: MutableList<PromptAssemblyReport>,
    )

    private class GroupFixture(
        val h: GroupEngineHarness,
        val assembler: DefaultGroupPromptAssembler,
        val reports: MutableList<PromptAssemblyReport>,
        val stages: MutableList<String>,
    )

    // ------------------------------------------------------------------
    // 指标输出 / 统计工具（纯 common，无文件 IO）
    // ------------------------------------------------------------------

    private fun emitMetric(caseName: String, engine: String, metric: String, value: Any) {
        val safe = value.toString().replace('|', '/').replace('\n', ' ').replace('\r', ' ')
        println("PERF_METRIC|case=$caseName|engine=$engine|metric=$metric|value=$safe")
    }

    private fun percentile(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun p50(values: List<Double>): Double = percentile(values, 0.50)

    private fun p95(values: List<Double>): Double = percentile(values, 0.95)

    private fun fmtMs(ms: Double): String {
        val micros = (ms * 1000.0).toLong().coerceAtLeast(0L)
        return "${micros / 1000}.${(micros % 1000).toString().padStart(3, '0')}"
    }

    private suspend fun <T> timedSuspend(block: suspend () -> T): Pair<T, Double> {
        val mark = TimeSource.Monotonic.markNow()
        val result = block()
        val ms = mark.elapsedNow().inWholeMicroseconds / 1000.0
        return result to ms
    }

    private fun emitLatencyMetrics(caseName: String, engine: String, durations: List<Double>) {
        emitMetric(caseName, engine, "assembly_samples", durations.size)
        emitMetric(caseName, engine, "assembly_ms_p50", fmtMs(p50(durations)))
        emitMetric(caseName, engine, "assembly_ms_p95", fmtMs(p95(durations)))
        emitMetric(caseName, engine, "assembly_ms_min", fmtMs(durations.minOrNull() ?: 0.0))
        emitMetric(caseName, engine, "assembly_ms_max", fmtMs(durations.maxOrNull() ?: 0.0))
    }

    private fun emitPersonaMetrics(
        caseName: String,
        engine: String,
        calls: Int,
        durations: List<Double>,
    ) {
        emitMetric(caseName, engine, "persona_provider_calls", calls)
        emitMetric(caseName, engine, "persona_pre_ms_p50", if (durations.isEmpty()) "0.000" else fmtMs(p50(durations)))
        emitMetric(caseName, engine, "persona_pre_ms_p95", if (durations.isEmpty()) "0.000" else fmtMs(p95(durations)))
    }

    /**
     * 统一指标口径（详见 docs/敲敲-M2-F-08-R1-性能与Token对照报告.md）：
     * - api_messages_est_tokens_sum = Σ TokenBudgetEstimator.estimatedTokens(each.message.content)
     * - api_messages_chars_sum = Σ message.content.length（不含消息间分隔符）
     * - system_est_tokens / system_chars = 首条 role=system 消息
     * - report_* 仅 V2 有；Legacy 下 report_present=0
     */
    private fun emitAssemblyMetrics(
        caseName: String,
        engine: String,
        messages: List<AiMessage>,
        report: PromptAssemblyReport?,
        stages: List<String> = emptyList(),
    ) {
        val estimator = TokenBudgetEstimator()
        val system = messages.firstOrNull { it.role == "system" }?.content ?: ""
        val totalChars = messages.sumOf { it.content.length }
        val totalTokens = messages.sumOf { estimator.estimatedTokens(it.content) }
        emitMetric(caseName, engine, "api_messages_count", messages.size)
        emitMetric(caseName, engine, "api_messages_chars_sum", totalChars)
        emitMetric(caseName, engine, "api_messages_est_tokens_sum", totalTokens)
        emitMetric(caseName, engine, "system_chars", system.length)
        emitMetric(caseName, engine, "system_est_tokens", estimator.estimatedTokens(system))
        emitMetric(caseName, engine, "report_present", if (report != null) 1 else 0)
        if (report != null) {
            emitMetric(caseName, engine, "report_total_chars", report.totalChars)
            emitMetric(caseName, engine, "report_total_est_tokens", report.totalEstimatedTokens)
            emitMetric(caseName, engine, "report_included_segments", report.segments.count { it.included })
            emitMetric(caseName, engine, "report_skipped_segments", report.segments.count { !it.included })
            emitMetric(caseName, engine, "report_segment_trimmed_chars_sum", report.segments.sumOf { it.trimmedChars })
            emitMetric(
                caseName,
                engine,
                "report_segments_at_max_chars",
                report.segments.count { it.maxChars != null && it.chars >= it.maxChars!! },
            )
            emitMetric(caseName, engine, "report_warnings_count", report.warnings.size)
            emitMetric(caseName, engine, "report_warnings", report.warnings.joinToString(",").ifEmpty { "none" })
            val memberReport = report.memberReport
            emitMetric(caseName, engine, "member_report_present", if (memberReport != null) 1 else 0)
            if (memberReport != null) {
                emitMetric(caseName, engine, "member_budget_chars", memberReport.budgetChars)
                emitMetric(caseName, engine, "member_count", memberReport.memberCount)
                emitMetric(caseName, engine, "member_raw_chars", memberReport.rawChars)
                emitMetric(caseName, engine, "member_final_chars", memberReport.finalChars)
                emitMetric(caseName, engine, "member_trimmed_chars", memberReport.trimmedChars)
                emitMetric(caseName, engine, "member_reason", memberReport.reason ?: "none")
                emitMetric(caseName, engine, "member_truncated_count", memberReport.members.count { it.status != "full" })
                for (m in memberReport.members) {
                    emitMetric(caseName, engine, "member_${m.characterId}_status", m.status)
                    emitMetric(caseName, engine, "member_${m.characterId}_dropped_blocks", m.droppedBlocks.joinToString(",").ifEmpty { "none" })
                }
            }
        }
        emitMetric(caseName, engine, "stage_degraded_count", stages.count { it.contains("degraded") || it.contains("已跳过") })
        emitMetric(caseName, engine, "stage_timeout_count", stages.count { it.contains("timeout") || it.contains("超时") })
    }

    // ------------------------------------------------------------------
    // 合成 PersonaContext（无 DB；用于 Persona pre 延迟与长上下文压力）
    // ------------------------------------------------------------------

    private fun syntheticPrivateContext(req: PersonaContextRequest, long: Boolean): PersonaContext {
        val traits = (1..(if (long) 12 else 2)).map { i ->
            TraitSpec(
                id = "trait_$i",
                level = 0.7,
                note = if (long) "核心特质说明".repeat(18) else "温和",
            )
        }
        val values = (1..(if (long) 8 else 1)).map { i ->
            ValueSpec(
                value = if (long) "价值观_${i}_" + "很长的价值描述".repeat(10) else "真诚",
                priority = i,
            )
        }
        val canon = (1..(if (long) 6 else 1)).map { i ->
            if (long) "原作约束_${i}_" + "必须遵守的设定".repeat(10) else "约束_1"
        }
        val impressions = (1..(if (long) 12 else 2)).map { i ->
            PersonaImpressionItem(
                id = i.toLong(),
                subject = "用户",
                predicate = "印象$i",
                value = if (long) "稳定印象内容".repeat(12) else "温和",
                layer = "interaction",
                confidence = 0.8,
                status = "active",
                updatedAt = req.nowMs,
                characterId = req.characterId,
            )
        }
        return PersonaContext(
            characterId = req.characterId,
            sessionId = req.sessionId,
            turnId = req.turnId,
            phase = req.phase,
            surface = req.surface,
            mode = req.mode,
            nowMs = req.nowMs,
            definition = PersonaDefinitionContext(
                characterId = req.characterId,
                version = 1L,
                profile = CharacterDefinitionProfile(
                    coreTraits = traits,
                    values = values,
                    canonConstraints = canon,
                ),
            ),
            definitionSource = PersonaContext.DEFINITION_STRUCTURED,
            runtimeGlobal = PersonaRuntimeSnapshot(
                emotions = listOf(EmotionEntry("平静", 0.4, req.nowMs)),
                energy = 0.8,
                socialBattery = 0.7,
                revision = 1L,
                protected = false,
            ),
            runtimeSession = PersonaSessionSnapshot(0.1, emptyList(), 1L, false),
            behavior = PersonaBehaviorContext(
                phase = req.phase,
                decisions = listOf(
                    PersonaBehaviorDecisionView(
                        decisionId = "d1",
                        scope = "global",
                        status = "applied",
                        origin = "rule",
                        inputRevision = 1L,
                        content = BehaviorDecisionContent("respond", "warm", "low", "restrained", "none", "open"),
                        ruleIds = listOf("r1"),
                        confidence = 0.8,
                        failureReason = "",
                        appliedEventIds = listOf("e1"),
                        effective = true,
                    ),
                ),
            ),
            impressions = impressions,
        )
    }

    private fun syntheticMemberContext(
        member: GroupPersonaMember,
        req: GroupPersonaPromptRequest,
        long: Boolean,
    ): PersonaContext {
        val traits = (1..(if (long) 10 else 2)).map { i ->
            TraitSpec(
                id = "trait_$i",
                level = 0.7,
                note = if (long) "成员特质说明".repeat(16) else "说明",
            )
        }
        val canon = (1..(if (long) 5 else 1)).map { i ->
            if (long) "成员约束_${i}_" + "不可违背的设定".repeat(10) else "约束_1"
        }
        val impressions = (1..(if (long) 8 else 2)).map { i ->
            PersonaImpressionItem(
                id = i.toLong(),
                subject = "用户",
                predicate = "印象$i",
                value = if (long) "印象内容".repeat(10) else "印象",
                layer = "interaction",
                confidence = 0.8,
                status = "active",
                updatedAt = req.nowMs,
                characterId = member.operatorId,
            )
        }
        return PersonaContext(
            characterId = member.operatorId,
            sessionId = req.groupId,
            turnId = req.turnId,
            phase = req.phase,
            surface = if (req.isTempGroup) PersonaContextRequest.SURFACE_TEMPORARY_GROUP else PersonaContextRequest.SURFACE_GROUP,
            mode = req.mode,
            nowMs = req.nowMs,
            definition = PersonaDefinitionContext(
                characterId = member.operatorId,
                version = 1L,
                profile = CharacterDefinitionProfile(
                    coreTraits = traits,
                    canonConstraints = canon,
                ),
            ),
            definitionSource = PersonaContext.DEFINITION_STRUCTURED,
            runtimeGlobal = PersonaRuntimeSnapshot(
                emotions = listOf(EmotionEntry("emotion_${member.operatorId}", 0.4, req.nowMs)),
                energy = 0.8,
                socialBattery = 0.7,
                revision = 1L,
                protected = false,
            ),
            runtimeSession = PersonaSessionSnapshot(0.1, emptyList(), 1L, false),
            behavior = PersonaBehaviorContext(phase = req.phase),
            impressions = impressions,
        )
    }

    private inner class PrivatePersonaRecorder(private val long: Boolean) {
        var calls = 0
        val durationsMs = mutableListOf<Double>()

        val provider: PersonaPromptContextProvider = PersonaPromptContextProvider { req ->
            val mark = TimeSource.Monotonic.markNow()
            val context = syntheticPrivateContext(req, long)
            durationsMs += mark.elapsedNow().inWholeMicroseconds / 1000.0
            calls++
            context
        }

        fun reset() {
            calls = 0
            durationsMs.clear()
        }
    }

    private inner class GroupPersonaRecorder(private val long: Boolean) {
        var calls = 0
        val durationsMs = mutableListOf<Double>()

        val provider: GroupPersonaPromptContextProvider = GroupPersonaPromptContextProvider { req ->
            val mark = TimeSource.Monotonic.markNow()
            val contexts = req.members.map { syntheticMemberContext(it, req, long) }
            durationsMs += mark.elapsedNow().inWholeMicroseconds / 1000.0
            calls++
            GroupPersonaPromptResult(contexts)
        }

        fun reset() {
            calls = 0
            durationsMs.clear()
        }
    }

    // ------------------------------------------------------------------
    // 私聊 fixture / 执行
    // ------------------------------------------------------------------

    private val privateSession = ChatSession(id = "s1", operatorId = "op1", operatorName = "金样演示员")

    private fun privateProviders(rich: Boolean): PrivateContextProviders {
        if (!rich) {
            return PrivateContextProviders(
                shortTermMemory = { "短期摘要XYZ" },
                groupContext = { _, _ -> "群聊背景XYZ" },
                stableImpression = { "长期印象XYZ" },
                personalMemory = { _, _ -> "个人记忆XYZ" },
                relationshipMemory = { _, _ -> "关系记忆XYZ" },
                publicMemory = { "公开记忆XYZ" },
                knowledgeContext = { _, _ -> "知识库XYZ" },
            )
        }
        val longBlock = "长上下文内容".repeat(120)
        return PrivateContextProviders(
            shortTermMemory = { "短期摘要_$longBlock" },
            groupContext = { _, _ -> "群聊背景_$longBlock" },
            stableImpression = { "长期印象_$longBlock" },
            personalMemory = { _, _ -> "个人记忆_$longBlock" },
            relationshipMemory = { _, _ -> "关系记忆_$longBlock" },
            publicMemory = { "公开记忆_$longBlock" },
            knowledgeContext = { _, _ -> "知识库_$longBlock" },
        )
    }

    private suspend fun privateFixture(
        v2: Boolean,
        case: PrivateCase,
        personaProvider: PersonaPromptContextProvider = PersonaPromptContextProvider.NONE,
        config: ChatEngineConfig = ChatEngineConfig(),
        assemblySink: PromptAssemblySink = PromptAssemblySink.NONE,
    ): PrivateFixture {
        val harness = ChatEngineTestHarness()
        harness.store.seedSession(privateSession)
        harness.store.seedOperator(
            Operator(
                id = "op1",
                name = "金样演示员",
                privatePrompt = if (case.longPersona) "温柔的人设".repeat(80) else "温柔的人设",
            ),
        )
        harness.store.seedMessage(
            ChatMessage(id = 1, sessionId = "s1", senderName = "我", content = "今天天气不错，想出去走走。", type = "text", timestamp = 100L, isMe = true),
        )
        harness.store.seedMessage(
            ChatMessage(id = 2, sessionId = "s1", senderName = "金样演示员", content = "是呀，风很舒服。", type = "ai_json", timestamp = 200L, isMe = false),
        )
        harness.store.seedMessage(
            ChatMessage(id = 4, sessionId = "s1", senderName = "金样演示员", content = "周末一起出去逛逛？", type = "text", timestamp = 400L, isMe = false),
        )
        if (case.truncateHistory) {
            harness.settingsRepository.automaticContextWindow = false
            harness.settingsRepository.maxContextTokens = 60_000
            harness.settingsRepository.historyMessages = 200
            for (i in 0 until 100) {
                val isMe = i % 2 == 0
                harness.store.seedMessage(
                    ChatMessage(
                        id = 100L + i,
                        sessionId = "s1",
                        senderName = if (isMe) "我" else "金样演示员",
                        content = if (isMe) "历史用户消息".repeat(100) else "{\"emotion\":\"平静\",\"dialogue\":\"" + "历史回复内容".repeat(100) + "\"}",
                        type = if (isMe) "text" else "ai_json",
                        timestamp = 1_000L + i,
                        isMe = isMe,
                    ),
                )
            }
        }
        harness.settingsRepository.promptEngineV2Enabled = v2
        val reports = mutableListOf<PromptAssemblyReport>()
        val assembler = PrivatePromptAssembler(
            store = harness.store,
            settings = harness.settingsRepository,
            codec = DefaultReplyCodec(),
            clock = harness.clock,
            providers = privateProviders(case.richContext),
            userProfileProvider = { UserProfileView(nickname = "测试用户", gender = "女", bio = "测试简介") },
            config = config,
            plf = PlfPromptPort { "【语言指纹】测试PLF" },
            personaContextProvider = personaProvider,
            onAssemblyReport = { reports.add(it) },
            assemblySink = assemblySink,
        )
        return PrivateFixture(privateSession, assembler, reports)
    }

    private fun privateRequest(
        session: ChatSession,
        mode: String,
        onStage: (String) -> Unit = {},
    ) = PromptBuildRequest(
        session = session,
        userContent = "好呀，一起。",
        mode = mode,
        onStage = onStage,
        turnId = "private:${session.id}:$mode",
    )

    private suspend fun runPrivateCase(caseName: String, case: PrivateCase) {
        for (v2 in listOf(false, true)) {
            val engine = if (v2) "v2" else "legacy"
            val recorder = if (case.persona) PrivatePersonaRecorder(case.longPersona) else null
            val fixture = privateFixture(
                v2 = v2,
                case = case,
                personaProvider = recorder?.provider ?: PersonaPromptContextProvider.NONE,
            )
            fixture.assembler.build(privateRequest(fixture.session, case.mode))
            recorder?.reset()

            val durations = mutableListOf<Double>()
            var lastMessages: List<AiMessage> = emptyList()
            var lastReport: PromptAssemblyReport? = null
            repeat(samples) {
                val (messages, ms) = timedSuspend { fixture.assembler.build(privateRequest(fixture.session, case.mode)) }
                durations += ms
                lastMessages = messages
                lastReport = fixture.assembler.lastAssemblyReport
            }

            assertTrue(lastMessages.isNotEmpty(), "$caseName/$engine 应产出非空 apiMessages")
            assertTrue(lastMessages.any { it.role == "system" }, "$caseName/$engine 应包含 system 消息")
            val estimator = TokenBudgetEstimator()
            assertTrue(
                lastMessages.sumOf { estimator.estimatedTokens(it.content) } > 0,
                "$caseName/$engine 完整 apiMessages 估算 token 应 > 0",
            )
            if (v2) assertNotNull(lastReport, "$caseName/v2 应产出 AssemblyReport")
            else assertTrue(lastReport == null, "$caseName/legacy 不应产出 AssemblyReport")

            emitLatencyMetrics(caseName, engine, durations)
            emitAssemblyMetrics(caseName, engine, lastMessages, lastReport)
            emitPersonaMetrics(caseName, engine, recorder?.calls ?: 0, recorder?.durationsMs ?: emptyList())
            emitMetric(caseName, engine, "history_truncate_scenario", if (case.truncateHistory) 1 else 0)
            emitMetric(caseName, engine, "rich_context_scenario", if (case.richContext) 1 else 0)
            emitMetric(caseName, engine, "persona_scenario", if (case.persona) 1 else 0)
        }
    }

    // ------------------------------------------------------------------
    // 群聊 fixture / 执行
    // ------------------------------------------------------------------

    private fun sixOperators(): List<Operator> = listOf(
        Operator(id = "amiya", name = "阿米娅"),
        Operator(id = "blaze", name = "煌"),
        Operator(id = "chen", name = "陈"),
        Operator(id = "exile", name = "流明"),
        Operator(id = "texas", name = "德克萨斯"),
        Operator(id = "saria", name = "塞雷娅"),
    )

    private fun tempOperators(): List<Operator> = listOf(
        Operator(id = "amiya", name = "阿米娅", intimacy = 60),
        Operator(id = "blaze", name = "煌", intimacy = 0),
    )

    private fun groupNameFor(case: GroupCase): String = when {
        case.tempGroup -> "偶遇 · 阿米娅"
        case.members.size > 2 -> "六人测试群"
        else -> "测试群"
    }

    private suspend fun groupFixture(
        v2: Boolean,
        case: GroupCase,
        personaProvider: GroupPersonaPromptContextProvider = GroupPersonaPromptContextProvider.NONE,
        assemblySink: PromptAssemblySink = PromptAssemblySink.NONE,
    ): GroupFixture {
        val h = GroupEngineHarness()
        val groupName = groupNameFor(case)
        h.seedGroup(
            groupId = case.groupId,
            groupName = groupName,
            members = case.members,
            rules = if (case.tempGroup) "雨夜便利店门口，阿米娅和用户同行，煌从巷子里出来" else "群规：保持角色",
        )
        h.seedUserMessage(groupId = case.groupId, content = case.requestText, timestamp = 1_000L)
        h.seedAiReply(groupId = case.groupId, timestamp = 2_000L)

        if (case.tempGroup) {
            val privateSession = ChatSession(
                id = "session_amiya",
                operatorId = "amiya",
                operatorName = "阿米娅",
                members = "",
                rules = "",
                mode = "online",
                lastTime = 2_000L,
            )
            h.store.seedSession(privateSession)
            h.extras.sessions = h.extras.sessions + privateSession
            h.extras.shortTerm["session_amiya"] = groupMemory(
                "session_amiya",
                "你们约好周末去海边，她答应帮用户瞒着队长。",
                createdAt = 1_000L,
            )
            h.store.seedMessage(
                ChatMessage(id = 11L, sessionId = "session_amiya", senderName = "我", content = "今晚老地方见，别让队长知道", type = "text", timestamp = 1_100L, isMe = true),
            )
            h.store.seedMessage(
                ChatMessage(
                    id = 12L,
                    sessionId = "session_amiya",
                    senderName = "阿米娅",
                    content = "{\"emotion\":\"关切\",\"dialogue\":\"好，我等你。\",\"segments\":[{\"type\":\"narration\",\"content\":\"她把伞往你这边偏了一点。\"},{\"type\":\"dialogue\",\"content\":\"好，我等你，别淋雨。\"}]}",
                    type = "ai_json",
                    timestamp = 1_200L,
                    isMe = false,
                ),
            )
        }

        if (case.richContext) {
            h.settings.setMemoryInjectionAllowed("group_chat", "RELATIONSHIP", true)
            h.settings.setMemoryInjectionAllowed("group_chat", "MEMBER_PRIVATE_CHAT", true)
            val longBlock = "可选上下文内容".repeat(120)
            h.context.blocks[GroupOptionalContext.RELATIONSHIP] = "关系背景_$longBlock"
            h.context.blocks[GroupOptionalContext.MEMBER_PRIVATE] = "成员私聊背景_$longBlock"
            h.context.blocks[GroupOptionalContext.GROUP_MEMORY] = "群记忆_$longBlock"
            h.context.blocks[GroupOptionalContext.PUBLIC_MEMORY] = "公开记忆_$longBlock"
            h.context.blocks[GroupOptionalContext.RECENT_SOCIAL] = "动态背景_$longBlock"
            h.context.blocks[GroupOptionalContext.KNOWLEDGE_BINDINGS] = "book-1"
            h.context.blocks[GroupOptionalContext.KNOWLEDGE_RECALL] = "知识库召回_$longBlock"
            h.extras.shortTerm[case.groupId] = groupMemory(case.groupId, "滚动摘要_$longBlock", createdAt = 1_000L)
        }

        if (case.truncateHistory) {
            h.settings.automaticContextWindow = false
            h.settings.maxContextTokens = 60_000
            h.settings.historyMessages = 200
            for (i in 0 until 100) {
                val isMe = i % 2 == 0
                h.store.seedMessage(
                    ChatMessage(
                        id = 200L + i,
                        sessionId = case.groupId,
                        senderName = if (isMe) "我" else "阿米娅",
                        content = if (isMe) "历史群用户消息".repeat(100) else "历史群成员回复".repeat(100),
                        type = "text",
                        timestamp = 500L + i,
                        isMe = isMe,
                    ),
                )
            }
        }

        h.settings.promptEngineV2Enabled = v2
        val reports = mutableListOf<PromptAssemblyReport>()
        val stages = mutableListOf<String>()
        val assembler = DefaultGroupPromptAssembler(
            store = h.store,
            extras = h.extras,
            contextSource = h.context,
            promptSource = h.promptSource,
            settings = h.settings,
            config = h.config,
            clock = h.clock,
            plf = PlfPromptPort { "【语言指纹】测试群PLF" },
            onAssemblyReport = { reports.add(it) },
            personaContextProvider = personaProvider,
            onStage = { stage, outcome -> stages += "$stage:$outcome" },
            assemblySink = assemblySink,
        )
        return GroupFixture(h, assembler, reports, stages)
    }

    private fun groupRequest(case: GroupCase): GroupPromptBuildRequest {
        val userMessage = when {
            case.isAuto -> "（用户没有新发言。请只根据最近群聊自然延续话题，不要替用户发言。）"
            case.autoSpeak -> "（群聊已空闲一段时间，代理人自然地闲聊起来，无需等待用户发言。）"
            else -> case.requestText
        }
        val promptBudgetMs = GroupChatEngineConfig().promptBuildBudgetMs
        return GroupPromptBuildRequest(
            groupId = case.groupId,
            groupName = groupNameFor(case),
            mode = case.mode,
            isAuto = case.isAuto,
            autoSpeak = case.autoSpeak,
            requestText = case.requestText,
            originalUserText = case.requestText,
            userMessage = userMessage,
            batchIds = emptySet(),
            retryMessageId = null,
            sourceMessageId = null,
            userMessageAlreadyStored = false,
            turnElapsedMs = if (case.budgetDegraded) ({ promptBudgetMs }) else ({ 0L }),
            turnId = "group:${case.groupId}:${case.mode}:${case.isAuto}",
        )
    }

    private suspend fun runGroupCase(caseName: String, case: GroupCase) {
        for (v2 in listOf(false, true)) {
            val engine = if (v2) "v2" else "legacy"
            val recorder = if (case.persona) GroupPersonaRecorder(case.longPersona) else null
            val fixture = groupFixture(
                v2 = v2,
                case = case,
                personaProvider = recorder?.provider ?: GroupPersonaPromptContextProvider.NONE,
            )
            val request = groupRequest(case)
            fixture.assembler.assemble(request)
            recorder?.reset()

            val durations = mutableListOf<Double>()
            var lastMessages: List<AiMessage> = emptyList()
            var lastReport: PromptAssemblyReport? = null
            var lastStages: List<String> = emptyList()
            repeat(samples) {
                fixture.stages.clear()
                val (result, ms) = timedSuspend { fixture.assembler.assemble(request) }
                durations += ms
                lastMessages = result.apiMessages
                lastReport = fixture.assembler.lastAssemblyReport
                lastStages = fixture.stages.toList()
            }

            assertTrue(lastMessages.isNotEmpty(), "$caseName/$engine 应产出非空 apiMessages")
            assertTrue(lastMessages.any { it.role == "system" }, "$caseName/$engine 应包含 system 消息")
            val estimator = TokenBudgetEstimator()
            assertTrue(
                lastMessages.sumOf { estimator.estimatedTokens(it.content) } > 0,
                "$caseName/$engine 完整 apiMessages 估算 token 应 > 0",
            )
            if (v2) assertNotNull(lastReport, "$caseName/v2 应产出 AssemblyReport")
            else assertTrue(lastReport == null, "$caseName/legacy 不应产出 AssemblyReport")

            if (v2 && case.persona) {
                val memberReport = assertNotNull(lastReport!!.memberReport, "$caseName/v2 应产出 memberReport")
                assertTrue(memberReport.memberCount >= 1, "$caseName/v2 memberReport 应有成员")
                if (case.longPersona) {
                    assertTrue(memberReport.trimmedChars > 0, "$caseName/v2 长成员上下文应触发成员预算截断")
                }
            }
            if (case.budgetDegraded) {
                assertTrue(
                    lastStages.any { it.contains("已跳过") || it.contains("degraded") || it.contains("跳过") },
                    "$caseName/$engine 预算耗尽时应记录可选上下文跳过/降级阶段",
                )
            }

            emitLatencyMetrics(caseName, engine, durations)
            emitAssemblyMetrics(caseName, engine, lastMessages, lastReport, lastStages)
            emitPersonaMetrics(caseName, engine, recorder?.calls ?: 0, recorder?.durationsMs ?: emptyList())
            emitMetric(caseName, engine, "auto_scenario", if (case.isAuto) 1 else 0)
            emitMetric(caseName, engine, "temp_group_scenario", if (case.tempGroup) 1 else 0)
            emitMetric(caseName, engine, "member_count_scenario", case.members.size)
            emitMetric(caseName, engine, "rich_context_scenario", if (case.richContext) 1 else 0)
            emitMetric(caseName, engine, "history_truncate_scenario", if (case.truncateHistory) 1 else 0)
        }
    }

    // ------------------------------------------------------------------
    // 测试 1：私聊 Legacy/V2 性能与 Token 对照
    // ------------------------------------------------------------------

    @Test
    fun privateLegacyVsV2PerfAndTokenMetrics() = runBlocking {
        runPrivateCase("private_offline_basic", PrivateCase(mode = "offline"))
        runPrivateCase("private_online_basic", PrivateCase(mode = "online"))
        runPrivateCase("private_director_basic", PrivateCase(mode = "director"))
        runPrivateCase("private_offline_rich_context", PrivateCase(mode = "offline", richContext = true))
        runPrivateCase(
            "private_offline_long_persona",
            PrivateCase(mode = "offline", persona = true, longPersona = true),
        )
        runPrivateCase("private_offline_history_truncated", PrivateCase(mode = "offline", truncateHistory = true))
        Unit
    }

    // ------------------------------------------------------------------
    // 测试 2：群聊 Legacy/V2 性能与 Token 对照
    // ------------------------------------------------------------------

    @Test
    fun groupLegacyVsV2PerfAndTokenMetrics() = runBlocking {
        runGroupCase("group_offline_basic", GroupCase(mode = "offline"))
        runGroupCase("group_auto_offline", GroupCase(mode = "offline", isAuto = true))
        runGroupCase(
            "group_temp_director",
            GroupCase(
                groupId = "tmpgroup_perf_11111111-2222-4333-8444-555555555555",
                mode = "director",
                requestText = "让他们两个在便利店门口对上话。",
                members = tempOperators(),
                tempGroup = true,
            ),
        )
        runGroupCase(
            "group_6_members_long_persona_rich",
            GroupCase(
                mode = "offline",
                requestText = "阿米娅在吗？",
                members = sixOperators(),
                richContext = true,
                persona = true,
                longPersona = true,
            ),
        )
        runGroupCase(
            "group_rich_multi_optional",
            GroupCase(mode = "offline", requestText = "阿米娅在吗？", richContext = true),
        )
        runGroupCase("group_offline_history_truncated", GroupCase(mode = "offline", truncateHistory = true))
        runGroupCase(
            "group_budget_degraded_optional_skipped",
            GroupCase(mode = "offline", requestText = "阿米娅在吗？", richContext = true, budgetDegraded = true),
        )
        Unit
    }

    // ------------------------------------------------------------------
    // 测试 3：降级 / 超时预算 / sink 异常语义（无 sleep、无阈值）
    // ------------------------------------------------------------------

    @Test
    fun degradationAndSinkSemanticsAreNonBlocking() = runBlocking {
        // 1) 私聊预算耗尽：可选上下文全部降级跳过，不抛异常、不 sleep。
        for (v2 in listOf(false, true)) {
            val engine = if (v2) "v2" else "legacy"
            val stages = mutableListOf<String>()
            val case = PrivateCase(mode = "offline", richContext = true)
            val fixture = privateFixture(
                v2 = v2,
                case = case,
                config = ChatEngineConfig(promptBuildBudgetMs = 500L, optionalContextPoolMs = 500L),
            )
            val messages = fixture.assembler.build(
                privateRequest(fixture.session, "offline") { stages += it },
            )
            assertTrue(messages.isNotEmpty(), "private_degraded/$engine 预算耗尽仍应产出 apiMessages")
            val degraded = stages.count { it.contains("degraded") }
            assertTrue(degraded > 0, "private_degraded/$engine 应记录可选上下文降级")
            emitMetric("private_budget_degraded", engine, "stage_degraded_count", degraded)
            emitMetric("private_budget_degraded", engine, "api_messages_count", messages.size)
            emitMetric("private_budget_degraded", engine, "report_present", if (fixture.assembler.lastAssemblyReport != null) 1 else 0)
            emitMetric("private_budget_degraded", engine, "nonblocking", 1)
        }

        // 2) 私聊 V2 Persona Provider 抛异常：安全降级为无 Persona 段，不阻断组装。
        val throwingPrivateProvider = PersonaPromptContextProvider { throw IllegalStateException("synthetic persona failure") }
        val privateFail = privateFixture(
            v2 = true,
            case = PrivateCase(mode = "offline", persona = true),
            personaProvider = throwingPrivateProvider,
        )
        val privateFailMessages = privateFail.assembler.build(privateRequest(privateFail.session, "offline"))
        assertTrue(privateFailMessages.isNotEmpty(), "private_persona_failure/v2 应安全降级并产出消息")
        assertNotNull(privateFail.assembler.lastAssemblyReport, "private_persona_failure/v2 仍应产出报告")
        emitMetric("private_persona_failure", "v2", "persona_failure_degraded", 1)
        emitMetric("private_persona_failure", "v2", "api_messages_count", privateFailMessages.size)

        // 3) 群聊预算耗尽：request.turnElapsedMs 等于 prompt 预算 → 可选块跳过且不抛超时。
        val degradedGroupCase = GroupCase(
            mode = "offline",
            requestText = "阿米娅在吗？",
            richContext = true,
            budgetDegraded = true,
        )
        for (v2 in listOf(false, true)) {
            val engine = if (v2) "v2" else "legacy"
            val fixture = groupFixture(v2 = v2, case = degradedGroupCase)
            fixture.stages.clear()
            val result = fixture.assembler.assemble(groupRequest(degradedGroupCase))
            assertTrue(result.apiMessages.isNotEmpty(), "group_budget_degraded/$engine 应产出 apiMessages")
            val skipped = fixture.stages.count { it.contains("已跳过") || it.contains("跳过") }
            assertTrue(skipped > 0, "group_budget_degraded/$engine 应记录可选块跳过")
            emitMetric("group_budget_degraded", engine, "optional_skipped_stage_count", skipped)
            emitMetric("group_budget_degraded", engine, "api_messages_count", result.apiMessages.size)
            emitMetric("group_budget_degraded", engine, "report_present", if (fixture.assembler.lastAssemblyReport != null) 1 else 0)
            emitMetric("group_budget_degraded", engine, "nonblocking", 1)
        }

        // 4) Group V2 Persona Provider 抛异常：安全降级到基础 V2 system，不阻断。
        val throwingGroupProvider = GroupPersonaPromptContextProvider { throw IllegalStateException("synthetic group persona failure") }
        val groupFail = groupFixture(
            v2 = true,
            case = GroupCase(mode = "offline", persona = true),
            personaProvider = throwingGroupProvider,
        )
        val groupFailResult = groupFail.assembler.assemble(groupRequest(GroupCase(mode = "offline", persona = true)))
        assertTrue(groupFailResult.apiMessages.isNotEmpty(), "group_persona_failure/v2 应安全降级并产出消息")
        val groupFailReport = assertNotNull(groupFail.assembler.lastAssemblyReport)
        assertTrue(
            groupFailReport.segments.first { it.id == "group.member.context" }.included == false,
            "group_persona_failure/v2 不应包含成员人格段",
        )
        emitMetric("group_persona_failure", "v2", "persona_failure_degraded", 1)
        emitMetric("group_persona_failure", "v2", "api_messages_count", groupFailResult.apiMessages.size)

        // 5) assemblySink 抛异常不得阻断组装（V2 私聊 + 群聊）。
        val throwingSink = PromptAssemblySink { throw IllegalStateException("synthetic sink failure") }
        val privateSink = privateFixture(
            v2 = true,
            case = PrivateCase(mode = "offline"),
            assemblySink = throwingSink,
        )
        val privateSinkMessages = privateSink.assembler.build(privateRequest(privateSink.session, "offline"))
        assertTrue(privateSinkMessages.isNotEmpty(), "private_sink_failure/v2 不应被 sink 异常阻断")
        assertNotNull(privateSink.assembler.lastAssemblyReport, "private_sink_failure/v2 仍应产出报告")
        emitMetric("private_sink_failure", "v2", "sink_error_survived", 1)

        val groupSink = groupFixture(
            v2 = true,
            case = GroupCase(mode = "offline"),
            assemblySink = throwingSink,
        )
        val groupSinkResult = groupSink.assembler.assemble(groupRequest(GroupCase(mode = "offline")))
        assertTrue(groupSinkResult.apiMessages.isNotEmpty(), "group_sink_failure/v2 不应被 sink 异常阻断")
        assertNotNull(groupSink.assembler.lastAssemblyReport, "group_sink_failure/v2 仍应产出报告")
        emitMetric("group_sink_failure", "v2", "sink_error_survived", 1)
        Unit
    }
}
