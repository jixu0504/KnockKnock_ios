package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateDecay
import com.rhodes.privatechat.shared.domain.persona.state.EmotionEntry
import com.rhodes.privatechat.shared.domain.persona.state.EventKinds
import com.rhodes.privatechat.shared.domain.persona.state.FacetValue
import com.rhodes.privatechat.shared.domain.persona.state.Facets
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** M2-D StateUpdater 测试：校验 / 合并 / 冲突 / 范围与步长 / 情绪 max(old,new) / Global-Session 分离 / dry-run。 */
class StateUpdaterTest {

    private val t0 = 1_765_929_600_000L

    private fun globalBase(
        energy: Double = 0.8,
        social: Double = 0.8,
        emotions: List<Pair<String, Double>> = emptyList(),
    ): Map<String, FacetValue> = linkedMapOf(
        Facets.EMOTION to FacetValue.EmotionList(emotions.map { EmotionEntry(it.first, it.second, t0) }),
        Facets.ENERGY to FacetValue.Num(energy),
        Facets.SOCIAL_BATTERY to FacetValue.Num(social),
    )

    private fun sessionBase(tension: Double = 0.2, temps: List<Pair<String, Double>> = emptyList()): Map<String, FacetValue> = linkedMapOf(
        Facets.TENSION to FacetValue.Num(tension),
        Facets.TEMP_EMOTION to FacetValue.EmotionList(temps.map { EmotionEntry(it.first, it.second, t0) }),
    )

    private fun p(
        facet: String,
        mode: String = ProposalModes.DELTA,
        delta: Double? = null,
        absolute: Double? = null,
        type: String = "",
        phase: String = DecisionPhase.PRE,
        confidence: Double = 0.8,
        ruleId: String = "rule_a",
        priority: Int = 50,
        reason: String = "",
    ) = StateProposal(facet = facet, mode = mode, delta = delta, absolute = absolute, emotionType = type, phase = phase, confidence = confidence, reason = reason, ruleId = ruleId, ruleVersion = 1, priority = priority)

    private fun validate(
        proposals: List<StateProposal>,
        phase: String = DecisionPhase.PRE,
        global: Map<String, FacetValue> = globalBase(),
        session: Map<String, FacetValue>? = sessionBase(),
        sessionAvailable: Boolean = session != null,
    ) = StateUpdater.validate(proposals, phase, global, session, sessionAvailable, t0)

    private fun assertClose(expected: Double, actual: Double, eps: Double = 1e-6, msg: String = "") =
        assertTrue(abs(expected - actual) <= eps, "$msg expected $expected but was $actual")

    @Test
    fun validProposalsAllAppliedAndGroupedIntoRequests() {
        val out = validate(
            listOf(
                p(Facets.ENERGY, delta = 0.1),
                p(Facets.SOCIAL_BATTERY, delta = -0.05),
                p(Facets.EMOTION, delta = 0.1, type = "joy"),
                p(Facets.TENSION, delta = 0.1),
                p(Facets.TEMP_EMOTION, delta = 0.1, type = "awkward"),
            ),
        )
        assertTrue(out.dryRunOk, out.dryRunError)
        assertEquals(UpdaterStatusHint.APPLIED, out.statusHint)
        assertEquals(5, out.accepted.size)
        assertTrue(out.rejected.isEmpty() && out.conflicts.isEmpty() && out.trimmed.isEmpty())
        // global: energy + social 合并成 energy_and_battery_change（同 kind 一条请求）
        assertEquals(2, out.globalRequests.size)
        val kinds = out.globalRequests.map { it.kind }.toSet()
        assertEquals(setOf(EventKinds.ENERGY_AND_BATTERY_CHANGE, EventKinds.EMOTION_CHANGE), kinds)
        val eb = out.globalRequests.first { it.kind == EventKinds.ENERGY_AND_BATTERY_CHANGE }
        assertClose(0.1, eb.energyDelta!!)
        assertClose(-0.05, eb.socialBatteryDelta!!)
        val em = out.globalRequests.first { it.kind == EventKinds.EMOTION_CHANGE }
        assertEquals(listOf("joy"), em.emotionDeltas.map { it.type })
        assertClose(0.1, em.emotionDeltas.single().delta)
        // session: tension + temp_emotion 两条
        assertEquals(setOf(EventKinds.TENSION_CHANGE, EventKinds.TEMP_EMOTION_CHANGE), out.sessionRequests.map { it.kind }.toSet())
        assertClose(0.1, out.sessionRequests.first { it.kind == EventKinds.TENSION_CHANGE }.tensionDelta!!)
        // dry-run 通过
        assertTrue(out.summary().dryRunOk)
        assertEquals(5, out.summary().acceptedCount)
    }

    @Test
    fun partialRejectedKeepsValidPartAndRecordsRejected() {
        val out = validate(
            listOf(
                p(Facets.ENERGY, delta = 0.1),
                p("bogus_facet", delta = 0.1),
                p(Facets.SOCIAL_BATTERY, delta = 0.0),
            ).mapIndexed { i, it -> if (it.ruleId.isBlank()) it.copy(ruleId = "r$i") else it },
        )
        // social delta 0 → 无效变化（no-op）
        assertEquals(UpdaterStatusHint.PARTIALLY_APPLIED, out.statusHint)
        assertEquals(1, out.accepted.size)
        assertEquals(1, out.rejected.size)
        assertEquals(ProposalErrorCodes.UNKNOWN_FACET, out.rejected.single().code)
        assertEquals(1, out.globalRequests.size)
        assertEquals(EventKinds.ENERGY_CHANGE, out.globalRequests.single().kind)
        assertEquals(1, out.overridden.size, "delta 0 的记录为 overridden（未生成请求）")
    }

    @Test
    fun allRejectedYieldsNoRequests() {
        val out = validate(
            listOf(
                p("bogus_facet", delta = 0.1),
                p(Facets.ENERGY, delta = 0.1, phase = DecisionPhase.POST), // phase 不匹配
                p(Facets.ENERGY, absolute = 1.5, mode = ProposalModes.ABSOLUTE), // 越界
            ),
        )
        assertEquals(UpdaterStatusHint.REJECTED, out.statusHint)
        assertTrue(out.accepted.isEmpty())
        assertEquals(3, out.rejected.size)
        assertTrue(out.globalRequests.isEmpty() && out.sessionRequests.isEmpty())
        val codes = out.rejected.map { it.code }.toSet()
        assertEquals(setOf(ProposalErrorCodes.UNKNOWN_FACET, ProposalErrorCodes.PHASE_MISMATCH, ProposalErrorCodes.TARGET_OUT_OF_RANGE), codes)
    }

    @Test
    fun emptyProposalsAndExplicitNoneProduceNoRequestsWithoutError() {
        val empty = validate(emptyList())
        assertEquals(UpdaterStatusHint.NO_OP, empty.statusHint)
        assertTrue(empty.globalRequests.isEmpty() && empty.sessionRequests.isEmpty())
        assertTrue(empty.rejected.isEmpty() && empty.accepted.isEmpty())
        assertEquals(0, empty.effectiveProposalCount)

        val none = validate(listOf(p(Facets.ENERGY, mode = ProposalModes.NONE)))
        assertEquals(UpdaterStatusHint.NO_OP, none.statusHint)
        assertTrue(none.globalRequests.isEmpty())
        assertEquals(0, none.effectiveProposalCount)
        assertTrue(none.rejected.isEmpty(), "NONE 是合法的「未提出变化」，不是错误")

        // NONE 带值 = 非法
        val badNone = validate(listOf(p(Facets.ENERGY, mode = ProposalModes.NONE, delta = 0.0)))
        assertEquals(1, badNone.rejected.size)
        assertEquals(ProposalErrorCodes.UNEXPECTED_VALUE, badNone.rejected.single().code)
    }

    @Test
    fun noneIsDistinctFromSetToZero() {
        // ABSOLUTE 0 是真实变化（把 0.8 降到 0；受步长限制裁剪到 -0.35）
        val zero = validate(listOf(p(Facets.ENERGY, mode = ProposalModes.ABSOLUTE, absolute = 0.0)))
        assertEquals(UpdaterStatusHint.APPLIED, zero.statusHint)
        assertEquals(1, zero.accepted.size)
        val req = zero.globalRequests.first { it.kind == EventKinds.ENERGY_CHANGE }
        assertClose(-0.35, req.energyDelta!!, msg = "absolute 0 从 0.8 出发被步长裁剪")
        assertClose(0.45, zero.accepted.single().to)
        assertEquals(1, zero.trimmed.size)
        assertEquals(ProposalErrorCodes.DELTA_CLAMPED, zero.trimmed.single().code)
    }

    @Test
    fun multipleSameFacetProposalsMergeByPriority() {
        // 同优先级 deltas 相加
        val sum = validate(
            listOf(
                p(Facets.ENERGY, delta = 0.1, ruleId = "a", priority = 10),
                p(Facets.ENERGY, delta = 0.05, ruleId = "b", priority = 10),
            ),
        )
        assertEquals(1, sum.accepted.size)
        assertClose(0.15, sum.globalRequests.first().energyDelta!!)
        assertClose(0.95, sum.accepted.single().to)

        // 高优先级 ABSOLUTE 胜出，低优先级 DELTA 记 overridden
        val scored = validate(
            listOf(
                p(Facets.ENERGY, mode = ProposalModes.ABSOLUTE, absolute = 0.9, ruleId = "high", priority = 80),
                p(Facets.ENERGY, delta = -0.2, ruleId = "low", priority = 20),
            ),
        )
        assertEquals(1, scored.accepted.size)
        assertClose(0.1, scored.globalRequests.first().energyDelta!!, msg = "0.9 - 0.8")
        assertEquals(1, scored.overridden.size)
        assertEquals("low", scored.overridden.single().ruleId)
        assertTrue(scored.rejected.isEmpty() && scored.conflicts.isEmpty())
    }

    @Test
    fun equalPriorityConflictsRejectFacet() {
        // 同优先级不同 ABSOLUTE 目标 → 冲突
        val absConflict = validate(
            listOf(
                p(Facets.ENERGY, mode = ProposalModes.ABSOLUTE, absolute = 0.9, ruleId = "a", priority = 50),
                p(Facets.ENERGY, mode = ProposalModes.ABSOLUTE, absolute = 0.6, ruleId = "b", priority = 50),
            ),
        )
        assertEquals(1, absConflict.conflicts.size)
        assertEquals(ProposalErrorCodes.EQUAL_PRIORITY_TARGET_CONFLICT, absConflict.conflicts.single().code)
        assertEquals(UpdaterStatusHint.REJECTED, absConflict.statusHint)
        assertTrue(absConflict.globalRequests.isEmpty())
        assertEquals(listOf("a", "b"), absConflict.conflicts.single().ruleIds)

        // 同优先级 ABSOLUTE + DELTA → 冲突
        val mixConflict = validate(
            listOf(
                p(Facets.SOCIAL_BATTERY, mode = ProposalModes.ABSOLUTE, absolute = 0.9, ruleId = "a", priority = 50),
                p(Facets.SOCIAL_BATTERY, delta = 0.1, ruleId = "b", priority = 50),
            ),
        )
        assertEquals(1, mixConflict.conflicts.size)
        assertEquals(ProposalErrorCodes.SAME_TIER_ABS_DELTA_CONFLICT, mixConflict.conflicts.single().code)
        assertTrue(mixConflict.globalRequests.isEmpty())
    }

    @Test
    fun globalAndSessionProposalsStrictlySeparated() {
        // 无 session 上下文 → session 提案被拒绝（不静默写入 global）
        val noSession = validate(
            listOf(p(Facets.TENSION, delta = 0.1), p(Facets.TEMP_EMOTION, delta = 0.1, type = "awkward")),
            session = null, sessionAvailable = false,
        )
        assertEquals(2, noSession.rejected.size)
        assertTrue(noSession.rejected.all { it.code == ProposalErrorCodes.SESSION_SCOPE_UNAVAILABLE })
        assertTrue(noSession.globalRequests.isEmpty() && noSession.sessionRequests.isEmpty())
        assertEquals(UpdaterStatusHint.REJECTED, noSession.statusHint)

        // 有 session：session 提案只进 sessionRequests；global 提案只进 globalRequests
        val both = validate(
            listOf(p(Facets.ENERGY, delta = 0.1), p(Facets.TENSION, delta = 0.1), p(Facets.TEMP_EMOTION, delta = 0.05, type = "awkward")),
        )
        assertEquals(setOf(EventKinds.ENERGY_CHANGE), both.globalRequests.map { it.kind }.toSet())
        assertEquals(setOf(EventKinds.TENSION_CHANGE, EventKinds.TEMP_EMOTION_CHANGE), both.sessionRequests.map { it.kind }.toSet())
        assertTrue(both.globalRequests.none { it.tensionDelta != null || it.tempEmotionDeltas.isNotEmpty() })
        assertTrue(both.sessionRequests.none { it.energyDelta != null || it.emotionDeltas.isNotEmpty() })
    }

    @Test
    fun oversizedDeltaAndTargetOutOfRange() {
        // delta 超步长 → 裁剪并记录 trimmed
        val over = validate(listOf(p(Facets.ENERGY, delta = 0.9)))
        assertEquals(1, over.trimmed.size)
        assertEquals(ProposalErrorCodes.DELTA_CLAMPED, over.trimmed.single().code)
        assertClose(0.2, over.globalRequests.first().energyDelta!!, msg = "0.8 + 0.35 → clamp01 = 1.0，实际 delta=0.2")
        assertClose(1.0, over.accepted.single().to)
        assertEquals(UpdaterStatusHint.APPLIED, over.statusHint)

        // 负向 delta 超步长 → 裁剪到 -0.35（0.8→0.45）
        val under = validate(listOf(p(Facets.ENERGY, delta = -0.9)))
        assertClose(-0.35, under.globalRequests.first().energyDelta!!)
        assertClose(0.45, under.accepted.single().to)

        // 目标越界 → 拒绝
        val badTarget = validate(listOf(p(Facets.SOCIAL_BATTERY, mode = ProposalModes.ABSOLUTE, absolute = -0.1)))
        assertEquals(1, badTarget.rejected.size)
        assertEquals(ProposalErrorCodes.TARGET_OUT_OF_RANGE, badTarget.rejected.single().code)
        assertTrue(badTarget.globalRequests.isEmpty())

        // NaN → 拒绝
        val nan = validate(listOf(p(Facets.ENERGY, delta = Double.NaN)))
        assertEquals(ProposalErrorCodes.VALUE_NOT_FINITE, nan.rejected.single().code)
        assertTrue(nan.globalRequests.isEmpty())
    }

    @Test
    fun emotionMergeUsesMaxOldNewSemantics() {
        // 旧值 0.5 高于绝对提案 0.3 → max(old, new) 保留 0.5 → 无变化 → 无请求
        val keepOld = validate(
            listOf(p(Facets.EMOTION, mode = ProposalModes.ABSOLUTE, absolute = 0.3, type = "joy")),
            global = globalBase(emotions = listOf("joy" to 0.5)),
        )
        assertTrue(keepOld.globalRequests.isEmpty(), "旧值更高时 ABSOLUTE 不降低强度")
        assertTrue(keepOld.rejected.isEmpty())
        assertEquals(1, keepOld.overridden.size)

        // 旧值 0.1 低于提案 0.4 → 提高到 0.4（delta 0.3）
        val raise = validate(
            listOf(p(Facets.EMOTION, mode = ProposalModes.ABSOLUTE, absolute = 0.4, type = "joy")),
            global = globalBase(emotions = listOf("joy" to 0.1)),
        )
        val em = raise.globalRequests.first { it.kind == EventKinds.EMOTION_CHANGE }
        assertClose(0.3, em.emotionDeltas.single().delta)
        assertClose(0.4, raise.accepted.single().to)

        // 同一 type 多个等优先级 ABSOLUTE → 取最大目标（确定性，不冲突）
        val maxTargets = validate(
            listOf(
                p(Facets.EMOTION, mode = ProposalModes.ABSOLUTE, absolute = 0.3, type = "joy", ruleId = "a", priority = 50),
                p(Facets.EMOTION, mode = ProposalModes.ABSOLUTE, absolute = 0.4, type = "joy", ruleId = "b", priority = 50),
            ),
            global = globalBase(emotions = listOf("joy" to 0.1)),
        )
        assertClose(0.4, maxTargets.accepted.single().to)
        assertTrue(maxTargets.conflicts.isEmpty())

        // 同 type 同优先级 ABSOLUTE + DELTA → 冲突，拒绝该 type
        val conflict = validate(
            listOf(
                p(Facets.EMOTION, mode = ProposalModes.ABSOLUTE, absolute = 0.4, type = "joy", ruleId = "a", priority = 50),
                p(Facets.EMOTION, delta = 0.1, type = "joy", ruleId = "b", priority = 50),
            ),
            global = globalBase(),
        )
        assertEquals(ProposalErrorCodes.SAME_TIER_ABS_DELTA_CONFLICT, conflict.conflicts.single().code)
        assertTrue(conflict.globalRequests.isEmpty())

        // 不同优先级 ABSOLUTE(80) vs DELTA(60) → 不同层，低层 overridden
        val tiered = validate(
            listOf(
                p(Facets.EMOTION, mode = ProposalModes.ABSOLUTE, absolute = 0.4, type = "joy", ruleId = "aff", priority = 80),
                p(Facets.EMOTION, delta = 0.1, type = "joy", ruleId = "play", priority = 60),
            ),
            global = globalBase(emotions = listOf("joy" to 0.1)),
        )
        assertClose(0.4, tiered.accepted.single().to)
        assertEquals(1, tiered.overridden.size)
        assertEquals("play", tiered.overridden.single().ruleId)
    }

    @Test
    fun emotionDecreasePruneAndStepClamp() {
        // 下降：anger 0.5 + delta -0.15 → 0.35
        val down = validate(
            listOf(p(Facets.EMOTION, delta = -0.15, type = "anger")),
            global = globalBase(emotions = listOf("anger" to 0.5)),
        )
        assertClose(-0.15, down.globalRequests.first { it.kind == EventKinds.EMOTION_CHANGE }.emotionDeltas.single().delta)
        assertClose(0.35, down.accepted.single().to)

        // 剪除：anger 0.1 + delta -0.15 → 0 → 剪除（delta = -0.1）
        val prune = validate(
            listOf(p(Facets.EMOTION, delta = -0.15, type = "anger")),
            global = globalBase(emotions = listOf("anger" to 0.1)),
        )
        assertClose(-0.1, prune.globalRequests.first { it.kind == EventKinds.EMOTION_CHANGE }.emotionDeltas.single().delta)

        // 超步长：joy 0.1 → ABSOLUTE 0.9（请求 +0.8）→ 裁剪 +0.35 → 0.45
        val clamp = validate(
            listOf(p(Facets.EMOTION, mode = ProposalModes.ABSOLUTE, absolute = 0.9, type = "joy")),
            global = globalBase(emotions = listOf("joy" to 0.1)),
        )
        assertEquals(1, clamp.trimmed.size)
        assertEquals(ProposalErrorCodes.EMOTION_STEP_CLAMPED, clamp.trimmed.single().code)
        assertClose(0.35, clamp.globalRequests.first { it.kind == EventKinds.EMOTION_CHANGE }.emotionDeltas.single().delta)
        assertClose(0.45, clamp.accepted.single().to)
        assertTrue(abs(clamp.accepted.single().appliedDelta) <= CharacterStateDecay.MAX_STEP_DELTA + 1e-9)
    }

    @Test
    fun shapeErrorsRejected() {
        val out = validate(
            listOf(
                p(Facets.ENERGY, mode = "weird", delta = 0.1),
                p(Facets.ENERGY, delta = null), // MISSING_VALUE
                p(Facets.ENERGY, delta = 0.1, confidence = 1.5, ruleId = "c1"),
                p(Facets.ENERGY, delta = 0.1, ruleId = ""),
                p(Facets.EMOTION, delta = 0.1), // 缺 emotionType
                p(Facets.ENERGY, delta = 0.1, type = "joy"), // 数值 facet 不该有 emotionType
            ),
        )
        val codes = out.rejected.map { it.code }.toSet()
        assertTrue(ProposalErrorCodes.INVALID_MODE in codes)
        assertTrue(ProposalErrorCodes.MISSING_VALUE in codes)
        assertTrue(ProposalErrorCodes.CONFIDENCE_OUT_OF_RANGE in codes)
        assertTrue(ProposalErrorCodes.BLANK_RULE_ID in codes)
        assertTrue(ProposalErrorCodes.FACET_TYPE_MISMATCH in codes)
        assertTrue(out.globalRequests.isEmpty() && out.sessionRequests.isEmpty())
        assertEquals(UpdaterStatusHint.REJECTED, out.statusHint)
    }

    @Test
    fun changedBaseAfterRevisionRecomputeProducesDifferentDelta() {
        // Updater 无状态：旧 revision 与新 revision 用同一 ABSOLUTE 提案，delta 按各自最新 base 计算
        val proposal = listOf(p(Facets.ENERGY, mode = ProposalModes.ABSOLUTE, absolute = 0.9))
        val oldBase = validate(proposal, global = globalBase(energy = 0.8))
        val newBase = validate(proposal, global = globalBase(energy = 0.5))
        assertClose(0.1, oldBase.globalRequests.first().energyDelta!!)
        assertClose(0.35, newBase.globalRequests.first().energyDelta!!, msg = "0.5 → 0.9 请求 0.4，被步长裁剪到 0.35")
        assertEquals(1, newBase.trimmed.size)
        assertEquals(UpdaterStatusHint.APPLIED, oldBase.statusHint)
        assertTrue(oldBase.dryRunOk && newBase.dryRunOk)
    }
}
