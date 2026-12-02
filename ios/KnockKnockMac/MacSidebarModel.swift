//
//  MacSidebarModel.swift
//  敲敲门 Mac 端左栏数据源（Mac 专属，不参与 iOS 编译）。
//
//  职责：
//  - 两套列表：私聊会话（`bridge.loadSessions()`，剔除 `tmpgroup_` 临时群）+ 正式群聊（`loadGroups()`，
//    shared 侧只返回 `group_*`，临时群不进左栏，符合「Mac 端不还原临时群聊」的约束）；
//  - 选中态：私聊 / 群聊 / 底部「日常信息」里的功能页，右栏据此渲染；
//  - 用户身份首字（底部胶囊头像位）：`bridge.loadUserProfile()` 的昵称首字，读不到时回退「我」。
//
//  数据全部来自真实 Shared 桥（SQLite），本文件不新增任何持久化键。
//

import SwiftUI

// MARK: - 左栏分段（单人 / 双人）

enum MacSidebarSegment: String, CaseIterable, Hashable, Identifiable {
    case privateChat
    case groupChat

    var id: String { rawValue }

    /// 无障碍标签（纯图标分段只靠它朗读）。
    var accessibilityTitle: String {
        switch self {
        case .privateChat: return "私聊"
        case .groupChat: return "群聊"
        }
    }

    var systemImage: String {
        switch self {
        case .privateChat: return "person.fill"
        case .groupChat: return "person.2.fill"
        }
    }
}

// MARK: - 右栏目标

enum MacPaneTarget: Hashable {
    case session(id: String)
    case group(id: String)
}

// MARK: - 左栏数据源

@MainActor
final class MacSidebarModel: ObservableObject {
    @Published var segment: MacSidebarSegment = .privateChat
    @Published private(set) var sessions: [SessionItem] = []
    @Published private(set) var groups: [GroupItem] = []
    @Published var selection: MacPaneTarget?
    @Published private(set) var isLoading = false
    @Published private(set) var errorText: String?
    /// 底部胶囊头像位的首字（昵称首字，读不到时「我」）。
    @Published private(set) var userInitial: String = "我"
    @Published private(set) var nickname: String = ""
    /// 底部「角色控件」当前选中的分组（日常信息 / 关键信息 / 活动信息）。
    @Published var infoSection: MacRoleInfo = .daily
    /// 右栏是否正在展示角色信息页（false = 展示聊天）。
    @Published var isShowingRoleInfo = false
    /// 「关键信息」请求打开聊天模式弹窗的序号（每次 +1 触发一次）。
    @Published private(set) var modeSwitchRequest = 0

    /// Mac 壳唯一实例：根视图与菜单命令共用同一份选中态。
    static let shared = MacSidebarModel()

    private let bridge: AppGraphClient
    private var didLoad = false
    /// 启动参数指定的初始分段（数据加载完成后再应用，才能选到第一条）。
    private var pendingSegment: MacSidebarSegment?
    /// 启动参数指定的初始「角色控件」分组（数据加载完成后再应用）。
    private var pendingInfo: MacRoleInfo?
    /// 截图钩子：`--mac-empty` 强制空列表（验证空态视觉，不影响真实数据）。
    private let forcesEmptyList = ProcessInfo.processInfo.arguments.contains("--mac-empty")

    init(bridge: AppGraphClient = AppGraphClient.shared) {
        self.bridge = bridge
        // 截图/验证钩子（仅启动参数）：`--mac-tab group|chats` 直接落到对应分段；
        // `--mac-info daily|key|activity` 直接打开右栏角色信息页。无参数零影响。
        let args = ProcessInfo.processInfo.arguments
        if let index = args.firstIndex(of: "--mac-tab"), index + 1 < args.count {
            let target: MacSidebarSegment = args[index + 1].lowercased() == "group" ? .groupChat : .privateChat
            segment = target
            pendingSegment = target
        }
        if let index = args.firstIndex(of: "--mac-info"), index + 1 < args.count,
           let info = MacRoleInfo(rawValue: args[index + 1].lowercased()) {
            pendingInfo = info
        }
    }

    // MARK: 派生

    /// 私聊：`loadSessions()` 去掉临时群（`tmpgroup_*`）与正式群（`group_*`）。
    var privateSessions: [SessionItem] {
        let items = sessions.filter { !$0.id.hasPrefix("tmpgroup_") && !$0.id.hasPrefix("group_") }
        return forcesEmptyList ? [] : items
    }

    /// 群聊列表（`loadGroups()` 只返回 `group_*` 正式群，临时群不在其中）。
    var visibleGroups: [GroupItem] {
        forcesEmptyList ? [] : groups
    }

    var isEmptyForCurrentSegment: Bool {
        switch segment {
        case .privateChat: return privateSessions.isEmpty
        case .groupChat: return visibleGroups.isEmpty
        }
    }

    // MARK: 加载

    func loadIfNeeded() async {
        guard !didLoad else { return }
        didLoad = true
        await reload()
    }

    func reload() async {
        isLoading = true
        defer { isLoading = false }

        switch await bridge.loadSessions() {
        case .success(let items):
            // 临时群（tmpgroup_*）在 Mac 端完全不出现：左栏「群聊」只列正式群。
            sessions = items.filter { !$0.id.hasPrefix("tmpgroup_") }
            errorText = nil
        case .failure(let error):
            errorText = error.message
        }

        switch await bridge.loadGroups() {
        case .success(let items):
            groups = items
        case .failure(let error):
            if errorText == nil { errorText = error.message }
        }

        await loadIdentity()

        if let pendingSegment {
            self.pendingSegment = nil
            select(segment: pendingSegment)
        } else {
            selectDefaultIfNeeded()
        }

        if let pendingInfo {
            self.pendingInfo = nil
            selectInfo(pendingInfo)
        }
    }

    private func loadIdentity() async {
        guard case .success(let profile) = await bridge.loadUserProfile() else { return }
        nickname = profile.nickname
        let trimmed = profile.nickname.trimmingCharacters(in: .whitespacesAndNewlines)
        if let first = trimmed.first {
            userInitial = String(first)
        }
    }

    /// 首次加载后默认选中第一条私聊（Mac 打开即见到聊天，而不是空白右栏）。
    private func selectDefaultIfNeeded() {
        guard selection == nil else { return }
        if let first = privateSessions.first {
            selection = .session(id: first.id)
        }
    }

    // MARK: 当前角色

    /// 当前右栏正在聊的私聊角色 id（群聊 / 未选中时为 nil → 底部胶囊不可用）。
    var currentRoleId: String? {
        guard case .session(let id)? = selection else { return nil }
        return sessions.first { $0.id == id }?.operatorId
    }

    /// 当前会话标题（右栏顶栏用）。
    var currentTitle: String {
        switch selection {
        case .session(let id):
            return sessions.first { $0.id == id }?.title ?? ""
        case .group(let id):
            return groups.first { $0.sessionId == id }?.name ?? ""
        case .none:
            return ""
        }
    }

    var isGroupSelected: Bool {
        if case .group = selection { return true }
        return false
    }

    /// 底部胶囊是否可用：只有选中私聊角色时才可用。
    var canOpenRoleMenu: Bool {
        (currentRoleId?.isEmpty == false)
    }

    // MARK: 选中态

    /// 切分段：把选中项落到该分段的第一条；该分段为空则清空（右栏走「EMPTY」空态）。
    func select(segment newSegment: MacSidebarSegment) {
        segment = newSegment
        isShowingRoleInfo = false
        switch newSegment {
        case .privateChat:
            selection = privateSessions.first.map { .session(id: $0.id) }
        case .groupChat:
            selection = visibleGroups.first.map { .group(id: $0.sessionId) }
        }
    }

    /// 左栏「角色控件」选中某项：
    /// - 关键信息 = 聊天模式切换 → 回聊天页并请求打开模式弹窗（复用 ChatView 同一套机制）；
    /// - 日常信息 / 活动信息 = 右栏页面（人设编辑 / 添加关系）。
    func selectInfo(_ info: MacRoleInfo) {
        infoSection = info
        if info.showsPanePage {
            isShowingRoleInfo = true
        } else {
            isShowingRoleInfo = false
            modeSwitchRequest += 1
        }
    }

    /// 打开会话 / 群聊：右栏切回聊天。
    func open(_ target: MacPaneTarget) {
        selection = target
        isShowingRoleInfo = false
    }

    func isSelectedSession(_ session: SessionItem) -> Bool {
        selection == .session(id: session.id)
    }

    func isSelectedGroup(_ group: GroupItem) -> Bool {
        selection == .group(id: group.sessionId)
    }
}