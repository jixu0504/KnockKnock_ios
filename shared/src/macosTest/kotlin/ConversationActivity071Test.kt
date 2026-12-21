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
}
