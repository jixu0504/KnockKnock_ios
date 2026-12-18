package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.domain.memory.policy.MaintenancePolicy
import kotlin.test.Test
import kotlin.test.assertEquals

class SummaryHistoryWindowTest {
    @Test
    fun defaultHistoryDoesNotLeaveTenRoundsOutsideBothWindows() {
        for (group in listOf(false, true)) {
            val retained = MaintenancePolicy.retainedSummaryRounds(25, 15, group)
            assertEquals(0, MaintenancePolicy.eligibleSummaryRounds(15, retained))
            assertEquals(1, MaintenancePolicy.eligibleSummaryRounds(16, retained))
            assertEquals(10, MaintenancePolicy.eligibleSummaryRounds(25, retained))
            assertEquals(11, MaintenancePolicy.eligibleSummaryRounds(26, retained))
        }
    }

    @Test
    fun explicitHistorySettingsAndZeroKeepTheirMeaning() {
        assertEquals(15, MaintenancePolicy.retainedSummaryRounds(15, 60, false))
        assertEquals(0, MaintenancePolicy.retainedSummaryRounds(25, 0, false))
        assertEquals(25, MaintenancePolicy.retainedSummaryRounds(25, 0, true))
    }
}
