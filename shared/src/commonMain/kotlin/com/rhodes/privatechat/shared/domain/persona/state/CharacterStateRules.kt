package com.rhodes.privatechat.shared.domain.persona.state

import kotlin.math.abs

/**
 * M2-B-01 · 状态变更请求的校验/合并/应用规则（纯函数，无副作用，无数据库、无 LLM）。
 *
 * 规则（依据设计 §5.1 / §6.4）：
 * - kind 必须属于白名单 [EventKinds.ALL]（init 不能经 apply 写入；init 只由 initialize() 原子写入）。
 * - 同一 turn/phase 内「同 kind」合并为一个事件；同一 revision 内同一 facet 只允许被一个事件修改。
 * - 单事件单 facet 步长上限 ±0.35；结果 clamp 到 [0,1]；情绪 <0.05 剪除，最多 4 条。
 * - reset：facet 回到默认值（全局 emotion=[]/energy=0.8/social_battery=0.8；会话 tension=0/temp_emotion=[]）。
 * - before/after 为 facet 局部值对象（非完整快照）。
 */
object CharacterStateRules {

    sealed interface PlanResult {
        data class Ok(
            val facetsAfter: Map<String, FacetValue>,
            val events: List<PlannedEvent>,
        ) : PlanResult

        data class Invalid(val code: String, val detail: String) : PlanResult
    }

    data class PlannedEvent(
        val kind: String,
        val before: Map<String, FacetValue>,
        val after: Map<String, FacetValue>,
        val confidence: Double?,
        val cause: String,
    )

    // ---- Fix-04：reset 事件元数据归一化规则（规则层定义，Repository 层调用；不依赖调用方传参）----

    /** reset 的 phase 固定 system；其它 kind 用调用方传入值。 */
    fun effectivePhase(kind: String, requestedPhase: String): String =
        if (kind == EventKinds.RESET) EventPhase.SYSTEM else requestedPhase

    /** reset 的 source 固定 manual；其它 kind 用调用方传入值。 */
    fun effectiveSource(kind: String, requestedSource: String): String =
        if (kind == EventKinds.RESET) EventSource.MANUAL else requestedSource

    /** reset 的 dedupe_key 恒为 NULL（不参与 turn 去重）；其它 kind 走 [dedupeKey]。 */
    fun effectiveDedupeKey(scope: String, characterId: String, sessionId: String, turnId: String, phase: String, kind: String): String? =
        if (kind == EventKinds.RESET) null else dedupeKey(scope, characterId, sessionId, turnId, effectivePhase(kind, phase), kind)

    /** reset 事件不关联 turn（turnId 写空串）；其它 kind 用调用方传入值。 */
    fun effectiveTurnId(kind: String, turnId: String): String =
        if (kind == EventKinds.RESET) "" else turnId

    /** reset 事件不关联 behavior decision（decisionId 写空串）；其它 kind 用调用方传入值。 */
    fun effectiveDecisionId(kind: String, decisionId: String): String =
        if (kind == EventKinds.RESET) "" else decisionId

    fun dedupeKey(scope: String, characterId: String, sessionId: String, turnId: String, phase: String, kind: String): String? {
        if (turnId.isBlank()) return null
        return "$scope|$characterId|$sessionId|$turnId|$phase|$kind"
    }

    /** 单请求使用到的 facet 集合（校验用；不合法返回 null）。 */
    fun facetKeysOf(req: StateChangeRequest, scope: String): Set<String>? {
        val allowed = EventKinds.facetsOf(req.kind, scope) ?: return null
        if (req.kind == EventKinds.INIT) return null
        if (req.kind == EventKinds.RESET) {
            if (!req.resetToDefaults) return null
            if (req.emotionDeltas.isNotEmpty() || req.energyDelta != null || req.socialBatteryDelta != null ||
                req.tensionDelta != null || req.tempEmotionDeltas.isNotEmpty()
            ) return null
            return allowed
        }
        if (req.resetToDefaults) return null
        val keys = LinkedHashSet<String>()
        if (req.emotionDeltas.isNotEmpty()) keys.add(Facets.EMOTION)
        if (req.energyDelta != null) keys.add(Facets.ENERGY)
        if (req.socialBatteryDelta != null) keys.add(Facets.SOCIAL_BATTERY)
        if (req.tensionDelta != null) keys.add(Facets.TENSION)
        if (req.tempEmotionDeltas.isNotEmpty()) keys.add(Facets.TEMP_EMOTION)
        if (keys.isEmpty()) return null
        if (!allowed.containsAll(keys)) return null
        // 对多 facet kind 要求字段完整（如 energy_and_battery_change 必须同时给 energy 与 social_battery）
        return if (keys == allowed) keys else null
    }

    /** 合并同 kind 请求（保持首次出现顺序）。 */
    fun mergeRequests(requests: List<StateChangeRequest>): List<StateChangeRequest> {
        val order = ArrayList<String>()
        val merged = LinkedHashMap<String, StateChangeRequest>()
        for (r in requests) {
            val prev = merged[r.kind]
            if (prev == null) {
                order.add(r.kind)
                merged[r.kind] = r
            } else {
                merged[r.kind] = prev.copy(
                    emotionDeltas = prev.emotionDeltas + r.emotionDeltas,
                    energyDelta = sumNullable(prev.energyDelta, r.energyDelta),
                    socialBatteryDelta = sumNullable(prev.socialBatteryDelta, r.socialBatteryDelta),
                    tensionDelta = sumNullable(prev.tensionDelta, r.tensionDelta),
                    tempEmotionDeltas = prev.tempEmotionDeltas + r.tempEmotionDeltas,
                    resetToDefaults = prev.resetToDefaults || r.resetToDefaults,
                    confidence = prev.confidence ?: r.confidence,
                    cause = prev.cause.ifBlank { r.cause },
                )
            }
        }
        return order.map { merged.getValue(it) }
    }

    private fun sumNullable(a: Double?, b: Double?): Double? = when {
        a == null -> b
        b == null -> a
        else -> a + b
    }

    /** 从当前 facet map 规划一组变更（全局）。返回 facetsAfter + 逐事件 before/after。 */
    fun planGlobal(current: Map<String, FacetValue>, requests: List<StateChangeRequest>, nowMs: Long): PlanResult =
        plan(current, requests, StateScope.GLOBAL, nowMs)

    fun planSession(current: Map<String, FacetValue>, requests: List<StateChangeRequest>, nowMs: Long): PlanResult =
        plan(current, requests, StateScope.SESSION, nowMs)

    private fun plan(
        current: Map<String, FacetValue>,
        requests: List<StateChangeRequest>,
        scope: String,
        nowMs: Long,
    ): PlanResult {
        if (requests.isEmpty()) return PlanResult.Invalid("EMPTY_REQUEST", "no change requests")
        val merged = mergeRequests(requests)
        // 校验每个请求 + 同 revision 内 facet 唯一
        val keysPerReq = ArrayList<Set<String>>(merged.size)
        val usedFacets = HashSet<String>()
        for (r in merged) {
            val keys = facetKeysOf(r, scope)
                ?: return PlanResult.Invalid("INVALID_REQUEST", "kind=${r.kind} 不符合 scope=$scope 的白名单/字段约束")
            for (k in keys) {
                if (!usedFacets.add(k)) {
                    return PlanResult.Invalid("FACET_CONFLICT", "同一 revision 内 facet=$k 被多个事件修改")
                }
            }
            keysPerReq.add(keys)
        }
        if (EventKinds.RESET in merged.map { it.kind } && merged.size > 1) {
            return PlanResult.Invalid("INVALID_REQUEST", "reset 不能与其它事件同 revision")
        }
        var facets = current
        val events = ArrayList<PlannedEvent>(merged.size)
        for ((i, r) in merged.withIndex()) {
            val keys = keysPerReq[i]
            val before = keys.associateWith { facets.getValue(it) }
            facets = applyRequest(facets, r, keys, scope, nowMs) ?: return PlanResult.Invalid(
                "STEP_DELTA_EXCEEDED", "kind=${r.kind} 的 delta 超出 ±${CharacterStateDecay.MAX_STEP_DELTA} 或数值非法",
            )
            val after = keys.associateWith { facets.getValue(it) }
            events.add(PlannedEvent(kind = r.kind, before = before, after = after, confidence = r.confidence, cause = r.cause))
        }
        return PlanResult.Ok(facetsAfter = facets, events = events)
    }

    private fun applyRequest(
        facets: Map<String, FacetValue>,
        r: StateChangeRequest,
        keys: Set<String>,
        scope: String,
        nowMs: Long,
    ): Map<String, FacetValue>? {
        val out = LinkedHashMap(facets)
        if (r.kind == EventKinds.RESET) {
            out[Facets.EMOTION] = FacetValue.EmotionList(emptyList())
            out[Facets.ENERGY] = FacetValue.Num(CharacterStateDefaults.INITIAL_ENERGY)
            out[Facets.SOCIAL_BATTERY] = FacetValue.Num(CharacterStateDefaults.INITIAL_SOCIAL_BATTERY)
            out[Facets.TENSION] = FacetValue.Num(CharacterStateDefaults.TENSION_DEFAULT)
            out[Facets.TEMP_EMOTION] = FacetValue.EmotionList(emptyList())
            return out
        }
        if (Facets.EMOTION in keys) {
            val cur = (facets[Facets.EMOTION] as? FacetValue.EmotionList)?.entries ?: return null
            val next = applyEmotionDeltas(cur, r.emotionDeltas, nowMs) ?: return null
            out[Facets.EMOTION] = FacetValue.EmotionList(next)
        }
        if (Facets.ENERGY in keys) {
            val d = r.energyDelta ?: return null
            if (abs(d) > CharacterStateDecay.MAX_STEP_DELTA + EPS) return null
            val cur = (facets[Facets.ENERGY] as? FacetValue.Num)?.value ?: return null
            out[Facets.ENERGY] = FacetValue.Num(CharacterStateDecay.clamp01(cur + d))
        }
        if (Facets.SOCIAL_BATTERY in keys) {
            val d = r.socialBatteryDelta ?: return null
            if (abs(d) > CharacterStateDecay.MAX_STEP_DELTA + EPS) return null
            val cur = (facets[Facets.SOCIAL_BATTERY] as? FacetValue.Num)?.value ?: return null
            out[Facets.SOCIAL_BATTERY] = FacetValue.Num(CharacterStateDecay.clamp01(cur + d))
        }
        if (Facets.TENSION in keys) {
            val d = r.tensionDelta ?: return null
            if (abs(d) > CharacterStateDecay.MAX_STEP_DELTA + EPS) return null
            val cur = (facets[Facets.TENSION] as? FacetValue.Num)?.value ?: return null
            out[Facets.TENSION] = FacetValue.Num(CharacterStateDecay.clamp01(cur + d))
        }
        if (Facets.TEMP_EMOTION in keys) {
            val cur = (facets[Facets.TEMP_EMOTION] as? FacetValue.EmotionList)?.entries ?: return null
            val next = applyEmotionDeltas(cur, r.tempEmotionDeltas, nowMs) ?: return null
            out[Facets.TEMP_EMOTION] = FacetValue.EmotionList(next)
        }
        return out
    }

    private const val EPS = 1e-9

    /**
     * 对情绪条目列表应用增量：intensity' = clamp(old + delta)；<0.05 剪除；最多保留 4 条（强度降序，tie 按 type 升序）。
     * delta 绝对值 > 0.35 或 type 为空 → 返回 null（非法）。
     */
    fun applyEmotionDeltas(existing: List<EmotionEntry>, deltas: List<EmotionDelta>, nowMs: Long): List<EmotionEntry>? {
        val map = LinkedHashMap<String, EmotionEntry>()
        for (e in existing) map[e.type] = e
        for (d in deltas) {
            if (d.type.isBlank()) return null
            if (abs(d.delta) > CharacterStateDecay.MAX_STEP_DELTA + EPS) return null
            val old = map[d.type]
            val next = CharacterStateDecay.clamp01((old?.intensity ?: 0.0) + d.delta)
            if (next < CharacterStateDecay.EMOTION_PRUNE_THRESHOLD) {
                map.remove(d.type)
            } else {
                map[d.type] = EmotionEntry(
                    type = d.type,
                    intensity = next,
                    startedAt = nowMs,
                    cause = d.cause.ifBlank { old?.cause ?: "" },
                    source = d.source.ifBlank { old?.source ?: "" },
                    confidence = d.confidence ?: old?.confidence,
                )
            }
        }
        return normalizeEmotions(map.values.toList())
    }

    /** 确定性排序（强度降序、type 升序）并截断到 4 条。 */
    fun normalizeEmotions(list: List<EmotionEntry>): List<EmotionEntry> =
        list.sortedWith(compareByDescending<EmotionEntry> { it.intensity }.thenBy { it.type })
            .take(CharacterStateDecay.MAX_EMOTIONS)

    /** 默认全局 facet 全量值（init / reset 后状态）。 */
    fun defaultGlobalFacets(): Map<String, FacetValue> = linkedMapOf(
        Facets.EMOTION to FacetValue.EmotionList(emptyList()),
        Facets.ENERGY to FacetValue.Num(CharacterStateDefaults.INITIAL_ENERGY),
        Facets.SOCIAL_BATTERY to FacetValue.Num(CharacterStateDefaults.INITIAL_SOCIAL_BATTERY),
    )

    fun defaultSessionFacets(): Map<String, FacetValue> = linkedMapOf(
        Facets.TENSION to FacetValue.Num(CharacterStateDefaults.TENSION_DEFAULT),
        Facets.TEMP_EMOTION to FacetValue.EmotionList(emptyList()),
    )
}
