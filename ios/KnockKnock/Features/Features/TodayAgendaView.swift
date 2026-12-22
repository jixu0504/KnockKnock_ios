import SwiftUI
import Shared

struct TodayAgendaView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var snapshot: TodayAgendaDto?
    @State private var loading = true
    @State private var refreshFailed = false
    @State private var search = ""
    @State private var refreshRevision = 0
    @State private var request = 0

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)
            VStack(spacing: 0) {
                KnockHeader(title: "今日日程", showsBack: true, onBack: { dismiss() })
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                        if refreshFailed {
                            KnockText("刷新未成功，下拉重试。", role: .caption, color: KnockTokens.textSecondary)
                        }
                        if let snapshot {
                            agenda(snapshot)
                        } else if loading {
                            ProgressView().frame(maxWidth: .infinity)
                                .accessibilityLabel("正在读取日程")
                        } else {
                            KnockEmptyState(title: "暂时无法读取日程", message: "请重试读取今天的安排。", systemImage: "calendar")
                            KnockDashedButton(title: "重新读取", systemImage: "arrow.clockwise") {
                                refreshRevision += 1
                            }
                        }
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.vertical, KnockTokens.spacingM)
                }
                .scrollDismissesKeyboard(.interactively)
                .knockScrollEdgeHidden()
                .refreshable { await reload() }
            }
        }
        .knockHiddenNavigationBar()
        .task(id: refreshRevision) { await reload() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { refreshRevision += 1 }
        }
        .onReceive(NotificationCenter.default.publisher(for: .knockSessionListNeedsRefresh)
            .receive(on: RunLoop.main)) { _ in
            refreshRevision += 1
        }
        .onReceive(NotificationCenter.default.publisher(for: Notification.Name("knockknock.schedule.changed"))
            .receive(on: RunLoop.main)) { _ in
            refreshRevision += 1
        }
    }

    @ViewBuilder
    private func agenda(_ snapshot: TodayAgendaDto) -> some View {
        KnockText("\(snapshot.date) · 北京时间", role: .caption, color: KnockTokens.textSecondary)
        if !snapshot.enabled {
            KnockEmptyState(
                title: "角色日程尚未开启",
                message: "请开启「设置 → 自动内容 → 维护角色日程」，并确认设置中的「提示词引擎 V2」已启用。",
                systemImage: "calendar"
            )
        } else if snapshot.roles.isEmpty {
            KnockEmptyState(title: "今天还没有安排", message: "角色的今日安排生成后会显示在这里，下拉可刷新。", systemImage: "calendar")
        } else {
            KnockSearchBar(placeholder: "搜索代理人", text: $search)
            let roles = snapshot.roles.filter {
                search.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                $0.name.localizedStandardContains(search.trimmingCharacters(in: .whitespacesAndNewlines))
            }
            if roles.isEmpty {
                KnockEmptyState(title: "没有找到代理人", message: "试试其他名字，或清空搜索。", systemImage: "magnifyingglass")
            }
            ForEach(roles, id: \.operatorId) { role in
                roleAgenda(role)
            }
        }
    }

    private func roleAgenda(_ role: TodayAgendaRole) -> some View {
        let current = role.slots.filter { $0.phase == "RUNNING" }
        let planned = role.slots.filter { $0.phase == "PLANNED" || $0.phase == "RESCHEDULED" }
        let history = role.slots.filter {
            $0.phase != "RUNNING" && $0.phase != "PLANNED" && $0.phase != "RESCHEDULED"
        }
        return KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                KnockText(role.name, role: .sectionTitle)
                    .accessibilityAddTraits(.isHeader)
                if !current.isEmpty {
                    slots(current, title: "正在进行")
                }
                if !planned.isEmpty {
                    slots(planned, title: "接下来的安排")
                }
                if !history.isEmpty {
                    DisclosureGroup {
                        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                            ForEach(Array(history.enumerated()), id: \.offset) { _, slot in
                                slotRow(slot)
                            }
                        }
                        .padding(.top, KnockTokens.spacingS)
                    } label: {
                        KnockText("已结束与已中断 · \(history.count)", role: .captionStrong, color: KnockTokens.textSecondary)
                            .frame(minHeight: 44, alignment: .leading)
                    }
                    .tint(KnockTokens.textSecondary)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func slots(_ slots: [TodayAgendaSlot], title: String) -> some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            KnockText(title, role: .captionStrong, color: KnockTokens.textSecondary)
            ForEach(Array(slots.enumerated()), id: \.offset) { _, slot in
                slotRow(slot)
            }
        }
    }

    private func slotRow(_ slot: TodayAgendaSlot) -> some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
            KnockText("\(slot.timeLabel) · \(phaseLabel(slot.phase))", role: .caption, color: KnockTokens.textSecondary)
            KnockText(slot.activity, role: .rowTitle)
            if !slot.place.isEmpty {
                Label {
                    KnockText(slot.place, role: .caption, color: KnockTokens.textSecondary)
                } icon: {
                    Image(systemName: "mappin.and.ellipse")
                        .foregroundStyle(KnockTokens.textSecondary)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }

    private func phaseLabel(_ phase: String) -> String {
        switch phase {
        case "RUNNING": "进行中"
        case "RESCHEDULED": "已调整"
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
        loading = true
        let (stream, continuation) = AsyncStream<TodayAgendaDto>.makeStream(bufferingPolicy: .bufferingNewest(1))
        defer { continuation.finish() }
        environment.bridge.automationBridge.todayAgenda { dto in
            if let dto { continuation.yield(dto) }
            continuation.finish()
        }
        let result = await withTaskGroup(of: TodayAgendaDto?.self) { group in
            group.addTask {
                var iterator = stream.makeAsyncIterator()
                return await iterator.next()
            }
            group.addTask {
                try? await Task.sleep(for: .seconds(4))
                return nil
            }
            defer { group.cancelAll() }
            return await group.next() ?? nil
        }
        guard current == request, !Task.isCancelled else { return }
        if let result { snapshot = result }
        refreshFailed = result == nil
        loading = false
    }
}
