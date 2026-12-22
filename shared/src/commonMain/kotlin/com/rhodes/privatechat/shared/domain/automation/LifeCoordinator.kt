package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.data.MemoryV2Repository
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.*
import com.rhodes.privatechat.shared.domain.persona.state.*
import com.rhodes.privatechat.shared.model.*
import kotlinx.datetime.*

/** No polling, network or message delivery. Invoked on an existing planning or delivery opportunity. */
internal class LifeCoordinator(private val db: RhodesDatabase, private val memory: MemoryV2Repository) {
    private val states = CharacterStateRepository(db)
    private val first = IndependentLife(db)
    private val second = IndependentLife(db,true)
    private val definitions = CharacterDefinitionRepository(db)
    private val zone = TimeZone.of("Asia/Shanghai")

    fun advance(op: Operator, now: Long, remember: Boolean, dispatched: Boolean = false): String? {
        val day = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date.atStartOfDayIn(zone).toEpochMilliseconds()
        val id = op.id
        if (id.isBlank()) return null
        return db.transactionWithResult {
            val initial = states.readGlobal(id,now)
            if (initial.snapshot.lastDecayAt > now || initial.wouldEnterProtection || initial.snapshot.isProtected) return@transactionWithResult null
            if (dispatched) {
                first.read(id,day,now,true)
                second.read(id,day,now,true)
                return@transactionWithResult null
            }
            val profile = (definitions.getActive(id) as? ActiveDefinitionLookup.Valid)?.profile
            fun trait(key: String) = profile?.coreTraits?.firstOrNull { it.id == key }?.level
                ?: profile?.socialTraits?.firstOrNull { it.id == key }?.level ?: 0.5
            var latest: IndependentLife.Slot? = null
            fun settle(slot: IndependentLife.Slot?) {
                if (slot?.phase != IndependentLife.Phase.DONE) return
                if (latest?.end?.let { it > slot.end } != true) latest = slot
                val age = now-slot.end
                if (age !in 0..12*HOUR) return
                val token = "solo-${slot.start}"
                val key = "solo-result:$id:${slot.start}"
                if (states.findEventByDedupeKey(key) != null) return
                val activity = slot.activity
                val (energy,emotion) = when(activity) {
                    IndependentLife.Activity.REST -> 0.12 to "calm"
                    IndependentLife.Activity.STRETCH -> 0.06 to "joy"
                    IndependentLife.Activity.NOTICE, IndependentLife.Activity.NOTE -> -0.025 to "curiosity"
                    IndependentLife.Activity.SORT -> -0.04 to "calm"
                    IndependentLife.Activity.PRACTICE -> -0.08 to "joy"
                }
                val strength = 1.0 / (1 + age / (3.0 * HOUR))
                val result = states.applyGlobal(id,listOf(
                    StateChangeRequest(EventKinds.ENERGY_CHANGE,energyDelta=energy*strength),
                    StateChangeRequest(EventKinds.EMOTION_CHANGE,emotionDeltas=listOf(EmotionDelta(emotion,0.08*strength)))
                ),now,phase=EventPhase.SYSTEM,turnId=token,cause="solo_activity",maxAttempts=1,
                    txFinalizer = {
                        db.characterStateEventsQueries.insertStateEvent(CharacterStateRepository.defaultEventId(),
                            key,id,"","life",token,"system","life_result","rule","",activity.name,"{}","{}",0L,0L,null,now)
                        if (remember && activity !in listOf(IndependentLife.Activity.REST,IndependentLife.Activity.STRETCH)) {
                            memory.recordSoloMemory(db,MemoryItem(ownerType="operator",ownerId=id,memoryLevel=MemoryLevel.L3,
                                memoryType="event",sourceKind=MemorySourceKind.SELF_ACTIVITY,sourceRefId=token,
                                content="我独自${activity.outcome}。",privacy="private",importance=45,
                                createdAt=slot.end,updatedAt=now,expiresAt=slot.end+90*24*HOUR,
                                sourceActor=id,topicKey="solo:${activity.name}"))
                        }
                    })
                check(result is CharacterStateRepository.ApplyStateResult.Applied) { "life state not applied" }
            }
            // Reconcile only yesterday's existing plans within the same effect window.
            // Do not create old plans or reschedule interrupted plans into the past.
            val yesterday = day-24*HOUR
            if (now-day < 12*HOUR) {
                for (life in listOf(first, second)) {
                    val prior = life.peek(id,yesterday,now)
                    if (prior != null && now-prior.end in 0..12*HOUR) {
                        settle(life.read(id,yesterday,now))
                    }
                }
            }
            val morning = first.plan(op,day,now,states.readGlobal(id,now).decayed.energy,trait("curiosity"),trait("reserve"))
            settle(morning)
            val energy = states.readGlobal(id,now).decayed.energy
            val evening = second.plan(op,day,now,energy,trait("curiosity"),trait("reserve"),morning)
            settle(evening)
            val revised = first.reschedule(id,day,now,morning,evening)
            second.reschedule(id,day,now,evening,revised)
            val booking = db.characterStateEventsQueries.latestOuting(id,day.toString()).executeAsOneOrNull()?.decision_id?.toLongOrNull()
            if (booking != null && now in booking until booking+2*HOUR) return@transactionWithResult null
            val view = states.readGlobal(id,now).decayed
            latest?.takeIf { now-it.end <= 4*HOUR && view.energy >= 0.35 && view.socialBattery >= 0.3 &&
                it.activity != IndependentLife.Activity.REST }?.activity?.outcome
        }
    }
    private companion object { const val HOUR = 3600000L }
}
