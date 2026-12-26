//
//  NewChatView.swift
//  新建聊天入口（全新剧情、继承长期认识、延续原剧情）。
//
//  设计依据：docs/敲敲UI改版计划书-v1.1.md：
//  - 黑底 + 斜切迷彩；顶栏自绘 `KnockHeader`（返回胶囊 + 左对齐 heavy 标题），隐藏系统导航栏；
//  - 说明面板 `KnockPanel` + 搜索条 `KnockSearchBar` + **胶囊角色行**（KnockListRow：
//    左 44pt 头像、角色名 heavy、身份副标题、右「已有会话」角标 / 聊天图标）；
//  - 空态/错误态用 `KnockEmptyState`（E M P T Y 宽字距 pill）。
//
//  角色与可选私聊来自 RoleBridge；延续原剧情时精确打开所选会话。

import SwiftUI

struct NewChatView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @EnvironmentObject private var router: AppRouter
    @Environment(\.dismiss) private var dismiss

    @State private var roles: [RoleItem] = []
    @State private var searchText = ""
    @State private var isLoading = false
    @State private var errorText: String?
    @State private var busyRoleId: String?
    @State private var actionError: String?
    @State private var continuityRole: RoleItem?
    @State private var privateChats: [SessionItem] = []

    private var filteredRoles: [RoleItem] {
        let keyword = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !keyword.isEmpty else { return roles }
        return roles.filter {
            $0.name.localizedCaseInsensitiveContains(keyword)
                || $0.title.localizedCaseInsensitiveContains(keyword)
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            header
            ZStack {
                KnockCamoBackground()

                ScrollView {
                    VStack(spacing: KnockTokens.spacingM) {
                        introPanel
                        KnockSearchBar(placeholder: "搜索角色", text: $searchText)

                        if let actionError {
                            errorRow(actionError)
                        }

                        contentRows
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingM)
                    .padding(.bottom, KnockTokens.spacingXL)
                }
                .scrollIndicators(.hidden)
                .knockScrollEdgeEffectHidden()
            }
        }
        .knockHideToolbar()
        .task { await reload() }
        .confirmationDialog(
            "选择会话连续性",
            isPresented: Binding(
                get: { continuityRole != nil },
                set: { if !$0 { continuityRole = nil } },
            ),
            titleVisibility: .visible,
        ) {
            if let role = continuityRole {
                Button("全新剧情") { Task { await start(role, mode: "new_scene") } }
                if let latest = privateChats.first {
                    // Inheritance covers the role's completed experiences, not one transcript.
                    Button("继承长期认识") {
                        Task { await start(role, mode: "inherit_long_term", source: latest.id) }
                    }
                    ForEach(privateChats) { chat in
                        Button(resumeLabel(for: chat)) {
                            Task { await start(role, mode: "continue_original", source: chat.id) }
                        }
                    }
                }
            }
            Button("取消", role: .cancel) { continuityRole = nil }
        } message: {
            if let role = continuityRole {
                Text(privateChats.isEmpty
                    ? "这是你与\(role.name)的第一段剧情。"
                    : "全新剧情从头开始。继承长期认识会保留与\(role.name)已完成的共同经历，不带入聊天记录。延续原剧情则直接回到所选私聊。")
            }
        }
    }

    // MARK: - 顶栏

    private var header: some View {
        ZStack(alignment: .center) {
            VStack(spacing: 3) {
                // 标题行铺满可用宽度并居中 → 与屏幕中线严格对齐
                KnockText("新建聊天", role: .pageTitle, lineLimit: 1)
                    .frame(maxWidth: .infinity, alignment: .center)
                KnockText("选择一位角色开始对话", role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
                    .frame(maxWidth: .infinity, alignment: .center)
            }
            .padding(.horizontal, 92)

            HStack(spacing: 0) {
                backButton
                Spacer(minLength: KnockTokens.spacingS)
            }
        }
        .padding(.horizontal, KnockTokens.screenPadding)
        .padding(.vertical, 6)
        .frame(maxWidth: .infinity)
        .background(KnockTokens.canvas)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(KnockTokens.stroke)
                .frame(height: KnockTokens.hairline)
                .accessibilityHidden(true)
        }
    }

    /// 返回胶囊（左侧操作槽；不参与标题居中计算）。
    private var backButton: some View {
        KnockExitKey(accessibilityLabel: "返回") {
            dismiss()
        }
    }

    // MARK: - 说明面板

    private var introPanel: some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockRowGlyph(systemImage: "square.and.pencil")
            VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                KnockText("选择一位角色开始对话", role: .rowTitle, lineLimit: 1)
                KnockText(
                    "选择全新剧情、继承长期认识，或继续原剧情；已有会话不会被覆盖",
                    role: .caption,
                    color: KnockTokens.textSecondary,
                    lineLimit: 2
                )
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, KnockTokens.spacingL)
        .padding(.vertical, KnockTokens.spacingM)
        .background {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .fill(KnockTokens.panel)
        }
        .overlay {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
    }

    // MARK: - 内容

    @ViewBuilder
    private var contentRows: some View {
        if let errorText {
            KnockEmptyState(
                title: "角色读取失败",
                message: errorText,
                systemImage: "exclamationmark.triangle",
                actionTitle: "重试",
                action: { Task { await reload() } }
            )
        } else if isLoading && roles.isEmpty {
            HStack(spacing: KnockTokens.spacingM) {
                ProgressView().controlSize(.small).tint(KnockTokens.electric)
                KnockText("读取可选角色…", role: .caption, color: KnockTokens.textSecondary)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, KnockTokens.spacingL)
            .frame(minHeight: 56)
            .background(Capsule(style: .continuous).fill(KnockTokens.panel))
            .overlay {
                Capsule(style: .continuous)
                    .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
            }
        } else if roles.isEmpty {
            KnockEmptyState(
                title: "没有可选角色",
                message: "shared operators 表为空，无法新建聊天。",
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
                title: "没有匹配的角色",
                message: "没有名字 / 身份匹配「\(searchText)」的角色。",
                systemImage: "magnifyingglass"
            )
        } else {
            ForEach(filteredRoles) { role in
                roleRow(role)
            }
        }
    }

    private func roleRow(_ role: RoleItem) -> some View {
        KnockListRow(
            title: role.name,
            subtitle: role.title.isEmpty ? role.relationLabel : role.title,
            action: { Task { await pick(role) } }
        ) {
            KnockAvatar(
                avatarId: role.avatarId,
                name: role.name,
                size: KnockTokens.rowIconSize
            )
            .accessibilityHidden(true)
        } trailing: {
            HStack(spacing: KnockTokens.spacingS) {
                if role.hasSession {
                    KnockBadge(text: "已有会话", variant: .neutral)
                }
                if busyRoleId == role.id {
                    ProgressView().controlSize(.small).tint(KnockTokens.electric)
                } else {
                    Image(systemName: "bubble.left.fill")
                        .font(.system(size: 13, weight: .heavy))
                        .foregroundStyle(KnockTokens.textTertiary)
                }
            }
        }
        .disabled(busyRoleId != nil)
        .accessibilityLabel("\(role.name)，\(role.hasSession ? "已有会话" : "新建会话")")
        .accessibilityHint("进入与该角色的聊天")
    }

    private func errorRow(_ text: String) -> some View {
        HStack(spacing: KnockTokens.spacingS) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.system(size: 14, weight: .heavy))
                .foregroundStyle(KnockTokens.dangerBright)
            KnockText(text, role: .caption, color: KnockTokens.textPrimary, lineLimit: 3)
            Spacer(minLength: 0)
            KnockCloseButton(label: "关闭提示") { actionError = nil }
        }
        .padding(.horizontal, KnockTokens.spacingM)
        .padding(.vertical, KnockTokens.spacingS)
        .background(RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous).fill(KnockTokens.panel))
        .overlay {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
    }

    // MARK: - 会话选择

    private func reload() async {
        isLoading = true
        defer { isLoading = false }
        switch await environment.bridge.loadRoles() {
        case .success(let items):
            roles = items
            errorText = nil
            SelfTestLog.add("new chat roles loaded count=\(items.count)")
        case .failure(let error):
            errorText = error.message
            SelfTestLog.add("new chat roles load failed error=\(error.message)")
        }
    }

    private func pick(_ role: RoleItem) async {
        guard busyRoleId == nil else { return }
        busyRoleId = role.id
        defer { busyRoleId = nil }
        actionError = nil
        switch await environment.bridge.loadPrivateChats(operatorId: role.id) {
        case .success(let chats):
            privateChats = chats
            continuityRole = role
        case .failure(let error):
            actionError = error.message
        }
    }

    private func resumeLabel(for chat: SessionItem) -> String {
        guard privateChats.count > 1 else { return "延续原剧情" }
        let preview = chat.lastMessage.split(whereSeparator: { $0.isNewline }).first?.prefix(18) ?? "暂无消息"
        return "延续原剧情 · \(chat.modeText) \(chat.lastTimeText) · \(preview)"
    }

    private func start(_ role: RoleItem, mode: String, source: String = "") async {
        guard busyRoleId == nil else { return }
        continuityRole = nil

        busyRoleId = role.id
        defer { busyRoleId = nil }

        switch await environment.bridge.startChatWithContinuity(
            operatorId: role.id,
            mode: mode,
            sourceSessionId: source,
        ) {
        case .success(let sessionId):
            SelfTestLog.add("new chat created role=\(role.id) mode=\(mode) session=\(sessionId)")
            router.openChat(sessionId: sessionId)
        case .failure(let error):
            actionError = error.message
            SelfTestLog.add("new chat create failed role=\(role.id) mode=\(mode) error=\(error.message)")
        }
    }
}
