package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.automation.*
import com.rhodes.privatechat.shared.model.*
import kotlin.test.*

class ConversationActivity071Test {
    private val now=1728000000000L
    private fun pair(u:String,a:String,mode:String="offline",at:Long=now) = listOf(
        ChatMessage(1,"s",senderName="u",content=u,timestamp=at-1,isMe=true,mode=mode),
        ChatMessage(2,"s",senderName="a",content="""{"segments":[{"type":"dialogue","content":"$a"}]}""",
            timestamp=at,isMe=false,mode=mode,type="ai_json"))

    @Test fun proposalsAreNotEvents() {
        for (a in listOf("好啊！","明天我们一起去六分街吃饭","我还没到餐厅","我想看电视","我们现在去吃饭吗？")) {
            assertNull(ConversationActivity.current(pair("明天去吃饭吧",a),"s",now))
        }
    }
    @Test fun unrelatedQuestionDoesNotSuppressAnExplicitActivity() {
        assertEquals(ConversationActivity.Kind.MEAL,
            ConversationActivity.current(pair("今天怎么样", "我正在吃拉面。你今天顺利吗？"), "s", now)?.kind)
        assertNull(ConversationActivity.current(pair("今天怎么样", "我正在吃拉面？"), "s", now))
        assertNull(ConversationActivity.current(pair("今天怎么样", "你说“我正在吃拉面。你今天顺利吗？”"), "s", now))
    }
    @Test fun userQuestionAndGenericAcknowledgementDoNotCreateAnActivity() {
        assertNull(ConversationActivity.current(pair("我们正在吃拉面？", "嗯。"), "s", now))
        assertEquals(ConversationActivity.Kind.MEAL,
            ConversationActivity.current(pair("我们正在吃拉面。你今天顺利吗？", "嗯。"), "s", now)?.kind)
    }
    @Test fun currentPresenceCanCorroborateAnOfflineSceneWithoutRepeatingIt() {
        val user = "我们现在在外环散步。"
        val reply = "我就在你旁边。接着往前走吧！"
        val rows = pair(user, reply)
        val scene = assertNotNull(ConversationActivity.current(rows, "s", now))
        assertEquals("外环 · 散步", scene.label)
        assertTrue(scene.shared)
        assertEquals("", scene.bookingPlace)
        assertNull(ConversationActivity.current(rows, "other", now))
        assertNull(ConversationActivity.current(pair(user, reply, "online"), "s", now))
        assertNull(ConversationActivity.current(pair("明天我们去外环散步。", reply), "s", now))
        assertNull(ConversationActivity.current(pair("我正在外环散步。", reply), "s", now))
        assertNull(ConversationActivity.current(pair(user, "如果我就在你旁边。"), "s", now))
        assertNull(ConversationActivity.current(pair(user, "我不在你旁边。"), "s", now))
        assertFalse(ConversationActivity.current(pair(user, "我就在你旁边。但我没到外环。"), "s", now)?.shared == true)
    }

    @Test fun actualSceneDoesNotBorrowAPlannedLocation() {
        val scene=assertNotNull(ConversationActivity.current(
            pair("你在做什么", "我正在吃饭，午后去瀑汤谷拉面店。你下午有空吗？"),"s",now))
        assertEquals(ConversationActivity.Kind.MEAL,scene.kind)
        assertEquals("",scene.place)
        assertEquals("",scene.bookingPlace)
        assertNull(ConversationActivity.current(pair("你在做什么","如果我们到了光映广场，就一起吃饭"),"s",now))
        assertNull(ConversationActivity.current(pair("你在做什么","我正在考虑晚点去看电视"),"s",now))
        assertNull(ConversationActivity.current(pair("你在做什么","我正在考虑去咖啡店喝咖啡"),"s",now))
        assertEquals("咖啡店 · 喝咖啡", ConversationActivity.current(
            pair("你在做什么","我正在咖啡店喝咖啡，等下去看电影"), "s", now)?.label)
    }

    @Test fun shortAffirmationCanConfirmAnOfflineArrival() {
        val user="我们到光映广场的咖啡店了"
        val scene=assertNotNull(ConversationActivity.current(pair(user,"对。"),"s",now))
        assertEquals(ConversationActivity.Kind.ARRIVED,scene.kind)
        assertEquals("光映广场 · 咖啡店",scene.place)
        assertEquals("",scene.bookingPlace)
        assertTrue(scene.shared)
        assertNull(ConversationActivity.current(pair(user,"对，不过我们没到"),"s",now))
        assertNull(ConversationActivity.current(pair(user,"对。","online"),"s",now))
        assertNull(ConversationActivity.current(pair("我们到了咖啡店？","对。"),"s",now))
        assertNull(ConversationActivity.current(pair("我到光映广场的咖啡店了","对。"),"s",now))
        val metadataOnly=pair(user,"稍后再说。").let { rows ->
            listOf(rows.first(),rows.last().copy(activity="到了",location="光映广场的咖啡店"))
        }
        assertNull(ConversationActivity.current(metadataOnly,"s",now))
    }

    @Test fun newestExplicitLocationReplacesThePreviousActivity() {
        val scene=assertNotNull(ConversationActivity.current(
            pair("接下来呢", "我们正在客厅看电视。现在我们在光映广场的咖啡店。"),"s",now))
        assertEquals(ConversationActivity.Kind.ARRIVED,scene.kind)
        assertEquals("光映广场 · 咖啡店",scene.place)
    }

    @Test fun moveAndExpiry() {
        val rows=pair("我们到了六分街","我们到了六分街，现在正在吃饭")+
            pair("我们已经回到客厅","现在我们在客厅看电视",at=now+1000)
        val scene=assertNotNull(ConversationActivity.current(rows,"s",now+1000))
        assertEquals("客厅 · 看电视",scene.label)
        assertTrue(scene.shared)
        assertNull(ConversationActivity.current(rows,"other",now+1000))
        assertNull(ConversationActivity.current(rows,"s",scene.until))
        assertTrue("六分街 · 吃饭" in ConversationActivity.facts(rows,"s",now+1000))
    }
    @Test fun sensitiveAndOnlineBoundaries() {
        val rows=pair("我们正在卧室相拥","我们正在卧室接吻")
        assertEquals("卧室 · 亲密时光",ConversationActivity.current(rows,"s",now)?.label)
        assertEquals("",ConversationActivity.facts(rows,"s",now))
        assertNull(ConversationActivity.current(pair("我想你","我们正在接吻","online"),"s",now))
        assertEquals(false,ConversationActivity.current(pair("你在干嘛","我正在家里看电视","online"),"s",now)?.shared)
        assertEquals("睡觉",ConversationActivity.current(pair("晚安","我已经在训练场睡着了"),"s",now)?.label)
    }
    @Test fun doNotReuseDepartedLocationOrRecalledMessages() {
        val rows=pair("我们已经回家","吃完饭，我们回到客厅看电视呢")
        assertEquals("客厅 · 看电视",ConversationActivity.current(rows,"s",now)?.label)
        val recalled=rows.last().copy(content="""{"segments":[{"type":"dialogue","content":"我正在卧室睡觉","recalled":true}]}""")
        assertNull(ConversationActivity.current(listOf(rows.first(),recalled),"s",now))
        assertNull(ConversationActivity.current(pair("今天怎么样","你正在看电视"),"s",now))
        assertNull(ConversationActivity.current(pair("怎么样","我还没到六分街"),"s",now))
    }

    @Test fun plannedLocationDoesNotLeakIntoCurrentActivityThroughTextOrMetadata() {
        val rows = pair("你在做什么", "我正在看电视，晚上七点去光映广场。")
        val decorated = listOf(rows.first(), rows.last().copy(activity = "看电视", location = "光映广场"))
        assertEquals("看电视", ConversationActivity.current(rows, "s", now)?.label)
        assertEquals("看电视", ConversationActivity.current(decorated, "s", now)?.label)
    }

    @Test fun separateCurrentLocationsAreNotRecordedAsShared() {
        val rows = pair("我们正在餐厅吃饭", "我正在办公室工作。")
        val scene = assertNotNull(ConversationActivity.current(rows, "s", now))
        assertEquals("办公室 · 工作", scene.label)
        assertFalse(scene.shared)
        assertFalse("双方在场" in ConversationActivity.facts(rows, "s", now))
        val alone = pair("我们正在吃饭", "我一个人正在吃拉面。")
        assertFalse(assertNotNull(ConversationActivity.current(alone, "s", now)).shared)
        val differingActivity = pair("我们正在吃饭", "我正在看电视。")
        val ownScene = assertNotNull(ConversationActivity.current(differingActivity, "s", now))
        assertEquals("看电视", ownScene.label)
        assertFalse(ownScene.shared)
        assertFalse("双方在场" in ConversationActivity.facts(differingActivity, "s", now))
    }

    @Test fun endingAnActivityDoesNotInventASubsequentChat() {
        val endedAt = now + 60000L
        val rows = pair("我们正在吃拉面", "我们正在吃拉面") +
            pair("怎么样", "刚刚吃完了。", at = endedAt)
        assertNull(ConversationActivity.current(rows, "s", endedAt))
        assertNull(ConversationActivity.current(rows, "s", endedAt + 60000L))
        assertTrue("吃饭" in ConversationActivity.facts(rows, "s", endedAt))
        val next = pair("怎么样", "吃完了，我们正在客厅聊天。", at = endedAt)
        assertEquals("客厅 · 聊天", ConversationActivity.current(next, "s", endedAt)?.label)
    }

    @Test fun roleConfirmationEndsTheUsersExplicitSharedActivity() {
        val start = pair("我们正在餐厅吃饭", "我们正在餐厅吃饭")
        val endedAt = now + 60000L
        fun after(user: String, answer: String) = start + pair(user, answer, at = endedAt)
        assertNull(ConversationActivity.current(after("我们已经吃完饭了", "嗯。"), "s", endedAt))
        assertEquals("餐厅 · 吃饭",
            ConversationActivity.current(after("我们已经吃完饭了吗？", "嗯。"), "s", endedAt)?.label)
        assertEquals("餐厅 · 吃饭",
            ConversationActivity.current(after("我们已经吃完饭了", "嗯，不过我还没吃完。"), "s", endedAt)?.label)
        assertEquals("餐厅 · 吃饭",
            ConversationActivity.current(after("我已经吃完饭了", "嗯。"), "s", endedAt)?.label)
        assertEquals("餐厅 · 吃饭",
            ConversationActivity.current(after("我们已经聊完了", "嗯。"), "s", endedAt)?.label)
        assertEquals("餐厅 · 吃饭",
            ConversationActivity.current(after("我们已经吃完饭了", "嗯，我们已经聊完了。"), "s", endedAt)?.label)
        assertNull(ConversationActivity.current(after("我们已经离开了餐厅", "对。"), "s", endedAt))
        assertEquals("餐厅 · 吃饭",
            ConversationActivity.current(after("我们已经离开了电影院", "嗯。"), "s", endedAt)?.label)
        val changed = after("我们已经吃完饭了", "嗯，现在我们在客厅看电视。")
        assertEquals("客厅 · 看电视", ConversationActivity.current(changed, "s", endedAt)?.label)
        assertTrue("餐厅 · 吃饭" in ConversationActivity.facts(changed, "s", endedAt))
    }

    @Test fun pendingCompletionDoesNotEndTheCurrentActivity() {
        val start = pair("我们正在餐厅吃饭", "我们正在餐厅吃饭")
        val at = now + 60000L
        for ((user, reply) in listOf(
            "还在吃吗" to "我们马上就吃完了。",
            "还在吃吗" to "我们准备离开了。",
            "我们还差两口就吃完了。" to "对。",
        )) {
            val rows = start + pair(user, reply, at = at)
            assertEquals("餐厅 · 吃饭", ConversationActivity.current(rows, "s", at)?.label, reply)
        }
        val finished = start + pair("还在吃吗", "我们刚刚吃完了。", at = at)
        assertNull(ConversationActivity.current(finished, "s", at))
        val ongoing = pair("在干什么", "我们正在餐厅吃饭，快吃完了。", at = at)
        assertEquals("餐厅 · 吃饭", ConversationActivity.current(ongoing, "s", at)?.label)
    }

    @Test fun returningToOnlineChatDoesNotKeepAPhysicalSharedLocation() {
        val start = pair("我们正在餐厅吃饭", "我们正在餐厅吃饭")
        val at = now + 60000L
        val remote = start + pair("到家了吗", "刚好有空聊几句。", mode = "online", at = at)
        assertNull(ConversationActivity.current(remote, "s", at))
        assertTrue("双方在场（餐厅 · 吃饭）" in ConversationActivity.facts(remote, "s", at))
        val ownActivity = start + pair("现在在做什么", "我正在办公室工作。", mode = "online", at = at)
        val scene = assertNotNull(ConversationActivity.current(ownActivity, "s", at))
        assertEquals("办公室 · 工作", scene.label)
        assertFalse(scene.shared)
        assertEquals("餐厅 · 吃饭", ConversationActivity.current(
            start + pair("好吃吗", "味道不错。", at = at), "s", at)?.label)
    }

    @Test fun offlineReentryAfterOnlineDoesNotInheritTheOldLocation() {
        val start = pair("我们正在咖啡店喝咖啡", "我们正在咖啡店喝咖啡")
        val online = start + pair("到家了吗", "刚好有空聊几句。", mode = "online", at = now + 60000L)
        val next = now + 120000L
        val reentry = online + pair("说说今天的事吧", "我们正在喝茶。", at = next)
        val scene = assertNotNull(ConversationActivity.current(reentry, "s", next))
        assertTrue(scene.shared)
        assertEquals("", scene.place)
        assertEquals("双方在场（咖啡店 · 喝咖啡）；双方在场（喝咖啡）",
            ConversationActivity.facts(reentry, "s", next))
    }

    @Test fun travelShowsAnExplicitVehicleButNotItsDestination() {
        val present = pair("我们正在车里赶路", "我们正在车里赶路。")
        assertEquals("车里 · 路上", ConversationActivity.current(present, "s", now)?.label)
        val destination = pair("出发吧", "我们正在前往光映广场。")
        assertEquals("路上", ConversationActivity.current(destination, "s", now)?.label)
    }

    @Test fun arrivalSupersedesDifferentReservation() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"arrival",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            val agenda=NewEriduAgenda(db)
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','op','test')",0)
            val at=agenda.day(now)+10*3600000L
            IndependentLife(db).reserve("op",agenda.day(at),at+15*60000,"六分街",at-60000)
            val rows=pair("我带你到了光映广场","我们到了光映广场，正在吃饭",at=at)
            for(m in rows) db.chatMessagesQueries.insertMessage(m.id,"s","",m.senderName,m.content,m.type,m.mode,"","","","","",0,m.timestamp,if(m.isMe) 1 else 0)
            assertTrue(agenda.afterReply("s",setOf(1L),2,at))
            assertFalse(agenda.afterReply("s",setOf(1L),2,at))
            assertEquals("光映广场 · 吃饭",ActivityReader(db).header("s",at,0)?.first)
            assertEquals("",db.characterStateEventsQueries.latestOuting("op",agenda.day(at).toString()).executeAsOne().decision_id)
            assertFalse("六分街" in ConversationActivity.facts(rows,"s",at))
        } finally { driver.close() }
    }
    @Test fun sleepBlocksOverlappingSoloWork() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"scene",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','op','test')",0)
            val day=NewEriduAgenda(db).day(now)
            val solo=IndependentLife(db)
            val slot=solo.plan(Operator("op","test"),day,day,0.9,0.5,0.5)!!
            val t=slot.start-3*3600000L
            for (m in pair("晚安","我已经在卧室睡着了",at=t))
                db.chatMessagesQueries.insertMessage(m.id,"s","",m.senderName,m.content,m.type,m.mode,"","","","","",0,m.timestamp,if(m.isMe) 1 else 0)
            val reader=ActivityReader(db)
            assertEquals("卧室 · 睡觉",reader.header("s",slot.start,0)?.first)
            assertNull(reader.current("s","unrelated",slot.start,0))
            assertEquals(IndependentLife.Phase.CANCELLED,solo.read("op",day,slot.end)?.phase)
            assertNull(solo.yesterdayReflection("op",day+86400000,day+86400001))
        } finally { driver.close() }
    }

    @Test fun newerSessionsOutsideTheSlotWindowCannotHideAnOverlap() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"slot-window",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            fun session(sid:String, owner:String, previewAt:Long) {
                driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName,lastTime) VALUES ('$sid','$owner','test',$previewAt)",0)
            }
            fun turn(sid:String, sequence:Int, at:Long, mode:String="offline") {
                pair("晚安","我已经在卧室睡着了",mode,at).forEach { m ->
                    db.chatMessagesQueries.insertMessage(sequence*10L+m.id,sid,"",m.senderName,
                        m.content,m.type,m.mode,"","","","","",0,m.timestamp,if(m.isMe) 1 else 0)
                }
            }
            val at=now+60*60000L
            session("s","op",now)
            turn("s",0,now)
            for (i in 1..4) {
                session("newer$i","op",at+60000L*i)
                turn("newer$i",i,at+60000L*i)
            }
            session("group-other","group-owner",now)
            turn("group-other",5,now)
            session("director","director-owner",now)
            turn("director",6,now,"director")
            val reader=ActivityReader(db)
            assertTrue(reader.occupied("op",at))
            assertFalse(reader.occupied("group-owner",at))
            assertFalse(reader.occupied("director-owner",at))
            assertFalse(reader.occupied("unrelated",at))
        } finally { driver.close() }
    }

    // 0.7.1(32) 实机回归：私聊标题栏整行消失。标题栏是只读状态，任何数据缺口都必须降级为
    // 「暂无近况」，绝不能返回 null；只有群聊与不存在的会话才允许 null。
    @Test fun headerNeverDisappearsForPrivateChat() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"header-fallback",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','op','test')",0)
            val reader=ActivityReader(db)
            val quiet=assertNotNull(reader.header("s",now,0),"私聊会话必须始终有标题状态行")
            assertEquals("暂无近况",quiet.first)
            assertTrue(quiet.first.isNotBlank())
            // 角色没有任何日程/独立活动数据时同样不能为空。
            assertNotNull(reader.header("s",now+3600000L,0))
            // 群聊与不存在的会话保持 null，调用方据此不渲染。
            assertNull(reader.header("nope",now,0))
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('group1','op','test')",0)
            assertNull(reader.header("group1",now,0))
        } finally { driver.close() }
    }

    @Test fun expiredSceneShowsAsRecentWithoutRevivingIt() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "header-recent", onConfiguration = { it.copy(inMemory = true) })
        try {
            val db = RhodesDatabase(driver)
            driver.execute(null, "INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','rin','铃'),('other','rin','铃')", 0)
            val rows = pair("我们现在在光映广场吃饭", "我们正在光映广场吃饭")
            for (m in rows) db.chatMessagesQueries.insertMessage(
                m.id, "s", "", m.senderName, m.content, m.type, m.mode,
                "", "", "", "", "", 0, m.timestamp, if (m.isMe) 1 else 0,
            )
            val reader = ActivityReader(db)
            val expiry = now + 45 * 60_000L
            assertNull(reader.current("s", "rin", expiry, 0))
            assertEquals("近期：光映广场 · 吃饭", reader.header("s", expiry, 0)?.first)
            assertEquals("暂无近况", reader.header("other", expiry, 0)?.first)
            assertEquals("暂无近况", reader.header("s", expiry, now + 1)?.first)
            assertEquals("暂无近况", reader.header("s", expiry + 2 * 3600000L, 0)?.first)
        } finally {
            driver.close()
        }
    }

    @Test fun headerDistinguishesTheNextSoloPlanFromTheLiveActivity() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "header-plan", onConfiguration = { it.copy(inMemory = true) })
        try {
            val db = RhodesDatabase(driver)
            driver.execute(null, "INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','op','test')", 0)
            val day = NewEriduAgenda(db).day(now)
            val slot = assertNotNull(IndependentLife(db).plan(Operator("op", "test"), day, day, 0.9, 0.5, 0.5))
            val reader = ActivityReader(db)
            val planned = assertNotNull(reader.header("s", slot.start - 1, 0))
            val running = assertNotNull(reader.header("s", slot.start, 0))
            assertTrue(Regex("^计划 [0-9]{2}:[0-9]{2} · ").containsMatchIn(planned.first))
            assertEquals(running.first, planned.first.substringAfter(" · "))
            assertEquals(slot.start, planned.second)
            assertEquals(slot.end, running.second)
        } finally { driver.close() }
    }

    // 反复读取标题不得写入日程或角色状态。
    @Test fun headerIsReadOnly() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"header-readonly",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','op','test')",0)
            val day=NewEriduAgenda(db).day(now)
            val before=db.characterStateEventsQueries.latestOuting("op",day.toString()).executeAsOneOrNull()
            repeat(3) { ActivityReader(db).header("s",now+it*1000L,0) }
            val after=db.characterStateEventsQueries.latestOuting("op",day.toString()).executeAsOneOrNull()
            assertEquals(before?.decision_id,after?.decision_id)
        } finally { driver.close() }
    }

    // 复杂否定：被否定的一方不能当成正在发生的活动。
    @Test fun negatedActivityIsNotRecorded() {
        val rows=pair("我们在客厅呢","我不是在看电视，我在看书")
        val scene=assertNotNull(ConversationActivity.current(rows,"s",now))
        assertEquals(ConversationActivity.Kind.READ,scene.kind)
        assertEquals("客厅 · 阅读",scene.label)
        // 全部被否定时不产生场景。
        assertNull(ConversationActivity.current(pair("我们在客厅呢","我不是在看电视，也不是在看书"),"s",now))
    }

    // 转折：计划被推翻后以实际发生的为准。
    @Test fun contrastPicksTheActualActivity() {
        val rows=pair("我们到餐厅了","本来打算去看电影，结果我们在吃饭")
        val scene=assertNotNull(ConversationActivity.current(rows,"s",now))
        assertEquals(ConversationActivity.Kind.MEAL,scene.kind)
    }

    // 隐含转场：动作已结束、只交代了新地点，记为停留而不是丢掉场景。
    @Test fun implicitMoveAfterEndingIsRecorded() {
        val rows=pair("我们逛完街了","逛完街，我们现在在咖啡店")
        val scene=assertNotNull(ConversationActivity.current(rows,"s",now))
        assertEquals(ConversationActivity.Kind.ARRIVED,scene.kind)
        assertEquals("咖啡店",scene.place)
    }

    // 线下共同活动由用户说明、角色简短确认时仍应记录。
    @Test fun shortAcknowledgementConfirmsObservedSharedActivity() {
        val rows=pair("我们已经到餐厅了，正坐下吃饭","嗯，这家店的味道不错")
        val scene=assertNotNull(ConversationActivity.current(rows,"s",now))
        assertEquals(ConversationActivity.Kind.MEAL,scene.kind)
        assertEquals("餐厅 · 吃饭",scene.label)
        assertNull(ConversationActivity.current(pair("我们已经到餐厅了，正坐下吃饭","不行，我不想吃饭"),"s",now))
    }

    @Test fun venueAndCarAreShownAsSpecificPlaces() {
        val scene=assertNotNull(ConversationActivity.current(
            pair("我们已经到光映广场的咖啡店了","现在在咖啡店喝咖啡"),"s",now))
        assertEquals("光映广场 · 咖啡店 · 喝咖啡",scene.label)
        val car=assertNotNull(ConversationActivity.current(pair("我们已经在车里了","正坐在车里休息"),"s",now))
        assertEquals("车里",car.place)
        val ramen=assertNotNull(ConversationActivity.current(
            pair("我们已经到瀑汤谷拉面店了","嗯，现在正在吃面"),"s",now))
        assertEquals("六分街 · 瀑汤谷-锦鲤拉面店 · 吃饭",ramen.label)
        val ownerAlias=assertNotNull(ConversationActivity.current(
            pair("我们已经到乔普师傅的拉面店了","嗯，现在正在吃面"),"s",now))
        assertEquals("六分街 · 瀑汤谷-锦鲤拉面店 · 吃饭",ownerAlias.label)
        val mismatch=assertNotNull(ConversationActivity.current(
            pair("我们在瀑汤谷拉面店","现在在看电影"),"s",now))
        assertEquals("",mismatch.place)
    }

    @Test fun committedOuterRingSceneOverridesRunningHomePlan() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "outer-ring-header", onConfiguration = { it.copy(inMemory = true) })
        try {
            val db = RhodesDatabase(driver)
            driver.execute(null, "INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','op','合成角色')", 0)
            val day = NewEriduAgenda(db).day(now)
            val slot = assertNotNull(IndependentLife(db).plan(Operator("op", "合成角色", location = "六分街"), day, day, 0.1, 0.2, 0.5))
            val at = slot.start + 3000
            val reader = ActivityReader(db)
            assertTrue(assertNotNull(reader.header("s", at, 0)?.first).startsWith("六分街"))
            val rows = pair("咱俩在外环散步。", "两个人在外环的街上散步。", at = at).let {
                listOf(it.first(), it.last().copy(content = it.last().content.replace("dialogue", "narration")))
            }
            fun insert(m: ChatMessage) = db.chatMessagesQueries.insertMessage(m.id, "s", "", m.senderName, m.content,
                m.type, m.mode, "", "", "", "", "", 0, m.timestamp, if (m.isMe) 1 else 0)
            insert(rows.first())
            assertFalse(assertNotNull(reader.header("s", at, 0)?.first).contains("外环"))
            insert(rows.last())
            assertEquals("外环 · 街上 · 散步", reader.header("s", at, 0)?.first)
            assertNull(ConversationActivity.current(pair("要不要去外环散步？", "好啊，待会去。"), "s", now))
            assertNull(ConversationActivity.current(pair("我们在外环。", "我们没在外环。"), "s", now))
            assertNull(ConversationActivity.current(pair("我们在外环。", "两个人在外环散步。", mode = "online"), "s", now))
        } finally { driver.close() }
    }

    @Test fun observedOuterRingLocationDoesNotReuseOperatorHomeArea() {
        val scene = assertNotNull(ConversationActivity.current(
            pair("今天怎么样", "风沙有点大。我现在走在外环的公路上，准备去处理委托。", mode = "online"),
            "s", now))
        assertEquals(ConversationActivity.Kind.ARRIVED, scene.kind)
        assertEquals("外环", scene.place)
        assertEquals("外环 · 停留", scene.label)
    }

    // 主体歧义：他人主语不得记为角色活动；共同在场的主语不得被误判。
    @Test fun thirdPersonActivityIsNotAttributed() {
        assertNull(ConversationActivity.current(pair("今天怎么样","我听他说他正在训练场训练","online"),"s",now))
        val together=pair("我们到客厅了","我和你在客厅看电视")
        assertEquals("客厅 · 看电视",ConversationActivity.current(together,"s",now)?.label)
    }

    @Test fun explicitlyDeniedPlaceNeverBecomesJointScene() {
        val rows = pair("我们正在咖啡店喝咖啡。", "我没有在咖啡店，我正在喝咖啡。")
        val scene = assertNotNull(ConversationActivity.current(rows, "s", now))
        assertFalse(scene.shared)
        assertEquals("喝咖啡", scene.label)
        assertFalse("咖啡店" in ConversationActivity.facts(rows, "s", now))
    }
}
