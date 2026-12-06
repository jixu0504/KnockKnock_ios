//
//  DiaryUIComponents.swift
//  干员日记页（列表 / 阅读 / 生成管理）共用的轻量视觉件。
//
//  只做「呈现层」：相对时间、日期分组、日记卡片、分组标题、未读 chip、加载骨架、正文段落解析。
//  不触碰任何数据 / 业务逻辑（加载、未读、标记已读仍由 DiaryView / DiaryDetailView 调 shared 桥）。
//
//  视觉纪律：沿用敲敲令牌（KnockTokens / KnockTypography / KnockCapsuleCard / KnockBadge），
//  黄色只做选中/主操作；红色仅作未读点；蓝色仅用于阅读进度（令牌里「进度」语义）。
//

import SwiftUI

// MARK: - 相对时间 / 日期分组

/// 日记日期辅助：相对时间文案 + 今天/昨天/更早 分组。
enum DiaryDateFormatting {
    /// createdAt（毫秒或秒）→ Date。
    static func date(from createdAt: Int64) -> Date {
        let millis = createdAt > 10_000_000_000 ? createdAt : createdAt * 1000
        return Date(timeIntervalSince1970: Double(millis) / 1000)
    }

    /// 相对时间：刚刚 / N 分钟前 / N 小时前 / 昨天 / M月d日 / yyyy年M月d日。
    static func relative(_ createdAt: Int64) -> String {
        guard createdAt > 0 else { return "" }
        let value = date(from: createdAt)
        let now = Date()
        let seconds = now.timeIntervalSince(value)
        if seconds < 60 { return "刚刚" }
        if seconds < 3600 { return "\(max(1, Int(seconds / 60))) 分钟前" }

        let calendar = Calendar.current
        if calendar.isDateInToday(value) {
            return "\(max(1, Int(seconds / 3600))) 小时前"
        }
        if calendar.isDateInYesterday(value) { return "昨天" }

        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        if calendar.component(.year, from: value) == calendar.component(.year, from: now) {
            formatter.dateFormat = "M月d日"
        } else {
            formatter.dateFormat = "yyyy年M月d日"
        }
        return formatter.string(from: value)
    }

    /// 所属日期分组：今天 / 昨天 / 更早。
    static func bucket(_ createdAt: Int64) -> DiaryDayBucket {
        guard createdAt > 0 else { return .earlier }
        let calendar = Calendar.current
        let value = date(from: createdAt)
        if calendar.isDateInToday(value) { return .today }
        if calendar.isDateInYesterday(value) { return .yesterday }
        return .earlier
    }
}

/// 列表日期分组（轻量分组标题用）。
enum DiaryDayBucket: Int, CaseIterable, Identifiable {
    case today
    case yesterday
    case earlier

    var id: Int { rawValue }

    var title: String {
        switch self {
        case .today: return "今天"
        case .yesterday: return "昨天"
        case .earlier: return "更早"
        }
    }
}

/// 一组同日期分组的日记（保持列表原有倒序）。
struct DiaryDaySection: Identifiable {
    let bucket: DiaryDayBucket
    let entries: [DiaryEntryItem]

    var id: Int { bucket.rawValue }

    /// 按最近日期优先（今天 → 昨天 → 更早）切分，组内顺序沿用传入顺序。
    static func sections(from entries: [DiaryEntryItem]) -> [DiaryDaySection] {
        var buckets: [DiaryDayBucket: [DiaryEntryItem]] = [:]
        for entry in entries {
            buckets[DiaryDateFormatting.bucket(entry.createdAt), default: []].append(entry)
        }
        return DiaryDayBucket.allCases.compactMap { bucket in
            guard let items = buckets[bucket], !items.isEmpty else { return nil }
            return DiaryDaySection(bucket: bucket, entries: items)
        }
    }
}

// MARK: - 未读 chip

/// 未读计数 chip：小圆点 + 文案；0 时显示「全部已读」。
struct DiaryUnreadChip: View {
    let count: Int

    private var text: String {
        count > 0 ? "\(count) 位未读" : "全部已读"
    }

    var body: some View {
        HStack(spacing: KnockTokens.spacingXS + 2) {
            Circle()
                .fill(count > 0 ? KnockTokens.dangerBright : KnockTokens.textTertiary)
                .frame(width: 7, height: 7)
                .accessibilityHidden(true)
            KnockText(
                text,
                role: .captionStrong,
                color: count > 0 ? KnockTokens.textPrimary : KnockTokens.textSecondary,
                lineLimit: 1
            )
        }
        .padding(.horizontal, KnockTokens.spacingM)
        .frame(minHeight: KnockTokens.chipHeight)
        .background(Capsule(style: .continuous).fill(KnockTokens.rowIconWell))
        .overlay {
            Capsule(style: .continuous)
                .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(count > 0 ? "\(count) 位代理人日记未读" : "全部日记已读")
    }
}

// MARK: - 轻量分组标题

/// 日期分组标题：次色小标题 + 发丝线 + 篇数，不用重面板。
struct DiarySectionHeader: View {
    let title: String
    let count: Int

    var body: some View {
        HStack(spacing: KnockTokens.spacingS) {
            KnockText(title, role: .sectionTitle, color: KnockTokens.textSecondary, lineLimit: 1)
            Rectangle()
                .fill(KnockTokens.stroke)
                .frame(height: KnockTokens.hairline)
                .accessibilityHidden(true)
            KnockText("\(count) 篇", role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
        }
        .padding(.horizontal, KnockTokens.spacingXS)
        .padding(.top, KnockTokens.spacingS)
        .accessibilityAddTraits(.isHeader)
    }
}

// MARK: - 日记卡片

/// 日记列表卡片：头像 + 干员名 + 相对时间 + 摘要两行 + 未读红点。
struct DiaryCard: View {
    let entry: DiaryEntryItem

    private var summary: String {
        entry.summary.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "（本篇暂无摘要）"
            : entry.summary
    }

    var body: some View {
        KnockCapsuleCard {
            HStack(alignment: .top, spacing: KnockTokens.spacingM) {
                KnockAvatar(avatarId: entry.avatarId, name: entry.operatorName, size: 46)

                VStack(alignment: .leading, spacing: KnockTokens.spacingXS + 1) {
                    HStack(spacing: KnockTokens.spacingS) {
                        KnockText(entry.operatorName, role: .rowTitle, lineLimit: 1)
                        if entry.isUnread {
                            Circle()
                                .fill(KnockTokens.dangerBright)
                                .frame(width: 7, height: 7)
                                .accessibilityHidden(true)
                        }
                        Spacer(minLength: KnockTokens.spacingS)
                        KnockText(
                            DiaryDateFormatting.relative(entry.createdAt),
                            role: .caption,
                            color: KnockTokens.textTertiary,
                            lineLimit: 1
                        )
                    }
                    KnockText(
                        summary,
                        role: .caption,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 3,
                        lineLimit: 2
                    )
                }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(
            "\(entry.operatorName)的日记，\(DiaryDateFormatting.relative(entry.createdAt))，\(entry.isUnread ? "未读" : "已读")"
        )
    }
}

// MARK: - 加载骨架

/// 日记卡片骨架：加载中 / 追加加载时占位，避免空白突兀。
struct DiaryCardSkeleton: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var dimmed = false

    var body: some View {
        KnockCapsuleCard {
            HStack(alignment: .top, spacing: KnockTokens.spacingM) {
                Circle()
                    .fill(KnockTokens.rowIconWell)
                    .frame(width: 46, height: 46)
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    HStack {
                        bar(width: 96, height: 12)
                        Spacer(minLength: 0)
                        bar(width: 44, height: 10)
                    }
                    bar(height: 10)
                    bar(width: 220, height: 10)
                }
            }
        }
        .opacity(dimmed ? 0.55 : 1)
        .animation(
            reduceMotion ? nil : .easeInOut(duration: 1.05).repeatForever(autoreverses: true),
            value: dimmed
        )
        .onAppear { dimmed = !reduceMotion }
        .accessibilityHidden(true)
    }

    private func bar(width: CGFloat? = nil, height: CGFloat) -> some View {
        RoundedRectangle(cornerRadius: height / 2, style: .continuous)
            .fill(KnockTokens.rowIconWell)
            .frame(width: width, height: height)
            .frame(maxWidth: width == nil ? .infinity : nil, alignment: .leading)
    }
}

// MARK: - 正文段落

/// 阅读页正文块：普通段落 / 引用或旁白（以 `>` 开头，或用「」/“”整体包住）。
enum DiaryBodyBlock: Hashable {
    case paragraph(String)
    case quote(String)

    /// 以空行分段；段内换行保留为软换行。引用块去掉开头的 `>`。
    static func parse(_ content: String) -> [DiaryBodyBlock] {
        let normalized = content.replacingOccurrences(of: "\r\n", with: "\n")
        var blocks: [DiaryBodyBlock] = []
        var buffer: [String] = []

        func flush() {
            guard !buffer.isEmpty else { return }
            let text = buffer.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
            buffer.removeAll()
            guard !text.isEmpty else { return }
            blocks.append(classify(text))
        }

        for line in normalized.components(separatedBy: "\n") {
            if line.trimmingCharacters(in: .whitespaces).isEmpty {
                flush()
            } else {
                buffer.append(line)
            }
        }
        flush()
        return blocks
    }

    private static func classify(_ text: String) -> DiaryBodyBlock {
        if text.hasPrefix(">") {
            let stripped = text.dropFirst().trimmingCharacters(in: .whitespacesAndNewlines)
            return .quote(stripped.isEmpty ? text : stripped)
        }
        if (text.hasPrefix("「") && text.hasSuffix("」")) || (text.hasPrefix("“") && text.hasSuffix("”")) {
            return .quote(text)
        }
        return .paragraph(text)
    }
}
