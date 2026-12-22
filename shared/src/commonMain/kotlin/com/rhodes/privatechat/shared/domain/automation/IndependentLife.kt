package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.domain.persona.definition.ActiveDefinitionLookup
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionRepository

/** One of two simulated solo intervals per local day. Checks interaction times and modes only, never message content. */
internal class IndependentLife(private val db: RhodesDatabase, private val second: Boolean = false) {
    enum class Activity(val outcome: String, val reflection: String) {
        REST("给自己留了一段安静休息的时间", "放慢节奏以后，心里最先浮现的是什么？"),
        NOTICE("花了一会儿观察身边容易忽略的细节", "有什么平常没留意的小变化？"),
        SORT("把手边的东西重新整理了一遍", "哪些东西想留下，哪些其实可以放下？"),
        PRACTICE("抽空练习了一项熟悉的基本功", "重复练习时，哪一步还想再试一次？"),
        NOTE("给自己记下了一个还没想明白的问题", "为什么偏偏是这个问题让我在意？"),
        STRETCH("停下来做了一会儿舒展活动", "身体松下来后，心情有没有变化？")
    }
    enum class Phase { PLANNED, RUNNING, DONE, CANCELLED }
    data class Slot(val activity: Activity, val start: Long, val end: Long, val phase: Phase, val place: String = "", val rescheduled: Boolean = false) {
        fun diaryHint(): String? = if (phase != Phase.DONE) null else
            "昨天的个人活动（仅角色独处，不涉及绳匠或其他人）：${activity.outcome}。可选反思，不能当作已发生的事实：${activity.reflection}"
    }
    /** Read-only proof that this slot's state and optional memory committed together. */
    fun settled(id: String, day: Long, now: Long): Slot? {
        val slot = peek(id,day,now)?.takeIf { it.phase == Phase.DONE } ?: return null
        val token = "solo-${slot.start}"
        val receipt = states.findEventByDedupeKey("solo-result:$id:${slot.start}") ?: return null
        return slot.takeIf {
            receipt.characterId == id && receipt.scope == "life" && receipt.kind == "life_result" &&
                receipt.turnId == token && receipt.cause == slot.activity.name &&
                receipt.createdAt in slot.end..now
        }
    }

    /** At most four existing slots across midnight. Never creates or settles plans. */
    fun recentSettled(id: String, now: Long): Slot? {
        val today = NewEriduAgenda(db).day(now)
        val dates = if (now-today < 240*MIN) listOf(today-DAY,today) else listOf(today)
        val later = IndependentLife(db,true)
        return dates.flatMap { date ->
            listOfNotNull(settled(id,date,now),later.settled(id,date,now))
        }.filter { now-it.end in 0..240*MIN }.maxByOrNull { it.end }
    }
    fun yesterdayReflection(id: String, today: Long, now: Long): String? {
        if (now !in today until today+DAY) return null
        val yesterday = read(id,today-DAY,now) ?: return null
        val hint = yesterday.diaryHint() ?: return null
        val previous = event(id,today-2*DAY,"end")?.takeIf { it.kind == "life_done" && it.createdAt < today }
        val thread = when {
            previous == null -> ""
            previous.cause == Activity.REST.name && yesterday.activity != Activity.REST ->
                "前一天也留了时间休息，可以想想昨天的节奏有没有变化。"
            previous.cause == Activity.NOTE.name ->
                "前一天记下的问题，可以继续想，不必假定已经有了答案。"
            else -> ""
        }
        return hint + thread
    }
    private val states = CharacterStateRepository(db)
    private val events = db.characterStateEventsQueries

    private fun key(id: String, day: Long, stage: String) = (if (second) "life2:" else "life1:") + "$day:$stage:$id"
    private fun event(id: String, day: Long, stage: String) =
        states.findEventByDedupeKey(key(id,day,stage))?.takeIf { it.characterId == id && it.scope == "life" }

    private fun record(id: String, day: Long, stage: String, kind: String, activity: Activity, at: Long, now: Long, place: String = "") {
        events.insertStateEvent(CharacterStateRepository.defaultEventId(),key(id,day,stage),id,"","life",
            day.toString(),"system",kind,"rule",at.toString(),activity.name,"{}",if (place in places) """{"place":"$place"}""" else "{}",0L,0L,null,now)
    }

    private fun setting(op: Operator, activity: Activity): String {
        if (op.location in places) return op.location
        val active = CharacterDefinitionRepository(db).getActive(op.id) as? ActiveDefinitionLookup.Valid
        val identity = active?.profile?.identity ?: return ""
        val anchors = identity.affiliation + identity.role
        return NewEridu.home(anchors, activity == Activity.PRACTICE)
    }

    fun plan(op: Operator, day: Long, now: Long, energy: Double, curiosity: Double, reserve: Double, after: Slot? = null): Slot? =
        db.transactionWithResult {
            require(op.id.isNotBlank() && day > 0 && now in day until day+DAY)
            if (event(op.id,day,"plan") == null) {
                val seed = DailyContentPlanner.stableHash("life1|${op.id}|$day")
                val base = if (second) {
                    if (after == null) return@transactionWithResult null
                    maxOf(now+10*MIN, after.end+120*MIN, day+(17*60 + seed%180)*MIN)
                } else maxOf(now+10*MIN, day+(9*60 + seed%360)*MIN)
                val booking = events.latestOuting(op.id,day.toString()).executeAsOneOrNull()?.decision_id?.toLongOrNull()
                val start = if (booking != null && base < booking+135*MIN && base+45*MIN > booking)
                    booking+135*MIN else base
                if (start+30*MIN > day+22*60*MIN) return@transactionWithResult null
                val choices = when {
                    energy < 0.35 -> listOf(Activity.REST,Activity.STRETCH)
                    curiosity >= 0.7 -> listOf(Activity.NOTICE,Activity.NOTE,Activity.PRACTICE)
                    reserve >= 0.7 -> listOf(Activity.NOTE,Activity.SORT,Activity.REST)
                    op.activityLevel >= 0.65 -> listOf(Activity.PRACTICE,Activity.STRETCH,Activity.NOTICE)
                    else -> Activity.entries
                }
                val previous = event(op.id,day-DAY,"end")?.takeIf {
                    it.kind == "life_done" && it.createdAt <= now
                }?.cause
                val different = choices.filterNot { it == after?.activity }
                val pool = different.filterNot { it.name == previous }.ifEmpty { different }
                val activity = pool[((seed/660)%pool.size).toInt()]
                record(op.id,day,"plan","life_plan",activity,start,now,setting(op,activity))
            }
            advance(op.id,day,now,false)
        }

    /** One replacement window per interrupted slot. No backfill or reward for the interrupted portion. */
    fun reschedule(id:String, day:Long, now:Long, slot:Slot?, other:Slot?, blockedUntil:Long = 0): Slot? {
        if (slot?.phase != Phase.CANCELLED || event(id,day,"retry") != null ||
            event(id,day,"end")?.kind != "life_cancel") return slot
        if (blockedUntil == 0L && (now < slot.start || !busy(id,day,slot.start,minOf(slot.end,now+1)))) return slot
        var start = maxOf(now+35*MIN,slot.end+15*MIN,blockedUntil)
        val booking = events.latestOuting(id,day.toString()).executeAsOneOrNull()?.decision_id?.toLongOrNull()
        for (attempt in 0..4) {
            repeat(2) {
                if (other != null && other.phase != Phase.CANCELLED && start < other.end+120*MIN && start+150*MIN > other.start)
                    start = other.end+120*MIN
                if (booking != null && start < booking+135*MIN && start+45*MIN > booking)
                    start = booking+135*MIN
            }
            if (start+30*MIN > day+1320*MIN) return slot
            if (!busy(id,day,start,start+30*MIN)) break
            if (attempt == 4) return slot
            start += 30*MIN
        }
        record(id,day,"retry","life_retry",slot.activity,start,now,slot.place)
        return read(id,day,now)
    }

    /** Changes only existing overlapping slots. Never settles or records chat details. */
    fun yieldTo(id: String, day: Long, now: Long, busyFrom: Long, busyUntil: Long, other: Slot?): Boolean {
        val slot = peek(id,day,now) ?: return false
        if (slot.start >= busyUntil || slot.end <= busyFrom) return false
        val stage = if (slot.rescheduled) "retryEnd" else "end"
        if (event(id,day,stage) != null) return false
        record(id,day,stage,"life_cancel",slot.activity,slot.start,now)
        reschedule(id,day,now,slot.copy(phase = Phase.CANCELLED),other,busyUntil)
        return true
    }

    fun read(id: String, day: Long, now: Long, cancel: Boolean = false): Slot? =
        db.transactionWithResult { advance(id,day,now,cancel) }

    private fun advance(id: String, day: Long, now: Long, cancel: Boolean, persist: Boolean = true): Slot? {
        val planned = event(id,day,"retry") ?: event(id,day,"plan") ?: return null
        val start = planned.decisionId.toLongOrNull() ?: return null
        if (planned.createdAt > now || start !in day until day+DAY || start <= planned.createdAt) return null
        val activity = Activity.entries.firstOrNull { it.name == planned.cause } ?: return null
        val end = start+30*MIN
        val retried = planned.kind == "life_retry"
        val stage = if (retried) "retryEnd" else "end"
        val terminal = event(id,day,stage)
        val phase = when {
            terminal != null && terminal.createdAt > now -> return null
            terminal?.kind in listOf("life_cancel","life_disabled") -> Phase.CANCELLED
            terminal != null -> if (terminal.kind == "life_done" && now >= end) Phase.DONE else return null
            cancel || now-day >= 2*DAY -> Phase.CANCELLED
            busy(id, day, start, minOf(now + 1, end)) -> Phase.CANCELLED
            now >= end -> Phase.DONE
            now >= start -> Phase.RUNNING
            else -> Phase.PLANNED
        }
        if (persist && terminal == null && (phase == Phase.DONE || phase == Phase.CANCELLED))
            record(id,day,stage,if (phase == Phase.DONE) "life_done" else if (cancel) "life_disabled" else "life_cancel",activity,start,now)
        val place = places.firstOrNull { planned.afterJson == """{"place":"$it"}""" }.orEmpty()
        return Slot(activity,start,end,phase,place,retried)
    }
    fun peek(id: String, day: Long, now: Long) = advance(id,day,now,false,false)

    private fun busy(id: String, day: Long, start: Long, until: Long): Boolean {
        if (until <= start) return false
        val outing = events.latestOuting(id,day.toString()).executeAsOneOrNull()
        val at = outing?.decision_id?.toLongOrNull()
        if (at != null && at < until && at + 120*MIN > start) return true
        return db.chatMessagesQueries.soloConflict(id,start-120*MIN,until,start-30*MIN).executeAsOne() ||
            ActivityReader(db).occupied(id,start)
    }

    // One editable reservation per Beijing day. A reservation is never evidence of a shared experience.
    fun reserve(id: String, day: Long, start: Long, place: String, now: Long) {
        require(id.isNotBlank() && now in day until day+DAY)
        require(place.isEmpty() || (NewEridu.isDestination(place) && start in now..day+22*60*MIN))
        events.insertStateEvent(CharacterStateRepository.defaultEventId(),null,id,"","life",day.toString(),
            "system","outing","rule",if (place.isEmpty()) "" else start.toString(),place,"{}","{}",0L,0L,null,now)
    }

    fun status(op: Operator, day: Long, now: Long): String {
        fun time(at: Long): String {
            val m = (at-day)/MIN
            return (m/60).toString().padStart(2,'0') + ":" + (m%60).toString().padStart(2,'0')
        }
        val booking = events.latestOuting(op.id,day.toString()).executeAsOneOrNull()
        val at = booking?.decision_id?.toLongOrNull()
        val lines = mutableListOf<String>()
        if (at != null && at+120*MIN > now)
            lines.add("约定留空 " + time(at) + "–" + time(at+120*MIN) + " · " + booking.cause)
        for ((index,label) in listOf("明天","后天").withIndex()) {
            val offset = (index+1)*DAY
            val next = events.latestOuting(op.id,(day+offset).toString()).executeAsOneOrNull()
            next?.decision_id?.toLongOrNull()?.let { lines.add("${label}约定 " + time(it-offset) + " · " + next.cause) }
        }
        val slots = listOfNotNull(peek(op.id,day,now),IndependentLife(db,true).peek(op.id,day,now))
        for (slot in slots) {
            val reserved = slot.phase == Phase.PLANNED && at != null && at < slot.end && at + 120*MIN > slot.start
            val label = if (reserved) "约定优先" else when (slot.phase) {
                Phase.CANCELLED -> "已让出"
                Phase.DONE -> "已结束"
                Phase.RUNNING -> "进行中"
                Phase.PLANNED -> "计划"
            }
            val action = when (slot.activity) {
                Activity.REST -> "休息"
                Activity.NOTICE -> "观察周围"
                Activity.SORT -> "整理物品"
                Activity.PRACTICE -> "练习基本功"
                Activity.NOTE -> "写随笔"
                Activity.STRETCH -> "舒展身体"
            }
            val location = slot.place.ifEmpty { "地点未定" }
            val detail = if (reserved || slot.phase == Phase.CANCELLED) "" else " · $location · $action"
            lines.add("$label " + time(slot.start) + "–" + time(slot.end) + detail)
        }
        return lines.joinToString("\n").ifEmpty { "今天还没有安排" }
    }

    private companion object {
        val places = NewEridu.areas.keys
        const val MIN = 60000L
        const val DAY = 1440*MIN
    }
}
