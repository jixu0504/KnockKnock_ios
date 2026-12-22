import SwiftUI
import Shared

struct TodayAgendaView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var snapshot: TodayAgendaDto?
    @State private var loading = true
    @State private var request = 0

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)
            VStack(spacing: 0) {
                KnockHeader(title: "今日日程", showsBack: true, onBack: { dismiss() })
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                        if let snapshot {
                            agenda(snapshot)
                        } else if loading {
                            ProgressView().frame(maxWidth: .infinity)
                                .accessibilityLabel("正在读取日程")
                        } else {
                            KnockEmptyState(title: "暂时无法读取日程", message: "下拉即可重试。", systemImage: "calendar")
                        }
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.vertical, KnockTokens.spacingM)
                }
                .knockScrollEdgeHidden()
                .refreshable { await reload() }
            }
        }
        .knockHiddenNavigationBar()
        .task(id: scenePhase) {
            if scenePhase == .active { await reload() }
        }
    }

    @ViewBuilder
    private func agenda(_ snapshot: TodayAgendaDto) -> some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
            KnockText("代理人的个人安排", role: .sectionTitle)
                .accessibilityAddTraits(.isHeader)
            KnockText("\(snapshot.date) · 北京时间", role: .caption, color: KnockTokens.textSecondary)
        }
        if !snapshot.enabled {
            KnockEmptyState(title: "角色日程尚未开启", message: "可在设置的「自动内容」中开启角色独立日程。", systemImage: "calendar")
        } else if snapshot.roles.isEmpty {
            KnockEmptyState(title: "今天还没有安排", message: "已有安排会显示在这里，下拉可刷新。", systemImage: "calendar")
        } else {
            ForEach(snapshot.roles, id: \.operatorId) { role in
                KnockPanel {
                    VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                        KnockText(role.name, role: .pageTitle)
                            .accessibilityAddTraits(.isHeader)
                        ForEach(role.slots, id: \.startAt) { slot in
                            VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                                KnockText("\(slot.timeLabel) · \(phaseLabel(slot.phase))", role: .captionStrong, color: KnockTokens.textSecondary)
                                KnockText(slot.activity, role: .rowTitle)
                                if !slot.place.isEmpty {
                                    KnockText(slot.place, role: .caption, color: KnockTokens.textSecondary)
                                }
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .accessibilityElement(children: .combine)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
    }

    private func phaseLabel(_ phase: String) -> String {
        switch phase {
        case "RUNNING": "进行中"
        case "DONE": "已完成"
        case "CANCELLED": "已中断"
        case "ENDED": "时段已结束"
        default: "计划中"
        }
    }

    @MainActor
    private func reload() async {
        request += 1
        let current = request
        let result: TodayAgendaDto? = await withCheckedContinuation { continuation in
            environment.bridge.automationBridge.todayAgenda { dto in
                continuation.resume(returning: dto)
            }
        }
        guard current == request, !Task.isCancelled else { return }
        snapshot = result
        loading = false
    }
}
