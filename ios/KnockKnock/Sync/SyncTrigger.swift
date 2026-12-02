//
//  SyncTrigger.swift
//  多设备同步的**统一触发点**（计划书 v1.1 §4.2 / P6；参考文档 §5.3 · C10）。
//
//  本阶段（Mac 端 L1）只有空实现，四个接入点已经真实埋在调用方：
//  - `onAppLaunch`      App 启动（`KnockKnockMacApp` 的 `.task`；iOS 侧由 AppEnvironment 启动链）→ 同步接入点 1
//  - `onWindowFocus`    窗口获得焦点 / `scenePhase == .active`                          → 同步接入点 2
//  - `onLocalWrite`     发送、删除、撤回、改角色等本地写入之后（将来内部去抖 3s）        → 同步接入点 3
//  - `onManualRequest`  设置页「立即同步」（本阶段按钮为禁用态）                        → 同步接入点 4
//
//  纪律（同步开发时**只改本文件内部与 `FolderStore` 实现，不改调用方**）：
//  - 不在本文件缓存任何数据（C2：不得自建第二份数据真相）；
//  - 不读写 SQLite（C1），不生成任何 ID / uid（C6），不碰 schema（C7）；
//  - 合并完成后由同步实现方 `post(.chatDataDidChangeExternally)` 驱动 UI 刷新（§4.2 刷新接缝），
//    本壳不另建刷新机制。
//

import Foundation

/// 同步接入点单例：现在全是空调用、零副作用。
final class SyncTrigger {
    static let shared = SyncTrigger()

    private init() {}

    /// 同步接入点 1：App 启动（进程内只应触发一次，幂等由将来实现方保证）。
    func onAppLaunch() {
        // 将来：校验 `FolderStore.ensureAuthorized()` → 拉取远端增量 → 合并 → post(.chatDataDidChangeExternally)
    }

    /// 同步接入点 2：窗口获得焦点 / `scenePhase == .active`（macOS 用 `.active`，iOS 用主席位）。
    func onWindowFocus() {
        // 将来：与 onAppLaunch 共用同一节流窗口，避免来回切窗口时重复请求
    }

    /// 同步接入点 3：本地写入后（发送 / 删除 / 角色保存）。将来内部去抖 3s 再上传。
    func onLocalWrite() {
        // 将来：去抖 3s → 收集 `.jsonl` + `media/` 增量 → 上传（绝不搬 `rhodes.db`，C4）
    }

    /// 同步接入点 4：设置页「立即同步」。本阶段按钮禁用，这里保持空实现。
    func onManualRequest() {
        // 将来：跳过去抖立即跑一轮 onLocalWrite + 拉取，并把结果回给设置页
    }
}