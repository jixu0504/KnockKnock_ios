//
//  AutoContentDiagnosticsView.swift
//  H4-B1：自动内容「计划诊断」子页（0.6.0）。
//
//  数据源：`AutomationBridge.diagnosticsJson()`（shared `AutomationDiagnostics.Snapshot`，只读 settings）。
//  页面回答「今天排了几条、每条什么状态、为什么没发出去」：
//  - 今日计划条目：时间 / 角色 / 类型（第一句·第二句·补一句 / 每日动态）/ 状态 / 原因；
//  - 今日已投 / 上限（总上限 + 单角色上限 + 各状态计数）；
//  - 通知权限状态；未授权时显示「仅在打开 App 时补投」降级说明。
//  - 空态：今天没有安排 → 检查自动内容开关与角色权限。
//
//  线程：`diagnosticsJson()` 同步读 settings，放在后台队列（`AutomationDiagnosticsLoader.loadAsync`），
//  UI 只接收解析后的快照。
//
//  截图钩子：`--automation-diagnostics`（见 SettingsView，#if DEBUG）。
//

import SwiftUI
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif
import UserNotifications

struct AutoContentDiagnosticsView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL

    @State private var snapshot: AutomationDiagnosticsSnapshot?
    @State private var loaded = false
    @State private var permission: UNAuthorizationStatus = .notDetermined
    @State private var scrollOffset: CGFloat = 0

    var body: some View {
        ZStack {
            AmbientBackground(parallax: scrollOffset, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "计划诊断", showsBack: true, onBack: { dismiss() })

                ScrollView {
                    VStack(spacing: KnockTokens.spacingXL) {
                        summaryGroup
                        budgetGroup
                        permissionGroup
                        entriesGroup
                        footerGroup
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingM)
                    .padding(.bottom, KnockTokens.spacingXXL)
                }
                .scrollIndicators(.hidden)
                .settingsKnockScrollEdgeHidden()
                .onScrollGeometryChange(for: CGFloat.self) { geometry in
                    geometry.contentOffset.y
                } action: { _, newValue in
                    scrollOffset = newValue
                }
            }
        }
        .navigationTitle("计划诊断")
        .settingsKnockNavigationChrome()
        .task { await reload() }
    }

    // MARK: - 数据

    private func reload() async {
        snapshot = await AutomationDiagnosticsLoader.loadAsync()
        permission = await PlatformNotifier.authorizationStatus()
        loaded = true
        if let snapshot {
            SelfTestLog.add(
                "automation-diagnostics cycle=\(snapshot.cycle) enabled=\(snapshot.enabled) planned=\(snapshot.planned) entries=\(snapshot.entryCount) sent=\(snapshot.budget.sentToday)/\(snapshot.budget.dailyMax) permission=\(permission.rawValue)"
            )
        } else {
            SelfTestLog.add("automation-diagnostics load failed permission=\(permission.rawValue)")
        }
    }

    // MARK: - 概览

    private var summaryGroup: some View {
        SettingsKnockGroup("今日概览", systemImage: "calendar") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    HStack(spacing: KnockTokens.spacingM) {
                        KnockRowGlyph(systemImage: summaryIcon, tint: summaryTint, size: 36)
                        VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                            KnockText(summaryTitle, role: .rowTitle, lineLimit: 2)
                            if let snapshot {
                                KnockText(
                                    "周期 \(snapshot.cycle) · 共 \(snapshot.entryCount) 条 · 计划\(snapshot.planned ? "已生成" : "未生成")",
                                    role: .caption,
                                    color: KnockTokens.textSecondary,
                                    lineSpacing: 2
                                )
                            }
                        }
                        Spacer(minLength: KnockTokens.spacingS)
                        if let snapshot {
                            KnockBadge(text: snapshot.enabled ? "已开启" : "已关闭", variant: snapshot.enabled ? .accent : .neutral)
                        }
                    }

                    if let snapshot {
                        KnockDivider()
                        HStack(spacing: KnockTokens.spacingS) {
                            countChip("待投", snapshot.counts.pending, .neutral)
                            countChip("投递中", snapshot.counts.running, .chat)
                            countChip("已投", snapshot.counts.succeeded, .accent)
                            countChip("跳过", snapshot.counts.skipped, .neutral)
                            countChip("失败", snapshot.counts.failed, .danger)
                        }
                    }
                }
            }
        }
    }

    private func countChip(_ title: String, _ value: Int, _ variant: KnockBadgeVariant) -> some View {
        VStack(spacing: 2) {
            KnockBadge(text: "\(value)", variant: variant)
            KnockText(title, role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
        }
        .frame(maxWidth: .infinity)
    }

    private var summaryTitle: String {
        guard let snapshot else { return loaded ? "读取失败" : "读取中…" }
        if !snapshot.enabled { return "自动内容总开关已关闭" }
        if snapshot.entryCount == 0 { return "今天没有安排" }
        return "今天已安排 \(snapshot.entryCount) 条"
    }

    private var summaryIcon: String {
        guard let snapshot else { return "questionmark.circle" }
        if !snapshot.enabled { return "pause.circle" }
        if snapshot.entryCount == 0 { return "moon.zzz" }
        return "sparkles"
    }

    private var summaryTint: Color {
        guard let snapshot else { return KnockTokens.textSecondary }
        return snapshot.enabled ? KnockTokens.electric : KnockTokens.textSecondary
    }

    // MARK: - 额度

    private var budgetGroup: some View {
        SettingsKnockGroup("今日额度", systemImage: "gauge.with.dots.needle.bottom.50percent") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    if let snapshot {
                        HStack(spacing: KnockTokens.spacingS) {
                            KnockText("今日已投", role: .captionStrong)
                            Spacer(minLength: KnockTokens.spacingS)
                            KnockText(
                                "\(snapshot.budget.sentToday) / \(snapshot.budget.dailyMax)",
                                role: .mono,
                                color: KnockTokens.electric,
                                lineLimit: 1
                            )
                        }
                        SettingsKnockProgressBar(
                            progress: snapshot.budget.dailyMax > 0
                                ? min(Double(snapshot.budget.sentToday) / Double(snapshot.budget.dailyMax), 1)
                                : 0,
                            height: 8
                        )
                        SettingsKnockInfoLine("单角色每日上限", "\(snapshot.budget.perOperatorMax) 条")
                        KnockText(
                            "已投包含私聊第一句、第二句与补一句；每日上限按总条数计算。",
                            role: .caption,
                            color: KnockTokens.textTertiary,
                            lineSpacing: 2
                        )
                    } else {
                        KnockText(loaded ? "暂时读不到额度信息。" : "读取中…", role: .caption, color: KnockTokens.textSecondary)
                    }
                }
            }
        }
    }

    // MARK: - 通知权限

    private var permissionGroup: some View {
        SettingsKnockGroup("通知权限", systemImage: "bell.badge") {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                KnockPanel {
                    HStack(spacing: KnockTokens.spacingM) {
                        KnockRowGlyph(systemImage: permissionIcon, tint: permissionTint, size: 36)
                        VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                            KnockText(permissionLabel, role: .rowTitle, lineLimit: 2)
                            KnockText(
                                "status=\(permission.rawValue) · \(permissionEnglish)",
                                role: .mono,
                                color: KnockTokens.textTertiary,
                                lineLimit: 1
                            )
                        }
                        Spacer(minLength: KnockTokens.spacingS)
                        if permission == .denied {
                            KnockBadge(text: "降级", variant: .danger)
                        }
                    }
                }

                if permission == .denied {
                    SettingsKnockStatusBanner(
                        kind: .failure,
                        title: "通知未授权 → 仅在打开 App 时补投",
                        detail: "主动消息仍会生成并写入未读，但不会弹通知；打开敲敲时才会补上。可在系统设置中允许通知。"
                    )
                    openSettingsButton
                } else if permission == .notDetermined {
                    SettingsKnockStatusBanner(
                        kind: .info,
                        title: "尚未申请通知权限 → 目前仅在打开 App 时补投",
                        detail: "允许通知后，主动消息可实时弹出提醒；否则只会在你打开 App 时补投。"
                    )
                    openSettingsButton
                }
            }
        }
    }

    private var openSettingsButton: some View {
        Button {
            openNotificationSettings()
        } label: {
            HStack(spacing: KnockTokens.spacingS) {
                Image(systemName: "gearshape")
                    .font(.system(size: 14, weight: .heavy))
                KnockText("打开系统通知设置", role: .rowTitle, color: KnockTokens.onElectric, lineLimit: 1)
            }
            .frame(maxWidth: .infinity)
        }
        .buttonStyle(KnockPrimaryButtonStyle())
    }

    private func openNotificationSettings() {
        #if os(iOS)
        if let url = URL(string: UIApplication.openSettingsURLString) {
            openURL(url)
        }
        #elseif os(macOS)
        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.notifications") {
            openURL(url)
        }
        #endif
    }

    private var permissionLabel: String {
        switch permission {
        case .authorized: return "通知已授权"
        case .provisional: return "通知静默授权（provisional）"
        case .ephemeral: return "通知临时授权（ephemeral）"
        case .denied: return "通知已被拒绝"
        case .notDetermined: return "通知权限未决定"
        @unknown default: return "通知权限未知"
        }
    }

    private var permissionEnglish: String {
        switch permission {
        case .authorized: return "authorized"
        case .provisional: return "provisional"
        case .ephemeral: return "ephemeral"
        case .denied: return "denied"
        case .notDetermined: return "notDetermined"
        @unknown default: return "unknown"
        }
    }

    private var permissionIcon: String {
        switch permission {
        case .authorized, .provisional, .ephemeral: return "bell.badge.fill"
        case .denied: return "bell.slash.fill"
        default: return "bell"
        }
    }

    private var permissionTint: Color {
        switch permission {
        case .authorized, .provisional, .ephemeral: return KnockTokens.electric
        case .denied: return KnockTokens.dangerBright
        default: return KnockTokens.textSecondary
        }
    }

    // MARK: - 条目

    private var entriesGroup: some View {
        SettingsKnockGroup("今日计划条目", systemImage: "list.bullet.rectangle") {
            if let snapshot, !snapshot.entries.isEmpty {
                KnockPanel {
                    VStack(alignment: .leading, spacing: 0) {
                        ForEach(Array(snapshot.entries.enumerated()), id: \.element.id) { index, entry in
                            entryRow(entry)
                            if index < snapshot.entries.count - 1 {
                                KnockDivider()
                                    .padding(.vertical, KnockTokens.spacingS)
                            }
                        }
                    }
                }
            } else {
                KnockEmptyState(
                    title: "今天没有安排",
                    message: "今天没有安排：检查自动内容开关与角色权限。",
                    systemImage: "moon.zzz"
                )
            }
        }
    }

    private func entryRow(_ entry: AutomationDiagnosticsSnapshot.Entry) -> some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
            HStack(spacing: KnockTokens.spacingS) {
                KnockText(entry.atLabel, role: .mono, color: KnockTokens.electric, lineLimit: 1)
                KnockText(entry.operatorName.isEmpty ? entry.operatorId : entry.operatorName, role: .rowTitle, lineLimit: 1)
                KnockBadge(text: Self.kindLabel(entry.kind), variant: .neutral)
                Spacer(minLength: KnockTokens.spacingS)
                KnockBadge(text: Self.statusLabel(entry.status), variant: Self.statusVariant(entry.status))
            }
            if !entry.reason.isEmpty {
                KnockText(
                    Self.reasonText(entry),
                    role: .caption,
                    color: KnockTokens.textSecondary,
                    lineSpacing: 2
                )
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var footerGroup: some View {
        KnockText(
            "计划在北京时间 00:00 后的首次启动或后台任务运行时生成；系统省电策略可能让实际到达时间略晚。诊断只读本地计划与计数，不含聊天内容正文。",
            role: .caption,
            color: KnockTokens.textTertiary,
            lineSpacing: 2
        )
        .padding(.horizontal, KnockTokens.spacingXS)
    }

    // MARK: - 文案映射

    static func kindLabel(_ kind: String) -> String {
        switch kind {
        case "moment": return "每日动态"
        case "private": return "第一句"
        case "private_second": return "第二句"
        case "follow_up": return "补一句"
        default: return kind
        }
    }

    static func statusLabel(_ status: String) -> String {
        switch status {
        case "pending": return "待投"
        case "running": return "投递中"
        case "succeeded": return "已投"
        case "skipped": return "已跳过"
        case "failed": return "失败"
        default: return status
        }
    }

    static func statusVariant(_ status: String) -> KnockBadgeVariant {
        switch status {
        case "succeeded": return .accent
        case "running": return .chat
        case "failed": return .danger
        default: return .neutral
        }
    }

    /// 原因文案：成功时 reason 是内容预览，其它状态是跳过/失败原因码。
    static func reasonText(_ entry: AutomationDiagnosticsSnapshot.Entry) -> String {
        switch entry.status {
        case "succeeded":
            return "内容预览：\(entry.reason)"
        case "skipped", "failed":
            return "原因：\(entry.reason)"
        default:
            return entry.reason
        }
    }
}
