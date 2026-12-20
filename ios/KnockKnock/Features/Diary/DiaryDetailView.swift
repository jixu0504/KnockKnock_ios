//
//  DiaryDetailView.swift
//  干员日记详情（T51）：全文阅读 + 打开即标记已读（settings diary_read_at_<operatorId> =
//  该干员最新 createdAt，对齐 Android DiaryScreen 的 markDiaryRead 语义）。
//  数据来自 shared `DiaryBridge.detail(id)` 真实 SQLite。
//
//  敲敲视觉（P3 重排版）：
//  - 隐藏系统导航栏 → `KnockHeader`（返回 + 标题）；
//  - 顶部 = 蓝圈头像 + 大标题（干员名）+ 元信息小行（日期 · 第 N 篇 · 已读）；
//  - 正文 = 阅读器面板：17pt 正文 + 8pt 行距、空行分段（段距 16pt），引用/旁白加左侧竖线区分层级；
//  - 顶部细进度条（蓝，令牌「进度」语义），上下留白放宽；
//  - 打开即标记已读逻辑保持不变，回调通知列表刷新未读角标。
//

import SwiftUI

@MainActor
struct DiaryDetailView: View {
    let entry: DiaryEntryItem
    /// 阅读完成（标记已读）后回调，列表据此刷新未读点。
    var onRead: () -> Void

    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    @State private var detail: DiaryDetailItem?
    @State private var isLoading = true
    @State private var errorText: String?
    @State private var markedRead = false
    /// 阅读进度（0…1）：由滚动几何轻量换算，不做复杂滚动逻辑。
    @State private var progress: CGFloat = 0

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "日记", showsBack: true, onBack: { dismiss() })

                readingProgressBar

                ScrollView {
                    VStack(alignment: .leading, spacing: KnockTokens.spacingXL) {
                        headerBlock

                        if let errorText {
                            KnockErrorPanel(title: "日记读取失败", message: errorText) {
                                Task { await load() }
                            }
                        } else if isLoading && detail == nil {
                            KnockLoadingPanel("正在读取日记全文…")
                        } else if let detail {
                            contentPanel(detail)
                        }
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingL)
                    .padding(.bottom, KnockTokens.spacingXXL)
                }
                .scrollIndicators(.hidden)
                .knockScrollEdgeHidden()
                .onScrollGeometryChange(for: CGFloat.self) { geometry in
                    let scrollable = geometry.contentSize.height - geometry.containerSize.height
                    guard scrollable > 1 else { return 0 }
                    return min(max(geometry.contentOffset.y / scrollable, 0), 1)
                } action: { _, newValue in
                    progress = newValue
                }
            }
        }
        .knockHiddenNavigationBar()
        .task { await load() }
    }

    // MARK: 阅读进度条（细线）

    private var readingProgressBar: some View {
        GeometryReader { proxy in
            ZStack(alignment: .leading) {
                Rectangle()
                    .fill(KnockTokens.stroke)
                    .frame(height: 2)
                Rectangle()
                    .fill(KnockTokens.chatBlue)
                    .frame(width: max(0, proxy.size.width * progress), height: 2)
            }
        }
        .frame(height: 2)
        .padding(.horizontal, KnockTokens.screenPadding)
        .padding(.bottom, KnockTokens.spacingXS)
        .accessibilityHidden(true)
    }

    // MARK: 大标题 + 元信息

    private var headerBlock: some View {
        HStack(alignment: .center, spacing: KnockTokens.spacingM) {
            KnockAvatar(
                avatarId: detail?.avatarId ?? entry.avatarId,
                name: detail?.operatorName ?? entry.operatorName,
                size: 56, style: KnockAvatarStyle(ringColor: .black, ringWidth: 2)
            )

            VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                KnockText(
                    detail?.operatorName ?? entry.operatorName,
                    role: .display,
                    lineLimit: 1,
                    minimumScaleFactor: 0.65
                )
                HStack(spacing: KnockTokens.spacingS) {
                    KnockText(metaLine, role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
                    if markedRead {
                        KnockBadge(text: "已读", variant: .neutral)
                    }
                }
            }
            Spacer(minLength: 0)
        }
        .padding(.top, KnockTokens.spacingXS)
    }

    private var metaLine: String {
        let date = detail?.date ?? entry.date
        let version = detail?.version ?? entry.version
        var parts: [String] = []
        if !date.isEmpty { parts.append(date) }
        parts.append("第 \(version) 篇")
        return parts.joined(separator: " · ")
    }

    // MARK: 正文

    private func contentPanel(_ detail: DiaryDetailItem) -> some View {
        let blocks = DiaryBodyBlock.parse(detail.content)
        return KnockPanel(cornerRadius: 24, padding: KnockTokens.spacingL) {
            VStack(alignment: .leading, spacing: KnockTokens.spacingL) {
                if blocks.isEmpty {
                    KnockText("（本篇内容为空）", role: .body, color: KnockTokens.textTertiary, lineSpacing: 8)
                        .frame(maxWidth: .infinity, alignment: .leading)
                } else {
                    ForEach(Array(blocks.enumerated()), id: \.offset) { _, block in
                        blockView(block)
                    }
                }

                KnockDivider()

                HStack(spacing: KnockTokens.spacingXS) {
                    Image(systemName: "lock.fill")
                        .font(.system(size: 10, weight: .heavy))
                        .foregroundStyle(KnockTokens.textTertiary)
                        .accessibilityHidden(true)
                    KnockText("日记保存在本机，已读状态按代理人记录。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
                }
            }
        }
    }

    @ViewBuilder
    private func blockView(_ block: DiaryBodyBlock) -> some View {
        switch block {
        case .paragraph(let text):
            KnockText(text, role: .body, color: KnockTokens.textPrimary, lineSpacing: 8)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .textSelection(.enabled)
        case .quote(let text):
            KnockText(text, role: .body, color: KnockTokens.textSecondary, lineSpacing: 8)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.leading, KnockTokens.spacingM)
                .overlay(alignment: .leading) {
                    RoundedRectangle(cornerRadius: 1.5, style: .continuous)
                        .fill(KnockTokens.strokeSecondary)
                        .frame(width: 3)
                        .padding(.vertical, 2)
                }
                .textSelection(.enabled)
        }
    }

    // MARK: 数据

    private func load() async {
        isLoading = true
        let result = await environment.bridge.loadDiaryDetail(id: entry.id)
        switch result {
        case .success(let item):
            detail = item
            errorText = nil
            await markRead()
        case .failure(let error):
            errorText = error.message
            DiaryAutomation.add("FAIL detail.load id=\(entry.id) \(error.message)")
        }
        isLoading = false
    }

    /// 打开即标记该干员日记已读（oracle markDiaryRead：settings diary_read_at_<operatorId> = 最新 createdAt）。
    private func markRead() async {
        let result = await environment.bridge.markDiaryRead(operatorId: entry.operatorId)
        switch result {
        case .success(let remaining):
            markedRead = true
            DiaryAutomation.add("PASS detail.markRead operator=\(entry.operatorId) remainingUnreadOperators=\(remaining)")
            onRead()
        case .failure(let error):
            DiaryAutomation.add("FAIL detail.markRead operator=\(entry.operatorId) \(error.message)")
        }
    }
}
