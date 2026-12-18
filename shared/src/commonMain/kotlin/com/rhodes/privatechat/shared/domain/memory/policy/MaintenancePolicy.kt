package com.rhodes.privatechat.shared.domain.memory.policy

object MaintenancePolicy {
    // Group prompts interpret zero as unlimited. Private prompts interpret zero as no raw history.
    fun retainedSummaryRounds(configuredTail: Int, promptHistory: Int, group: Boolean): Int =
        if (group && promptHistory == 0) configuredTail else minOf(configuredTail, promptHistory)

    fun eligibleSummaryRounds(total: Int, retained: Int): Int = (total - retained).coerceAtLeast(0)
    fun mayAttempt(state: String, nextRetryAt: Long, now: Long): Boolean = state != "failed" || now >= nextRetryAt
    fun remainingSummaryRounds(total: Int, retained: Int, processed: Int): Int =
        (total - retained - processed).coerceAtLeast(0)
}
