//
//  GlassInputBar.swift
//  「敲敲」聊天输入栏（P1 视觉重写；文件名与对外 API 保留）。
//
//  设计依据：docs/敲敲UI改版计划书-v1.1.md
//  - 第 1.2 节条形栏规格 + 2.2 节：**黑底 + 1.5pt 描边胶囊输入框 + 黄色圆形发送/停止键**；
//    输入框底 = 行色（深 `#171717` / 浅 `#F7F7F5`），1.5pt 次描边，圆角=胶囊；
//    黄 = 主 CTA（发送 / 停止是聊天页唯一黄按钮）；蓝只用于消息气泡，不做按钮；
//  - 第 7.1 节验收 10：输入栏描边胶囊 + 键盘吸附；
//  - 禁止毛玻璃 / `.bar` 材质 / 半透明底 —— 输入栏一律实色 `KnockTokens.canvas` + 1pt 顶部分隔线。
//
//  保留的既有能力（业务零改动）：
//  - **键盘避让采用显式监听**（keyboardWillShow/Hide 抬升输入栏），不依赖父视图 safeArea 推导
//    （TabView + NavigationStack + safeAreaInset 组合下更可靠）；`SelfTestLog` 打点原样保留；
//  - 回调签名不变：`onSend` / `onCancel` / `onAddAttachment`；`placeholder` 可覆盖（群聊用）；
//  - 多行输入最多显示 3 行，超出后滚动；Dynamic Type 大字号下不裁切。
//
//  可访问性：
//  - 发送 / 停止 / 附件按钮均有 `accessibilityLabel`，最小命中 44pt 由按钮 frame 保证；
//  - 输入框文字经 `KnockTypography`（Dynamic Type）；光标品牌黄；占位符次文字灰；
//  - 发送按钮禁用态（空草稿）用中性灰阶，不只靠颜色区分（图标同时变淡 + disabled 语义）。
//

import SwiftUI

extension View {
    @ViewBuilder func knockDismissComposerOnTap() -> some View {
        #if os(iOS)
        self.contentShape(Rectangle()).simultaneousGesture(TapGesture().onEnded {
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder),
                                            to: nil, from: nil, for: nil)
        })
        #else
        self
        #endif
    }
}
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

struct GlassInputBar: View {
    @Binding var text: String
    var isStreaming: Bool
    var placeholder: String = "输入消息…"
    var onSend: () -> Void
    var onCancel: () -> Void
    /// T42：附件（+）→ PhotosPicker → 发送图片
    var onAddAttachment: () -> Void = {}
    /// 表情按钮（仅线上模式传入；nil = 不显示）。
    var onOpenEmoji: (() -> Void)? = nil
    /// 是否绘制自己的实色页底与顶部分隔线。
    ///
    /// iOS 全屏聊天需要（页底即屏幕底）；Mac 分栏里输入栏坐在右栏面板内，
    /// 再画一层 `canvas` 会在面板上切出一条纯黑横带（与面板底色不一致），故传 false 融进面板。
    var showsBackdrop: Bool = true

    @FocusState private var isFocused: Bool
    /// 键盘抬升高度（已扣除底部安全区，避免重复留白）
    @State private var keyboardInset: CGFloat = 0
    #if os(macOS)
    /// Return 键本地监视器（见 `installReturnKeyMonitor`）。
    @State private var returnKeyMonitor: Any?
    #endif

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.colorSchemeContrast) private var colorSchemeContrast

    private var canSend: Bool {
        !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    private var fieldStrokeColor: Color {
        colorSchemeContrast == .increased ? KnockTokens.strokeContrast : KnockTokens.strokeSecondary
    }

    var body: some View {
        HStack(alignment: .bottom, spacing: KnockTokens.spacingS) {
            attachmentButton
            if let onOpenEmoji { emojiButton(onOpenEmoji) }
            inputField
            trailingButton
        }
        .padding(.horizontal, KnockTokens.spacingM)
        .padding(.vertical, KnockTokens.spacingS)
        // 实色页底（禁止 .bar / 毛玻璃）；分栏内交由父面板出底色
        .background(showsBackdrop ? KnockTokens.canvas : Color.clear)
        .overlay(alignment: .top) {
            if showsBackdrop {
                Rectangle()
                    .fill(KnockTokens.stroke)
                    .frame(height: KnockTokens.hairline)
                    .accessibilityHidden(true)
            }
        }
        // 键盘抬升：输入栏整体上移键盘高度（父视图需 ignoresSafeArea(.keyboard)，见 ChatView）
        .padding(.bottom, keyboardInset)
        .animation(.easeOut(duration: 0.22), value: keyboardInset)
        #if os(iOS)
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillChangeFrameNotification)) { note in
            guard let end = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect,
                  let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene })
                    .first(where: { $0.activationState == .foregroundActive }) else { return }
            let screen = scene.screen.bounds
            keyboardInset = end.maxY >= screen.maxY ? max(0, screen.intersection(end).height - Self.bottomSafeAreaInset) : 0
        }
        #else
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillShowNotification)) { note in
            guard
                let end = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect else { return }
            let safeBottom = Self.bottomSafeAreaInset
            keyboardInset = max(0, end.height - safeBottom)
            SelfTestLog.add("input keyboardWillShow height=\(end.height) safeBottom=\(safeBottom) inset=\(keyboardInset)")
        }
        #endif
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillHideNotification)) { _ in
            keyboardInset = 0
            SelfTestLog.add("input keyboardWillHide")
        }
        #if os(macOS)
        // Return 发送、Shift+Return 换行。
        // 不能用 `.onKeyPress`：`TextField(axis: .vertical)` 在 macOS 上会把 Return 当换行
        // 在自己的编辑器中消费掉，修饰器收不到该事件；只能在 AppKit 事件链更外层拦截。
        .onAppear { installReturnKeyMonitor() }
        .onDisappear { removeReturnKeyMonitor() }
        #endif
    }

    #if os(macOS)
    /// 仅在输入框聚焦时拦截 Return（36 = 主键盘 Return，76 = 小键盘 Enter）。
    /// 未聚焦时原样返回事件，不干扰窗口内其他控件。
    private func installReturnKeyMonitor() {
        guard returnKeyMonitor == nil else { return }
        returnKeyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { event in
            guard isFocused, event.keyCode == 36 || event.keyCode == 76 else { return event }
            // Shift+Return 保留换行（交回 TextField 自己处理）
            if event.modifierFlags.contains(.shift) { return event }
            guard canSend else { return nil }
            onSend()
            return nil
        }
    }

    private func removeReturnKeyMonitor() {
        if let monitor = returnKeyMonitor {
            NSEvent.removeMonitor(monitor)
            returnKeyMonitor = nil
        }
    }
    #endif

    // MARK: 附件（+）— 圆形描边按钮

    private var attachmentButton: some View {
        Button(action: onAddAttachment) {
            Image(systemName: "plus")
                .font(.system(size: 18, weight: .heavy))
                .foregroundStyle(KnockTokens.textPrimary)
                .frame(width: 40, height: 40)
                .background(Circle().fill(KnockTokens.plusCircle))
                // 视觉 36pt、命中区补齐到 44pt
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("添加附件")
    }

    /// 表情入口：与附件按钮同尺寸同风格（圆形描边），仅在线上模式渲染。
    private func emojiButton(_ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: "face.smiling")
                .font(.system(size: 18, weight: .heavy))
                .foregroundStyle(KnockTokens.textPrimary)
                .frame(width: 40, height: 40)
                .background(Circle().fill(KnockTokens.plusCircle))
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("选择表情")
    }

    // MARK: 输入框（胶囊 + 1.5pt 描边 + 行底 + 多行自适应）

    private var inputField: some View {
        TextField("", text: $text, prompt: promptText, axis: .vertical)
            .lineLimit(1...3)
            .font(KnockTypography.font(.body, dynamicTypeSize: dynamicTypeSize))
            .foregroundStyle(KnockTokens.bubbleIncomingText)
            .tint(KnockTokens.chatBlue)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .padding(.horizontal, KnockTokens.spacingM)
            .padding(.vertical, KnockTokens.spacingS)
            .frame(minHeight: KnockTokens.composerHeight)
            .background {
                // 参考图：白色胶囊输入框（浅色主题补 1pt 描边分层）
                RoundedRectangle(cornerRadius: KnockTokens.composerRadius, style: .continuous)
                    .fill(Color.white)
                    .overlay {
                        RoundedRectangle(cornerRadius: KnockTokens.composerRadius, style: .continuous)
                            .strokeBorder(KnockTokens.strokeSubtleWhite, lineWidth: 1)
                    }
            }
            .overlay {
                RoundedRectangle(cornerRadius: KnockTokens.composerRadius, style: .continuous)
                    .strokeBorder(fieldStrokeColor, lineWidth: KnockTokens.strokeWidth)
                    .allowsHitTesting(false)
            }
            .focused($isFocused)
            .frame(minHeight: 44)
            .contentShape(Rectangle())
            .simultaneousGesture(TapGesture().onEnded { isFocused = true })
            .accessibilityLabel(placeholder)
    }

    /// 占位符：次文字灰（计划书 1.2：占位符 `#9A9A9A`）。
    private var promptText: Text {
        Text(placeholder)
            .font(KnockTypography.font(.body, dynamicTypeSize: dynamicTypeSize))
            .foregroundStyle(Color(hex: 0x9A9A9A))
    }

    // MARK: 发送 / 停止（黄色圆形主 CTA）

    @ViewBuilder
    private var trailingButton: some View {
        if isStreaming {
            Button(action: onCancel) {
                Image(systemName: "stop.fill")
                    .font(.system(size: 13, weight: .heavy))
                    .foregroundStyle(KnockTokens.onElectric)
                    .frame(width: 36, height: 36)
                    .background(Circle().fill(KnockTokens.electric))
                    .overlay {
                        Circle().strokeBorder(KnockTokens.electricRing, lineWidth: KnockTokens.strokeWidth)
                    }
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("停止生成")
        } else {
            Button(action: onSend) {
                // 禁用态用「暗蓝」而非灰底：暗色主题下灰底几乎不可见，暗蓝仍能读出这是发送钮
                KnockText("发送", role: .captionStrong, color: canSend ? .white : Color.white.opacity(0.55), lineLimit: 1)
                    .frame(width: 40, height: 40)
                    .background(Circle().fill(canSend ? KnockTokens.chatBlue : KnockTokens.chatBlue.opacity(0.26)))
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(!canSend)
            .accessibilityLabel("发送消息")
        }
    }

    /// 当前窗口底部安全区（键盘 frame 已包含该区域，需扣除避免双倍留白）
    private static var bottomSafeAreaInset: CGFloat {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        for scene in scenes {
            if let window = scene.windows.first(where: { $0.isKeyWindow }) ?? scene.windows.first {
                return window.safeAreaInsets.bottom
            }
        }
        return 0
    }
}
