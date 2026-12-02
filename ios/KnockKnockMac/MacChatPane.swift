//
//  MacChatPane.swift
//  敲敲门 Mac 端右栏（Mac 专属，不参与 iOS 编译）。
//
//  结构：自绘顶栏（小圆形图标 + 角色名 + 细分割线）+ 内容。
//  内容按左栏状态渲染：
//  - 私聊 → `ChatView(sessionId:embeddedInSplit:showsHeader:)`（复用气泡 / 输入栏 / 时间线）；
//  - 群聊 → `GroupChatView(sessionId:embeddedInSplit: true)`（保留其自带的成员 / ⋯ 操作入口）；
//  - 角色信息（日常 / 关键 / 活动）→ `MacRoleInfoPane`；
//  - 未选中 → 「EMPTY」空态胶囊（不白屏）。
//
//  不复写消息渲染：气泡（`MessageBubble`）、输入栏（`GlassInputBar`）、时间线全部沿用既有实现。
//

import SwiftUI

struct MacChatPane: View {
    @ObservedObject var model: MacSidebarModel
    @EnvironmentObject private var router: AppRouter

    var body: some View {
        VStack(spacing: 0) {
            // 群聊页自带顶栏（模式 / 成员 / ⋯ 操作都在里面），再画一条会重复标题
            if !model.isGroupSelected && !model.isSettingsSelected {
                header
            }
            content
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                // 切换模式弹窗贴着右栏左缘向右展开。
                // 注意 overlay 坐标系是**右栏**，不是整个窗口：这里只需 0（左对齐），
                // 再加左栏宽度会把面板推到右栏中间去。
                .environment(\.knockDialogLeadingInset, 0)
        }
        .background {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .fill(KnockTokens.panel.opacity(0.92))
        }
        .onChange(of: model.modeSwitchRequest) { _, _ in
            // 等聊天页重新挂载后再请求它打开模式弹窗（复用 ChatView 自己的弹窗与 ChatViewModel）
            Task {
                // 聊天页首次挂载要等 ChatViewModel.load()，投递几次确保它已订阅
                for delay in [400_000_000, 900_000_000, 1_600_000_000] as [UInt64] {
                    try? await Task.sleep(nanoseconds: delay)
                    NotificationCenter.default.post(name: .knockOpenChatModePicker, object: nil)
                }
            }
        }
        .clipShape(RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
    }

    // MARK: - 顶栏（参考图：小圆图标 + 角色名 + 细分割线）

    private var header: some View {
        HStack(spacing: KnockTokens.spacingS) {
            ZStack {
                Circle().fill(KnockTokens.rowIconWell)
                Image(systemName: headerIcon)
                    .font(.system(size: 11, weight: .heavy))
                    .foregroundStyle(KnockTokens.textPrimary)
            }
            .frame(width: 26, height: 26)
            .accessibilityHidden(true)

            KnockText(headerTitle, role: .rowTitle, lineLimit: 1)

            Spacer(minLength: KnockTokens.spacingS)

            if model.isShowingRoleInfo {
                // 角色信息页是右栏页面，用它回到聊天（Mac 分栏没有导航栈可 pop）
                Button {
                    model.isShowingRoleInfo = false
                } label: {
                    HStack(spacing: 3) {
                        Image(systemName: "chevron.left")
                            .font(.system(size: 10, weight: .heavy))
                        KnockText("聊天", role: .captionStrong, lineLimit: 1)
                    }
                    .foregroundStyle(KnockTokens.textPrimary)
                    .padding(.horizontal, 10)
                    .frame(minHeight: 26)
                    .background(Capsule(style: .continuous).fill(KnockTokens.row))
                    .overlay {
                        Capsule(style: .continuous)
                            .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
                    }
                    .contentShape(Capsule(style: .continuous))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("返回聊天")
            }
        }
        .padding(.horizontal, KnockTokens.spacingL)
        .frame(height: 48)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(KnockTokens.stroke)
                .frame(height: KnockTokens.hairline)
                .accessibilityHidden(true)
        }
    }

    private var headerIcon: String {
        if model.isGroupSelected { return "person.2.fill" }
        if model.selection == nil { return "bubble.left.and.bubble.right.fill" }
        return "bubble.left.fill"
    }

    private var headerTitle: String {
        let title = model.currentTitle
        return title.isEmpty ? "敲敲" : title
    }

    // MARK: - 内容

    @ViewBuilder
    private var content: some View {
        switch model.selection {
        case .session(let sessionId):
            if model.isShowingRoleInfo,
               let roleId = model.currentRoleId,
               !roleId.isEmpty {
                MacRoleInfoPane(
                    info: model.infoSection,
                    roleId: roleId,
                    roleName: model.currentTitle,
                    onSaved: {
                        model.isShowingRoleInfo = false
                        Task { await model.reload() }
                    },
                    onDeleted: {
                        model.isShowingRoleInfo = false
                        Task { await model.reload() }
                    }
                )
                .id("info-\(roleId)-\(model.infoSection.rawValue)")
            } else {
                ChatView(
                    sessionId: sessionId,
                    embeddedInSplit: true,
                    showsHeader: false,
                    // 顶部渐隐：实机看着不像参考图、需求方要求先不做，关闭（实现保留，便于以后再开）
                    showsTopScrollFade: false
                )
                    // 切换会话必须重建视图（ChatViewModel 随视图初始化）
                    .id("session-\(sessionId)")
            }

        case .group(let sessionId):
            GroupChatView(sessionId: sessionId, embeddedInSplit: true)
                .id("group-\(sessionId)")

        case .settings:
            // 设置页在右栏内导航：绑定同一个 settingsPath，二级页才推得进来
            NavigationStack(path: $router.settingsPath) {
                SettingsView()
                    .navigationDestination(for: Route.self) { route in
                        RouteView(route: route)
                    }
            }
            .id("settings-pane")

        case nil:
            emptyState
        }
    }


    /// 空态：居中「EMPTY」胶囊（中文文案），群聊栏未选中时同样走这里。
    private var emptyState: some View {
        VStack(spacing: KnockTokens.spacingL) {
            KnockText(
                model.segment == .groupChat ? "选择一个群聊开始" : "选择一个会话开始",
                role: .emptyPill,
                color: KnockTokens.emptyText,
                lineLimit: 1
            )
            .padding(.horizontal, KnockTokens.emptyPillPadding)
            .frame(minHeight: KnockTokens.emptyPillHeight)
            .background(Capsule(style: .continuous).fill(KnockTokens.emptyWell))
            .overlay {
                Capsule(style: .continuous)
                    .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
            }

            KnockText(
                model.segment == .groupChat
                    ? "群聊会出现在左侧「双人」列表里。"
                    : "私聊会话在左侧「单人」列表里，底部胶囊可以打开当前角色信息。",
                role: .caption,
                color: KnockTokens.textTertiary,
                lineLimit: 2,
                alignment: .center
            )
            .frame(maxWidth: 300)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}