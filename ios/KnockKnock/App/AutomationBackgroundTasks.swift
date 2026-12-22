//
//  AutomationBackgroundTasks.swift
//  H4-B1：自动内容（每日固定动态 + 主动私聊）的后台调度与通知（0.6.0）。
//
//  口径（计划书 v1 §3.3 / §3.4）：
//  - `plan`     BGAppRefreshTask：每天早上首次触发时生成当天计划（`planIfNeeded` 幂等），
//               结束后按「最近到期条目」提交 `deliver` 任务。
//  - `deliver`  BGProcessingTask：循环 `deliverNext`（一次一条，避免长任务被系统杀），
//               每条成功后由 **Swift 层** 发本地通知（title=角色名，body=内容摘要，userInfo.sessionId）；
//               最多 3 条或剩余时间不足即停。
//  - 前台兜底：App 回前台时 `foregroundCatchUp` 后台补算 + 最多补投 2 条（Task.detached，绝不阻塞 UI）。
//  - 通知权限被拒：shared 已落库（未读 +1 / 会话预览），只是**不弹通知**；诊断页显示降级说明。
//
//  与 `A7BackgroundRefresh.swift` 同构：模拟器上 `BGTaskScheduler.submit` 一律失败（平台限制），
//  只记日志并降级前台补投；真机系统调 launchHandler 时走同一执行体。
//
//  线程：`planIfNeeded` / `diagnosticsJson` / `nextDueAt` 为同步且读 DB/settings，
//  这里全部在后台 Task / BGTask 队列执行；`deliverNext` 用异步回调，回调经 continuation 转 async。
//

import Foundation
import UserNotifications
@preconcurrency import Shared

#if os(iOS)
import BackgroundTasks
#endif

// MARK: - 诊断 JSON 模型（与 shared `AutomationDiagnostics.Snapshot` 对齐）

struct AutomationDiagnosticsSnapshot: Decodable {
    struct Counts: Decodable {
        let pending: Int
        let running: Int
        let succeeded: Int
        let skipped: Int
        let failed: Int
    }

    struct Budget: Decodable {
        let sentToday: Int
        let dailyMax: Int
        let perOperatorMax: Int
    }

    struct Entry: Decodable, Identifiable {
        let id: String
        let operatorId: String
        let operatorName: String
        let kind: String
        let at: Int64
        let atLabel: String
        let status: String
        let reason: String
    }

    let cycle: String
    let now: Int64
    let enabled: Bool
    let planned: Bool
    let entryCount: Int
    let counts: Counts
    let budget: Budget
    let entries: [Entry]
}

enum AutomationDiagnosticsLoader {
    /// 解析 shared `diagnosticsJson()` 输出；空串 / 非 JSON 返回 nil。
    static func parse(_ json: String) -> AutomationDiagnosticsSnapshot? {
        guard let data = json.data(using: .utf8), !data.isEmpty else { return nil }
        return try? JSONDecoder().decode(AutomationDiagnosticsSnapshot.self, from: data)
    }

    /// 同步读取并解析（**调用方必须已在后台队列**）。
    static func load(bridge: AutomationBridge) -> AutomationDiagnosticsSnapshot? {
        parse(bridge.diagnosticsJson())
    }

    /// UI 用：把同步读 settings 的 `diagnosticsJson()` 放到后台队列，避免阻塞主线程。
    static func loadAsync() async -> AutomationDiagnosticsSnapshot? {
        let bridge = await AppGraphClient.shared.automationBridge
        return await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(returning: load(bridge: bridge))
            }
        }
    }
}

// MARK: - BGTask 调度

enum AutomationBackgroundTasks {
    /// 当前安装的 Bundle ID 决定后台任务命名空间（正式版 / Beta 各自独立）：
    /// 正式版 → `com.xsbcjx.knockknock.automation.{plan,deliver}`；
    /// Beta 版 → `com.xsbcjx.knockknock.beta.automation.{plan,deliver}`。
    /// 必须与对应 Info.plist / Info-Beta.plist 的 `BGTaskSchedulerPermittedIdentifiers` 一致，
    /// 否则 `BGTaskScheduler.register` 会失败。
    static let bundleIdentifier = Bundle.main.bundleIdentifier ?? "com.xsbcjx.knockknock"

    /// Info.plist `BGTaskSchedulerPermittedIdentifiers` 必须同时包含这两个标识符。
    static let planIdentifier = "\(bundleIdentifier).automation.plan"
    static let deliverIdentifier = "\(bundleIdentifier).automation.deliver"

    /// plan 任务每次结束后重排的兜底间隔（15 分钟；真正的投递靠 deliver 任务）。
    private static let planRescheduleInterval: TimeInterval = 15 * 60
    /// deliver 任务最多投几条 / 单次时间预算（秒）。
    private static let deliverBatchLimit = 3
    private static let deliverTimeBudget: TimeInterval = 20
    /// 前台补投上限（计划书 §3.4）。
    private static let foregroundBatchLimit = 2
    private static let foregroundTimeBudget: TimeInterval = 15

    // MARK: 注册 / 提交

    /// App 启动时调用（必须在 `application(_:didFinishLaunchingWithOptions:)` 早期注册）。
    static func register() {
        _ = NotificationCenter.default.addObserver(forName: Notification.Name("knockknock.schedule.changed"),
            object: nil, queue: nil) { _ in refreshSchedule() }
        #if os(iOS)
        let planOK = BGTaskScheduler.shared.register(
            forTaskWithIdentifier: planIdentifier,
            using: nil
        ) { task in
            handlePlan(task: task)
        }
        let deliverOK = BGTaskScheduler.shared.register(
            forTaskWithIdentifier: deliverIdentifier,
            using: nil
        ) { task in
            handleDeliver(task: task)
        }
        NSLog(
            "[KnockKnock][Auto][BG] register plan=%@ ok=%d deliver=%@ ok=%d",
            planIdentifier, planOK ? 1 : 0, deliverIdentifier, deliverOK ? 1 : 0
        )
        #else
        NSLog("[KnockKnock][Auto][BG] register skipped（macOS 无 BGTaskScheduler，降级前台补投）")
        #endif
    }

    /// 提交下一次 plan 刷新（机会型；失败只记日志，不影响前台补投）。
    static func schedulePlan(earliestAfter seconds: TimeInterval = 15 * 60) {
        #if os(iOS)
        let request = BGAppRefreshTaskRequest(identifier: planIdentifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: max(seconds, 60))
        do {
            try BGTaskScheduler.shared.submit(request)
            NSLog("[KnockKnock][Auto][BG] plan submit ok earliest=+%.0fs", seconds)
        } catch {
            NSLog("[KnockKnock][Auto][BG] plan submit failed（降级前台补投）err=%@", error.localizedDescription)
        }
        #endif
    }

    /// 提交在下一次到期条目附近执行 deliver 任务。
    static func scheduleDeliver(at date: Date) {
        #if os(iOS)
        let request = BGProcessingTaskRequest(identifier: deliverIdentifier)
        request.requiresNetworkConnectivity = true
        request.requiresExternalPower = false
        request.earliestBeginDate = max(date, Date(timeIntervalSinceNow: 60))
        do {
            try BGTaskScheduler.shared.submit(request)
            NSLog("[KnockKnock][Auto][BG] deliver submit ok at=%@", "\(request.earliestBeginDate!)")
        } catch {
            NSLog("[KnockKnock][Auto][BG] deliver submit failed（降级前台补投）err=%@", error.localizedDescription)
        }
        #endif
    }

    // MARK: 前台兜底（回 active）

    /// Reconcile on changes and lifecycle transitions only, without a polling loop.
    static func refreshSchedule() {
        Task.detached(priority: .utility) { await ReminderQueue.shared.refresh() }
    }

    private actor ReminderQueue {
        static let shared = ReminderQueue()
        private var pending = false
        private var running = false

        func refresh() async {
            pending = true
            guard !running else { return }
            running = true
            defer { running = false }
            while pending {
                pending = false
                let bridge = await AppGraphClient.shared.automationBridge
                let now = nowMs()
                let next = bridge.nextDueAt(nowMs: now)
                if next > 0 {
                    scheduleDeliver(at: Date(timeIntervalSince1970: Double(next) / 1000))
                } else {
                    #if os(iOS)
                    BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: deliverIdentifier)
                    #endif
                }
                let center = UNUserNotificationCenter.current()
                let existing = await center.pendingNotificationRequests().map(\.identifier)
                let auth = await PlatformNotifier.authorizationStatus()
                let enabled = UserDefaults.standard.object(forKey: "kk.outingAlerts") as? Bool ?? true
                let allowed = enabled && [.authorized, .provisional, .ephemeral].contains(auth)
                let times = allowed ? bridge.reminderTimes(nowMs: nowMs()) : ""
                let diff = OutingAlertDiff(times: times, existing: existing, now: nowMs())
                if !diff.remove.isEmpty { center.removePendingNotificationRequests(withIdentifiers: diff.remove) }
                for fire in diff.add {
                    if pending { break }
                    let delta = fire - nowMs()
                    guard delta > 1000 else { continue }
                    let result = await PlatformNotifier.deliver(
                        identifier: OutingAlertDiff.prefix + String(fire),
                        title: "敲敲 · 约定提醒", body: "有一个约定将在 10 分钟后开始，详情请查看原会话。",
                        delay: Double(delta) / 1000)
                    if result != nil { NSLog("[KnockKnock][Auto] reminder enqueue failed") }
                }
            }
        }
    }

    private actor DeliveryGate {
        private var active = false
        func begin() -> Bool {
            guard !active else { return false }
            active = true
            return true
        }
        func end() { active = false }
    }
    private static let deliveryGate = DeliveryGate()

    private static func prepareIfAvailable(_ bridge: AutomationBridge) async {
        guard bridge.earlyPreparationEnabled(), !Task.isCancelled,
              !ProcessInfo.processInfo.isLowPowerModeEnabled else { return }
        let delay = bridge.nextDueAt(nowMs: nowMs()) - nowMs()
        guard (30_000...300_000).contains(delay) else { return }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            bridge.prepareUpcoming { continuation.resume() }
        }
    }

    /// 前台 tick：App 一直停留前台时，BGTask 不会触发；每 60s 检查并投递至多 1 条到期项。
    static func foregroundTick() {
        Task.detached(priority: .utility) {
            let bridge = await AppGraphClient.shared.automationBridge
            guard bridge.isEnabled() else { return }
            guard bridge.dueCount(nowMs: nowMs()) > 0 else {
                await prepareIfAvailable(bridge)
                return
            }
            await run(planFirst: false, limit: 1, timeBudget: 20, recoverFirst: false, isExpired: { false })
        }
    }


    /// 回前台后台补算 + 最多补投 2 条；`Task.detached` 保证不阻塞 UI。
    ///
    /// H5（0.6.0）：回复断点恢复**不在这里**跑 —— 前台补算由 `KnockKnockApp` 的 `.active`
    /// 分支显式调用 `ReplyRecoveryTasks.runInBackground()`（先恢复、再投递），避免一次回前台跑两遍恢复。
    static func foregroundCatchUp() {
        Task.detached(priority: .utility) {
            await run(
                planFirst: true,
                limit: foregroundBatchLimit,
                timeBudget: foregroundTimeBudget,
                recoverFirst: false,
                isExpired: { false }
            )
            schedulePlan()
            await ReminderQueue.shared.refresh()
            let bridge = await AppGraphClient.shared.automationBridge
            await prepareIfAvailable(bridge)
        }
    }

    // MARK: - iOS 实现

    #if os(iOS)
    private static func handlePlan(task: BGTask) {
        guard let refresh = task as? BGAppRefreshTask else {
            task.setTaskCompleted(success: false)
            return
        }
        NSLog("[KnockKnock][Auto][BG] plan launchHandler fired")
        // 先排下一次，避免本次失败后计划断档。
        schedulePlan()
        let flag = ExpiryFlag()
        let work = Task {
            let bridge = await AppGraphClient.shared.automationBridge
            let now = nowMs()
            let summary = bridge.planIfNeeded(nowMs: now)
            NSLog("[KnockKnock][Auto][BG] plan done summaryLen=%d", summary.count)
            if !flag.expired {
                await ReminderQueue.shared.refresh()
                if !flag.expired && bridge.dueCount(nowMs: nowMs()) > 0 {
                    await run(planFirst: false, limit: 1, timeBudget: 12, recoverFirst: false,
                              isExpired: { flag.expired })
                } else if !flag.expired {
                    await prepareIfAvailable(bridge)
                }
            }
            refresh.setTaskCompleted(success: !flag.expired)
        }
        refresh.expirationHandler = {
            NSLog("[KnockKnock][Auto][BG] plan expired（前台补投兜底）")
            flag.expired = true
            work.cancel()
        }
    }

    private static func handleDeliver(task: BGTask) {
        guard let processing = task as? BGProcessingTask else {
            task.setTaskCompleted(success: false)
            return
        }
        NSLog("[KnockKnock][Auto][BG] deliver launchHandler fired")
        let flag = ExpiryFlag()
        let work = Task {
            await run(
                planFirst: false,
                limit: deliverBatchLimit,
                timeBudget: deliverTimeBudget,
                // H5：BGProcessingTask 是「App 没在前台」时的唯一机会 → 先补答中断的回复。
                recoverFirst: true,
                isExpired: { flag.expired }
            )
            // 仍有未到期条目 → 续排下一次 deliver，避免本次提前触发后链断掉。
            let bridge = await AppGraphClient.shared.automationBridge
            let next = bridge.nextDueAt(nowMs: nowMs())
            if next > 0 {
                scheduleDeliver(at: Date(timeIntervalSince1970: Double(next) / 1000))
            }
            processing.setTaskCompleted(success: !flag.expired)
        }
        processing.expirationHandler = {
            NSLog("[KnockKnock][Auto][BG] deliver expired（剩余条目前台补投）")
            flag.expired = true
            work.cancel()
        }
    }
    #endif

    // MARK: - 公共执行体

    private final class ExpiryFlag {
        var expired = false
    }

    /// 可选先补算计划，再循环投递最多 `limit` 条（每条成功后发通知）。
    ///
    /// - Parameter recoverFirst: H5 回复断点恢复开关。BG deliver 任务为 `true`（先补答中断的回复、
    ///   再做自动内容投递）；前台由 `KnockKnockApp` 显式先跑恢复，故传 `false` 避免重复。
    private static func run(
        planFirst: Bool,
        limit: Int,
        timeBudget: TimeInterval,
        recoverFirst: Bool = true,
        isExpired: () -> Bool
    ) async {
        // H5：先跑回复断点恢复（最多 2 条）—— 用户等的是「刚才没回完的那句」，优先于自动内容。
        if recoverFirst && !isExpired() {
            let recovered = await ReplyRecoveryTasks.run()
            NSLog("[KnockKnock][Auto] recovery before delivery recovered=%d", recovered)
        }
        let bridge = await AppGraphClient.shared.automationBridge
        if planFirst {
            let summary = bridge.planIfNeeded(nowMs: nowMs())
            NSLog("[KnockKnock][Auto] planIfNeeded summaryLen=%d", summary.count)
        }

        guard bridge.isEnabled(), await deliveryGate.begin() else { return }
        await drain(bridge: bridge, limit: limit, timeBudget: timeBudget, isExpired: isExpired)
        await deliveryGate.end()
    }

    private static func drain(bridge: AutomationBridge, limit: Int, timeBudget: TimeInterval, isExpired: () -> Bool) async {
        let deadline = Date(timeIntervalSinceNow: timeBudget)
        var delivered = 0
        var examined = 0
        while delivered < limit && examined < 12 && Date() < deadline && !isExpired() && !Task.isCancelled {
            examined += 1
            let now = nowMs()
            guard let before = AutomationDiagnosticsLoader.load(bridge: bridge) else {
                NSLog("[KnockKnock][Auto] diagnostics parse failed, stop")
                break
            }
            // 取最近一条 pending 且已到期；按 at 升序（与 shared dueEntries 一致）。
            let dueEntries: [AutomationDiagnosticsSnapshot.Entry] = before.entries.filter { entry in
                entry.status == "pending" && entry.at <= now
            }
            let candidate: AutomationDiagnosticsSnapshot.Entry? = dueEntries.min { lhs, rhs in
                lhs.at < rhs.at
            }
            guard candidate != nil else {
                NSLog("[KnockKnock][Auto] no due entry, stop")
                break
            }
            let succeededBefore = Set(before.entries.filter { $0.status == "succeeded" }.map(\.id))

            let error = await deliverOne(bridge: bridge, nowMs: now)
            if error != nil {
                NSLog("[KnockKnock][Auto] delivery unavailable")
                break
            }

            guard let after = AutomationDiagnosticsLoader.load(bridge: bridge) else {
                NSLog("[KnockKnock][Auto] diagnostics reload failed, stop")
                break
            }

            // 以「本次新增的 succeeded 条目」为准（避免同时间戳并列时取错通知对象）。
            if let deliveredEntry = after.entries.first(where: {
                $0.status == "succeeded" && !succeededBefore.contains($0.id)
            }) {
                await notifyDelivered(deliveredEntry)
                delivered += 1
                NSLog("[KnockKnock][Auto] delivered %d/%d", delivered, limit)
                continue
            }

            // 没有新增成功条目：可能是按策略跳过（计入不投递，继续处理下一条）。
            if after.entries.contains(where: { $0.id == candidate?.id && $0.status == "skipped" }) {
                NSLog("[KnockKnock][Auto] skipped")
                continue
            }

            NSLog("[KnockKnock][Auto] no new delivery result, stop")
            return
        }
    }

    /// `deliverNext` 异步回调 → async/await。
    private static func deliverOne(bridge: AutomationBridge, nowMs: Int64) async -> String? {
        await withCheckedContinuation { continuation in
            bridge.deliverNext(nowMs: nowMs) { error in
                continuation.resume(returning: error)
            }
        }
    }

    /// 投递成功 → 发一条本地通知（title=角色名，body=内容摘要，userInfo.sessionId）。
    /// 通知未授权时**只补投不通知**（shared 已落库，打开 App 即见未读）。
    private static func notifyDelivered(_ entry: AutomationDiagnosticsSnapshot.Entry) async {
        // 每日固定动态是公开动态，不是私聊消息：不发私聊通知（避免「通知内容与聊天对不上」）。
        if entry.kind == "moment" {
            NSLog("[KnockKnock][Auto] moment published")
            return
        }
        let bridge = await AppGraphClient.shared.automationBridge
        guard bridge.privateNotificationAllowed() else { return }
        let status = await PlatformNotifier.authorizationStatus()
        switch status {
        case .authorized, .provisional, .ephemeral:
            break
        default:
            NSLog("[KnockKnock][Auto] notification not authorized (status=%d), skip notify only", status.rawValue)
            return
        }
        let body = entry.reason.trimmingCharacters(in: .whitespacesAndNewlines)
        let preview = body.isEmpty ? "发来一条新消息" : body
        // 计划诊断里 succeeded 的 reason 即投递内容预览（shared markEntry 写入 preview.take(60)）。
        let name = entry.operatorName.trimmingCharacters(in: .whitespacesAndNewlines)
        let title = name.isEmpty ? "发来了一条消息" : "「\(name)」发来了一条消息"
        let result = await PlatformNotifier.deliver(
            title: title,
            body: preview,
            userInfo: ["sessionId": "session_\(entry.operatorId)"]
        )
        if result != nil { NSLog("[KnockKnock][Auto] notification failed") }
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}

// MARK: - H5 回复断点恢复（0.6.0）

/// H5：「回复断点恢复」的 Swift 侧驱动（shared 侧状态机见 `ReplyRecoveryService`）。
///
/// 口径（对照 Android `ManualReplyScheduler` / `ManualReplyWorker`）：
/// - Android 用 WorkManager 的 5 分钟延迟任务兜底；iOS 没有等价物 → **启动 / 回前台**时
///   由本类扫一遍 `reply_turns` 里「pending / 租约过期 running」的 turn 补答；
/// - 每条恢复都是一次真实模型生成 → 单轮严格限 [batchLimit] 条（默认 2），避免与自动内容投递抢配额/时长；
/// - 失败上限（2 次）与「中断消息置 send_failed 可删除」由 shared 保证，Swift 只读结果码；
/// - 图片 / 触屏这类时效性 turn 由 shared 直接跳过并标失败，Swift 无需区分。
///
/// 线程：`RecoveryBridge` 的构造与 `recoverUpTo` 都在 `Task.detached` / BGTask 队列里执行，
/// 主线程只等回调（回调已在 Main 队列）。
enum ReplyRecoveryTasks {
    /// 单轮上限（与计划书口径一致：最多 2 条）。
    static let batchLimit = 2

    /// 同进程内互斥：冷启动的 `.task` 与 `scenePhase == .active` 几乎同时触发，
    /// 两个恢复循环会让单轮模型调用翻倍，这里用一个 actor 闸门串行化（第二个直接跳过）。
    private actor RunGate {
        private var running = false

        func begin() -> Bool {
            if running { return false }
            running = true
            return true
        }

        func end() {
            running = false
        }
    }

    private static let gate = RunGate()

    /// 回前台 / 启动时的一次性后台恢复（`Task.detached`，绝不阻塞 UI）。
    static func runInBackground(limit: Int = batchLimit) {
        Task.detached(priority: .utility) {
            await run(limit: limit)
        }
    }

    /// 运行一轮恢复，返回实际补答条数（BGTask 内部 `await` 用）。
    @discardableResult
    static func run(limit: Int = batchLimit) async -> Int {
        guard await gate.begin() else {
            NSLog("[KnockKnock][Recovery] skip: another recovery run in progress")
            return 0
        }
        // 任何出口（含任务被取消）都放开闸门，否则本次运行会永久禁用后续恢复。
        defer { Task.detached { await gate.end() } }
        let engine = await AppGraphClient.shared.chatEngineBridge
        let bridge = RecoveryBridge(chatEngineBridge: engine)
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let summary = await recoverUpTo(bridge: bridge, nowMs: now, limit: limit)
        NSLog(
            "[KnockKnock][Recovery] run limit=%d attempted=%d recovered=%d stopped=%@ codes=%@ detail=%@",
            limit, summary.attempted, summary.recovered, summary.stopped, summary.codes, summary.detail
        )
        // 恢复/标记都改写了 chat_messages（新回复或 send_failed）→ 走既有外部变更通知，
        // 已打开的聊天页与侧栏列表立即刷新（否则用户要退出重进才看到补答）。
        if summary.attempted > 0 {
            NotificationCenter.default.post(name: .chatDataDidChangeExternally, object: nil)
        }
        return summary.recovered
    }

    /// 可恢复条数（同步读 DB，**仅后台队列**调用；供诊断/自检钩子）。
    static func recoverableCount() async -> Int {
        let engine = await AppGraphClient.shared.chatEngineBridge
        let bridge = RecoveryBridge(chatEngineBridge: engine)
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        return await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(returning: Int(bridge.recoverableCount(nowMs: now)))
            }
        }
    }

    /// 把中断 turn 的消息置 `send_failed`（可删）—— 供诊断/自检钩子显式验证。
    @discardableResult
    static func markInterruptedFailed(turnId: String) async -> Int64 {
        let engine = await AppGraphClient.shared.chatEngineBridge
        let bridge = RecoveryBridge(chatEngineBridge: engine)
        return await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(returning: bridge.markInterruptedFailed(turnId: turnId))
            }
        }
    }

    /// Kotlin `recoverUpTo(nowMs:limit:onDone:)` → async/await（回调在 Main 队列）。
    private static func recoverUpTo(
        bridge: RecoveryBridge,
        nowMs: Int64,
        limit: Int
    ) async -> (attempted: Int, recovered: Int, stopped: String, codes: String, detail: String) {
        await withCheckedContinuation { continuation in
            bridge.recoverUpTo(nowMs: nowMs, limit: Int32(limit)) { summary in
                continuation.resume(
                    returning: (
                        attempted: Int(summary.attempted),
                        recovered: Int(summary.recovered),
                        stopped: summary.stopped,
                        codes: summary.codes,
                        detail: summary.detail
                    )
                )
            }
        }
    }
}

/// The input is a list of fire times only. Never remove another notification category.
struct OutingAlertDiff {
    static let prefix = "kk.outing.v1."
    let remove: [String]
    let add: [Int64]

    init(times: String, existing: [String], now: Int64) {
        let owned = Set(existing.filter { $0.hasPrefix(Self.prefix) })
        let wanted = Set(times.split(separator: ",").compactMap { Int64($0) }.filter {
            $0 > now && $0 <= now + 172800000
        }).sorted().prefix(12)
        let identifiers = Set(wanted.map { Self.prefix + String($0) })
        remove = owned.subtracting(identifiers).sorted()
        let capacity = max(0, 60 - (existing.count - remove.count))
        add = Array(wanted.filter { !owned.contains(Self.prefix + String($0)) }.prefix(capacity))
    }
}
