//
//  MacSidebar.swift
//  敲敲门 Mac 端左栏（Mac 专属，不参与 iOS 编译）。
//
//  结构（自上而下）：
//  1. 胶囊分段栏：单人 `person.fill` / 双人 `person.2.fill`（纯图标，复用 `KnockSegmentedBar`）；
//  2. 会话列表：胶囊行（复用 `KnockListRow`），选中行 = 电光黄底 + 黑字；空态有完整视觉；
//  3. 底部「角色控件」胶囊：当前角色的人设编辑 / 聊天模式 / 添加关系，点击向上弹出 `MacRoleMenu`。
//
//  临时群聊（`tmpgroup_*`）在 Mac 端不出现：数据源 `MacSidebarModel` 已过滤，
//  「群聊」分段只列 `loadGroups()` 返回的正式群。
//
//  视觉纪律：黄只出现在「选中项」（分段选中 / 选中行 / 菜单选中），面积远低于 5%。
//

import SwiftUI

struct MacSidebar: View {
    @ObservedObject var model: MacSidebarModel

    @State private var isRoleMenuPresented = false

    /// 底部胶囊高度（弹出面板据此让位）。
    private static let entranceHeight: CGFloat = 56

    private var segmentBinding: Binding<MacSidebarSegment> {
        Binding(
            get: { model.segment },
            set: { model.select(segment: $0) }
        )
    }

    private var segmentItems: [KnockSegmentItem<MacSidebarSegment>] {
        MacSidebarSegment.allCases.map {
            KnockSegmentItem(value: $0, title: $0.accessibilityTitle, systemImage: $0.systemImage)
        }
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            VStack(spacing: KnockTokens.spacingM) {
                KnockSegmentedBar(
                    items: segmentItems,
                    selection: segmentBinding,
                    height: KnockTokens.segmentedHeight,
                    showsIcons: true,
                    showsTitles: false
                )

                conversationList
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)

                roleEntrance
            }
            .padding(KnockTokens.spacingM)

            if isRoleMenuPresented {
                MacRoleMenu(
                    isPresented: $isRoleMenuPresented,
                    selection: $model.infoSection,
                    onSelect: { model.selectInfo($0) }
                )
                    .padding(.horizontal, KnockTokens.spacingM)
                    .padding(.bottom, KnockTokens.spacingM + Self.entranceHeight + KnockTokens.spacingS)
                    .transition(.opacity)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .fill(KnockTokens.panel.opacity(0.92))
                .overlay(KnockCheckerOverlay(cornerRadius: KnockTokens.panelRadius))
        }
        .overlay {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
        .task {
            // 截图钩子：`--mac-menu-demo` 启动后自动展开角色菜单（等首屏选中稳定再展开；无参数零影响）
            guard ProcessInfo.processInfo.arguments.contains("--mac-menu-demo") else { return }
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            isRoleMenuPresented = true
        }
        .onChange(of: model.selection) { _, _ in
            // 换了会话就收起角色菜单，避免面板停留在旧角色上
            if isRoleMenuPresented { isRoleMenuPresented = false }
        }
    }

    // MARK: - 会话列表

    private var conversationList: some View {
        ScrollView {
            LazyVStack(spacing: KnockTokens.spacingS) {
                if let errorText = model.errorText {
                    errorRow(errorText)
                }

                switch model.segment {
                case .privateChat:
                    if model.privateEntries.isEmpty {
                        emptyList(hint: "还没有角色")
                    } else {
                        ForEach(model.privateEntries) { entry in
                            privateEntryRow(entry)
                        }
                    }
                case .groupChat:
                    if model.visibleGroups.isEmpty {
                        emptyList(hint: "还没有群聊")
                    } else {
                        ForEach(model.visibleGroups) { group in
                            groupRow(group)
                        }
                    }
                }
            }
            .padding(.vertical, KnockTokens.spacingXXS)
        }
        .scrollIndicators(.hidden)
    }

    /// 空态占位行：圆形灰 X + 两行灰字（参考图「NoData / Empty」的中文版，不写英文占位）。
    private func emptyList(hint: String) -> some View {
        VStack(spacing: KnockTokens.spacingS) {
            ForEach(0..<3, id: \.self) { _ in
                HStack(spacing: KnockTokens.spacingM) {
                    ZStack {
                        Circle().fill(KnockTokens.rowIconWell)
                        Image(systemName: "xmark")
                            .font(.system(size: 13, weight: .heavy))
                            .foregroundStyle(KnockTokens.textTertiary)
                    }
                    .frame(width: 44, height: 44)

                    VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                        KnockText("暂无数据", role: .rowTitle, color: KnockTokens.textTertiary, lineLimit: 1)
                        KnockText(hint, role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
                    }
                    Spacer(minLength: 0)
                }
                .padding(.leading, KnockTokens.rowPaddingLeading)
                .padding(.trailing, KnockTokens.rowPaddingTrailing)
                .frame(minHeight: 64)
                .background {
                    Capsule(style: .continuous)
                        .fill(KnockTokens.row.opacity(0.55))
                }
                .overlay {
                    Capsule(style: .continuous)
                        .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
                }
            }
            .accessibilityHidden(true)

            KnockText(hint, role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
                .padding(.top, KnockTokens.spacingXS)
        }
    }

    /// 私聊行：角色为主，有会话时补上摘要/时间/未读；没聊过显示身份或「还没聊过」。
    private func privateEntryRow(_ entry: MacSidebarModel.PrivateChatEntry) -> some View {
        let session = entry.session
        let isSelected = session.map { model.isSelectedSession($0) } ?? false
        let subtitleText: String
        if let session, !session.lastMessage.isEmpty {
            subtitleText = session.lastMessage
        } else if !entry.role.title.isEmpty {
            subtitleText = entry.role.title
        } else {
            subtitleText = "还没聊过"
        }
        return KnockListRow(
            title: entry.role.name,
            subtitle: subtitleText,
            height: 64,
            isSelected: isSelected,
            lineLimit: 1,
            action: { Task { await model.openPrivateChat(entry) } }
        ) {
            KnockAvatar(avatarId: entry.role.avatarId, name: entry.role.name, size: 48)
                .accessibilityHidden(true)
        } trailing: {
            trailingColumn(
                timeText: session?.lastTimeText ?? "",
                unread: session?.unreadCount ?? 0,
                isPinned: session?.isPinned ?? false,
                isSelected: isSelected
            )
        }
        // Mac 上用系统右键菜单：自绘的 `knockContextMenu` 是 0.35s 长按手势触发的，
        // 桌面端右键不会触发它（且触控板右键/双指点按都不走 LongPressGesture）。
        .contextMenu { menuButtons(entry) }
        .accessibilityLabel("\(entry.role.name)，\(subtitleText)")
        .accessibilityAddTraits(isSelected ? [.isSelected] : [])
    }

    /// 角色行右键/长按菜单。动作与 iOS 会话行一致（置顶 / 已读 / 移除），
    /// 另外补两项角色专属操作：编辑人设、查看资料。
    private func privateEntryMenuActions(_ entry: MacSidebarModel.PrivateChatEntry) -> [KnockMenuAction] {
        var actions: [KnockMenuAction] = []

        actions.append(
            KnockMenuAction("打开聊天", systemImage: "bubble.left.and.bubble.right") {
                Task { await model.openPrivateChat(entry) }
            }
        )
        actions.append(
            KnockMenuAction("编辑人设", systemImage: "person.text.rectangle") {
                Task { await model.openRoleInfo(.daily, for: entry) }
            }
        )
        actions.append(
            KnockMenuAction("添加关系", systemImage: "person.badge.plus") {
                Task { await model.openRoleInfo(.activity, for: entry) }
            }
        )

        if let session = entry.session {
            actions.append(
                KnockMenuAction(
                    session.isPinned ? "取消置顶" : "置顶",
                    systemImage: session.isPinned ? "pin.slash" : "pin"
                ) {
                    Task { await model.togglePin(entry) }
                }
            )
            actions.append(
                KnockMenuAction("标记已读", systemImage: "envelope.open") {
                    Task { await model.markRead(entry) }
                }
            )
            actions.append(
                KnockMenuAction("从主页移除", systemImage: "trash", role: .destructive) {
                    Task { await model.hideSession(entry) }
                }
            )
        }
        return actions
    }

    /// 把 `KnockMenuAction` 转成系统右键菜单项（与左栏长按菜单同一份动作定义）。
    @ViewBuilder
    private func menuButtons(_ entry: MacSidebarModel.PrivateChatEntry) -> some View {
        ForEach(privateEntryMenuActions(entry)) { action in
            Button(role: action.role == .destructive ? .destructive : nil) {
                action.action()
            } label: {
                if let icon = action.systemImage {
                    Label(action.title, systemImage: icon)
                } else {
                    Text(action.title)
                }
            }
            .disabled(!action.isEnabled)
        }
    }

    private func sessionRow(_ session: SessionItem) -> some View {
        let isSelected = model.isSelectedSession(session)
        return KnockListRow(
            title: session.title,
            subtitle: subtitle(for: session),
            height: 64,
            isSelected: isSelected,
            lineLimit: 1,
            action: { model.open(.session(id: session.id)) }
        ) {
            KnockAvatar(avatarId: session.avatarId, name: session.title, size: 48)
                .accessibilityHidden(true)
        } trailing: {
            trailingColumn(
                timeText: session.lastTimeText,
                unread: session.unreadCount,
                isPinned: session.isPinned,
                isSelected: isSelected
            )
        }
        .accessibilityLabel("\(session.title)，\(session.lastMessage)")
        .accessibilityAddTraits(isSelected ? [.isSelected] : [])
    }

    private func groupRow(_ group: GroupItem) -> some View {
        let isSelected = model.isSelectedGroup(group)
        return KnockListRow(
            title: group.name,
            subtitle: subtitle(for: group),
            height: 64,
            isSelected: isSelected,
            lineLimit: 1,
            action: { model.open(.group(id: group.sessionId)) }
        ) {
            KnockRowGlyph(systemImage: "person.2.fill", size: 48)
                .accessibilityHidden(true)
        } trailing: {
            trailingColumn(
                timeText: group.lastTimeText,
                unread: group.unreadCount,
                isPinned: group.isPinned,
                isSelected: isSelected
            )
        }
        .accessibilityLabel("\(group.name)，\(group.memberCountText)")
        .accessibilityAddTraits(isSelected ? [.isSelected] : [])
    }

    /// 行尾：时间 + 未读角标（置顶小钉）。选中行文字走 `onElectric` 黑。
    private func trailingColumn(
        timeText: String,
        unread: Int,
        isPinned: Bool,
        isSelected: Bool
    ) -> some View {
        VStack(alignment: .trailing, spacing: 4) {
            KnockText(
                timeText,
                role: .badge,
                color: isSelected ? KnockTokens.onElectric : KnockTokens.textTertiary,
                lineLimit: 1
            )
            HStack(spacing: 4) {
                if isPinned {
                    Image(systemName: "pin.fill")
                        .font(.system(size: 8, weight: .heavy))
                        .foregroundStyle(isSelected ? KnockTokens.onElectric : KnockTokens.textTertiary)
                        .accessibilityHidden(true)
                }
                if unread > 0 {
                    KnockBadge(text: "\(unread)", variant: .chat)
                }
            }
        }
    }

    private func subtitle(for session: SessionItem) -> String {
        let raw = session.lastMessage.replacingOccurrences(of: "\n", with: " ")
        return raw.isEmpty ? "（暂无消息）" : raw
    }

    private func subtitle(for group: GroupItem) -> String {
        let raw = group.lastMessage.replacingOccurrences(of: "\n", with: " ")
        return raw.isEmpty ? group.memberCountText : raw
    }

    private func errorRow(_ text: String) -> some View {
        HStack(spacing: KnockTokens.spacingS) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.system(size: 13, weight: .heavy))
                .foregroundStyle(KnockTokens.dangerBright)
            KnockText(text, role: .caption, color: KnockTokens.textPrimary, lineLimit: 2)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, KnockTokens.spacingM)
        .padding(.vertical, KnockTokens.spacingS)
        .background(RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous).fill(KnockTokens.row))
    }

    // MARK: - 底部「角色控件」入口

    private var roleEntrance: some View {
        let isEnabled = model.canOpenRoleMenu
        return Button {
            withAnimation(.easeOut(duration: 0.14)) {
                isRoleMenuPresented.toggle()
            }
        } label: {
            HStack(spacing: KnockTokens.spacingM) {
                KnockAvatar(
                    name: model.nickname.isEmpty ? "我" : model.nickname,
                    size: 32
                )
                .accessibilityHidden(true)

                KnockText(
                    isEnabled ? model.infoSection.title : "人设编辑",
                    role: .rowTitle,
                    color: isEnabled ? KnockTokens.textPrimary : KnockTokens.textTertiary,
                    lineLimit: 1
                )
                Spacer(minLength: KnockTokens.spacingS)
                Image(systemName: isRoleMenuPresented ? "chevron.down" : "chevron.up")
                    .font(.system(size: 11, weight: .heavy))
                    .foregroundStyle(isEnabled ? KnockTokens.textSecondary : KnockTokens.textTertiary)
                    .accessibilityHidden(true)
            }
            .padding(.horizontal, KnockTokens.spacingM)
            .frame(minHeight: Self.entranceHeight)
            .background(Capsule(style: .continuous).fill(KnockTokens.row))
            .overlay {
                Capsule(style: .continuous)
                    .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
            }
            .contentShape(Capsule(style: .continuous))
        }
        .buttonStyle(.plain)
        .disabled(!isEnabled)
        .accessibilityLabel(isEnabled ? model.infoSection.title : "人设编辑（未选择角色）")
        .accessibilityHint(isEnabled ? "展开角色信息菜单" : "选择一个私聊角色后可用")
    }
}