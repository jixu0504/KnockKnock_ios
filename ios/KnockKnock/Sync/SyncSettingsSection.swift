//
//  SyncSettingsSection.swift
//  设置页「同步」分组（计划书 v1.1 §4.2 / P6；参考文档 §5.1–5.2）。
//
//  本阶段是**纯禁用态占位**：
//  - 设备名只读展示（按平台：iOS `iphone-jack` / macOS `mac-jack`），旁边留「改名 = 新设备」的提示位；
//  - 同步目录行「未接入（开发中）」，两个按钮都是禁用态外观，点击只弹轻提示；
//  - **不读不写任何同步设置键**（避开与同步开发分支的冲突，参考文档 §7 边界表）；
//  - 「立即同步」按下时调 `SyncTrigger.shared.onManualRequest()`（空实现，S6 接入点 4）。
//
//  视觉纪律（计划书 1.2 / 2.1）：沿用设置域分组 + 实色面板；不铺黄色（同步无主 CTA 语义），
//  禁用态一律靠降透明度 + 次文字表达，不新增颜色。
//

import SwiftUI

struct SyncSettingsSection: View {
    /// 设备名默认展示值：按平台取（iOS `iphone-jack` / macOS `mac-jack`）。
    /// 只读展示；真实设备名将来由同步实现方接管，本阶段不在任何平台写设置键。
    static var deviceNamePlaceholder: String {
        #if os(iOS)
        return "iphone-jack"
        #else
        return "mac-jack"
        #endif
    }

    @State private var toast: String?

    var body: some View {
        SettingsKnockGroup("同步", systemImage: "arrow.triangle.2.circlepath") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    deviceNameRow

                    KnockText(
                        "改名会被视为一台新设备，同步进度从零开始；同一台机器请勿改名。",
                        role: .caption,
                        color: KnockTokens.textTertiary,
                        lineSpacing: 2
                    )

                    KnockDivider()

                    folderRow

                    actions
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
    }

    // MARK: - 行

    private var deviceNameRow: some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockText("本机设备名", role: .rowTitle)
            Spacer(minLength: KnockTokens.spacingS)
            KnockText(
                Self.deviceNamePlaceholder,
                role: .captionStrong,
                color: KnockTokens.textSecondary,
                lineLimit: 1
            )
            KnockBadge(text: "只读")
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("本机设备名 \(Self.deviceNamePlaceholder)，只读")
    }

    private var folderRow: some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockText("同步目录", role: .rowTitle)
            Spacer(minLength: KnockTokens.spacingS)
            KnockText("未接入（开发中）", role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("同步目录，未接入，开发中")
    }

    private var actions: some View {
        HStack(spacing: KnockTokens.spacingM) {
            Button("选择同步目录") { showToast(Self.unavailableToast) }
                .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))
                .disabledAppearance()
                .accessibilityHint("同步功能尚未开放")

            Button("立即同步") {
                // 同步接入点 4（空实现）：功能未开放，按下只弹提示，不做任何读写。
                SyncTrigger.shared.onManualRequest()
                showToast(Self.unavailableToast)
            }
            .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: KnockTokens.buttonHeight))
            .disabledAppearance()
            .accessibilityHint("同步功能尚未开放")

            Spacer(minLength: 0)
        }
    }

    // MARK: - 轻提示

    private static let unavailableToast = "同步功能尚未开放"

    private func showToast(_ message: String) {
        withAnimation { toast = message }
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.8) {
            if toast == message { withAnimation { toast = nil } }
        }
    }
}

// MARK: - 禁用态外观

private extension View {
    /// 禁用态外观：降透明度表达「不可用」，但保留命中区域 —— 点击只弹「尚未开放」。
    func disabledAppearance() -> some View {
        opacity(0.45)
    }
}