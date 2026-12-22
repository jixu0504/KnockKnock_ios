package com.rhodes.privatechat.shared.domain.automation

import kotlinx.serialization.json.*
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository

/** Local area anchors. Aliases resolve destinations, never grant access to private lore. */
internal object NewEridu {
    val areas = linkedMapOf(
        "六分街" to listOf("录像店","Random Play","吟游唱针","电玩店","瀑汤谷-锦鲤","涡轮","金手指","COFF CAFE"),
        "光映广场" to listOf("光映电影院","治安局光映分署","煮釜","三Z设计工作室"),
        "芭莱大厦前" to listOf("芭莱大厦"),
        "斯科特哨站" to listOf("零号空洞哨站"),
        "野火镇" to listOf("野火镇","芝托邦"),
        "澄辉坪" to listOf("云岿山","随便观","饮茶仙","德丰大押","不掩小铺")
    )
    private data class Venue(val area:String,val name:String,val aliases:List<String>)
    private val venues=listOf(
        Venue("六分街","瀑汤谷-锦鲤拉面店",listOf("瀑汤谷-锦鲤拉面店","瀑汤谷-锦鲤","瀑汤谷拉面店","锦鲤拉面店","乔普师傅的拉面店")),
        Venue("六分街","Random Play 录像店",listOf("Random Play","RandomPlay","录像店Random Play","六分街录像店")),
        Venue("六分街","吟游唱针音像店",listOf("吟游唱针","吟游唱针音像店")),
        Venue("六分街","金手指电玩店",listOf("金手指电玩店","God Finger","GodFinger","六分街电玩店","电玩店金手指")),
        Venue("六分街","涡轮改装店",listOf("涡轮改装店","改装店涡轮")),
        Venue("六分街","141杂货店",listOf("141杂货店","141杂货铺","一四一杂货店")),
        Venue("六分街","COFF CAFE",listOf("COFF CAFE","Coff Cafe","CoffCafé","汀曼的咖啡店")),
        Venue("六分街","盒玩具店",listOf("盒玩具店","玩具店盒")),
        Venue("光映广场","光映电影院",listOf("光映电影院")),
        Venue("光映广场","治安局光映分署",listOf("治安局光映分署")),
        Venue("光映广场","煮釜火锅店",listOf("煮釜","煮釜火锅店")),
        Venue("光映广场","三Z设计工作室",listOf("三Z设计工作室","三Z工作室")),
        Venue("澄辉坪","饮茶仙",listOf("饮茶仙")),
        Venue("澄辉坪","德丰大押",listOf("德丰大押")),
        Venue("澄辉坪","不掩小铺",listOf("不掩小铺")),
        Venue("野火镇","芝托邦餐厅",listOf("芝托邦","芝托邦餐厅")),
        Venue("芭莱大厦前","芭莱大厦",listOf("芭莱大厦")),
        Venue("斯科特哨站","零号空洞哨站",listOf("零号空洞哨站")),
        Venue("光映广场","H.I.A. 俱乐部",listOf("H.I.A. 俱乐部","HIA俱乐部","HIA Club")),
    )
    private val genericPlaces = linkedMapOf(
        "车里" to listOf("车里","车内","汽车里","出租车里"),
        "车上" to listOf("车上","出租车上","公交车上"),
        "咖啡店" to listOf("咖啡店","咖啡馆"),
        "便利店" to listOf("便利店"),
        "餐厅" to listOf("餐厅","饭店"),
        "拉面店" to listOf("拉面店","面馆"),
        "小吃店" to listOf("小吃店","小吃摊"),
        "火锅店" to listOf("火锅店"),
        "服装店" to listOf("服装店","衣服店"),
        "杂货店" to listOf("杂货店","杂货铺"),
        "电玩店" to listOf("电玩店","游戏厅"),
        "改装店" to listOf("改装店","汽修店"),
        "音像店" to listOf("音像店"),
        "玩具店" to listOf("玩具店"),
        "设计工作室" to listOf("设计工作室"),
        "酒吧" to listOf("酒吧"),
        "电影院" to listOf("电影院"),
        "公园" to listOf("公园"),
        "地铁站" to listOf("地铁站","车站"),
        "停车场" to listOf("停车场"),
        "公寓" to listOf("公寓"),
        "家里" to listOf("家里","家中"),
    )
    fun matches(text: String):Set<String> = buildSet {
        areas.filter { (area,aliases) -> area in text || aliases.any { text.contains(it,ignoreCase=true) } }
            .keys.forEach(::add)
        venues.filter { venue -> venue.aliases.any { text.contains(it,ignoreCase=true) } }
            .map(Venue::area).forEach(::add)
    }

    fun destination(text:String):String? {
        val matches=matches(text)
        if (matches.size>1) return null
        val area=matches.singleOrNull()
        val named=venues.filter { place -> place.aliases.any { text.contains(it,ignoreCase=true) } }
            .distinctBy { it.area to it.name }
        val generics=genericPlaces.entries.asSequence()
            .flatMap { (name,aliases) -> aliases.asSequence().map { name to it } }
            .filter { (_,alias) -> text.contains(alias,ignoreCase=true) }
            .distinctBy { it.first }
            .toList()
        if (named.size>1 || generics.size>1) return null
        val venue=named.singleOrNull()
        val generic=generics.singleOrNull()
        if (venue!=null && area!=null && venue.area!=area) return null
        if (venue!=null) return "${venue.area} · ${venue.name}"
        if (generic!=null) return listOfNotNull(area,generic.first).joinToString(" · ")
        return area
    }

    fun isDestination(place:String):Boolean = place in areas ||
        venues.any { place=="${it.area} · ${it.name}" } ||
        genericPlaces.keys.any { place==it || areas.keys.any { area -> place=="$area · $it" } }

    fun compatible(first:String,second:String):Boolean = first==second ||
        first.endsWith(" · $second") || second.endsWith(" · $first") ||
        areas.keys.any { area -> (first==area && second.startsWith("$area · ")) || (second==area && first.startsWith("$area · ")) }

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
        val cancel = Regex("取消(今天|明天|后天|今晚)?(的)?(约会|约定|见面|行程|安排)|今天不见了|明天不见了|后天不见了|取消吧|取消了吧")
        val change = Regex("改到|改成|改在|换到|改约|推迟到|提前到|换成")
        val invite = Regex("一起|约你|约个|见面|碰面|等你|见吧|见$|去玩|约在|去.{1,10}吧")
    }
    fun day(now: Long) = now - (now + 480*MIN) % DAY

    fun afterReply(session: String, users: Set<Long>, reply: Long, now: Long,
                   maintainLife: Boolean = false, restart: Long = 0L): Boolean {
        if (users.size !in 1..4 || session.isBlank() || session.startsWith("group") || session.startsWith("tmpgroup")) return false
        return db.transactionWithResult {
            val chat = db.chatSessionsQueries.getSession(session).executeAsOneOrNull() ?: return@transactionWithResult false
            if (chat.members.isNotBlank() || chat.operatorId.isBlank()) return@transactionWithResult false
            val messages = db.chatMessagesQueries
            val ai = messages.getMessageById(reply).executeAsOneOrNull() ?: return@transactionWithResult false
            if (ai.sessionId != session || ai.isMe != 0L || ai.mode == "director" || ai.type !in setOf("text","ai_json") || ai.timestamp < restart || now-ai.timestamp !in 0..10*MIN) return@transactionWithResult false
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
                    it.timestamp < restart || ai.timestamp-it.timestamp !in 0..30*MIN || day(it.timestamp) != day(now) }) return@transactionWithResult false
            val scene=ActivityReader(db).current(session,chat.operatorId,now,restart)?.takeIf { it.replyId == reply }
            var changed = false
            if (maintainLife && scene != null && scene.shared && scene.kind != ConversationActivity.Kind.TALK) {
                changed = yieldSoloSlots(chat.operatorId, day(now), now, scene.at, scene.until)
            }
            if (scene!=null && scene.shared) {
                val date=day(now).toString()
                val old=events.latestOuting(chat.operatorId,date).executeAsOneOrNull()
                val at=old?.decision_id?.toLongOrNull()
                if(at!=null && (old.session_id==session || old.session_id.isBlank()) &&
                    now in (at-30*MIN) until (at+120*MIN) && old.created_at<=ai.timestamp &&
                    (old.session_id.isBlank() || reachedBookingPlace(old.cause,scene.bookingPlace))) {
                    // The actual scene now takes priority. Withdraw any remaining reminder.
                    events.insertStateEvent(CharacterStateRepository.defaultEventId(),"arrived:$session:$reply",
                        chat.operatorId,session,"life",date,"system","outing","rule","","","{}","{}",0,0,null,now)
                    return@transactionWithResult true
                }
            }
            val bookingChanged = apply(chat.operatorId,session,reply,rows.sortedBy { it.timestamp }.joinToString("，") { it.content },spoken,ai.timestamp,now)
            if (maintainLife && bookingChanged) {
                for (date in listOf(day(now), day(now)+DAY, day(now)+2*DAY)) {
                    val booking = events.latestOuting(chat.operatorId,date.toString()).executeAsOneOrNull()
                    val at = booking?.decision_id?.toLongOrNull()
                    if (at != null && booking.session_id == session && booking.created_at == now)
                        yieldSoloSlots(chat.operatorId,date,now,at,at+120*MIN)
                }
            }
            bookingChanged || changed
        }
    }

    private fun yieldSoloSlots(id: String, date: Long, now: Long, from: Long, until: Long): Boolean {
        val first = IndependentLife(db)
        val second = IndependentLife(db,true)
        val a = first.yieldTo(id,date,now,from,until,second.peek(id,date,now))
        val b = second.yieldTo(id,date,now,from,until,first.peek(id,date,now))
        return a || b
    }

    // Sessionless reservations are legacy time blocks. A chat agreement requires its
    // actual destination; a wider area does not suffice for a specific venue.
    private fun reachedBookingPlace(booked:String,actual:String):Boolean =
        NewEridu.isDestination(booked) && (actual==booked ||
            (booked in NewEridu.areas && actual.startsWith("$booked · ")) ||
            (" · " !in booked && actual.endsWith(" · $booked")))

    private fun apply(id:String, session:String, reply:Long, user:String, answer:String, sent:Long, now:Long): Boolean {
        if (user.length !in 2..240 || answer.length !in 1..500) return false
        val u = user.trim().replace(" ","").trimEnd('。','！','?','？')
        val a = answer.trim()
        val drop = cancel.containsMatchIn(u)
        val edit = change.containsMatchIn(u)
        if (!drop && !edit && !invite.containsMatchIn(u)) return false
        if ("取消" in a && !drop || "改到" in a && !edit || "不见不散" in a && drop) return false
        // 「后天」可引用已有约定或作为改约目标，不开放全新的后天邀约。
        val uCheck = if (edit || drop) u.replace("后天","") else u
        val aCheck = if (edit || drop) a.replace("后天","") else a
        if (uncertain.containsMatchIn(uCheck) || uncertain.containsMatchIn(aCheck) || a.contains('？') || a.contains('?') ||
            Regex("但是|不过|恐怕|抱歉|可惜|等一下|不方便|不可以|算了|再商量|不一定|未必|没法|改天|有事").containsMatchIn(a)) return false
        if (!agree.containsMatchIn(a) && !(drop && "取消" in a)) return false
        if (drop && edit) return false
        val today = day(now)
        fun active(d:Long) = events.latestOuting(id,d.toString()).executeAsOneOrNull()?.let { row ->
            val at = row.decision_id.toLongOrNull()
            row.session_id == session && at != null && at+120*MIN > now
        } ?: false
        fun dates(text:String) = listOf("今天" in text || "今晚" in text, "明天" in text, "后天" in text)
            .mapIndexedNotNull { offset, mentioned -> offset.takeIf { mentioned } }
        val mentioned = dates(u)
        // Follow a single outstanding booking in this conversation only.
        val activeOffsets = if (edit || drop) (0..2).filter { active(today+it*DAY) } else emptyList()
        val (src, tgt) = when {
            drop -> {
                val only = when (mentioned.size) {
                    0 -> activeOffsets.singleOrNull()
                    1 -> mentioned.single()
                    else -> null
                } ?: return false
                only to only
            }
            edit -> {
                val marker = change.find(u) ?: return false
                when (mentioned.size) {
                    0 -> {
                        val only = activeOffsets.singleOrNull() ?: return false
                        only to only
                    }
                    1 -> {
                        val offset = mentioned.single()
                        val before = dates(u.substring(0,marker.range.first))
                        val after = dates(u.substring(marker.range.last+1))
                        if (offset in before) {
                            if (offset !in activeOffsets) return false
                            offset to offset
                        } else {
                            if (offset !in after) return false
                            val source = activeOffsets.singleOrNull()
                                ?: offset.takeIf { it == 0 && it in activeOffsets }
                                ?: return false
                            source to offset
                        }
                    }
                    2 -> {
                        val source = dates(u.substring(0,marker.range.first)).singleOrNull() ?: return false
                        val target = dates(u.substring(marker.range.last+1)).singleOrNull() ?: return false
                        if (source == target) return false
                        source to target
                    }
                    else -> return false
                }
            }
            else -> {
                if (mentioned.size > 1 || 2 in mentioned) return false
                val only = mentioned.singleOrNull() ?: 0
                only to only
            }
        }
        val date = today + tgt*DAY
        val sourceDate = today + src*DAY
        val cross = src != tgt
        // 回复只能提到源日与目标日；出现第三个日期说明双方没对齐，宁可放弃记录。
        val replyDates = dates(a)
        if (replyDates.any { it != src && it != tgt } || cross && replyDates.isNotEmpty() && tgt !in replyDates) return false
        val key = "outing-chat:$id:$session:$reply"
        if (state.findEventByDedupeKey(key) != null) return false
        val old = events.latestOuting(id,sourceDate.toString()).executeAsOneOrNull()
        if (old != null && (old.created_at > sent || old.decision_id.isNotBlank() && old.session_id != session)) return false
        val prior = old?.decision_id?.toLongOrNull()
        if ((edit || drop || cross) && (prior == null || prior + 120*MIN <= now || old?.session_id != session)) return false
        if (!edit && !drop && prior != null && prior+120*MIN > now) return false
        if (cross) {
            // 目标日已有未过期约定（无论来自哪个会话）时不做跨日移动，避免静默覆盖。
            val target = events.latestOuting(id,date.toString()).executeAsOneOrNull()
            val targetAt = target?.decision_id?.toLongOrNull()
            if (target != null && (target.created_at > sent || targetAt != null && targetAt + 120*MIN > now)) return false
        }
        val areas = NewEridu.matches(user)
        if (areas.size > 1) return false
        val explicitPlace=NewEridu.destination(user)
        val place = explicitPlace ?: old?.cause?.takeIf { (edit || drop) && NewEridu.isDestination(it) } ?: return false
        val replyAreas=NewEridu.matches(answer)
        if (replyAreas.any { !NewEridu.compatible(place,it) } ||
            NewEridu.destination(answer)?.let { !NewEridu.compatible(place,it) }==true ||
            (drop && place != old?.cause)) return false
        val times = time.findAll(u).toList()
        if (Regex("点(?!一起)[一二三四五六七八九十0-9刻]|点半[0-9]").containsMatchIn(u) && !Regex("点[0-5]?[0-9]分").containsMatchIn(u)) return false
        if (times.size > 1 || (times.isEmpty() && !drop && (cross || !edit || explicitPlace==null))) return false
        val at = if (times.isEmpty()) prior ?: return false else date + (minutes(times.first()) ?: return false)*MIN
        if (drop && at != prior || !drop && at !in now..date+1320*MIN) return false
        if (time.findAll(a).any { minutes(it)?.toLong() != (at-date)/MIN }) return false
        db.transaction {
            if (cross) {
                // 先给源日写入取消墓碑，保证旧日期不再提醒、不再占位，历史记录仍可追溯。
                events.insertStateEvent(CharacterStateRepository.defaultEventId(),"$key:move",id,session,"life",sourceDate.toString(),
                    "system","outing","rule","","","{}","{}",0,0,null,now)
            }
            events.insertStateEvent(CharacterStateRepository.defaultEventId(),key,id,session,"life",date.toString(),
                "system","outing","rule",if (drop) "" else at.toString(),if (drop) "" else place,"{}","{}",0,0,null,now)
        }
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
        val labels = listOf("今天","明天","后天")
        return labels.indices.mapNotNull { i ->
            val d = day(now) + i*DAY
            val row = events.latestOuting(id,d.toString()).executeAsOneOrNull() ?: return@mapNotNull null
            val at = row.decision_id.toLongOrNull() ?: return@mapNotNull null
            if (row.session_id != session || at+120*MIN <= now || !NewEridu.isDestination(row.cause)) return@mapNotNull null
            val m = (at-d)/MIN
            "约定（仅计划，不能推断已经赴约）：" + labels[i] +
                (m/60) + ":" + (m%60).toString().padStart(2,'0') + " " + row.cause
        }.joinToString("\n")
    }
}
