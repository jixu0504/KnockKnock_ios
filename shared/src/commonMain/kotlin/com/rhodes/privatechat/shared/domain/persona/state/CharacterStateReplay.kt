package com.rhodes.privatechat.shared.domain.persona.state

import kotlin.math.abs

/**
 * M2-B-01 · 事件回放（§6.4 / R1.1-02 / R1.2-02：revision 级事务回放模型）。
 *
 * 语义（与设计冻结一致）：
 * - 以 revision（snapshot_rev）分组；**每个 revision 只执行一次衰减**（decay_span_ms 属于 revision，同组事件必须同值）。
 * - revision 1 必须是且仅是一个 init 事件（decay_span_ms=0，before="{}"，after 含该 scope 全部 facet）。
 * - 每个后续 revision 必须严格连续（+1）；组内事件按 (snapshot_rev, id) 顺序应用。
 * - 事件 before/after 为 facet 局部值对象：同一个 revision 内同一 facet 至多出现一次；
 *   应用前校验 before 与当前重建值相等（容差 1e-6），不等 → BEFORE_MISMATCH；校验失败即停止（不静默跳过）。
 * - 回放结束：lastRev 必须等于快照 revision；基线 = 事件重建值（= 快照在 last_decay_at 时刻存储的值）；
 *   基线 facets 与快照 facets 比对（1e-6）不一致 → SNAPSHOT_MISMATCH；current = 对基线应用 effective_elapsed
 *   衰减（protected → 0；否则 max(0, now - last_decay_at)）作为读时视图返回。
 * - 纯函数：不读写数据库、不修改任何输入；任何不一致返回 [ReplayOutcome.Failed]，不自动覆盖快照。
 */
object CharacterStateReplay {

    const val EPS: Double = 1e-6

    fun replayGlobal(snapshot: CharacterState, events: List<CharacterStateEvent>, nowMs: Long): ReplayOutcome<CharacterState> =
        replay(
            scope = StateScope.GLOBAL,
            sessionId = "",
            snapshotRevision = snapshot.revision,
            snapshotProtected = snapshot.isProtected,
            snapshotLastDecayAt = snapshot.lastDecayAt,
            snapshotFacets = CharacterStateEventCodec.facetsOfGlobal(snapshot),
            events = events,
            nowMs = nowMs,
            emptyState = CharacterState(characterId = snapshot.characterId),
            toOutcome = { baselineFacets, currentFacets ->
                val base = CharacterStateEventCodec.withGlobalFacets(
                    CharacterState(characterId = snapshot.characterId, lastDecayAt = snapshot.lastDecayAt, revision = snapshot.revision),
                    baselineFacets, EventKinds.GLOBAL_FACETS.toSet(),
                )
                val cur = CharacterStateEventCodec.withGlobalFacets(
                    CharacterState(characterId = snapshot.characterId, lastDecayAt = snapshot.lastDecayAt, revision = snapshot.revision),
                    currentFacets, EventKinds.GLOBAL_FACETS.toSet(),
                )
                base to cur
            },
        )

    fun replaySession(snapshot: CharacterSessionState, events: List<CharacterStateEvent>, nowMs: Long): ReplayOutcome<CharacterSessionState> =
        replay(
            scope = StateScope.SESSION,
            sessionId = snapshot.sessionId,
            snapshotRevision = snapshot.revision,
            snapshotProtected = snapshot.isProtected,
            snapshotLastDecayAt = snapshot.lastDecayAt,
            snapshotFacets = CharacterStateEventCodec.facetsOfSession(snapshot),
            events = events,
            nowMs = nowMs,
            emptyState = CharacterState(characterId = snapshot.characterId),
            toOutcome = { baselineFacets, currentFacets ->
                val base = CharacterStateEventCodec.withSessionFacets(
                    CharacterSessionState(characterId = snapshot.characterId, sessionId = snapshot.sessionId, lastDecayAt = snapshot.lastDecayAt, revision = snapshot.revision),
                    baselineFacets, EventKinds.SESSION_FACETS.toSet(),
                )
                val cur = CharacterStateEventCodec.withSessionFacets(
                    CharacterSessionState(characterId = snapshot.characterId, sessionId = snapshot.sessionId, lastDecayAt = snapshot.lastDecayAt, revision = snapshot.revision),
                    currentFacets, EventKinds.SESSION_FACETS.toSet(),
                )
                base to cur
            },
        )

    private fun <T> replay(
        scope: String,
        sessionId: String,
        snapshotRevision: Long,
        snapshotProtected: Boolean,
        snapshotLastDecayAt: Long,
        snapshotFacets: Map<String, FacetValue>,
        events: List<CharacterStateEvent>,
        nowMs: Long,
        emptyState: CharacterState,
        toOutcome: (Map<String, FacetValue>, Map<String, FacetValue>) -> Pair<T, T>,
    ): ReplayOutcome<T> {
        if (events.isEmpty()) {
            return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.EMPTY_EVENTS, "no events for scope=$scope"))
        }
        val sorted = events.sortedWith(compareBy({ it.snapshotRev }, { it.id }))
        // scope/session 归属校验
        for (e in sorted) {
            if (e.scope != scope) {
                return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INVALID_FACETS, "event scope=${e.scope} != $scope", e.snapshotRev, e.eventId))
            }
            if (scope == StateScope.SESSION && e.sessionId != sessionId) {
                return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INVALID_FACETS, "event session_id=${e.sessionId} != $sessionId", e.snapshotRev, e.eventId))
            }
        }
        val groups = LinkedHashMap<Long, MutableList<CharacterStateEvent>>()
        for (e in sorted) groups.getOrPut(e.snapshotRev) { ArrayList() }.add(e)
        val revs = groups.keys.toList()

        val allFacets: Set<String> = if (scope == StateScope.SESSION) EventKinds.SESSION_FACETS.toSet() else EventKinds.GLOBAL_FACETS.toSet()
        var current: MutableMap<String, FacetValue> = LinkedHashMap()

        // ---- revision 1：必须是 init ----
        val firstRev = revs.first()
        if (firstRev != 1L) {
            return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INIT_MISSING, "first snapshot_rev=$firstRev, expected 1", firstRev))
        }
        val initGroup = groups.getValue(1L)
        if (initGroup.size != 1 || initGroup[0].kind != EventKinds.INIT) {
            return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INIT_MISSING, "revision 1 must be exactly one init event", 1L, initGroup.firstOrNull()?.eventId))
        }
        val init = initGroup[0]
        if (init.decaySpanMs != 0L) {
            return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INIT_INVALID, "init decay_span_ms=${init.decaySpanMs} != 0", 1L, init.eventId))
        }
        if (init.beforeJson.trim() != "{}") {
            return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INIT_INVALID, "init before_json must be '{}'", 1L, init.eventId))
        }
        when (val after = CharacterStateEventCodec.decode(init.afterJson)) {
            is CharacterStateEventCodec.DecodeResult.Failure -> return ReplayOutcome.Failed(
                ReplayError(after.code, "init after_json: ${after.detail}", 1L, init.eventId),
            )
            is CharacterStateEventCodec.DecodeResult.Ok -> {
                if (after.facets.keys != allFacets) {
                    return ReplayOutcome.Failed(
                        ReplayError(ReplayErrorCode.INIT_INVALID, "init after_json must contain exactly $allFacets, got ${after.facets.keys}", 1L, init.eventId),
                    )
                }
                current = LinkedHashMap(after.facets)
            }
        }

        // ---- 后续 revision ----
        var prevRev = 1L
        for (idx in 1 until revs.size) {
            val rev = revs[idx]
            if (rev != prevRev + 1) {
                return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.REVISION_GAP, "revision $prevRev → $rev (missing ${prevRev + 1})", rev))
            }
            val group = groups.getValue(rev)
            val span = group.first().decaySpanMs
            if (group.any { it.decaySpanMs != span }) {
                return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.DECAY_SPAN_MISMATCH, "events in revision $rev have different decay_span_ms", rev))
            }
            if (span < 0L) {
                return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.DECAY_SPAN_MISMATCH, "negative decay_span_ms=$span", rev))
            }
            // 每个 revision 只衰减一次
            current = LinkedHashMap(decayFacets(current, span, scope, emptyState))
            val usedFacets = HashSet<String>()
            // Fix-01：reset 是正式事件，允许出现在 rev>1；但 reset 会占用 scope 全部 facet，必须独占该 revision
            val resetCount = group.count { it.kind == EventKinds.RESET }
            if (resetCount > 0 && group.size > 1) {
                return ReplayOutcome.Failed(
                    ReplayError(
                        ReplayErrorCode.INVALID_FACETS,
                        "reset must be the only event in its revision (revision $rev has ${group.size} events)",
                        rev, group.firstOrNull { it.kind == EventKinds.RESET }?.eventId,
                    ),
                )
            }
            for (e in group) {
                val allowed = EventKinds.facetsOf(e.kind, scope)
                    ?: return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INVALID_FACETS, "unknown kind=${e.kind}", rev, e.eventId))
                if (e.kind == EventKinds.INIT) {
                    return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INVALID_FACETS, "kind=init not allowed after revision 1", rev, e.eventId))
                }
                val after = when (val d = CharacterStateEventCodec.decode(e.afterJson)) {
                    is CharacterStateEventCodec.DecodeResult.Failure -> return ReplayOutcome.Failed(ReplayError(d.code, "after_json: ${d.detail}", rev, e.eventId))
                    is CharacterStateEventCodec.DecodeResult.Ok -> d.facets
                }
                val before = when (val d = CharacterStateEventCodec.decode(e.beforeJson)) {
                    is CharacterStateEventCodec.DecodeResult.Failure -> return ReplayOutcome.Failed(ReplayError(d.code, "before_json: ${d.detail}", rev, e.eventId))
                    is CharacterStateEventCodec.DecodeResult.Ok -> d.facets
                }
                if (after.keys.isEmpty() || !allowed.containsAll(after.keys)) {
                    return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INVALID_FACETS, "facets ${after.keys} not allowed for kind=${e.kind} scope=$scope", rev, e.eventId))
                }
                if (e.kind == EventKinds.RESET && after.keys != allFacets) {
                    // reset 的 after 必须是该 scope 全部 facet 的默认值（整体替换）
                    return ReplayOutcome.Failed(
                        ReplayError(ReplayErrorCode.INVALID_FACETS, "reset after_json must contain all scope facets $allFacets, got ${after.keys}", rev, e.eventId),
                    )
                }
                if (before.keys != after.keys) {
                    return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.INVALID_FACETS, "before/after keys differ: ${before.keys} vs ${after.keys}", rev, e.eventId))
                }
                for (k in after.keys) {
                    if (!usedFacets.add(k)) {
                        return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.DUPLICATE_FACET, "facet=$k modified twice in revision $rev", rev, e.eventId, k))
                    }
                    val curVal = current[k]
                    if (curVal == null || !facetEquals(curVal, before.getValue(k))) {
                        return ReplayOutcome.Failed(
                            ReplayError(ReplayErrorCode.BEFORE_MISMATCH, "before of facet=$k does not match reconstructed state", rev, e.eventId, k),
                        )
                    }
                    current[k] = after.getValue(k)
                }
            }
            prevRev = rev
        }

        if (prevRev != snapshotRevision) {
            return ReplayOutcome.Failed(ReplayError(ReplayErrorCode.REV_MISMATCH, "replayed last revision=$prevRev != snapshot.revision=$snapshotRevision", prevRev))
        }

        // ---- 与快照对账：快照存的是「最后一次物化时刻（last_decay_at）的值」= 回放重建的 baseline → 逐项比对 ----
        // （current = 对 baseline 应用 effective_elapsed = now - last_decay_at 的读时视图，仅用于返回读时值，不参与对账）
        val baseline = current
        for (k in allFacets) {
            val expected = baseline[k]
            val actual = snapshotFacets[k]
            if (expected == null || actual == null || !facetEquals(expected, actual, EPS)) {
                return ReplayOutcome.Failed(
                    ReplayError(ReplayErrorCode.SNAPSHOT_MISMATCH, "snapshot facet=$k does not match replayed baseline", snapshotRevision, null, k),
                )
            }
        }
        val effectiveElapsed = if (snapshotProtected) 0L else CharacterStateDecay.effectiveElapsedMs(nowMs, snapshotLastDecayAt)
        val decayed = decayFacets(baseline, effectiveElapsed, scope, emptyState)
        val (baseOut, curOut) = toOutcome(baseline, decayed)
        return ReplayOutcome.Ok(baseline = baseOut, current = curOut, lastRevision = prevRev)
    }

    /** 对 facet map（scope 全 facet）应用一段衰减。 */
    private fun decayFacets(
        facets: Map<String, FacetValue>,
        elapsedMs: Long,
        scope: String,
        emptyState: CharacterState,
    ): Map<String, FacetValue> {
        if (elapsedMs <= 0L) return facets
        return if (scope == StateScope.SESSION) {
            val s = CharacterStateEventCodec.withSessionFacets(
                CharacterSessionState(characterId = "", sessionId = ""),
                facets, EventKinds.SESSION_FACETS.toSet(),
            )
            CharacterStateEventCodec.facetsOfSession(CharacterStateDecay.decaySession(s, elapsedMs))
        } else {
            val s = CharacterStateEventCodec.withGlobalFacets(
                CharacterState(characterId = emptyState.characterId),
                facets, EventKinds.GLOBAL_FACETS.toSet(),
            )
            CharacterStateEventCodec.facetsOfGlobal(CharacterStateDecay.decayGlobal(s, elapsedMs))
        }
    }

    /** facet 值比较（数值容差；情绪列表按 type→intensity 映射比较，容差 eps，<0.05 视为已剪除）。 */
    fun facetEquals(a: FacetValue, b: FacetValue, eps: Double = EPS): Boolean = when {
        a is FacetValue.Num && b is FacetValue.Num -> abs(a.value - b.value) <= eps
        a is FacetValue.EmotionList && b is FacetValue.EmotionList -> emotionsEqual(a.entries, b.entries, eps)
        else -> false
    }

    private fun emotionsEqual(a: List<EmotionEntry>, b: List<EmotionEntry>, eps: Double): Boolean {
        val am = a.filter { it.intensity >= CharacterStateDecay.EMOTION_PRUNE_THRESHOLD }.associate { it.type to it.intensity }
        val bm = b.filter { it.intensity >= CharacterStateDecay.EMOTION_PRUNE_THRESHOLD }.associate { it.type to it.intensity }
        if (am.keys != bm.keys) return false
        return am.all { (k, v) -> abs(v - bm.getValue(k)) <= eps }
    }
}
