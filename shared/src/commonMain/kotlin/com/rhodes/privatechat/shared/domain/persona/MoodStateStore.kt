package com.rhodes.privatechat.shared.domain.persona

import com.rhodes.privatechat.shared.db.RhodesDatabase

/**
 * 情绪状态的持久化（SQLDelight：operator_state / operator_state_events）。
 *
 * 只做读写，不做规则判定（判定在 [MoodStateMachine]）。
 * 表见 OperatorState.sq；迁移见 35.sqm（schema 35 → 36）。
 */
class MoodStateStore(private val db: RhodesDatabase) {

    private val q get() = db.operatorStateQueries

    fun load(operatorId: String): MoodState? =
        q.selectState(operatorId).executeAsOneOrNull()?.let { row ->
            MoodState(
                operatorId = row.operatorId,
                label = MoodLabel.fromWire(row.moodLabel) ?: MoodLabel.CALM,
                intensity = row.moodIntensity.toInt(),
                cause = row.moodCause,
                setAt = row.moodSetAt,
                tab = row.moodTab != 0L,
                energy = row.energy.toInt(),
                towardUser = row.towardUser.toInt(),
                escalationCandidate = MoodLabel.fromWire(row.escalationCandidate) ?: MoodLabel.CALM,
                escalationStreak = row.escalationStreak.toInt(),
                updatedAt = row.updatedAt,
            )
        }

    fun loadAll(): List<MoodState> = q.selectAllStates().executeAsList().map { row ->
        MoodState(
            operatorId = row.operatorId,
            label = MoodLabel.fromWire(row.moodLabel) ?: MoodLabel.CALM,
            intensity = row.moodIntensity.toInt(),
            cause = row.moodCause,
            setAt = row.moodSetAt,
            tab = row.moodTab != 0L,
            energy = row.energy.toInt(),
            towardUser = row.towardUser.toInt(),
            escalationCandidate = MoodLabel.fromWire(row.escalationCandidate) ?: MoodLabel.CALM,
            escalationStreak = row.escalationStreak.toInt(),
            updatedAt = row.updatedAt,
        )
    }

    fun save(state: MoodState) {
        q.upsertState(
            operatorId = state.operatorId,
            moodLabel = state.label.wire,
            moodIntensity = state.intensity.toLong(),
            moodCause = state.cause,
            moodSetAt = state.setAt,
            moodTab = if (state.tab) 1L else 0L,
            energy = state.energy.toLong(),
            towardUser = state.towardUser.toLong(),
            updatedAt = state.updatedAt,
            escalationCandidate = state.escalationCandidate.wire,
            escalationStreak = state.escalationStreak.toLong(),
        )
    }

    fun delete(operatorId: String) = q.deleteState(operatorId)

    fun recordEvent(
        operatorId: String,
        event: MoodEvent,
        at: Long,
        sessionId: String = "",
        messageId: String = "",
        source: String = "app",
    ) {
        q.insertEvent(
            operatorId = operatorId,
            at = at,
            kind = event.kind,
            fromLabel = event.from.wire,
            toLabel = event.to.wire,
            intensity = event.intensity.toLong(),
            cause = event.cause,
            sessionId = sessionId,
            messageId = messageId,
            source = source,
        )
    }

    fun recentEvents(operatorId: String, limit: Int = 50): List<MoodEventRow> =
        q.recentEvents(operatorId, limit.toLong()).executeAsList().map { r ->
            MoodEventRow(
                at = r.at,
                kind = r.kind,
                fromLabel = r.fromLabel,
                toLabel = r.toLabel,
                intensity = r.intensity.toInt(),
                cause = r.cause,
                source = r.source,
            )
        }

    fun pruneEventsBefore(operatorId: String, before: Long) = q.deleteEventsBefore(operatorId, before)
    fun clearEvents(operatorId: String) = q.clearEvents(operatorId)
}

data class MoodEventRow(
    val at: Long,
    val kind: String,
    val fromLabel: String,
    val toLabel: String,
    val intensity: Int,
    val cause: String,
    val source: String,
)
