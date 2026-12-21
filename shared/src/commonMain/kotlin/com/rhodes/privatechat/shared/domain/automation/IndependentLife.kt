package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.model.Operator

/** One of two simulated solo intervals per local day. No access to messages or relationship state. */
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
    data class Slot(val activity: Activity, val start: Long, val end: Long, val phase: Phase) {
        fun diaryHint(): String? = if (phase != Phase.DONE) null else
            "昨天的个人活动（仅角色独处，不涉及绳匠或其他人）：${activity.outcome}。可选反思，不能当作已发生的事实：${activity.reflection}"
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

    private fun record(id: String, day: Long, stage: String, kind: String, activity: Activity, at: Long, now: Long) {
        events.insertStateEvent(CharacterStateRepository.defaultEventId(),key(id,day,stage),id,"","life",
            day.toString(),"system",kind,"rule",at.toString(),activity.name,"{}","{}",0L,0L,null,now)
    }

    fun plan(op: Operator, day: Long, now: Long, energy: Double, curiosity: Double, reserve: Double, after: Slot? = null): Slot? =
        db.transactionWithResult {
            require(op.id.isNotBlank() && day > 0 && now in day until day+DAY)
            if (event(op.id,day,"plan") == null) {
                val seed = DailyContentPlanner.stableHash("life1|${op.id}|$day")
                val start = if (second) {
                    if (after == null || after.phase == Phase.CANCELLED) return@transactionWithResult null
                    maxOf(now+10*MIN, after.end+120*MIN, day+(17*60 + seed%180)*MIN)
                } else maxOf(now+10*MIN, day+(9*60 + seed%360)*MIN)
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
                record(op.id,day,"plan","life_plan",activity,start,now)
            }
            advance(op.id,day,now,false)
        }

    fun read(id: String, day: Long, now: Long, cancel: Boolean = false): Slot? =
        db.transactionWithResult { advance(id,day,now,cancel) }

    private fun advance(id: String, day: Long, now: Long, cancel: Boolean): Slot? {
        val planned = event(id,day,"plan") ?: return null
        val start = planned.decisionId.toLongOrNull() ?: return null
        if (planned.createdAt > now || start !in day until day+DAY || start <= planned.createdAt) return null
        val activity = Activity.entries.firstOrNull { it.name == planned.cause } ?: return null
        val end = start+30*MIN
        val terminal = event(id,day,"end")
        val phase = when {
            terminal != null && terminal.createdAt > now -> return null
            terminal?.kind == "life_cancel" -> Phase.CANCELLED
            terminal != null -> if (terminal.kind == "life_done" && now >= end) Phase.DONE else return null
            cancel || now-day >= 2*DAY -> Phase.CANCELLED
            now >= end -> Phase.DONE
            now >= start -> Phase.RUNNING
            else -> Phase.PLANNED
        }
        if (terminal == null && (phase == Phase.DONE || phase == Phase.CANCELLED))
            record(id,day,"end",if (phase == Phase.DONE) "life_done" else "life_cancel",activity,start,now)
        return Slot(activity,start,end,phase)
    }
    private companion object {
        const val MIN = 60000L
        const val DAY = 1440*MIN
    }
}
