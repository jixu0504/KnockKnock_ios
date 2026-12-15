package com.rhodes.privatechat.shared.domain.persona

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import platform.Foundation.NSUUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.7.0 情绪状态 SQLite 路径（appleTest → macosArm64Test）：
 * fresh schema 含 operator_state / operator_state_events；
 * MoodStateStore 读写往返一致、事件流水可查。
 */
class MoodStateStoreTest {

    private fun newDriver(): NativeSqliteDriver =
        NativeSqliteDriver(RhodesDatabase.Schema, "mood_sql_test_${NSUUID().UUIDString}.db")

    @Test
    fun roundTripStateAndEvents() {
        val driver = newDriver()
        try {
            val db = RhodesDatabase(driver)
            val store = MoodStateStore(db)

            assertNull(store.load("op1"), "空库应无状态")

            val s = MoodState(
                operatorId = "op1",
                label = MoodLabel.COLD,
                intensity = 8,
                cause = "答应的事没做到",
                setAt = 1_700_000_000_000L,
                tab = true,
                energy = 70,
                towardUser = -20,
                escalationCandidate = MoodLabel.ARGUING,
                escalationStreak = 1,
                updatedAt = 1_700_000_000_500L,
            )
            store.save(s)
            val loaded = store.load("op1")
            assertNotNull(loaded)
            assertEquals(MoodLabel.COLD, loaded.label)
            assertEquals(8, loaded.intensity)
            assertEquals("答应的事没做到", loaded.cause)
            assertTrue(loaded.tab)
            assertEquals(70, loaded.energy)
            assertEquals(-20, loaded.towardUser)
            assertEquals(MoodLabel.ARGUING, loaded.escalationCandidate)
            assertEquals(1, loaded.escalationStreak)

            store.recordEvent("op1", MoodEvent("escalate", MoodLabel.ANNOYED, MoodLabel.COLD, 8, "承诺"), 111L, "sess1", "42", "model")
            val ev = store.recentEvents("op1")
            assertEquals(1, ev.size)
            assertEquals("escalate", ev.first().kind)
            assertEquals("cold", ev.first().toLabel)
            assertEquals("model", ev.first().source)

            // 覆盖写（upsert）不产生第二行
            store.save(s.copy(label = MoodLabel.MENDING, intensity = 3))
            assertEquals(1, store.loadAll().size)
            assertEquals(MoodLabel.MENDING, store.load("op1")?.label)
        } finally {
            driver.close()
        }
    }
}
