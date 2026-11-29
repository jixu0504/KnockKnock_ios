//
//  PhotoPendingBubble.swift
//  0.4.0 角色照片生成 · 聊天页「冲印中 / 失败重试」占位气泡（接收侧，角色发的）。
//
//  设计依据：docs/敲敲-角色照片生成-开发计划书-v1.md §4.4「三种状态 UI」+ 敲敲设计纪律：
//  - 与消息气泡**同款形状**：复用 `KnockBubbleShape(tail: .leading)`（接收侧左上小尖角）
//    与 `KnockTokens.bubbleIncoming` 底色，位置在时间线末尾（图片消息将要出现的地方）；
//  - 冲印中：左侧拍立得图标 + 阶段文案（「正在冲印…」/「正在取照片…」）+ 三点跳动进度；
//    停留 ≥3s 后右下角淡入「取消」小胶囊（`KnockSecondaryButtonStyle`），减少长任务失控感；
//  - 失败：同一位置换成「这张没拍成」+ 一句中文原因（来自 `PhotoEventDto.reason`）
//    + 「重试」按钮（仅 `retryable == true` 时显示）；
//  - 无毛玻璃 / 无渐变 / 无半透明白铺底（敲敲纪律）；实色令牌 + 1.5pt 描边按钮；
//  - 字体一律走 `KnockTypography.font(...)`（`KnockText` 内部出口），不写死 `.system` 文本字体
//    （SF Symbol 仍用系统字体：自定义字体不含符号，改了会变方块）；
//  - 减弱动态效果（reduceMotion）：三点静止、取消胶囊直接出现不做淡入。
//
//  可访问性：
//  - 事件文案是真实 `Text`（VoiceOver 直接朗读「正在冲印… 已等 3 秒」）；
//  - 进度点装饰 `.accessibilityHidden(true)`；两个按钮有明确中文可点击标签。
//

import SwiftUI

// MARK: - 占位气泡

/// 照片生成占位气泡：冲印中（带取消）/ 失败（带重试）。
///
/// 用法（ChatView 时间线末尾，`timeline-bottom` 之前）：
/// ```swift
/// PhotoPendingBubble(
///     mode: .pending(stage: "正在冲印…"),
///     elapsed: "已等 4 秒",
///     onCancel: { model.cancelPhoto() }
/// )
/// ```
struct PhotoPendingBubble: View {

    /// 气泡内容状态（与 `ChatViewModel.PhotoUIState` 解耦：DesignSystem 不依赖 Feature 层）。
    enum Mode: Equatable {
        /// 冲印中；`stage` 是桥返回的中文阶段文案（「正在冲印…」/「正在取照片…」）
        case pending(stage: String)
        /// 失败；`reason` 是桥返回的中文原因，`retryable` 决定是否显示重试
        case failed(reason: String, retryable: Bool)
    }

    var mode: Mode
    /// 可选等待时长文案（如「已等 4 秒」；冲印中才显示）
    var elapsed: String?
    /// 取消回调（冲印中、且停留满 3s 后按钮出现）
    var onCancel: (() -> Void)?
    /// 重试回调（失败态、`retryable == true` 时按钮出现）
    var onRetry: (() -> Void)?

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// ≥3s 后才出现的取消胶囊（离开冲印态时由 `.task(id:)` 重置）
    @State private var showsCancel = false

    /// 消息气泡同款最大宽度（`MessageBubble` 为 320）。
    private static let maxWidth: CGFloat = 320
    /// 冲印中停留多久出现「取消」（计划书：3 秒后出现取消）。
    private static let cancelDelay: UInt64 = 3_000_000_000

    // MARK: 配色（气泡内一律深字：深色主题下接收气泡是浅灰 `#E6E7EB`，与浅色主题同为浅底）

    /// 主文案：与接收气泡正文同色（`#0B0B0C`），深浅主题都可读。
    private var primaryTextColor: Color { KnockTokens.bubbleIncomingText }

    /// 次要文案（原因 / 等待时长）：主文字降透明度的深灰，**不用**随主题翻转的
    /// `KnockTokens.textSecondary`（深色主题那档 `#9A9A9A` 放在浅灰气泡上对比度不足）。
    private var secondaryTextColor: Color { KnockTokens.bubbleIncomingText.opacity(0.62) }

    /// 图标：冲印中用中性深灰（不抢视觉），失败用危险亮色（一眼看出这张没成）。
    private var iconColor: Color {
        switch mode {
        case .pending: return KnockTokens.bubbleIncomingText.opacity(0.72)
        case .failed: return KnockTokens.dangerBright
        }
    }

    // MARK: 状态派生

    private var isPending: Bool {
        if case .pending = mode { return true }
        return false
    }

    private var titleText: String {
        switch mode {
        case .pending(let stage): return stage.isEmpty ? "正在冲印…" : stage
        case .failed: return "这张没拍成"
        }
    }

    private var iconName: String { isPending ? "photo.fill" : "camera.fill" }

    // MARK: 本体

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            iconView
            VStack(alignment: .leading, spacing: 6) {
                titleRow
                if case .failed(let reason, _) = mode, !reason.isEmpty {
                    KnockText(reason, role: .caption, color: secondaryTextColor, lineLimit: 3)
                }
                actionRow
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(KnockBubbleShape(tail: .leading).fill(KnockTokens.bubbleIncoming))
        .frame(maxWidth: Self.maxWidth, alignment: .leading)
        .fixedSize(horizontal: false, vertical: true)
        // 进入冲印态满 3s → 右下角「取消」淡入；阶段文案变化（polling 第 N 次）不重置计时。
        .task(id: isPending) {
            showsCancel = false
            guard isPending, onCancel != nil else { return }
            try? await Task.sleep(nanoseconds: Self.cancelDelay)
            guard !Task.isCancelled, isPending else { return }
            withAnimation(reduceMotion ? nil : .easeOut(duration: 0.24)) {
                showsCancel = true
            }
        }
    }

    // MARK: 左侧图标

    private var iconView: some View {
        Image(systemName: iconName)
            // SF Symbol 保持系统字体（自定义字体不含符号，强改会显示方块）。
            .font(.system(size: 17, weight: .semibold))
            .foregroundStyle(iconColor)
            .frame(width: 20, height: 22, alignment: .center)
            .accessibilityHidden(true)
    }

    // MARK: 标题行（文案 + 三点进度）

    private var titleRow: some View {
        HStack(alignment: .center, spacing: 6) {
            KnockText(
                titleText,
                role: .bubble,
                color: primaryTextColor,
                lineLimit: 2
            )
            if isPending {
                PhotoPendingDots()
                    .padding(.top, 2)
            }
        }
    }

    // MARK: 底部一行（等待时长 + 取消 / 重试）

    /// 底部一行：左侧等待时长（可选），右侧动作胶囊（取消 / 重试）。
    ///
    /// 动作胶囊用「**固定高度常驻 + 透明度淡入**」表达，而不是 3s 后再插入一行：
    /// 实测在 LazyVStack 时间线里插入新行时外层行高不重算，胶囊会被裁在气泡底边；
    /// 常驻淡入既满足「≥3s 后淡入」，又保证任何滚动容器里布局稳定（气泡高度恒定）。
    @ViewBuilder
    private var actionRow: some View {
        switch mode {
        case .pending:
            HStack(alignment: .center, spacing: 6) {
                if let elapsed, !elapsed.isEmpty {
                    KnockText(elapsed, role: .caption, color: secondaryTextColor, lineLimit: 1)
                }
                Spacer(minLength: 0)
                if let onCancel {
                    Button {
                        onCancel()
                    } label: {
                        Text("取消")
                    }
                    .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: 30))
                    .opacity(showsCancel ? 1 : 0)
                    .allowsHitTesting(showsCancel)
                    .accessibilityHidden(!showsCancel)
                    .accessibilityLabel("取消照片生成")
                }
            }
            .frame(height: 30)
        case .failed(_, let retryable):
            if retryable, let onRetry {
                HStack(spacing: 0) {
                    Spacer(minLength: 0)
                    Button {
                        onRetry()
                    } label: {
                        Label("重试", systemImage: "arrow.clockwise")
                    }
                    .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: 30))
                    .accessibilityLabel("重试生成照片")
                }
                .frame(height: 30)
            }
        }
    }
}

// MARK: - 三点跳动进度（phase 动画；reduceMotion 时静止）

/// 冲印中进度点：三个小圆点错峰上下跳动（每点一个 `phaseAnimator` + 不同延迟形成波浪）。
/// 减弱动态效果时退化为静态三点（只保留「还在进行」的视觉提示）。
struct PhotoPendingDots: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private static let phases: [Double] = [0, 1]
    private static let dotSize: CGFloat = 5

    var body: some View {
        HStack(spacing: 3) {
            ForEach(0..<3, id: \.self) { index in
                dot(at: index)
            }
        }
        .frame(height: 10, alignment: .center)
        .accessibilityHidden(true)
    }

    @ViewBuilder
    private func dot(at index: Int) -> some View {
        let base = Circle()
            .fill(KnockTokens.chatBlue)
            .frame(width: Self.dotSize, height: Self.dotSize)
        if reduceMotion {
            base.opacity(0.7)
        } else {
            base
                .phaseAnimator(Self.phases) { content, phase in
                    content
                        .opacity(phase == 0 ? 0.35 : 1)
                        .offset(y: phase == 0 ? 1.5 : -2.5)
                } animation: { _ in
                    .easeInOut(duration: 0.42).delay(Double(index) * 0.14)
                }
        }
    }
}