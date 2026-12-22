package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.MemoryV2Repository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.automation.*
import com.rhodes.privatechat.shared.domain.persona.state.*
import com.rhodes.privatechat.shared.model.*
import kotlinx.coroutines.*
import kotlin.test.*

class LifeEffects071Test {
    @Test fun independentLifeAdvancesWhenAutomaticMessagesAreOff() {
        val driver=NativeSqliteDriver(RhodesDatabase.Schema,"independent-life-setting",onConfiguration={it.copy(inMemory=true)})
        try {
            val db=RhodesDatabase(driver)
            db.operatorsQueries.insertPublicOperator("role","合成角色","","")
            val settings=com.rhodes.privatechat.shared.settings.SettingsRepository(
                com.rhodes.privatechat.shared.prompt.PromptTestSettings()).apply {
                promptEngineV2Enabled=true
                autoAiEnabled=false
                idleProactiveChatEnabled=false
            }
            val wrapper=DatabaseWrapper().also { it.injectForTest(db) }
            val repository=com.rhodes.privatechat.shared.data.ChatRepository(wrapper,settings)
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val bridge=AutomationBridge(repository,settings,scope,scope,clock={ 1728000000000L },activityDb=db)
            assertFalse(bridge.isEnabled())
            bridge.planIfNeeded(1728000000000L)
            assertNull(IndependentLife(db).peek("role",NewEriduAgenda(db).day(1728000000000L),1728000000000L))
            settings.independentLifeEnabled=true
            assertTrue(bridge.isEnabled())
            bridge.planIfNeeded(1728000000000L)
            assertNotNull(IndependentLife(db).peek("role",NewEriduAgenda(db).day(1728000000000L),1728000000000L))
        } finally { driver.close() }
    }

    @Test fun interruptionsPreventSettlement() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"interrupt",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val life = IndependentLife(db)
            val day = 1728000000000L - 8*3600000
            for ((i,mode) in listOf("online","offline","outing","other").withIndex()) {
                val op = Operator("actor$i","合成")
                val slot = assertNotNull(life.plan(op,day,day,1.0,0.5,0.5))
                val t = slot.start - (if (mode == "offline") 90 else 10)*60000L
                if (mode == "outing") {
                    life.reserve(op.id,day,t,"六分街",t)
                    assertTrue("六分街" in life.status(op,day,t))
                } else {
                    val owner = if (mode == "other") "unrelated" else op.id
                    driver.execute(null,"INSERT INTO chat_sessions(id,operatorId,operatorName) VALUES ('s$i','$owner','test')",0)
                    driver.execute(null,"INSERT INTO chat_messages(id,sessionId,senderName,content,mode,timestamp,isMe) VALUES ($i,'s$i','test','','$mode',$t,1)",0)
                }
                val result = assertNotNull(life.read(op.id,day,slot.end))
                if (mode == "other") assertEquals(IndependentLife.Phase.DONE,result.phase)
                else {
                    assertEquals(IndependentLife.Phase.CANCELLED,result.phase)
                    assertNull(result.diaryHint())
                    val coordinator = LifeCoordinator(db, MemoryV2Repository(DatabaseWrapper().also { it.injectForTest(db) }))
                    assertNull(coordinator.advance(op,slot.end,true))
                    assertNull(CharacterStateRepository(db).getStateRow(op.id))
                }
            }
        } finally { driver.close() }
    }

    @Test fun nextDayReconcilesExistingActivityOnce() = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"life-midnight",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val memory = MemoryV2Repository(DatabaseWrapper().also { it.injectForTest(db) })
            val state = CharacterStateRepository(db)
            val hour = 3600000L
            val day = 1728000000000L - 8*hour
            val now = day + 24*hour
            val op = (0..100).map { Operator("midnight$it","合成",activityLevel=1f) }.first {
                (DailyContentPlanner.stableHash("life1|${it.id}|$day")/660)%3 == 0L
            }
            val slot = assertNotNull(IndependentLife(db).plan(op,day,day+21*hour,1.0,0.5,0.5))
            assertEquals(IndependentLife.Activity.PRACTICE,slot.activity)
            assertNull(state.getStateRow(op.id))
            val reader = IndependentLife(db)
            assertEquals(IndependentLife.Phase.DONE,reader.peek(op.id,day,now)?.phase)
            assertNull(reader.settled(op.id,day,now))
            assertNull(reader.recentSettled(op.id,now))
            assertEquals(1L,state.countEvents(op.id,"life"))

            LifeCoordinator(db,memory).advance(op,now,true)
            val settled = assertNotNull(state.getStateRow(op.id))
            val item = memory.getActiveMemoryItemsByLevel("operator",op.id,MemoryLevel.L3,now).single()
            assertEquals(slot.end,item.createdAt)
            assertEquals(MemorySourceKind.SELF_ACTIVITY,item.sourceKind)
            assertEquals("private", item.privacy)
            assertNotNull(IndependentLife(db).yesterdayReflection(op.id,now,now))
            assertEquals(slot.start,reader.settled(op.id,day,now)?.start)
            assertEquals(slot.start,reader.recentSettled(op.id,now)?.start)
            assertNull(reader.recentSettled(op.id,slot.end+4*hour+1))
            assertNull(reader.recentSettled("other",now))
            assertNull(reader.settled(op.id,day,slot.end))

            LifeCoordinator(db,memory).advance(op,now,true)
            assertEquals(settled.revision,state.getStateRow(op.id)?.revision)
            assertEquals(1,memory.getActiveMemoryItemsByLevel("operator",op.id,MemoryLevel.L3,now).size)
            assertNull(IndependentLife(db,true).peek(op.id,day,now))

            val interrupted = op.copy(id="interrupted")
            val interruptedSlot = assertNotNull(IndependentLife(db).plan(interrupted,day,day+21*hour,1.0,0.5,0.5))
            IndependentLife(db).reserve(interrupted.id,day,interruptedSlot.start,"六分街",day+21*hour)
            LifeCoordinator(db,memory).advance(interrupted,now,true)
            assertNull(state.getStateRow(interrupted.id))
            assertNull(IndependentLife(db).yesterdayReflection(interrupted.id,now,now))
            assertNull(reader.recentSettled(interrupted.id,now))

            val stale = op.copy(id="stale")
            IndependentLife(db).plan(stale,day,day,1.0,0.5,0.5)
            LifeCoordinator(db,memory).advance(stale,now+12*hour,true)
            assertNull(state.getStateRow(stale.id))
        } finally { driver.close() }
    }

    @Test fun twoSlotsAndReplay() = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"life-effects",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val memory = MemoryV2Repository(DatabaseWrapper().also { it.injectForTest(db) })
            val life = LifeCoordinator(db,memory)
            val state = CharacterStateRepository(db)
            val day = 1728000000000L - 8*3600000
            val op = (0..100).map { Operator("role$it","合成",activityLevel=1f) }.first {
                val seed = DailyContentPlanner.stableHash("life1|${it.id}|$day")
                seed%660 < 180 && (seed/660)%3 == 0L
            }
            assertNull(life.advance(op,day,true))
            val a = assertNotNull(IndependentLife(db).read(op.id,day,day))
            val b = assertNotNull(IndependentLife(db,true).read(op.id,day,day))
            assertTrue(b.start >= a.end + 7200000)
            assertNotEquals(a.activity,b.activity)
            assertNull(life.advance(op,a.start,true))
            driver.execute(null,"CREATE TRIGGER reject_solo BEFORE INSERT ON memory_items BEGIN SELECT RAISE(ABORT, 'test'); END",0)
            assertFails { life.advance(op,a.end,true) }
            assertNull(IndependentLife(db).recentSettled(op.id,a.end))
            assertNull(state.getStateRow(op.id))
            assertEquals(2L,state.countEvents(op.id,"life"))
            driver.execute(null,"DROP TRIGGER reject_solo",0)
            val messages = (1..4).map { async(Dispatchers.Default) { life.advance(op,a.end,true) } }.awaitAll()
            val topic = assertNotNull(messages.first())
            assertEquals(1,messages.distinct().size)
            val global = assertNotNull(state.getStateRow(op.id))
            assertTrue(global.emotion.isNotEmpty())
            assertEquals(2L,global.revision)
            assertFalse(state.verifyGlobalConsistency(op.id,a.end) is ReplayOutcome.Failed)
            val item = memory.getActiveMemoryItemsByLevel("operator",op.id,MemoryLevel.L3,a.end).single()
            assertEquals(MemorySourceKind.SELF_ACTIVITY,item.sourceKind)
            assertEquals("private",item.privacy)
            assertTrue(memory.getActiveMemoryItemsByLevel("operator","other",MemoryLevel.L3,a.end).isEmpty())
            val input = ProactiveMessageComposer.Input(operator=op,soloActivity=topic)
            assertTrue(topic in ProactiveMessageComposer.compose(input).user)
            assertFalse(topic in ProactiveMessageComposer.compose(input.copy(kind="follow_up")).user)
            life.advance(op,b.end,false)
            assertEquals(3L,state.getStateRow(op.id)?.revision)
            assertEquals(1,memory.getActiveMemoryItemsByLevel("operator",op.id,MemoryLevel.L3,b.end).size)
            assertFalse(state.verifyGlobalConsistency(op.id,b.end) is ReplayOutcome.Failed)
        } finally { driver.close() }
    }
}

class LifeEffects071ScopeTest {
    @Test fun privateRecall() = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"solo-scope",onConfiguration={it.copy(inMemory=true)})
        val suite = "qa.solo." + platform.Foundation.NSUUID().UUIDString
        val defaults = platform.Foundation.NSUserDefaults(suiteName=suite)
        try {
            val db = RhodesDatabase(driver)
            val wrapper = DatabaseWrapper().also { it.injectForTest(db) }
            val settings = com.rhodes.privatechat.shared.settings.SettingsRepository(com.russhwolf.settings.NSUserDefaultsSettings(defaults)).apply {
                vectorProviderMode="local"
                promptEngineV2Enabled=true
                memoryV2Enabled=true
            }
            val repo = com.rhodes.privatechat.shared.data.ChatRepository(wrapper,settings)
            val pipeline = PrivatePromptWiring(repo,wrapper,settings).memoryV2
            val a = repo.getOrCreateSession("a","甲")
            val b = repo.getOrCreateSession("b","乙")
            val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
            val question = "蓝港素描练习心得"
            repo.memoryV2.insertMemoryItem(MemoryItem(ownerType="operator",ownerId="a",memoryLevel=MemoryLevel.L3,
                sourceKind=MemorySourceKind.SELF_ACTIVITY,sourceRefId="solo-qa",memoryType="event",privacy="private",
                content="$question QA_SOLO",createdAt=now,updatedAt=now,importance=85))
            pipeline.repairMemoryIndex()
            suspend fun has(owner:String,session:String) =
                "QA_SOLO" in pipeline.buildPrivateChatMemoryContext(owner,question,sessionId=session)
            assertTrue(has("a",a.id))
            assertFalse("QA_SOLO" in pipeline.buildPrivateChatMemoryContext("a",question))
            assertFalse("QA_SOLO" in pipeline.buildPrivateChatMemoryContext("a",question,
                allowedSources=setOf("PRIVATE_CHAT"),sessionId=a.id))
            assertFalse(has("a",b.id))
            assertFalse(has("b",b.id))
            assertFalse(settings.isMemoryInjectionAllowed("group_chat","SELF_ACTIVITY"))
            settings.setMemoryInjectionAllowed("private_chat","DIARY",false)
            assertFalse(has("a",a.id))
        } finally { driver.close(); defaults.removePersistentDomainForName(suite) }
    }
}
