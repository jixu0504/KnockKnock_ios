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
    @State private var deviceName: String = ""
    @State private var savedDeviceName: String = ""
    @State private var enabled: Bool = false
    @State private var folderAuthorized: Bool = false
    @State private var folderPath: String?
    @State private var status: SyncStatusItem?
    @State private var conflicts: [SyncConflictItem] = []
    @State private var syncedBytes: Int64 = 0
    @State private var showDiagnostics: Bool = false
    @State private var toast: String?

    var body: some View {
        SettingsKnockGroup("同步", systemImage: "arrow.triangle.2.circlepath") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    deviceNameRow
                    KnockText(
                        "改名会被视为一台新设备，同步进度从零开始；同一台机器请勿改名。",
                        role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2
                    )

                    KnockDivider()

                    folderRow

                    KnockDivider()

                    toggleRow

                    actions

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

    // MARK: - 设备名

    private var deviceNameRow: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            HStack(spacing: KnockTokens.spacingM) {
                KnockText("本机设备名", role: .rowTitle)
                Spacer(minLength: KnockTokens.spacingS)
                TextField("mac-jack", text: $deviceName)
                    .textFieldStyle(.roundedBorder)
                    .frame(maxWidth: 180)
                    .onSubmit(saveDeviceName)
            }
            HStack(spacing: KnockTokens.spacingS) {
                KnockBadge(text: "改名 = 新设备")
                Spacer(minLength: 0)
                Button("保存", action: saveDeviceName)
                    .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))
                    .disabled(deviceName.trimmingCharacters(in: .whitespaces).isEmpty || deviceName == savedDeviceName)
            }
        }
    }

    private func saveDeviceName() {
        let clean = SyncClient.setDeviceName(deviceName)
        deviceName = clean
        savedDeviceName = clean
        showToast("设备名已保存：\(clean)")
    }

    // MARK: - 同步目录

    private var folderRow: some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockText("同步目录", role: .rowTitle)
            Spacer(minLength: KnockTokens.spacingS)
            VStack(alignment: .trailing, spacing: 2) {
                KnockText(
                    folderSubtitle,
                    role: .caption,
                    color: folderAuthorized ? KnockTokens.textSecondary : KnockTokens.textTertiary,
                    lineLimit: 1
                )
            }
            Button("选择同步目录", action: pickFolder)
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
                    if !folderAuthorized { showToast("请先选择 iCloud 云盘中的「敲敲同步」目录") }
                    SyncTrigger.shared.onManualRequest()
                }
            }
        )) {
            KnockText("启用同步", role: .rowTitle)
        }
        .toggleStyle(.switch)
    }

    // MARK: - 操作

    private var actions: some View {
        HStack(spacing: KnockTokens.spacingM) {
            Button("立即同步") {
                guard folderAuthorized else {
                    showToast("请先选择 iCloud 云盘中的「敲敲同步」目录")
                    return
                }
                SyncTrigger.shared.onManualRequest()
            }
            .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))

            Button("强制全量重读") {
                guard folderAuthorized else {
                    showToast("请先选择 iCloud 云盘中的「敲敲同步」目录")
                    return
                }
                SyncTrigger.shared.forceFullRescan()
            }
            .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))

            Button("清理已同步图片") {
                SyncClient.clearSyncedMedia()
                syncedBytes = SyncClient.syncedMediaBytes()
                showToast("已清理本地已同步图片缓存")
            }
            .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))

            Spacer(minLength: 0)
        }
    }

    // MARK: - 状态与诊断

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
            if let status, !status.detail.isEmpty {
                KnockText("诊断：\(status.detail)", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
            }

            if !conflicts.isEmpty {
                Button(showDiagnostics ? "收起冲突明细" : "查看冲突明细") {
                    withAnimation { showDiagnostics.toggle() }
                }
                .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))

                if showDiagnostics {
                    VStack(alignment: .leading, spacing: 4) {
                        ForEach(conflicts.prefix(10)) { item in
                            KnockText(
                                "\(item.tbl) · \(item.resolution) · 本地 \(item.localRev) / 远端 \(item.remoteRev)",
                                role: .caption, color: KnockTokens.textTertiary, lineLimit: 1
                            )
                        }
                    }
                }
            }
        }
    }

    private var statusLine: String {
        guard let status else { return "尚未同步" }
        return "\(status.phaseText) · 上次 \(status.lastRunText)"
    }

    private var diagnosticsSummary: String {
        guard let status else { return "本机已映射 0 行，待同步 0 行" }
        var parts = [
            "本机已映射 \(status.mappedRows) 行",
            "待同步 \(status.dirtyRows) 行",
            "对端 \(status.peers) 台",
            "冲突 \(status.conflicts) 条",
        ]
        if status.skippedLines > 0 { parts.append("跳过 \(status.skippedLines) 行（解析失败）") }
        if status.rejectedLines > 0 { parts.append("拒绝 \(status.rejectedLines) 行（版本更旧/无法应用）") }
        if status.cursorResets > 0 { parts.append("游标重置 \(status.cursorResets) 次") }
        if status.conflictCopies > 0 { parts.append("合并冲突副本 \(status.conflictCopies) 个") }
        if syncedBytes > 0 { parts.append("已同步图片 \(syncedBytes / 1024) KB") }
        return parts.joined(separator: " · ")
    }

    // MARK: - 数据加载

    private func reload() {
        enabled = SyncClient.isEnabled()
        let name = SyncClient.deviceName()
        deviceName = name
        savedDeviceName = name
        folderAuthorized = SyncFolderStoreProvider.uiStore.ensureAuthorized()
        folderPath = SyncFolderStoreProvider.uiStore.displayPath
        status = SyncClient.status()
        conflicts = SyncClient.diagnostics()
        syncedBytes = SyncClient.syncedMediaBytes()
        SyncTrigger.shared.onStatusChange = { item in
            status = item
            conflicts = SyncClient.diagnostics()
            syncedBytes = SyncClient.syncedMediaBytes()
        }
    }

    private func showToast(_ message: String) {
        withAnimation { toast = message }
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.8) {
            if toast == message { withAnimation { toast = nil } }
        }
    }
}
