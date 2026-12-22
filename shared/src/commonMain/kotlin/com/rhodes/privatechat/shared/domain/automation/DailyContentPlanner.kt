package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 自动内容（每日固定动态 + 主动私聊）的**确定性**计划器（H4-A1 / shared 层）。
 *
 * 设计目标（对齐 `docs/敲敲-自动内容与主动消息-开发计划书-v1.md` §3.2）：
 * - **同输入同结果**：所有随机决策都来自 `stableHash(seed)`（FNV-1a 64），不用平台 `random()`，
 *   因此在 iOS/Android/macOS 与重跑之间完全一致，便于诊断与幂等重放。
 * - **零 schema 变更**：计划本体以 JSON 存 `settings["daily_plan_<cycle>"]`，
 *   `settings["daily_content_planned_<cycle>"]` 记录「今天已排过」；`daily_deliveries` 只做跨进程去重。
 * - **纯计算**：`plan()` 不读 DB、不读全局设置，全部输入由 [DailyPlanSettings] 快照提供。
 *
 * 说明：iOS 无 WorkManager，本对象只负责「排什么、几点排」，真正投递由
 * [ProactiveDeliveryService] 在 iOS 前台/BGTask 触发时执行。
 */
object DailyContentPlanner {

    /** 计划 JSON 的 settings 键前缀（后接 cycleId，形如 `2026-12-05`）。 */
    const val PLAN_KEY_PREFIX = "daily_plan_"
    /** 「本 cycle 已生成计划」标记键前缀。 */
    const val PLANNED_FLAG_PREFIX = "daily_content_planned_"

    const val KIND_MOMENT = "moment"
    const val KIND_PRIVATE = "private"
    const val KIND_PRIVATE_SECOND = "private_second"
    const val KIND_FOLLOW_UP = "follow_up"

    const val STATUS_PENDING = "pending"
    const val STATUS_RUNNING = "running"
    // Older plans and moments lack an atomic delivery receipt and are not safe to replay.
    const val STATUS_RECOVERABLE_RUNNING = "recoverable_running"
    const val DELIVERY_LEASE_MS = 10 * 60_000L
    const val STATUS_SUCCEEDED = "succeeded"
    const val STATUS_SKIPPED = "skipped"
    const val STATUS_FAILED = "failed"

    internal const val MINUTE_MS = 60_000L
    internal const val HOUR_MS = 60 * MINUTE_MS
    internal const val DAY_MS = 24 * HOUR_MS

    /** 第二句与第一句的最小间隔（分钟）。 */
    const val SECOND_MESSAGE_MIN_GAP_MINUTES = 45
    /** 第二句相对第一句的确定性抖动上限（毫秒）：45min + hash%3h。 */
    private const val SECOND_MESSAGE_JITTER_MS = 3 * HOUR_MS
    /** 补句相对第一句的最小间隔（分钟）。 */
    const val FOLLOW_UP_MIN_MINUTES = 3
    /** 补句相对第一句的抖动范围：3 + hash%8 → 3~10 分钟。 */
    private const val FOLLOW_UP_JITTER_SPAN = 8
    /** 补一句仅在主动消息之后 30 分钟内有效（与参考实现 FOLLOW_UP_WINDOW_MS 对齐）。 */
    const val FOLLOW_UP_WINDOW_MS = 30 * MINUTE_MS

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ------------------------------------------------------------------
    // 数据模型
    // ------------------------------------------------------------------

    @Serializable
    data class DailyPlanEntry(
        val id: String,
        val operatorId: String,
        val operatorName: String = "",
        /** moment / private / private_second / follow_up */
        val kind: String,
        val at: Long,
        val status: String = STATUS_PENDING,
        val reason: String = "",
    )

    @Serializable
    data class DailyPlan(
        val cycle: String,
        val entries: List<DailyPlanEntry> = emptyList(),
    )

    /**
     * 计划生成所需的设置快照（纯数据，便于单测构造固定输入）。
     *
     * `operatorMsgPermission` / `operatorDynPermission` 默认全 true；生产由
     * [fromSettings] 注入真实权限，测试可省略。
     */
    data class DailyPlanSettings(
        val dailyMomentTarget: Int = 0,
        val idleProactiveChatEnabled: Boolean = false,
        val dailyProactiveChance: Int = 0,
        val dailyProactiveMax: Int = 0,
        val proactivePerOperatorDailyMax: Int = 1,
        val proactiveFollowUpChance: Int = 0,
        val quietHoursEnabled: Boolean = false,
        val quietHoursStart: Int = 1,
        val quietHoursEnd: Int = 9,
        /** 正在派遣中的角色 id（不安排主动私聊）。 */
        val dispatchedOperatorIds: Set<String> = emptySet(),
        /** 有会话上下文的角色 id；null 表示不做限制（测试常用）。 */
        val contextOperatorIds: Set<String>? = null,
        val operatorMsgPermission: (String) -> Boolean = { true },
        val operatorDynPermission: (String) -> Boolean = { true },
        /** 分发对象模式：`all` / `selected`。 */
        val targetMode: String = "all",
        /** 指定分发的角色 id（`targetMode == selected` 时生效；用于主动私聊）。 */
        val targetOperatorIds: Set<String> = emptySet(),
        /** 每日固定动态的分发对象模式（all/selected），与主动私聊独立。 */
        val momentTargetMode: String = "all",
        /** 每日固定动态的指定角色 id。 */
        val momentTargetOperatorIds: Set<String> = emptySet(),
    ) {
        companion object {
            /** 从真实 [SettingsRepository] 组装修剪后的快照（session/dispatch 由调用方提供）。 */
            fun fromSettings(
                settings: SettingsRepository,
                dispatchedOperatorIds: Set<String>,
                contextOperatorIds: Set<String>?,
            ): DailyPlanSettings = DailyPlanSettings(
                dailyMomentTarget = if (settings.dailyAutoMomentEnabled) settings.dailyMomentTarget else 0,
                idleProactiveChatEnabled = settings.idleProactiveChatEnabled,
                dailyProactiveChance = settings.dailyProactiveChance,
                dailyProactiveMax = settings.dailyProactiveMax,
                proactivePerOperatorDailyMax = settings.proactivePerOperatorDailyMax,
                proactiveFollowUpChance = settings.proactiveFollowUpChance,
                quietHoursEnabled = settings.quietHoursEnabled,
                quietHoursStart = settings.quietHoursStart,
                quietHoursEnd = settings.quietHoursEnd,
                dispatchedOperatorIds = dispatchedOperatorIds,
                contextOperatorIds = contextOperatorIds,
                operatorMsgPermission = { id -> settings.getOperatorMsgPermission(id) },
                operatorDynPermission = { id -> settings.getOperatorDynPermission(id) },
                targetMode = settings.autoContentTargetMode,
                targetOperatorIds = settings.autoContentTargetOperators,
                momentTargetMode = settings.momentTargetMode,
                momentTargetOperatorIds = settings.momentTargetOperators,
            )
        }
    }

    // ------------------------------------------------------------------
    // 时间工具
    // ------------------------------------------------------------------

    private fun pad2(value: Int): String = value.toString().padStart(2, '0')

    /** 北京自然日 id，`yyyy-MM-dd`。 */
    fun cycleId(nowMs: Long, tz: String = "Asia/Shanghai"): String {
        val dt = Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(TimeZone.of(tz))
        return "${dt.year}-${pad2(dt.monthNumber)}-${pad2(dt.dayOfMonth)}"
    }

    /** cycle 起点的毫秒时间戳（该自然日 00:00 本地时间）。 */
    fun cycleStartMs(nowMs: Long, tz: String = "Asia/Shanghai"): Long {
        val zone = TimeZone.of(tz)
        val date = Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(zone).date
        return date.atStartOfDayIn(zone).toEpochMilliseconds()
    }

    /** `HH:mm`（计划诊断/预览用）。 */
    fun timeLabel(atMs: Long, tz: String = "Asia/Shanghai"): String {
        val dt = Instant.fromEpochMilliseconds(atMs).toLocalDateTime(TimeZone.of(tz))
        return "${pad2(dt.hour)}:${pad2(dt.minute)}"
    }

    // ------------------------------------------------------------------
    // 确定性哈希 / 概率
    // ------------------------------------------------------------------

    /** FNV-1a 64 位哈希，返回非负 Long；跨平台稳定，用于所有「随机」决策。 */
    internal fun stableHash(input: String): Long {
        var hash = 0xcbf29ce484222325uL
        for (ch in input) {
            hash = hash xor ch.code.toULong()
            hash *= 0x100000001b3uL
        }
        return (hash and Long.MAX_VALUE.toULong()).toLong()
    }

    private fun rollPercent(seed: String, percent: Int): Boolean {
        if (percent <= 0) return false
        if (percent >= 100) return true
        return (stableHash(seed) % 100L) < percent
    }

    // ------------------------------------------------------------------
    // 计划生成（确定性）
    // ------------------------------------------------------------------

    /**
     * 生成当日计划。同 [nowMs]/[operators]/[settings] 输入必然得到完全相同的输出。
     */
    fun plan(
        nowMs: Long,
        operators: List<Operator>,
        settings: DailyPlanSettings,
        tz: String = "Asia/Shanghai",
    ): DailyPlan {
        val cycle = cycleId(nowMs, tz)
        val start = cycleStartMs(nowMs, tz)
        val end = start + DAY_MS
        val entries = mutableListOf<DailyPlanEntry>()

        /** 分发对象过滤：全部 → 通过；仅指定 → 必须在集合内（集合为空则谁都不发）。 */
        fun targetAllows(operatorId: String): Boolean =
            settings.targetMode != "selected" || operatorId in settings.targetOperatorIds

        /** 每日固定动态的分发对象过滤（与主动私聊独立）。 */
        fun momentTargetAllows(operatorId: String): Boolean =
            settings.momentTargetMode != "selected" || operatorId in settings.momentTargetOperatorIds

        // 1) 每日固定动态：每个有动态权限的角色 × dailyMomentTarget，本日剩余时段均匀铺开。
        if (settings.dailyMomentTarget > 0) {
            operators
                .filter { settings.operatorDynPermission(it.id) && momentTargetAllows(it.id) }
                .sortedBy { it.id }
                .forEach { op ->
                    repeat(settings.dailyMomentTarget) { index ->
                        val seed = "moment:${op.id}:$index"
                        val at = scheduledTime(start, end, seed, nowMs)
                        entries += DailyPlanEntry(
                            id = "moment:${op.id}:$index",
                            operatorId = op.id,
                            operatorName = op.name,
                            kind = KIND_MOMENT,
                            at = at,
                        )
                    }
                }
        }

        // 2) 主动私聊候选
        if (settings.idleProactiveChatEnabled && settings.dailyProactiveMax > 0) {
            val candidates = operators
                .filter { op ->
                    settings.operatorMsgPermission(op.id) &&
                        targetAllows(op.id) &&
                        op.id !in settings.dispatchedOperatorIds &&
                        (settings.contextOperatorIds?.contains(op.id) ?: true) &&
                        rollPercent("chance:$cycle:${op.id}", settings.dailyProactiveChance)
                }
                // 用哈希排序代替 shuffle，保证确定性且每天不同。
                .sortedBy { stableHash("candidate:$cycle:${it.id}") }

            val budget = proactiveBudgetFor(end - nowMs, settings.dailyProactiveMax)
            val perOperatorMax = settings.proactivePerOperatorDailyMax.coerceAtLeast(1)
            // 约四分之一额度留给「同一角色第二句」，其余给不同角色（与参考实现一致）。
            val secondSlots = if (perOperatorMax >= 2 && budget >= 4) (budget * 25 / 100).coerceAtLeast(1) else 0
            val speakerSlots = (budget - secondSlots).coerceAtLeast(1)
            val speakers = candidates.take(speakerSlots.coerceAtMost(candidates.size))

            val firstDeliveries = mutableListOf<Pair<String, Long>>()
            speakers.forEach { op ->
                val seed = "private:$cycle:${op.id}"
                val at = avoidQuietHours(scheduledTime(start, end, seed, nowMs), end, settings, nowMs, tz)
                firstDeliveries += op.id to at
                entries += DailyPlanEntry(
                    id = "private:${op.id}:0",
                    operatorId = op.id,
                    operatorName = op.name,
                    kind = KIND_PRIVATE,
                    at = at,
                )
            }

            // 3) 第二句：第一句 + 45min + hash%3h，且至少 +22.5min。
            firstDeliveries
                .sortedBy { stableHash("second:$cycle:${it.first}") }
                .take(secondSlots.coerceAtMost(firstDeliveries.size))
                .forEach { (opId, firstAt) ->
                    val jitter = SECOND_MESSAGE_MIN_GAP_MINUTES * MINUTE_MS +
                        (stableHash("secondOffset:$cycle:$opId") % SECOND_MESSAGE_JITTER_MS)
                    val raw = (firstAt + jitter).coerceAtMost(end - 10 * MINUTE_MS)
                    val at = avoidQuietHours(raw, end, settings, nowMs, tz)
                    if (at >= firstAt + SECOND_MESSAGE_MIN_GAP_MINUTES * MINUTE_MS / 2) {
                        entries += DailyPlanEntry(
                            id = "private:$opId:1",
                            operatorId = opId,
                            operatorName = operators.firstOrNull { it.id == opId }?.name ?: opId,
                            kind = KIND_PRIVATE_SECOND,
                            at = at,
                        )
                    }
                }

            // 4) 补一句：第一句 + 3~10min，概率 proactiveFollowUpChance；投递时用户已回复则跳过。
            if (settings.proactiveFollowUpChance > 0) {
                firstDeliveries.forEach { (opId, firstAt) ->
                    if (!rollPercent("followUp:$cycle:$opId", settings.proactiveFollowUpChance)) return@forEach
                    val delay = (FOLLOW_UP_MIN_MINUTES +
                        (stableHash("followDelay:$cycle:$opId") % FOLLOW_UP_JITTER_SPAN)) * MINUTE_MS
                    val at = avoidQuietHours(firstAt + delay, end, settings, nowMs, tz)
                    if (at <= end - 5 * MINUTE_MS) {
                        entries += DailyPlanEntry(
                            id = "followUp:$opId",
                            operatorId = opId,
                            operatorName = operators.firstOrNull { it.id == opId }?.name ?: opId,
                            kind = KIND_FOLLOW_UP,
                            at = at,
                        )
                    }
                }
            }
        }

        return DailyPlan(cycle = cycle, entries = entries.sortedWith(compareBy({ it.at }, { it.id })))
    }

    /**
     * 当天剩余时间不足以自然铺开消息时收缩配额：
     * ≤2h → min(2,max)；≤6h → min(4,max)；否则 max。
     */
    internal fun proactiveBudgetFor(remainingMs: Long, configuredMax: Int): Int = when {
        remainingMs <= 2 * HOUR_MS -> minOf(2, configuredMax)
        remainingMs <= 6 * HOUR_MS -> minOf(4, configuredMax)
        else -> configuredMax
    }

    /**
     * 在 [start, end) 内按 seed 确定性铺开一个时刻。
     * 若算出的时刻已过（例如晚上才首次生成计划），把逾期项铺到「现在之后」的剩余时段，避免扎堆连发。
     */
    internal fun scheduledTime(start: Long, end: Long, seed: String, nowMs: Long): Long {
        val span = end - start - HOUR_MS
        if (span <= 0L) return maxOf(nowMs, start)
        val offset = stableHash("slot:$seed") % span
        val planned = start + 30 * MINUTE_MS + offset
        if (planned >= nowMs) return planned

        val recoveryStart = nowMs + 5 * MINUTE_MS
        val recoveryEnd = end - 10 * MINUTE_MS
        if (recoveryEnd <= recoveryStart) return recoveryStart
        return recoveryStart + (stableHash("recover:$seed") % (recoveryEnd - recoveryStart))
    }

    /** 该时刻是否落在免打扰时段。 */
    internal fun isQuietHour(atMs: Long, settings: DailyPlanSettings, tz: String): Boolean {
        if (!settings.quietHoursEnabled) return false
        val start = settings.quietHoursStart
        val end = settings.quietHoursEnd
        if (start == end) return false
        val hour = Instant.fromEpochMilliseconds(atMs).toLocalDateTime(TimeZone.of(tz)).hour
        return if (start < end) hour in start until end else hour >= start || hour < end
    }

    /** 落在免打扰时段时顺延到 quietHoursEnd 之后（确定性、夹在本日内）。 */
    internal fun avoidQuietHours(
        at: Long,
        cycleEnd: Long,
        settings: DailyPlanSettings,
        nowMs: Long,
        tz: String,
    ): Long {
        if (!isQuietHour(at, settings, tz)) return at
        val zone = TimeZone.of(tz)
        val date = Instant.fromEpochMilliseconds(at).toLocalDateTime(zone).date
        var candidate = date.atStartOfDayIn(zone).toEpochMilliseconds() + settings.quietHoursEnd * HOUR_MS
        if (candidate <= at) candidate += DAY_MS
        // 10~49 分的确定性错峰，避免顺延后的消息挤在同一分钟。
        candidate += (10 + ((at / MINUTE_MS) % 40).toInt()) * MINUTE_MS
        return candidate.coerceAtMost(cycleEnd - 10 * MINUTE_MS).coerceAtLeast(nowMs + 2 * MINUTE_MS)
    }

    // ------------------------------------------------------------------
    // 存储 / 生命周期
    // ------------------------------------------------------------------

    fun planKey(cycle: String): String = "$PLAN_KEY_PREFIX$cycle"

    fun plannedFlagKey(cycle: String): String = "$PLANNED_FLAG_PREFIX$cycle"

    fun loadPlan(settings: SettingsRepository, cycle: String): DailyPlan? {
        val raw = settings.getString(planKey(cycle), "")
        if (raw.isBlank()) return null
        return runCatching { json.decodeFromString<DailyPlan>(raw) }.getOrNull()
    }

    fun savePlan(settings: SettingsRepository, plan: DailyPlan) {
        settings.putString(planKey(plan.cycle), json.encodeToString(plan))
        settings.putBoolean(plannedFlagKey(plan.cycle), true)
    }

    /**
     * 命中「今天已排过」标记则直接返回现有计划；否则生成并落 settings。
     * 总开关关闭时返回 null（不生成、不写标记）。
     */
    fun planIfNeeded(
        nowMs: Long,
        operators: List<Operator>,
        settings: SettingsRepository,
        planSettings: DailyPlanSettings,
        tz: String = "Asia/Shanghai",
    ): DailyPlan? {
        if (!settings.autoAiEnabled) return null
        val cycle = cycleId(nowMs, tz)
        if (settings.getBoolean(plannedFlagKey(cycle), false)) {
            loadPlan(settings, cycle)?.let { return it }
        }
        val plan = plan(nowMs, operators, planSettings, tz)
        savePlan(settings, plan)
        return plan
    }

    /** 用户保存自动内容设置后：清掉当天计划与标记，按新设置重排。 */
    fun rebuildTodayPlan(
        nowMs: Long,
        operators: List<Operator>,
        settings: SettingsRepository,
        planSettings: DailyPlanSettings,
        tz: String = "Asia/Shanghai",
    ): DailyPlan? {
        if (!settings.autoAiEnabled) return null
        val cycle = cycleId(nowMs, tz)
        settings.remove(planKey(cycle))
        settings.remove(plannedFlagKey(cycle))
        return planIfNeeded(nowMs, operators, settings, planSettings, tz)
    }

    /** A replaced database may have no receipt for deliveries planned against the old data. */
    fun invalidateAfterDatabaseRestore(settings: SettingsRepository, cycle: String) {
        val plan = loadPlan(settings, cycle) ?: return
        val entries = plan.entries.map { entry ->
            when (entry.status) {
                STATUS_PENDING, STATUS_RUNNING, STATUS_RECOVERABLE_RUNNING ->
                    entry.copy(status = STATUS_SKIPPED, reason = "database_restored")
                else -> entry
            }
        }
        if (entries != plan.entries) savePlan(settings, plan.copy(entries = entries))
    }

    /** 更新某条目的状态/原因并重写计划；返回更新后的计划（找不到返回 null）。 */
    fun markEntry(
        settings: SettingsRepository,
        cycle: String,
        entryId: String,
        status: String,
        reason: String = "",
    ): DailyPlan? {
        val plan = loadPlan(settings, cycle) ?: return null
        val updated = plan.copy(
            entries = plan.entries.map {
                if (it.id == entryId) it.copy(status = status, reason = reason) else it
            },
        )
        savePlan(settings, updated)
        return updated
    }

    fun nextAttemptAt(entry: DailyPlanEntry): Long? = when (entry.status) {
        STATUS_PENDING -> entry.at
        STATUS_RECOVERABLE_RUNNING -> entry.reason.toLongOrNull()
            ?.takeIf { it in entry.at..(Long.MAX_VALUE - DELIVERY_LEASE_MS) }
            ?.plus(DELIVERY_LEASE_MS)
        else -> null
    }

    /** Includes interrupted private deliveries after their database claim can expire. */
    fun dueEntries(plan: DailyPlan, nowMs: Long): List<DailyPlanEntry> =
        plan.entries.filter { nextAttemptAt(it)?.let { at -> at <= nowMs } == true }.sortedBy { it.at }

    /** 未来 [withinMs] 内到期的 pending 条目。 */
    fun upcoming(plan: DailyPlan, nowMs: Long, withinMs: Long): List<DailyPlanEntry> =
        plan.entries
            .filter { it.status == STATUS_PENDING && it.at > nowMs && it.at <= nowMs + withinMs }
            .sortedBy { it.at }

    // ------------------------------------------------------------------
    // 运行期计数器（存 settings，避免任何 schema 变更）
    // ------------------------------------------------------------------

    fun sentCountKey(cycle: String): String = "daily_content_private_sent_$cycle"

    fun perOperatorSentKey(cycle: String, operatorId: String): String =
        "daily_content_private_op_${cycle}_$operatorId"

    fun sentToday(settings: SettingsRepository, cycle: String): Int =
        settings.getInt(sentCountKey(cycle), 0)

    fun perOperatorSentToday(settings: SettingsRepository, cycle: String, operatorId: String): Int =
        settings.getInt(perOperatorSentKey(cycle, operatorId), 0)

    /** 成功投递后累加当日总量与单角色量。 */
    fun recordSent(settings: SettingsRepository, cycle: String, operatorId: String) {
        settings.putInt(sentCountKey(cycle), sentToday(settings, cycle) + 1)
        settings.putInt(
            perOperatorSentKey(cycle, operatorId),
            perOperatorSentToday(settings, cycle, operatorId) + 1,
        )
    }
}

/**
 * 计划诊断快照（供设置页「计划诊断」子页 / `AutomationBridge.diagnosticsJson()`）。
 *
 * 只读 settings（计划 JSON + 计数器），不触发任何 DB 查询，可在主线程安全调用。
 */
object AutomationDiagnostics {

    private val json = Json { encodeDefaults = true }

    @Serializable
    data class Snapshot(
        val cycle: String,
        val now: Long,
        val enabled: Boolean,
        val planned: Boolean,
        val entryCount: Int,
        val counts: Counts,
        val budget: Budget,
        val entries: List<Entry>,
    ) {
        @Serializable
        data class Counts(
            val pending: Int = 0,
            val running: Int = 0,
            val succeeded: Int = 0,
            val skipped: Int = 0,
            val failed: Int = 0,
        )

        @Serializable
        data class Budget(
            val sentToday: Int = 0,
            val dailyMax: Int = 0,
            val perOperatorMax: Int = 0,
        )

        @Serializable
        data class Entry(
            val id: String,
            val operatorId: String,
            val operatorName: String,
            val kind: String,
            val at: Long,
            val atLabel: String,
            val status: String,
            val reason: String,
        )
    }

    fun build(
        settings: SettingsRepository,
        nowMs: Long,
        tz: String = "Asia/Shanghai",
    ): Snapshot {
        val cycle = DailyContentPlanner.cycleId(nowMs, tz)
        val plan = DailyContentPlanner.loadPlan(settings, cycle)
        val planned = settings.getBoolean(DailyContentPlanner.plannedFlagKey(cycle), false)
        val entries = (plan?.entries ?: emptyList()).map { entry ->
            Snapshot.Entry(
                id = entry.id,
                operatorId = entry.operatorId,
                operatorName = entry.operatorName,
                kind = entry.kind,
                at = entry.at,
                atLabel = DailyContentPlanner.timeLabel(entry.at, tz),
                status = entry.status,
                reason = entry.reason,
            )
        }
        val counts = Snapshot.Counts(
            pending = entries.count { it.status == DailyContentPlanner.STATUS_PENDING },
            running = entries.count {
                it.status == DailyContentPlanner.STATUS_RUNNING ||
                    it.status == DailyContentPlanner.STATUS_RECOVERABLE_RUNNING
            },
            succeeded = entries.count { it.status == DailyContentPlanner.STATUS_SUCCEEDED },
            skipped = entries.count { it.status == DailyContentPlanner.STATUS_SKIPPED },
            failed = entries.count { it.status == DailyContentPlanner.STATUS_FAILED },
        )
        return Snapshot(
            cycle = cycle,
            now = nowMs,
            enabled = settings.autoAiEnabled,
            planned = planned,
            entryCount = entries.size,
            counts = counts,
            budget = Snapshot.Budget(
                sentToday = DailyContentPlanner.sentToday(settings, cycle),
                dailyMax = settings.dailyProactiveMax,
                perOperatorMax = settings.proactivePerOperatorDailyMax,
            ),
            entries = entries,
        )
    }

    fun toJson(settings: SettingsRepository, nowMs: Long, tz: String = "Asia/Shanghai"): String =
        json.encodeToString(Snapshot.serializer(), build(settings, nowMs, tz))

    /** 计划摘要（`planIfNeeded` 返回值）：cycle + 条目数 + 按 kind 计数。 */
    fun summaryJson(plan: DailyContentPlanner.DailyPlan): String {
        val obj = buildJsonObject {
            put("cycle", plan.cycle)
            put("entryCount", plan.entries.size)
            putJsonObject("byKind") {
                put(DailyContentPlanner.KIND_MOMENT, plan.entries.count { it.kind == DailyContentPlanner.KIND_MOMENT })
                put(DailyContentPlanner.KIND_PRIVATE, plan.entries.count { it.kind == DailyContentPlanner.KIND_PRIVATE })
                put(DailyContentPlanner.KIND_PRIVATE_SECOND, plan.entries.count { it.kind == DailyContentPlanner.KIND_PRIVATE_SECOND })
                put(DailyContentPlanner.KIND_FOLLOW_UP, plan.entries.count { it.kind == DailyContentPlanner.KIND_FOLLOW_UP })
            }
            putJsonArray("entries") {
                plan.entries.forEach { entry ->
                    add(buildJsonObject {
                        put("id", entry.id)
                        put("operatorId", entry.operatorId)
                        put("operatorName", entry.operatorName)
                        put("kind", entry.kind)
                        put("at", entry.at)
                        put("atLabel", DailyContentPlanner.timeLabel(entry.at))
                    })
                }
            }
        }
        return obj.toString()
    }
}
