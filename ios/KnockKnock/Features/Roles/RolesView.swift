//
//  RolesView.swift
//  角色列表（Tab 根，A2 / T36）：数据来自 shared `RoleBridge`（真实 SQLite
//  operators + chat_sessions + memories）：
//  - 头像：`RoleAvatar`（敲敲占位：黑底 + 1.5pt 浅蓝圈 + 白色 heavy 首字；原 147 内置头像默认不展示，
//    上传头像保留并套蓝圈）；
//  - 关系/等级：operators.userRelation / intimacy；
//  - 会话状态：ChatSession 的 mode / lastMessage / lastTime（无会话显示「尚未开始对话」）。
//  导航：点击 → Route.roleDetail(roleId:)（operatorId；兼容旧 sessionId 深链）。
//  T40：右上角「+」新建聊天（对齐 Android ContactsScreen 的新建入口：选角色 → 创建/复用会话
//        → 进入聊天，路由落本 Tab 的 contactsPath，不再占用聊天 Tab 工具栏）。
//  T49：右上角「新建角色」入口（person.badge.plus），与新建聊天/新建群聊入口并存不冲突。
//
//  P2「敲敲」改版（docs/敲敲UI改版计划书-v1.1.md）：
//  - 大标题 + `KnockSearchBar` + `KnockSegmentedBar` 二级筛选（图 B 条形栏形态）；
//  - 角色/群聊行 = `KnockListRow` 胶囊行（行底 + 1.5pt 描边 + 蓝圈头像）；
//  - 空态 = `KnockEmptyState`（E M P T Y 宽字距 pill + NoData 行）；
//  - 隐藏系统导航栏，iOS 26+ 关闭滚动边缘玻璃（`.knockHideSystemChrome()`）。
//  只改视觉层：数据加载 / 自检钩子 / 路由 / 日志断言全部保留。
//

import SwiftUI
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

/// 角色列表二级筛选（纯展示过滤；不改数据层与 bridge 调用）。
enum RoleListFilter: String, CaseIterable, Hashable, Identifiable {
    case all
    case withSession
    case withoutSession

    var id: String { rawValue }

    var title: String {
        switch self {
        case .all: return "全部"
        case .withSession: return "有会话"
        case .withoutSession: return "未开始"
        }
    }
}

/// 0.4.3 R4：联系人页**二级分类**（私聊 / 群聊 / 临时群聊）。
///
/// 与下面的 `RoleListFilter`（分类内筛选：全部 / 有会话 / 未开始）是**两个维度**：
/// - 分类决定列表来源（私聊 = operators；群聊 = `listGroups()`；临时群聊 = `listTempGroups()`）；
/// - 筛选只在私聊 / 群聊分类内生效（临时群聊分类不显示筛选条）。
enum ContactsCategory: String, CaseIterable, Hashable, Identifiable {
    case privateChat
    case groups
    case tempGroups

    var id: String { rawValue }

    var title: String {
        switch self {
        case .privateChat: return "私聊"
        case .groups: return "群聊"
        case .tempGroups: return "临时群聊"
        }
    }
}

struct RolesView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @EnvironmentObject private var router: AppRouter

    @State private var roles: [RoleItem] = []
    /// T43 群聊分区（真实 chat_sessions：operatorId LIKE 'group_%'）
    @State private var groups: [GroupItem] = []
    /// 0.4.3 R4：临时群聊（真实 chat_sessions：`tmpgroup_%`，与既有群列表完全隔离）
        @State private var tempGroups: [TempGroupItem] = []
    /// 0.4.3：长按临时群卡片 →「删除临时群」的待确认目标
    @State private var pendingTempGroupDelete: TempGroupItem?
    /// 长按删除截图钩子的一次性闸门
    static var quickDeleteDemoDidRun = false
    @State private var showNewGroup = false
    /// 0.4.3 R4：「新建临时群聊」表单（用户自行勾选成员；创建后直接进群）
    @State private var showTempGroupCreate = false
    @State private var searchText = ""
    /// 分区展开/收起（群聊 / 私聊）
    @Environment(\.accessibilityReduceMotion) private var reduceMotionEnabled
    /// 分区初始状态（0.4.3）：**群聊默认收起、私聊默认展开**；每次离开联系人页都恢复初始。
    private static let initialGroupsExpanded = false
    private static let initialPrivateExpanded = true
    @State private var groupsExpanded = RolesView.initialGroupsExpanded
    @State private var privateExpanded = RolesView.initialPrivateExpanded
    /// 0.4.3：临时群聊分区展开态（新增分区，默认展开；与上面两个 0.4.3 需求初始态互不影响）
    private static let initialTempExpanded = true
    @State private var tempExpanded = RolesView.initialTempExpanded
    @State private var isLoading = false
    @State private var errorText: String?
    /// P2：二级筛选（全部 / 有会话 / 未开始）
    @State private var filter: RoleListFilter = .all
    /// 0.4.3：二级分类（私聊 / 群聊 / 临时群聊）
    @State private var category: ContactsCategory = .privateChat
    /// T49：角色人设编辑（.sheet(item:) 携带目标，避免 isPresented 闭包读到旧状态）
    @State private var roleEditTarget: RoleEditTarget?

    private var filteredRoles: [RoleItem] {
        let keyword = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        return roles.filter { role in
            if !keyword.isEmpty {
                let matched = role.name.localizedCaseInsensitiveContains(keyword)
                    || role.title.localizedCaseInsensitiveContains(keyword)
                    || role.relationLabel.localizedCaseInsensitiveContains(keyword)
                guard matched else { return false }
            }
            switch filter {
            case .all: return true
            case .withSession: return role.hasSession
            case .withoutSession: return !role.hasSession
            }
        }
    }

    private var sessionCount: Int { roles.filter(\.hasSession).count }

    private var filterItems: [KnockSegmentItem<RoleListFilter>] {
        RoleListFilter.allCases.map { KnockSegmentItem(value: $0, title: $0.title) }
    }

    /// 0.4.3：二级分类项（私聊 / 群聊 / 临时群聊）
    private var categoryItems: [KnockSegmentItem<ContactsCategory>] {
        ContactsCategory.allCases.map { KnockSegmentItem(value: $0, title: $0.title) }
    }

    /// 临时群聊列表（搜索词命中群名 / 成员名 / 场景）
    private var filteredTempGroups: [TempGroupItem] {
        let keyword = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !keyword.isEmpty else { return tempGroups }
        return tempGroups.filter { item in
            item.name.localizedCaseInsensitiveContains(keyword)
                || item.memberNamesText.localizedCaseInsensitiveContains(keyword)
                || item.sceneText.localizedCaseInsensitiveContains(keyword)
                || item.lastMessage.localizedCaseInsensitiveContains(keyword)
        }
    }

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)

            VStack(spacing: 0) {
                // 头部固定区（非 lazy）：搜索框焦点不会因列表 5s 刷新/懒加载重建而丢失
                VStack(spacing: KnockTokens.spacingM) {
                    titleSection
                    KnockSearchBar(placeholder: "搜索联系人 / 阵营 / 关系", text: $searchText)
                    // 0.4.3 R4：二级分类（私聊 / 群聊 / 临时群聊）——列表来源维度
                    KnockSegmentedBar(
                        items: categoryItems,
                        selection: $category,
                        height: KnockTokens.segmentedSmallHeight,
                        showsIcons: false
                    )
                    .accessibilityLabel("联系人分类")
                    // 原有筛选（全部 / 有会话 / 未开始）只作用于私聊 / 群聊分类内部
                    if category != .tempGroups {
                        KnockSegmentedBar(
                            items: filterItems,
                            selection: $filter,
                            height: KnockTokens.segmentedSmallHeight,
                            showsIcons: false
                        )
                        .accessibilityLabel("联系人筛选")
                    }
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.top, KnockTokens.spacingS)

                ScrollView {
                    LazyVStack(spacing: KnockTokens.spacingM) {
                        switch category {
                        case .privateChat:
                            contentSection
                        case .groups:
                            groupSection
                        case .tempGroups:
                            tempGroupSection
                        }
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingM)
                    .padding(.bottom, KnockTokens.spacingXL)
                }
                .scrollDismissesKeyboard(.immediately)
                .simultaneousGesture(TapGesture().onEnded { dismissKeyboard() })
            }
            .scrollIndicators(.hidden)
            .refreshable { await reload() }
        }
        .knockHideSystemChrome()
        .onDisappear {
            groupsExpanded = Self.initialGroupsExpanded
            privateExpanded = Self.initialPrivateExpanded
            tempExpanded = Self.initialTempExpanded
        }
        .task {
            await reload()
            // 0.4.3 R4：临时群聊取证 / 截图钩子（--tempgroup-*；仅启动参数触发，对用户路径零影响）
            if TempGroupAutomation.isEnabled {
                if let requested = TempGroupAutomation.requestedCategory { category = requested }
                await TempGroupAutomation.runIfNeeded(environment: environment, router: router)
                await reloadTempGroups()
                if TempGroupAutomation.createSheetRequested { showTempGroupCreate = true }
            }
            // T43 群聊全链路自检（--group-selftest；真实引擎 + DB + 深链，独立日志落盘）
            // T52：`--group-unread-selftest` 走同一入口（群聊未读 +N / 打开清零）
            if GroupChatAutomation.isEnabled || GroupChatAutomation.unreadSelfTestEnabled {
                await GroupChatAutomation.runIfNeeded(environment: environment, router: router)
            }
            // T49 角色人设编辑截图/自动化：--persona-edit-new / --persona-edit-id <id>
            if PersonaAutomation.editRequested {
                try? await Task.sleep(nanoseconds: 400_000_000)
                openRoleEditor(roleId: PersonaAutomation.editTarget)
            }
        }
        .task {
            // T52：群聊未读角标近实时刷新——联系人页停留期间每 5 秒重载群列表
            // （新消息 UnreadHint → chat_sessions.unreadCount 变化后，无需手动下拉即可看到角标）
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                if Task.isCancelled { break }
                await reloadGroups()
                await reloadTempGroups()
            }
        }
        .sheet(isPresented: $showNewGroup) {
            NewGroupView { sessionId in
                router.openGroupChat(sessionId: sessionId)
                Task { await reloadGroups() }
            }
        }
        // 截图钩子（仅启动参数）：`--tempgroup-quick-delete-demo` 打开「删除临时群聊？」确认弹窗并停留
        .task {
            guard ProcessInfo.processInfo.arguments.contains("--tempgroup-quick-delete-demo") else { return }
            guard RolesView.quickDeleteDemoDidRun == false else { return }
            RolesView.quickDeleteDemoDidRun = true
            for _ in 0..<40 where tempGroups.isEmpty {
                try? await Task.sleep(nanoseconds: 300_000_000)
            }
            try? await Task.sleep(nanoseconds: 800_000_000)
            if let first = tempGroups.first {
                pendingTempGroupDelete = first
                SelfTestLog.add("roles quickDelete demo id=\(first.sessionId) name=\(first.name)")
            }
        }
        // 0.4.3 R4：「新建临时群聊」→ 创建临时群 → 直接进群
        // 长按删除临时群：自绘确认 → 删除（只清会话与消息，记忆保留）→ 刷新列表
        .knockConfirmDialog(
            isPresented: Binding(
                get: { pendingTempGroupDelete != nil },
                set: { if !$0 { pendingTempGroupDelete = nil } }
            ),
            title: "删除临时群聊？",
            message: "「\(pendingTempGroupDelete?.name ?? "")」的聊天记录会从本机删除，记忆与印象会保留。此操作不可恢复。",
            confirmTitle: "删除",
            isDestructive: true
        ) {
            guard let target = pendingTempGroupDelete else { return }
            pendingTempGroupDelete = nil
            Task { @MainActor in
                let error = await environment.bridge.deleteTempGroup(sessionId: target.sessionId)
                if let error {
                    SelfTestLog.add("roles deleteTempGroup FAILED id=\(target.sessionId) error=\(error)")
                    errorText = error
                } else {
                    SelfTestLog.add("roles deleteTempGroup ok id=\(target.sessionId) name=\(target.name)")
                    await reloadTempGroups()
                }
            }
        }
        .sheet(isPresented: $showTempGroupCreate) {
            TempGroupCreateView { sessionId in
                router.openGroupChat(sessionId: sessionId)
                Task { await reloadTempGroups() }
            }
        }
        .sheet(item: $roleEditTarget) { target in
            RoleEditView(
                roleId: target.operatorId,
                onSaved: { item in
                    SelfTestLog.add("roles roleEdit saved id=\(item.id) name=\(item.name)")
                    // 同步接入点 3：角色保存成功后触发（空实现，零副作用）
                    SyncTrigger.shared.onLocalWrite()
                    Task { @MainActor in await reload() }
                },
                onDeleted: { id in
                    SelfTestLog.add("roles roleEdit deleted id=\(id)")
                    Task { await reload() }
                }
            )
        }
    }

    // MARK: - 大标题 + 顶部操作（替代系统导航栏 toolbar）

    private var titleSection: some View {
        HStack(alignment: .center, spacing: KnockTokens.spacingM) {
            VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                KnockText("联系人", role: .display, lineLimit: 1)
                KnockText(
                    "\(roles.count) 位联系人 · \(sessionCount) 个会话进行中",
                    role: .caption,
                    color: KnockTokens.textSecondary,
                    lineLimit: 1
                )
            }

            Spacer(minLength: KnockTokens.spacingS)

            // T49：新建角色入口（原 toolbar person.badge.plus）
            KnockCapsuleIconButton(
                systemImage: "person.badge.plus",
                variant: .neutral,
                accessibilityLabel: "新建角色"
            ) {
                openRoleEditor(roleId: nil)
            }

            // T40：新建聊天入口（主 CTA = 黄胶囊）
            KnockCapsuleIconButton(
                systemImage: "plus",
                variant: .accent,
                accessibilityLabel: "新建聊天"
            ) {
                router.openNewChatFromContacts()
            }
        }
        .padding(.bottom, KnockTokens.spacingXS)
        .simultaneousGesture(TapGesture().onEnded { dismissKeyboard() })
    }

    // MARK: - 群聊分区（T43：列表 + 进入群聊 + 新建群聊）

    private var groupSection: some View {
        KnockPanel(padding: KnockTokens.spacingM) {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                HStack(spacing: KnockTokens.spacingS) {
                    Image(systemName: "person.3.fill")
                        .font(.system(size: 13, weight: .heavy))
                        .foregroundStyle(KnockTokens.textSecondary)
                        .accessibilityHidden(true)
                    Button {
                        withAnimation(reduceMotionEnabled ? nil : .easeOut(duration: 0.16)) { groupsExpanded.toggle() }
                    } label: {
                        HStack(spacing: KnockTokens.spacingXS) {
                            KnockText("群聊", role: .sectionTitle, lineLimit: 1)
                            KnockBadge(text: "\(groups.count)", variant: .neutral)
                            Image(systemName: groupsExpanded ? "chevron.down" : "chevron.right")
                                .font(.system(size: 11, weight: .heavy))
                                .foregroundStyle(KnockTokens.textSecondary)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(groupsExpanded ? "收起群聊分区" : "展开群聊分区")
                    Spacer(minLength: KnockTokens.spacingS)
                    Button {
                        showNewGroup = true
                        GroupSelfTestLog.add("roles newGroup opened groups=\(groups.count)")
                    } label: {
                        KnockText("新建群聊", role: .sectionTitle, color: KnockTokens.textPrimary, lineLimit: 1)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("新建群聊")
                }
                .accessibilityAddTraits(.isHeader)

                if groupsExpanded {
                    if groups.isEmpty {
                        KnockText(
                            "还没有群聊。点「新建群聊」选择成员创建；首次打开会自动播种预设群。",
                            role: .caption,
                            color: KnockTokens.textSecondary,
                            lineSpacing: 2
                        )
                        .fixedSize(horizontal: false, vertical: true)
                    } else {
                        VStack(spacing: KnockTokens.spacingS) {
                            ForEach(groups) { group in
                                groupRow(group)
                            }
                        }
                    }
                }
            }
        }
    }

    private func groupRow(_ group: GroupItem) -> some View {
        let subtitle = [
            group.lastTimeText,
            group.memberCountText,
            group.modeText,
            group.mutedCount > 0 ? "\(group.mutedCount) 人禁言" : "",
            group.lastMessage.isEmpty ? "（暂无群消息）" : group.lastMessage,
        ]
        .filter { !$0.isEmpty }
        .joined(separator: " · ")

        return KnockListRow(
            title: group.name,
            subtitle: subtitle,
            height: KnockTokens.rowMinHeight,
            action: {
                router.contactsPath.append(Route.groupChat(sessionId: group.sessionId))
                GroupSelfTestLog.add("roles openGroup id=\(group.sessionId) name=\(group.name) members=\(group.memberCount)")
            }
        ) {
            KnockRowGlyph(systemImage: "person.3.fill")
        } trailing: {
            HStack(spacing: KnockTokens.spacingS) {
                if group.unreadCount > 0 {
                    // 未读 = 聊天语义 → 聊天蓝角标（黄只做选中/主 CTA）
                    KnockBadge(text: "\(group.unreadCount)", variant: .chat)
                }
                KnockChevron()
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("群聊 \(group.name)，\(group.memberCountText)")
        .accessibilityHint("打开群聊")
    }

    // MARK: - 临时群聊分区（0.4.3 R4：偶遇 / 相遇场景）

    /// 临时群聊分类：列表来自 `listTempGroups()`（`tmpgroup_%`，不进既有群列表）。
    /// 卡片：`name`（偶遇 · 首位成员名）+ 成员名 + 场景摘要 + 最后消息；右上「新建临时群聊」入口。
    private var tempGroupSection: some View {
        KnockPanel(padding: KnockTokens.spacingM) {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                HStack(spacing: KnockTokens.spacingS) {
                    Image(systemName: "sparkles")
                        .font(.system(size: 13, weight: .heavy))
                        .foregroundStyle(KnockTokens.textSecondary)
                        .accessibilityHidden(true)
                    Button {
                        withAnimation(reduceMotionEnabled ? nil : .easeOut(duration: 0.16)) { tempExpanded.toggle() }
                    } label: {
                        HStack(spacing: KnockTokens.spacingXS) {
                            KnockText("临时群聊", role: .sectionTitle, lineLimit: 1)
                            KnockBadge(text: "\(tempGroups.count)", variant: .neutral)
                            Image(systemName: tempExpanded ? "chevron.down" : "chevron.right")
                                .font(.system(size: 11, weight: .heavy))
                                .foregroundStyle(KnockTokens.textSecondary)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(tempExpanded ? "收起临时群聊分区" : "展开临时群聊分区")
                    Spacer(minLength: KnockTokens.spacingS)
                    Button {
                        showTempGroupCreate = true
                        GroupSelfTestLog.add("roles tempGroupCreate opened existing=\(tempGroups.count)")
                    } label: {
                        KnockText("新建临时群聊", role: .sectionTitle, color: KnockTokens.textPrimary, lineLimit: 1)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("新建临时群聊")
                }
                .accessibilityAddTraits(.isHeader)

                if tempExpanded {
                    if tempGroups.isEmpty {
                        KnockEmptyState(
                            title: "还没有临时群聊",
                            message: "「新建临时群聊」自己勾选要加入的角色（至少 2 位），可写一句场景（如「街角的便利店门口」），角色们会把相遇演出来。",
                            systemImage: "sparkles",
                            actionTitle: "新建临时群聊",
                            action: { showTempGroupCreate = true }
                        )
                    } else if filteredTempGroups.isEmpty {
                        KnockEmptyState(
                            title: "没有匹配的临时群聊",
                            message: "没有群名 / 成员 / 场景匹配「\(searchText)」的临时群聊。",
                            systemImage: "magnifyingglass"
                        )
                    } else {
                        VStack(spacing: KnockTokens.spacingS) {
                            ForEach(filteredTempGroups) { item in
                                tempGroupRow(item)
                            }
                        }
                    }
                }
            }
        }
    }

    private func tempGroupRow(_ item: TempGroupItem) -> some View {
        KnockListRow(
            title: item.name,
            subtitle: item.subtitleText,
            height: KnockTokens.rowMinHeight,
            action: {
                router.contactsPath.append(Route.groupChat(sessionId: item.sessionId))
                GroupSelfTestLog.add(
                    "roles openTempGroup id=\(item.sessionId) name=\(item.name) " +
                    "members=\(item.memberNamesText) scene=\(item.sceneSummary) anchor=\(item.anchorOperatorId)"
                )
            }
        ) {
            KnockRowGlyph(systemImage: "sparkles")
        } trailing: {
            HStack(spacing: KnockTokens.spacingS) {
                if item.unreadCount > 0 {
                    KnockBadge(text: "\(item.unreadCount)", variant: .chat)
                } else if !item.lastTimeText.isEmpty {
                    KnockText(item.lastTimeText, role: .badge, color: KnockTokens.textTertiary, lineLimit: 1)
                }
                KnockChevron()
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("临时群聊 \(item.name)，\(item.memberCount) 位成员")
        .accessibilityHint("打开临时群聊")
        // 0.4.3：长按临时群 → 快捷「删除临时群」（场景结束后一次性清理，不必先进群）
        .knockContextMenu(
            title: item.name,
            actions: [
                KnockMenuAction("打开", systemImage: "bubble.left.and.bubble.right") {
                    router.contactsPath.append(Route.groupChat(sessionId: item.sessionId))
                },
                KnockMenuAction("删除临时群", systemImage: "trash", role: .destructive) {
                    pendingTempGroupDelete = item
                },
            ]
        )
    }

    // MARK: - 角色列表 / 状态

    @ViewBuilder
    private var contentSection: some View {
        if let errorText {
            KnockEmptyState(
                title: "角色读取失败",
                message: errorText,
                systemImage: "exclamationmark.triangle",
                actionTitle: "重试",
                action: { Task { await reload() } }
            )
        } else if isLoading && roles.isEmpty {
            loadingCard
        } else if roles.isEmpty {
            KnockEmptyState(
                title: "还没有联系人",
                message: "shared operators 表为空。首次进入会自动补齐预设角色；若仍为空，可尝试重新播种。",
                systemImage: "person.2",
                actionTitle: "重新播种",
                action: {
                    Task {
                        _ = await environment.bridge.bootstrap()
                        await reload()
                    }
                }
            )
        } else if filteredRoles.isEmpty {
            KnockEmptyState(
                title: "没有匹配的联系人",
                message: "没有名字 / 阵营 / 关系匹配「\(searchText)」的联系人。",
                systemImage: "magnifyingglass"
            )
        } else {
            // 私聊分区：与群聊分区同款 KnockPanel 卡片 bar（头部图标 + 标题 + 计数 badge + 折叠 chevron）
            KnockPanel(padding: KnockTokens.spacingM) {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    HStack(spacing: KnockTokens.spacingS) {
                        Image(systemName: "person.2.fill")
                            .font(.system(size: 13, weight: .heavy))
                            .foregroundStyle(KnockTokens.textSecondary)
                            .accessibilityHidden(true)
                        Button {
                            withAnimation(reduceMotionEnabled ? nil : .easeOut(duration: 0.16)) { privateExpanded.toggle() }
                        } label: {
                            HStack(spacing: KnockTokens.spacingXS) {
                                KnockText("私聊", role: .sectionTitle, lineLimit: 1)
                                KnockBadge(text: "\(filteredRoles.count)", variant: .neutral)
                                Image(systemName: privateExpanded ? "chevron.down" : "chevron.right")
                                    .font(.system(size: 11, weight: .heavy))
                                    .foregroundStyle(KnockTokens.textSecondary)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(privateExpanded ? "收起私聊分区" : "展开私聊分区")
                        Spacer(minLength: KnockTokens.spacingS)
                    }
                    .accessibilityAddTraits(.isHeader)

                    if privateExpanded {
                        VStack(spacing: KnockTokens.spacingS) {
                            ForEach(filteredRoles) { role in
                                roleRow(role)
                            }
                        }
                    }
                }
            }
        }
    }

    private var loadingCard: some View {
        KnockPanel {
            HStack(spacing: KnockTokens.spacingM) {
                ProgressView()
                    .tint(KnockTokens.electric)
                KnockText("读取 shared 角色数据…", role: .caption, color: KnockTokens.textSecondary)
                Spacer(minLength: 0)
            }
        }
    }

    // MARK: - 角色行（胶囊行；非玻璃）

    private func roleRow(_ role: RoleItem) -> some View {
        KnockListRow(
            title: role.name,
            subtitle: rowSubtitle(role),
            action: {
                router.contactsPath.append(Route.roleDetail(roleId: role.id))
            }
        ) {
            RoleAvatar(avatarId: role.avatarId, name: role.name, size: KnockTokens.rowIconSize)
        } trailing: {
            HStack(spacing: KnockTokens.spacingS) {
                VStack(alignment: .trailing, spacing: KnockTokens.spacingXXS) {
                    KnockBadge(text: role.levelText, variant: .neutral)
                    if role.hasSession {
                        KnockText(role.modeText, role: .badge, color: KnockTokens.textSecondary, lineLimit: 1)
                    } else {
                        KnockText("未建会话", role: .badge, color: KnockTokens.textTertiary, lineLimit: 1)
                    }
                }
                KnockChevron()
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("角色 \(role.name)，\(role.title)，\(role.relationLabel)，\(role.levelText)")
        .accessibilityHint("打开角色详情")
    }

    /// 行副标题：身份 + 关系摘要 + 会话状态 / 最近一句（胶囊行只放最有辨识度的信息）。
    private func rowSubtitle(_ role: RoleItem) -> String {
        var parts: [String] = []
        if !role.title.isEmpty { parts.append(role.title) }
        parts.append(role.relationLabel)
        if role.hasSession {
            parts.append(role.lastMessage.isEmpty ? "（暂无对话）" : role.lastMessage)
        } else {
            parts.append("尚未开始对话")
        }
        return parts.joined(separator: " · ")
    }

    // MARK: - 角色编辑（T49）

    private func openRoleEditor(roleId: String?) {
        roleEditTarget = RoleEditTarget(operatorId: roleId)
        SelfTestLog.add("roles openRoleEditor roleId=\(roleId ?? "new")")
    }

    private func dismissKeyboard() {
        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
    }

    // MARK: - 数据

    private func reload() async {
        isLoading = true
        defer { isLoading = false }

        switch await environment.bridge.loadRoles() {
        case .success(let items):
            roles = items
            errorText = nil
            SelfTestLog.add("roles loaded count=\(items.count) sessions=\(items.filter(\.hasSession).count) first=\(items.first?.id ?? "-") avatar=\(items.first.map { RoleAvatarProbe.description(avatarId: $0.avatarId) } ?? "-")")
        case .failure(let error):
            errorText = error.message
            SelfTestLog.add("roles load failed error=\(error.message)")
        }

        await reloadGroups()
        await reloadTempGroups()
        await environment.refreshCounts()
    }

    /// 群聊列表（真实 chat_sessions；首次调用会幂等播种预设群）
    private func reloadGroups() async {
        switch await environment.bridge.loadGroups() {
        case .success(let items):
            groups = items
            GroupSelfTestLog.add("roles groups loaded count=\(items.count) first=\(items.first?.name ?? "-")")
        case .failure(let error):
            GroupSelfTestLog.add("roles groups load failed error=\(error.message)")
        }
    }

    /// 0.4.3 R4：临时群聊列表（真实 chat_sessions `tmpgroup_%`；与群聊列表完全隔离）
    private func reloadTempGroups() async {
        switch await environment.bridge.loadTempGroups() {
        case .success(let items):
            tempGroups = items
            GroupSelfTestLog.add(
                "roles tempGroups loaded count=\(items.count) first=\(items.first?.name ?? "-") " +
                "anchors=\(items.map(\.anchorName)) scenes=\(items.map(\.sceneSummary))"
            )
        case .failure(let error):
            GroupSelfTestLog.add("roles tempGroups load failed error=\(error.message)")
        }
    }
}