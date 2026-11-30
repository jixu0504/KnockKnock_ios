//
//  TempGroupCreateView.swift
//  0.4.3 R4「新建临时群聊」——成员由用户自行决定（2026-12-01 需求方修正）。
//
//  需求方修正：「无需设置『发起偶遇』功能，用户自行决定添加的人物即可」。
//  因此本页与 `NewGroupView`（新建群聊）**同款交互**：名称/场景输入 + 角色多选（≥2）+ 搜索，
//  不区分「同行角色 / 偶遇角色」，也不再有场景三步表单。
//
//  差异（仅创建链路）：
//  - 调 shared `GroupChatBridge.createTempGroup` → 会话 id = `tmpgroup_<uuid>`，mode 固定 director；
//  - `anchorOperatorId` 是 shared 内部参数（members 首位），UI **不暴露**，取第一个选中角色；
//  - 名称输入写入 `chat_sessions.rules`（= 场景文本；可留空），群名由 shared 生成「偶遇 · 首位成员名」。
//
//  视觉：与 NewGroupView 完全一致（黑底迷彩 + 自绘顶栏 + 胶囊行 + 黄主 CTA），不引入新组件。
//

import SwiftUI

struct TempGroupCreateView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    /// 创建成功回调（参数为新临时群 sessionId；调用方直接进群）
    var onCreated: (String) -> Void

    /// 默认场景（可改可清空；需求方允许「场景 = 名称或留空」）
    static let defaultScene = "街角的便利店门口"
    private static let sceneSuggestions = [
        "街角的便利店门口",
        "深夜的露天停车场",
        "旧城区会漏水的屋檐下",
    ]

    @State private var sceneText: String = ""
    @State private var roles: [RoleItem] = []
    @State private var selectedIds: Set<String> = []
    @State private var searchText = ""
    @State private var isLoading = false
    @State private var isCreating = false
    @State private var errorText: String?

    private var filteredRoles: [RoleItem] {
        let keyword = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !keyword.isEmpty else { return roles }
        return roles.filter {
            $0.name.localizedCaseInsensitiveContains(keyword) || $0.title.localizedCaseInsensitiveContains(keyword)
        }
    }

    private var canCreate: Bool {
        !isCreating && selectedIds.count >= 2
    }

    /// shared 内部锚点参数（members 首位）：取名册顺序里第一个被选中的角色，UI 不展示。
    private var anchorId: String {
        roles.first(where: { selectedIds.contains($0.id) })?.id
            ?? selectedIds.sorted().first
            ?? ""
    }

    var body: some View {
        VStack(spacing: 0) {
            header
            ScrollView {
                VStack(spacing: KnockTokens.spacingL) {
                    sceneSection
                    memberSection
                    if let errorText {
                        errorRow(errorText)
                    }
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.top, KnockTokens.spacingM)
                .padding(.bottom, KnockTokens.spacingXL)
            }
            .scrollIndicators(.hidden)
            .knockScrollEdgeEffectHidden()
        }
        .background(KnockCamoBackground())
        .toolbar(.hidden, for: .navigationBar)
        .task { await loadRoles() }
    }

    // MARK: - 顶栏（取消 + 标题 + 创建）

    private var header: some View {
        ZStack {
            KnockText("新建临时群聊", role: .pageTitle, lineLimit: 1)
                .frame(maxWidth: .infinity, alignment: .center)

            HStack(spacing: KnockTokens.spacingM) {
                Button {
                    dismiss()
                } label: {
                    KnockText("取消", role: .captionStrong, lineLimit: 1)
                        .padding(.horizontal, 14)
                        .frame(minHeight: 30)
                        .background(Capsule(style: .continuous).fill(KnockTokens.panel))
                        .overlay {
                            Capsule(style: .continuous)
                                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
                        }
                        .frame(minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("取消新建临时群聊")

                Spacer(minLength: KnockTokens.spacingS)

                if isCreating {
                    ProgressView().controlSize(.small).tint(KnockTokens.electric)
                } else {
                    Button {
                        create()
                    } label: {
                        KnockText(
                            "创建",
                            role: .captionStrong,
                            color: canCreate ? KnockTokens.onElectric : KnockTokens.textTertiary,
                            lineLimit: 1
                        )
                        .padding(.horizontal, 16)
                        .frame(minHeight: 30)
                        .background(Capsule(style: .continuous).fill(canCreate ? KnockTokens.electric : KnockTokens.row))
                        .overlay {
                            Capsule(style: .continuous)
                                .strokeBorder(
                                    canCreate ? KnockTokens.electricRing : KnockTokens.strokeSecondary,
                                    lineWidth: KnockTokens.strokeWidth
                                )
                        }
                        .frame(minHeight: 44)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .disabled(!canCreate)
                    .accessibilityLabel("创建临时群聊")
                }
            }
        }
        .padding(.horizontal, KnockTokens.screenPadding)
        .frame(minHeight: KnockTokens.headerHeight)
        .background(KnockTokens.canvas)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(KnockTokens.stroke)
                .frame(height: KnockTokens.hairline)
        }
    }

    // MARK: - 场景（可选；写入 rules）

    private var sceneSection: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            KnockGroupTitle(title: "场景 / 备注（可留空 · 可后改）", systemImage: "sparkles")
            TextField("比如：街角的便利店门口", text: $sceneText)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .textFieldStyle(KnockTextFieldStyle())

            HStack(spacing: KnockTokens.spacingS) {
                KnockChip(
                    title: "换一个",
                    systemImage: "dice",
                    isSelected: false,
                    action: { cycleSceneSuggestion() }
                )
                KnockChip(
                    title: "留空",
                    systemImage: nil,
                    isSelected: sceneText.isEmpty,
                    action: {
                        sceneText = ""
                        GroupSelfTestLog.add("tempGroupCreate scene cleared")
                    }
                )
                Spacer(minLength: 0)
            }

            KnockText(
                "群名自动为「偶遇 · 首位成员名」；这段场景会写进本群规则，角色按它把相遇演出来。临时群固定导演模式（你在场外下指令，不提供模式切换）。",
                role: .caption,
                color: KnockTokens.textTertiary,
                lineSpacing: 2
            )
        }
    }

    // MARK: - 成员（用户自行勾选，≥2）

    private var memberSection: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            KnockGroupTitle(title: "成员（已选 \(selectedIds.count) 人，至少 2 人）")
            KnockSearchBar(placeholder: "搜索成员", text: $searchText)

            if isLoading && roles.isEmpty {
                loadingRow
            } else if filteredRoles.isEmpty {
                KnockEmptyState(
                    title: "没有匹配的成员",
                    message: "没有名字 / 身份匹配「\(searchText)」的角色。",
                    systemImage: "magnifyingglass",
                    pillText: "EMPTY"
                )
            } else {
                ForEach(filteredRoles) { role in
                    memberRow(role)
                }
            }
        }
    }

    private func memberRow(_ role: RoleItem) -> some View {
        let isSelected = selectedIds.contains(role.id)
        return KnockListRow(
            title: role.name,
            subtitle: role.title.isEmpty ? role.relationLabel : role.title,
            action: { toggle(role.id) }
        ) {
            KnockAvatar(avatarId: role.avatarId, name: role.name, size: KnockTokens.rowIconSize)
                .accessibilityHidden(true)
        } trailing: {
            if isSelected {
                Image(systemName: "checkmark")
                    .font(.system(size: 12, weight: .heavy))
                    .foregroundStyle(KnockTokens.onElectric)
                    .frame(width: 26, height: 26)
                    .background(Circle().fill(KnockTokens.electric))
                    .overlay {
                        Circle().strokeBorder(KnockTokens.electricRing, lineWidth: KnockTokens.strokeWidth)
                    }
            } else {
                Circle()
                    .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
                    .frame(width: 26, height: 26)
            }
        }
        .accessibilityLabel("\(role.name)，\(isSelected ? "已选择" : "未选择")")
    }

    // MARK: - 错误条 / 加载行

    private func errorRow(_ text: String) -> some View {
        HStack(spacing: KnockTokens.spacingS) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.system(size: 14, weight: .heavy))
                .foregroundStyle(KnockTokens.dangerBright)
            KnockText(text, role: .caption, color: KnockTokens.textPrimary, lineLimit: 3)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, KnockTokens.spacingL)
        .padding(.vertical, KnockTokens.spacingM)
        .background(RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous).fill(KnockTokens.panel))
        .overlay {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
    }

    private var loadingRow: some View {
        HStack(spacing: KnockTokens.spacingM) {
            ProgressView().controlSize(.small).tint(KnockTokens.electric)
            KnockText("读取角色…", role: .caption, color: KnockTokens.textSecondary)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, KnockTokens.spacingL)
        .frame(minHeight: 56)
        .background(Capsule(style: .continuous).fill(KnockTokens.panel))
        .overlay {
            Capsule(style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
    }

    // MARK: - 逻辑

    private func toggle(_ id: String) {
        if selectedIds.contains(id) {
            selectedIds.remove(id)
        } else {
            selectedIds.insert(id)
        }
        GroupSelfTestLog.add("tempGroupCreate member toggled=\(id) selected=\(selectedIds.sorted()) count=\(selectedIds.count)")
    }

    private func cycleSceneSuggestion() {
        let current = sceneText.trimmingCharacters(in: .whitespacesAndNewlines)
        let index = Self.sceneSuggestions.firstIndex(of: current).map { ($0 + 1) % Self.sceneSuggestions.count } ?? 0
        sceneText = Self.sceneSuggestions[index]
        GroupSelfTestLog.add("tempGroupCreate scene cycled=\(sceneText)")
    }

    private func loadRoles() async {
        guard !isLoading, roles.isEmpty else { return }
        isLoading = true
        defer { isLoading = false }
        switch await environment.bridge.loadRoles() {
        case .success(let items):
            roles = items
            // 默认勾选前两位（与 NewGroupView 一致，便于直接创建）；场景默认「街角的便利店门口」
            for role in items.prefix(2) {
                selectedIds.insert(role.id)
            }
            if sceneText.isEmpty { sceneText = Self.defaultScene }
            GroupSelfTestLog.add(
                "tempGroupCreate roles loaded count=\(items.count) selected=\(selectedIds.sorted()) " +
                "scene=\(sceneText)"
            )
        case .failure(let error):
            errorText = "角色读取失败：\(error.message)"
            GroupSelfTestLog.add("tempGroupCreate roles FAILED error=\(error.message)")
        }
    }

    private func create() {
        guard canCreate else { return }
        isCreating = true
        errorText = nil
        let anchor = anchorId
        let memberIds = Array(selectedIds)
        let scene = sceneText.trimmingCharacters(in: .whitespacesAndNewlines)
        Task {
            let result = await environment.bridge.createTempGroup(
                memberOperatorIds: memberIds,
                anchorOperatorId: anchor,
                sceneText: scene
            )
            isCreating = false
            switch result {
            case .success(let sessionId):
                GroupSelfTestLog.add(
                    "tempGroupCreate created id=\(sessionId) anchor=\(anchor) members=\(memberIds) " +
                    "count=\(memberIds.count) scene=\(scene)"
                )
                onCreated(sessionId)
                dismiss()
            case .failure(let error):
                errorText = "创建失败：\(error.message)"
                GroupSelfTestLog.add("tempGroupCreate FAILED error=\(error.message)")
            }
        }
    }
}