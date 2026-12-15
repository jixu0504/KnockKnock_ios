//
//  MoodStatesView.swift
//  0.7.0 人格系统 v1 ·「角色当前状态」只读页（设置 → 记忆 → 情绪与表现 → 查看当前状态）。
//
//  只显示文字：谁在什么情绪、起因是什么、有没有挂账。**不显示数值、不显示还要多久**
//  （产品决策：情绪靠玩家读人猜，不给进度条；此处只给"她现在的状态"，不给倒计时/分数）。
//
//  数据源：`MoodBridge.activeStatesJson()`（shared，同步读 DB）→ 后台队列解析 → 主线程刷新。
//

import SwiftUI

private struct MoodTraitRow: Decodable {
    let situation: String
    let behavior: String
}

private struct MoodStateRow: Decodable, Identifiable {
    let operatorId: String
    let name: String
    let mood: String
    let cause: String
    let unresolved: Bool
    let identity: String
    /// 0.7.0 · 统一人格：从相处里学到的性格观察（情况 → 她会怎么做）；空数组/缺省都行
    let traits: [MoodTraitRow]?
    var id: String { operatorId }
}

struct MoodStatesView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var rows: [MoodStateRow] = []
    @State private var loaded = false
    @State private var scrollOffset: CGFloat = 0

    var body: some View {
        ZStack {
            AmbientBackground(parallax: scrollOffset, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "角色人格", showsBack: true, onBack: { dismiss() })

                ScrollView {
                    VStack(spacing: KnockTokens.spacingL) {
                        if !loaded {
                            KnockText("读取中…", role: .caption, color: KnockTokens.textSecondary)
                        } else if rows.isEmpty {
                            emptyState
                        } else {
                            ForEach(rows) { row in
                                rowCard(row)
                            }
                        }
                        hint
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingM)
                    .padding(.bottom, KnockTokens.spacingXXL)
                }
                .scrollIndicators(.hidden)
                .onScrollGeometryChange(for: CGFloat.self) { geometry in
                    geometry.contentOffset.y
                } action: { _, newValue in
                    scrollOffset = newValue
                }
            }
        }
        .task { await reload() }
    }

    // MARK: - 数据

    private func reload() async {
        let bridge = await AppGraphClient.shared.moodBridge
        let json = await withCheckedContinuation { (continuation: CheckedContinuation<String, Never>) in
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(returning: bridge.activeStatesJson())
            }
        }
        let decoded = (try? JSONDecoder().decode([MoodStateRow].self, from: Data(json.utf8))) ?? []
        await MainActor.run {
            rows = decoded
            loaded = true
        }
    }

    // MARK: - 视图

    private var emptyState: some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                KnockText("现在没有谁带着情绪。", role: .rowTitle, lineLimit: 1)
                KnockText(
                    "角色被惹到、或被晾着之后，这里会显示她此刻的状态（不悦 / 争执 / 冷战 / 崩溃 / 缓和）。",
                    role: .caption,
                    color: KnockTokens.textSecondary,
                    lineSpacing: 2
                )
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func rowCard(_ row: MoodStateRow) -> some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                HStack(spacing: KnockTokens.spacingS) {
                    KnockText(row.name, role: .rowTitle, lineLimit: 1)
                    if !row.mood.isEmpty {
                        KnockBadge(text: row.mood, variant: row.unresolved ? .danger : .accent)
                    }
                    Spacer(minLength: 0)
                }
                if !row.identity.isEmpty {
                    KnockText("身份关系：\(row.identity)", role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
                }
                if !row.cause.isEmpty {
                    KnockText(
                        row.unresolved ? "起因：\(row.cause)（还没解决）" : "起因：\(row.cause)",
                        role: .caption,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 2
                    )
                }
                if let traits = row.traits, !traits.isEmpty {
                    Divider().opacity(0.25)
                    KnockText("她的性格（从相处里学到的）", role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
                    ForEach(Array(traits.enumerated()), id: \.offset) { _, trait in
                        KnockText(
                            "· 遇到「\(trait.situation)」时，她会\(trait.behavior)",
                            role: .caption,
                            color: KnockTokens.textTertiary,
                            lineSpacing: 2
                        )
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private var hint: some View {
        KnockText(
            "这里只说「她现在是什么状态、她是个什么样的人」，不给分数也不给倒计时——怎么读懂她，要靠对话里的表现。",
            role: .caption,
            color: KnockTokens.textTertiary,
            lineSpacing: 2
        )
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
