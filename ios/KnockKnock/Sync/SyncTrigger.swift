//
//  SyncTrigger.swift
//  多设备同步的**统一触发点**（计划书 v1.1 §4.2 / §7.2；参考文档 §5.3 · C10）。
//
//  四个接入点由调用方（App 启动 / 窗口焦点 / 本地写操作 / 设置页）埋好，本文件负责真正的调度：
//  - `onAppLaunch`     启动即跑一轮（若已启用且已授权）；
//  - `onWindowFocus`   回前台/获得焦点：与本地写共用同一节流窗口，避免来回切窗口重复请求；
//  - `onLocalWrite`    发送/删除/改角色后：**去抖 3 秒**再跑一轮；
//  - `onManualRequest` 设置页「立即同步」：取消去抖，立即跑（manual=true 忽略「同步已关闭」开关）。
//
//  纪律（只改本文件内部，不改调用方）：
//  - 不缓存任何数据（C2），不读写 SQLite（C1），不生成 uid（C6），不碰 schema（C7）；
//  - 全局互斥：同一时刻只跑一轮；期间的新触发合并成「结束后再跑一次」；
//  - 合并完成后 `post(.chatDataDidChangeExternally)` 驱动既有刷新链路，不另建刷新机制（§4.2）。
//

import Foundation
import Shared

@MainActor
final class SyncTrigger {
    static let shared = SyncTrigger()

    private init() {}

    /// 状态回调（设置页订阅；回调在主线程）。每跑完一轮触发一次。
    var onStatusChange: ((SyncStatusItem) -> Void)?

    // 全部状态只在主线程读写（入口均为 UI/生命周期调用，SyncBridge.sync 回调也在主线程）。
    private var inFlight = false
    private var pending = false
    private var pendingManual = false
    private var pendingFull = false
    private var debounceWork: DispatchWorkItem?
    private var didProvideStore = false

    /// 首次使用时把平台文件夹实现注入 Kotlin 引擎（幂等）。
    private var bridge: SyncBridge {
        let bridge = AppGraphClient.shared.syncBridge
        if !didProvideStore {
            bridge.provideFolderStore(store: SyncFolderStoreProvider.engineStore)
            didProvideStore = true
        }
        return bridge
    }

    // MARK: - 同步接入点 1/2/3/4

    /// 同步接入点 1：App 启动。
    func onAppLaunch() {
        debounceWork?.cancel()
        debounceWork = nil
        request(manual: false)
    }

    /// 同步接入点 2：窗口获得焦点 / `scenePhase == .active`。与本地写共享节流窗口。
    func onWindowFocus() {
        debounced(after: 1.5, manual: false)
    }

    /// 同步接入点 3：本地写入后（发送 / 删除 / 角色保存）。去抖 3 秒再上传。
    func onLocalWrite() {
        debounced(after: 3.0, manual: false)
    }

    /// 同步接入点 4：设置页「立即同步」。跳过去抖，立即跑一轮。
    func onManualRequest() {
        debounceWork?.cancel()
        debounceWork = nil
        request(manual: true)
    }

    /// 诊断区「强制全量重读」：所有对端游标归 0 重放整份日志（按 uid 幂等），补回历史丢行。
    func forceFullRescan() {
        debounceWork?.cancel()
        debounceWork = nil
        request(manual: true, full: true)
    }

    // MARK: - 全量快照（iCloud 备份的上层，见 BackupSnapshot.swift）

    /// 快照结果回调（设置页订阅；主线程）。
    var onSnapshotChange: ((BackupSnapshot.Outcome) -> Void)?

    /// 每轮同步结束后检查：距上次全量快照 ≥ 24 小时就补一份。
    /// 只写不读、失败不影响聊天与发送；未选目录时静默跳过。
    private func runSnapshotIfDue() {
        guard BackupSnapshot.shared.isDue() else { return }
        let store = SyncFolderStoreProvider.engineStore
        Task { [weak self] in
            let outcome = await BackupSnapshot.shared.createSnapshot(store: store)
            self?.onSnapshotChange?(outcome)
        }
    }

    /// 设置页「立即备份」：强制生成一份，忽略 24 小时间隔。
    @discardableResult
    func onManualSnapshot() async -> BackupSnapshot.Outcome {
        let outcome = await BackupSnapshot.shared.createSnapshot(
            store: SyncFolderStoreProvider.engineStore,
            force: true
        )
        onSnapshotChange?(outcome)
        return outcome
    }

    // MARK: - 调度

    private func debounced(after seconds: TimeInterval, manual: Bool) {
        debounceWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            self?.debounceWork = nil
            self?.request(manual: manual)
        }
        debounceWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    /// 全局互斥：正在跑就把本次触发合并为「结束后再跑一次」。
    private func request(manual: Bool, full: Bool = false) {
        if inFlight {
            pending = true
            pendingManual = pendingManual || manual
            pendingFull = pendingFull || full
            return
        }
        start(manual: manual, full: full)
    }

    private func start(manual: Bool, full: Bool = false) {
        inFlight = true
        let bridge = self.bridge
        let finish: (SyncStatusSnapshot) -> Void = { [weak self] snapshot in
            guard let self else { return }
            self.inFlight = false
            let item = SyncStatusItem(dto: snapshot)
            self.onStatusChange?(item)
            // 合并完成：驱动既有刷新链路，不另建机制。
            //  - chatDataDidChangeExternally：聊天页/会话列表载入新数据
            //  - knockSessionListNeedsRefresh：Mac 两栏左栏按最新 lastTime 重排
            NotificationCenter.default.post(name: .chatDataDidChangeExternally, object: nil)
            NotificationCenter.default.post(name: .knockSessionListNeedsRefresh, object: nil)
            // 同步（增量日志）跑完后顺手检查每日全量快照：不同步也会被 onAppLaunch 带到。
            self.runSnapshotIfDue()
            if self.pending {
                let nextManual = self.pendingManual
                let nextFull = self.pendingFull
                self.pending = false
                self.pendingManual = false
                self.pendingFull = false
                self.start(manual: nextManual, full: nextFull)
            }
        }
        if full {
            bridge.resyncAll(onDone: finish)
        } else {
            bridge.sync(manual: manual, onDone: finish)
        }
    }
}
