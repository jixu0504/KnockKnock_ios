package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

data class TodayAgendaDto(
    val date: String,
    val enabled: Boolean,
    val roles: List<TodayAgendaRole>,
)

data class TodayAgendaRole(val operatorId: String, val name: String, val slots: List<TodayAgendaSlot>)

data class TodayAgendaSlot(
    val activity: String,
    val place: String,
    val startAt: Long,
    val endAt: Long,
    val timeLabel: String,
    val phase: String,
)

/** Mirrors the scheduler's Beijing day and reads only already scheduled solo slots. */
internal class TodayAgenda(private val db: RhodesDatabase) {
    fun snapshot(now: Long, enabled: Boolean, operators: List<Operator>): TodayAgendaDto {
        val day = NewEriduAgenda(db).day(now)
        val date = Instant.fromEpochMilliseconds(day).toLocalDateTime(TimeZone.of("Asia/Shanghai")).date.toString()
        if (!enabled) return TodayAgendaDto(date,false,emptyList())
        val first = IndependentLife(db)
        val second = IndependentLife(db,true)
        val roles = db.transactionWithResult {
            operators.mapNotNull { op ->
                val slots = listOf(first,second).mapNotNull { source ->
                    source.peek(op.id,day,now)?.let { slot -> source to slot }
                }.sortedBy { (_,slot) -> slot.start }
                    .map { (source,slot) ->
                        val activity = when (slot.activity) {
                            IndependentLife.Activity.REST -> "休息"
                            IndependentLife.Activity.NOTICE -> "观察周围"
                            IndependentLife.Activity.SORT -> "整理物品"
                            IndependentLife.Activity.PRACTICE -> "练习基本功"
                            IndependentLife.Activity.NOTE -> "写随笔"
                            IndependentLife.Activity.STRETCH -> "舒展身体"
                        }
                        val phase = if (slot.phase == IndependentLife.Phase.DONE && source.settled(op.id,day,now) == null)
                            "ENDED" else if (slot.phase == IndependentLife.Phase.PLANNED && slot.rescheduled)
                            "RESCHEDULED" else slot.phase.name
                        TodayAgendaSlot(activity,slot.place,slot.start,slot.end,
                            "${time(slot.start,day)}–${time(slot.end,day)}",phase)
                    }
                if (slots.isEmpty()) null else TodayAgendaRole(op.id,op.name,slots)
            }
        }
        return TodayAgendaDto(date,true,roles)
    }
    private fun time(at: Long, day: Long): String {
        val minutes = (at-day)/60000
        return (minutes/60).toString().padStart(2,'0') + ":" + (minutes%60).toString().padStart(2,'0')
    }
}
