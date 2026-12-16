package com.rhodes.privatechat.shared.domain.persona.state

import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M2-B-01 · 纯函数单测：衰减公式、参数边界、请求校验/合并、事件 JSON 编解码、revision 级事件回放。
 * 不涉及数据库（DB 行为见 appleTest/CharacterStateSqlTest）。
 */
class CharacterStateLogicTest {

    private val t0 = 1_765_929_600_000L
    private val h = CharacterStateDecay.HOUR_MS

    private fun assertClose(expected: Double, actual: Double, eps: Double = 1e-9) {
        assertTrue(abs(expected - actual) <= eps, "expected $expected but was $actual")
    }

    // ---------- 衰减公式 ----------

    @Test
    fun decayFormulasMatchDesign() {
        // 精力：回归基准 0.8，半衰期 8h
        assertClose(0.9, CharacterStateDecay.decayEnergy(1.0, 8 * h))
        assertClose(0.8, CharacterStateDecay.decayEnergy(0.8, 100 * h))
        // 社交电量：回归基准 0.85，半衰期 2h
        assertClose(0.925, CharacterStateDecay.decaySocialBattery(1.0, 2 * h))
        assertClose(0.85, CharacterStateDecay.decaySocialBattery(0.85, 100 * h))
        // tension 半衰期 30min
        assertClose(0.4, CharacterStateDecay.decayTension(0.8, 30 * CharacterStateDecay.MINUTE_MS))
        // 情绪 anger 半衰期 2h；joy 4h
        assertClose(0.4, CharacterStateDecay.decayEmotionEntries(listOf(EmotionEntry("anger", 0.8, t0)), 2 * h) { CharacterStateDecay.halfLifeOf(it) }.single().intensity)
        assertClose(0.4, CharacterStateDecay.decayEmotionEntries(listOf(EmotionEntry("joy", 0.8, t0)), 4 * h) { CharacterStateDecay.halfLifeOf(it) }.single().intensity)
        // 默认半衰期 6h（未列出类型）
        assertEquals(6 * h, CharacterStateDecay.halfLifeOf("unknown_type"))
    }

    @Test
    fun emotionPrunedBelowThreshold() {
        // 0.06 过 2h（因子 2^-0.5=0.7071）→ 0.0424 < 0.05 → 剪除
        val out = CharacterStateDecay.decayEmotionEntries(listOf(EmotionEntry("joy", 0.06, t0)), 2 * h) { CharacterStateDecay.halfLifeOf(it) }
        assertTrue(out.isEmpty(), "强度 < 0.05 的情绪应被剪除")
        // 0.08 → 0.08*2^(-1/4)=0.067 ≥ 0.05 保留
        val kept = CharacterStateDecay.decayEmotionEntries(listOf(EmotionEntry("joy", 0.08, t0)), 1 * h) { CharacterStateDecay.halfLifeOf(it) }
        assertEquals(1, kept.size)
    }

    @Test
    fun formulaConstantsMatchFrozenDesign() {
        assertEquals(24 * h, CharacterStateDecay.DECAY_STEP_MS)
        assertEquals(72 * h, CharacterStateDecay.ANOMALY_GAP_MS)
        assertEquals(30 * 24 * h, CharacterStateDecay.MAX_PLAUSIBLE_GAP_MS)
        assertEquals(0.8, CharacterStateDecay.ENERGY_BASELINE)
        assertEquals(0.85, CharacterStateDecay.SOCIAL_BATTERY_BASELINE)
        assertEquals(0.8, CharacterStateDefaults.INITIAL_ENERGY)
        assertEquals(0.8, CharacterStateDefaults.INITIAL_SOCIAL_BATTERY)
        assertEquals(0.05, CharacterStateDecay.EMOTION_PRUNE_THRESHOLD)
        assertEquals(4, CharacterStateDecay.MAX_EMOTIONS)
        assertEquals(0.35, CharacterStateDecay.MAX_STEP_DELTA)
    }

    @Test
    fun clockRollbackYieldsZeroElapsed() {
        assertEquals(0L, CharacterStateDecay.effectiveElapsedMs(t0, t0))
        assertEquals(0L, CharacterStateDecay.effectiveElapsedMs(t0 - 5 * h, t0), "时间回拨 → elapsed 0")
        assertEquals(3 * h, CharacterStateDecay.effectiveElapsedMs(t0 + 3 * h, t0))
    }

    // ---------- 请求校验 / 合并 ----------

    @Test
    fun unknownKindAndStepCapAreRejected() {
        val cur = CharacterStateRules.defaultGlobalFacets()
        val badKind = CharacterStateRules.planGlobal(cur, listOf(StateChangeRequest(kind = "hack", energyDelta = 0.1)), t0)
        assertTrue(badKind is CharacterStateRules.PlanResult.Invalid)
        val initKind = CharacterStateRules.planGlobal(cur, listOf(StateChangeRequest(kind = EventKinds.INIT, energyDelta = 0.1)), t0)
        assertTrue(initKind is CharacterStateRules.PlanResult.Invalid, "init 不能经 apply 写入")
        val tooBig = CharacterStateRules.planGlobal(cur, listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.36)), t0)
        assertEquals("STEP_DELTA_EXCEEDED", (tooBig as CharacterStateRules.PlanResult.Invalid).code)
        val ok = CharacterStateRules.planGlobal(cur, listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.15)), t0)
        assertTrue(ok is CharacterStateRules.PlanResult.Ok)
        assertClose(0.95, (ok as CharacterStateRules.PlanResult.Ok).facetsAfter.getValue(Facets.ENERGY).let { (it as FacetValue.Num).value })
        // 越界由 clamp 处理：0.8 + 0.35 → 1.0
        val clamped = CharacterStateRules.planGlobal(cur, listOf(StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.35)), t0) as CharacterStateRules.PlanResult.Ok
        assertClose(1.0, (clamped.facetsAfter.getValue(Facets.ENERGY) as FacetValue.Num).value)
    }

    @Test
    fun energyAndBatteryKindRequiresBothFacets() {
        val cur = CharacterStateRules.defaultGlobalFacets()
        val onlyOne = CharacterStateRules.planGlobal(cur, listOf(StateChangeRequest(kind = EventKinds.ENERGY_AND_BATTERY_CHANGE, energyDelta = 0.1)), t0)
        assertTrue(onlyOne is CharacterStateRules.PlanResult.Invalid)
        val both = CharacterStateRules.planGlobal(
            cur,
            listOf(StateChangeRequest(kind = EventKinds.ENERGY_AND_BATTERY_CHANGE, energyDelta = -0.1, socialBatteryDelta = 0.1)),
            t0,
        )
        val ok = both as CharacterStateRules.PlanResult.Ok
        assertEquals(1, ok.events.size)
        assertEquals(setOf(Facets.ENERGY, Facets.SOCIAL_BATTERY), ok.events[0].after.keys)
    }

    @Test
    fun sameKindMergedAndFacetConflictRejected() {
        val cur = CharacterStateRules.defaultGlobalFacets()
        val merged = CharacterStateRules.planGlobal(
            cur,
            listOf(
                StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.2))),
                StateChangeRequest(kind = EventKinds.EMOTION_CHANGE, emotionDeltas = listOf(EmotionDelta("joy", 0.1))),
            ),
            t0,
        ) as CharacterStateRules.PlanResult.Ok
        assertEquals(1, merged.events.size, "同 kind 合并为一个事件")
        val emo = (merged.facetsAfter.getValue(Facets.EMOTION) as FacetValue.EmotionList).entries
        assertEquals(listOf("joy"), emo.map { it.type }, "同一 type 两次 delta 合并到一条（不是两条）")
        assertClose(0.3, emo.single().intensity)

        val conflict = CharacterStateRules.planGlobal(
            cur,
            listOf(
                StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1),
                StateChangeRequest(kind = EventKinds.ENERGY_AND_BATTERY_CHANGE, energyDelta = 0.1, socialBatteryDelta = 0.1),
            ),
            t0,
        )
        assertEquals("FACET_CONFLICT", (conflict as CharacterStateRules.PlanResult.Invalid).code, "同 revision 内同一 facet 不得被两个事件修改")
    }

    @Test
    fun emotionRulesStepCapPruneAndMaxFour() {
        val entries = listOf(EmotionEntry("sadness", 0.03, t0))
        // <0.05 被剪除
        assertTrue(CharacterStateRules.applyEmotionDeltas(entries, listOf(EmotionDelta("sadness", -0.01)), t0)!!.isEmpty())
        // 超步长非法
        assertEquals(null, CharacterStateRules.applyEmotionDeltas(entries, listOf(EmotionDelta("joy", 0.5)), t0))
        // 超过 4 条 → 保留强度最高的 4 条
        val out = CharacterStateRules.applyEmotionDeltas(
            emptyList(),
            listOf(
                EmotionDelta("a", 0.1), EmotionDelta("b", 0.2), EmotionDelta("c", 0.3),
                EmotionDelta("d", 0.15), EmotionDelta("e", 0.25),
            ),
            t0,
        )!!
        assertEquals(4, out.size)
        assertEquals(listOf("c", "e", "b", "d"), out.map { it.type })
    }

    @Test
    fun resetReturnsDefaultsAndMustBeAlone() {
        val dirty = CharacterStateEventCodec.facetsOfGlobal(
            CharacterState(characterId = "c", emotion = listOf(EmotionEntry("joy", 0.5, t0)), energy = 0.2, socialBattery = 0.3),
        )
        val ok = CharacterStateRules.planGlobal(dirty, listOf(StateChangeRequest(kind = EventKinds.RESET, resetToDefaults = true)), t0)
            as CharacterStateRules.PlanResult.Ok
        assertClose(0.8, (ok.facetsAfter.getValue(Facets.ENERGY) as FacetValue.Num).value)
        assertClose(0.8, (ok.facetsAfter.getValue(Facets.SOCIAL_BATTERY) as FacetValue.Num).value)
        assertTrue((ok.facetsAfter.getValue(Facets.EMOTION) as FacetValue.EmotionList).entries.isEmpty())
        assertEquals(setOf(Facets.EMOTION, Facets.ENERGY, Facets.SOCIAL_BATTERY), ok.events.single().after.keys)

        val together = CharacterStateRules.planGlobal(
            dirty,
            listOf(StateChangeRequest(kind = EventKinds.RESET, resetToDefaults = true), StateChangeRequest(kind = EventKinds.ENERGY_CHANGE, energyDelta = 0.1)),
            t0,
        )
        assertTrue(together is CharacterStateRules.PlanResult.Invalid)
    }

    @Test
    fun dedupeKeyRules() {
        assertEquals(null, CharacterStateRules.dedupeKey(StateScope.GLOBAL, "c", "", "", EventPhase.PRE, EventKinds.EMOTION_CHANGE))
        assertEquals(
            "global|c||t1|pre|emotion_change",
            CharacterStateRules.dedupeKey(StateScope.GLOBAL, "c", "", "t1", EventPhase.PRE, EventKinds.EMOTION_CHANGE),
        )
        assertEquals(
            "session|c|s1|t1|post|tension_change",
            CharacterStateRules.dedupeKey(StateScope.SESSION, "c", "s1", "t1", EventPhase.POST, EventKinds.TENSION_CHANGE),
        )
    }

    // ---------- 事件 JSON 编解码 ----------

    @Test
    fun codecRoundTripsFacetsAndRejectsInvalid() {
        val facets = mapOf(
            Facets.EMOTION to FacetValue.EmotionList(listOf(EmotionEntry("joy", 0.5, t0, cause = "c", source = "rule", confidence = 0.7))),
            Facets.ENERGY to FacetValue.Num(0.8),
            Facets.SOCIAL_BATTERY to FacetValue.Num(0.85),
        )
        val text = CharacterStateEventCodec.encode(facets, setOf(Facets.ENERGY))
        assertEquals("""{"energy":0.8}""", text)
        val decoded = CharacterStateEventCodec.decode(text) as CharacterStateEventCodec.DecodeResult.Ok
        assertEquals(setOf(Facets.ENERGY), decoded.facets.keys)

        val full = CharacterStateEventCodec.encode(facets, EventKinds.GLOBAL_FACETS.toSet())
        val decFull = CharacterStateEventCodec.decode(full) as CharacterStateEventCodec.DecodeResult.Ok
        assertEquals(facets.keys, decFull.facets.keys)

        assertEquals(
            ReplayErrorCode.INVALID_FACETS,
            (CharacterStateEventCodec.decode("""{"temper":0.5}""") as CharacterStateEventCodec.DecodeResult.Failure).code,
        )
        assertEquals(
            ReplayErrorCode.INVALID_FACETS,
            (CharacterStateEventCodec.decode("""{"energy":1.5}""") as CharacterStateEventCodec.DecodeResult.Failure).code,
        )
        assertEquals(
            ReplayErrorCode.JSON_INVALID,
            (CharacterStateEventCodec.decode("""{"energy":"x"}""") as CharacterStateEventCodec.DecodeResult.Failure).code,
        )
        assertEquals(
            ReplayErrorCode.JSON_INVALID,
            (CharacterStateEventCodec.decode("not-json") as CharacterStateEventCodec.DecodeResult.Failure).code,
        )
    }

    // ---------- 回放（纯函数） ----------

    private fun ev(
        id: Long,
        rev: Long,
        kind: String,
        before: String,
        after: String,
        span: Long = 0L,
        scope: String = StateScope.GLOBAL,
        sessionId: String = "",
    ) = CharacterStateEvent(
        id = id, eventId = "e$id", dedupeKey = null, characterId = "c", sessionId = sessionId, scope = scope,
        turnId = "", phase = EventPhase.SYSTEM, kind = kind, source = EventSource.SYSTEM, decisionId = "", cause = "",
        beforeJson = before, afterJson = after, snapshotRev = rev, decaySpanMs = span, confidence = null, createdAt = t0,
    )

    private val initAfter = """{"emotion":[],"energy":0.8,"social_battery":0.8}"""

    @Test
    fun replayDecaysOncePerRevisionAndMatchesSnapshot() {
        val lastDecayAt = t0 + 2 * h
        val events = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.EMOTION_CHANGE, """{"emotion":[]}""", """{"emotion":[{"type":"joy","intensity":0.8,"startedAt":${t0 + 2 * h}}]}""", span = 2 * h),
            ev(3, 2, EventKinds.ENERGY_AND_BATTERY_CHANGE, """{"energy":0.8,"social_battery":0.825}""", """{"energy":0.9,"social_battery":0.9}""", span = 2 * h),
        )
        val snapshot = CharacterState(
            characterId = "c",
            emotion = listOf(EmotionEntry("joy", 0.8, t0 + 2 * h)),
            energy = 0.9,
            socialBattery = 0.9,
            revision = 2,
            lastDecayAt = lastDecayAt,
            updatedAt = lastDecayAt,
        )
        // now == last_decay_at：current == baseline == 快照
        val ok = CharacterStateReplay.replayGlobal(snapshot, events, nowMs = lastDecayAt) as ReplayOutcome.Ok
        assertEquals(2L, ok.lastRevision)
        assertClose(0.9, ok.baseline.energy)
        assertClose(0.9, ok.current.energy)
        assertClose(0.9, ok.current.socialBattery)

        // now = last + 8h：current 只再衰减一次（0.8 + 0.1*0.5 = 0.85）；若每事件各衰减一次会得到 0.825
        val later = CharacterStateReplay.replayGlobal(snapshot, events, nowMs = lastDecayAt + 8 * h) as ReplayOutcome.Ok
        assertClose(0.85, later.current.energy)
        assertClose(0.9, later.baseline.energy)
        // 该时刻若把快照改成 current（未物化）→ 与 baseline 不等 → SNAPSHOT_MISMATCH
        val unmaterialized = snapshot.copy(energy = 0.85)
        val bad = CharacterStateReplay.replayGlobal(unmaterialized, events, nowMs = lastDecayAt + 8 * h)
        assertEquals(ReplayErrorCode.SNAPSHOT_MISMATCH, (bad as ReplayOutcome.Failed).error.code)
    }

    @Test
    fun replayReportsStructuralErrors() {
        val snapshot = CharacterState(characterId = "c", revision = 2, lastDecayAt = t0)

        // 空事件
        assertEquals(
            ReplayErrorCode.EMPTY_EVENTS,
            (CharacterStateReplay.replayGlobal(snapshot, emptyList(), t0) as ReplayOutcome.Failed).error.code,
        )
        // init 缺失（第一条不是 init）
        val noInit = listOf(ev(2, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.8}""", """{"energy":0.9}"""))
        assertEquals(
            ReplayErrorCode.INIT_MISSING,
            (CharacterStateReplay.replayGlobal(snapshot.copy(revision = 2), noInit, t0) as ReplayOutcome.Failed).error.code,
        )
        // init 字段残缺（after 缺少 facet）
        val badInit = listOf(ev(1, 1, EventKinds.INIT, "{}", """{"energy":0.8}"""))
        assertEquals(
            ReplayErrorCode.INIT_INVALID,
            (CharacterStateReplay.replayGlobal(snapshot.copy(revision = 1), badInit, t0) as ReplayOutcome.Failed).error.code,
        )
        // revision 不连续（1 → 3）
        val gap = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 3, EventKinds.ENERGY_CHANGE, """{"energy":0.8}""", """{"energy":0.9}"""),
        )
        assertEquals(
            ReplayErrorCode.REVISION_GAP,
            (CharacterStateReplay.replayGlobal(snapshot.copy(revision = 3), gap, t0) as ReplayOutcome.Failed).error.code,
        )
        // 同 revision 不同 decay_span
        val spanDiff = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.8}""", """{"energy":0.9}""", span = 10),
            ev(3, 2, EventKinds.SOCIAL_BATTERY_CHANGE, """{"social_battery":0.8}""", """{"social_battery":0.7}""", span = 20),
        )
        assertEquals(
            ReplayErrorCode.DECAY_SPAN_MISMATCH,
            (CharacterStateReplay.replayGlobal(snapshot, spanDiff, t0) as ReplayOutcome.Failed).error.code,
        )
        // 同 revision 同一 facet 两次
        val dup = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.8}""", """{"energy":0.9}"""),
            ev(3, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.9}""", """{"energy":0.7}"""),
        )
        assertEquals(
            ReplayErrorCode.DUPLICATE_FACET,
            (CharacterStateReplay.replayGlobal(snapshot, dup, t0) as ReplayOutcome.Failed).error.code,
        )
        // before 与重建值不一致
        val beforeBad = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.5}""", """{"energy":0.9}"""),
        )
        assertEquals(
            ReplayErrorCode.BEFORE_MISMATCH,
            (CharacterStateReplay.replayGlobal(snapshot, beforeBad, t0) as ReplayOutcome.Failed).error.code,
        )
        // 非法 delta：未知 facet / 越界 / 非 JSON / facet 不属于该 kind
        for ((payload, expected) in listOf(
            """{"temper":0.5}""" to ReplayErrorCode.INVALID_FACETS,
            """{"energy":1.5}""" to ReplayErrorCode.INVALID_FACETS,
            "{bad" to ReplayErrorCode.JSON_INVALID,
            """{"social_battery":0.9}""" to ReplayErrorCode.INVALID_FACETS,
        )) {
            val evs = listOf(
                ev(1, 1, EventKinds.INIT, "{}", initAfter),
                ev(2, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.8}""", payload),
            )
            val r = CharacterStateReplay.replayGlobal(snapshot, evs, t0) as ReplayOutcome.Failed
            assertEquals(expected, r.error.code, "payload=$payload")
        }
        // 快照 revision 与事件不一致
        val evs2 = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.8}""", """{"energy":0.9}"""),
        )
        assertEquals(
            ReplayErrorCode.REV_MISMATCH,
            (CharacterStateReplay.replayGlobal(snapshot.copy(revision = 5), evs2, t0) as ReplayOutcome.Failed).error.code,
        )
        // 快照 facets 与重建不一致
        val mismatched = CharacterState(characterId = "c", energy = 0.5, socialBattery = 0.8, revision = 2, lastDecayAt = t0)
        assertEquals(
            ReplayErrorCode.SNAPSHOT_MISMATCH,
            (CharacterStateReplay.replayGlobal(mismatched, evs2, t0) as ReplayOutcome.Failed).error.code,
        )
    }

    @Test
    fun sessionReplayWorksAndRejectsForeignSessionEvents() {
        val initSessionAfter = """{"tension":0.0,"temp_emotion":[]}"""
        val events = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initSessionAfter, scope = StateScope.SESSION, sessionId = "s1"),
            ev(2, 2, EventKinds.TENSION_CHANGE, """{"tension":0.0}""", """{"tension":0.4}""", span = 0, scope = StateScope.SESSION, sessionId = "s1"),
        )
        val snapshot = CharacterSessionState(
            characterId = "c", sessionId = "s1", tension = 0.4, revision = 2, lastDecayAt = t0, updatedAt = t0,
        )
        val ok = CharacterStateReplay.replaySession(snapshot, events, t0)
        assertTrue(ok is ReplayOutcome.Ok, "session 回放应成功：$ok")
        assertClose(0.4, (ok as ReplayOutcome.Ok).current.tension)

        val foreign = events + ev(3, 2, EventKinds.TENSION_CHANGE, """{"tension":0.4}""", """{"tension":0.5}""", scope = StateScope.SESSION, sessionId = "s2")
        val bad = CharacterStateReplay.replaySession(snapshot, foreign, t0)
        assertTrue(bad is ReplayOutcome.Failed)
        assertEquals(ReplayErrorCode.INVALID_FACETS, bad.error.code)
    }

    // ---------- Fix-01：reset 事件回放 ----------

    @Test
    fun resetAfterRev1ReplaysWithCorrectValues() {
        val t4 = t0 + h
        val events = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.8}""", """{"energy":1.0}"""),
            ev(3, 3, EventKinds.RESET, """{"emotion":[],"energy":1.0,"social_battery":0.8}""", initAfter),
            ev(4, 4, EventKinds.EMOTION_CHANGE, """{"emotion":[]}""", """{"emotion":[{"type":"joy","intensity":0.3,"startedAt":$t4}]}""", span = h),
        )
        val expectedSocial = 0.85 + (0.8 - 0.85) * 2.0.pow(-1.0 / 2.0) // 1h 衰减（rev4 decay_span=1h）
        val snapshot = CharacterState(
            characterId = "c", emotion = listOf(EmotionEntry("joy", 0.3, t4)),
            energy = 0.8, socialBattery = expectedSocial, revision = 4, lastDecayAt = t4, updatedAt = t4,
        )
        val out = CharacterStateReplay.replayGlobal(snapshot, events, nowMs = t4)
        assertTrue(out is ReplayOutcome.Ok, "reset 后的回放应成功：$out")
        out as ReplayOutcome.Ok
        assertEquals(4L, out.lastRevision)
        assertClose(0.8, out.baseline.energy, eps = 1e-6)          // reset 后回到默认 0.8，而不是 rev2 的 1.0
        assertClose(expectedSocial, out.baseline.socialBattery, eps = 1e-6)
        assertClose(0.3, out.baseline.emotion.single().intensity)
        assertClose(0.8, out.current.energy, eps = 1e-6)
    }

    @Test
    fun sessionResetAfterRev1ReplaysWithCorrectValues() {
        val initSessionAfter = """{"tension":0.0,"temp_emotion":[]}"""
        val events = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initSessionAfter, scope = StateScope.SESSION, sessionId = "s1"),
            ev(2, 2, EventKinds.TENSION_CHANGE, """{"tension":0.0}""", """{"tension":0.4}""", scope = StateScope.SESSION, sessionId = "s1"),
            ev(3, 3, EventKinds.RESET, """{"tension":0.4,"temp_emotion":[]}""", initSessionAfter, scope = StateScope.SESSION, sessionId = "s1"),
            ev(4, 4, EventKinds.TEMP_EMOTION_CHANGE, """{"temp_emotion":[]}""", """{"temp_emotion":[{"type":"awkward","intensity":0.2,"startedAt":$t0}]}""", scope = StateScope.SESSION, sessionId = "s1"),
        )
        val snapshot = CharacterSessionState(
            characterId = "c", sessionId = "s1", tension = 0.0,
            tempEmotion = listOf(EmotionEntry("awkward", 0.2, t0)), revision = 4, lastDecayAt = t0, updatedAt = t0,
        )
        val out = CharacterStateReplay.replaySession(snapshot, events, t0)
        assertTrue(out is ReplayOutcome.Ok, "session reset 回放应成功：$out")
        out as ReplayOutcome.Ok
        assertEquals(4L, out.lastRevision)
        assertClose(0.0, out.baseline.tension)
        assertClose(0.2, out.baseline.tempEmotion.single().intensity)
    }

    @Test
    fun resetAtRevision2ReplaysOk() {
        val events = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.RESET, initAfter, initAfter),
        )
        val snapshot = CharacterState(characterId = "c", energy = 0.8, socialBattery = 0.8, revision = 2, lastDecayAt = t0)
        val out = CharacterStateReplay.replayGlobal(snapshot, events, t0)
        assertTrue(out is ReplayOutcome.Ok, "rev2 立即 reset 应可回放：$out")
        assertEquals(2L, (out as ReplayOutcome.Ok).lastRevision)
        assertClose(0.8, out.baseline.energy)
    }

    @Test
    fun resetWithOtherEventInSameRevisionIsRejected() {
        val events = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.RESET, initAfter, initAfter),
            ev(3, 2, EventKinds.ENERGY_CHANGE, """{"energy":0.8}""", """{"energy":0.9}"""),
        )
        val snapshot = CharacterState(characterId = "c", energy = 0.8, socialBattery = 0.8, revision = 2, lastDecayAt = t0)
        val r = CharacterStateReplay.replayGlobal(snapshot, events, t0) as ReplayOutcome.Failed
        assertEquals(ReplayErrorCode.INVALID_FACETS, r.error.code)
        assertTrue(r.error.detail.contains("reset must be the only event"), "应明确说明 reset 独占 revision：${r.error.detail}")
    }

    @Test
    fun initAfterRevision1IsStillRejected() {
        val events = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.INIT, "{}", initAfter),
        )
        val snapshot = CharacterState(characterId = "c", energy = 0.8, socialBattery = 0.8, revision = 2, lastDecayAt = t0)
        val r = CharacterStateReplay.replayGlobal(snapshot, events, t0) as ReplayOutcome.Failed
        assertEquals(ReplayErrorCode.INVALID_FACETS, r.error.code)
        assertTrue(r.error.detail.contains("kind=init not allowed after revision 1"))
    }

    @Test
    fun resetBeforeMismatchAndIncompleteResetAfterAreDetected() {
        // before 与重建状态不一致 → BEFORE_MISMATCH
        val mismatch = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.RESET, """{"emotion":[],"energy":0.5,"social_battery":0.8}""", initAfter),
        )
        val snapshot = CharacterState(characterId = "c", energy = 0.8, socialBattery = 0.8, revision = 2, lastDecayAt = t0)
        val r1 = CharacterStateReplay.replayGlobal(snapshot, mismatch, t0) as ReplayOutcome.Failed
        assertEquals(ReplayErrorCode.BEFORE_MISMATCH, r1.error.code)

        // reset after 缺少 scope facet → INVALID_FACETS
        val incomplete = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.RESET, """{"energy":0.8}""", """{"energy":0.8}"""),
        )
        val r2 = CharacterStateReplay.replayGlobal(snapshot, incomplete, t0) as ReplayOutcome.Failed
        assertEquals(ReplayErrorCode.INVALID_FACETS, r2.error.code)
        assertTrue(r2.error.detail.contains("reset after_json must contain all scope facets"))
    }

    @Test
    fun resetAfterSnapshotTamperingIsDetected() {
        val events = listOf(
            ev(1, 1, EventKinds.INIT, "{}", initAfter),
            ev(2, 2, EventKinds.RESET, initAfter, initAfter),
        )
        val tampered = CharacterState(characterId = "c", energy = 0.9, socialBattery = 0.8, revision = 2, lastDecayAt = t0)
        val r = CharacterStateReplay.replayGlobal(tampered, events, t0) as ReplayOutcome.Failed
        assertEquals(ReplayErrorCode.SNAPSHOT_MISMATCH, r.error.code)
    }
}
