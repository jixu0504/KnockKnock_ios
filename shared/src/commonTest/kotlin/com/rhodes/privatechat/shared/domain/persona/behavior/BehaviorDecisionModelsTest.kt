package com.rhodes.privatechat.shared.domain.persona.behavior

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** M2-D 决策模型测试：白名单/一致性、canon 标记、状态流转、语义信号门限边界。 */
class BehaviorDecisionModelsTest {

    private val t0 = 1_765_929_600_000L

    private fun content(
        intent: String = "respond",
        style: String = "warm",
        initiative: String = "low",
        expression: String = "restrained",
        conflict: String = "none",
        boundary: String = "open",
    ) = BehaviorDecisionContent(intent, style, initiative, expression, conflict, boundary)

    @Test
    fun contentValidationWhitelistAndCrossFieldConstraints() {
        assertEquals(ContentValidation.Valid, BehaviorDecisionRules.validateContent(BehaviorWhitelist.NEUTRAL))
        fun err(c: BehaviorDecisionContent): String? =
            (BehaviorDecisionRules.validateContent(c) as? ContentValidation.Invalid)?.code
        assertEquals("intent_not_in_whitelist", err(content(intent = "dance")))
        assertEquals("stay_silent_requires_initiative_none", err(content(intent = "stay_silent", initiative = "high")))
        // Boundaries and refusal retain the character's own voice.
        assertEquals(null, err(content(conflict = "set_boundary", style = "warm")))
        assertEquals(null, err(content(intent = "refuse", expression = "expressive")))
        assertEquals(null, err(content(intent = "refuse", style = "playful_defensive", expression = "expressive", conflict = "set_boundary")))
        // 合法组合
        assertEquals(null, err(content(intent = "stay_silent", initiative = "none", expression = "flat")))
        assertEquals(null, err(content(conflict = "set_boundary", style = "guarded")))
        assertEquals(null, err(content(intent = "refuse", expression = "flat")))
    }

    @Test
    fun canonConstraintsStructuredMarkersAreHardConstraints() {
        val canon = listOf("never reveal secrets", "forbid_interaction_style=cold", "forbid_intent=stay_silent")
        val forbids = BehaviorDecisionRules.canonForbids(canon)
        assertEquals(setOf("cold"), forbids["interaction_style"])
        assertEquals(setOf("stay_silent"), forbids["intent"])
        assertTrue("never reveal secrets" !in forbids.keys)

        val cold = content(style = "cold")
        val v = BehaviorDecisionRules.validateContent(cold, canon) as ContentValidation.Invalid
        assertEquals("canon_constraint_violated", v.code)
        assertTrue(v.detail.contains("forbid_interaction_style=cold"))

        val staySilent = content(intent = "stay_silent", initiative = "none", expression = "flat")
        val v2 = BehaviorDecisionRules.validateContent(staySilent, canon) as ContentValidation.Invalid
        assertEquals("canon_constraint_violated", v2.code)

        // 不匹配的 canon 文本不影响合法内容
        assertEquals(ContentValidation.Valid, BehaviorDecisionRules.validateContent(BehaviorWhitelist.NEUTRAL, canon))
    }

    @Test
    fun decisionStatusTransitionsAreStrict() {
        val targets = listOf(
            DecisionStatus.APPLIED, DecisionStatus.PARTIALLY_APPLIED, DecisionStatus.REJECTED, DecisionStatus.FALLBACK,
        )
        for (t in targets) {
            assertTrue(DecisionStatusRules.canTransition(DecisionStatus.PROPOSED, t), "proposed → $t 应允许")
        }
        // 终态不可修改
        for (terminal in targets + DecisionStatus.PROPOSED) {
            val ok = DecisionStatusRules.canTransition(DecisionStatus.APPLIED, terminal)
            assertFalse(ok, "applied 是终态，不得迁移到 $terminal")
        }
        for (from in listOf(DecisionStatus.PARTIALLY_APPLIED, DecisionStatus.REJECTED, DecisionStatus.FALLBACK)) {
            assertTrue(DecisionStatusRules.isTerminal(from))
            for (to in DecisionStatus.ALL) assertFalse(DecisionStatusRules.canTransition(from, to), "$from 是终态")
        }
        assertFalse(DecisionStatusRules.isTerminal(DecisionStatus.PROPOSED))
        assertFalse(DecisionStatusRules.canTransition("proposed", "unknown_status"))
        assertFalse(DecisionStatusRules.canTransition("unknown_status", DecisionStatus.APPLIED))
        assertFalse(DecisionStatusRules.isTerminal("unknown_status"))
        assertTrue(DecisionStatusRules.isValid(DecisionStatus.APPLIED))
        assertFalse(DecisionStatusRules.isValid("weird"))
    }

    @Test
    fun signalGateBoundaries() {
        fun sig(type: String, conf: Double, params: Map<String, Double> = emptyMap()) =
            BehaviorSignal(type = type, confidence = conf, source = SignalSources.LLM, params = params)

        // 门限：恰好 0.5 接受；0.499 拒绝
        val atThreshold = BehaviorSignalGate.filter(listOf(sig(SignalTypes.USER_INSULT, 0.5)), t0)
        assertEquals(1, atThreshold.accepted.size)
        val below = BehaviorSignalGate.filter(listOf(sig(SignalTypes.USER_INSULT, 0.4999)), t0)
        assertTrue(below.accepted.isEmpty())
        assertEquals(SignalErrorCodes.LOW_CONFIDENCE, below.rejected.single().code)

        // 未知类型（包括模型试图直接设置 state 字段名）
        val unknown = BehaviorSignalGate.filter(listOf(sig("set_energy", 0.99, mapOf("energy" to 1.0))), t0)
        assertEquals(SignalErrorCodes.UNKNOWN_TYPE, unknown.rejected.single().code)

        // 参数白名单与范围
        val paramOut = BehaviorSignalGate.filter(listOf(sig(SignalTypes.USER_APOLOGY, 0.8, mapOf("sincerity" to 1.2))), t0)
        assertEquals(SignalErrorCodes.PARAM_OUT_OF_RANGE, paramOut.rejected.single().code)
        val paramNan = BehaviorSignalGate.filter(listOf(sig(SignalTypes.USER_APOLOGY, 0.8, mapOf("sincerity" to Double.NaN))), t0)
        assertEquals(SignalErrorCodes.PARAM_NOT_FINITE, paramNan.rejected.single().code)
        val paramUnknown = BehaviorSignalGate.filter(listOf(sig(SignalTypes.USER_APOLOGY, 0.8, mapOf("tension" to 0.1))), t0)
        assertEquals(SignalErrorCodes.UNKNOWN_PARAM, paramUnknown.rejected.single().code)

        // 置信度越界
        assertEquals(SignalErrorCodes.CONFIDENCE_OUT_OF_RANGE, BehaviorSignalGate.filter(listOf(sig(SignalTypes.USER_INSULT, -0.1)), t0).rejected.single().code)
        assertEquals(SignalErrorCodes.CONFIDENCE_OUT_OF_RANGE, BehaviorSignalGate.filter(listOf(sig(SignalTypes.USER_INSULT, 1.01)), t0).rejected.single().code)

        // 最多接受 8 条，超出按确定性排序截断
        val many = (0 until 10).map { sig(SignalTypes.USER_INSULT, 0.6 + it * 0.01) }
        val gated = BehaviorSignalGate.filter(many, t0)
        assertEquals(8, gated.accepted.size)
        assertEquals(2, gated.rejected.count { it.code == SignalErrorCodes.TOO_MANY_SIGNALS })

        // 排序与输入顺序无关
        val a = sig(SignalTypes.USER_INSULT, 0.7)
        val b = sig(SignalTypes.USER_APOLOGY, 0.9)
        assertEquals(
            BehaviorSignalGate.filter(listOf(a, b), t0).accepted,
            BehaviorSignalGate.filter(listOf(b, a), t0).accepted,
        )
    }

    @Test
    fun proposalShapeValidationDistinguishesNoneFromZero() {
        val none = StateProposal(facet = "energy", mode = ProposalModes.NONE, ruleId = "r", phase = DecisionPhase.PRE)
        assertEquals(null, none.shapeError())
        assertTrue(none.isNoOp)
        val absZero = StateProposal(facet = "energy", mode = ProposalModes.ABSOLUTE, absolute = 0.0, ruleId = "r", phase = DecisionPhase.PRE)
        assertEquals(null, absZero.shapeError())
        assertFalse(absZero.isNoOp)
        assertTrue(none != absZero, "未提出变化与设置为 0 必须是不同的值语义")
        assertEquals(ProposalErrorCodes.UNEXPECTED_VALUE, none.copy(delta = 0.0).shapeError())
        assertEquals(ProposalErrorCodes.MISSING_VALUE, absZero.copy(absolute = null).shapeError())
        assertEquals(ProposalErrorCodes.UNEXPECTED_VALUE, absZero.copy(delta = 0.1).shapeError())
    }
}
