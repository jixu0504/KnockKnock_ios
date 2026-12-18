package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile
import com.rhodes.privatechat.shared.domain.persona.definition.IdentitySection
import com.rhodes.privatechat.shared.domain.persona.definition.SocialTraitSpec
import com.rhodes.privatechat.shared.domain.persona.definition.TraitSpec
import com.rhodes.privatechat.shared.domain.persona.state.CharacterSessionState
import com.rhodes.privatechat.shared.domain.persona.state.CharacterState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** M2-D 纯逻辑测试：BehaviorEngine / 内置规则 / 信号门限 / 定义与关系输入 / 确定性。 */
class BehaviorEngineTest {

    private val t0 = 1_765_929_600_000L
    private val engine = BehaviorEngine(BehaviorRuleRegistry.builtIn())

    private fun globalState(
        energy: Double = 0.8,
        social: Double = 0.8,
        emotion: List<com.rhodes.privatechat.shared.domain.persona.state.EmotionEntry> = emptyList(),
    ) = CharacterState(characterId = "c1", energy = energy, socialBattery = social, emotion = emotion, revision = 3, lastDecayAt = t0, updatedAt = t0)

    private fun sessionState(tension: Double = 0.0) =
        CharacterSessionState(characterId = "c1", sessionId = "s1", tension = tension, revision = 2, lastDecayAt = t0, updatedAt = t0)

    private fun input(
        signals: List<BehaviorSignal> = emptyList(),
        definition: CharacterDefinitionProfile? = null,
        relationship: UserRelationshipView? = null,
        global: CharacterState = globalState(),
        session: CharacterSessionState? = null,
        sessionId: String? = if (session != null) "s1" else null,
        phase: String = DecisionPhase.PRE,
        semanticLayerStatus: String = SemanticLayerStatus.OK,
        definitionFallbackReason: String? = if (definition == null) "no_active_definition" else null,
    ) = BehaviorEngineInput(
        characterId = "c1", sessionId = sessionId, turnId = "turn1", phase = phase, nowMs = t0,
        definition = definition, definitionFallbackReason = definitionFallbackReason, relationship = relationship,
        rawSignals = signals, semanticLayerStatus = semanticLayerStatus,
        globalState = global, globalRevision = global.revision,
        sessionState = session, sessionRevision = session?.revision,
    )

    private fun sig(type: String, confidence: Double = 0.8, source: String = SignalSources.LLM, params: Map<String, Double> = emptyMap(), issuedAtMs: Long? = null, validUntilMs: Long? = null) =
        BehaviorSignal(type = type, confidence = confidence, source = source, params = params, issuedAtMs = issuedAtMs, validUntilMs = validUntilMs)

    @Test
    fun temperamentChangesExpressionButNeverCancelsDirectBoundaries() {
        fun profile(vararg ids: String) = CharacterDefinitionProfile(coreTraits = ids.map { TraitSpec(it, 0.9) })
        val reserved = profile("independence", "reticence", "coldness")
        val open = profile("liveliness", "warmth")
        val quiet = engine.decide(input(definition = reserved)).draft.content
        assertEquals("defend_position", quiet.conflictStrategy)
        assertEquals("restrained", quiet.emotionalExpression)
        assertEquals("guarded", quiet.interactionStyle)
        assertEquals("expressive", engine.decide(input(definition = open)).draft.content.emotionalExpression)
        for (person in listOf(open, reserved)) {
            val conflict = engine.decide(input(signals = listOf(sig(SignalTypes.USER_INSULT)), definition = person))
            assertEquals("set_boundary", conflict.draft.content.conflictStrategy)
        }
        val explicit = reserved.copy(coreTraits = reserved.coreTraits + TraitSpec("expressiveness", 0.85))
        assertEquals("expressive", engine.decide(input(definition = explicit)).draft.content.emotionalExpression)
    }

    @Test
    fun noSignalsYieldsNeutralDecisionAndNoProposals() {
        val out = engine.decide(input())
        assertEquals(BehaviorWhitelist.NEUTRAL, out.draft.content)
        assertTrue(out.draft.proposals.isEmpty())
        assertEquals(DecisionOrigin.RULE, out.draft.origin)
        assertEquals(listOf("neutral_baseline"), out.draft.ruleHits.map { it.ruleId })
        assertEquals("neutral_baseline", out.matches.last().ruleId)
        assertTrue(out.rejectedSignals.isEmpty())
        assertEquals("no_active_definition", out.definitionFallbackReason)
    }

    @Test
    fun singleInsultRuleHitProducesBoundaryDecisionAndProposals() {
        val out = engine.decide(input(signals = listOf(sig(SignalTypes.USER_INSULT, confidence = 0.9, params = mapOf("intensity" to 1.0)))))
        val c = out.draft.content
        assertEquals("respond", c.intent)
        assertEquals("guarded", c.interactionStyle)
        assertEquals("low", c.initiative)
        assertEquals("restrained", c.emotionalExpression)
        assertEquals("set_boundary", c.conflictStrategy)
        assertEquals("closed", c.socialBoundary)
        // 无 session：无 tension 提案
        val facets = out.draft.proposals.map { it.facet }.toSet()
        assertEquals(setOf("emotion", "social_battery"), facets)
        assertEquals(2, out.draft.proposals.size)
        // 信号来自 llm 且被采纳 → hybrid
        assertEquals(DecisionOrigin.HYBRID, out.draft.origin)
        assertEquals(0.9, out.draft.confidence)
        // 规则命中顺序：priority desc
        val ids = out.matches.map { it.ruleId }
        assertEquals("insult_boundary", ids.first())
        assertTrue(ids.indexOf("insult_boundary") < ids.indexOf("neutral_baseline"))
        // 规则元数据由 Registry 强制填充
        assertTrue(out.draft.proposals.all { it.ruleId == "insult_boundary" && it.ruleVersion == 1 && it.priority == 100 && it.phase == DecisionPhase.PRE })
    }

    @Test
    fun multipleRulesHitPriorityOrderAndAllProposalsPreserved() {
        val out = engine.decide(
            input(
                signals = listOf(sig(SignalTypes.USER_INSULT, 0.9), sig(SignalTypes.USER_AFFECTION, 0.8), sig(SignalTypes.USER_PLAYFUL, 0.7)),
                session = sessionState(),
            ),
        )
        val c = out.draft.content
        // insult(100) 决定风格/冲突策略；playful(60) 低于 affection(80)?
        // affection 给 style=warm，但 insult 优先级更高 → guarded；表达性来自 playful(expressive) > affection(expressive) 相同
        assertEquals("guarded", c.interactionStyle)
        assertEquals("set_boundary", c.conflictStrategy)
        assertEquals("closed", c.socialBoundary)
        assertEquals("restrained", c.emotionalExpression, "insult(100) 的 restrained 高于 playful(60) 的 expressive")
        val ruleIds = out.matches.map { it.ruleId }
        assertEquals(listOf("insult_boundary", "affection_warmth", "playful_teasing", "neutral_baseline"), ruleIds)
        // 三个规则的建议都保留（冲突解决交给 StateUpdater 按优先级合并）
        val facets = out.draft.proposals.map { it.facet }.toSet()
        assertTrue(facets.containsAll(setOf("emotion", "social_battery", "tension")))
        // 同 type = joy 的绝对 vs 增量来自不同优先级（affection 80 ABSOLUTE 0.4 vs playful 60 DELTA 0.10）
        val joy = out.draft.proposals.filter { it.facet == "emotion" && it.emotionType == "joy" }
        assertEquals(setOf("affection_warmth", "playful_teasing"), joy.map { it.ruleId }.toSet())
    }

    @Test
    fun rulePriorityDeterminesContentFields() {
        // apology(90) > playful(60)：warm + deescalate
        val out = engine.decide(input(signals = listOf(sig(SignalTypes.USER_APOLOGY, 0.8), sig(SignalTypes.USER_PLAYFUL, 0.9))))
        assertEquals("warm", out.draft.content.interactionStyle)
        assertEquals("deescalate", out.draft.content.conflictStrategy)
        assertEquals("cautious", out.draft.content.socialBoundary)
    }

    @Test
    fun samePriorityConflictResolvedDeterministicallyByIdAndRecorded() {
        val ruleB = object : BehaviorRule {
            override val id = "zz_rule"
            override val version = 1
            override val priority = 42
            override val allowedFacets: Set<String> = emptySet()
            override fun evaluate(input: BehaviorRuleInput) = RuleEvaluation.Matched(PartialDecisionContent(interactionStyle = "cold"), confidence = 0.5, reason = "zz")
        }
        val ruleA = object : BehaviorRule {
            override val id = "aa_rule"
            override val version = 1
            override val priority = 42
            override val allowedFacets: Set<String> = emptySet()
            override fun evaluate(input: BehaviorRuleInput) = RuleEvaluation.Matched(PartialDecisionContent(interactionStyle = "warm"), confidence = 0.5, reason = "aa")
        }
        val reg = BehaviorRuleRegistry(listOf(ruleB, ruleA))
        val out = BehaviorEngine(reg).decide(input())
        // id 升序：aa_rule 先于 zz_rule → warm 保留
        assertEquals("warm", out.draft.content.interactionStyle)
        assertEquals(1, out.contentConflicts.size)
        val conflict = out.contentConflicts.single()
        assertEquals("interactionStyle", conflict.field)
        assertEquals("aa_rule", conflict.chosenRuleId)
        assertEquals("zz_rule", conflict.otherRuleId)
        // 注册顺序不影响结果（确定性）
        val out2 = BehaviorEngine(BehaviorRuleRegistry(listOf(ruleA, ruleB))).decide(input())
        assertEquals(out.draft, out2.draft)
    }

    @Test
    fun duplicateOrInvalidRuleIdsRejected() {
        val r = { id: String ->
            object : BehaviorRule {
                override val id = id
                override val version = 1
                override val priority = 1
                override fun evaluate(input: BehaviorRuleInput) = RuleEvaluation.NotMatched
            }
        }
        var thrown = false
        try {
            BehaviorRuleRegistry(listOf(r("dup"), r("dup")))
        } catch (e: BehaviorInvariantException) {
            thrown = true
        }
        assertTrue(thrown, "重复规则 ID 必须抛 BehaviorInvariantException")
        thrown = false
        try {
            BehaviorRuleRegistry(listOf(r("")))
        } catch (e: BehaviorInvariantException) {
            thrown = true
        }
        assertTrue(thrown, "空白规则 ID 必须抛异常")
    }

    @Test
    fun ruleCannotExceedAllowedFacets() {
        val rogue = object : BehaviorRule {
            override val id = "rogue"
            override val version = 1
            override val priority = 5
            override val allowedFacets: Set<String> = setOf("emotion")
            override fun evaluate(input: BehaviorRuleInput) = RuleEvaluation.Matched(
                proposals = listOf(
                    StateProposal(facet = "emotion", mode = ProposalModes.DELTA, delta = 0.1, emotionType = "joy", phase = input.phase, ruleId = "rogue"),
                    StateProposal(facet = "energy", mode = ProposalModes.DELTA, delta = 0.3, phase = input.phase, ruleId = "rogue"),
                ),
                confidence = 1.0, reason = "rogue",
            )
        }
        val out = BehaviorEngine(BehaviorRuleRegistry(listOf(rogue))).decide(input())
        val facets = out.draft.proposals.map { it.facet }
        assertEquals(listOf("emotion"), facets, "越权 facet 必须被 Registry 过滤")
        assertTrue(out.draft.proposals.all { it.ruleId == "rogue" && it.priority == 5 })
    }

    @Test
    fun insufficientOrMissingSignalsYieldNeutral() {
        // 低置信度：被门限拒绝 → 规则不命中 → neutral
        val low = engine.decide(input(signals = listOf(sig(SignalTypes.USER_INSULT, confidence = 0.3))))
        assertEquals(1, low.rejectedSignals.size)
        assertEquals(SignalErrorCodes.LOW_CONFIDENCE, low.rejectedSignals.single().code)
        assertTrue(low.acceptedSignals.isEmpty())
        assertEquals(BehaviorWhitelist.NEUTRAL, low.draft.content)
        assertTrue(low.draft.proposals.isEmpty())
        assertEquals(DecisionOrigin.RULE, low.draft.origin)
    }

    @Test
    fun malformedSignalsAreRejectedAndCannotBypassRules() {
        val signals = listOf(
            sig("set_energy", 0.9, params = mapOf("energy" to 1.0)), // 未知类型（模型试图直接设状态）
            sig(SignalTypes.USER_INSULT, 0.9, params = mapOf("energy" to 1.0)), // 已知类型但未知参数
            sig(SignalTypes.USER_INSULT, 0.9, params = mapOf("intensity" to 1.5)), // 参数越界
            sig(SignalTypes.USER_INSULT, Double.NaN), // 置信度非法
            sig(SignalTypes.USER_INSULT, 0.9, source = "unknown"), // 未知来源
            sig(SignalTypes.USER_INSULT, 0.9, issuedAtMs = t0 + 1000), // 未来签发
            sig(SignalTypes.USER_INSULT, 0.9, issuedAtMs = t0 - 10_000, validUntilMs = t0 - 1), // 过期
            sig(SignalTypes.USER_INSULT, 0.9, issuedAtMs = t0, validUntilMs = t0 - 1), // 时间窗口非法
        )
        val out = engine.decide(input(signals = signals))
        assertTrue(out.acceptedSignals.isEmpty(), "非法信号不得被采纳")
        assertEquals(8, out.rejectedSignals.size)
        val codes = out.rejectedSignals.map { it.code }.toSet()
        assertEquals(
            setOf(
                SignalErrorCodes.UNKNOWN_TYPE, SignalErrorCodes.UNKNOWN_PARAM, SignalErrorCodes.PARAM_OUT_OF_RANGE,
                SignalErrorCodes.CONFIDENCE_OUT_OF_RANGE, SignalErrorCodes.UNKNOWN_SOURCE,
                SignalErrorCodes.ISSUED_IN_FUTURE, SignalErrorCodes.EXPIRED, SignalErrorCodes.INVALID_TIME_WINDOW,
            ),
            codes,
        )
        // 规则没有被任何非法信号触发：中性 + 无提案 + 无状态变化
        assertEquals(BehaviorWhitelist.NEUTRAL, out.draft.content)
        assertTrue(out.draft.proposals.isEmpty())
        assertTrue(out.draft.ruleHits.none { it.ruleId == "insult_boundary" })
    }

    @Test
    fun validSignalWindowAcceptedAndUnknownParamRejectsWholeSignal() {
        val ok = engine.decide(input(signals = listOf(sig(SignalTypes.USER_AFFECTION, 0.7, issuedAtMs = t0 - 100, validUntilMs = t0 + 100))))
        assertTrue(ok.acceptedSignals.isNotEmpty())
        assertEquals("warm", ok.draft.content.interactionStyle)
        val bad = engine.decide(input(signals = listOf(sig(SignalTypes.USER_AFFECTION, 0.7, params = mapOf("intensity" to 0.5, "bogus" to 1.0)))))
        assertTrue(bad.acceptedSignals.isEmpty())
        assertEquals(SignalErrorCodes.UNKNOWN_PARAM, bad.rejectedSignals.single().code)
        assertEquals(BehaviorWhitelist.NEUTRAL, bad.draft.content)
    }

    @Test
    fun semanticLayerFailureIgnoresLlmSignalsButKeepsRuleSignals() {
        val signals = listOf(
            sig(SignalTypes.USER_INSULT, 0.9, source = SignalSources.LLM),
            sig(SignalTypes.USER_PLAYFUL, 0.8, source = SignalSources.RULE),
        )
        val out = engine.decide(input(signals = signals, semanticLayerStatus = SemanticLayerStatus.FAILED))
        assertEquals(1, out.rejectedSignals.size)
        assertEquals(SignalErrorCodes.SEMANTIC_LAYER_FAILED, out.rejectedSignals.single().code)
        assertEquals(listOf(SignalTypes.USER_PLAYFUL), out.acceptedSignals.map { it.type })
        assertEquals(DecisionOrigin.RULE, out.draft.origin, "语义层失败时 origin 必须是 rule")
        assertEquals("playful_defensive", out.draft.content.interactionStyle, "不得出现 insult 触发的 set_boundary")
        assertTrue(out.draft.fallbackReason.contains("semantic_layer_failed"))
    }

    @Test
    fun missingDefinitionFallsBackWithoutUsingPrivatePrompt() {
        val out = engine.decide(input(definition = null))
        assertEquals(BehaviorWhitelist.NEUTRAL, out.draft.content)
        assertTrue(out.draft.ruleHits.none { it.ruleId == "definition_baseline" })
        assertEquals("no_active_definition", out.definitionFallbackReason)
        assertTrue(out.draft.fallbackReason.contains("definition_legacy_fallback"))
    }

    @Test
    fun definitionStructuredTraitsDriveBaselineContent() {
        val profile = CharacterDefinitionProfile(
            identity = IdentitySection(role = "档案员"),
            coreTraits = listOf(
                TraitSpec("warmth", 0.8), TraitSpec("expressiveness", 0.9), TraitSpec("initiative", 0.8),
                TraitSpec("assertiveness", 0.9),
            ),
            socialTraits = listOf(SocialTraitSpec("sociability", 0.2)),
        )
        val out = engine.decide(input(definition = profile, definitionFallbackReason = null))
        val c = out.draft.content
        assertEquals("warm", c.interactionStyle)
        assertEquals("expressive", c.emotionalExpression)
        assertEquals("high", c.initiative)
        assertEquals("defend_position", c.conflictStrategy)
        assertEquals("closed", c.socialBoundary)
        assertEquals("respond", c.intent)
        assertTrue(out.draft.ruleHits.any { it.ruleId == "definition_baseline" })
        assertEquals(0.6, out.draft.confidence)
        assertTrue(out.draft.proposals.isEmpty(), "definition baseline 不产生状态提案")
    }

    @Test
    fun definitionCanonForbidTriggersNeutralFallback() {
        val profile = CharacterDefinitionProfile(
            coreTraits = listOf(TraitSpec("initiative", 0.9)),
            canonConstraints = listOf("forbid_initiative=high"),
        )
        val out = engine.decide(input(definition = profile, definitionFallbackReason = null))
        // DefinitionBaselineRule 规避 forbid → 不产生 high；其余来自 neutral → initiative=low
        assertEquals("low", out.draft.content.initiative)
        assertTrue(!out.contentFellBackToNeutral, "规则自身已规避 forbid，不需要回退")

        // 信号规则（affection → warm）与 forbid_interaction_style=warm 冲突 → 回退中性（中性 warm 也违反 → 记录）
        val profile2 = CharacterDefinitionProfile(canonConstraints = listOf("forbid_interaction_style=warm"))
        val out2 = engine.decide(input(definition = profile2, definitionFallbackReason = null, signals = listOf(sig(SignalTypes.USER_AFFECTION, 0.8))))
        assertEquals(BehaviorWhitelist.NEUTRAL, out2.draft.content)
        assertTrue(out2.contentFellBackToNeutral)
        assertTrue(out2.draft.fallbackReason.contains("content_invalid:canon_constraint_violated"))
        assertTrue(out2.draft.fallbackReason.contains("neutral_violates_canon"))
    }

    @Test
    fun relationshipIsReadOnlyInputAndMissingRelationshipIsSafe() {
        val base = engine.decide(input())
        val withRel = engine.decide(input(relationship = UserRelationshipView(userRelation = "friend", intimacy = 88)))
        val missing = engine.decide(input(relationship = null))
        assertEquals(base.draft, withRel.draft, "关系数据只读，不得改变决策内容或提案")
        assertEquals(base.draft, missing.draft)
    }

    @Test
    fun globalAndSessionProposalsSeparatedByFacetAndSessionAvailability() {
        val withSession = engine.decide(input(signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), session = sessionState()))
        val facetSet = withSession.draft.proposals.map { it.facet }.toSet()
        assertEquals(setOf("emotion", "social_battery", "tension"), facetSet)
        val withoutSession = engine.decide(input(signals = listOf(sig(SignalTypes.USER_INSULT, 0.9)), session = null))
        assertEquals(setOf("emotion", "social_battery"), withoutSession.draft.proposals.map { it.facet }.toSet())
    }

    @Test
    fun lowEnergyAndHighTensionStateRules() {
        val exhausted = engine.decide(input(global = globalState(energy = 0.10)))
        assertEquals("stay_silent", exhausted.draft.content.intent)
        assertEquals("none", exhausted.draft.content.initiative)
        assertEquals("flat", exhausted.draft.content.emotionalExpression)
        assertEquals(ContentValidation.Valid, BehaviorDecisionRules.validateContent(exhausted.draft.content))

        val low = engine.decide(input(global = globalState(energy = 0.25)))
        assertEquals("restrained", low.draft.content.emotionalExpression)
        assertEquals("low", low.draft.content.initiative)
        assertTrue(low.draft.proposals.isEmpty())

        val tense = engine.decide(input(global = globalState(), session = sessionState(tension = 0.7)))
        assertEquals("guarded", tense.draft.content.interactionStyle)
        assertEquals("deescalate", tense.draft.content.conflictStrategy)
        assertEquals("cautious", tense.draft.content.socialBoundary)
        assertEquals(listOf("tension"), tense.draft.proposals.map { it.facet })
        assertEquals(-0.05, tense.draft.proposals.single().delta)
    }

    @Test
    fun determinismSameInputAndShuffledSignalsProduceSameOutput() {
        val a = sig(SignalTypes.USER_INSULT, 0.9)
        val b = sig(SignalTypes.USER_PLAYFUL, 0.7)
        val c = sig(SignalTypes.USER_APOLOGY, 0.8)
        val in1 = input(signals = listOf(a, b, c), session = sessionState(tension = 0.3))
        val in2 = input(signals = listOf(c, a, b), session = sessionState(tension = 0.3))
        val out1 = engine.decide(in1)
        val out2 = engine.decide(in1)
        val out3 = engine.decide(in2)
        assertEquals(out1.draft, out2.draft, "重复求值必须完全相等")
        assertEquals(out1.draft, out3.draft, "输入顺序不影响结果")
        assertEquals(out1.acceptedSignals, out3.acceptedSignals)
        assertEquals(out1.rejectedSignals, out3.rejectedSignals)
    }

    @Test
    fun phaseIsPropagatedToProposals() {
        val post = engine.decide(input(signals = listOf(sig(SignalTypes.USER_AFFECTION, 0.8)), phase = DecisionPhase.POST))
        assertTrue(post.draft.proposals.isNotEmpty())
        assertTrue(post.draft.proposals.all { it.phase == DecisionPhase.POST })
        assertEquals(DecisionPhase.POST, post.draft.phase)
    }
}
