//
//  TempGroupAutomation.swift
//  0.4.3 R4：临时群聊 + 群成员移除的**取证 / 截图钩子**（仅启动参数启用，对用户路径零影响）。
//
//  解决的问题：模拟器无触控环境，验收要 4 张截图 —— 联系人三分类、发起偶遇表单、
//  临时群内页、成员移除确认 —— 必须有稳定的启动参数把界面开到目标状态。
//
//  启动参数：
//  - `--contacts-category temp|groups|private`：联系人页二级分类初始选中项；
//  - `--tempgroup-create-demo`：进入联系人页后自动打开「发起偶遇」表单（截图用）；
//  - `--tempgroup-chat-demo`：确保存在一个临时群 → 直接进群（截图用）；
//  - `--tempgroup-cleanup`：删除全部临时群（截图后清理 DB，避免污染回归自检）；
//  - `--group-open-first-demo`：打开第一位既有群聊（配合 `--group-open-members`
//    `--group-member-remove-demo` 截「移出成员」二次确认）。
//
//  证据：控制台 `[KnockKnock][GroupSelfTest]` 前缀（NSLog），可用
//  `xcrun simctl launch --console-pty` 落盘。
//

import Foundation

@MainActor
enum TempGroupAutomation {
    private static var didRun = false

    private static var arguments: [String] { ProcessInfo.processInfo.arguments }

    /// 联系人页二级分类初始选中项（`--contacts-category temp`）
    static var requestedCategory: ContactsCategory? {
        guard let index = arguments.firstIndex(of: "--contacts-category"),
              index + 1 < arguments.count else { return nil }
        switch arguments[index + 1].lowercased() {
        case "temp", "tmp", "tempgroups", "temp_groups": return .tempGroups
        case "groups", "group": return .groups
        case "private", "chat", "privatechats": return .privateChat
        default: return nil
        }
    }

    /// 「发起偶遇」表单自动打开（截图用）
    static var createSheetRequested: Bool { arguments.contains("--tempgroup-create-demo") }

    /// 自动创建 / 打开一个临时群聊（截图用）
    static var chatDemoRequested: Bool { arguments.contains("--tempgroup-chat-demo") }

    /// 清理全部临时群（截图后跑，保证回归自检的 DB 干净）
    static var cleanupRequested: Bool { arguments.contains("--tempgroup-cleanup") }

    /// 打开第一位既有群聊（供成员移除截图）
    static var openFirstGroupRequested: Bool { arguments.contains("--group-open-first-demo") }

    static var isEnabled: Bool {
        requestedCategory != nil || createSheetRequested || chatDemoRequested
            || cleanupRequested || openFirstGroupRequested
    }

    /// 由联系人页（RolesView.task）在列表加载后调用。
    static func runIfNeeded(environment: AppEnvironment, router: AppRouter) async {
        guard isEnabled, !didRun else { return }
        didRun = true

        if cleanupRequested {
            await runCleanup(environment: environment)
            return
        }

        // 截图前确保有临时群数据（空库 / 首次装机也能出图）
        if chatDemoRequested || createSheetRequested || requestedCategory == .tempGroups {
            await ensureTempGroupExists(environment: environment)
        }

        // 临时群内页：确保数据落库后再进群
        if chatDemoRequested, case .success(let items) = await environment.bridge.loadTempGroups(),
           let first = items.first {
            try? await Task.sleep(nanoseconds: 700_000_000)
            GroupSelfTestLog.add(
                "tempGroup demo openChat id=\(first.sessionId) name=\(first.name) " +
                "members=\(first.memberNamesText) scene=\(first.sceneSummary)"
            )
            router.openGroupChat(sessionId: first.sessionId)
        }

        // 既有群聊（成员移除截图）：优先打开「成员 ≥ 2」的 group_（否则移出入口是禁用态，截图无意义）
        if openFirstGroupRequested, case .success(let groups) = await environment.bridge.loadGroups(),
           let first = groups.first(where: { $0.memberCount >= 2 }) ?? groups.first {
            try? await Task.sleep(nanoseconds: 500_000_000)
            GroupSelfTestLog.add(
                "tempGroup demo openGroup id=\(first.sessionId) name=\(first.name) members=\(first.memberCount)"
            )
            router.openGroupChat(sessionId: first.sessionId)
        }
    }

    // MARK: - 内部

    /// 保证至少存在一个临时群；没有就用真实 `createTempGroup` 造一个（同一桥 / 同一 DB 路径）。
    private static func ensureTempGroupExists(environment: AppEnvironment) async {
        if case .success(let items) = await environment.bridge.loadTempGroups(), !items.isEmpty {
            GroupSelfTestLog.add("tempGroup demo reuse count=\(items.count) first=\(items.first?.name ?? "-")")
            return
        }
        guard case .success(let roles) = await environment.bridge.loadRoles(), !roles.isEmpty else {
            GroupSelfTestLog.add("tempGroup demo FAIL reason=no-roles")
            return
        }
        let anchor = roles.first(where: \.hasSession) ?? roles[0]
        let meets = roles.filter { $0.id != anchor.id }.prefix(2).map(\.id)
        guard !meets.isEmpty else {
            GroupSelfTestLog.add("tempGroup demo FAIL reason=no-meet-role")
            return
        }
        let scene = TempGroupCreateView.defaultScene
        switch await environment.bridge.createTempGroup(
            memberOperatorIds: Array(meets.prefix(1)),
            anchorOperatorId: anchor.id,
            sceneText: scene
        ) {
        case .success(let sessionId):
            GroupSelfTestLog.add(
                "tempGroup demo created id=\(sessionId) anchor=\(anchor.id):\(anchor.name) " +
                "meets=\(meets.prefix(1)) scene=\(scene)"
            )
        case .failure(let error):
            GroupSelfTestLog.add("tempGroup demo create FAILED error=\(error.message)")
        }
    }

    /// 删除全部临时群（只删会话 + 消息域，记忆一行不删；用于截图后恢复干净 DB）。
    private static func runCleanup(environment: AppEnvironment) async {
        guard case .success(let items) = await environment.bridge.loadTempGroups() else {
            GroupSelfTestLog.add("tempGroup cleanup FAIL reason=load")
            return
        }
        GroupSelfTestLog.add("tempGroup cleanup start count=\(items.count) ids=\(items.map(\.sessionId))")
        var removed = 0
        for item in items {
            let error = await environment.bridge.deleteTempGroup(sessionId: item.sessionId)
            if let error {
                GroupSelfTestLog.add("tempGroup cleanup FAILED id=\(item.sessionId) error=\(error)")
            } else {
                removed += 1
            }
        }
        var remaining = -1
        if case .success(let after) = await environment.bridge.loadTempGroups() {
            remaining = after.count
        }
        GroupSelfTestLog.add("tempGroup cleanup RESULT removed=\(removed) remaining=\(remaining)")
    }
}