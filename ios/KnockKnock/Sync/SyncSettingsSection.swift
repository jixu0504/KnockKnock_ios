//
//  SyncSettingsSection.swift
//  设置页「同步」分组（计划书 v1.1 §7.1 / §8.2；参考文档 §5.1–5.2）。
//
//  从禁用占位改为可用（设备名可改、选目录、立即同步、状态与诊断、开关）：
//  - 目录选择与状态全部经平台中立的 `SyncFolderStoreProvider`（iOS/macOS 共用一套交互，无 #if）；
//  - 触发调度统一走 `SyncTrigger`（去抖 / 互斥 / 合并后刷新）；
//  - 只通过 `SyncClient` 读设置键与状态快照，SwiftUI 不接触 Kotlin 类型；
//  - 不新增 bookmark 键：是否已选目录只看 `ensureAuthorized()`。
//
//  视觉纪律：沿用设置域分组 + 实色面板，不铺黄色，不新增颜色。
//

import SwiftUI
import Shared

struct SyncSettingsSection: View {
    @State private var enabled: Bool = false
    @State private var folderAuthorized: Bool = false
    @State private var folderPath: String?
    @State private var status: SyncStatusItem?
    @State private var syncedBytes: Int64 = 0
    @State private var toast: String?
    @State private var snapshots: [BackupSnapshot.Snapshot] = []
    @State private var snapshotBusy = false

    var body: some View {
        SettingsKnockGroup("iCloud 备份", systemImage: "arrow.triangle.2.circlepath") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    KnockText(
                        "实时增量：聊天与角色改动会在 3 秒内写入 iCloud；每日自动生成一份完整快照（含记忆、日记、知识库、设置与自定义提示词），保留最近 7 份。",
                        role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2
                    )

                    KnockDivider()

                    folderRow

                    KnockDivider()

                    toggleRow

                    KnockDivider()

                    snapshotBlock

                    statusBlock
                }
            }
        }
        .overlay(alignment: .top) {
            if let toast {
                VStack {
                    KnockToast(text: toast)
                        .padding(.top, KnockTokens.spacingXXL)
                        .transition(.opacity)
                    Spacer(minLength: 0)
                }
                .allowsHitTesting(false)
            }
        }
        .onAppear(perform: reload)
        .onDisappear {
            SyncTrigger.shared.onStatusChange = nil
        }
    }

    // MARK: - 备份目录

    private var folderRow: some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockText("备份目录", role: .rowTitle)
            Spacer(minLength: KnockTokens.spacingS)
            VStack(alignment: .trailing, spacing: 2) {
                KnockText(
                    folderSubtitle,
                    role: .caption,
                    color: folderAuthorized ? KnockTokens.textSecondary : KnockTokens.textTertiary,
                    lineLimit: 1
                )
            }
            Button("选择目录", action: pickFolder)
                .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))
        }
    }

    private var folderSubtitle: String {
        if folderAuthorized, let path = folderPath, !path.isEmpty {
            return (path as NSString).lastPathComponent.isEmpty ? path : (path as NSString).lastPathComponent
        }
        return "未选择"
    }

    private func pickFolder() {
        Task { @MainActor in
            let url = await SyncFolderStoreProvider.uiStore.requestAccessInteractively()
            if url == nil {
                showToast(SyncFolderStoreProvider.uiStore.firstTimeHint)
            } else {
                reload()
                SyncTrigger.shared.onManualRequest()
            }
        }
    }

    // MARK: - 开关

    private var toggleRow: some View {
        Toggle(isOn: Binding(
            get: { enabled },
            set: { newValue in
                enabled = newValue
                SyncClient.setEnabled(newValue)
                if newValue {
                    if !folderAuthorized { showToast("请先选择 iCloud 云盘中的备份目录") }
                    SyncTrigger.shared.onManualRequest()
                }
            }
        )) {
            KnockText("启用备份", role: .rowTitle)
        }
        .toggleStyle(.switch)
    }

    // MARK: - 全量快照（实时备份的另一半，见 BackupSnapshot.swift）

    private var snapshotBlock: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            HStack(spacing: KnockTokens.spacingS) {
                KnockText("完整快照", role: .rowTitle)
                Spacer(minLength: KnockTokens.spacingS)
                KnockText(snapshotSummary, role: .caption, color: KnockTokens.textSecondary)
            }

            HStack(spacing: KnockTokens.spacingM) {
                Button(snapshotBusy ? "备份中…" : "立即备份") {
                    guard !snapshotBusy else { return }
                    guard folderAuthorized else {
                        showToast("请先选择 iCloud 云盘中的「敲敲同步」目录")
                        return
                    }
                    snapshotBusy = true
                    Task { @MainActor in
                        let outcome = await SyncTrigger.shared.onManualSnapshot()
                        snapshotBusy = false
                        reloadSnapshots()
                        switch outcome {
                        case .done(let item):
                            showToast("已备份 \(item.name)（\(item.sizeText)）")
                        case .failed(let reason):
                            showToast("备份失败：\(reason)")
                        case .skippedNotAuthorized:
                            showToast("请先选择备份目录")
                        case .skippedNotDue:
                            break
                        }
                    }
                }
                .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))
                .disabled(snapshotBusy)

                Button("从最新快照恢复") {
                    guard !snapshotBusy else { return }
                    guard let newest = snapshots.first else {
                        showToast("还没有可恢复的快照")
                        return
                    }
                    snapshotBusy = true
                    Task { @MainActor in
                        let result = await BackupSnapshot.shared.restoreLatest(
                            store: SyncFolderStoreProvider.engineStore
                        )
                        snapshotBusy = false
                        switch result {
                        case .success:
                            showToast("已准备恢复 \(newest.name)，退出并重开敲敲后生效")
                        case .failure(let error):
                            showToast("恢复失败：\(error.message)")
                        }
                    }
                }
                .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))
                .disabled(snapshotBusy || snapshots.isEmpty)

                Spacer(minLength: 0)
            }

            KnockText(
                "快照是整库副本，恢复会在下次启动时整体替换现有数据。",
                role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2
            )
        }
    }

    private var snapshotSummary: String {
        guard !snapshots.isEmpty else { return "暂无快照" }
        let total = snapshots.reduce(Int64(0)) { $0 + $1.bytes }
        let formatter = DateFormatter()
        formatter.dateFormat = "MM-dd HH:mm"
        return "\(snapshots.count) 份 · 最新 \(formatter.string(from: snapshots[0].date)) · 共 \(ByteCountFormatter.string(fromByteCount: total, countStyle: .file))"
    }

    private func reloadSnapshots() {
        snapshots = BackupSnapshot.shared.snapshots(store: SyncFolderStoreProvider.engineStore)
    }

    // MARK: - 状态

    private var statusBlock: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            HStack(spacing: KnockTokens.spacingS) {
                KnockText("状态", role: .rowTitle)
                Spacer(minLength: KnockTokens.spacingS)
                KnockText(statusLine, role: .caption, color: KnockTokens.textSecondary)
            }
            if let status, !status.lastError.isEmpty {
                KnockText("错误：\(status.lastError)", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
            }
            KnockText(diagnosticsSummary, role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
        }
    }

    private var statusLine: String {
        guard let status else { return "尚未备份" }
        return "\(status.phaseText) · 上次 \(status.lastRunText)"
    }

    private var diagnosticsSummary: String {
        guard let status else { return "待备份 0 条" }
        var parts = ["待备份 \(status.dirtyRows) 条"]
        if status.skippedLines > 0 { parts.append("跳过 \(status.skippedLines) 行") }
        if status.cursorResets > 0 { parts.append("重建索引 \(status.cursorResets) 次") }
        if syncedBytes > 0 { parts.append("云端图片 \(syncedBytes / 1024) KB") }
        return parts.joined(separator: " · ")
    }

    // MARK: - 数据加载

    private func reload() {
        enabled = SyncClient.isEnabled()
        folderAuthorized = SyncFolderStoreProvider.uiStore.ensureAuthorized()
        folderPath = SyncFolderStoreProvider.uiStore.displayPath
        status = SyncClient.status()
        syncedBytes = SyncClient.syncedMediaBytes()
        SyncTrigger.shared.onStatusChange = { item in
            status = item
            syncedBytes = SyncClient.syncedMediaBytes()
        }
        // 自动快照在同步结束后异步产生：刷新份数/时间/占用。
        SyncTrigger.shared.onSnapshotChange = { _ in
            reloadSnapshots()
        }
        reloadSnapshots()
    }

    private func showToast(_ message: String) {
        withAnimation { toast = message }
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.8) {
            if toast == message { withAnimation { toast = nil } }
        }
    }
}
