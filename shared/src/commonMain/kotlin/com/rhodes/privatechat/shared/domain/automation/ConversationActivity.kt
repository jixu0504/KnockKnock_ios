package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.ChatMessage
import kotlinx.serialization.json.*

/** Rebuild from visible turns so deleted messages do not leave a parallel location history. */
internal object ConversationActivity {
    private const val MIN = 60000L
    enum class Kind(val label:String, val minutes:Int, val terms:List<String>) {
        INTIMATE("亲密时光",30,listOf("亲密接触","亲热","亲吻","接吻","拥吻","做爱","性生活","亲密行为","亲密活动","缠绵","吻住","亲密相处")),
        HUG("拥抱",10,listOf("抱着你","拥抱","抱住","相拥","依偎","搂着")),
        SLEEP("睡觉",420,listOf("睡着","睡觉","睡眠","入睡","熟睡","午睡")),
        MEAL("吃饭",45,listOf("吃饭","吃早餐","吃午饭","吃晚饭","用餐","吃面","吃拉面","吃火锅","吃东西","吃宵夜","吃早饭","吃午餐","吃晚餐","吃夜宵","吃着饭")),
        COFFEE("喝咖啡",35,listOf("喝咖啡","喝茶","喝奶茶","喝饮料")),
        TV("看电视",90,listOf("看电视","追剧","看剧","看综艺")),
        MOVIE("看电影",120,listOf("看电影","看影片","看录像")),
        GAME("玩游戏",60,listOf("玩游戏","打游戏","打电玩","玩街机")),
        COOK("做饭",45,listOf("做饭","做菜","下厨","准备晚饭")),
        WASH("洗漱",20,listOf("洗漱","洗澡","淋浴","泡澡")),
        SHOP("逛街",60,listOf("购物","逛街","逛商店","买东西","逛超市")),
        WALK("散步",40,listOf("散步","遛弯","闲逛")),
        TRAVEL("路上",30,listOf("赶路","开车","坐车","乘车","前往","出发","在路上")),
        TRAIN("训练",60,listOf("训练","锻炼","练习","跑步","健身")),
        WORK("工作",90,listOf("工作","值班","巡逻","上班","执行委托","出勤","维修")),
        READ("阅读",50,listOf("读书","看书","学习","写作业")),
        REST("休息",40,listOf("休息","发呆","放松")),
        TALK("聊天",15,listOf("聊天","谈心","闲聊")),
        ARRIVED("停留",30,listOf("到了","抵达","来到","到达","走进","回到","回家了"));
        val sensitive get() = this == INTIMATE || this == HUG
    }
    data class Scene(val kind:Kind,val place:String,val at:Long,val shared:Boolean,val bookingPlace:String="") {
        val until get()=at+kind.minutes*MIN
        val label get()=listOf(place,kind.label).filter(String::isNotEmpty).joinToString(" · ")
        fun evidence() = (if(shared) "双方在场" else "仅角色自身") + "（" + label + "）"
    }

    private val rooms=listOf("卧室","客厅","厨房","浴室","宿舍","家里","家中","公寓","办公室","训练场","健身房","图书馆","商场","餐厅","拉面店","咖啡店","咖啡馆","电影院","公园","便利店","车里","车内","汽车里","出租车里","车上","街上")
    private val uncertain=Regex("明天|昨天|上次|下次|待会|等会|一会儿|要不要|如果|打算|计划|约好|准备去|想去|想要|想和|想看|想吃|想睡|想亲|想抱|希望|想一起|要去|快到|还在路上去|假装|要是|说过|约在|不想|不打算|不吃|不看|不去|没去|没到|没睡|没吃|没看|还要|打算|计划|将要|可以|一起去|去不去|还没|没有|没在|别去|不在|不想|假如|曾经|回忆|[?？吗]|[「」“”]|\\d点")
    private val happening=Regex("正在|现在|我在|我们在|在家|在客厅|在卧室|在餐厅|带你来|带你到|跟着你|正坐在|我正|正在|我俩在|咱们在|已经|到了|抵达|走进|回到|睡着|入睡|抱住|吻住|出发|正和|正跟|正陪|正忙着|正吃|正看|正坐")
    // 主语不是角色本人：第二/第三人称作主语时不得记为角色活动。
    // 前缀排除「和/跟/陪/带/着/与/同/我」，避免把「我和你在客厅」误判成他人主语。
    private val otherSubject=Regex("(^|[^和跟陪带着与同我])(你|他|她|他们|她们)[^，。,.]{0,6}(正|现在|已经)?在")
    private val joint=Regex("我们|我俩|咱俩|咱们|一起|两人|和你|跟你|陪你|带你|跟着你|抱住你|亲吻你")
    private val confirmedResponse=Regex("^(嗯|好|好啊|好呀|行|可以|没问题|当然|对|是啊|收到|我陪你|我在你旁边|这就来|走吧|一起吧)")
    private val declinedResponse=Regex("不行|不去|不想|不吃|不看|不愿意|没空|拒绝|算了|改天|别去了|取消")
    // 隐含转场：更多「做完了」的写法（原先只认 8 种，漏掉大量「洗完/逛完/忙完」）。
    private val ended=Regex("吃完|看完|睡醒|醒来|结束了|离开了|不再|停下了|起床了|分开了|松开了|洗完|逛完|喝完|玩完|跑完|读完|做完|工作完|打完|聊完|买完|散完|锻炼完|训练完|学完|上完班|开完会|忙完|忙完了|完事了|搞定|收工|下课|散场")
    // 复杂否定与转折：只取「有效」语句判断活动，避免「不是A，而是B」取到被否定的一方。
    private val negated=Regex("不是|并非|并不是|并没有|算不上|称不上|谈不上|没有在|没在|不再|没再|哪在|谁在")
    private val contrast=Regex("而是|改成|改成了|换成|换成了|结果|后来|最后|其实|实际上|不过|但是")
    private val clauseSplit=Regex("[，。；！？,.;!?\\n]")
    private fun kind(s:String)=Kind.entries.firstOrNull { k-> k.terms.any { it in s } }
    /**
     * 取「有效语句」：先截到最后一个转折词之后，再逐句剔除被否定的分句。
     * 例：「本来打算去看电影，结果我们在吃饭」→「我们在吃饭」；
     *     「我不是在看电视，我在看书」→「我在看书」。
     */
    private fun focus(s:String):String {
        if(s.isBlank()) return ""
        val c=contrast.findAll(s).lastOrNull()
        val t=if(c==null) s else s.substring(c.range.last+1)
        if(t.isBlank()) return ""
        val kept=t.split(clauseSplit).filter { it.isNotBlank() && !negated.containsMatchIn(it) }
        return kept.joinToString("，")
    }
    // An unrelated trailing question should not erase an explicit statement.
    // Keep the question mark if there is no separate declarative sentence.
    private fun statementBeforeQuestion(text:String):String {
        if (!text.endsWith("？") && !text.endsWith("?")) return text
        val boundary=text.lastIndexOf('。')
        if (boundary < 0 || text.any { it in "“”「」" }) return text
        val question=text.substring(boundary+1)
        return if (happening.containsMatchIn(question) || ended.containsMatchIn(question)) text
            else text.substring(0,boundary)
    }
    private fun place(s:String):String {
        val area=NewEridu.matches(s).singleOrNull()
        val specific=NewEridu.destination(s)
        if(specific!=null && (" · " in specific || area==null)) return specific
        if(area!=null && specific==area) return area
        val room=rooms.firstOrNull { it in s }
        return when {
            area!=null && room!=null -> "$area·$room"
            area!=null -> area
            "回家了" in s -> "家里"
            else -> room.orEmpty()
        }
    }
    // Fulfilment requires the reply to put both participants at the venue in this turn.
    // Status text may still use metadata or inherit a previous venue.
    private val atVenue=Regex("^(?:我们|我俩|咱俩|咱们|我和你|我跟你)(?:现在|已经)?(?:正在|正坐在|在|到了|抵达了?|到达了?|来到|走进了?|回到)")
    private val bookingTimeQualifier=Regex("午后|稍后|一会|随后|接下来|之后|以后|等到|原本|刚才|刚刚|曾|再去|想|准备|将|会去|打算")
    private fun bookingPlace(reply:String):String =
        reply.split(clauseSplit).map { it.trim() }.filter { clause ->
            atVenue.containsMatchIn(clause) && !uncertain.containsMatchIn(clause) &&
                !negated.containsMatchIn(clause) && !bookingTimeQualifier.containsMatchIn(clause)
        }.map(::place).filter(String::isNotBlank).distinct().singleOrNull().orEmpty()

    private fun compatible(k:Kind,p:String):Boolean = when {
        k==Kind.TRAVEL -> false
        p.endsWith("浴室") -> k==Kind.WASH || k==Kind.ARRIVED
        p.endsWith("厨房") -> k in listOf(Kind.COOK,Kind.MEAL,Kind.ARRIVED)
        k==Kind.SLEEP || k==Kind.INTIMATE -> listOf("卧室","家里","家中","宿舍","公寓","客厅").any { p.endsWith(it) }
        k==Kind.WASH -> p in listOf("家里","家中","宿舍","公寓")
        p.endsWith("电影院") -> k in listOf(Kind.MOVIE,Kind.ARRIVED,Kind.TALK)
        p.endsWith("训练场") -> k in listOf(Kind.TRAIN,Kind.WORK,Kind.ARRIVED)
        p.contains("拉面店") || p.endsWith("餐厅") || p.endsWith("火锅店") -> k in listOf(Kind.MEAL,Kind.COOK,Kind.TALK,Kind.ARRIVED)
        p.contains("电玩店") -> k in listOf(Kind.GAME,Kind.SHOP,Kind.TALK,Kind.ARRIVED)
        p.contains("电影院") -> k in listOf(Kind.MOVIE,Kind.TALK,Kind.ARRIVED)
        p.contains("音像店") || p.contains("录像店") -> k in listOf(Kind.SHOP,Kind.MOVIE,Kind.TALK,Kind.ARRIVED)
        p.contains("咖啡") -> k in listOf(Kind.COFFEE,Kind.MEAL,Kind.TALK,Kind.ARRIVED)
        p.contains("改装店") -> k in listOf(Kind.WORK,Kind.SHOP,Kind.TALK,Kind.ARRIVED)
        p.contains("杂货店") || p.contains("玩具店") || p.contains("设计工作室") -> k in listOf(Kind.SHOP,Kind.WORK,Kind.TALK,Kind.ARRIVED)
        p.contains("德丰大押") || p.contains("不掩小铺") -> k in listOf(Kind.SHOP,Kind.TALK,Kind.ARRIVED)
        p.contains("饮茶仙") -> k in listOf(Kind.COFFEE,Kind.MEAL,Kind.TALK,Kind.ARRIVED)
        p.contains("COFF CAFE") -> k in listOf(Kind.COFFEE,Kind.MEAL,Kind.TALK,Kind.ARRIVED)
        p=="车里" || p=="车上" -> k in listOf(Kind.TRAVEL,Kind.TALK,Kind.REST,Kind.ARRIVED)
        else -> true
    }
    private fun visible(m:ChatMessage):String {
        if(m.type=="text") return m.content.take(600)
        if(m.type!="ai_json" || m.content.length>32768) return ""
        return runCatching {
            val obj=Json.parseToJsonElement(m.content).jsonObject
            obj["segments"]?.jsonArray?.mapNotNull {
                val o=it.jsonObject
                if(o["recalled"]?.jsonPrimitive?.contentOrNull != "true" &&
                    o["type"]?.jsonPrimitive?.content in listOf("dialogue","narration"))
                    o["content"]?.jsonPrimitive?.contentOrNull else null
            }?.joinToString("。") ?: obj["dialogue"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }.getOrDefault("").take(600)
    }

    fun timeline(messages:List<ChatMessage>,session:String,now:Long):List<Scene> {
        if(session.isBlank() || session.startsWith("group") || session.startsWith("tmpgroup")) return emptyList()
        val scenes=mutableListOf<Scene>()
        var prior:Scene?=null
        var user:ChatMessage?=null
        for(m in messages) {
            if(m.sessionId!=session || m.timestamp>now || m.mode=="director") continue
            if(m.isMe){ user=m;continue }
            val u=user ?: continue
            user=null
            if(m.timestamp-u.timestamp !in 0..30*MIN) continue
            val reply=statementBeforeQuestion(visible(m).trimEnd())
            val b=statementBeforeQuestion(visible(u).trimEnd())
            val lastEnd=ended.findAll(reply).lastOrNull()
            val a=if(lastEnd==null) reply else reply.substring(lastEnd.range.last+1)
            // 有效语句：剔除被否定分句、只取最后一个转折之后的描述。
            val fa=focus(a)
            val fb=focus(b)
            val together=m.mode=="offline" && u.mode=="offline"
            if(lastEnd!=null && !uncertain.containsMatchIn(reply)){
                prior=null
                scenes.add(Scene(Kind.TALK,"",m.timestamp,false))
            }
            if(fa.isBlank() || uncertain.containsMatchIn(fa) || reply.any { it == '?' || it == '？' }) continue
            val direct=happening.containsMatchIn(a) && !otherSubject.containsMatchIn(fa)
            val userDeclarative=b.none { it == '?' || it == '？' } && !uncertain.containsMatchIn(fb)
            val userNow=together && userDeclarative && happening.containsMatchIn(b)
            val metadata=kind(m.activity)
            val fromUser=if(userNow) kind(fb) else null
            val fromReply=kind(fa)
            val action=when {
                userNow && fromUser!=null && (fromUser==fromReply || fromUser==metadata) -> fromUser
                // 线下共同活动可由用户说清楚、角色简短确认，不要求角色重复活动词。
                userNow && fromUser!=null && fromReply==null && confirmedResponse.containsMatchIn(fa) &&
                    !declinedResponse.containsMatchIn(fa) -> fromUser
                direct && fromReply!=null -> fromReply
                userNow && fromUser==Kind.ARRIVED && place(fb).isNotBlank() && place(fb)==place(m.location) -> Kind.ARRIVED
                // 隐含转场：动作已结束、当前只交代了新地点 → 记为停留，避免场景丢失。
                direct && fromReply==null && place(fa).isNotBlank() -> Kind.ARRIVED
                else -> continue
            }
            val shared=together && (userNow || joint.containsMatchIn(a)) &&
                (joint.containsMatchIn(a) || joint.containsMatchIn(b) && userDeclarative)
            if(action.sensitive && !shared) continue
            if(!together && joint.containsMatchIn(a) && action !in listOf(Kind.TV,Kind.GAME,Kind.TALK)) continue
            val replyPlace=place(fa)
            val userPlace=if(userNow && shared) place(fb) else ""
            val confirmed=when {
                replyPlace.isBlank() -> userPlace
                userPlace.isBlank() -> replyPlace
                NewEridu.compatible(replyPlace,userPlace) -> if(userPlace.length>replyPlace.length) userPlace else replyPlace
                else -> replyPlace
            }
            val prev=prior?.takeIf { m.timestamp < it.until && it.kind!=Kind.TRAVEL }
            val location=confirmed.ifEmpty { if(metadata==action) place(m.location) else "" }
                .ifEmpty { if(action==Kind.ARRIVED) "" else prev?.place.orEmpty() }
            val explicitBookingPlace=if(shared && !action.sensitive) bookingPlace(a) else ""
            val scene=Scene(action,location.takeIf { compatible(action,it) }.orEmpty(),m.timestamp,shared,
                explicitBookingPlace.takeIf { compatible(action,it) }.orEmpty())
            prior=scene
            scenes+=scene
        }
        return scenes
    }
    fun current(messages:List<ChatMessage>,session:String,now:Long):Scene? {
        val scene=timeline(messages,session,now).lastOrNull() ?: return null
        if(now>=scene.until || messages.any { it.sessionId==session && it.timestamp>scene.at &&
            (scene.kind==Kind.SLEEP || (scene.kind.sensitive && it.mode!="offline")) }) return null
        return scene
    }
    fun facts(messages:List<ChatMessage>,session:String,now:Long):String =
        timeline(messages,session,now).filterNot { it.kind.sensitive || it.kind==Kind.TALK }
            .map { it.evidence() }.distinct().takeLast(6).joinToString("；")
}

internal class ActivityReader(private val db:com.rhodes.privatechat.shared.db.RhodesDatabase) {
    fun window(session:String,from:Long,until:Long,limit:Long=32L):List<ChatMessage> =
        db.chatMessagesQueries.activityWindow(session,from,until,limit) {
            id,sid,_,_,content,type,mode,_,activity,location,_,_,_,stamp,me ->
            ChatMessage(id,sid,senderName="",content=content,type=type,mode=mode,
                activity=activity,location=location,timestamp=stamp,isMe=me!=0L)
        }.executeAsList().asReversed()

    fun current(session:String,id:String,now:Long,restart:Long):ConversationActivity.Scene? {
        val chat=db.chatSessionsQueries.getSession(session).executeAsOneOrNull() ?: return null
        if(chat.members.isNotBlank() || chat.operatorId!=id) return null
        return ConversationActivity.current(window(session,maxOf(restart,now-8*3600000L),now+1),session,now)
    }

    // Only a boolean leaves the original conversation. An overlapping solo plan cannot be credited.
    fun occupied(id:String,at:Long):Boolean {
        val from=at-8*3600000L
        val until=at+1
        return db.chatMessagesQueries.activitySessions(id,from,until).executeAsList().any { session ->
            ConversationActivity.current(window(session,from,until),session,at)!=null
        }
    }

    // The header is a read-only status line. A missing or broken source must degrade to a neutral status
    // instead of nullifying the whole row, otherwise the title bar silently loses its activity line.
    private inline fun <T> degrade(block: () -> T): T? =
        try { block() } catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e }
        catch (_: Exception) { null }

    fun header(session:String,now:Long,restart:Long):Pair<String,Long>? {
        val chat=degrade { db.chatSessionsQueries.getSession(session).executeAsOneOrNull() } ?: return null
        if(chat.members.isNotBlank() || session.startsWith("group") || session.startsWith("tmpgroup")) return null
        val id=chat.operatorId
        val rows = degrade { window(session, maxOf(restart, now - 8 * 3600000L), now + 1) }.orEmpty()
        val scene = degrade { ConversationActivity.current(rows, session, now) }
        if(scene!=null) return scene.label to scene.until
        val slots=degrade {
            val day=NewEriduAgenda(db).day(now)
            listOfNotNull(IndependentLife(db).peek(id,day,now),IndependentLife(db,true).peek(id,day,now))
        } ?: emptyList()
        val running=slots.firstOrNull { it.phase==IndependentLife.Phase.RUNNING }
        if(running!=null) {
            val action=when(running.activity) {
                IndependentLife.Activity.REST -> "休息"
                IndependentLife.Activity.NOTICE -> "观察周围"
                IndependentLife.Activity.SORT -> "整理物品"
                IndependentLife.Activity.PRACTICE -> "练习基本功"
                IndependentLife.Activity.NOTE -> "写随笔"
                IndependentLife.Activity.STRETCH -> "舒展身体"
            }
            return listOf(running.place,action).filter(String::isNotBlank).joinToString(" · ") to running.end
        }
        val next = slots.filter { it.phase == IndependentLife.Phase.PLANNED }.minByOrNull { it.start }
        if (next != null) {
            val place = next.place.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            return "稍后有个人安排$place" to next.start
        }
        val recent = degrade { ConversationActivity.timeline(rows, session, now).lastOrNull() }
        if (recent != null && !recent.kind.sensitive && recent.kind != ConversationActivity.Kind.TALK &&
            now >= recent.until && now - recent.until < 2 * 3600000L) {
            return "近期：${recent.label}" to (recent.until + 2 * 3600000L)
        }
        return "暂无近况" to 0L
    }
}
