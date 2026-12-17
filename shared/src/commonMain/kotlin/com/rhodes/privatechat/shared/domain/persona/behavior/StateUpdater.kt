package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateDecay
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRules
import com.rhodes.privatechat.shared.domain.persona.state.EmotionDelta
import com.rhodes.privatechat.shared.domain.persona.state.EventKinds
import com.rhodes.privatechat.shared.domain.persona.state.EventSource
import com.rhodes.privatechat.shared.domain.persona.state.FacetValue
import com.rhodes.privatechat.shared.domain.persona.state.Facets
import com.rhodes.privatechat.shared.domain.persona.state.StateChangeRequest

/**
 * M2-D · StateUpdater：Behavior Engine 的 StateProposal 进入 State Repository 之前的确定性边界。
 *
 * 职责（设计 §7.4 / M2-D 设计 §5）：
 * 1. 结构校验（facet/phase/mode/ruleId/confidence/shape）。
 * 2. 数值范围与步长校验：范围 [0,1] 与 ±MAX_STEP_DELTA 全部复用 M2-B 常量（[CharacterStateDecay]），
 *    不维护第二套取值范围；超出步长按方向裁剪并记录 [TrimmedProposal]，越界/非法值拒绝并记录 [RejectedProposal]。
 * 3. 多条规则合并（按 priority 降序、ruleId 升序）：
 *    - 最高优先级层决定该 facet（或情绪 type）的结果；
 *    - 低优先级提案记录为 overridden（不应用）；
 *    - 同层 absolute 与 delta 冲突 / 同层不同 absolute 目标冲突 → 该 facet 整体拒绝并记录 [ProposalConflict]；
 *    - 情绪 ABSOLUTE 使用 max(old, target) 语义（设计 §19.2 行为层合并），DELTA 允许下降；
 *      同情绪 type 多个 ABSOLUTE 取最大目标（确定性），DELTA 求和后在 max 结果上叠加。
 * 4. Global / Session 分离：按 facet 归入 global（emotion/energy/social_battery）或 session（tension/temp_emotion）；
 *    无 sessionId 时 session 提案被拒绝（SESSION_SCOPE_UNAVAILABLE），不静默改写到 global。
 * 5. 生成 [StateChangeRequest]：同 kind 的改动合并成一条请求（emotion_change / energy_change /
 *    social_battery_change / energy_and_battery_change / tension_change / temp_emotion_change）。
 * 6. 用 M2-B [CharacterStateRules.planGlobal] / [CharacterStateRules.planSession] 做 dry-run 复核；
 *    dry-run 不合法 → 不输出任何请求（全部记 rejected），保证非法请求不会进入 Repository。
 * 7. 没有任何有效变化（全 no-op / 空提案 / 变化为 0）→ 不产生请求（避免无意义状态事件）。
 *
 * 纯函数、无副作用、无数据库/时间依赖（nowMs 仅用于 dry-run 的情绪 startedAt 计算）。
 */
object StateUpdater {

    private const val EPS = 1e-9
    private const val ZERO_EPS = 1e-12

    fun validate(
        proposals: List<StateProposal>,
        phase: String,
        globalBase: Map<String, FacetValue>,
        sessionBase: Map<String, FacetValue>?,
        sessionAvailable: Boolean,
        nowMs: Long,
    ): UpdaterOutcome {
        val trimmed = ArrayList<TrimmedProposal>()
        val rejected = ArrayList<RejectedProposal>()
        val conflicts = ArrayList<ProposalConflict>()
        val overridden = ArrayList<StateProposal>()
        val accepted = ArrayList<AcceptedProposal>()

        // ---- 1) 结构 / 适用范围校验 ----
        val valid = ArrayList<StateProposal>()
        for (p in proposals) {
            val shape = p.shapeError()
            if (shape != null) {
                rejected.add(RejectedProposal(p, shape, "proposal shape invalid"))
                continue
            }
            if (p.isNoOp) {
                // 明确「未提出变化」：不产生请求，不算错误（shape 已校验：NONE 不得携带 delta/absolute）
                overridden.add(p)
                continue
            }
            if (p.phase != phase) {
                rejected.add(RejectedProposal(p, ProposalErrorCodes.PHASE_MISMATCH, "proposal.phase=${p.phase} != decision.phase=$phase"))
                continue
            }
            val scope = ProposalFacets.scopeOf(p.facet)
                ?: run {
                    rejected.add(RejectedProposal(p, ProposalErrorCodes.UNKNOWN_FACET, "unknown facet ${p.facet}"))
                    continue
                }
            if (scope == com.rhodes.privatechat.shared.domain.persona.state.StateScope.SESSION && (!sessionAvailable || sessionBase == null)) {
                rejected.add(RejectedProposal(p, ProposalErrorCodes.SESSION_SCOPE_UNAVAILABLE, "session facet ${p.facet} without session context"))
                continue
            }
            valid.add(p)
        }

        // ---- 2) 数值 facet 合并 ----
        val numericDeltas = LinkedHashMap<String, Double>() // facet -> effective delta
        for (facet in listOf(Facets.ENERGY, Facets.SOCIAL_BATTERY, Facets.TENSION)) {
            val group = valid.filter { it.facet == facet && it.mode != ProposalModes.NONE }
            if (group.isEmpty()) continue
            val baseFacets = if (ProposalFacets.scopeOf(facet) == com.rhodes.privatechat.shared.domain.persona.state.StateScope.GLOBAL) globalBase else sessionBase!!
            val base = (baseFacets[facet] as? FacetValue.Num)?.value
            if (base == null) {
                group.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.FACET_TYPE_MISMATCH, "base facet $facet missing/not numeric")) }
                continue
            }
            val sorted = group.sortedWith(compareByDescending<StateProposal> { it.priority }.thenBy { it.ruleId })
            val topPriority = sorted.first().priority
            val top = sorted.filter { it.priority == topPriority }
            overridden.addAll(sorted.filter { it.priority < topPriority })
            val absList = top.filter { it.mode == ProposalModes.ABSOLUTE }
            val deltaList = top.filter { it.mode == ProposalModes.DELTA }
            val badFinite = top.filter { (it.absolute ?: it.delta ?: 0.0).let { v -> v.isNaN() || v.isInfinite() } }
            if (badFinite.isNotEmpty()) {
                top.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.VALUE_NOT_FINITE, "non-finite value for $facet")) }
                continue
            }
            if (absList.isNotEmpty() && deltaList.isNotEmpty()) {
                conflicts.add(
                    ProposalConflict(
                        facet = facet, emotionType = "", code = ProposalErrorCodes.SAME_TIER_ABS_DELTA_CONFLICT,
                        detail = "equal-priority absolute and delta proposals for $facet",
                        ruleIds = top.map { it.ruleId }.distinct().sorted(),
                    ),
                )
                top.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.SAME_TIER_ABS_DELTA_CONFLICT, "conflict on $facet")) }
                continue
            }
            var requestedDelta: Double
            var effectiveDelta: Double
            if (absList.isNotEmpty()) {
                val targets = absList.map { it.absolute!! }
                if (targets.any { it < 0.0 || it > 1.0 }) {
                    top.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.TARGET_OUT_OF_RANGE, "target out of [0,1] for $facet")) }
                    continue
                }
                val distinct = targets.fold(mutableListOf<Double>()) { acc, v -> if (acc.none { kotlin.math.abs(it - v) <= EPS }) acc.add(v); acc }
                if (distinct.size > 1) {
                    conflicts.add(
                        ProposalConflict(
                            facet = facet, emotionType = "", code = ProposalErrorCodes.EQUAL_PRIORITY_TARGET_CONFLICT,
                            detail = "equal-priority different absolute targets $distinct for $facet",
                            ruleIds = top.map { it.ruleId }.distinct().sorted(),
                        ),
                    )
                    top.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.EQUAL_PRIORITY_TARGET_CONFLICT, "conflict on $facet")) }
                    continue
                }
                val target = CharacterStateDecay.clamp01(distinct.single())
                requestedDelta = target - base
                effectiveDelta = requestedDelta
            } else {
                requestedDelta = deltaList.sumOf { it.delta!! }
                effectiveDelta = requestedDelta
            }
            if (kotlin.math.abs(effectiveDelta) > CharacterStateDecay.MAX_STEP_DELTA + EPS) {
                val clamped = (if (effectiveDelta > 0) 1.0 else -1.0) * CharacterStateDecay.MAX_STEP_DELTA
                top.forEach {
                    trimmed.add(
                        TrimmedProposal(
                            proposal = it, code = ProposalErrorCodes.DELTA_CLAMPED,
                            detail = "$facet delta clamped to ±${CharacterStateDecay.MAX_STEP_DELTA}",
                            requestedDelta = requestedDelta, appliedDelta = clamped,
                        ),
                    )
                }
                effectiveDelta = clamped
            }
            val to = CharacterStateDecay.clamp01(base + effectiveDelta)
            val actual = to - base
            if (kotlin.math.abs(actual) <= ZERO_EPS) {
                // 有效变化为 0（例如目标值等于当前值）：不生成请求，不算失败
                top.forEach { overridden.add(it) }
                continue
            }
            numericDeltas[facet] = actual
            val primary = top.first()
            accepted.add(AcceptedProposal(facet, "", base, to, actual, primary.ruleId, primary.mode))
        }

        // ---- 3) 情绪 facet 合并（按 type；ABSOLUTE=max(old,target)，DELTA 叠加） ----
        val emotionDeltas = LinkedHashMap<String, MutableList<EmotionDelta>>() // facet -> deltas
        for (facet in listOf(Facets.EMOTION, Facets.TEMP_EMOTION)) {
            val group = valid.filter { it.facet == facet && it.mode != ProposalModes.NONE }
            if (group.isEmpty()) continue
            val baseFacets = if (facet == Facets.EMOTION) globalBase else sessionBase!!
            val entries = (baseFacets[facet] as? FacetValue.EmotionList)?.entries
            if (entries == null) {
                group.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.FACET_TYPE_MISMATCH, "base facet $facet missing/not emotion list")) }
                continue
            }
            val oldByType = entries.associate { it.type to it.intensity }
            val types = group.map { it.emotionType }.distinct().sorted()
            for (type in types) {
                val typeGroup = group.filter { it.emotionType == type }
                val old = oldByType[type] ?: 0.0
                val sorted = typeGroup.sortedWith(compareByDescending<StateProposal> { it.priority }.thenBy { it.ruleId })
                val topPriority = sorted.first().priority
                val top = sorted.filter { it.priority == topPriority }
                overridden.addAll(sorted.filter { it.priority < topPriority })
                val absList = top.filter { it.mode == ProposalModes.ABSOLUTE }
                val deltaList = top.filter { it.mode == ProposalModes.DELTA }
                val badFinite = top.filter { (it.absolute ?: it.delta ?: 0.0).let { v -> v.isNaN() || v.isInfinite() } }
                if (badFinite.isNotEmpty()) {
                    top.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.VALUE_NOT_FINITE, "non-finite value for $facet/$type")) }
                    continue
                }
                if (absList.isNotEmpty() && deltaList.isNotEmpty()) {
                    conflicts.add(
                        ProposalConflict(
                            facet = facet, emotionType = type, code = ProposalErrorCodes.SAME_TIER_ABS_DELTA_CONFLICT,
                            detail = "equal-priority absolute and delta proposals for $facet/$type",
                            ruleIds = top.map { it.ruleId }.distinct().sorted(),
                        ),
                    )
                    top.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.SAME_TIER_ABS_DELTA_CONFLICT, "conflict on $facet/$type")) }
                    continue
                }
                var requestedDelta: Double
                var rawNew: Double
                if (absList.isNotEmpty()) {
                    val targets = absList.map { it.absolute!! }
                    if (targets.any { it < 0.0 || it > 1.0 }) {
                        top.forEach { rejected.add(RejectedProposal(it, ProposalErrorCodes.TARGET_OUT_OF_RANGE, "target out of [0,1] for $facet/$type")) }
                        continue
                    }
                    val maxTarget = targets.max()
                    // §19.2：Behavior Engine 层 ABSOLUTE 情绪提案按 max(old, new) 合并（旧值更高时保留旧值）
                    rawNew = CharacterStateDecay.clamp01(maxOf(old, maxTarget))
                    requestedDelta = rawNew - old
                } else {
                    requestedDelta = deltaList.sumOf { it.delta!! }
                    rawNew = CharacterStateDecay.clamp01(old + requestedDelta)
                }
                var newIntensity = rawNew
                var diff = newIntensity - old
                if (kotlin.math.abs(diff) > CharacterStateDecay.MAX_STEP_DELTA + EPS) {
                    val clamped = (if (diff > 0) 1.0 else -1.0) * CharacterStateDecay.MAX_STEP_DELTA
                    top.forEach {
                        trimmed.add(
                            TrimmedProposal(
                                proposal = it, code = ProposalErrorCodes.EMOTION_STEP_CLAMPED,
                                detail = "$facet/$type step clamped to ±${CharacterStateDecay.MAX_STEP_DELTA}",
                                requestedDelta = requestedDelta, appliedDelta = clamped,
                            ),
                        )
                    }
                    newIntensity = CharacterStateDecay.clamp01(old + clamped)
                    diff = newIntensity - old
                }
                // 低于剪除阈值：Repository 会剪除；这里换算为把强度降到 0 的 delta
                var finalDelta = if (newIntensity < CharacterStateDecay.EMOTION_PRUNE_THRESHOLD) -old else diff
                if (kotlin.math.abs(finalDelta) > CharacterStateDecay.MAX_STEP_DELTA + EPS) {
                    finalDelta = (if (finalDelta > 0) 1.0 else -1.0) * CharacterStateDecay.MAX_STEP_DELTA
                }
                val finalIntensity = if (newIntensity < CharacterStateDecay.EMOTION_PRUNE_THRESHOLD) {
                    0.0
                } else {
                    CharacterStateDecay.clamp01(old + finalDelta)
                }
                val actualDelta = if (newIntensity < CharacterStateDecay.EMOTION_PRUNE_THRESHOLD) -old else finalIntensity - old
                if (kotlin.math.abs(actualDelta) <= ZERO_EPS) {
                    top.forEach { overridden.add(it) }
                    continue
                }
                val primary = top.first()
                emotionDeltas.getOrPut(facet) { ArrayList() }.add(
                    EmotionDelta(
                        type = type,
                        delta = actualDelta,
                        cause = primary.reason.ifBlank { primary.ruleId }.take(80),
                        source = EventSource.RULE,
                        confidence = primary.confidence,
                    ),
                )
                accepted.add(AcceptedProposal(facet, type, old, finalIntensity, actualDelta, primary.ruleId, primary.mode))
            }
        }

        // ---- 4) 构建 StateChangeRequest（Global / Session 分离） ----
        val globalRequests = ArrayList<StateChangeRequest>()
        val emotionList = emotionDeltas[Facets.EMOTION]
        if (!emotionList.isNullOrEmpty()) {
            globalRequests.add(
                StateChangeRequest(
                    kind = EventKinds.EMOTION_CHANGE,
                    emotionDeltas = emotionList,
                    confidence = emotionList.mapNotNull { it.confidence }.minOrNull(),
                    cause = emotionList.first().cause.take(80),
                ),
            )
        }
        val energyDelta = numericDeltas[Facets.ENERGY]
        val socialDelta = numericDeltas[Facets.SOCIAL_BATTERY]
        if (energyDelta != null && socialDelta != null) {
            globalRequests.add(
                StateChangeRequest(
                    kind = EventKinds.ENERGY_AND_BATTERY_CHANGE,
                    energyDelta = energyDelta,
                    socialBatteryDelta = socialDelta,
                    cause = accepted.firstOrNull { it.facet == Facets.ENERGY || it.facet == Facets.SOCIAL_BATTERY }?.ruleId?.let { "behavior:$it" } ?: "",
                ),
            )
        } else if (energyDelta != null) {
            globalRequests.add(
                StateChangeRequest(
                    kind = EventKinds.ENERGY_CHANGE,
                    energyDelta = energyDelta,
                    cause = accepted.firstOrNull { it.facet == Facets.ENERGY }?.ruleId?.let { "behavior:$it" } ?: "",
                ),
            )
        } else if (socialDelta != null) {
            globalRequests.add(
                StateChangeRequest(
                    kind = EventKinds.SOCIAL_BATTERY_CHANGE,
                    socialBatteryDelta = socialDelta,
                    cause = accepted.firstOrNull { it.facet == Facets.SOCIAL_BATTERY }?.ruleId?.let { "behavior:$it" } ?: "",
                ),
            )
        }
        val sessionRequests = ArrayList<StateChangeRequest>()
        val tensionDelta = numericDeltas[Facets.TENSION]
        if (tensionDelta != null) {
            sessionRequests.add(
                StateChangeRequest(
                    kind = EventKinds.TENSION_CHANGE,
                    tensionDelta = tensionDelta,
                    cause = accepted.firstOrNull { it.facet == Facets.TENSION }?.ruleId?.let { "behavior:$it" } ?: "",
                ),
            )
        }
        val tempList = emotionDeltas[Facets.TEMP_EMOTION]
        if (!tempList.isNullOrEmpty()) {
            sessionRequests.add(
                StateChangeRequest(
                    kind = EventKinds.TEMP_EMOTION_CHANGE,
                    tempEmotionDeltas = tempList,
                    confidence = tempList.mapNotNull { it.confidence }.minOrNull(),
                    cause = tempList.first().cause.take(80),
                ),
            )
        }

        // ---- 5) 用 M2-B 规则做 dry-run ----
        var dryRunOk = true
        var dryRunError = ""
        if (globalRequests.isNotEmpty()) {
            when (val r = CharacterStateRules.planGlobal(globalBase, globalRequests, nowMs)) {
                is CharacterStateRules.PlanResult.Ok -> Unit
                is CharacterStateRules.PlanResult.Invalid -> {
                    dryRunOk = false
                    dryRunError = "global:${r.code}:${r.detail}"
                }
            }
        }
        if (dryRunOk && sessionRequests.isNotEmpty() && sessionBase != null) {
            when (val r = CharacterStateRules.planSession(sessionBase, sessionRequests, nowMs)) {
                is CharacterStateRules.PlanResult.Ok -> Unit
                is CharacterStateRules.PlanResult.Invalid -> {
                    dryRunOk = false
                    dryRunError = "session:${r.code}:${r.detail}"
                }
            }
        }
        if (!dryRunOk) {
            // 不输出任何请求（非法请求不得进入 Repository）
            for (a in accepted) {
                rejected.add(
                    RejectedProposal(
                        StateProposal(facet = a.facet, mode = a.mode, emotionType = a.emotionType, ruleId = a.ruleId),
                        ProposalErrorCodes.DRY_RUN_INVALID, dryRunError,
                    ),
                )
            }
            accepted.clear()
            return UpdaterOutcome(
                globalRequests = emptyList(), sessionRequests = emptyList(),
                accepted = emptyList(), trimmed = trimmed, rejected = rejected, conflicts = conflicts,
                overridden = overridden, dryRunOk = false, dryRunError = dryRunError,
                effectiveProposalCount = valid.size,
                statusHint = UpdaterStatusHint.REJECTED,
            )
        }

        val failedCount = rejected.size + conflicts.size
        val effective = valid.size
        val statusHint = when {
            failedCount == 0 && accepted.isEmpty() -> UpdaterStatusHint.NO_OP
            accepted.isEmpty() && failedCount > 0 -> UpdaterStatusHint.REJECTED
            failedCount > 0 -> UpdaterStatusHint.PARTIALLY_APPLIED
            else -> UpdaterStatusHint.APPLIED
        }
        return UpdaterOutcome(
            globalRequests = globalRequests,
            sessionRequests = sessionRequests,
            accepted = accepted,
            trimmed = trimmed,
            rejected = rejected,
            conflicts = conflicts,
            overridden = overridden,
            dryRunOk = true,
            dryRunError = "",
            effectiveProposalCount = effective,
            statusHint = statusHint,
        )
    }
}
