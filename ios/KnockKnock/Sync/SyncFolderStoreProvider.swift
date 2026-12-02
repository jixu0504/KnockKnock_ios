//
//  SyncFolderStoreProvider.swift
//  同步目录的**平台中立访问点**（计划书 v1.1 §7.1 / §8.3）。
//
//  设置页（`SyncSettingsSection`，iOS/macOS 共用一份）与 `SyncTrigger` 只依赖本 provider，
//  不直接碰 iOS / macOS 专属类型，因此共享控件里一行 `#if` 都不用写；将来加平台只改本文件一处：
//  - `engineStore`：传给 Kotlin `SyncEngine` 的 `SyncFolderStore` 实现（文件语义在平台侧）；
//  - `uiStore`：设置页展示/交互用（displayPath / ensureAuthorized / requestAccessInteractively / 提示文案）。
//

import Foundation
import Shared

/// 设置页目录交互的平台中立契约。
protocol FolderStoreUI {
    /// 当前同步目录路径（未选/失效时 nil）。
    var displayPath: String? { get }
    /// bookmark 是否仍有效。
    func ensureAuthorized() -> Bool
    /// 弹系统目录选择器（iOS 文档选择器 / macOS NSOpenPanel），持久化 bookmark。取消返回 nil。
    @MainActor func requestAccessInteractively() async -> URL?
    /// 用户取消但目录还没建时的中文引导。
    @MainActor var firstTimeHint: String { get }
}

enum SyncFolderStoreProvider {
    /// 传给 Kotlin 引擎的 `SyncFolderStore`（`FolderStore.kt`，ObjC 名同）。
    static var engineStore: SyncFolderStore {
        #if os(iOS)
        return FolderStoreIosKotlinBridge.shared
        #elseif os(macOS)
        return FolderStoreMacKotlinBridge.shared
        #else
        fatalError("不支持的平台")
        #endif
    }

    /// 设置页使用的 UI 访问点。
    static var uiStore: FolderStoreUI {
        #if os(iOS)
        return FolderStoreIosUIAdapter()
        #elseif os(macOS)
        return FolderStoreMac.shared
        #else
        fatalError("不支持的平台")
        #endif
    }
}

#if os(iOS)
/// `FolderStoreIos` → `FolderStoreUI` 的薄适配（iOS 的类不直接实现本协议，避免改它的定义）。
struct FolderStoreIosUIAdapter: FolderStoreUI {
    var displayPath: String? { FolderStoreIos.shared.displayPath }
    func ensureAuthorized() -> Bool { FolderStoreIos.shared.ensureAuthorized() }
    @MainActor func requestAccessInteractively() async -> URL? {
        await FolderStoreIos.shared.requestAccessInteractively()
    }
    @MainActor var firstTimeHint: String { FolderStoreIos.firstTimeHint }
}
#endif
