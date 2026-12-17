@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.data.ImpressionRepository
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.memory.ImpressionDraft
import com.rhodes.privatechat.shared.iosbridge.operaImpressionsSource
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionContent
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRecord
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRepository
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionScope
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionStatus
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionValidationSummary
import com.rhodes.privatechat.shared.domain.persona.behavior.SemanticLayerStatus
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalSources
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionRepository
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.domain.persona.state.EmotionDelta
import com.rhodes.privatechat.shared.domain.persona.state.EventKinds
import com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest
import com.rhodes.privatechat.shared.domain.persona.state.TempSqliteDir
import com.rhodes.privatechat.shared.domain.persona.state.createFileDriver
import com.rhodes.privatechat.shared.domain.persona.state.rawSql
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M2-E · PersonaContextBuilder + Renderer（真实 SQLite 临时库）测试。
 */
class PersonaContextBuilderSqlTest {

    private val t0 = 1_765_929_600_000L
    private lateinit var dir: TempSqliteDir
    private lateinit var driver: app.cash.sqldelight.driver.native.NativeSqliteDriver
    private lateinit var db: RhodesDatabase
    private lateinit var stateRepo: CharacterStateRepository
    private lateinit var decisionRepo: BehaviorDecisionRepository
    private lateinit var defResolver: CharacterDefinitionResolver
    private lateinit var defRepo: CharacterDefinitionRepository

    private val structuredProfileJson = """
        {"schema_version":1,
         "identity":{"role":"罗德岛干员","background":["曾在龙门生活"],"affiliation":["罗德岛"]},
         "core_traits":[{"id":"warmth","level":0.7,"note":"对朋友热忱"},{"id":"reserve","level":0.3}],
         "values":[{"value":"保护同伴","priority":1,"note":"优先于任务"},{"value":"守信","priority":2}],
         "social_traits":[{"id":"sociability","level":0.5,"behavior":"慢热"}],
         "behavioral_patterns":[{"situation":"被夸奖","tendency":"先否认再接受"}],
         "canon_constraints":["不会主动伤害同伴","不记得失忆前的事"]}
    """.trimIndent()

    @BeforeTest
    fun setUp() {
        dir = TempSqliteDir("m2e-builder")
        driver = createFileDriver(dir)
        db = RhodesDatabase(driver)
        stateRepo = CharacterStateRepository(db)
        decisionRepo = BehaviorDecisionRepository(db)
        defResolver = CharacterDefinitionResolver(db)
        defRepo = CharacterDefinitionRepository(db)
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('c1','角色甲','LEGACY_PRIVATE_RAW','群原文','搭档', 42)")
        rawSql(driver, "INSERT INTO operators(id, name, privatePrompt, groupPrompt, userRelation, intimacy) VALUES ('c2','角色乙','LEGACY_PRIVATE_RAW_B','群原文B','', 0)")
    }

    @AfterTest
    fun tearDown() {
        runCatching { driver.close() }
        dir.close()
    }

    private fun builder(
        sources: PersonaOptionalSources = PersonaOptionalSources.NONE,
        maxImpressions: Int = 8,
    ) = PersonaContextBuilder(
        definitionResolver = defResolver,
        stateRepository = stateRepo,
        decisionRepository = decisionRepo,
        relationshipSource = DbPersonaRelationshipSource(db),
        optionalSources = sources,
        maxImpressions = maxImpressions,
    )

    private fun req(
        characterId: String = "c1",
        sessionId: String = "session_c1",
        turnId: String = "turn_1",
        phase: String = DecisionPhase.PRE,
        query: String = "你好",
        now: Long = t0,
        surface: String = PersonaContextRequest.SURFACE_PRIVATE,
        groupMemberIds: Set<String> = emptySet(),
    ) = PersonaContextRequest(
        characterId = characterId, sessionId = sessionId, turnId = turnId, phase = phase,
        nowMs = now, queryText = query, surface = surface, mode = "online", groupMemberIds = groupMemberIds,
    )

    private fun activateStructured(cid: String = "c1"): Long {
        val r = defRepo.createVersion(cid, structuredProfileJson, nowMs = t0, activate = true)
        assertTrue(r is CharacterDefinitionRepository.CreateResult.Created, "activation failed: $r")
        return (r as CharacterDefinitionRepository.CreateResult.Created).record.version
    }

    private fun insertDecision(
        decisionId: String,
        characterId: String = "c1",
        sessionId: String = "session_c1",
        turnId: String = "turn_1",
        phase: String = DecisionPhase.PRE,
        scope: String = DecisionScope.GLOBAL,
        status: String = DecisionStatus.APPLIED,
        content: BehaviorDecisionContent = BehaviorDecisionContent(
            intent = "respond", interactionStyle = "warm", initiative = "low",
            emotionalExpression = "restrained", conflictStrategy = "none", socialBoundary = "open",
        ),
        failureReason: String = "",
    ): BehaviorDecisionRecord {
        val base = BehaviorDecisionRecord(
            decisionId = decisionId, characterId = characterId, sessionId = sessionId, turnId = turnId,
            phase = phase, scope = scope, origin = "rule", status = DecisionStatus.PROPOSED,
            inputRevision = 1L, content = content, confidence = 0.8,
            ruleHits = emptyList(), proposals = emptyList(),
            validation = DecisionValidationSummary(
                totalProposals = 1, acceptedCount = 1, statusHint = "applied", dryRunOk = true,
            ),
            appliedEventIds = emptyList(), failureReason = "", createdAt = t0, updatedAt = t0,
        )
        val ins = decisionRepo.createProposed(base.copy(status = DecisionStatus.PROPOSED))
        assertTrue(ins is BehaviorDecisionRepository.InsertResult.Inserted, "insert failed: $ins")
        val fin = decisionRepo.finalizeProposed(
            decisionId = decisionId, newStatus = status, validation = base.validation,
            appliedEventIds = if (status == DecisionStatus.APPLIED || status == DecisionStatus.PARTIALLY_APPLIED) listOf("evt_$decisionId") else emptyList(),
            failureReason = if (status == DecisionStatus.REJECTED) failureReason.ifBlank { "state_conflict" } else failureReason,
            updatedAtMs = t0 + 1,
        )
        assertTrue(fin is BehaviorDecisionRepository.FinalizeResult.Finalized, "finalize failed: $fin")
        return (fin as BehaviorDecisionRepository.FinalizeResult.Finalized).record
    }

    // ---------- Definition ----------

    @Test
    fun structuredDefinitionRendersStructuredSectionsWithoutLegacyPromptDuplication() = runBlocking {
        activateStructured("c1")
        val ctx = builder().build(req())
        assertEquals(PersonaContext.DEFINITION_STRUCTURED, ctx.definitionSource)
        assertNotNull(ctx.definition)
        assertEquals(1L, ctx.definition!!.version)

        val traits = PersonaContextRenderer.renderDefinitionTraits(ctx)
        assertTrue(traits.contains("核心倾向"), traits)
        assertTrue(traits.contains("warmth") && traits.contains("偏高") && traits.contains("对朋友热忱"), traits)
        assertTrue(traits.contains("sociability") && traits.contains("慢热"), traits)
        assertTrue(traits.contains("被夸奖") && traits.contains("先否认再接受"), traits)
        val values = PersonaContextRenderer.renderDefinitionValues(ctx)
        assertTrue(values.indexOf("保护同伴") < values.indexOf("守信"), "values 按 priority 排序")
        val canon = PersonaContextRenderer.renderDefinitionCanon(ctx)
        assertTrue(canon.contains("不会主动伤害同伴") && canon.contains("不记得失忆前的事"), canon)

        val valuesMap = PersonaContextRenderer.privateSegmentValues(ctx)
        val allText = valuesMap.values.joinToString("\n")
        assertTrue(allText.contains("warmth"), "persona.traits 段应含结构化倾向")
        assertFalse(allText.contains("LEGACY_PRIVATE_RAW"), "不得把 Legacy privatePrompt 原文重复注入 persona 新段")
        assertEquals(setOf(
            PersonaContextPromptSegments.ID_PERSONA_TRAITS,
            PersonaContextPromptSegments.ID_PERSONA_VALUES,
            PersonaContextPromptSegments.ID_PERSONA_CANON,
            PersonaContextPromptSegments.ID_BEHAVIOR_DECISION,
            PersonaContextPromptSegments.ID_STATE_EMOTION,
            PersonaContextPromptSegments.ID_STATE_ENERGY,
            PersonaContextPromptSegments.ID_IMPRESSION_CONTEXT,
        ), valuesMap.keys)
        assertTrue(ctx.diagnostics.isEmpty(), "无异常诊断：${ctx.diagnostics}")
    }

    @Test
    fun legacyFallbackDoesNotDuplicatePrivatePromptAndRecordsDiagnostic() = runBlocking {
        val ctx = builder().build(req())
        assertEquals(PersonaContext.DEFINITION_LEGACY_FALLBACK, ctx.definitionSource)
        assertNull(ctx.definition)
        assertTrue(ctx.definitionDiagnostic.contains("no_active_definition"))
        assertTrue(PersonaContextRenderer.privateSegmentValues(ctx)
            .values.none { it.contains("LEGACY_PRIVATE_RAW") })
        assertEquals("", PersonaContextRenderer.renderDefinitionTraits(ctx))
        assertTrue(ctx.provenance.any { it.source == "definition" && it.status == PersonaSourceStatus.EMPTY })
    }

    @Test
    fun emptyStructuredDefinitionFallsBackSafely() = runBlocking {
        val r = defRepo.createVersion("c1", """{"schema_version":1}""", nowMs = t0, activate = true)
        assertTrue(r is CharacterDefinitionRepository.CreateResult.Created, "$r")
        val ctx = builder().build(req())
        assertEquals(PersonaContext.DEFINITION_LEGACY_FALLBACK, ctx.definitionSource)
        assertEquals("empty_structured_definition", ctx.definitionDiagnostic)
        assertNull(ctx.definition)
    }

    // ---------- Runtime ----------

    @Test
    fun runtimeReadsGlobalAndSessionDecayedViewsWithRevisions() = runBlocking {
        stateRepo.initialize("c1", t0)
        val gRes = stateRepo.applyGlobal(
            "c1",
            listOf(
                StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.3))),
                StateChangeRequest(kind = EventKinds.ENERGY_AND_BATTERY_CHANGE, energyDelta = -0.35, socialBatteryDelta = -0.1),
            ),
            nowMs = t0 + 1,
        )
        assertTrue(gRes is CharacterStateRepository.ApplyStateResult.Applied, "global apply: $gRes")
        stateRepo.initializeSession("c1", "session_c1", t0 + 1)
        val sRes = stateRepo.applySession(
            "c1", "session_c1",
            listOf(StateChangeRequest(kind = EventKinds.TENSION_CHANGE, tensionDelta = 0.25),
                StateChangeRequest(kind = EventKinds.TEMP_EMOTION_CHANGE, tempEmotionDeltas = listOf(EmotionDelta("anxiety", 0.2)))),
            nowMs = t0 + 2,
        )
        assertTrue(sRes is CharacterStateRepository.SessionApplyStateResult.Applied, "session apply: $sRes")
        val ctx = builder().build(req(now = t0 + 3))
        val g = ctx.runtimeGlobal!!
        val s = ctx.runtimeSession!!
        assertEquals(2L, g.revision)
        assertEquals(2L, s.revision)
        assertEquals(2L, ctx.globalRevision)
        assertEquals(2L, ctx.sessionRevision)
        val expectedGlobal = stateRepo.readGlobal("c1", t0 + 3).decayed
        val expectedSession = stateRepo.readSession("c1", "session_c1", t0 + 3).decayed
        assertEquals(0.3, g.emotions.first { it.type == "joy" }.intensity, 1e-6)
        assertEquals(expectedGlobal.energy, g.energy, 1e-12, "使用 Repository 读时衰减视图，不重新实现 Decay")
        assertEquals(expectedGlobal.socialBattery, g.socialBattery, 1e-12)
        assertEquals(expectedSession.tension, s.tension, 1e-12)
        assertTrue(s.tension < 0.25 && s.tension > 0.0, "tension 读时衰减（${s.tension}）")
        assertTrue(s.tempEmotions.any { it.type == "anxiety" })

        val emotionText = PersonaContextRenderer.renderStateEmotion(ctx)
        assertTrue(emotionText.contains("joy"), emotionText)
        assertTrue(emotionText.contains("会话张力"), emotionText)
        assertTrue(emotionText.contains("anxiety"), emotionText)
        val energyText = PersonaContextRenderer.renderStateEnergy(ctx)
        assertTrue(energyText.contains("精力") && energyText.contains("社交电量"), energyText)
    }

    @Test
    fun runtimeReadFailureDoesNotFabricateState() = runBlocking {
        // 关闭底层驱动模拟读取失败：Builder 不抛异常、不虚构状态，只记录失败诊断
        runCatching { driver.close() }
        val ctx = builder().build(req())
        assertNull(ctx.runtimeGlobal)
        assertNull(ctx.runtimeSession)
        assertTrue(ctx.diagnostics.any { it.startsWith("runtime_global_read_failed") }, "${ctx.diagnostics}")
        assertTrue(ctx.diagnostics.any { it.startsWith("runtime_session_read_failed") }, "${ctx.diagnostics}")
        assertTrue(ctx.diagnostics.any { it.startsWith("definition_read_failed") }, "${ctx.diagnostics}")
        assertEquals(PersonaContext.DEFINITION_UNAVAILABLE, ctx.definitionSource)
        assertEquals("", PersonaContextRenderer.renderStateEmotion(ctx))
        assertEquals("", PersonaContextRenderer.renderStateEnergy(ctx))
    }

    // ---------- BehaviorDecision ----------

    @Test
    fun behaviorReadsOnlyPersistedRowsForExactTurnAndPhaseAndFiltersRejected() = runBlocking {
        insertDecision("d_applied", turnId = "turn_1", phase = DecisionPhase.PRE, scope = DecisionScope.GLOBAL)
        insertDecision("d_rejected", turnId = "turn_1", phase = DecisionPhase.PRE, scope = DecisionScope.SESSION,
            status = DecisionStatus.REJECTED,
            content = BehaviorDecisionContent("refuse", "cold", "none", "flat", "set_boundary", "closed"),
            failureReason = "state_conflict")
        insertDecision("d_post", turnId = "turn_1", phase = DecisionPhase.POST, scope = DecisionScope.GLOBAL)
        insertDecision("d_other_turn", turnId = "turn_2", phase = DecisionPhase.PRE, scope = DecisionScope.GLOBAL)
        insertDecision("d_other_char", characterId = "c2", turnId = "turn_1")

        val ctx = builder().build(req())
        assertEquals(2, ctx.behavior.decisions.size, "仅 turn_1 + PRE + c1 的两条")
        assertEquals(1, ctx.behavior.rejectedCount)
        assertEquals(1, ctx.behavior.effectiveDecisions.size)
        assertEquals("d_applied", ctx.behavior.effectiveDecisions.single().decisionId)
        val text = PersonaContextRenderer.renderBehaviorDecision(ctx)
        assertTrue(text.contains("温和关切"), text)
        assertTrue(text.contains("自然回应用户"), text)
        assertFalse(text.contains("拒绝或明确不同意"), "rejected 决策内容绝不进入 Prompt：$text")
        assertFalse(text.contains("冷淡"), text)
        assertTrue(text.contains("不是台词"), text)
        assertTrue(ctx.diagnostics.any { it == "decision_rejected:session" })
    }

    @Test
    fun partiallyAppliedAndFallbackRenderAsEffectiveWithPartialNote() = runBlocking {
        insertDecision("d_partial", scope = DecisionScope.GLOBAL, status = DecisionStatus.PARTIALLY_APPLIED)
        val partialCtx = builder().build(req())
        val partialText = PersonaContextRenderer.renderBehaviorDecision(partialCtx)
        assertTrue(partialText.contains("部分范围生效"), partialText)
        assertTrue(partialText.contains("温和关切"), partialText)

        val fallbackCtx = builder().build(req(turnId = "turn_fallback"))
        insertDecision("d_fb", turnId = "turn_fallback", scope = DecisionScope.GLOBAL, status = DecisionStatus.FALLBACK,
            failureReason = "semantic_layer_failed")
        val fbCtx = builder().build(req(turnId = "turn_fallback"))
        val fbText = PersonaContextRenderer.renderBehaviorDecision(fbCtx)
        assertTrue(fbText.contains("温和关切"), "fallback 决策仍按保守内容生效：$fbText")
        assertFalse(fbText.contains("部分范围生效"))
    }

    @Test
    fun noDecisionRecordRendersNothingAndLeavesNoLeakedDiagnostics() = runBlocking {
        val ctx = builder().build(req(turnId = "turn_none"))
        assertTrue(ctx.behavior.decisions.isEmpty())
        assertFalse(ctx.behavior.hasAnyDecisionRow)
        assertEquals("", PersonaContextRenderer.renderBehaviorDecision(ctx))
        assertTrue(ctx.provenance.any { it.source == "behavior.pre" && it.status == PersonaSourceStatus.EMPTY })
        // privateSegmentValues 不包含诊断/内部错误/turnId
        val joined = PersonaContextRenderer.privateSegmentValues(ctx).values.joinToString("\n")
        assertFalse(joined.contains("turn_none"))
        assertFalse(joined.contains("no_decision_record"))
    }

    @Test
    fun sameContentAcrossGlobalAndSessionDecisionsIsRenderedOnce() = runBlocking {
        insertDecision("d_g", scope = DecisionScope.GLOBAL, status = DecisionStatus.APPLIED)
        insertDecision("d_s", scope = DecisionScope.SESSION, status = DecisionStatus.APPLIED)
        val ctx = builder().build(req())
        assertEquals(2, ctx.behavior.effectiveDecisions.size)
        val text = PersonaContextRenderer.renderBehaviorDecision(ctx)
        assertEquals(1, Regex("回应意图：").findAll(text).count(), "重复内容只渲染一次：$text")
    }

    // ---------- Relationship ----------

    @Test
    fun relationshipIsReadOnlyLabelWithoutIntimacyInstruction() = runBlocking {
        val before = db.operatorsQueries.getOperator("c1").executeAsOne()
        val ctx = builder().build(req())
        assertEquals("搭档", ctx.relationship?.relationLabel)
        assertEquals(42L, ctx.relationship?.intimacy)
        val summary = PersonaContextRenderer.renderRelationship(ctx)
        assertTrue(summary.contains("搭档"))
        assertFalse(summary.contains("42"), "不把 intimacy 数值写进 Prompt")
        assertFalse(PersonaContextRenderer.privateSegmentValues(ctx).values.joinToString("\n").contains("42"))
        val after = db.operatorsQueries.getOperator("c1").executeAsOne()
        assertEquals(before, after, "Builder 不得修改关系数据")
        val noneRel = builder().build(req(characterId = "c2")).relationship
        assertNull(noneRel, "关系为空 → null，不虚构")
    }

    // ---------- Optional sources ----------

    @Test
    fun optionalSourcesMergeWithProvenanceAndDeterministicDedupedRendering() = runBlocking {
        val impressions = listOf(
            PersonaImpressionItem(3, "用户", "喜欢", "红茶", "interaction", 0.8, "active", t0),
            PersonaImpressionItem(1, "用户", "喜欢", "红茶", "interaction", 0.9, "active", t0),
            PersonaImpressionItem(2, "用户", "讨厌", "吵闹", "preference", 0.7, "frozen", t0),
        )
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { request -> PersonaOptionalBlock("【长期记忆】用户曾在雨天送伞", ownerCharacterId = request.characterId, sessionId = request.sessionId, dataClass = PersonaContextDataClass.PRIVATE_USER_CHARACTER, visibility = PersonaContextVisibility.PRIVATE, sourceSurface = request.surface) },
            impressions = PersonaImpressionSource { listOf(impressions[2], impressions[0], impressions[1]) },
            plf = PersonaPlfSource { request -> PersonaOptionalBlock("PLF 语言指纹块", ownerCharacterId = request.characterId, sessionId = request.sessionId, dataClass = PersonaContextDataClass.PRIVATE_USER_CHARACTER, visibility = PersonaContextVisibility.PRIVATE, sourceSurface = request.surface) },
            knowledge = PersonaKnowledgeSource { request -> PersonaOptionalBlock("【知识库】罗德岛舰船资料", ownerCharacterId = request.characterId, sessionId = request.sessionId, dataClass = PersonaContextDataClass.PRIVATE_USER_CHARACTER, visibility = PersonaContextVisibility.PRIVATE, sourceSurface = request.surface) },
        )
        val b = builder(sources)
        val ctx1 = b.build(req())
        val ctx2 = b.build(req(query = "不同查询文本") ) // 可选源返回不变，用于确定性比较

        assertTrue(ctx1.memories.single().text.contains("雨天送伞"))
        assertTrue(PersonaContextRenderer.renderMemories(ctx1).contains("雨天送伞"))
        assertTrue(PersonaContextRenderer.renderPlf(ctx1).contains("PLF 语言指纹块"))
        assertTrue(PersonaContextRenderer.renderKnowledge(ctx1).contains("知识库"))
        // 印象按 layer → confidence desc → ...；同 factKey subject|predicate|value 去重（保留高置信 id=1 排序位置）
        assertEquals(listOf("喜欢", "讨厌"), ctx1.impressions.map { it.predicate })
        val impText = PersonaContextRenderer.renderImpressions(ctx1)
        assertTrue(impText.contains("红茶") && impText.contains("吵闹"), impText)
        assertEquals(1, Regex("红茶").findAll(impText).count(), "去重后只出现一次")
        // 来源信息正确
        assertEquals(setOf("definition", "runtime.global", "runtime.session", "behavior.pre", "relationship", "memory", "impressions", "plf", "knowledge"),
            ctx1.provenance.map { it.source }.toSet())
        assertEquals(PersonaSourceStatus.OK, ctx1.provenance.first { it.source == "memory" }.status)
        // 多次 build 输出稳定（相同 nowMs/输入）
        assertEquals(PersonaContextRenderer.privateSegmentValues(ctx1), PersonaContextRenderer.privateSegmentValues(ctx2))
        // Memory / PLF / Knowledge 不进入新增 Prompt 段（既有通道负责）
        val joined = PersonaContextRenderer.privateSegmentValues(ctx1).values.joinToString("\n")
        assertFalse(joined.contains("雨天送伞"))
        assertFalse(joined.contains("PLF 语言指纹块"))
        assertFalse(joined.contains("罗德岛舰船资料"))
    }

    @Test
    fun unavailableOptionalSourcesDegradeIndependentlyWithoutFailing() = runBlocking {
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { _ -> throw IllegalStateException("memory db down /secret/path") },
            impressions = PersonaImpressionSource { _ -> throw IllegalStateException("impressions down") },
            plf = PersonaPlfSource { _ -> throw IllegalStateException("plf down") },
            knowledge = PersonaKnowledgeSource { _ -> throw IllegalStateException("knowledge down") },
        )
        val ctx = builder(sources).build(req())
        assertTrue(ctx.definitionSource == PersonaContext.DEFINITION_LEGACY_FALLBACK)
        assertTrue(ctx.diagnostics.contains("memory_read_failed:IllegalStateException"))
        assertTrue(ctx.diagnostics.contains("impressions_read_failed:IllegalStateException"))
        assertTrue(ctx.diagnostics.contains("plf_read_failed:IllegalStateException"))
        assertTrue(ctx.diagnostics.contains("knowledge_read_failed:IllegalStateException"))
        // 诊断不含异常 message/路径/私人内容
        assertTrue(ctx.diagnostics.none { it.contains("/secret/path") || it.contains("db down") })
        assertEquals(PersonaSourceStatus.FAILED, ctx.provenance.first { it.source == "memory" }.status)
        assertEquals(PersonaSourceStatus.FAILED, ctx.provenance.first { it.source == "knowledge" }.status)
    }

    @Test
    fun expiredOptionalBlocksAreExcludedAndOversizedContentTruncated() = runBlocking {
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { request -> PersonaOptionalBlock("过期记忆", expiresAtMs = t0 - 1, ownerCharacterId = request.characterId, sessionId = request.sessionId, dataClass = PersonaContextDataClass.PRIVATE_USER_CHARACTER, visibility = PersonaContextVisibility.PRIVATE, sourceSurface = request.surface) },
            knowledge = PersonaKnowledgeSource { request -> PersonaOptionalBlock("有效知识 " + "很长".repeat(1000), expiresAtMs = t0 + 60_000, ownerCharacterId = request.characterId, sessionId = request.sessionId, dataClass = PersonaContextDataClass.PRIVATE_USER_CHARACTER, visibility = PersonaContextVisibility.PRIVATE, sourceSurface = request.surface) },
            plf = PersonaPlfSource { request -> PersonaOptionalBlock("PLF " + "x".repeat(2000), ownerCharacterId = request.characterId, sessionId = request.sessionId, dataClass = PersonaContextDataClass.PRIVATE_USER_CHARACTER, visibility = PersonaContextVisibility.PRIVATE, sourceSurface = request.surface) },
        )
        val ctx = builder(sources).build(req())
        assertTrue(ctx.memories.isEmpty(), "过期记忆被过滤")
        assertTrue(ctx.diagnostics.contains("memory_expired"))
        assertEquals(PersonaSourceStatus.EXPIRED, ctx.provenance.first { it.source == "memory" }.status)
        val knowledge = ctx.knowledgeContext!!
        assertTrue(knowledge.text.length <= PersonaContextBuilder.MAX_KNOWLEDGE_CHARS)
        assertTrue(ctx.plfContext!!.text.length <= PersonaContextBuilder.MAX_PLF_CHARS)
        // 渲染上限：privateSegmentValues 每段不超过 spec.maxChars
        val values = PersonaContextRenderer.privateSegmentValues(ctx)
        for (spec in PersonaContextPromptSegments.PRIVATE_SPECS) {
            assertTrue((values[spec.id] ?: "").length <= (spec.maxChars ?: Int.MAX_VALUE), "段 ${spec.id} 超长")
        }
    }

    @Test
    fun rejectedBlankAndExcessImpressionsAreFilteredAndCapped() = runBlocking {
        val raw = (1..12).map { i ->
            PersonaImpressionItem(i.toLong(), "用户", "习惯", "习惯$i", "interaction", 0.5 + i * 0.01, "active", t0)
        } + listOf(
            PersonaImpressionItem(100, "用户", "秘密", "被拒绝的内容", "interaction", 0.99, "rejected", t0),
            PersonaImpressionItem(101, "用户", "空值", "   ", "interaction", 0.99, "active", t0),
            PersonaImpressionItem(102, "", "空主题", "值", "interaction", 0.99, "active", t0),
        )
        val ctx = builder(PersonaOptionalSources(impressions = PersonaImpressionSource { raw }), maxImpressions = 8).build(req())
        assertEquals(8, ctx.impressions.size)
        assertTrue(ctx.impressions.none { it.predicate == "秘密" || it.predicate == "空值" || it.subject.isBlank() })
        val text = PersonaContextRenderer.renderImpressions(ctx, maxChars = 10_000)
        assertFalse(text.contains("被拒绝的内容"))
        assertTrue(text.length <= 520)
    }

    @Test
    fun impressionRendererLengthLimitAndEmptyFieldSuppression() = runBlocking {
        stateRepo.initialize("c1", t0) // 初始无情绪、tension=0、temp 空
        val ctx = builder(PersonaOptionalSources(
            impressions = PersonaImpressionSource { listOf(
                PersonaImpressionItem(1, "用户", "偏好", "极长的印象内容".repeat(100), "interaction", 0.8, "active", t0),
            ) },
        )).build(req())
        val emo = PersonaContextRenderer.renderStateEmotion(ctx)
        assertFalse(emo.contains("当前情绪："), "无情绪条目不输出空字段：$emo")
        assertFalse(emo.contains("会话临时情绪"), "无临时情绪不输出空字段")
        assertTrue(emo.contains("会话张力：0"), emo)
        val imp = PersonaContextRenderer.renderImpressions(ctx, maxChars = 80)
        assertTrue(imp.length <= 80 && imp.endsWith("…"), "超长印象被截断：len=${imp.length}")
    }

    @Test
    fun optionalSourcesFailClosedForUnknownSurfaceAndPrivateGroupContext() = runBlocking {
        var calls = 0
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { request ->
                calls++
                PersonaOptionalBlock(
                    text = "私聊内容",
                    ownerCharacterId = request.characterId,
                    sessionId = request.sessionId,
                    dataClass = PersonaContextDataClass.PRIVATE_USER_CHARACTER,
                    visibility = PersonaContextVisibility.PRIVATE,
                    sourceSurface = request.surface,
                )
            },
        )
        val unknown = builder(sources).build(req(surface = "unknown"))
        assertTrue(unknown.memories.isEmpty())
        assertEquals(0, calls, "未知 surface 不得查询可选来源")

        val group = builder(sources).build(req(sessionId = "group_a", surface = PersonaContextRequest.SURFACE_GROUP, groupMemberIds = setOf("c1")))
        assertTrue(group.memories.isEmpty(), "群聊不得注入 private_user_character")
        assertEquals(1, calls, "群聊仍可查询来源，但必须在 Builder 结果校验时拒绝私密块")
        assertTrue(group.diagnostics.contains("memory_visibility_denied"))
    }

    @Test
    fun publicGroupBlockRequiresExplicitMetadataAndMatchingScope() = runBlocking {
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { request ->
                PersonaOptionalBlock(
                    text = "公开群摘要",
                    ownerCharacterId = request.characterId,
                    sessionId = request.sessionId,
                    dataClass = PersonaContextDataClass.PUBLIC_GROUP_CONTEXT,
                    visibility = PersonaContextVisibility.PUBLIC_GROUP,
                    sourceSurface = request.surface,
                )
            },
        )
        val ctx = builder(sources).build(req(
            sessionId = "group_a",
            surface = PersonaContextRequest.SURFACE_GROUP,
            groupMemberIds = setOf("c1"),
        ))
        assertEquals("公开群摘要", ctx.memories.single().text)
        assertTrue(ctx.diagnostics.none { it == "memory_visibility_denied" })
    }

    // ---------- Group adapter isolation ----------

    @Test
    fun groupAdapterBuildsIsolatedPerMemberContextsAndDeterministicOrder() = runBlocking {
        activateStructured("c1")
        insertDecision("d_c1_group", sessionId = "group_test", turnId = "group:group_test:7", scope = DecisionScope.SESSION)
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { request -> PersonaOptionalBlock(if (request.characterId == "c1") "仅甲的记忆" else "仅乙的记忆", ownerCharacterId = request.characterId, sessionId = request.sessionId, dataClass = PersonaContextDataClass.PUBLIC_GROUP_CONTEXT, visibility = PersonaContextVisibility.SAFE_TO_SHARE, sourceSurface = request.surface) },
            impressions = PersonaImpressionSource { request ->
                if (request.characterId == "c1") listOf(PersonaImpressionItem(1, "用户", "称呼", "叫甲", "interaction", 0.9, "active", t0, characterId = request.characterId))
                else listOf(PersonaImpressionItem(2, "用户", "称呼", "叫乙", "preference", 0.9, "active", t0, characterId = request.characterId))
            },
        )
        val adapter = GroupPersonaContextAdapter(builder(sources))
        val request = GroupPersonaPromptRequest(
            groupId = "group_test", turnId = "group:group_test:7", phase = DecisionPhase.PRE, nowMs = t0,
            mode = "online", isAuto = false, isTempGroup = false,
            members = listOf(GroupPersonaMember("c2", "角色乙"), GroupPersonaMember("c1", "角色甲"), GroupPersonaMember("c2", "角色乙")),
            userText = "大家好",
        )
        val result = adapter.build(request)
        assertEquals(listOf("c1", "c2"), result.contexts.map { it.characterId }, "按 operatorId 稳定排序且去重")
        val c1 = result.contexts.first { it.characterId == "c1" }
        val c2 = result.contexts.first { it.characterId == "c2" }
        assertEquals("仅甲的记忆", c1.memories.single().text)
        assertEquals("仅乙的记忆", c2.memories.single().text)
        assertEquals("group_test", c1.sessionId)
        assertEquals("group:group_test:7", c1.turnId)
        assertEquals(PersonaContextRequest.SURFACE_GROUP, c1.surface)
        assertTrue(c1.behavior.effectiveDecisions.isNotEmpty(), "c1 本 turn 已持久化决策生效")
        assertTrue(c2.behavior.effectiveDecisions.isEmpty(), "c2 无决策，不混用 c1 的决策")

        val segment = PersonaContextRenderer.groupMemberSegmentValue(result.contexts)
        val c1Block = segment.substringAfter("成员 c1：").substringBefore("成员 c2：")
        val c2Block = segment.substringAfter("成员 c2：")
        assertTrue(c1Block.contains("warmth"), "c1 含自身结构化人格：$c1Block")
        assertTrue(c1Block.contains("叫甲") && !c1Block.contains("叫乙"), "c1 只含自己的印象")
        assertTrue(c2Block.contains("叫乙") && !c2Block.contains("叫甲"), "c2 只含自己的印象")
        assertFalse(c2Block.contains("warmth"), "c2 无结构化 Definition，不借用 c1 的人格")
        assertFalse(segment.contains("仅甲的记忆") || segment.contains("仅乙的记忆"), "记忆不进群聊新增段（避免重复注入与跨成员泄露）")
        // 重复构建输出稳定
        assertEquals(segment, PersonaContextRenderer.groupMemberSegmentValue(adapter.build(request).contexts))
    }

    @Test
    fun groupAdapterSkipsBlankMemberAndReportsNoMembers() = runBlocking {
        val adapter = GroupPersonaContextAdapter(builder())
        val empty = adapter.build(GroupPersonaPromptRequest("g", "turnG", DecisionPhase.PRE, t0, "online", false, false, emptyList(), "hi"))
        assertTrue(empty.contexts.isEmpty())
        assertEquals(listOf("group_no_members"), empty.diagnostics)
        val onlyBlank = adapter.build(GroupPersonaPromptRequest("g", "turnG", DecisionPhase.PRE, t0, "online", false, false,
            listOf(GroupPersonaMember(" ", "无")), "hi"))
        assertTrue(onlyBlank.contexts.isEmpty())
    }

    // ---------- 文案安全 ----------

    @Test
    fun segmentsNeverContainRawDiagnosticsOrDbStructureOrInternalErrors() = runBlocking {
        val ctx = builder(PersonaOptionalSources(
            memory = PersonaMemorySource { _ -> throw RuntimeException("SQLITE_ERROR: no such table: character_state /Users/private/path") },
        )).build(req())
        val joined = PersonaContextRenderer.privateSegmentValues(ctx).values.joinToString("\n")
        assertFalse(joined.contains("SQLITE"), joined)
        assertFalse(joined.contains("character_state"), joined)
        assertFalse(joined.contains("/Users/"), joined)
        assertFalse(joined.contains("memory_read_failed"), joined)
        assertFalse(joined.contains("LEGACY_PRIVATE_RAW"), joined)
        assertTrue(ctx.diagnostics.any { it.startsWith("memory_read_failed") })
    }

    // ---------- M2-F-02：跨场景可见性 / 成员隔离 / 来源查询策略 ----------

    private fun privateBlock(
        text: String,
        request: PersonaContextRequest,
        visibility: String = PersonaContextVisibility.PRIVATE,
        dataClass: String = PersonaContextDataClass.PRIVATE_USER_CHARACTER,
        owner: String = request.characterId,
        session: String = request.sessionId,
        surface: String = request.surface,
    ) = PersonaOptionalBlock(
        text = text,
        ownerCharacterId = owner,
        sessionId = session,
        dataClass = dataClass,
        visibility = visibility,
        sourceSurface = surface,
    )

    @Test
    fun relationshipAccessIsPrivateOnlyAndNeverQueriesForGroupOrTemporary() = runBlocking {
        var calls = 0
        val relation = PersonaRelationshipSource {
            calls++
            PersonaRelationshipSummary(relationLabel = "搭档", intimacy = 42)
        }
        val b = PersonaContextBuilder(
            definitionResolver = defResolver,
            stateRepository = stateRepo,
            decisionRepository = decisionRepo,
            relationshipSource = relation,
            optionalSources = PersonaOptionalSources.NONE,
        )
        val priv = b.build(req(sessionId = "session_c1"))
        assertEquals("搭档", priv.relationship?.relationLabel)
        assertEquals(1, calls, "private 允许读取关系")

        val group = b.build(req(sessionId = "group_a", surface = PersonaContextRequest.SURFACE_GROUP, groupMemberIds = setOf("c1")))
        assertNull(group.relationship, "group 不得带出全局私聊关系")
        assertEquals(1, calls, "group 不应调用关系来源")

        val temp = b.build(req(sessionId = "tmpgroup_x", surface = PersonaContextRequest.SURFACE_TEMPORARY_GROUP, groupMemberIds = setOf("c1")))
        assertNull(temp.relationship, "temporary_group 不得带出全局私聊关系")
        assertEquals(1, calls, "temporary_group 不应调用关系来源")

        // 生产 Db 来源自身也 fail-closed：非 private 请求直接返回 null。
        val dbSource = DbPersonaRelationshipSource(db)
        val base = PersonaContextSourceRequest("c1", "session_c1", "t1", DecisionPhase.PRE, PersonaContextSurface.PRIVATE, "online", "你好")
        assertNotNull(dbSource.load(base))
        assertNull(dbSource.load(base.copy(surface = PersonaContextSurface.GROUP, sessionId = "group_a", groupMemberIds = setOf("c1"))))
        assertNull(dbSource.load(base.copy(surface = PersonaContextSurface.TEMPORARY_GROUP, sessionId = "tmpgroup_x", groupMemberIds = setOf("c1"))))
        assertNull(dbSource.load(base.copy(surface = "unknown")))
    }

    @Test
    fun groupAndTemporaryOptionalSourcesRejectWrongScopeMetadataAndPrivateBlocks() = runBlocking {
        val groupReq = req(
            characterId = "c1", sessionId = "group_a", surface = PersonaContextRequest.SURFACE_GROUP,
            groupMemberIds = setOf("c1", "c2"),
        )
        var nextBlock: PersonaOptionalBlock? = null
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { nextBlock },
            plf = PersonaPlfSource { nextBlock },
            knowledge = PersonaKnowledgeSource { nextBlock },
        )
        val b = builder(sources)

        val groupPublic = privateBlock(
            "公开群摘要", groupReq,
            visibility = PersonaContextVisibility.SAFE_TO_SHARE,
            dataClass = PersonaContextDataClass.PUBLIC_GROUP_CONTEXT,
        )
        val malformed = listOf(
            "cross_member" to groupPublic.copy(ownerCharacterId = "c2"),
            "wrong_session" to groupPublic.copy(sessionId = "group_b"),
            "wrong_surface" to groupPublic.copy(sourceSurface = PersonaContextSurface.PRIVATE),
            "private_block" to privateBlock("私聊秘密", groupReq),
            "wrong_class" to groupPublic.copy(dataClass = PersonaContextDataClass.MEMBER_SCOPED_PRIVATE),
            "unknown_visibility" to groupPublic.copy(visibility = PersonaContextVisibility.UNKNOWN),
            "missing_metadata" to PersonaOptionalBlock("缺元数据秘密"),
        )
        for ((name, block) in malformed) {
            nextBlock = block
            val ctx = b.build(groupReq)
            assertTrue(ctx.memories.isEmpty(), "$name: 群聊不得注入不合法 memory: ${ctx.memories}")
            assertNull(ctx.plfContext, "$name: 群聊不得注入不合法 plf")
            assertNull(ctx.knowledgeContext, "$name: 群聊不得注入不合法 knowledge")
            assertTrue(ctx.diagnostics.contains("memory_visibility_denied"), "$name: 应记录 memory_visibility_denied")
            assertTrue(ctx.diagnostics.contains("plf_visibility_denied"), "$name: 应记录 plf_visibility_denied")
            assertTrue(ctx.diagnostics.contains("knowledge_visibility_denied"), "$name: 应记录 knowledge_visibility_denied")
            assertFalse(
                listOfNotNull(
                    ctx.memories.firstOrNull()?.text, ctx.plfContext?.text, ctx.knowledgeContext?.text,
                ).any { it.contains("私聊秘密") || it.contains("缺元数据秘密") },
                "$name: 拒绝内容不得出现在 Context",
            )
        }

        // 合规的 group 公开块（safe_to_share / public_group 均可）进入 Context。
        nextBlock = groupPublic
        val okGroup = b.build(groupReq)
        assertEquals("公开群摘要", okGroup.memories.single().text)
        assertEquals("公开群摘要", okGroup.plfContext?.text)
        assertEquals("公开群摘要", okGroup.knowledgeContext?.text)
        assertTrue(okGroup.diagnostics.none { it.endsWith("_visibility_denied") })

        val tempReq = req(
            characterId = "c1", sessionId = "tmpgroup_x", surface = PersonaContextRequest.SURFACE_TEMPORARY_GROUP,
            groupMemberIds = setOf("c1"),
        )
        // 临时群：默认拒绝 private 与 safe_to_share，只接受显式 public_group + public_group_context。
        for ((name, block) in listOf(
            "temp_private" to privateBlock("私聊秘密", tempReq),
            "temp_safe_to_share" to privateBlock(
                "可分享摘要", tempReq,
                visibility = PersonaContextVisibility.SAFE_TO_SHARE,
                dataClass = PersonaContextDataClass.PUBLIC_GROUP_CONTEXT,
            ),
            "temp_wrong_session" to privateBlock(
                "公开摘要", tempReq,
                visibility = PersonaContextVisibility.PUBLIC_GROUP,
                dataClass = PersonaContextDataClass.PUBLIC_GROUP_CONTEXT,
            ).copy(sessionId = "group_other"),
        )) {
            nextBlock = block
            val ctx = b.build(tempReq)
            assertTrue(ctx.memories.isEmpty(), "$name: 临时群不得注入该块：${ctx.memories}")
            assertNull(ctx.plfContext, name)
            assertNull(ctx.knowledgeContext, name)
            assertTrue(ctx.diagnostics.contains("memory_visibility_denied"), name)
        }
        nextBlock = privateBlock(
            "公开临时摘要", tempReq,
            visibility = PersonaContextVisibility.PUBLIC_GROUP,
            dataClass = PersonaContextDataClass.PUBLIC_GROUP_CONTEXT,
        )
        val okTemp = b.build(tempReq)
        assertEquals("公开临时摘要", okTemp.memories.single().text)
        assertEquals("公开临时摘要", okTemp.plfContext?.text)
        assertEquals("公开临时摘要", okTemp.knowledgeContext?.text)
    }

    @Test
    fun optionalQueriesFailClosedForUnknownSurfaceAndNonMembers() = runBlocking {
        var memoryCalls = 0
        var impressionCalls = 0
        var plfCalls = 0
        var knowledgeCalls = 0
        var relationshipCalls = 0
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { memoryCalls++; null },
            impressions = PersonaImpressionSource { impressionCalls++; emptyList() },
            plf = PersonaPlfSource { plfCalls++; null },
            knowledge = PersonaKnowledgeSource { knowledgeCalls++; null },
        )
        val b = PersonaContextBuilder(
            definitionResolver = defResolver,
            stateRepository = stateRepo,
            decisionRepository = decisionRepo,
            relationshipSource = PersonaRelationshipSource { relationshipCalls++; PersonaRelationshipSummary("搭档", 1) },
            optionalSources = sources,
        )
        val cases = listOf(
            "unknown" to req(
                sessionId = "group_unknown", surface = "unknown", groupMemberIds = setOf("c1"),
            ),
            "group_non_member" to req(
                sessionId = "group_a", surface = PersonaContextRequest.SURFACE_GROUP, groupMemberIds = setOf("c2"),
            ),
            "temp_non_member" to req(
                sessionId = "tmpgroup_x", surface = PersonaContextRequest.SURFACE_TEMPORARY_GROUP, groupMemberIds = setOf("c2"),
            ),
            "group_empty_members" to req(
                sessionId = "group_a", surface = PersonaContextRequest.SURFACE_GROUP, groupMemberIds = emptySet(),
            ),
        )
        for ((name, request) in cases) {
            val ctx = b.build(request)
            assertTrue(ctx.memories.isEmpty(), name)
            assertTrue(ctx.impressions.isEmpty(), name)
            assertNull(ctx.plfContext, name)
            assertNull(ctx.knowledgeContext, name)
            assertNull(ctx.relationship, name)
        }
        assertEquals(0, memoryCalls, "未知场景/非成员不得查询 memory")
        assertEquals(0, impressionCalls, "未知场景/非成员不得查询 impressions")
        assertEquals(0, plfCalls, "未知场景/非成员不得查询 PLF")
        assertEquals(0, knowledgeCalls, "未知场景/非成员不得查询 knowledge")
        assertEquals(0, relationshipCalls, "group/temp/unknown 不得查询关系")
    }

    @Test
    fun temporaryGroupAdapterUsesTemporarySurfaceAndNeverLeaksPrivateBlocksOrCrossMemberImpressions() = runBlocking {
        activateStructured("c1")
        val captured = ArrayList<PersonaContextSourceRequest>()
        val sources = PersonaOptionalSources(
            memory = PersonaMemorySource { r ->
                captured += r
                privateBlock("私聊记忆原文", req(characterId = r.characterId, sessionId = r.sessionId, surface = r.surface))
            },
            plf = PersonaPlfSource { r -> privateBlock("私聊 PLF", req(characterId = r.characterId, sessionId = r.sessionId, surface = r.surface)) },
            knowledge = PersonaKnowledgeSource { r -> privateBlock("私聊知识", req(characterId = r.characterId, sessionId = r.sessionId, surface = r.surface)) },
            impressions = PersonaImpressionSource { r ->
                captured += r
                listOf(
                    PersonaImpressionItem(1, "用户", "称呼", "叫甲", "interaction", 0.9, "active", t0, characterId = "c1"),
                    PersonaImpressionItem(2, "用户", "称呼", "叫乙", "interaction", 0.9, "active", t0, characterId = "c2"),
                    PersonaImpressionItem(3, "用户", "称呼", "旧无归属", "interaction", 0.9, "active", t0, characterId = ""),
                )
            },
        )
        val adapter = GroupPersonaContextAdapter(builder(sources))
        val request = GroupPersonaPromptRequest(
            groupId = "tmpgroup_abc", turnId = "tmpgroup:tmpgroup_abc:1", phase = DecisionPhase.PRE, nowMs = t0,
            mode = "online", isAuto = false, isTempGroup = true,
            members = listOf(GroupPersonaMember("c2", "角色乙"), GroupPersonaMember("c1", "角色甲")),
            userText = "临时相遇",
        )
        val result = adapter.build(request)
        assertEquals(listOf("c1", "c2"), result.contexts.map { it.characterId })
        val c1 = result.contexts.first { it.characterId == "c1" }
        val c2 = result.contexts.first { it.characterId == "c2" }
        assertEquals(PersonaContextRequest.SURFACE_TEMPORARY_GROUP, c1.surface)
        assertEquals("tmpgroup_abc", c1.sessionId)
        assertTrue(captured.isNotEmpty() && captured.all { it.surface == PersonaContextSurface.TEMPORARY_GROUP }, "群适配器必须传递 temporary_group surface：$captured")
        assertTrue(captured.filter { it.groupMemberIds.isNotEmpty() }.all { it.groupMemberIds == setOf("c1", "c2") }, "请求必须携带当前群成员集合")
        for (ctx in listOf(c1, c2)) {
            assertTrue(ctx.memories.isEmpty(), "临时群不得注入私聊 memory：${ctx.memories}")
            assertNull(ctx.plfContext, "临时群不得注入私聊 PLF")
            assertNull(ctx.knowledgeContext, "临时群不得注入私聊 knowledge")
            assertTrue(ctx.diagnostics.contains("memory_visibility_denied"))
            assertTrue(ctx.diagnostics.contains("plf_visibility_denied"))
            assertTrue(ctx.diagnostics.contains("knowledge_visibility_denied"))
        }
        assertEquals(listOf("叫甲"), c1.impressions.map { it.value }, "c1 只保留明确归属 c1 的印象（group/temp 拒绝空白旧行）")
        assertEquals(listOf("叫乙"), c2.impressions.map { it.value }, "c2 只保留明确归属 c2 的印象")
        val segment = PersonaContextRenderer.groupMemberSegmentValue(result.contexts)
        assertFalse(segment.contains("私聊记忆原文") || segment.contains("私聊 PLF") || segment.contains("私聊知识"), "临时群成员段不得出现私聊可选来源文本")
        val c1Block = segment.substringAfter("成员 c1：").substringBefore("成员 c2：")
        val c2Block = segment.substringAfter("成员 c2：")
        assertTrue(c1Block.contains("叫甲") && !c1Block.contains("叫乙"), "成员印象按成员隔离：c1=$c1Block")
        assertTrue(c2Block.contains("叫乙") && !c2Block.contains("叫甲"), "成员印象按成员隔离：c2=$c2Block")
    }

    @Test
    fun impressionsQueryFiltersByOwnerAndCharacterWithLegacyBlankCompatibility() = runBlocking {
        val repo = ImpressionRepository(db)
        fun draft(factKey: String, ownerId: String, characterId: String, value: String) = ImpressionDraft(
            ownerType = "operator", ownerId = ownerId, characterId = characterId,
            layer = "ongoing", subject = "用户", predicate = "对角色", value = value,
            polarity = "positive", factKey = factKey, confidence = 0.8, tone = "positive",
            evidenceCount = 1, firstSeenAt = t0, lastConfirmedAt = t0,
        )
        repo.upsert(draft("f:c1:own", "c1", "c1", "甲印象"), t0)
        repo.upsert(draft("f:c1:blank", "c1", "", "旧版印象"), t0)
        repo.upsert(draft("f:c1:cross", "c1", "c2", "乙脏数据"), t0)
        repo.upsert(draft("f:c2:own", "c2", "c2", "乙自己的印象"), t0)

        val source = operaImpressionsSource(db)
        val privateReq = req(characterId = "c1", sessionId = "session_c1")
        val privateFromSource = source.load(privateReq.sourceRequest()).map { it.value }.toSet()
        assertEquals(setOf("甲印象", "旧版印象"), privateFromSource, "查询层精确过滤 owner+characterId，并兼容旧行 characterId=''")

        val privateCtx = builder(PersonaOptionalSources(impressions = source)).build(privateReq)
        assertEquals(setOf("甲印象", "旧版印象"), privateCtx.impressions.map { it.value }.toSet())

        val groupReq = req(
            characterId = "c1", sessionId = "group_a", surface = PersonaContextRequest.SURFACE_GROUP,
            groupMemberIds = setOf("c1", "c2"),
        )
        val groupCtx = builder(PersonaOptionalSources(impressions = source)).build(groupReq)
        assertEquals(setOf("甲印象"), groupCtx.impressions.map { it.value }.toSet(), "群聊只保留明确归属当前成员的印象（不含跨角色脏数据与未归属旧行）")

        val tempReq = req(
            characterId = "c1", sessionId = "tmpgroup_x", surface = PersonaContextRequest.SURFACE_TEMPORARY_GROUP,
            groupMemberIds = setOf("c1"),
        )
        val tempCtx = builder(PersonaOptionalSources(impressions = source)).build(tempReq)
        assertEquals(setOf("甲印象"), tempCtx.impressions.map { it.value }.toSet())

        // 非成员 / 未知 surface 时来源与 Builder 均不查询。
        assertTrue(source.load(groupReq.sourceRequest().copy(groupMemberIds = setOf("c2"))).isEmpty(), "非成员请求来源层 fail-closed")
        assertTrue(source.load(privateReq.sourceRequest().copy(surface = "unknown")).isEmpty())
        // Builder 对群/临时群拒绝空白 characterId 与跨成员条目（即便自定义来源未过滤）。
        val rawSource = PersonaImpressionSource { _ ->
            listOf(
                PersonaImpressionItem(1, "用户", "称呼", "归属自己", "interaction", 0.9, "active", t0, characterId = "c1"),
                PersonaImpressionItem(2, "用户", "称呼", "跨成员", "interaction", 0.9, "active", t0, characterId = "c2"),
                PersonaImpressionItem(3, "用户", "称呼", "空白归属", "interaction", 0.9, "active", t0, characterId = ""),
            )
        }
        val g2 = builder(PersonaOptionalSources(impressions = rawSource)).build(groupReq)
        assertEquals(listOf("归属自己"), g2.impressions.map { it.value })
    }

}
