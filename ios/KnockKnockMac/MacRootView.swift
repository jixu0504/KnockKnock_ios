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
    /// 设置页：两栏布局里没有 Tab 栏，入口放在品牌栏右侧。
    @State private var isSettingsPresented = false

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
        .sheet(isPresented: $isSettingsPresented) {
            // SettingsView 内部用 navigationDestination 做二级页，必须自带导航容器；
            // 它自己又隐藏了系统导航栏，所以关闭键只能由外层浮一层提供（否则无处可退）。
            ZStack(alignment: .topTrailing) {
                NavigationStack {
                    SettingsView()
                        .environmentObject(environment)
                        .environmentObject(environment.settings)
                        .environmentObject(router)
                }

                KnockCloseButton(label: "关闭设置") {
                    isSettingsPresented = false
                }
                .padding(KnockTokens.spacingM)
            }
            .frame(minWidth: 760, minHeight: 640)
        }
        .task {
            // 等 shared 图与播种就绪，再读取列表（App 层已 start，此处幂等）
            await environment.start()
            await model.loadIfNeeded()
        }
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
                isSettingsPresented = true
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