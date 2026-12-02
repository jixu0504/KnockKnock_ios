//
//  MacCommands.swift
//  Mac 菜单栏命令（计划书 v1.1 §7.3、§12.3）：⌘1 私聊 / ⌘2 群聊 / ⌘, 设置。
//
//  命令统一驱动 `MacSidebarModel`（与左栏分段栏、到底部「日常信息」是同一份状态），
//  不再走 `AppRouter` 的 Tab 路径 —— Mac 端已换成两栏布局，没有 Tab 可切。
//  返回（⌘[）在分栏布局里没有意义（列表常驻、无导航栈可弹），随 Tab 命令一并移除。
//

import SwiftUI

struct MacCommands: Commands {
    @ObservedObject var model: MacSidebarModel

    var body: some Commands {
        // ⌘,：设置（macOS 习惯位置是 App 菜单的「设置…」）
        CommandGroup(replacing: .appSettings) {
            Button("设置…") { openSettings() }
                .keyboardShortcut(",", modifiers: .command)
        }

        // ⌘1 / ⌘2：切左栏分段（私聊 / 群聊）
        CommandGroup(after: .sidebar) {
            Button("私聊") { model.select(segment: .privateChat) }
                .keyboardShortcut("1", modifiers: .command)
            Button("群聊") { model.select(segment: .groupChat) }
                .keyboardShortcut("2", modifiers: .command)
            Divider()
            ForEach(MacRoleInfo.allCases) { info in
                Button(info.title) { model.selectInfo(info) }
            }
        }
    }

    private func openSettings() {
        // 设置不再是左栏入口；⌘, 仅切回私聊分段（避免菜单项点了没有任何反应）
        model.select(segment: .privateChat)
    }
}