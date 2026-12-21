package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.automation.IndependentLife
import com.rhodes.privatechat.shared.domain.automation.IndependentLife.Phase
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import com.rhodes.privatechat.shared.model.Operator
import kotlin.test.*
import kotlinx.coroutines.*
import com.rhodes.privatechat.shared.db.DatabaseLocations
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

class LifeCycle071Test {
    @Test fun planRestartCancelAndReflect() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"life-qa",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val day = 1700006400000L
            val first = IndependentLife(db)
            val op = Operator("a","甲")
            val slot = assertNotNull(first.plan(op,day,day,0.2,0.9,0.1))
            assertTrue(slot.activity in listOf(IndependentLife.Activity.REST,IndependentLife.Activity.STRETCH))
            assertEquals(Phase.PLANNED,slot.phase)
            assertNull(slot.diaryHint())
            val restart = IndependentLife(RhodesDatabase(driver))
            assertEquals(slot,restart.plan(op,day,day,0.9,0.9,0.1))
            assertNull(restart.read("b",day,slot.end))
            assertNull(restart.read("a",day-86400000,day))
            assertEquals(Phase.RUNNING,restart.read("a",day,slot.start)?.phase)
            val done = assertNotNull(restart.read("a",day,day+86400000))
            assertEquals(Phase.DONE,done.phase)
            assertNotNull(done.diaryHint())
            assertNull(restart.read("a",day,slot.start))
            assertEquals(done,first.read("a",day,day+86400000))
            val states = CharacterStateRepository(db)
            assertEquals(2L,states.countEvents("a","life"))
            assertEquals(0L,states.countEvents("a","global"))
            val tomorrow = day + 86400000L
            val tomorrowPlan = db.transactionWithResult {
                assertNotNull(first.yesterdayReflection(op.id,tomorrow,tomorrow))
                first.plan(op,tomorrow,tomorrow,0.2,0.1,0.1)
            }
            assertNotEquals(slot.activity,assertNotNull(tomorrowPlan).activity)
            assertNull(first.yesterdayReflection("stranger",tomorrow,tomorrow))
            assertNull(first.yesterdayReflection(op.id,tomorrow,tomorrow-1))
            assertNull(first.yesterdayReflection(op.id,tomorrow+3*86400000L,tomorrow+3*86400000L))
            val b = op.copy(id="b")
            val another = assertNotNull(first.plan(b,day,day,0.8,0.95,0.1))
            assertEquals(Phase.CANCELLED,first.read("b",day,another.start,true)?.phase)
            assertNull(restart.read("b",day,another.end)?.diaryHint())
            assertNull(first.plan(op.copy(id="late"),day+86400000,day+86400000+23*3600000,0.9,0.1,0.1))
        } finally { driver.close() }
    }

    @Test fun diskReopenAndParallelReads() = runBlocking {
        val path = NSTemporaryDirectory() + "life-" + NSUUID().UUIDString + "/events.db"
        val day = 1700006400000L
        val op = Operator("solo","合成角色")
        val first = DatabaseLocations.createDriverAt(path)
        val planned = try {
            val engine = IndependentLife(RhodesDatabase(first))
            assertNotNull(engine.plan(op,day,day,0.8,0.95,0.2))
        } finally { first.close() }
        val second = DatabaseLocations.createDriverAt(path)
        try {
            val db = RhodesDatabase(second)
            val results = (1..8).map {
                async(Dispatchers.Default) {
                    IndependentLife(db).read(op.id,day,day+86400000L)
                }
            }.awaitAll()
            assertEquals(listOf(planned.copy(phase=Phase.DONE)),results.distinct())
            assertEquals(2L,CharacterStateRepository(db).countEvents(op.id,"life"))
        } finally { second.close() }
    }
}
