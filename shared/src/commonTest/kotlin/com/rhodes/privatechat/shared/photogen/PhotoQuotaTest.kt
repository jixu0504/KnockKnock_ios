package com.rhodes.privatechat.shared.photogen

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 配额/冷却单测（0.4.0 / P0-2）。
 *
 * 覆盖三档边界：
 *  - 同会话冷却 60s：59s 拒绝、60s 放行、可配 0 关闭；
 *  - 每会话每日 6 张：第 7 张拒绝、次日零点后重置、会话之间互不影响；
 *  - 全局每小时 10 张：第 11 张拒绝、整点后重置；
 *  - 开关 `photo_gen_enabled` 默认关闭；
 *  - 设置键覆盖默认值（含越界 coerce）。
 *
 * 时钟可注入：用 [MutableClock] 精确控制冷却 / 自然日 / 小时边界。
 */
class PhotoQuotaTest {

    private class MutableClock(var instant: Instant) : Clock {
        override fun now(): Instant = instant
        fun advanceSeconds(seconds: Long) {
            instant = Instant.fromEpochMilliseconds(instant.toEpochMilliseconds() + seconds * 1_000L)
        }
    }

    private class FakeStore : PhotoQuotaStore {
        val values = mutableMapOf<String, Any>()

        @Suppress("UNCHECKED_CAST")
        private fun <T> value(key: String, default: T): T = values[key] as? T ?: default

        override fun getString(key: String, default: String): String = value(key, default)
        override fun putString(key: String, value: String) { values[key] = value }
        override fun getInt(key: String, default: Int): Int = value(key, default)
        override fun putInt(key: String, value: Int) { values[key] = value }
        override fun getLong(key: String, default: Long): Long = value(key, default)
        override fun putLong(key: String, value: Long) { values[key] = value }
        override fun getBoolean(key: String, default: Boolean): Boolean = value(key, default)
        override fun putBoolean(key: String, value: Boolean) { values[key] = value }
    }

    /** 2026-06-15 17:30 北京时间（= 09:30 UTC）。 */
    private val start = Instant.parse("2026-06-15T09:30:00Z")
    private val zone = TimeZone.of("Asia/Shanghai")

    private fun fixture(
        enabled: Boolean = true,
        cooldownSeconds: Int = 60,
        dailyPerSession: Int = 6,
        hourlyGlobal: Int = 10,
    ): Triple<PhotoQuota, FakeStore, MutableClock> {
        val store = FakeStore()
        store.putBoolean(PhotoQuotaKeys.ENABLED, enabled)
        store.putInt(PhotoQuotaKeys.COOLDOWN_SECONDS, cooldownSeconds)
        store.putInt(PhotoQuotaKeys.DAILY_PER_SESSION, dailyPerSession)
        store.putInt(PhotoQuotaKeys.HOURLY_GLOBAL, hourlyGlobal)
        val clock = MutableClock(start)
        return Triple(PhotoQuota(store, clock, zone), store, clock)
    }

    @Test
    fun defaultsMatchPlan() {
        val store = FakeStore()
        val clock = MutableClock(start)
        val quota = PhotoQuota(store, clock, zone)
        val limits = quota.limits()
        assertFalse(limits.enabled)
        assertEquals(60, limits.cooldownSeconds)
        assertEquals(6, limits.dailyPerSession)
        assertEquals(30, limits.dailyGlobal)
        assertEquals(10, limits.hourlyGlobal)

        val decision = quota.canGenerate("s1")
        assertFalse(decision.allowed)
        assertEquals(PhotoQuotaReasons.DISABLED, decision.reason)
    }

    @Test
    fun globalSwitchIsReadFromSettings() {
        val (quota, store, _) = fixture(enabled = false)
        assertFalse(quota.canGenerate("s1").allowed)
        store.putBoolean(PhotoQuotaKeys.ENABLED, true)
        assertTrue(quota.canGenerate("s1").allowed)
    }

    @Test
    fun cooldownBlocksAt59sAndAllowsAt60s() {
        val (quota, _, clock) = fixture()
        assertTrue(quota.canGenerate("s1").allowed)
        quota.recordGeneration("s1")

        clock.advanceSeconds(59)
        val cooling = quota.canGenerate("s1")
        assertFalse(cooling.allowed)
        assertEquals(PhotoQuotaReasons.COOLDOWN, cooling.reason)
        assertEquals(1_000L, cooling.retryAfterMillis)

        clock.advanceSeconds(1) // 正好 60s
        assertTrue(quota.canGenerate("s1").allowed)
    }

    @Test
    fun cooldownIsPerSession() {
        val (quota, _, _) = fixture()
        quota.recordGeneration("s1")
        assertFalse(quota.canGenerate("s1").allowed)
        assertTrue(quota.canGenerate("s2").allowed)
    }

    @Test
    fun zeroCooldownDisablesCooldownGate() {
        val (quota, _, _) = fixture(cooldownSeconds = 0)
        repeat(3) {
            assertTrue(quota.canGenerate("s1").allowed, "第 ${it + 1} 次")
            quota.recordGeneration("s1")
        }
    }

    @Test
    fun dailyLimitBlocksSeventhAndResetsNextNaturalDay() {
        val (quota, _, clock) = fixture(cooldownSeconds = 0)
        repeat(6) {
            assertTrue(quota.canGenerate("s1").allowed, "第 ${it + 1} 张应放行")
            quota.recordGeneration("s1")
        }
        val blocked = quota.canGenerate("s1")
        assertFalse(blocked.allowed)
        assertEquals(PhotoQuotaReasons.DAILY_LIMIT, blocked.reason)
        assertEquals(6, blocked.usedToday)
        assertEquals(0L, blocked.retryAfterMillis)

        // 北京时间次日零点后重置（17:30 → 次日 00:30）。
        clock.advanceSeconds(7 * 3600)
        assertTrue(quota.canGenerate("s1").allowed)
        assertEquals(0, quota.canGenerate("s1").usedToday)
    }

    @Test
    fun dailyBoundaryFollowsConfiguredTimeZone() {
        // 北京 2026-06-15 23:59 = UTC 15:59；再走 2 分钟即跨自然日。
        val store = FakeStore()
        store.putBoolean(PhotoQuotaKeys.ENABLED, true)
        store.putInt(PhotoQuotaKeys.COOLDOWN_SECONDS, 0)
        store.putInt(PhotoQuotaKeys.DAILY_PER_SESSION, 1)
        val clock = MutableClock(Instant.parse("2026-06-15T15:59:00Z"))
        val quota = PhotoQuota(store, clock, zone)

        assertTrue(quota.canGenerate("s1").allowed)
        quota.recordGeneration("s1")
        assertFalse(quota.canGenerate("s1").allowed)

        clock.instant = Instant.parse("2026-06-15T16:01:00Z") // 北京 2026-06-16 00:01
        assertTrue(quota.canGenerate("s1").allowed)
    }

    @Test
    fun dailyLimitIsPerSession() {
        val (quota, _, _) = fixture(cooldownSeconds = 0, dailyPerSession = 6)
        repeat(6) { quota.recordGeneration("s1") }
        assertFalse(quota.canGenerate("s1").allowed)
        assertTrue(quota.canGenerate("s2").allowed)
        assertEquals(0, quota.canGenerate("s2").usedToday)
    }

    @Test
    fun hourlyGlobalLimitBlocksAcrossSessionsAndResetsNextHour() {
        // 10 张/小时全局：拆到 10 个不同会话避开「每会话每日 6 张」。
        val (quota, _, clock) = fixture(cooldownSeconds = 0, dailyPerSession = 20, hourlyGlobal = 10)
        repeat(10) { index ->
            val session = "s$index"
            assertTrue(quota.canGenerate(session).allowed, "第 ${index + 1} 张应放行")
            quota.recordGeneration(session)
        }
        val blocked = quota.canGenerate("fresh")
        assertFalse(blocked.allowed)
        assertEquals(PhotoQuotaReasons.HOURLY_LIMIT, blocked.reason)
        assertEquals(10, blocked.usedThisHour)

        // UTC 小时桶边界：09:30 + 1h = 10:30，进入新桶。
        clock.advanceSeconds(3600)
        assertTrue(quota.canGenerate("fresh").allowed)
        assertEquals(0, quota.canGenerate("fresh").usedThisHour)
    }

    @Test
    fun hourlyWindowIsFixedClockHour() {
        // 09:59:59 与 10:00:01 分属两个小时桶。
        val (quota, _, clock) = fixture(cooldownSeconds = 0, dailyPerSession = 20, hourlyGlobal = 1)
        clock.instant = Instant.parse("2026-06-15T09:00:00Z")
        quota.recordGeneration("s1")
        assertFalse(quota.canGenerate("s1").allowed)
        clock.instant = Instant.parse("2026-06-15T09:59:59Z")
        assertFalse(quota.canGenerate("s1").allowed)
        clock.instant = Instant.parse("2026-06-15T10:00:01Z")
        assertTrue(quota.canGenerate("s1").allowed)
    }

    @Test
    fun recordGenerationUpdatesCountersAndTimestamp() {
        val (quota, store, clock) = fixture(cooldownSeconds = 0)
        quota.recordGeneration("s1")
        quota.recordGeneration("s1")
        assertEquals(2, store.getInt(PhotoQuotaKeys.DAY_COUNT_PREFIX + "s1", 0))
        assertEquals(start.toEpochMilliseconds(), store.getLong(PhotoQuotaKeys.LAST_AT_PREFIX + "s1", 0L))
        assertEquals(2, store.getInt(PhotoQuotaKeys.HOUR_COUNT, 0))
        assertEquals(start.toEpochMilliseconds() / 3_600_000L, store.getLong(PhotoQuotaKeys.HOUR_BUCKET, 0L))
        assertEquals(2, store.getInt(PhotoQuotaKeys.GLOBAL_DAY_COUNT, 0))
        assertEquals("2026-06-15", store.getString(PhotoQuotaKeys.GLOBAL_DAY, ""))

        clock.advanceSeconds(120)
        assertEquals(2, store.getInt(PhotoQuotaKeys.DAY_COUNT_PREFIX + "s1", 0), "新的一天前计数不变")
    }

    @Test
    fun settingsValuesAreCoerced() {
        val store = FakeStore()
        store.putBoolean(PhotoQuotaKeys.ENABLED, true)
        store.putInt(PhotoQuotaKeys.COOLDOWN_SECONDS, -5)
        store.putInt(PhotoQuotaKeys.DAILY_PER_SESSION, 999)
        store.putInt(PhotoQuotaKeys.DAILY_GLOBAL, 999)
        store.putInt(PhotoQuotaKeys.HOURLY_GLOBAL, 999)
        val quota = PhotoQuota(store, MutableClock(start), zone)
        val limits = quota.limits()
        assertEquals(0, limits.cooldownSeconds)
        assertEquals(20, limits.dailyPerSession)
        assertEquals(200, limits.dailyGlobal)
        assertEquals(100, limits.hourlyGlobal)
    }

    @Test
    fun zeroDailyLimitAlwaysBlocks() {
        val (quota, _, _) = fixture(cooldownSeconds = 0, dailyPerSession = 0)
        val decision = quota.canGenerate("s1")
        assertFalse(decision.allowed)
        assertEquals(PhotoQuotaReasons.DAILY_LIMIT, decision.reason)
    }

    @Test
    fun decisionFieldsAreConsistentAcrossReasons() {
        val (quota, _, clock) = fixture(cooldownSeconds = 5, dailyPerSession = 1, hourlyGlobal = 1)
        val allowed = quota.canGenerate("s1")
        assertTrue(allowed.allowed)
        assertEquals(PhotoQuotaReasons.ALLOWED, allowed.reason)
        assertEquals(0L, allowed.retryAfterMillis)

        quota.recordGeneration("s1")
        val cooling = quota.canGenerate("s1")
        assertEquals(PhotoQuotaReasons.COOLDOWN, cooling.reason)
        assertTrue(cooling.retryAfterMillis in 1..5_000L)

        clock.advanceSeconds(6)
        val blocked = quota.canGenerate("s1")
        assertEquals(PhotoQuotaReasons.DAILY_LIMIT, blocked.reason)
        assertEquals(0L, blocked.retryAfterMillis)
        assertEquals(1, blocked.usedToday)
        assertEquals(1, blocked.usedTodayGlobal)
        assertEquals(1, blocked.usedThisHour)
    }

    // ------------------------------------------------------------------
    // 全局每日上限（2026-11 成本实测补充闸门；默认 30，0 = 不限）
    // ------------------------------------------------------------------

    @Test
    fun globalDailyLimitBlocksAt31stAndResetsNextNaturalDay() {
        val (quota, _, clock) = fixture(cooldownSeconds = 0, dailyPerSession = 20, hourlyGlobal = 100)
        // 默认全局日上限 30：两个会话分别用 20 + 10 张，会话日上限不先触发。
        repeat(20) { quota.recordGeneration("s1") }
        repeat(10) { quota.recordGeneration("s2") }

        val blocked = quota.canGenerate("s3")
        assertFalse(blocked.allowed, "第 31 张应被全局日闸拦截")
        assertEquals(PhotoQuotaReasons.GLOBAL_DAILY_LIMIT, blocked.reason)
        assertEquals(30, blocked.usedTodayGlobal)
        assertEquals(0, blocked.usedToday, "s3 自身还没用过")
        assertEquals(0L, blocked.retryAfterMillis)

        // 北京时间次日 00:30（17:30 + 7h）自动归零。
        clock.advanceSeconds(7 * 3600)
        assertTrue(quota.canGenerate("s3").allowed)
        assertEquals(0, quota.canGenerate("s3").usedTodayGlobal)
    }

    @Test
    fun globalDailyLimitZeroMeansUnlimited() {
        val store = FakeStore()
        store.putBoolean(PhotoQuotaKeys.ENABLED, true)
        store.putInt(PhotoQuotaKeys.COOLDOWN_SECONDS, 0)
        store.putInt(PhotoQuotaKeys.DAILY_PER_SESSION, 20)
        store.putInt(PhotoQuotaKeys.DAILY_GLOBAL, 0)
        store.putInt(PhotoQuotaKeys.HOURLY_GLOBAL, 100)
        val clock = MutableClock(start)
        val quota = PhotoQuota(store, clock, zone)

        repeat(20) { quota.recordGeneration("s1") }
        repeat(15) { quota.recordGeneration("s2") }
        val decision = quota.canGenerate("s3")
        assertTrue(decision.allowed, "0 = 不限，35 张后仍应允许")
        assertEquals(35, decision.usedTodayGlobal)
    }

    @Test
    fun globalDailyCounterAccumulatesAcrossSessions() {
        val (quota, _, _) = fixture(cooldownSeconds = 0, dailyPerSession = 20, hourlyGlobal = 100)
        quota.recordGeneration("s1")
        quota.recordGeneration("s1")
        quota.recordGeneration("s2")

        val decision = quota.canGenerate("s3")
        assertTrue(decision.allowed)
        assertEquals(0, decision.usedToday)
        assertEquals(3, decision.usedTodayGlobal)
        assertEquals(3, decision.usedThisHour)
    }

    @Test
    fun globalDailyBoundaryFollowsConfiguredTimeZone() {
        // 全局日闸 1 张：北京 2026-06-15 23:59 用掉后拒绝，跨到 00:01 重新允许。
        val store = FakeStore()
        store.putBoolean(PhotoQuotaKeys.ENABLED, true)
        store.putInt(PhotoQuotaKeys.COOLDOWN_SECONDS, 0)
        store.putInt(PhotoQuotaKeys.DAILY_PER_SESSION, 20)
        store.putInt(PhotoQuotaKeys.DAILY_GLOBAL, 1)
        store.putInt(PhotoQuotaKeys.HOURLY_GLOBAL, 100)
        val clock = MutableClock(Instant.parse("2026-06-15T15:59:00Z"))
        val quota = PhotoQuota(store, clock, zone)

        assertTrue(quota.canGenerate("s1").allowed)
        quota.recordGeneration("s1")
        val blocked = quota.canGenerate("s2")
        assertFalse(blocked.allowed)
        assertEquals(PhotoQuotaReasons.GLOBAL_DAILY_LIMIT, blocked.reason)

        clock.instant = Instant.parse("2026-06-15T16:01:00Z") // 北京 2026-06-16 00:01
        assertTrue(quota.canGenerate("s2").allowed)
    }
}