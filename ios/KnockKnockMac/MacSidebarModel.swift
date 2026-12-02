//
//  MacSidebarModel.swift
//  敲敲门 Mac 端左栏数据源（Mac 专属，不参与 iOS 编译）。
//
//  职责：
//  - 两套列表：私聊会话（`bridge.loadSessions()`，剔除 `tmpgroup_` 临时群）+ 正式群聊（`loadGroups()`，
//    shared 侧只返回 `group_*`，临时群不进左栏，符合「Mac 端不还原临时群聊」的约束）；
//  - 选中态：私聊 / 群聊 / 底部角色控件（人设编辑 / 聊天模式 / 添加关系），右栏据此渲染；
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
    /// 设置页作为右栏目标呈现（不走 sheet：macOS 的 attached sheet 里
    /// 导航与点击行为不稳，右栏内嵌与 iOS 的 Tab 内导航语义一致）。
    case settings
}

// MARK: - 左栏数据源

@MainActor
final class MacSidebarModel: ObservableObject {
    @Published var segment: MacSidebarSegment = .privateChat
    @Published private(set) var sessions: [SessionItem] = []
    /// 全部角色（`loadRoles()`）。私聊栏列的是角色而不是「有会话的会话」，
    /// 所以没聊过的角色也在列表里。
    @Published private(set) var roles: [RoleItem] = []
    @Published private(set) var groups: [GroupItem] = []
    @Published var selection: MacPaneTarget?
    @Published private(set) var isLoading = false
    @Published private(set) var errorText: String?
    /// 私聊建会话失败等操作错误（左栏顶部提示用）。
    @Published private(set) var roleActionError: String?
    /// 底部胶囊头像位的首字（昵称首字，读不到时「我」）。
    @Published private(set) var userInitial: String = "我"
    @Published private(set) var nickname: String = ""
    /// 底部「角色控件」当前选中的功能（人设编辑 / 聊天模式 / 添加关系）。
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
    /// 会话列表刷新监听（发送/删除后重排）。
    private var refreshObserver: NSObjectProtocol?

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

        // 发送/删除后会话摘要与排序会变：监听聊天页的变更通知重排左栏。
        // 去抖 0.4s，避免流式回复过程中每段都触发一次全量 reload。
        refreshObserver = NotificationCenter.default.addObserver(
            forName: .knockSessionListNeedsRefresh,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                try? await Task.sleep(nanoseconds: 400_000_000)
                await self.reload()
            }
        }
    }

    // MARK: 派生

    /// 私聊条目：每个角色一行，`session` 为 nil 表示还没聊过（点开时再建会话）。
    struct PrivateChatEntry: Identifiable {
        let role: RoleItem
        let session: SessionItem?
        var id: String { role.id }
    }

    /// 私聊栏：**全部角色**（不只是有会话的），有会话的按最近消息排在前面，
    /// 没聊过的按名字排在后面。
    var privateEntries: [PrivateChatEntry] {
        if forcesEmptyList { return [] }
        let bySessionId = Dictionary(sessions.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let entries = roles.map { role in
            PrivateChatEntry(role: role, session: bySessionId[role.sessionId])
        }
        // 排序口径：**有消息的会话**按最近消息时间倒序排最前（这才是用户说的「最近有消息往上排」）；
        // 空会话（建了没聊）次之；完全没会话的角色按名字垫底。
        // 之前只比 lastTime，会让「刚点开过的空会话」顶掉真正有消息的会话。
        func rank(_ entry: PrivateChatEntry) -> Int {
            guard let session = entry.session else { return 2 }
            let hasMessage = !session.lastMessage.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                || session.isPinned
            return hasMessage ? 0 : 1
        }
        return entries.sorted { lhs, rhs in
            let l = rank(lhs), r = rank(rhs)
            if l != r { return l < r }
            if l == 0, let ls = lhs.session, let rs = rhs.session, ls.lastTime != rs.lastTime {
                return ls.lastTime > rs.lastTime
            }
            return lhs.role.name < rhs.role.name
        }
    }

    /// 有会话的私聊（默认选中、未读统计仍以它为准）。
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
        case .privateChat: return privateEntries.isEmpty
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

        switch await bridge.loadRoles() {
        case .success(let items):
            roles = items
        case .failure(let error):
            if errorText == nil { errorText = error.message }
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
        case .settings:
            return "设置"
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
    /// - 人设编辑 / 添加关系 = 右栏页面。
    func selectInfo(_ info: MacRoleInfo) {
        infoSection = info
        if info.showsPanePage {
            isShowingRoleInfo = true
        } else {
            isShowingRoleInfo = false
            modeSwitchRequest += 1
        }
    }

    /// 打开会话 / 群聊 / 设置：右栏切换。
    func open(_ target: MacPaneTarget) {
        selection = target
        isShowingRoleInfo = false
    }

    /// 打开设置页（品牌栏齿轮）。`resetPath` 时把设置导航栈退回首页，
    /// 否则会停在上次看的二级页（router 由调用方注入，模型不持有全局单例）。
    func openSettings(router: AppRouter, resetPath: Bool = true) {
        if resetPath { router.settingsPath = NavigationPath() }
        open(.settings)
    }

    var isSettingsSelected: Bool {
        if case .settings = selection { return true }
        return false
    }

    /// 置顶 / 取消置顶（仅对有会话的角色有意义）。
    func togglePin(_ entry: PrivateChatEntry) async {
        guard let session = entry.session else { return }
        if let error = await bridge.togglePinSession(id: session.id) {
            roleActionError = error
        } else {
            roleActionError = nil
            await reload()
        }
    }

    /// 标记该会话已读。
    func markRead(_ entry: PrivateChatEntry) async {
        guard let session = entry.session else { return }
        if let error = await bridge.markSessionRead(id: session.id) {
            roleActionError = error
        } else {
            roleActionError = nil
            await reload()
        }
    }

    /// 从主页移除会话（角色本身保留在列表里，只是不再显示会话摘要）。
    func hideSession(_ entry: PrivateChatEntry) async {
        guard let session = entry.session else { return }
        if let error = await bridge.hideSession(id: session.id) {
            roleActionError = error
        } else {
            roleActionError = nil
            if case .session(let id)? = selection, id == session.id {
                selection = nil
            }
            await reload()
        }
    }

    /// 右键菜单用：选中该角色并直接打开指定角色控件页（人设编辑 / 添加关系）。
    /// 没聊过的角色先建会话，否则右栏拿不到角色上下文。
    func openRoleInfo(_ info: MacRoleInfo, for entry: PrivateChatEntry) async {
        await openPrivateChat(entry)
        guard case .session = selection else { return }
        selectInfo(info)
    }

    /// 打开某个角色的私聊。
    /// 已有会话直接选中；没聊过则先 `startChat` 建会话（与 iOS 新建聊天同一条桥），
    /// 建好后刷新列表并选中，避免右栏拿到不存在的 sessionId。
    func openPrivateChat(_ entry: PrivateChatEntry) async {
        if let session = entry.session {
            open(.session(id: session.id))
            return
        }
        switch await bridge.startChat(operatorId: entry.role.id) {
        case .success(let sessionId):
            await reload()
            open(.session(id: sessionId))
            roleActionError = nil
        case .failure(let error):
            roleActionError = error.message
        }
    }

    func isSelectedSession(_ session: SessionItem) -> Bool {
        selection == .session(id: session.id)
    }

    func isSelectedGroup(_ group: GroupItem) -> Bool {
        selection == .group(id: group.sessionId)
    }
}