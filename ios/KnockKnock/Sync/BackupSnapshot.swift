//
//  BackupSnapshot.swift
//  iCloud 实时备份的「全量快照」层。
//
//  背景：v1.1 的「多设备同步」按设备只追加 `dev_<device>.jsonl`，只覆盖 4 张表
//  （chat_messages / chat_sessions / operators / relationships）+ media/；Mac 端放弃后它不再承担
//  双端合并，转而作为**备份通道**使用。补齐两件事：
//   1. 每日一份整库快照（rhodes.db）—— 覆盖记忆 / 印象 / 知识库 / 自定义系统提示词 / 设置等全部数据；
//   2. 一键恢复 —— 取最新快照交给既有两阶段恢复（stageFullRestore → 下次冷启动换入）。
//
//  分层：
//   - 实时增量：`SyncEngine` 写 `dev_<device>.jsonl`（发送后 3 秒触发），最后一刻的数据也在云端；
//   - 每日全量：本文件写 `backup-<yyyyMMdd-HHmmss>.db`，保留最近 `keepCount` 份。
//
//  纪律：
//   - 文件访问一律经 `SyncFolderStore`（security-scoped bookmark 由平台侧持有），本文件不拼绝对路径；
//   - 快照前缀 `backup-` 与同步日志前缀 `dev_` 天然隔离，`listFiles(prefix:)` 互不可见，不会互相干扰；
//   - 不把备份内容留在内存里：导出 → 拷贝 → 删临时文件，全程走磁盘。
//

import Foundation
import Shared

@MainActor
final class BackupSnapshot {
    static let shared = BackupSnapshot()
    private init() {}

    /// 快照文件名前缀（与同步日志的 `dev_` 严格区分）。
    static let filePrefix = "backup-"
    /// 保留份数。
    static let keepCount = 7
    /// 自动快照间隔（秒）。
    static let interval: TimeInterval = 24 * 3600
    /// 上次快照时间的持久化键。
    private static let lastDateKey = "knock.backup.lastSnapshotAt"

    struct Snapshot: Identifiable {
        var id: String { name }
        let name: String
        let bytes: Int64
        let date: Date

        var sizeText: String { ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file) }
    }

    enum Outcome {
        /// 还没选目录 / bookmark 失效。
        case skippedNotAuthorized
        /// 距上次快照不足 `interval`（自动触发时）。
        case skippedNotDue
        case done(Snapshot)
        case failed(String)
    }

    // MARK: - 查询

    /// 目录里的快照，最新在前。不做任何写入。
    ///
    /// 注意：`SyncFolderStore.listFiles(prefix:)` 的 prefix 是**目录路径**（`media/` 语义），
    /// 不是文件名前缀；这里必须列举根目录（`""`）再自行按 `backup-` 过滤。
    func snapshots(store: SyncFolderStore) -> [Snapshot] {
        guard store.ensureAuthorized() else { return [] }
        return store.listFiles(prefix: "")
            .filter { $0.hasPrefix(Self.filePrefix) && !$0.contains("/") }
            .compactMap { name -> Snapshot? in
                guard Self.date(fromName: name) != nil else { return nil }
                let size = store.fileSize(relativePath: name)
                guard size > 0 else { return nil }
                return Snapshot(name: name, bytes: size, date: Self.date(fromName: name) ?? .distantPast)
            }
            .sorted { $0.date > $1.date }
    }

    var lastSnapshotAt: Date? {
        UserDefaults.standard.object(forKey: Self.lastDateKey) as? Date
    }

    /// 是否到了该做快照的时间（没做过也算）。
    func isDue() -> Bool {
        guard let last = lastSnapshotAt else { return true }
        return Date().timeIntervalSince(last) >= Self.interval
    }

    // MARK: - 生成

    /// 上次快照结果的可读摘要（设置页排查用；同时便于无 GUI 环境自检）。
    static let lastOutcomeKey = "knock.backup.lastOutcome"

    private func record(_ summary: String) {
        UserDefaults.standard.set("\(Date()) \(summary)", forKey: Self.lastOutcomeKey)
    }

    /// 生成一份全量快照并写入 iCloud 目录，随后按 `keepCount` 修剪。
    /// - Parameter force: 手动「立即备份」时跳过 24 小时间隔。
    @discardableResult
    func createSnapshot(store: SyncFolderStore, force: Bool = false) async -> Outcome {
        guard store.ensureAuthorized() else {
            NSLog("[KnockKnock][Backup] snapshot skipped: folder not authorized")
            record("skipped: folder not authorized")
            return .skippedNotAuthorized
        }
        guard force || isDue() else {
            NSLog("[KnockKnock][Backup] snapshot skipped: not due (last=%@)",
                  lastSnapshotAt.map { "\($0)" } ?? "nil")
            return .skippedNotDue
        }

        let name = Self.fileName(for: Date())
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent(name)

        let exported = await AppGraphClient.shared.exportFullBackup(destinationURL: tmp)
        switch exported {
        case .failure(let error):
            NSLog("[KnockKnock][Backup] snapshot export FAILED: %@", error.message)
            record("export failed: \(error.message)")
            try? FileManager.default.removeItem(at: tmp)
            return .failed(error.message)
        case .success(let info):
            NSLog("[KnockKnock][Backup] snapshot exported %@ bytes=%lld", name, info.sizeBytes)
            if let problem = store.doCopyInto(absolutePath: info.path, relativePath: name) {
                NSLog("[KnockKnock][Backup] snapshot copy into folder FAILED: %@", problem)
                record("copy failed: \(problem)")
                try? FileManager.default.removeItem(at: tmp)
                return .failed("写入 iCloud 失败：\(problem)")
            }
        }
        try? FileManager.default.removeItem(at: tmp)

        let now = Date()
        UserDefaults.standard.set(now, forKey: Self.lastDateKey)
        prune(store: store)
        let bytes = store.fileSize(relativePath: name)
        NSLog("[KnockKnock][Backup] snapshot DONE %@ bytes=%lld", name, bytes)
        record("done: \(name) bytes=\(bytes)")
        return .done(Snapshot(name: name, bytes: max(bytes, 0), date: now))
    }

    /// 只保留最近 `keepCount` 份快照（超出的删掉）。
    func prune(store: SyncFolderStore) {
        for old in snapshots(store: store).dropFirst(Self.keepCount) {
            _ = store.remove(relativePath: old.name)
        }
    }

    // MARK: - 恢复

    /// 取最新快照恢复（复制到临时文件 → 交给既有两阶段恢复）。
    func restoreLatest(store: SyncFolderStore) async -> Result<PendingRestoreState, BridgeError> {
        guard let newest = snapshots(store: store).first else {
            return .failure(BridgeError(message: "iCloud 里还没有全量快照，先生成一份再恢复"))
        }
        return await restore(named: newest.name, store: store)
    }

    /// 恢复指定快照。只做「暂存」，真正换入发生在下次冷启动（由既有链路完成）。
    func restore(named name: String, store: SyncFolderStore) async -> Result<PendingRestoreState, BridgeError> {
        guard let data = store.readAll(relativePath: name), !data.isEmpty else {
            return .failure(BridgeError(message: "读取快照失败：\(name)"))
        }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent(name)
        do {
            try data.write(to: tmp, options: .atomic)
        } catch {
            return .failure(BridgeError(message: "快照落地失败：\(error.localizedDescription)"))
        }
        let result = await AppGraphClient.shared.stageFullRestore(sourcePath: tmp.path)
        try? FileManager.default.removeItem(at: tmp)
        return result
    }

    // MARK: - 命名

    private static let formatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone.current
        formatter.dateFormat = "yyyyMMdd-HHmmss"
        return formatter
    }()

    static func fileName(for date: Date) -> String {
        "\(filePrefix)\(formatter.string(from: date)).db"
    }

    static func date(fromName name: String) -> Date? {
        guard name.hasPrefix(filePrefix), name.hasSuffix(".db") else { return nil }
        let core = name.dropFirst(filePrefix.count).dropLast(3)
        return formatter.date(from: String(core))
    }

    // MARK: - 真机自检（`--backup-snapshot-selftest`）

    /// 生成 → 列举 → 试恢复 → 撤销，一条链路验完，结果写 UserDefaults（`knock.backup.lastOutcome`）
    /// 与 `NSLog`，便于在没有 GUI 的环境里直接取证。
    static func runSelfTest() async {
        let store = SyncFolderStoreProvider.engineStore
        let shared = BackupSnapshot.shared
        var steps: [String] = ["authorized=\(store.ensureAuthorized())"]

        switch await shared.createSnapshot(store: store, force: true) {
        case .done(let snapshot):
            steps.append("create=ok name=\(snapshot.name) bytes=\(snapshot.bytes)")
        case .failed(let reason):
            steps.append("create=fail(\(reason))")
        case .skippedNotAuthorized:
            steps.append("create=skipped(not authorized)")
        case .skippedNotDue:
            steps.append("create=skipped(not due)")
        }

        let list = shared.snapshots(store: store)
        let head = list.prefix(3).map { "\($0.name):\($0.bytes)" }.joined(separator: ",")
        steps.append("list=\(list.count)[\(head)]")

        if let newest = list.first {
            switch await shared.restore(named: newest.name, store: store) {
            case .success(let state):
                let exists = FileManager.default.fileExists(atPath: state.pendingPath)
                steps.append("stage=ok pendingExists=\(exists) bytes=\(state.inspection.fileSize)")
                _ = AppGraphClient.shared.cancelPendingRestore()
                steps.append("cancel=ok")
            case .failure(let error):
                steps.append("stage=fail(\(error.message))")
            }
        } else {
            steps.append("stage=skipped(no snapshot)")
        }

        let report = steps.joined(separator: " | ")
        UserDefaults.standard.set(report, forKey: lastOutcomeKey)
        NSLog("[KnockKnock][Backup] SELFTEST %@", report)
    }
}
