package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.automation.DailyContentPlanner
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ProactiveDeliveryRecoveryTest {
    @Test fun interruptionAndReceiptFailureCannotDuplicateTheMessage(): Unit = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "proactive-recovery", onConfiguration = {
            it.copy(inMemory = true)
        })
        try {
            val db = RhodesDatabase(driver)
            val wrapper = DatabaseWrapper().also { it.injectForTest(db) }
            val legacy = SettingsRepository(PromptTestSettings()).apply {
                putInt(DailyContentPlanner.sentCountKey("test"), 5)
                putInt(DailyContentPlanner.perOperatorSentKey("test", "role"), 2)
            }
            val repository = ChatRepository(wrapper, legacy)
            driver.execute(null, "INSERT INTO chat_sessions(id, operatorId, operatorName) VALUES ('s', 'role', 'test')", 0)
            val originalAt = 1_000L
            val resumedAt = originalAt + DailyContentPlanner.DELIVERY_LEASE_MS
            val deliveryId = "test:private:role:0"
            assertTrue(repository.claimDailyDelivery(deliveryId, originalAt))
            assertFalse(repository.claimDailyDelivery(deliveryId, resumedAt - 1))
            assertTrue(repository.claimDailyDelivery(deliveryId, resumedAt))
            val message = ChatMessage(
                id = 1, sessionId = "s", senderName = "test", type = "ai_json",
                content = "{}", timestamp = resumedAt, isMe = false,
            )
            assertFails { repository.commitProactiveMessage(deliveryId, originalAt, "s", message) }
            driver.execute(null, """
                CREATE TRIGGER fail_receipt BEFORE UPDATE ON daily_deliveries
                WHEN NEW.status = 'succeeded' BEGIN SELECT RAISE(ABORT, 'test'); END
            """.trimIndent(), 0)
            assertFails { repository.commitProactiveMessage(deliveryId, resumedAt, "s", message) }
            assertFalse(repository.hasCommittedPrivateDelivery("test", "role"))
            assertEquals(0 to 0, repository.committedPrivateCounts("test", "role"))
            assertEquals("running", db.dailyDeliveriesQueries.getDelivery(deliveryId).executeAsOne().status)
            driver.execute(null, "DROP TRIGGER fail_receipt", 0)
            repository.commitProactiveMessage(deliveryId, resumedAt, "s", message)
            assertEquals("succeeded", db.dailyDeliveriesQueries.getDelivery(deliveryId).executeAsOne().status)
            val restarted = ChatRepository(wrapper, SettingsRepository(PromptTestSettings()))
            assertTrue(restarted.hasCommittedPrivateDelivery("test", "role"))
            assertEquals(6 to 3, restarted.committedPrivateCounts("test", "role"))
            assertEquals(6 to 0, restarted.committedPrivateCounts("test", "other"))
            assertEquals(0 to 0, restarted.committedPrivateCounts("next", "role"))
            assertEquals(5, DailyContentPlanner.sentToday(legacy, "test"))
            assertFalse(restarted.hasCommittedPrivateDelivery("test", "other"))
            assertFalse(restarted.hasCommittedPrivateDelivery("next", "role"))
            assertTrue(repository.claimDailyDelivery("test:private:skipped:0", resumedAt))
            repository.completeDailyDelivery("test:private:skipped:0", resumedAt)
            assertFalse(restarted.hasCommittedPrivateDelivery("test", "skipped"))
            assertFalse(repository.claimDailyDelivery(deliveryId, resumedAt + DailyContentPlanner.DELIVERY_LEASE_MS))
            assertFails { repository.commitProactiveMessage(deliveryId, resumedAt, "s", message.copy(id = 2)) }
        } finally {
            driver.close()
        }
    }
}
