//
//  MacRoleMenu.swift
//  Mac 左栏底部「角色控件」菜单（Mac 专属，不参与 iOS 编译）。
//
//  参考图规格：底部胶囊 = **当前选中角色的控件入口**（默认「日常信息」），
//  点击向上弹出面板，三项按角色信息分组：日常信息 / 关键信息 / 活动信息，
//  当前项电光黄底 + 黑字；面板下方仍是那颗胶囊（箭头翻转）。
//
//  三项落到现有能力（不造假数据、不留空按钮）：
//  - 日常信息 → `RoleEditView`（人设编辑，与角色详情页同一个编辑器）；
//  - 关键信息 → 聊天模式切换（线上 / 线下 / 导演）：复用 `ChatView` 顶栏那颗模式胶囊的机制，
//    通过 `.knockOpenChatModePicker` 通知打开它的弹窗，不在 Mac 端另写模式状态；
//  - 活动信息 → `RelationsView`（关系网）并直接打开其中的「添加关系」Sheet。
//
//  视觉纪律：实色面板 + 1.5pt 描边（复用 `KnockTokens`），无毛玻璃、无渐变。
//

import SwiftUI

// MARK: - 角色控件三项

enum MacRoleInfo: String, CaseIterable, Hashable, Identifiable {
    case daily
    case key
    case activity

    var id: String { rawValue }

    var title: String {
        switch self {
        case .daily: return "日常信息"
        case .key: return "关键信息"
        case .activity: return "活动信息"
        }
    }

    var systemImage: String {
        switch self {
        case .daily: return "person.text.rectangle.fill"
        case .key: return "bubble.left.and.text.bubble.right.fill"
        case .activity: return "person.badge.plus"
        }
    }

    /// 该项是否在右栏以「页面」形态展示（关键信息是弹窗，不占页面）。
    var showsPanePage: Bool { self != .key }
}

// MARK: - 弹出面板

struct MacRoleMenu: View {
    @Binding var isPresented: Bool
    @Binding var selection: MacRoleInfo
    /// 选中回调（同一项重复点选也要能切回该分组的右栏页面）。
    var onSelect: (MacRoleInfo) -> Void = { _ in }

    var body: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
            ForEach(MacRoleInfo.allCases) { info in
                row(info)
            }
        }
        .padding(KnockTokens.spacingM)
        .background {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous)
                .fill(KnockTokens.panel.opacity(0.96))
        }
        .overlay {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel("角色信息")
    }

    private func row(_ info: MacRoleInfo) -> some View {
        let isCurrent = info == selection
        return Button {
            selection = info
            onSelect(info)
            withAnimation(.easeOut(duration: 0.14)) { isPresented = false }
        } label: {
            HStack(spacing: KnockTokens.spacingM) {
                Image(systemName: info.systemImage)
                    .font(.system(size: 13, weight: .heavy))
                    .foregroundStyle(isCurrent ? KnockTokens.onElectric : KnockTokens.textSecondary)
                    .frame(width: 18)
                KnockText(
                    info.title,
                    role: .rowTitle,
                    color: isCurrent ? KnockTokens.onElectric : KnockTokens.textPrimary,
                    lineLimit: 1
                )
                Spacer(minLength: 0)
            }
            .padding(.horizontal, KnockTokens.spacingM)
            .frame(minHeight: 44)
            .background {
                Capsule(style: .continuous)
                    .fill(isCurrent ? KnockTokens.electric : KnockTokens.row)
            }
            .contentShape(Capsule(style: .continuous))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(info.title)
        .accessibilityAddTraits(isCurrent ? [.isSelected] : [])
    }
}

// MARK: - 右栏：角色信息页

/// 角色信息页容器：套一层 `NavigationStack`，让页面内部的 `NavigationLink` 能继续 push。
struct MacRoleInfoPane: View {
    let info: MacRoleInfo
    let roleId: String
    let roleName: String
    /// 保存 / 删除后的回调（Mac 端用于退回聊天并刷新列表）。
    var onSaved: () -> Void = {}
    var onDeleted: () -> Void = {}

    var body: some View {
        NavigationStack {
            destination
                .navigationDestination(for: Route.self) { route in
                    RouteView(route: route)
                }
        }
    }

    @ViewBuilder
    private var destination: some View {
        switch info {
        case .daily:
            // 与角色详情页「编辑」同一个编辑器（人设 / 头像 / 关系类型）
            RoleEditView(
                roleId: roleId,
                onSaved: { _ in onSaved() },
                onDeleted: { _ in onDeleted() }
            )
        case .activity:
            RelationsView(
                operatorId: roleId,
                operatorName: roleName,
                opensAddSheetOnAppear: true
            )
        case .key:
            // 关键信息不是页面：由 MacChatPane 触发聊天模式弹窗
            EmptyView()
        }
    }
}
