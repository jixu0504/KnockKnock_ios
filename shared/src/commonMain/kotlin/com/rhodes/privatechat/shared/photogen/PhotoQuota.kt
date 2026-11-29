package com.rhodes.privatechat.shared.photogen

import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * 角色照片生成 · 冷却与配额（0.4.0）。
 *
 * 四重限制（计划书 §3.1 / §5.1 + 2026-11 成本实测补充，均可由用户在设置页调整）：
 *  - 同会话冷却 [PhotoQuotaDefaults.COOLDOWN_SECONDS] 秒（默认 60s，键 `photo_gen_cooldown_seconds`）；
 *  - 每会话每自然日上限 [PhotoQuotaDefaults.DAILY_PER_SESSION] 张（默认 6，键 `photo_gen_daily_per_session`）；
 *  - **全局每自然日上限** [PhotoQuotaDefaults.DAILY_GLOBAL] 张（默认 30，键 `photo_gen_daily_global`，0 = 不限）；
 *    成本兜底：63 会话 × 6 张最坏 77.5 元/日（0.2 元/张）→ 全局日闸压到约 6 元/日；
 *  - 全局每小时上限 [PhotoQuotaDefaults.HOURLY_GLOBAL] 张（默认 10，键 `photo_gen_hourly_global`，防误触烧钱）。
 *
 * 设计：
 *  - 读写全部走 [PhotoQuotaStore] 抽象（生产实现 [SettingsPhotoQuotaStore] 落在 SettingsRepository 的 settings 键值上）；
 *  - [Clock] 与 [TimeZone] 可注入 —— 单测用可变假时钟验证冷却/自然日/小时边界，不依赖真实时间；
 *  - **不新增 DB schema**（D4）：配额只是 settings 里的几个标量键，键名带 sessionId / 日期桶 / 小时桶；
 *  - `recordGeneration` 只在 `canGenerate` 通过、且真实提交生图任务后调用，保证「失败不计费」的语义由调用方控制。
 */
object PhotoQuotaKeys {
    const val ENABLED: String = "photo_gen_enabled"
    const val COOLDOWN_SECONDS: String = "photo_gen_cooldown_seconds"
    const val DAILY_PER_SESSION: String = "photo_gen_daily_per_session"

    /** 全局每日上限（0 = 不限）。 */
    const val DAILY_GLOBAL: String = "photo_gen_daily_global"
    const val HOURLY_GLOBAL: String = "photo_gen_hourly_global"

    /** 全局当日桶日期（yyyy-mm-dd）。 */
    const val GLOBAL_DAY: String = "photo_gen_global_day"

    /** 全局当日已生成张数。 */
    const val GLOBAL_DAY_COUNT: String = "photo_gen_global_day_count"

    /** 最近一次生图时间戳（epoch millis），前缀 + sessionId。 */
    const val LAST_AT_PREFIX: String = "photo_gen_last_at_"

    /** 当日桶日期（yyyy-mm-dd），前缀 + sessionId。 */
    const val DAY_PREFIX: String = "photo_gen_day_"

    /** 当日已生成张数，前缀 + sessionId。 */
    const val DAY_COUNT_PREFIX: String = "photo_gen_day_count_"

    /** 全局小时桶（epoch hour = epochMillis / 3600000，UTC 固定桶）。 */
    const val HOUR_BUCKET: String = "photo_gen_hour_bucket"

    /** 全局当前小时已生成张数。 */
    const val HOUR_COUNT: String = "photo_gen_hour_count"
}

object PhotoQuotaDefaults {
    const val ENABLED: Boolean = false
    const val COOLDOWN_SECONDS: Int = 60
    const val DAILY_PER_SESSION: Int = 6

    /** 全局每日上限默认 30 张（约 6 元/日 @0.2 元/张），0 = 不限。 */
    const val DAILY_GLOBAL: Int = 30
    const val HOURLY_GLOBAL: Int = 10
}

object PhotoQuotaReasons {
    const val ALLOWED: String = "allowed"
    const val DISABLED: String = "disabled"
    const val COOLDOWN: String = "cooldown"
    const val DAILY_LIMIT: String = "daily_limit"
    const val GLOBAL_DAILY_LIMIT: String = "global_daily_limit"
    const val HOURLY_LIMIT: String = "hourly_limit"
}

/** 配额读写的窄存储面（生产 = settings 键值；单测 = 内存 Map）。 */
interface PhotoQuotaStore {
    fun getString(key: String, default: String): String
    fun putString(key: String, value: String)
    fun getInt(key: String, default: Int): Int
    fun putInt(key: String, value: Int)
    fun getLong(key: String, default: Long): Long
    fun putLong(key: String, value: Long)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

/** 生产实现：直接复用 SettingsRepository 的通用键值读写（不新增 Schema、不改现有方法）。 */
class SettingsPhotoQuotaStore(private val repo: SettingsRepository) : PhotoQuotaStore {
    override fun getString(key: String, default: String): String = repo.getString(key, default)
    override fun putString(key: String, value: String) = repo.putString(key, value)
    override fun getInt(key: String, default: Int): Int = repo.getInt(key, default)
    override fun putInt(key: String, value: Int) = repo.putInt(key, value)
    override fun getLong(key: String, default: Long): Long = repo.getLong(key, default)
    override fun putLong(key: String, value: Long) = repo.putLong(key, value)
    override fun getBoolean(key: String, default: Boolean): Boolean = repo.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) = repo.putBoolean(key, value)
}

/**
 * 生效中的配额参数（每次判定都从 settings 重新读，设置页保存后立即生效）。
 */
class PhotoQuotaLimits(
    val enabled: Boolean,
    val cooldownSeconds: Int,
    val dailyPerSession: Int,
    /** 全局每日上限；0 = 不限。 */
    val dailyGlobal: Int,
    val hourlyGlobal: Int,
)

/**
 * 配额判定结果。
 *
 * @property allowed 是否允许本次生图。
 * @property reason  机器可读原因（[PhotoQuotaReasons]）。
 * @property detail  中文说明（可直接进日志/诊断）。
 * @property retryAfterMillis 被冷却拦截时建议的重试等待（毫秒；其他原因为 0）。
 * @property usedToday 本会话当日已用张数。
 * @property usedTodayGlobal 全局当日已用张数。
 * @property usedThisHour 全局当前小时已用张数。
 */
class PhotoQuotaDecision(
    val allowed: Boolean,
    val reason: String,
    val detail: String,
    val retryAfterMillis: Long,
    val usedToday: Int,
    val usedTodayGlobal: Int,
    val usedThisHour: Int,
)

/**
 * 冷却 + 日配额 + 全局小时配额。
 *
 * @param store 键值存储（生产：[SettingsPhotoQuotaStore]）。
 * @param clock 可注入时钟（单测用可变假时钟）。
 * @param timeZone 「自然日」按该时区切分（默认系统时区，与用户感知一致）。
 */
class PhotoQuota(
    private val store: PhotoQuotaStore,
    private val clock: Clock = Clock.System,
    private val timeZone: TimeZone = TimeZone.currentSystemDefault(),
) {
    fun limits(): PhotoQuotaLimits = PhotoQuotaLimits(
        enabled = store.getBoolean(PhotoQuotaKeys.ENABLED, PhotoQuotaDefaults.ENABLED),
        cooldownSeconds = store.getInt(PhotoQuotaKeys.COOLDOWN_SECONDS, PhotoQuotaDefaults.COOLDOWN_SECONDS)
            .coerceIn(0, 3600),
        dailyPerSession = store.getInt(PhotoQuotaKeys.DAILY_PER_SESSION, PhotoQuotaDefaults.DAILY_PER_SESSION)
            .coerceIn(0, 20),
        dailyGlobal = store.getInt(PhotoQuotaKeys.DAILY_GLOBAL, PhotoQuotaDefaults.DAILY_GLOBAL)
            .coerceIn(0, 200),
        hourlyGlobal = store.getInt(PhotoQuotaKeys.HOURLY_GLOBAL, PhotoQuotaDefaults.HOURLY_GLOBAL)
            .coerceIn(0, 100),
    )

    /**
     * 是否允许为 [sessionId] 生成一张照片。
     * 判定顺序（2026-11 成本实测后）：总开关 → 冷却 → 本会话当日上限 → **全局当日上限** → 全局小时上限。
     */
    fun canGenerate(sessionId: String, now: Instant = clock.now()): PhotoQuotaDecision {
        val limits = limits()
        val nowMs = now.toEpochMilliseconds()
        val usedToday = sessionDayUsed(sessionId, now)
        val usedTodayGlobal = globalDayUsed(now)
        val usedThisHour = hourUsed(now)

        if (!limits.enabled) {
            return decision(
                allowed = false,
                reason = PhotoQuotaReasons.DISABLED,
                detail = "照片生成未开启（${PhotoQuotaKeys.ENABLED}=false）",
                usedToday = usedToday,
                usedTodayGlobal = usedTodayGlobal,
                usedThisHour = usedThisHour,
            )
        }

        // 1) 同会话冷却。
        val lastAt = store.getLong(PhotoQuotaKeys.LAST_AT_PREFIX + sessionId, 0L)
        val cooldownMillis = limits.cooldownSeconds * 1_000L
        if (lastAt > 0L && cooldownMillis > 0L) {
            val elapsed = nowMs - lastAt
            if (elapsed in 0 until cooldownMillis) {
                val remain = cooldownMillis - elapsed
                return decision(
                    allowed = false,
                    reason = PhotoQuotaReasons.COOLDOWN,
                    detail = "冷却中：还需 ${(remain + 999L) / 1_000L}s（冷却 ${limits.cooldownSeconds}s）",
                    retryAfterMillis = remain,
                    usedToday = usedToday,
                    usedTodayGlobal = usedTodayGlobal,
                    usedThisHour = usedThisHour,
                )
            }
        }

        // 2) 本会话每自然日上限。
        if (usedToday >= limits.dailyPerSession) {
            return decision(
                allowed = false,
                reason = PhotoQuotaReasons.DAILY_LIMIT,
                detail = "本会话今天已生成 $usedToday/${limits.dailyPerSession} 张，明天再来吧",
                usedToday = usedToday,
                usedTodayGlobal = usedTodayGlobal,
                usedThisHour = usedThisHour,
            )
        }

        // 3) 全局每自然日上限（0 = 不限）：63 个会话 × 6 张的成本兜底闸。
        if (limits.dailyGlobal > 0 && usedTodayGlobal >= limits.dailyGlobal) {
            return decision(
                allowed = false,
                reason = PhotoQuotaReasons.GLOBAL_DAILY_LIMIT,
                detail = "今天全局已生成 $usedTodayGlobal/${limits.dailyGlobal} 张，明天再来吧",
                usedToday = usedToday,
                usedTodayGlobal = usedTodayGlobal,
                usedThisHour = usedThisHour,
            )
        }

        // 4) 全局每小时上限。
        if (usedThisHour >= limits.hourlyGlobal) {
            return decision(
                allowed = false,
                reason = PhotoQuotaReasons.HOURLY_LIMIT,
                detail = "全局每小时已生成 $usedThisHour/${limits.hourlyGlobal} 张，稍后再试",
                usedToday = usedToday,
                usedTodayGlobal = usedTodayGlobal,
                usedThisHour = usedThisHour,
            )
        }

        return decision(
            allowed = true,
            reason = PhotoQuotaReasons.ALLOWED,
            detail = "允许生成（本会话今日 $usedToday/${limits.dailyPerSession}，全局今日 " +
                "$usedTodayGlobal/${if (limits.dailyGlobal == 0) "不限" else limits.dailyGlobal}，" +
                "本小时 $usedThisHour/${limits.hourlyGlobal}）",
            usedToday = usedToday,
            usedTodayGlobal = usedTodayGlobal,
            usedThisHour = usedThisHour,
        )
    }

    /**
     * 记录一次成功提交的生图（冷却时间戳 + 日计数 + 小时计数）。
     * 调用时机：`canGenerate` 通过且任务已提交给供应商（避免失败也吃掉配额）。
     */
    fun recordGeneration(sessionId: String, now: Instant = clock.now()) {
        val nowMs = now.toEpochMilliseconds()
        store.putLong(PhotoQuotaKeys.LAST_AT_PREFIX + sessionId, nowMs)

        val today = localDayKey(now)
        val dayKey = PhotoQuotaKeys.DAY_PREFIX + sessionId
        val countKey = PhotoQuotaKeys.DAY_COUNT_PREFIX + sessionId
        val count = if (store.getString(dayKey, "") == today) {
            store.getInt(countKey, 0)
        } else {
            store.putString(dayKey, today)
            0
        }
        store.putInt(countKey, count + 1)

        // 全局当日计数（与小时桶同一次写入，跨日自动归零）。
        val globalCount = if (store.getString(PhotoQuotaKeys.GLOBAL_DAY, "") == today) {
            store.getInt(PhotoQuotaKeys.GLOBAL_DAY_COUNT, 0)
        } else {
            store.putString(PhotoQuotaKeys.GLOBAL_DAY, today)
            0
        }
        store.putInt(PhotoQuotaKeys.GLOBAL_DAY_COUNT, globalCount + 1)

        val hourBucket = hourBucket(nowMs)
        val currentBucket = store.getLong(PhotoQuotaKeys.HOUR_BUCKET, 0L)
        val hourCount = if (currentBucket == hourBucket) store.getInt(PhotoQuotaKeys.HOUR_COUNT, 0) else 0
        store.putLong(PhotoQuotaKeys.HOUR_BUCKET, hourBucket)
        store.putInt(PhotoQuotaKeys.HOUR_COUNT, hourCount + 1)
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun sessionDayUsed(sessionId: String, now: Instant): Int {
        val today = localDayKey(now)
        val dayKey = PhotoQuotaKeys.DAY_PREFIX + sessionId
        return if (store.getString(dayKey, "") == today) {
            store.getInt(PhotoQuotaKeys.DAY_COUNT_PREFIX + sessionId, 0).coerceAtLeast(0)
        } else {
            0
        }
    }

    private fun globalDayUsed(now: Instant): Int {
        val today = localDayKey(now)
        return if (store.getString(PhotoQuotaKeys.GLOBAL_DAY, "") == today) {
            store.getInt(PhotoQuotaKeys.GLOBAL_DAY_COUNT, 0).coerceAtLeast(0)
        } else {
            0
        }
    }

    private fun hourUsed(now: Instant): Int {
        val bucket = hourBucket(now.toEpochMilliseconds())
        return if (store.getLong(PhotoQuotaKeys.HOUR_BUCKET, 0L) == bucket) {
            store.getInt(PhotoQuotaKeys.HOUR_COUNT, 0).coerceAtLeast(0)
        } else {
            0
        }
    }

    private fun localDayKey(now: Instant): String = now.toLocalDateTime(timeZone).date.toString()

    private fun hourBucket(epochMillis: Long): Long = epochMillis / 3_600_000L

    private fun decision(
        allowed: Boolean,
        reason: String,
        detail: String,
        retryAfterMillis: Long = 0L,
        usedToday: Int,
        usedTodayGlobal: Int,
        usedThisHour: Int,
    ): PhotoQuotaDecision = PhotoQuotaDecision(
        allowed = allowed,
        reason = reason,
        detail = detail,
        retryAfterMillis = retryAfterMillis,
        usedToday = usedToday,
        usedTodayGlobal = usedTodayGlobal,
        usedThisHour = usedThisHour,
    )
}