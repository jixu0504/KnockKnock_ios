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
        ARRIVED("停留",30,listOf("到了","刚到","抵达","来到","到达","走进","回到","回家了"));
        val sensitive get() = this == INTIMATE || this == HUG
    }
    data class Scene(val kind:Kind,val place:String,val at:Long,val shared:Boolean,val bookingPlace:String="",val replyId:Long=0,val endedOnly:Boolean=false) {
        val until get()=at+kind.minutes*MIN
        val label get()=listOf(place,kind.label).filter(String::isNotEmpty).joinToString(" · ")
        fun evidence() = (if(shared) "双方在场" else "仅角色自身") + "（" + label + "）"
    }

    private val rooms=listOf("卧室","客厅","厨房","浴室","宿舍","家里","家中","公寓","办公室","训练场","健身房","图书馆","商场","餐厅","拉面店","咖啡店","咖啡馆","电影院","公园","便利店","车里","车内","汽车里","出租车里","车上","街上")
    private val uncertain=Regex("明天|昨天|上次|下次|待会|等会|一会儿|要不要|如果|打算|计划|约好|准备去|想去|想要|想和|想看|想吃|想睡|想亲|想抱|希望|想一起|要去|快到|还在路上去|假装|要是|说过|约在|不想|不打算|不吃|不看|不去|没去|没到|没睡|没吃|没看|还要|打算|计划|将要|可以|一起去|去不去|还没|没有|没在|别去|不在|不想|假如|曾经|回忆|[?？吗]|[「」“”]|\\d点")
    private val happening=Regex("正在|现在|正坐下|刚到|此刻|这会儿|我在|我和你在|我跟你在|我们在|咱俩在|两人在|两个人在|在家|在客厅|在卧室|在餐厅|带你来|带你到|跟着你|正坐在|我正|正在|我俩在|咱们在|已经|到了|抵达|走进|回到|睡着|入睡|抱住|吻住|出发|正和|正跟|正陪|正忙着|正吃|正看|正坐")
    private val coPresence = Regex("我(?:正|就|一直)?(?:跟着你|跟上你|走在你身[边旁]|在你身[边旁]|在你旁边)|(?:我和你|我跟你|我俩|咱俩|咱们|我们)(?:都)?(?:到了|到达|抵达|走到|坐在|站在|走在)")
    private val observedPosition=Regex("走在|坐在|站在|待在|躺在|靠在|停在|身处|沿着")
    // 主语不是角色本人：第二/第三人称作主语时不得记为角色活动。
    // 前缀排除「和/跟/陪/带/着/与/同/我」，避免把「我和你在客厅」误判成他人主语。
    private val otherSubject=Regex("(^|[^和跟陪带着与同我])(你|他|她|他们|她们)[^，。,.]{0,6}(正|现在|已经)?在")
    private val joint=Regex("我们|我俩|咱俩|咱们|一起|两人|两个人|和你|跟你|陪你|带你|跟着你|抱住你|亲吻你")
    private val confirmedResponse=Regex("^(嗯|好|好啊|好呀|行|可以|没问题|当然|对|是啊|收到|我陪你|我在你旁边|这就来|走吧|一起吧)")
    // 隐含转场：更多「做完了」的写法（原先只认 8 种，漏掉大量「洗完/逛完/忙完」）。
    private val ended=Regex("吃完|看完|睡醒|醒来|结束了|离开了|不再|停下了|起床了|分开了|松开了|洗完|逛完|喝完|玩完|跑完|读完|做完|工作完|打完|聊完|买完|散完|锻炼完|训练完|学完|上完班|开完会|忙完|忙完了|完事了|搞定|收工|下课|散场")
    // 「马上吃完」「准备离开」承诺的是下一步，不能结束当前活动。
    private val pendingEnd=Regex("(?:快(?:要|就)?|马上(?:就要|要|就)?|即将|将要|正要|准备(?:要)?|还差[^，。；]{1,12}?就)(?:${ended.pattern})")
    // 复杂否定与转折：只取「有效」语句判断活动，避免「不是A，而是B」取到被否定的一方。
    private val negated=Regex("不是|并非|并不是|并没有|算不上|称不上|谈不上|没有在|没在|不再|没再|哪在|谁在")
    private val contrast=Regex("而是|改成|改成了|换成|换成了|结果|后来|最后|其实|实际上|不过|但是")
    private val clauseSplit=Regex("[，。；！？,.;!?\\n]")
    private fun kind(s:String)=Kind.entries.firstOrNull { k-> k.terms.any { it in s } }
    private val hardSentence = Regex("[^。！？!?；;\\n]+[。！？!?；;]?")
    private val conditional = Regex("如果|假如|假设|要是|倘若|只要|等到|假装")
    private val scheduled = Regex("午后|稍后|等下|待会儿|等一会|接下来|之后|以后|原本|曾经|会去|随后去|再去|考虑(?:要不要|去|和你去)|琢磨去|(?:今天|这会儿)?(?:晚些|晚点|今晚).*(?:去|到)|(?:现在|这就)(?:一起|和你|跟你)?去|(?:去|到).{1,18}吧$|(?:接着|继续)?(?:往前)?(?:走|逛)吧$")
    private val laterTime = Regex("""(?:凌晨|早上|上午|中午|下午|傍晚|晚上|今晚)?(?:[零〇一二两三四五六七八九十]{1,3}点(?:半|[一二三四五六七八九十]{1,3}分)?|[0-9]{1,2}[:：][0-5][0-9])(?:钟)?(?:再|要|会|一起|我|我们|就|得|先){0,5}(?:去|到|见|出发|回)""")
    private val deniesPlace = Regex("没在|没有在|不在|没到|没有到|未到|没去|没有去|不曾到")
    private val alone = Regex("我自己|我一个人|我独自|独自一人|只有我")
    private val fullQuotation = Regex("[「『“][^」』”]*[」』”]")
    private val quoted = Regex("[「」『』“”\"‘’]")
    private val explicitArrival = Regex("^(?:现在)?(?:我们|我俩|咱俩|咱们|我和你|我跟你)(?:现在|已经)?到[^，。]{1,30}了$")
    private val strictAffirmation = Regex("^(对|是啊|是的|确实|嗯|嗯嗯)([，。,.！!]|$)")
    private val nonConfirmation = Regex("不过|但是|不是|没有|可能|也许|恐怕|改天|不行|不去|不想|不吃|不看|不愿意|没空|算了|取消")

    private fun currentEvidence(text:String):Boolean = happening.containsMatchIn(text) ||
        explicitArrival.matches(text) || (observedPosition.containsMatchIn(text) && place(text).isNotBlank())

    private val departure = Regex("离开了|分开了|散场")
    private val genericCompletion = Regex("结束了|停下了|完事了|搞定")
    private val completionKinds = mapOf(
        Kind.MEAL to Regex("吃完"),
        Kind.COFFEE to Regex("喝完"),
        Kind.SLEEP to Regex("睡醒|醒来|起床了"),
        Kind.TV to Regex("看完(?!电影|影片|录像)"),
        Kind.MOVIE to Regex("看完(?!电视|剧|综艺)"),
        Kind.GAME to Regex("玩完|打完(?:游戏|电玩)"),
        Kind.COOK to Regex("做完(?:饭|菜)"),
        Kind.WASH to Regex("洗完"),
        Kind.SHOP to Regex("逛完|买完"),
        Kind.WALK to Regex("散完步"),
        Kind.TRAIN to Regex("跑完|锻炼完|训练完"),
        Kind.WORK to Regex("工作完|上完班|开完会|收工"),
        Kind.READ to Regex("读完|学完|下课"),
        Kind.TALK to Regex("聊完"),
        Kind.HUG to Regex("松开了"),
    )

    private fun matchesCurrentEnding(text:String, scene:Scene, requireJoint:Boolean):Boolean =
        text.split(clauseSplit).any { clause ->
            if(requireJoint && !joint.containsMatchIn(clause)) return@any false
            if(departure.containsMatchIn(clause)){
                val venue=place(clause)
                return@any venue.isBlank() || scene.place.isBlank() || NewEridu.compatible(venue,scene.place)
            }
            val namedActivity = kind(clause)
            if(namedActivity!=null && namedActivity!=scene.kind) return@any false
            completionKinds[scene.kind]?.containsMatchIn(clause)==true ||
                (namedActivity==scene.kind && genericCompletion.containsMatchIn(clause)) ||
                (clause.startsWith("不再") && namedActivity==scene.kind)
        }

    /** Hard punctuation keeps questions and hypotheticals from lending evidence to another sentence. */
    private fun focus(s:String):String {
        // Do not split quoted speech on punctuation and accidentally treat it as narration.
        val safe=s.replace(fullQuotation,"")
        if(quoted.containsMatchIn(safe)) return ""
        val sentences=hardSentence.findAll(safe).mapNotNull { match ->
            val sentence=match.value.trim()
            if(sentence.isEmpty() || sentence.last() in "？?" ||
                sentence.contains('吗')) return@mapNotNull null
            val cleaned=sentence.trimEnd('。','！','!','；',';')
            val lastContrast=contrast.findAll(cleaned).lastOrNull()
            val branch=lastContrast?.let { cleaned.substring(it.range.last+1) } ?: cleaned
            if(conditional.containsMatchIn(branch)) return@mapNotNull null
            val clauses=branch.split(clauseSplit).map(String::trim).filter { clause ->
                clause.isNotBlank() && (!negated.containsMatchIn(clause) || clause.startsWith("不再")) &&
                    (!uncertain.containsMatchIn(clause) || clause=="可以") &&
                    !scheduled.containsMatchIn(clause) && !laterTime.containsMatchIn(clause) && !pendingEnd.containsMatchIn(clause) &&
                    (!otherSubject.containsMatchIn(clause) || coPresence.containsMatchIn(clause))
            }
            clauses.joinToString("，").takeIf(String::isNotBlank)
        }.toList()
        return sentences.lastOrNull { text ->
            currentEvidence(text) || coPresence.containsMatchIn(text) || ended.containsMatchIn(text)
        } ?: sentences.lastOrNull().orEmpty()
    }

    private fun place(s:String):String {
        // 外环是可直接观察的地区，不据此推断任何尚未提及的城镇或店铺。
        val areas=NewEridu.matches(s)
        val area=areas.singleOrNull() ?: "外环".takeIf { it in s }
        if(areas.size>1 || ("外环" in s && areas.any { it!="野火镇" })) return ""
        val specific=NewEridu.destination(s)
        if(specific!=null && (" · " in specific || area==null)) return specific
        if(area!=null && specific==area) return area
        val room=rooms.firstOrNull { it in s }
        return when {
            area!=null && room!=null -> "$area · $room"
            area!=null -> area
            "回家了" in s -> "家里"
            else -> room.orEmpty()
        }
    }
    // Fulfilment requires the reply to put both participants at the venue in this turn.
    // Status text may still use metadata or inherit a previous venue.
    private val atVenue=Regex("^(?:现在)?(?:我们|我俩|咱俩|咱们|我和你|我跟你)(?:现在|已经)?(?:正在|正坐在|在|到了|抵达了?|到达了?|来到|走进了?|回到)")
    private val bookingTimeQualifier=Regex("午后|稍后|一会|随后|接下来|之后|以后|等到|原本|刚才|刚刚|曾|再去|想|准备|将|会去|打算")
    private fun bookingPlace(reply:String):String =
        reply.split(clauseSplit).map { it.trim() }.filter { clause ->
            (atVenue.containsMatchIn(clause) || explicitArrival.matches(clause)) && !uncertain.containsMatchIn(clause) &&
                !negated.containsMatchIn(clause) && !bookingTimeQualifier.containsMatchIn(clause)
        }.map(::place).filter(String::isNotBlank).distinct().singleOrNull().orEmpty()

    private fun compatible(k:Kind,p:String):Boolean = when {
        // A named destination is not the current location while travelling.
        k==Kind.TRAVEL -> p in setOf("车里","车上")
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
            // Returning to offline chat must establish a new location after any online turn.
            if(m.mode=="online" && prior?.shared==true) prior=null
            if(m.isMe){ user=m;continue }
            val u=user ?: continue
            user=null
            if(m.timestamp-u.timestamp !in 0..30*MIN) continue
            val rawReply=visible(m).trimEnd()
            val reply=focus(rawReply)
            val fb=focus(visible(u))
            val lastEnd=ended.findAll(reply).lastOrNull()
            val fa=if(lastEnd==null) reply else reply.substring(lastEnd.range.last+1).trimStart('，')
            val together=m.mode=="offline" && u.mode=="offline"
            // An explicit offline ending may be stated by the user and corroborated
            // by the role. A question, proposal or disputed ending is not evidence.
            val active=prior?.takeIf { m.timestamp<it.until }
            val clearReply =
                !nonConfirmation.containsMatchIn(rawReply) && !uncertain.containsMatchIn(rawReply) &&
                !scheduled.containsMatchIn(rawReply) && !laterTime.containsMatchIn(rawReply) &&
                !conditional.containsMatchIn(rawReply)
            val validEndReply=lastEnd!=null && active!=null && (!active.shared || together) &&
                matchesCurrentEnding(reply,active,false) && clearReply
            val confirmsEnd=lastEnd==null && together && active?.shared==true &&
                matchesCurrentEnding(fb,active,true) && strictAffirmation.containsMatchIn(rawReply) && clearReply
            if(validEndReply || confirmsEnd){
                prior=null
                scenes.add(Scene(Kind.TALK,"",m.timestamp,false,replyId=m.id,endedOnly=true))
            }
            if(fa.isBlank()) continue
            val direct=currentEvidence(fa)
            // An ended clause can contain both a current-time marker and the old venue.
            // It is not arrival evidence, even if the role affirms it.
            val userNow=together && !ended.containsMatchIn(fb) &&
                currentEvidence(fb)
            val metadata=kind(m.activity)
            val fromUser=if(userNow) kind(fb) ?: Kind.ARRIVED.takeIf { place(fb).isNotBlank() } else null
            val fromReply=kind(fa)
            // Presence can be confirmed without repeating the place or activity.
            val presentWithUser = userNow && joint.containsMatchIn(fb) &&
                coPresence.containsMatchIn(fa) && !conditional.containsMatchIn(rawReply) &&
                !nonConfirmation.containsMatchIn(rawReply) && !deniesPlace.containsMatchIn(rawReply)
            val confirmsShared=userNow && joint.containsMatchIn(fb) &&
                !nonConfirmation.containsMatchIn(rawReply) && !uncertain.containsMatchIn(rawReply) &&
                !scheduled.containsMatchIn(rawReply) && !laterTime.containsMatchIn(rawReply) &&
                !conditional.containsMatchIn(rawReply) &&
                confirmedResponse.containsMatchIn(fa) &&
                (fromUser!=Kind.ARRIVED || strictAffirmation.containsMatchIn(rawReply))
            val action=when {
                direct && fromReply!=null -> fromReply
                // An explicit current location takes priority over an earlier activity in the turn.
                direct && place(fa).isNotBlank() -> Kind.ARRIVED
                // An affirmative reply can corroborate current offline activity, never metadata alone.
                (confirmsShared || presentWithUser) && fromUser!=null && !fromUser.sensitive && fromReply==null -> fromUser
                else -> continue
            }
            val replyPlace=place(fa)
            val userPlace=if(userNow && joint.containsMatchIn(fb)) place(fb) else ""
            // Keep explicitly denied places out of inherited scene context.
            val deniedPlaces by lazy {
                rawReply.split(clauseSplit).filter(deniesPlace::containsMatchIn)
                    .map(::place).filter(String::isNotBlank)
            }
            fun denied(place: String) = place.isNotBlank() && deniedPlaces.any { NewEridu.compatible(it,place) }
            val conflictingPlaces=userPlace.isNotBlank() &&
                (denied(userPlace) || (replyPlace.isNotBlank() && !NewEridu.compatible(replyPlace,userPlace)))
            val roleSaysJoint = joint.containsMatchIn(fa) || presentWithUser
            // "We're doing A" doesn't confirm that the user's present for B when
            // the role only describes its own activity.
            val conflictingActivity = !roleSaysJoint && fromUser != null && fromUser != Kind.ARRIVED &&
                fromReply != null && fromUser != fromReply
            val shared=together && !conflictingPlaces && !conflictingActivity && !alone.containsMatchIn(fa) &&
                (userNow || roleSaysJoint) && (roleSaysJoint || joint.containsMatchIn(fb))
            if(action.sensitive && !shared) continue
            if(!together && joint.containsMatchIn(fa) && action !in listOf(Kind.TV,Kind.GAME,Kind.TALK)) continue
            val confirmed=when {
                !shared || userPlace.isBlank() -> replyPlace
                replyPlace.isBlank() || userPlace.length>replyPlace.length -> userPlace
                else -> replyPlace
            }
            val prev=prior?.takeIf { m.timestamp < it.until && it.kind!=Kind.TRAVEL && it.shared==shared }
            val location=confirmed.ifEmpty {
                val candidate=if(metadata==action) place(m.location) else ""
                // Metadata must not bring back a location excluded by the spoken scene evidence.
                candidate.takeIf { it.isNotBlank() && rawReply.split(clauseSplit).none { clause ->
                    val mentioned=place(clause)
                    mentioned.isNotBlank() && NewEridu.compatible(mentioned,it)
                } }.orEmpty()
            }
                .ifEmpty { if(action==Kind.ARRIVED) "" else prev?.place.orEmpty().takeUnless(::denied).orEmpty() }
            val explicitBookingPlace=if(shared && !action.sensitive) bookingPlace(fa) else ""
            val scene=Scene(action,location.takeIf { compatible(action,it) }.orEmpty(),m.timestamp,shared,
                explicitBookingPlace.takeIf { compatible(action,it) }.orEmpty(),m.id)
            prior=scene
            scenes+=scene
        }
        return scenes
    }
    fun current(messages:List<ChatMessage>,session:String,now:Long):Scene? {
        val scene=timeline(messages,session,now).lastOrNull() ?: return null
        if(scene.endedOnly || now>=scene.until || messages.any { it.sessionId==session && it.timestamp>scene.at &&
            (scene.kind==Kind.SLEEP || (scene.shared && it.mode=="online") ||
                (scene.kind.sensitive && it.mode!="offline")) }) return null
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
        val day = NewEriduAgenda(db).day(now)
        val slots = degrade {
            listOfNotNull(IndependentLife(db).peek(id, day, now), IndependentLife(db, true).peek(id, day, now))
        }.orEmpty()
        val running = slots.firstOrNull { it.phase == IndependentLife.Phase.RUNNING }
        if (running != null) return running.headerLabel() to running.end
        val next = slots.filter { it.phase == IndependentLife.Phase.PLANNED }.minByOrNull { it.start }
        if (next != null) {
            val minutes = (next.start - day) / 60000L
            val time = (minutes / 60).toString().padStart(2, '0') + ":" +
                (minutes % 60).toString().padStart(2, '0')
            return "计划 $time · ${next.headerLabel()}" to next.start
        }
        val recent = degrade { ConversationActivity.timeline(rows, session, now).lastOrNull() }
        if (recent != null && !recent.kind.sensitive && recent.kind != ConversationActivity.Kind.TALK &&
            now >= recent.until && now - recent.until < 2 * 3600000L) {
            return "近期：${recent.label}" to (recent.until + 2 * 3600000L)
        }
        return "暂无近况" to 0L
    }

    private fun IndependentLife.Slot.headerLabel(): String {
        val action=when(activity) {
            IndependentLife.Activity.REST -> "休息"
            IndependentLife.Activity.NOTICE -> "观察周围"
            IndependentLife.Activity.SORT -> "整理物品"
            IndependentLife.Activity.PRACTICE -> "练习基本功"
            IndependentLife.Activity.NOTE -> "写随笔"
            IndependentLife.Activity.STRETCH -> "舒展身体"
        }
        return listOf(place, action).filter(String::isNotBlank).joinToString(" · ")
    }
}
