import SwiftUI
import AppKit

/// 私有窗口快照：仅在设置 KNOCKDEV_SNAPSHOT_PATH 时，把本 App 自己的窗口内容
/// 渲染为 PNG 后退出。用于 CI/无人工时验证界面，不截取系统桌面。
enum WindowSnapshot {
    static func captureIfRequested() {
        guard let path = ProcessInfo.processInfo.environment["KNOCKDEV_SNAPSHOT_PATH"],
              !path.isEmpty else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) {
            let window = NSApp.windows.first(where: { $0.isVisible && $0.contentView != nil })
                ?? NSApp.windows.first
            defer { NSApp.terminate(nil) }
            guard let view = window?.contentView else { return }
            let bounds = view.bounds
            guard bounds.width > 10, bounds.height > 10,
                  let rep = view.bitmapImageRepForCachingDisplay(in: bounds) else { return }
            view.cacheDisplay(in: bounds, to: rep)
            if let data = rep.representation(using: .png, properties: [:]) {
                try? data.write(to: URL(fileURLWithPath: path))
            }
        }
    }
}

@main
struct KnockDevApp: App {
    @StateObject private var logs: LogStore
    @StateObject private var devices: DeviceStore

    init() {
        let logs = LogStore()
        _logs = StateObject(wrappedValue: logs)
        _devices = StateObject(wrappedValue: DeviceStore(log: logs))
    }

    var body: some Scene {
        WindowGroup("KnockDev") {
            ContentView()
                .environmentObject(logs)
                .environmentObject(devices)
                .frame(minWidth: 940, minHeight: 640)
                .onAppear {
                    NSApp.setActivationPolicy(.regular)
                    NSApp.activate(ignoringOtherApps: true)
                    WindowSnapshot.captureIfRequested()
                }
        }
        .defaultSize(width: 1080, height: 760)
        .commands {
            CommandGroup(replacing: .newItem) {}
        }
    }
}
