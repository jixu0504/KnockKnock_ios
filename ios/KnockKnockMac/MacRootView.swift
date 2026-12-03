//
//  MacRootView.swift
//  敲敲门 Mac 端两栏桌面布局（Mac 专属，不参与 iOS 编译）。
//
//  三层视觉（对照用户参考图）：
//  第 1 层（最底）：`KnockCamoBackground()` —— 纯色 canvas + 斜切迷彩 + ZENLESS 大字块，铺满整个窗口；
//  第 2 层（浮起）：顶部品牌栏 —— 独立圆角面板，黄色手机 logo + 「knock knock」白粗小写字，
//                  横向贯穿，四周留边距，**不放红色 X 键**（用户明确要求不还原）；
//  第 3 层（浮起）：下方 HStack 自绘两栏 —— 左栏固定 320pt + 右栏吃满剩余宽度，各自独立圆角面板。
//
//  三块面板都是「比背景略亮」的深色实底 + 1.5pt 描边，面板之间 14pt 间隙、与窗口边缘 18pt 边距，
//  形成「浮在背景之上」的层次；不使用 `NavigationSplitView`（会贴边，失去悬浮感），
//  也不用 blur 材质（设计系统纪律：实色 / 低不透明度实色，不用毛玻璃）。
//

import SwiftUI

struct MacRootView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @EnvironmentObject private var router: AppRouter
    @StateObject private var model = MacSidebarModel.shared
    /// 设置页作为右栏目标呈现（不再用 sheet）。

    static let sidebarWidth: CGFloat = 320
    static let gap: CGFloat = 14
    private static let windowPadding: CGFloat = 18
    private static let brandBarHeight: CGFloat = 62

    var body: some View {
        ZStack {
            // 第 1 层：ZENLESS 背景（大字块 + 斜切纹理），铺满整窗、位于所有面板之下
            KnockCamoBackground(megaTextOpacity: 2.8)

            VStack(spacing: Self.gap) {
                brandBar

                HStack(spacing: Self.gap) {
                    MacSidebar(model: model)
                        .frame(width: Self.sidebarWidth)

                    MacChatPane(model: model)
                        .frame(maxWidth: .infinity)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .padding(Self.windowPadding)
        }
        .frame(minWidth: 940, minHeight: 620)
        .background(KnockTokens.canvas)

        .task {
            // 等 shared 图与播种就绪，再读取列表（App 层已 start，此处幂等）
            await environment.start()
            await model.loadIfNeeded()
            await runSettingsRouteHookIfNeeded()
            keepWindowOnScreen()
        }
    }

    /// 窗口位置若被恢复到屏幕外（多显示器拔插 / 历史状态残留），这里拉回主屏中央。
    /// 否则会出现「进程在跑但看不到窗口」，用户以为 App 挂了。
    private func keepWindowOnScreen() {
        guard let screen = NSScreen.main else { return }
        let visible = screen.visibleFrame
        for window in NSApp.windows where window.isVisible || window.canBecomeKey {
            let frame = window.frame
            guard !visible.intersects(frame) else { continue }
            window.setFrameOrigin(
                CGPoint(
                    x: visible.midX - frame.width / 2,
                    y: visible.midY - frame.height / 2
                )
            )
        }
    }

    /// 验证钩子（仅启动参数）：`--mac-settings-route <appearance|providers|backup|…>`
    /// 自动打开设置并推入指定二级页，用于免交互核对设置页各功能是否真的可用。
    private func runSettingsRouteHookIfNeeded() async {
        let args = ProcessInfo.processInfo.arguments
        guard let index = args.firstIndex(of: "--mac-settings-route"), index + 1 < args.count else { return }
        let key = args[index + 1].lowercased()
        let route: Route
        switch key {
        case "appearance": route = .settingsAppearance
        case "accessibility": route = .settingsAccessibility
        case "providers", "provider": route = .settingsProviders
        case "backup", "backups": route = .settingsBackup
        case "chat-performance", "performance": route = .settingsChatPerformance
        case "prompt", "prompts", "prompt-editor": route = .settingsPromptEditor
        case "notifications": route = .settingsNotifications
        case "debug-logs", "logs": route = .settingsDebugLogs
        case "memory": route = .memoryList
        default: return
        }
        try? await Task.sleep(nanoseconds: 1_200_000_000)
        model.openSettings(router: router)
        try? await Task.sleep(nanoseconds: 1_500_000_000)
        router.settingsPath.append(route)
    }

    // MARK: - 第 2 层：顶部品牌栏（独立圆角面板，跨全宽）

    private var brandBar: some View {
        HStack(spacing: KnockTokens.spacingM) {
            Image("KnockPhone")
                .resizable()
                .scaledToFit()
                .frame(width: 42, height: 42)
                .accessibilityHidden(true)

            KnockText("knock knock", role: .brand, tracking: -0.2, lineLimit: 1)

            Spacer(minLength: KnockTokens.spacingS)

            Button {
                model.openSettings(router: router)
            } label: {
                Image(systemName: "gearshape.fill")
                    .font(.system(size: 15, weight: .heavy))
                    .foregroundStyle(KnockTokens.textPrimary)
                    .frame(width: 34, height: 34)
                    .background(Circle().fill(KnockTokens.rowIconWell))
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("设置")
        }
        .padding(.horizontal, KnockTokens.spacingL)
        .frame(height: Self.brandBarHeight)
        .background {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .fill(KnockTokens.panel.opacity(0.92))
        }
        .overlay {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
    }
}