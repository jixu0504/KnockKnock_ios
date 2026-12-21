package com.rhodes.privatechat.shared.domain.automation

import kotlinx.serialization.json.*
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository

/** Local area anchors. Aliases resolve destinations, never grant access to private lore. */
internal object NewEridu {
    val areas = linkedMapOf(
        "六分街" to listOf("录像店","Random Play","吟游唱针","电玩店"),
        "光映广场" to listOf("光映电影院","治安局光映分署"),
        "芭莱大厦前" to listOf("芭莱大厦"),
        "斯科特哨站" to listOf("零号空洞哨站"),
        "野火镇" to listOf("野火镇"),
        "澄辉坪" to listOf("云岿山","随便观")
    )
    fun matches(text: String) = areas.filter { (area, aliases) ->
        area in text || aliases.any { text.contains(it, ignoreCase=true) }
    }.keys

    fun home(anchors: List<String>, practice: Boolean): String {
        val candidates = areas.keys.filter { area -> anchors.any { it == area || it.contains(area+"居民") } }
        if (candidates.isNotEmpty()) return candidates.singleOrNull().orEmpty()
        val sites = buildSet {
            for (a in anchors) when {
                !practice && a.contains("Random Play",true) -> add("六分街")
                "云岿山" in a || "随便观" in a -> add("澄辉坪")
                "治安局光映分署" in a -> add("光映广场")
                "斯科特哨站" in a -> add("斯科特哨站")
            }
        }
        return sites.singleOrNull().orEmpty()
    }
}

internal class NewEriduAgenda(private val db: RhodesDatabase) {
    private val events = db.characterStateEventsQueries
    private val state = CharacterStateRepository(db)
    private companion object {
        const val MIN = 60000L
        const val DAY = 1440*MIN
        val time = Regex("""(?<![0-9])(凌晨|早上|上午|中午|下午|傍晚|晚上|今晚)?([0-9]{1,2}|十[一二]?|[一二两三四五六七八九])(?:点(半|[0-5]?[0-9]分?)?|[:：]([0-5][0-9]))""")
        val uncertain = Regex("假如|假设|如果|要是|可能|也许|不确定|开玩笑|比如|昨天|后天|下周|周[一二三四五六日末]|星期|不要|别改|不改|不取消|别取消|没有取消|不去|不想|不用|不行|不能|没空|再说|考虑|或者|还是|说过|记得|[「」“”]|[0-9]号")
        val agree = Regex("^(好的|好呀|好啊|好哇|好|行啊|行|没问题|可以啊|可以|就这么定了|一言为定|说定了|那就|收到)([，,！!。～~、]|$)|不见不散|一言为定|到时候见")
        val cancel = Regex("取消(今天|明天|今晚)?(的)?(约会|约定|见面|行程|安排)|今天不见了|明天不见了|取消吧|取消了吧")
        val change = Regex("改到|改成|改在|换到|改约|推迟到|提前到|换成")
        val invite = Regex("一起|约你|约个|见面|碰面|等你|见吧|见$|去玩|约在|去.{1,10}吧")
    }
    fun day(now: Long) = now - (now + 480*MIN) % DAY

    fun afterReply(session: String, users: Set<Long>, reply: Long, now: Long): Boolean {
        if (users.size !in 1..4 || session.isBlank() || session.startsWith("group") || session.startsWith("tmpgroup")) return false
        return db.transactionWithResult {
            val chat = db.chatSessionsQueries.getSession(session).executeAsOneOrNull() ?: return@transactionWithResult false
            if (chat.members.isNotBlank() || chat.operatorId.isBlank()) return@transactionWithResult false
            val messages = db.chatMessagesQueries
            val ai = messages.getMessageById(reply).executeAsOneOrNull() ?: return@transactionWithResult false
            if (ai.sessionId != session || ai.isMe != 0L || ai.type !in setOf("text","ai_json") || now-ai.timestamp !in 0..10*MIN) return@transactionWithResult false
            val spoken = if (ai.type == "text") ai.content else {
                if (ai.content.length > 32768) return@transactionWithResult false
                runCatching {
                    val root = Json.parseToJsonElement(ai.content).jsonObject
                    root["segments"]?.jsonArray?.mapNotNull { segment ->
                        val obj = segment.jsonObject
                        if (obj["recalled"]?.jsonPrimitive?.contentOrNull != "true" && obj["type"]?.jsonPrimitive?.content == "dialogue")
                            obj["content"]?.jsonPrimitive?.contentOrNull else null
                    }?.joinToString(" ") ?: root["dialogue"]?.jsonPrimitive?.contentOrNull
                }.getOrNull() ?: return@transactionWithResult false
            }
            val rows = users.map { messages.getMessageById(it).executeAsOneOrNull() ?: return@transactionWithResult false }
            if (rows.any { it.sessionId != session || it.isMe != 1L || it.type != "text" || it.mode == "director" ||
                    ai.timestamp-it.timestamp !in 0..30*MIN || day(it.timestamp) != day(now) }) return@transactionWithResult false
            val scene=ActivityReader(db).current(session,chat.operatorId,now,0)
            if (scene!=null && scene.at==ai.timestamp && scene.shared) {
                val date=day(now).toString()
                val old=events.latestOuting(chat.operatorId,date).executeAsOneOrNull()
                val at=old?.decision_id?.toLongOrNull()
                if(at!=null && (old.session_id==session || old.session_id.isBlank()) &&
                    now in (at-30*MIN) until (at+120*MIN) && old.created_at<=ai.timestamp) {
                    // The actual scene now takes priority. Withdraw any remaining reminder.
                    events.insertStateEvent(CharacterStateRepository.defaultEventId(),"arrived:$session:$reply",
                        chat.operatorId,session,"life",date,"system","outing","rule","","","{}","{}",0,0,null,now)
                    return@transactionWithResult true
                }
            }
            apply(chat.operatorId,session,reply,rows.sortedBy { it.timestamp }.joinToString("，") { it.content },spoken,ai.timestamp,now)
        }
    }

    private fun apply(id:String, session:String, reply:Long, user:String, answer:String, sent:Long, now:Long): Boolean {
        if (user.length !in 2..240 || answer.length !in 1..500) return false
        val u = user.trim().replace(" ","").trimEnd('。','！','?','？')
        val a = answer.trim()
        val drop = cancel.containsMatchIn(u)
        val edit = change.containsMatchIn(u)
        if (!drop && !edit && !invite.containsMatchIn(u)) return false
        if ("取消" in a && !drop || "改到" in a && !edit || "不见不散" in a && drop) return false
        if (uncertain.containsMatchIn(u) || uncertain.containsMatchIn(a) || a.contains('？') || a.contains('?') ||
            Regex("但是|不过|恐怕|抱歉|可惜|等一下|不方便|不可以|算了|再商量|不一定|未必|没法|改天|有事").containsMatchIn(a)) return false
        if (!agree.containsMatchIn(a) && !(drop && "取消" in a)) return false
        if (drop && edit || ("明天" in u && ("今天" in u || "今晚" in u))) return false
        val today = day(now)
        // Follow a single outstanding booking in this conversation only. Do not guess between two dates.
        val tomorrow = if ((drop || edit) && listOf("今天","今晚","明天").none { it in u }) {
            fun active(d:Long): Boolean {
                val row = events.latestOuting(id,d.toString()).executeAsOneOrNull() ?: return false
                val at = row.decision_id.toLongOrNull() ?: return false
                return row.session_id == session && at+120*MIN > now
            }
            val current = active(today)
            val next = active(today+DAY)
            if (current == next) return false
            next
        } else "明天" in u
        if ((tomorrow && ("今天" in a || "今晚" in a)) || (!tomorrow && "明天" in a)) return false
        val date = day(now) + if (tomorrow) DAY else 0L
        val key = "outing-chat:$id:$session:$reply"
        if (state.findEventByDedupeKey(key) != null) return false
        val old = events.latestOuting(id,date.toString()).executeAsOneOrNull()
        if (old != null && (old.created_at > sent || old.decision_id.isNotBlank() && old.session_id != session)) return false
        val prior = old?.decision_id?.toLongOrNull()
        if ((edit || drop) && (prior == null || prior + 120*MIN <= now)) return false
        if (!edit && !drop && prior != null && prior+120*MIN > now) return false
        val areas = NewEridu.matches(user)
        if (areas.size > 1) return false
        val place = areas.singleOrNull() ?: old?.cause?.takeIf { edit || drop } ?: return false
        if (NewEridu.matches(answer).any { it != place } || (drop && place != old?.cause)) return false
        val times = time.findAll(u).toList()
        if (Regex("点(?!一起)[一二三四五六七八九十0-9刻]|点半[0-9]").containsMatchIn(u) && !Regex("点[0-5]?[0-9]分").containsMatchIn(u)) return false
        if (times.size > 1 || (times.isEmpty() && !drop && (!edit || areas.isEmpty()))) return false
        val at = if (times.isEmpty()) prior ?: return false else date + (minutes(times.first()) ?: return false)*MIN
        if (drop && at != prior || !drop && at !in now..date+1320*MIN) return false
        if (time.findAll(a).any { minutes(it)?.toLong() != (at-date)/MIN }) return false
        events.insertStateEvent(CharacterStateRepository.defaultEventId(),key,id,session,"life",date.toString(),
            "system","outing","rule",if (drop) "" else at.toString(),if (drop) "" else place,"{}","{}",0,0,null,now)
        return true
    }

    private fun minutes(m:MatchResult): Int? {
        val (_,period,h,part,colon) = m.groupValues
        var hour = h.toIntOrNull() ?: when(h) {
            "两" -> 2
            "十一" -> 11
            "十二" -> 12
            else -> "零一二三四五六七八九十".indexOf(h)
        }
        if (hour !in 0..23 || (period.isEmpty() && hour in 1..7 && colon.isEmpty())) return null
        if (period in listOf("下午","傍晚","晚上","今晚","中午") && hour in 1..11) hour += 12
        if (period in listOf("早上","上午","凌晨") && hour > 12) return null
        if (period in listOf("晚上","今晚","凌晨") && hour == 12) return null
        return hour*60 + if (part == "半") 30 else (part+colon).removeSuffix("分").toIntOrNull() ?: 0
    }

    fun privateHint(id:String, session:String, now:Long): String {
        if (session.isBlank()) return ""
        val chat = db.chatSessionsQueries.getSession(session).executeAsOneOrNull() ?: return ""
        if (chat.operatorId != id || chat.members.isNotBlank() || session.startsWith("group") || session.startsWith("tmpgroup")) return ""
        return listOf(day(now),day(now)+DAY).mapNotNull { d ->
            val row = events.latestOuting(id,d.toString()).executeAsOneOrNull() ?: return@mapNotNull null
            val at = row.decision_id.toLongOrNull() ?: return@mapNotNull null
            if (row.session_id != session || at+120*MIN <= now || row.cause !in NewEridu.areas) return@mapNotNull null
            val m = (at-d)/MIN
            "约定（仅计划，不能推断已经赴约）：" + (if (d==day(now)) "今天" else "明天") +
                (m/60) + ":" + (m%60).toString().padStart(2,'0') + " " + row.cause
        }.joinToString("\n")
    }
}
