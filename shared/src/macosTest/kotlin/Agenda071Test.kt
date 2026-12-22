package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.automation.*
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.*

class Agenda071Test {
    @Test fun maintenanceDoesNotDependOnAutomaticContentOrV2() {
        val settings = SettingsRepository(PromptTestSettings())
        for (v2 in listOf(false, true)) for (automatic in listOf(false, true)) for (life in listOf(false, true)) {
            settings.promptEngineV2Enabled = v2
            settings.autoAiEnabled = automatic
            settings.independentLifeEnabled = life
            assertEquals(life || (v2 && automatic), settings.chatAgendaEnabled())
        }
    }

    @Test fun confirmedActivityAndBookingMoveOnlyOverlappingSoloSlots() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "agenda-live", onConfiguration = { it.copy(inMemory = true) })
        try {
            val db = RhodesDatabase(driver)
            val planner = NewEriduAgenda(db)
            val life = IndependentLife(db)
            val day = planner.day(1728000000000L)
            val minute = 60000L
            val role = Operator("rin", "铃", location = "六分街")
            val other = Operator("other", "其他角色")
            val plan = assertNotNull(life.plan(role, day, day, 0.8, 0.4, 0.4))
            val unrelated = assertNotNull(life.plan(other, day, day, 0.8, 0.4, 0.4))
            for (id in listOf("a", "b")) driver.execute(null,
                "INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('$id','rin','test')", 0)
            var id = 0L
            var lastUser = 0L
            fun turn(user: String, reply: String, now: Long, mode: String = "offline", restart: Long = 0L): Boolean {
                lastUser = ++id
                fun put(mid: Long, text: String, me: Long) = db.chatMessagesQueries.insertMessage(
                    mid,"a","","test",text,"text",mode,"","","","","",0,now-me,me)
                put(lastUser,user,1)
                put(++id,reply,0)
                return planner.afterReply("a",setOf(lastUser),id,now,maintainLife = true,restart = restart)
            }
            val now = plan.start - 5*minute
            val current = "我们正在瀑汤谷拉面店吃拉面"
            assertFalse(turn(current,current,now-4000L, mode = "online"))
            assertFalse(turn("我们去吃拉面吗？","可以考虑。",now-3000L))
            assertFalse(turn(current,current,now-2000L,restart = now-1999L))
            assertFalse(planner.afterReply("b",setOf(lastUser),id,now,maintainLife = true))
            assertFalse(planner.afterReply("a",setOf(lastUser),id,now+11*minute,maintainLife = true))
            assertFalse(turn("我们不在拉面店吃饭","我们没有在吃拉面",now-1000L))
            assertEquals(plan.start,life.peek(role.id,day,now)?.start)
            assertTrue(turn(current,current,now))
            val moved = assertNotNull(life.peek(role.id,day,now))
            assertTrue(moved.rescheduled)
            assertTrue(moved.start > plan.end)
            assertEquals(plan.activity,moved.activity)
            assertEquals(unrelated.start,life.peek(other.id,day,now)?.start)
            assertEquals(unrelated.activity,life.peek(other.id,day,now)?.activity)
            val events = db.characterStateEventsQueries.countEventsForScope(role.id,"life","").executeAsOne()
            assertFalse(planner.afterReply("a",setOf(lastUser),id,now,maintainLife = true))
            assertEquals(events,db.characterStateEventsQueries.countEventsForScope(role.id,"life","").executeAsOne())
            assertEquals(moved,life.peek(role.id,day,now))
            assertEquals("RESCHEDULED",TodayAgenda(db).snapshot(now,true,listOf(role)).roles.single().slots.single().phase)
            assertNull(life.settled(role.id,day,moved.start))

            val appointment = moved.start + minute
            val minutes = (appointment-day)/minute
            val clock = "${minutes/60}:${(minutes%60).toString().padStart(2,'0')}"
            assertTrue(turn("今天${clock}在录像店见吧","好呀！",now+1000L,mode = "online"))
            assertEquals(IndependentLife.Phase.CANCELLED,life.peek(role.id,day,now+1000L)?.phase)
            assertNull(life.settled(role.id,day,moved.end))
        } finally { driver.close() }
    }

    @Test fun committedOfflineReplyMovesThePlanWithLegacyAndNoAutomaticContent() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "agenda-ios-wiring", onConfiguration = { it.copy(inMemory = true) })
        try {
            val db = RhodesDatabase(driver)
            val settings = SettingsRepository(PromptTestSettings())
            settings.promptEngineV2Enabled = false
            settings.autoAiEnabled = false
            settings.independentLifeEnabled = true
            val wrapper = com.rhodes.privatechat.shared.db.DatabaseWrapper().also { it.injectForTest(db) }
            val repo = com.rhodes.privatechat.shared.data.ChatRepository(wrapper, settings)
            val wiring = PrivatePromptWiring(repo, wrapper, settings)
            val role = Operator("rin", "铃", location = "六分街")
            val other = Operator("other", "其他角色")
            val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
            val planner = NewEriduAgenda(db)
            val day = planner.day(now)
            val life = IndependentLife(db)
            val first = assertNotNull(life.plan(role, day, day, 0.1, 0.4, 0.4))
            val otherPlan = assertNotNull(life.plan(other, day, day, 0.1, 0.4, 0.4))
            val at = first.start + 1000L
            driver.execute(null, "INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('wiring','rin','test')", 0)
            fun insert(id: Long, content: String, isMe: Long, time: Long, type: String = "text") {
                db.chatMessagesQueries.insertMessage(id, "wiring", "", "test", content, type, "offline",
                    "", "", "", "", "", 0L, time, isMe)
            }
            insert(1L, "我们现在在外环散步。", 1L, at - 1)
            insert(2L, """{"segments":[{"type":"narration","content":"外环的风扬起了尘土。"},{"type":"dialogue","content":"我就在你旁边。接着往前走吧！"}]}""", 0L, at, "ai_json")
            // A synthetic time avoids calendar-dependent failures while using the same production wiring.
            wiring.updateAgenda("wiring", setOf(1L), 2L, now = at)
            assertEquals("外环 · 散步", ActivityReader(db).header("wiring", at, 0)?.first)
            val moved = assertNotNull(life.peek(role.id, day, at))
            assertTrue(moved.rescheduled)
            assertTrue(moved.start >= at + 40 * 60000L)
            assertEquals(otherPlan.start, life.peek(other.id, day, at)?.start)
            val row = TodayAgenda(db).snapshot(at, true, listOf(role)).roles.single().slots.single()
            assertEquals("RESCHEDULED", row.phase)
            assertEquals("六分街", row.place)
            assertFalse(settings.promptEngineV2Enabled)
        } finally {
            driver.close()
        }
    }

    @Test fun roleReportedSoloActivityDoesNotRewritePersonalPlan() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "agenda-solo-report", onConfiguration = { it.copy(inMemory = true) })
        try {
            val db = RhodesDatabase(driver)
            val agenda = NewEriduAgenda(db)
            val life = IndependentLife(db)
            val day = agenda.day(1728000000000L)
            val role = Operator("rin", "铃", location = "六分街")
            val plan = assertNotNull(life.plan(role, day, day, 0.8, 0.4, 0.4))
            driver.execute(null, "INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','rin','test')", 0)
            val now = plan.start - 40 * 60_000L
            fun write(id: Long, text: String, isMe: Long, at: Long, mode: String = "online") =
                db.chatMessagesQueries.insertMessage(id, "s", "", "", text, "text", mode,
                    "", "", "", "", "", 0, at, isMe)
            write(1, "你在做什么？", 1, now - 1001L)
            write(2, "我打算去办公室工作。", 0, now - 1000L)
            assertFalse(agenda.afterReply("s", setOf(1L), 2, now - 1000L, maintainLife = true))
            assertEquals(plan, life.peek(role.id, day, now))
            write(3, "你现在在哪里？", 1, now - 1L)
            write(4, "我正在办公室工作。", 0, now)
            assertFalse(agenda.afterReply("s", setOf(3L), 4, now, maintainLife = true))
            assertEquals("办公室 · 工作", ActivityReader(db).header("s", now, 0)?.first)
            assertEquals(plan, life.peek(role.id, day, now))
            write(5, "我们正在咖啡店喝咖啡。", 1, now + 2000L, "offline")
            write(6, "我没有在咖啡店，我正在喝咖啡。", 0, now + 3000L, "offline")
            assertFalse(agenda.afterReply("s", setOf(5L), 6, now + 3000L, maintainLife = true))
            assertEquals(plan, life.peek(role.id, day, now + 3000L))
        } finally {
            driver.close()
        }
    }

    @Test fun todayAgendaOnlyShowsExistingSoloSlotsAndNeverSettlesThem() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"today-agenda",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            val day=NewEriduAgenda(db).day(1728000000000L)
            val role=Operator("rin","铃",location="六分街")
            val other=Operator("other","其他角色")
            val life=IndependentLife(db)
            val plan=assertNotNull(life.plan(role,day,day,0.8,0.4,0.4))
            life.reserve(other.id,day,day+12*3600000L,"光映广场",day)
            val agenda=TodayAgenda(db)
            val count=db.characterStateEventsQueries.countEventsForScope(role.id,"life","").executeAsOne()
            assertTrue(agenda.snapshot(day,false,listOf(role,other)).roles.isEmpty())
            assertFalse(agenda.snapshot(day,false,listOf(role,other)).enabled)
            val active=agenda.snapshot(plan.start,true,listOf(role,other)).roles.single()
            assertEquals("rin",active.operatorId)
            assertEquals("铃",active.name)
            assertEquals("六分街",active.slots.single().place)
            assertEquals("RUNNING",active.slots.single().phase)
            assertEquals("ENDED",agenda.snapshot(plan.end,true,listOf(role,other)).roles.single().slots.single().phase)
            assertEquals(count,db.characterStateEventsQueries.countEventsForScope(role.id,"life","").executeAsOne())
        } finally { driver.close() }
    }

    @Test fun timedRemindersFollowCurrentDecisionOnly() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"alerts",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val prefs = com.rhodes.privatechat.shared.settings.SettingsRepository(
                com.rhodes.privatechat.shared.prompt.PromptTestSettings()).apply {
                autoAiEnabled = true
                promptEngineV2Enabled = true
                quietHoursEnabled = false
            }
            val day = NewEriduAgenda(db).day(1728000000000L)
            val minute = 60000L
            val now = day+540*minute
            val life = IndependentLife(db)
            fun times(at:Long=now) = AutomationTiming.reminders(db,prefs,at)
            db.operatorsQueries.insertPublicOperator("a","test","","")
            life.reserve("a",day,now+60*minute,"六分街",now)
            assertEquals(listOf(now+50*minute),times())
            life.reserve("a",day,now+120*minute,"光映广场",now)
            assertEquals(listOf(now+110*minute),times())
            assertTrue(times(now+110*minute).isEmpty())
            prefs.quietHoursEnabled=true
            prefs.quietHoursStart=9
            prefs.quietHoursEnd=12
            assertTrue(times().isEmpty())
            prefs.quietHoursEnabled=false
            prefs.autoAiEnabled=false
            assertTrue(times().isEmpty())
            prefs.autoAiEnabled=true
            life.reserve("a",day,now,"",now)
            assertTrue(times().isEmpty())
        } finally { driver.close() }
    }

    @Test fun confirmedChangesAndIsolation() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"agenda",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val planner = NewEriduAgenda(db)
            val day = planner.day(1728000000000L)
            var now = day + 9*3600000
            var n = 1L
            for (id in listOf("a","b")) driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('$id','op','test')",0)
            fun turn(user:String,ai:String="好呀！",sid:String="a",aiMode:String="online"): Boolean {
                n += 2
                now += 1000
                fun message(i:Long,body:String,me:Long) = db.chatMessagesQueries.insertMessage(i,sid,"","test",body,if (body.startsWith("{")) "ai_json" else "text",if (me==0L) aiMode else "online","","","","","",0,now,me)
                message(n,user,1)
                message(n+1,ai,0)
                return planner.afterReply(sid,setOf(n),n+1,now)
            }
            fun hint() = planner.privateHint("op","a",now)
            assertFalse(turn("今天下午三点一起去六分街吧",aiMode="director"))
            assertEquals("",hint())
            assertFalse(turn("如果明天下午三点一起去六分街呢"))
            assertFalse(turn("今天下午三点一起去六分街吧","好，不过没空"))
            assertFalse(turn("今天下午三点一起去六分街吧","""{"segments":[{"type":"narration","content":"好呀！"}]}"""))
            assertTrue(turn("今天下午三点一起去六分街吧","""{"segments":[{"type":"narration","content":"摇头"},{"type":"dialogue","content":"好呀！"}]}"""))
            assertFalse(planner.afterReply("a",setOf(n),n+1,now))
            assertTrue("15:00" in hint())
            assertEquals("",planner.privateHint("op","b",now))
            assertFalse(turn("改到下午四点吧",sid="b"))
            assertTrue(turn("改到下午四点半，在光映广场见"))
            assertTrue("16:30 光映广场" in hint())
            assertTrue(turn("取消今天的约定吧"))
            assertEquals("",hint())
            assertTrue(turn("明天晚上七点在录像店见吧"))
            assertTrue("明天19:00 六分街" in hint())
            assertTrue(turn("改到晚上八点吧"))
            assertTrue("明天20:00 六分街" in hint())
            assertTrue(turn("取消吧"))
            assertEquals("",hint())
        } finally { driver.close() }
    }

    @Test fun namedVenuesAndEverydayLocationsRemainSpecific() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"places",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            val planner=NewEriduAgenda(db)
            val now=planner.day(1728000000000L)+9*3600000L
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','op','test')",0)
            var id=0L
            fun turn(text:String):Boolean {
                id+=1
                val userId=id*2
                val aiId=userId+1
                db.chatMessagesQueries.insertMessage(userId,"s","","test",text,"text","offline","","","","","",0,now+id*1000,1)
                db.chatMessagesQueries.insertMessage(aiId,"s","","test","好呀！","text","offline","","","","","",0,now+id*1000+1,0)
                return planner.afterReply("s",setOf(userId),aiId,now+id*1000+1)
            }
            assertTrue(turn("今天下午三点在瀑汤谷拉面店见吧"))
            assertTrue("15:00 六分街 · 瀑汤谷-锦鲤拉面店" in planner.privateHint("op","s",now))
            assertEquals("六分街 · 瀑汤谷-锦鲤拉面店",NewEridu.destination("明天去乔普师傅的拉面店"))
            assertNull(NewEridu.destination("先去六分街，再去光映广场"))
        } finally { driver.close() }
    }

    @Test fun chatBookingRequiresActualVenue() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"booking-venue",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            val agenda=NewEriduAgenda(db)
            val minute=60000L
            val day=agenda.day(1728000000000L)
            val at=day+720*minute
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','op','test')",0)
            var id=0L
            fun turn(user:String,reply:String,now:Long):Boolean {
                val u=++id
                val a=++id
                db.chatMessagesQueries.insertMessage(u,"s","","test",user,"text","offline","","","","","",0,now-1,1)
                db.chatMessagesQueries.insertMessage(a,"s","","test",reply,"text","offline","","","","","",0,now,0)
                return agenda.afterReply("s",setOf(u),a,now)
            }
            fun booking()=db.characterStateEventsQueries.latestOuting("op",day.toString()).executeAsOne()
            assertTrue(turn("今天中午12点在瀑汤谷拉面店见吧","好呀！",at-120*minute))
            assertFalse(turn("你在做什么","我正在吃饭，午后去瀑汤谷拉面店",at-25*minute))
            assertFalse(turn("我们正在吃饭","我们正在吃饭",at-24*minute))
            assertEquals(at.toString(),booking().decision_id)
            assertFalse(turn("我们在金手指电玩店玩游戏","我们正在金手指电玩店玩游戏",at-20*minute))
            assertEquals(at.toString(),booking().decision_id)
            assertFalse(turn("我们到了六分街","我们到了六分街",at-19*minute))
            assertEquals(at.toString(),booking().decision_id)
            assertTrue(turn("我们在瀑汤谷拉面店吃拉面","我们正在瀑汤谷拉面店吃拉面",at-18*minute))
            assertEquals("",booking().decision_id)
            assertFalse(agenda.afterReply("s",setOf(id-1),id,at-18*minute))
        } finally { driver.close() }
    }

    @Test fun retryWaitsForOfflineMeeting() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"offline-delay",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val life = IndependentLife(db)
            val day = NewEriduAgenda(db).day(1728000000000L)
            val op = Operator("test","测试")
            val slot = life.plan(op,day,day,0.8,0.4,0.4)!!
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s','test','test')",0)
            db.chatMessagesQueries.insertMessage(1,"s","","test","test","text","offline","","","","","",0,slot.start,1)
            val interrupted = life.read(op.id,day,slot.end)
            val retry = life.reschedule(op.id,day,slot.end,interrupted,null)!!
            assertEquals(IndependentLife.Phase.PLANNED,retry.phase)
            assertTrue(retry.start > slot.start + 120*60000L)
            assertNull(retry.diaryHint())
        } finally { driver.close() }
    }

    @Test fun interruptedSlotReplannedOnce() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"retry",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val life = IndependentLife(db)
            val day = NewEriduAgenda(db).day(1728000000000L)
            val op = Operator("test","测试")
            val slot = life.plan(op,day,day,0.8,0.4,0.4)!!
            life.reserve(op.id,day,slot.start,"六分街",slot.start)
            val cancelled = life.read(op.id,day,slot.end)!!
            val moved = life.reschedule(op.id,day,slot.end,cancelled,null)!!
            assertTrue(moved.start >= slot.start+135*60000L)
            assertNull(moved.diaryHint())
            assertEquals(moved,life.read(op.id,day,slot.end))
            assertEquals(slot.activity,moved.activity)
            assertEquals("澄辉坪",NewEridu.home(listOf("云岿山弟子"),true))
        } finally { driver.close() }
    }

    @Test fun crossDayMoveKeepsRemindersAndHistoryConsistent() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"cross-day-move",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val planner = NewEriduAgenda(db)
            val prefs = com.rhodes.privatechat.shared.settings.SettingsRepository(
                com.rhodes.privatechat.shared.prompt.PromptTestSettings()).apply {
                autoAiEnabled = true
                promptEngineV2Enabled = true
                quietHoursEnabled = false
            }
            val day = planner.day(1728000000000L)
            val hour = 3600000L
            val minute = 60000L
            var now = day + 9*hour
            var n = 1L
            driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('a','op','test')",0)
            db.operatorsQueries.insertPublicOperator("op","test","","")
            fun turn(user:String,ai:String="好呀！",sid:String="a"): Boolean {
                n += 2
                now += 1000
                fun message(i:Long,body:String,me:Long) = db.chatMessagesQueries.insertMessage(i,sid,"","test",body,if (body.startsWith("{")) "ai_json" else "text","online","","","","","",0,now,me)
                message(n,user,1)
                message(n+1,ai,0)
                return planner.afterReply(sid,setOf(n),n+1,now)
            }
            fun hint() = planner.privateHint("op","a",now)
            fun times() = AutomationTiming.reminders(db,prefs,now)
            assertTrue(turn("今天下午三点在六分街见吧"))
            assertEquals(listOf(day+15*hour-10*minute),times())
            // 今天改到明天：旧日期写入取消墓碑，提醒跟着改到新日期。
            assertTrue(turn("今天改到明天下午四点，在光映广场见吧"))
            assertTrue("今天" !in hint())
            assertTrue("明天16:00 光映广场" in hint())
            assertEquals(listOf(day+24*hour+16*hour-10*minute),times())
            // 明天再改到后天（原先被“后天”不确定词拒绝），提示与提醒同步。
            assertTrue(turn("改到后天晚上七点吧"))
            assertTrue("后天19:00 光映广场" in hint())
            assertTrue("明天" !in hint())
            assertEquals(listOf(day+2*24*hour+19*hour-10*minute),times())
            assertFalse(turn("后天改到明天下午四点吧","好呀，后天下午四点见！"))
            assertTrue(turn("后天改到明天下午四点吧","好呀，明天下午四点见！"))
            assertEquals(listOf(day+24*hour+16*hour-10*minute),times())
            assertTrue(turn("改到后天晚上七点吧"))
            assertTrue(turn("取消后天的约定吧","好呀，取消后天的约定。"))
            assertTrue(times().isEmpty())
            assertEquals("",hint())
            // 目标日已有未过期约定时不做跨日移动，避免静默覆盖。
            assertTrue(turn("明天上午十点在录像店见吧"))
            assertTrue(turn("今天下午两点在六分街见吧"))
            assertFalse(turn("后天的约定改到下午四点吧","好呀，下午四点见！"))
            assertFalse(turn("今天改到明天下午四点吧"))
            // 非改约语境里的“后天”邀约仍按不确定处理，不自动记录。
            assertFalse(turn("后天下午三点在光映广场见吧"))
        } finally { driver.close() }
    }
}
