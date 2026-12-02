//
//  KnockKnockMacApp.swift
//  敲敲门 Mac 端入口（计划书 v1.1 §6-P2 / §7.3；D-M2：本期沿用标签页）。
//
//  与 iOS 的 `KnockKnockApp` 的差别（业务代码零改动，只换壳）：
//  - 根视图换成 `MacRootView`（品牌栏 + 左栏会话列表 + 右栏聊天，两栏桌面布局）；
//    iOS 仍走 `RootTabView`（4 Tab），Mac 不再复用标签页壳；
//  - 注入同一套 `AppEnvironment` / `SettingsStore` / `AppRouter`，深链走同一个 `AppRouter.handle(url:)`；
//  - 窗口默认 1200×800（`.defaultSize`），菜单命令见 `MacCommands`；
//  - **不注册 A7 后台刷新**（`BGTaskScheduler` 在 macOS 不存在）：A7 退化为前台 tick + 启动补算，
//    由 `AppEnvironment.start()` 里的 `bridge.startA7Glue()` 承担；
//  - 同步接缝（P6）：启动调 `SyncTrigger.onAppLaunch()`，`scenePhase == .active` 调 `onWindowFocus()`；
//    这两个调用现在是空实现，同步开发时只改 `SyncTrigger` 内部。
//
//  结构上刻意把「内容 + 生命周期」放在 `MacRootContent`（一个 View）里，与 iOS 的 `RootShell`
//  同构：`scenePhase` 必须由 View 侧的 `@Environment` 观察才会随窗口焦点可靠刷新；
//  App 层只持有 `environment` / `router`，好让 `.commands` 拿到同一个 router。
//
//  bundle id 用独立值 `com.xsbcjx.knockknock.mac`（D-M1）：与 iOS 分容器，可同机共存，
//  代价是 Mac 端要重填供应商配置，属预期。
//

import SwiftUI

@main
struct KnockKnockMacApp: App {
    @StateObject private var environment = AppEnvironment.shared
    @StateObject private var router = AppRouter()

    var body: some Scene {
        Window("敲敲", id: "main") {
            MacRootContent()
                .environmentObject(environment)
                .environmentObject(environment.settings)
                .environmentObject(router)
        }
        .defaultSize(width: 1200, height: 800)
        .commands {
            MacCommands(model: MacSidebarModel.shared)
        }
    }
}

// MARK: - Mac 壳根内容（生命周期钩子 + 深链）

/// 注意：这里**不能**声明成 `private`。私有顶层类型的 Swift mangled name 会带上
/// 「(unknown context at $地址)」，地址每次编译都变 → macOS 窗口状态恢复的标识符随之变化：
/// 恢复失败后 AppKit 不会补建窗口，启动即「有进程无窗口」。声明为 internal 后标识符稳定。
struct MacRootContent: View {
    @EnvironmentObject private var environment: AppEnvironment
    @EnvironmentObject private var router: AppRouter
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        MacRootView()
            // 敲敲自绘长按菜单的唯一宿主（与 iOS 壳一致）
            .knockMenuHost()
            // 深链（Info-macOS.plist CFBundleURLTypes: knock / knockknock）
            .onOpenURL { url in
                _ = router.handle(url: url)
            }
            .onChange(of: scenePhase) { _, phase in
                // 同步接入点 2：窗口重新获得焦点（macOS 用 .active，等价于 iOS 回前台）
                if phase == .active {
                    SyncTrigger.shared.onWindowFocus()
                }
            }
            .task {
                // 随包字体注册：macOS 没有 UIAppFonts，且资源同步组会把 Resources/Fonts
                // 拍平到 Contents/Resources 根，ATSApplicationFontsPath 找不到，必须运行时注册。
                KnockFonts.registerBundledFonts()
                await environment.start()
                // 同步接入点 1：App 启动（空实现；同步时只改 SyncTrigger 内部）
                SyncTrigger.shared.onAppLaunch()
            }
    }
}