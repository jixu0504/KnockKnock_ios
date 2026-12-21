//
//  DiaryView.swift
//  干员日记列表（T51，与 Android 原版 DiaryScreen 对齐的最小完整面）：
//  - 列表：头像 / 干员名 / 相对时间 / 摘要两行 / 未读红点；按时间倒序（真实 diaries 表）
//  - 未读筛选（全部 / 未读）+ 未读干员数；下拉刷新；空态 / 加载态 / 错误态
//  - 点击进入 DiaryDetailView：全文阅读、自动标记已读（settings diary_read_at_* = 最新 createdAt）、
//    返回列表后未读点消失
//  - 数据全部来自 shared `DiaryBridge` 真实 SQLite + settings，无 mock
//  - `--diary-selftest`：自动跑桥层自检 + UI 链路自检并写 Documents/diary-selftest.log（截图证据）
//
//  敲敲视觉（P3 重排版）：
//  - 隐藏系统导航栏 → `KnockHeader`（返回 + 管理 / 刷新胶囊）；
//  - 页头 = 大标题 + 未读 chip + 全部/未读 分段筛选（合并为一块，不再层层堆叠面板）；
//  - 列表按「今天 / 昨天 / 更早」轻量分组；卡片统一（头像 + 干员名 + 相对时间 + 两行摘要 + 未读红点）；
//  - 加载骨架 / 空态（E M P T Y pill）/ 底部「加载更多」，均沿用敲敲令牌。
//

import SwiftUI

@MainActor
struct DiaryView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    enum DiaryFilter: String, CaseIterable, Identifiable {
        case all = "全部"
        case unread = "未读"
        var id: String { rawValue }
        var unreadOnly: Bool { self == .unread }
    }

    @State private var entries: [DiaryEntryItem] = []
    @State private var unreadCount = 0
    @State private var totalCount = 0
    @State private var filter: DiaryFilter = .all
    @State private var isLoading = false
    @State private var errorText: String?
    @State private var selectedEntry: DiaryEntryItem?
    @State private var query = ""
    @State private var requestID = 0
    @State private var fixtureLine = ""
    @State private var automationResult = ""
    /// 列表分页（纯前端渐进展示，不改变桥层一次性返回的数据）。
    @State private var displayLimit = 30
    private let pageSize = 30
    /// T61：日记生成管理页入口（进入后可逐个干员开关自动生成/立即生成）。
    @State private var showAutoManage = false

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "代理人日记", showsBack: true, onBack: { dismiss() }, trailing: {
                    KnockCapsuleIconButton(
                        systemImage: "slider.horizontal.3",
                        variant: .neutral,
                        accessibilityLabel: "日记生成管理"
                    ) {
                        showAutoManage = true
                    }
                })

                ScrollView {
                    LazyVStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                        listHeader
                        AgentSchedulePanel()

                        if DiaryAutomation.isEnabled {
                            automationPanel
                        }

                        if let errorText {
                            KnockErrorPanel(title: "日记读取失败", message: errorText) {
                                Task { await reload(initial: false) }
                            }
                        }

                        diaryContent
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingM)
                    .padding(.bottom, KnockTokens.spacingXXL)
                }
                .scrollIndicators(.hidden)
                .knockScrollEdgeHidden()
                .scrollDismissesKeyboard(.interactively)
                .refreshable { await reload(initial: false) }
            }
        }
        .knockHiddenNavigationBar()
        .navigationDestination(item: $selectedEntry) { entry in
            DiaryDetailView(entry: entry) {
                Task { await reload(initial: false) }
            }
            .environmentObject(environment)
        }
        .navigationDestination(isPresented: $showAutoManage) {
            DiaryAutoManageView()
                .environmentObject(environment)
        }
        .onChange(of: showAutoManage) { _, shown in
            // 从「日记生成管理」返回时刷新列表（可能刚补齐/生成过日记）。
            if !shown { Task { await reload(initial: false) } }
        }
        .onChange(of: filter) { _, _ in displayLimit = pageSize }
        .onChange(of: query) { _, _ in displayLimit = pageSize }
        .task {
            await reload(initial: true)
            // 截图/演示钩子（仅启动参数，对用户路径零影响）：
            // `--diary-demo` 预置夹具并停留在列表；`--knock-diary-detail` 打开第一篇日记；
            // `--knock-diary-auto` 打开日记生成管理。
            await applyScreenshotHooksIfNeeded()
            if DiaryAutoAutomation.isEnabled {
                // `--diary-auto-selftest`：自动进入管理页跑 UI 链路自检（对用户路径零影响）。
                showAutoManage = true
            } else {
                // T61：进入日记页时做一次每日 tick（总开关关闭时桥内立即返回，无 AI 调用）。
                let tick = await environment.bridge.runDiaryAutoTick(limit: 0)
                if case .success(let result) = tick, result.generated > 0 {
                    await reload(initial: false)
                }
            }
            await runSelfTestFlowIfNeeded()
        }
    }

    // 未读状态按代理人计算，搜索范围仅为本机列表中的姓名和摘要。
    private var listHeader: some View {
        VStack(spacing: KnockTokens.spacingM) {
            KnockSearchBar(placeholder: "搜索代理人或日记摘要", text: $query)
            KnockSegmentedBar(items: [
                KnockSegmentItem(value: DiaryFilter.all, title: "全部 \(totalCount) 篇", systemImage: "book.closed.fill"),
                KnockSegmentItem(value: DiaryFilter.unread, title: "未读 \(unreadCount) 位", systemImage: "bookmark.fill")
            ], selection: $filter, height: 44)
        }
    }

    private var keyword: String { query.trimmingCharacters(in: .whitespacesAndNewlines) }

    private var matches: [DiaryEntryItem] {
        entries.filter { entry in
            (!filter.unreadOnly || entry.isUnread) &&
                (keyword.isEmpty || entry.operatorName.localizedCaseInsensitiveContains(keyword)
                    || entry.summary.localizedCaseInsensitiveContains(keyword))
        }
    }

    // MARK: 内容（骨架 / 空态 / 分组列表 / 加载更多）

    @ViewBuilder
    private var diaryContent: some View {
        let results = matches
        if isLoading && entries.isEmpty {
            VStack(spacing: KnockTokens.spacingM) {
                ForEach(0..<3, id: \.self) { _ in DiaryCardSkeleton() }
            }
        } else if results.isEmpty && !keyword.isEmpty {
            KnockEmptyState(title: "没有匹配的日记",
                            message: filter == .unread ? "试试在全部日记中搜索。" : "试试另一个名字或摘要关键词。",
                            systemImage: "magnifyingglass",
                            actionTitle: filter == .unread ? "搜索全部日记" : "清空搜索",
                            action: { if filter == .unread { filter = .all } else { query = "" } })
        } else if results.isEmpty && errorText == nil {
            emptyPanel
        } else {
            let sections = DiaryDaySection.sections(from: Array(results.prefix(displayLimit)))
            ForEach(sections) { section in
                DiarySectionHeader(title: section.bucket.title, count: section.entries.count)
                ForEach(section.entries) { entry in
                    Button {
                        selectedEntry = entry
                    } label: {
                        DiaryCard(entry: entry)
                    }
                    .buttonStyle(.plain)
                }
            }

            loadMoreFooter(count: results.count)
        }
    }

    @ViewBuilder
    private func loadMoreFooter(count: Int) -> some View {
        if count > displayLimit {
            Button {
                displayLimit = min(displayLimit + pageSize, count)
            } label: {
                HStack(spacing: KnockTokens.spacingS) {
                    Image(systemName: "arrow.down.circle")
                        .font(.system(size: 14, weight: .heavy))
                    KnockText("加载更多（还有 \(count - displayLimit) 篇）", role: .captionStrong, lineLimit: 1)
                }
                .frame(maxWidth: .infinity, minHeight: KnockTokens.buttonHeight)
            }
            .buttonStyle(KnockSecondaryButtonStyle(fullWidth: true, height: KnockTokens.buttonHeight))
            .padding(.top, KnockTokens.spacingS)
        } else if count > pageSize {
            KnockText("已经到底了", role: .caption, color: KnockTokens.textTertiary)
                .frame(maxWidth: .infinity)
                .padding(.top, KnockTokens.spacingS)
        }
    }

    // MARK: 状态卡

    private var automationPanel: some View {
        KnockPanel(padding: KnockTokens.spacingM) {
            VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                KnockText("T51 自检", role: .captionStrong, lineLimit: 1)
                KnockText(
                    automationResult.isEmpty
                        ? (DiaryAutomation.resultText.isEmpty ? "等待自检…" : DiaryAutomation.resultText)
                        : automationResult,
                    role: .caption,
                    color: KnockTokens.textSecondary,
                    lineSpacing: 2
                )
                if !fixtureLine.isEmpty {
                    KnockText(fixtureLine, role: .caption, color: KnockTokens.textTertiary, lineLimit: 2)
                }
            }
        }
    }

    private var emptyPanel: some View {
        KnockEmptyState(
            title: filter == .unread ? "日记都读完了" : "还没有代理人日记",
            message: filter == .unread ? "可以回到全部日记，重温之前的记录。" : "在日记生成管理中选择代理人，安排写日记的时间。",
            systemImage: "book.closed",
            actionTitle: filter == .unread ? "查看全部" : "日记生成管理",
            action: { if filter == .unread { filter = .all } else { showAutoManage = true } }
        )
    }

    // MARK: 数据加载

    /// 截图钩子（仅启动参数，对用户路径零影响）：
    /// `--diary-demo` 预置截图夹具并停留在列表；`--knock-diary-detail` 打开第一篇；
    /// `--knock-diary-auto` 打开生成管理。
    private func applyScreenshotHooksIfNeeded() async {
        let args = ProcessInfo.processInfo.arguments
        if args.contains("--diary-demo") {
            fixtureLine = await environment.bridge.ensureDiaryFixture()
            await reload(initial: false)
        }
        if args.contains("--knock-diary-auto") {
            showAutoManage = true
        } else if args.contains("--knock-diary-detail"), let first = entries.first {
            selectedEntry = first
        }
    }

    private func reload(initial: Bool) async {
        if initial { isLoading = true }
        requestID += 1
        let current = requestID
        let result = await environment.bridge.loadDiaryList(unreadOnly: false)
        guard current == requestID else { return }
        switch result {
        case .success(let snapshot):
            entries = snapshot.items
            unreadCount = snapshot.unreadCount
            totalCount = snapshot.totalCount
            errorText = nil
        case .failure(let error):
            errorText = error.message
            DiaryAutomation.add("FAIL ui.reload \(error.message)")
        }
        isLoading = false
    }

    // MARK: `--diary-selftest` UI 链路

    private func runSelfTestFlowIfNeeded() async {
        guard DiaryAutomation.beginIfNeeded() else { return }
        fixtureLine = await environment.bridge.ensureDiaryFixture()
        DiaryAutomation.add("fixture \(fixtureLine)")

        let report = await environment.bridge.runDiarySelfTest()
        for line in report.split(separator: "\n").map(String.init) {
            DiaryAutomation.add(line)
        }
        let bridgePassed = report.contains("RESULT PASS")
        DiaryAutomation.add("\(bridgePassed ? "PASS" : "FAIL") bridge.selftest.result \(bridgePassed ? "PASS" : "FAIL")")

        // 桥层自检已把夹具重新置为未读：重载列表，等待截图（未读点可见）。
        await reload(initial: false)
        let unreadEntries = entries.filter { $0.isUnread }
        DiaryAutomation.add("\(unreadEntries.isEmpty ? "FAIL" : "PASS") ui.list.unread entries=\(entries.count) unreadEntries=\(unreadEntries.count) unreadOperators=\(unreadCount)")

        try? await Task.sleep(nanoseconds: 6_000_000_000)

        guard let target = unreadEntries.first ?? entries.first else {
            DiaryAutomation.add("FAIL ui.open entries=0")
            DiaryAutomation.finish(summary: "UI 自检失败：列表为空")
            return
        }
        DiaryAutomation.add("ui.open id=\(target.id) operator=\(target.operatorName) isUnread=\(target.isUnread)")
        selectedEntry = target

        // 详情页自动加载全文并 markRead（用户路径同一逻辑），等待其完成。
        try? await Task.sleep(nanoseconds: 4_000_000_000)
        await reload(initial: false)
        let stillUnread = entries.contains { $0.operatorId == target.operatorId && $0.isUnread }
        let remaining = await environment.bridge.diaryUnreadCount()
        DiaryAutomation.add("ui.detail.operator=\(target.operatorId) stillUnread=\(stillUnread) remainingUnreadOperators=\(remaining)")
        DiaryAutomation.add("\(stillUnread ? "FAIL" : "PASS") ui.unreadCleared operator=\(target.operatorId)")

        let detail = await environment.bridge.loadDiaryDetail(id: target.id)
        switch detail {
        case .success(let item):
            DiaryAutomation.add("\(item.content.isEmpty ? "FAIL" : "PASS") ui.detail.content id=\(item.id) len=\(item.content.count)")
        case .failure(let error):
            DiaryAutomation.add("FAIL ui.detail \(error.message)")
        }

        DiaryAutomation.finish(summary: "列表 \(entries.count) 条 / 未读干员 \(unreadCount) 位 / 打开 \(target.operatorName) 日记 id=\(target.id)")
        automationResult = DiaryAutomation.resultText
    }
}

@MainActor
private struct AgentSchedulePanel: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.scenePhase) private var phase
    @State private var expanded = false
    @State private var roles: [RoleItem] = []
    @State private var actor = ""
    @State private var status = ""
    @State private var place = "六分街"
    @State private var hour: Int32 = -2
    @State private var editing = false
    @State private var saving = false
    @State private var revision = 0
    private let areas = ["六分街","光映广场","芭莱大厦前","斯科特哨站","野火镇","澄辉坪"]

    var body: some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                Button {
                    expanded.toggle()
                } label: {
                    HStack {
                        Image(systemName: "clock")
                        KnockText("今日行程", role: .rowTitle)
                        Spacer()
                        Image(systemName: expanded ? "chevron.up" : "chevron.down")
                    }.frame(minHeight: 44).contentShape(Rectangle())
                }.buttonStyle(.plain).disabled(saving)
                if expanded {
                    if !roles.isEmpty {
                        KnockDropdown(items: roles.map {
                            KnockSegmentItem(value: $0.id, title: $0.name, systemImage: nil)
                        }, selection: $actor).disabled(saving)
                    }
                    Text(status).font(.subheadline.bold()).lineSpacing(6)
                        .fixedSize(horizontal: false, vertical: true)
                    if !actor.isEmpty {
                        HStack {
                            Button("约定时间") { editing.toggle() }
                            Spacer()
                            Button("刷新") { Task { await update() } }
                        }.buttonStyle(KnockSecondaryButtonStyle()).disabled(saving)
                        if editing { booking }
                        KnockText("北京时间 · 根据最近互动调整，地点仅为日程设定。", role: .caption, color: KnockTokens.textSecondary)
                    }
                }
            }
        }
        .task(id: expanded) {
            guard expanded else { return }
            if roles.isEmpty {
                status = "读取角色中…"
                if case .success(let items) = await environment.bridge.loadRoles(), let first = items.first {
                    roles = items
                    actor = first.id
                } else { status = "暂无可用角色" }
            } else { await update() }
        }
        .onChange(of: actor) { _, _ in
            editing = false
            status = "读取行程中…"
            Task { await update() }
        }
        .onChange(of: phase) { _, next in
            if expanded && next == .active && !saving { Task { await update() } }
        }
    }

    private var booking: some View {
        VStack(alignment: .leading) {
            KnockText("为已确认的约定留出两小时，替换今天原有约定。不会写成共同回忆。", role: .caption)
            HStack {
                Picker("地点", selection: $place) {
                    ForEach(areas, id: \.self) { Text($0) }
                }
                Picker("时间", selection: $hour) {
                    Text("从现在起").tag(Int32(-2))
                    ForEach(0..<23, id: \.self) { h in Text("\(h):00").tag(Int32(h)) }
                }
            }.tint(.white)
            HStack {
                Button("留出时间") { Task { await update(hour, place) } }
                    .buttonStyle(KnockPrimaryButtonStyle())
                Button("取消约定") { Task { await update(-2, "") } }
                    .buttonStyle(KnockSecondaryButtonStyle())
            }
        }.disabled(saving)
    }

    private func update(_ selected: Int32 = -1, _ area: String = "") async {
        guard !actor.isEmpty, !saving else { return }
        revision += 1
        let request = revision
        let id = actor
        saving = selected != -1
        defer { if request == revision { saving = false } }
        let value = await environment.bridge.dayPlan(id, hour: selected, place: area)
        guard id == actor, request == revision else { return }
        status = value ?? (selected == -1 ? "读取失败，请刷新" : "未保存，请选择今天尚未过去且不晚于 22 点的时间。")
        if value != nil && selected != -1 { editing = false }
    }
}
