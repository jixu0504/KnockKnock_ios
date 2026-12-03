//
//  SyncClient.swift
//  同步数据的 Swift 友好包装（计划书 v1.1 §7.1）：把 Kotlin `SyncBridge` 的快照/DTO 转成
//  Swift 值类型，SwiftUI 不直接接触 Kotlin 类型。真正的触发调度在 `SyncTrigger`。
//

import Foundation
import Shared

/// 一轮同步后的只读状态（对应 Kotlin `SyncStatusSnapshot`）。
struct SyncStatusItem {
    let phase: String
    let deviceId: String
    let enabled: Bool
    let authorized: Bool
    let lastRunAt: Int64
    let lastError: String
    let pushedRows: Int64
    let appliedRows: Int64
    let skippedLines: Int64
    let rejectedLines: Int64
    let conflicts: Int64
    let cursorResets: Int64
    let conflictCopies: Int
    let peers: Int
    let mappedRows: Int64
    let dirtyRows: Int64
    let detail: String

    init(dto: SyncStatusSnapshot) {
        phase = dto.phase
        deviceId = dto.deviceId
        enabled = dto.enabled
        authorized = dto.authorized
        lastRunAt = dto.lastRunAt
        lastError = dto.lastError
        pushedRows = dto.pushedRows
        appliedRows = dto.appliedRows
        skippedLines = dto.skippedLines
        rejectedLines = dto.rejectedLines
        conflicts = dto.conflicts
        cursorResets = dto.cursorResets
        conflictCopies = Int(dto.conflictCopies)
        peers = Int(dto.peers)
        mappedRows = dto.mappedRows
        dirtyRows = dto.dirtyRows
        detail = dto.detail
    }

    /// 中文状态标签。
    var phaseText: String {
        switch phase {
        case "idle": return "空闲"
        case "scanning": return "扫描中"
        case "appending": return "上传中"
        case "reading": return "读取中"
        case "applying": return "合并中"
        case "failed": return "失败"
        default: return phase
        }
    }

    var lastRunText: String {
        guard lastRunAt > 0 else { return "尚未同步" }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.dateFormat = "M/d HH:mm:ss"
        return formatter.string(from: Date(timeIntervalSince1970: Double(lastRunAt) / 1000))
    }
}

/// 冲突留痕一行（对应 Kotlin `SyncConflictDto`）。
struct SyncConflictItem: Identifiable {
    let uid: String
    let tbl: String
    let localRev: Int64
    let remoteRev: Int64
    let resolution: String
    let at: Int64

    var id: String { "\(uid)|\(tbl)|\(at)|\(resolution)" }

    init(dto: SyncConflictDto) {
        uid = dto.uid
        tbl = dto.tbl
        localRev = dto.localRev
        remoteRev = dto.remoteRev
        resolution = dto.resolution
        at = dto.at
    }
}

/// 设置页/诊断用的同步数据访问（不负责触发调度）。
@MainActor
enum SyncClient {
    private static var bridge: SyncBridge { AppGraphClient.shared.syncBridge }

    static func deviceName() -> String { bridge.deviceName() }
    @discardableResult static func setDeviceName(_ name: String) -> String { bridge.setDeviceName(name: name) }
    static func isEnabled() -> Bool { bridge.enabled() }
    static func setEnabled(_ value: Bool) { bridge.setEnabled(value: value) }

    static func status() -> SyncStatusItem { SyncStatusItem(dto: bridge.status()) }
    static func diagnostics() -> [SyncConflictItem] { bridge.diagnostics().map(SyncConflictItem.init) }

    /// 已同步（按需下载）图片目录占用字节数。
    static func syncedMediaBytes() -> Int64 { bridge.syncedMediaBytes() }
    /// 清理 media-synced（下次渲染会再按需拉回）。返回是否成功。
    @discardableResult static func clearSyncedMedia() -> Bool { bridge.clearSyncedMedia() }
}
