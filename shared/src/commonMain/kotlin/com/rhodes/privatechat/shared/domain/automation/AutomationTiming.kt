package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.settings.SettingsRepository

internal object AutomationTiming {
    const val MIN = 60_000L
    const val DAY = 1440 * MIN

    fun stale(entry: DailyContentPlanner.DailyPlanEntry, now: Long): Boolean {
        val age = now - entry.at
        val window = when (entry.kind) {
            DailyContentPlanner.KIND_FOLLOW_UP -> DailyContentPlanner.FOLLOW_UP_WINDOW_MS
            DailyContentPlanner.KIND_MOMENT -> 180 * MIN
            else -> 60 * MIN
        }
        return entry.at <= 0 || age !in 0 until window
    }

    /** No message text, contact names or database keys cross the notification bridge. */
    fun reminders(db: RhodesDatabase, settings: SettingsRepository, now: Long): List<Long> {
        if (!settings.autoAiEnabled || !settings.promptEngineV2Enabled ||
            !settings.getBoolean("notify_private_reply", true)) return emptyList()
        val day = NewEriduAgenda(db).day(now)
        val prefs = DailyContentPlanner.DailyPlanSettings.fromSettings(settings, emptySet(), null)
        return db.characterStateEventsQueries.outingReminders(day.toString(), (day+DAY).toString(), (day+2*DAY).toString())
            .executeAsList().asSequence().mapNotNull { row ->
                val at = row.decision_id.toLongOrNull() ?: return@mapNotNull null
                val date = row.turn_id.toLongOrNull() ?: return@mapNotNull null
                val fire = at - 10 * MIN
                if (at !in date..date+1320*MIN || fire <= now ||
                    !settings.getOperatorMsgPermission(row.character_id) ||
                    (prefs.targetMode == "selected" && row.character_id !in prefs.targetOperatorIds) ||
                    DailyContentPlanner.isQuietHour(fire,prefs,"Asia/Shanghai")) null else fire
            }.distinct().take(12).toList()
    }
}
