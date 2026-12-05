//
//  PlfSettingsView.swift
//  PLF-C/E：设置 → 高级设置 → 个人语言指纹（0.6.x，单开一页）。
//
//  数据源：`AppGraphClient.plfBridge`（shared `PlfBridge`，方法全部同步）。
//  线程纪律：**所有 Bridge 调用都丢到后台队列**（`DispatchQueue.global`），
//  结果用 `DispatchQueue.main.async` 回主线程刷新 `@State`（照 AutoContentDiagnosticsView 的 loader 写法）。
//
//  PLF-E 防误触改版（2026-12-05）：
//  - 顶部「画像概览」只做状态展示，**不再放任何动作按钮**；
//  - 「按人设自动初始化 / 重置初值 / 重建画像」下移到页面底部「维护」分组，均带二次确认
//    （重置为破坏性红字，确认框说明「不影响样本」）；
//  - 删除样本 / 否定特征 / 移除·清空自定义负面偏好 同样二次确认；
//  - 分组顺序：角色 → 总开关与场景 → 画像概览 → 样本（折叠）→ 特征 → 负面偏好（折叠）→
//    维护（底部）→ 高级参数（默认折叠）→ 保存。
//
//  视觉：沿用 SettingsKnock* / Knock* / AmbientBackground 与印品鸿蒙体（KnockTypography）。
//  截图钩子：`--plf-settings`（见 SettingsView）、`--plf-operator <id>`、
//           `--plf-scroll-features`、`--plf-scroll-maintenance`。
//  本机无 iOS 模拟器 runtime，无法截图（见交付报告）。
//

import SwiftUI
import Shared

// MARK: - 页面

struct PlfSettingsView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    // 角色
    @State private var roles: [PlfRole] = []
    @State private var selectedOperatorId: String = ""
    @State private var roleSearch: String = ""
    @State private var showRolePicker = false

    // 概览
    @State private var overview: PlfOverview?
    @State private var categories: [String: Int] = [:]
    @State private var contexts: [String: Int] = [:]
    @State private var scenes: [String: Int] = [:]

    // 配置
    @State private var config: PlfConfigModel = .default
    @State private var saveMessage = ""
    @State private var saveOK = false

    // 样本
    @State private var samples: [PlfSampleRow] = []
    @State private var pasteText = ""
    @State private var importScene = ""          // "" = 自动判定
    @State private var jsonText = ""
    @State private var sampleMessage = ""
    @State private var showPaste = false
    @State private var showJson = false
    @State private var expandedSampleGroups: Set<String> = []

    // 特征
    @State private var features: [PlfFeatureRow] = []
    @State private var categoryFilter = "all"    // all | lexical | …
    @State private var contextFilter = ""        // "" = 全部
    @State private var expandedKeys: Set<String> = []
    @State private var evidence: [String: [PlfEvidenceRow]] = [:]

    // 负面偏好
    @State private var negativeInput = ""
    @State private var explicitNegatives: [PlfExplicitNegative] = []
    @State private var showBuiltinNegatives = false

    // 折叠
    @State private var showAdvanced = false
    @State private var coldStartExpanded = false
    @State private var coldStartSpec: PlfColdStartSpec?
    @State private var coldStartAnswers: [String: String] = [:]
    @State private var coldStartMessage = ""

    // 二次确认（Bool + pending 值：确认回调先执行、随后关闭）
    @State private var confirmAutoInit = false
    @State private var confirmReset = false
    @State private var confirmRebuild = false
    @State private var confirmDeleteSample = false
    @State private var pendingDeleteSample: PlfSampleRow?
    @State private var confirmReject = false
    @State private var pendingRejectFeature: PlfFeatureRow?
    @State private var confirmRemoveNegative = false
    @State private var pendingRemoveNegative: String?
    @State private var confirmClearNegatives = false

    @State private var loadingProfile = false
    @State private var scrollOffset: CGFloat = 0

    private static let featuresAnchor = "plf-features"
    private static let samplesAnchor = "plf-samples"
    private static let maintenanceAnchor = "plf-maintenance"

    var body: some View {
        ZStack {
            AmbientBackground(parallax: scrollOffset, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "个人语言指纹", showsBack: true, onBack: { dismiss() })

                ScrollViewReader { proxy in
                    ScrollView {
                        VStack(spacing: KnockTokens.spacingXL) {
                            roleGroup
                            if selectedOperatorId.isEmpty {
                                noRoleEmptyState
                            } else {
                                masterGroup
                                overviewGroup
                                samplesGroup.id(Self.samplesAnchor)
                                featuresGroup.id(Self.featuresAnchor)
                                negativesGroup
                                maintenanceGroup.id(Self.maintenanceAnchor)
                                advancedGroup
                                saveGroup
                            }
                            footerGroup
                        }
                        .padding(.horizontal, KnockTokens.screenPadding)
                        .padding(.top, KnockTokens.spacingM)
                        .padding(.bottom, KnockTokens.spacingXXL)
                    }
                    .scrollIndicators(.hidden)
                    .settingsKnockScrollEdgeHidden()
                    .onScrollGeometryChange(for: CGFloat.self) { geometry in
                        geometry.contentOffset.y
                    } action: { _, newValue in
                        scrollOffset = newValue
                    }
                    .task { await runScrollHooks(proxy) }
                }
            }
        }
        .navigationTitle("个人语言指纹")
        .settingsKnockNavigationChrome()
        .task { await loadInitial() }
        // 二次确认（安全动作也需确认；destructive 用红字）
        .knockConfirmDialog(
            isPresented: $confirmAutoInit,
            title: "按人设自动初始化？",
            message: "将为该角色写入一套保守的初值特征（低置信度）。不会覆盖你手动校准的内容，可重复执行。",
            confirmTitle: "初始化"
        ) { runAutoInit(force: false) }
        .knockConfirmDialog(
            isPresented: $confirmReset,
            title: "重置该角色的自动初值？",
            message: "会清掉该角色的自动初值与统计画像，之后可随时用样本重建。样本本身不受影响。此操作不可撤销。",
            confirmTitle: "重置",
            isDestructive: true
        ) { runAutoInit(force: true) }
        .knockConfirmDialog(
            isPresented: $confirmRebuild,
            title: "重建画像？",
            message: "按现有样本重新统计全部特征与证据；样本不做任何改动。",
            confirmTitle: "重建"
        ) { rebuild() }
        .knockConfirmDialog(
            isPresented: $confirmDeleteSample,
            title: "删除这条样本？",
            message: "该样本会从画像中移除并立即重建。此操作不可撤销。",
            confirmTitle: "删除",
            isDestructive: true
        ) { if let s = pendingDeleteSample { deleteSample(s) } }
        .knockConfirmDialog(
            isPresented: $confirmReject,
            title: "否定该特征？",
            message: "该特征会被标记为「已拒」，生成时不再使用；重建也不会自动恢复。",
            confirmTitle: "否定",
            isDestructive: true
        ) { if let f = pendingRejectFeature { performReject(f) } }
        .knockConfirmDialog(
            isPresented: $confirmRemoveNegative,
            title: "移除该负面偏好？",
            message: "移除后生成时不再强制规避「\(pendingRemoveNegative ?? "")」。",
            confirmTitle: "移除",
            isDestructive: true
        ) { if let t = pendingRemoveNegative { removeNegative(t) } }
        .knockConfirmDialog(
            isPresented: $confirmClearNegatives,
            title: "清空全部自定义负面偏好？",
            message: "将删除 \(explicitNegatives.count) 条自定义短语；内置负面清单不受影响。此操作不可撤销。",
            confirmTitle: "清空",
            isDestructive: true
        ) { clearNegatives() }
    }

    // MARK: - 滚动截图钩子

    private func runScrollHooks(_ proxy: ScrollViewProxy) async {
        let args = ProcessInfo.processInfo.arguments
        if args.contains("--plf-scroll-samples") {
            try? await Task.sleep(nanoseconds: 900_000_000)
            withAnimation(.none) { proxy.scrollTo(Self.samplesAnchor, anchor: .top) }
            SelfTestLog.add("plf-settings scroll samples")
        } else if args.contains("--plf-scroll-features") {
            try? await Task.sleep(nanoseconds: 900_000_000)
            withAnimation(.none) { proxy.scrollTo(Self.featuresAnchor, anchor: .top) }
            SelfTestLog.add("plf-settings scroll features")
        } else if args.contains("--plf-scroll-maintenance") {
            try? await Task.sleep(nanoseconds: 900_000_000)
            withAnimation(.none) { proxy.scrollTo(Self.maintenanceAnchor, anchor: .top) }
            SelfTestLog.add("plf-settings scroll maintenance")
        }
    }

    // MARK: - 背景队列封装

    /// 把同步 Bridge 调用放到后台队列，结果回主线程。
    private func bg<T>(_ work: @escaping (PlfBridge) -> T, done: @escaping (T) -> Void) {
        let bridge = environment.bridge.plfBridge
        DispatchQueue.global(qos: .userInitiated).async {
            let value = work(bridge)
            DispatchQueue.main.async { done(value) }
        }
    }

    private static func decode<T: Decodable>(_ type: T.Type, _ json: String) -> T? {
        guard let data = json.data(using: .utf8), !data.isEmpty else { return nil }
        return try? JSONDecoder().decode(type, from: data)
    }

    // MARK: - 载入

    private func loadInitial() async {
        if case .success(let items) = await environment.bridge.loadRoles() {
            roles = items.map { PlfRole(id: $0.id, name: $0.name) }.sorted { $0.name < $1.name }
        }
        if selectedOperatorId.isEmpty {
            let args = ProcessInfo.processInfo.arguments
            if let idx = args.firstIndex(of: "--plf-operator"), idx + 1 < args.count,
               roles.contains(where: { $0.id == args[idx + 1] }) {
                selectedOperatorId = args[idx + 1]
            } else {
                selectedOperatorId = roles.first?.id ?? ""
            }
        }
        SelfTestLog.add("plf-settings load roles=\(roles.count) selected=\(selectedOperatorId)")
        if !selectedOperatorId.isEmpty { reloadAll() }
    }

    private func reloadAll() {
        reloadConfig()
        reloadProfile()
    }

    private func reloadConfig() {
        bg({ bridge in bridge.configJson() }) { json in
            if let cfg = Self.decode(PlfConfigModel.self, json) {
                config = cfg
            }
        }
    }

    private func reloadProfile() {
        let op = selectedOperatorId
        guard !op.isEmpty else { return }
        loadingProfile = true
        let category = categoryFilter == "all" ? "" : categoryFilter
        let context = contextFilter
        bg({ bridge in
            (
                bridge.overviewJson(operatorId: op),
                bridge.summaryJson(operatorId: op),
                bridge.samplesJson(operatorId: op),
                bridge.featuresJson(operatorId: op, category: category, context: context)
            )
        }) { result in
            let (overviewJson, summaryJson, samplesJson, featuresJson) = result
            overview = Self.decode(PlfOverview.self, overviewJson)
            if let sm = Self.decode(PlfSummary.self, summaryJson) {
                categories = sm.categories ?? [:]
                contexts = sm.contexts ?? [:]
                scenes = sm.scenes ?? [:]
            }
            samples = Self.decode([PlfSampleRow].self, samplesJson) ?? []
            features = Self.decode([PlfFeatureRow].self, featuresJson) ?? []
            rebuildExplicitNegatives()
            loadingProfile = false
            SelfTestLog.add("plf-settings profile samples=\(samples.count) features=\(features.count) contexts=\(contexts.count)")
        }
    }

    private func rebuildExplicitNegatives() {
        explicitNegatives = features
            .filter { $0.key.hasPrefix("negative.explicit.") }
            .map { row in
                let term = String(row.key.dropFirst("negative.explicit.".count))
                return PlfExplicitNegative(key: row.key, term: term, name: row.name)
            }
            .sorted { $0.term < $1.term }
    }

    // MARK: - 角色选择

    private var filteredRoles: [PlfRole] {
        let q = roleSearch.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty else { return roles }
        return roles.filter { $0.name.contains(q) || $0.id.contains(q) }
    }

    private var currentRoleName: String {
        roles.first(where: { $0.id == selectedOperatorId })?.name ?? (selectedOperatorId.isEmpty ? "未选择" : selectedOperatorId)
    }

    private var roleGroup: some View {
        SettingsKnockGroup("角色", systemImage: "person.crop.circle") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    Button {
                        withAnimation(.easeInOut(duration: 0.15)) { showRolePicker.toggle() }
                    } label: {
                        HStack(spacing: KnockTokens.spacingM) {
                            KnockRowGlyph(systemImage: "person.fill", tint: KnockTokens.electric, size: 32)
                            KnockText(currentRoleName, role: .rowTitle, lineLimit: 1)
                            Spacer(minLength: KnockTokens.spacingS)
                            KnockText("共 \(roles.count) 位", role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
                            Image(systemName: showRolePicker ? "chevron.up" : "chevron.down")
                                .font(.system(size: 12, weight: .bold))
                                .foregroundStyle(KnockTokens.textTertiary)
                        }
                    }
                    .buttonStyle(.plain)

                    if showRolePicker {
                        KnockDivider()
                        KnockSearchBar(placeholder: "搜索代理人", text: $roleSearch)
                        ScrollView {
                            LazyVStack(spacing: KnockTokens.spacingXS) {
                                ForEach(filteredRoles, id: \.id) { role in
                                    roleRow(role)
                                }
                            }
                        }
                        .frame(maxHeight: 260)
                        .scrollIndicators(.hidden)
                    }
                }
            }
        }
    }

    private func roleRow(_ role: PlfRole) -> some View {
        let isSelected = role.id == selectedOperatorId
        return Button {
            guard selectedOperatorId != role.id else { showRolePicker = false; return }
            selectedOperatorId = role.id
            showRolePicker = false
            expandedKeys = []
            evidence = [:]
            features = []
            samples = []
            overview = nil
            reloadAll()
            SelfTestLog.add("plf-settings select operator=\(role.id)")
        } label: {
            HStack(spacing: KnockTokens.spacingS) {
                KnockText(role.name, role: .rowTitle, color: isSelected ? KnockTokens.onElectric : KnockTokens.textPrimary, lineLimit: 1)
                Spacer(minLength: KnockTokens.spacingS)
                KnockText(role.id, role: .mono, color: isSelected ? KnockTokens.onElectric : KnockTokens.textTertiary, lineLimit: 1)
                if isSelected {
                    Image(systemName: "checkmark").font(.system(size: 12, weight: .heavy)).foregroundStyle(KnockTokens.onElectric)
                }
            }
            .padding(.horizontal, KnockTokens.spacingM)
            .padding(.vertical, KnockTokens.spacingS)
            .background(Capsule(style: .continuous).fill(isSelected ? KnockTokens.electric : KnockTokens.row))
            .overlay(Capsule(style: .continuous).strokeBorder(isSelected ? KnockTokens.electricRing : KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
        }
        .buttonStyle(.plain)
    }

    private var noRoleEmptyState: some View {
        SettingsKnockGroup("尚未选择角色", systemImage: "person.crop.circle.badge.questionmark") {
            KnockEmptyState(
                title: "先在角色页选择一位代理人",
                message: "个人语言指纹按角色建立画像。请先在「联系人」里选择一位代理人，再回到这里查看与校准。",
                systemImage: "person.crop.circle.badge.questionmark"
            )
        }
    }

    // MARK: - 总开关与场景

    private var masterGroup: some View {
        SettingsKnockGroup("总开关与场景", systemImage: "power") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    SettingsKnockToggleRow(
                        title: "个人语言指纹",
                        detail: "参考该角色自己的说话风格证据（本机统计，不调模型）。",
                        isOn: configBinding(\.enabled)
                    )
                    KnockDivider()
                    KnockText("注入场景", role: .caption, color: KnockTokens.textTertiary)
                    LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: KnockTokens.spacingS) {
                        compactToggle("私聊", \.surfacePrivate)
                        compactToggle("群聊", \.surfaceGroup)
                        compactToggle("动态", \.surfaceMoment)
                        compactToggle("自动消息", \.surfaceProactive)
                    }
                }
            }
        }
    }

    private func compactToggle(_ title: String, _ keyPath: WritableKeyPath<PlfConfigModel, Bool>) -> some View {
        Toggle(isOn: configBinding(keyPath)) {
            KnockText(title, role: .caption)
        }
        .toggleStyle(SettingsKnockSwitchStyle(scale: 0.72))
    }

    /// 开关直接改本地状态（保存时统一落盘，避免后台竞争）。
    private func configBinding(_ keyPath: WritableKeyPath<PlfConfigModel, Bool>) -> Binding<Bool> {
        Binding(
            get: { config[keyPath: keyPath] },
            set: { config[keyPath: keyPath] = $0; SelfTestLog.add("plf-settings toggle \(keyPath)=\($0)") }
        )
    }

    // MARK: - 画像概览（只展示，无动作按钮）

    private var overviewInitialized: Bool {
        (overview?.features ?? 0) > 0 || (overview?.samples ?? 0) > 0
    }

    private var overviewGroup: some View {
        SettingsKnockGroup("画像概览", systemImage: "chart.bar.xaxis") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    HStack(spacing: KnockTokens.spacingS) {
                        KnockRowGlyph(
                            systemImage: overviewInitialized ? "checkmark.seal.fill" : "sparkles",
                            tint: overviewInitialized ? KnockTokens.electric : KnockTokens.textSecondary,
                            size: 32
                        )
                        VStack(alignment: .leading, spacing: 1) {
                            KnockText(overviewInitialized ? "画像已就绪" : "画像尚未初始化", role: .rowTitle, lineLimit: 1)
                            KnockText(
                                "样本 \(overview?.samples ?? 0) · 特征 \(overview?.features ?? 0) · 情境 \(contexts.count)",
                                role: .caption,
                                color: KnockTokens.textSecondary,
                                lineLimit: 1
                            )
                        }
                        Spacer(minLength: KnockTokens.spacingS)
                        KnockBadge(text: overviewInitialized ? "已就绪" : "待生成", variant: overviewInitialized ? .accent : .neutral)
                    }

                    if loadingProfile {
                        SettingsKnockProgressBar(progress: nil, height: 6)
                    }

                    HStack(spacing: KnockTokens.spacingS) {
                        statCard(overview?.samples ?? 0, "样本", KnockTokens.textPrimary)
                        statCard(overview?.stable ?? 0, "稳定", KnockTokens.electric)
                        statCard(overview?.trend ?? 0, "趋势", KnockTokens.chatBlue)
                        statCard(overview?.observed ?? 0, "观察", KnockTokens.textPrimary)
                        statCard(overview?.rejected ?? 0, "已拒", KnockTokens.dangerBright)
                    }

                    if !categories.isEmpty { distributionRow("维度", categories, labeler: Self.categoryLabel) }
                    if !contexts.isEmpty { distributionRow("情境", contexts, labeler: Self.contextLabel) }
                    if !scenes.isEmpty { distributionRow("场景", scenes, labeler: Self.sceneLabel) }

                    if categories.isEmpty && contexts.isEmpty {
                        KnockText("还没有画像数据：可在底部「维护」按人设自动初始化，或到「样本管理」导入。", role: .caption, color: KnockTokens.textSecondary, lineSpacing: 2)
                    }
                }
            }
        }
    }

    private func statCard(_ value: Int, _ title: String, _ color: Color) -> some View {
        VStack(spacing: 2) {
            KnockText("\(value)", role: .sectionTitle, color: color, lineLimit: 1)
            KnockText(title, role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
        }
        .frame(maxWidth: .infinity, minHeight: 52)
        .background(RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous).fill(KnockTokens.panelInset))
    }

    private func distributionRow(_ title: String, _ map: [String: Int], labeler: @escaping (String) -> String) -> some View {
        let items = map.sorted { $0.value > $1.value }
        return VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
            KnockText(title, role: .caption, color: KnockTokens.textTertiary)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: KnockTokens.spacingXS) {
                    ForEach(items.indices, id: \.self) { i in
                        tagChip("\(labeler(items[i].key)) \(items[i].value)")
                    }
                }
            }
        }
    }

    private func tagChip(_ text: String) -> some View {
        KnockText(text, role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
            .padding(.horizontal, 10)
            .padding(.vertical, 5)
            .background(Capsule(style: .continuous).fill(KnockTokens.row))
            .overlay(Capsule(style: .continuous).strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
    }

    // MARK: - 样本管理（按来源分组，默认全部折叠）

    private var sceneOptions: [(String, String)] {
        [("", "自动判定"), ("daily", "日常"), ("social", "社交"), ("story", "剧情"), ("combat", "战斗"), ("emotional", "情绪"), ("unknown", "未知")]
    }

    /// 按来源把样本分成 4 组（内置 / 我导入的 / 已确认 / 其他）；空组不显示。
    private var sampleGroups: [PlfSampleGroup] {
        func groupId(_ s: PlfSampleRow) -> String {
            switch s.provenance {
            case "builtin", "voice", "official": return "builtin"
            case "user_import": return "import"
            case "user_confirmed": return "confirmed"
            default: return "other"
            }
        }
        let order = ["builtin", "import", "confirmed", "other"]
        let titles = ["builtin": "内置台词", "import": "我导入的", "confirmed": "已确认", "other": "其他"]
        var buckets: [String: [PlfSampleRow]] = [:]
        for s in samples { buckets[groupId(s), default: []].append(s) }
        return order.compactMap { key in
            guard let items = buckets[key], !items.isEmpty else { return nil }
            return PlfSampleGroup(id: key, title: titles[key] ?? key, items: items)
        }
    }

    private var sampleOverviewText: String {
        func count(_ id: String) -> Int { sampleGroups.first(where: { $0.id == id })?.count ?? 0 }
        var parts = ["内置 \(count("builtin"))", "导入 \(count("import"))", "确认 \(count("confirmed"))"]
        if count("other") > 0 { parts.append("其他 \(count("other"))") }
        return "共 \(samples.count) 条 · " + parts.joined(separator: " / ")
    }

    private var samplesGroup: some View {
        SettingsKnockGroup("样本管理", systemImage: "tray.and.arrow.down") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    KnockText(sampleOverviewText, role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)

                    HStack(spacing: KnockTokens.spacingS) {
                        smallButton("粘贴导入", "square.and.arrow.down") {
                            withAnimation { showPaste.toggle(); if showPaste { showJson = false } }
                        }
                        smallButton("从 JSON 批量导入", "curlybraces") {
                            withAnimation { showJson.toggle(); if showJson { showPaste = false } }
                        }
                    }

                    if showPaste {
                        PlfTextArea(text: $pasteText, placeholder: "每行一条角色本人说过/写过的文本…")
                        HStack(spacing: KnockTokens.spacingS) {
                            KnockText("场景", role: .caption, color: KnockTokens.textSecondary)
                            Menu {
                                ForEach(sceneOptions.indices, id: \.self) { i in
                                    Button(sceneOptions[i].1) { importScene = sceneOptions[i].0 }
                                }
                            } label: {
                                HStack(spacing: KnockTokens.spacingXS) {
                                    KnockText(Self.sceneLabel(importScene), role: .caption, color: KnockTokens.textPrimary)
                                    Image(systemName: "chevron.down").font(.system(size: 10, weight: .bold)).foregroundStyle(KnockTokens.textTertiary)
                                }
                                .padding(.horizontal, KnockTokens.spacingM)
                                .padding(.vertical, KnockTokens.spacingXS)
                                .background(Capsule(style: .continuous).fill(KnockTokens.row))
                                .overlay(Capsule(style: .continuous).strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
                            }
                            Spacer(minLength: 0)
                            Button { importPasted() } label: { pillLabel("导入") }
                                .buttonStyle(.plain)
                        }
                    }

                    if showJson {
                        PlfTextArea(text: $jsonText, placeholder: "粘贴 {\"version\":1,\"bundles\":[…]}")
                        HStack {
                            Spacer(minLength: 0)
                            Button { importJson() } label: { pillLabel("导入 JSON") }
                                .buttonStyle(.plain)
                        }
                    }

                    if !sampleMessage.isEmpty {
                        SettingsKnockStatusBanner(kind: saveOK ? .success : .failure, title: sampleMessage)
                    }

                    if samples.isEmpty {
                        KnockText("还没有样本。", role: .caption, color: KnockTokens.textSecondary)
                    } else {
                        ForEach(sampleGroups) { group in
                            KnockDivider()
                            sampleGroupRow(group)
                        }
                    }

                    KnockDivider()
                    NoiseRow(
                        title: "导入内置样本",
                        subtitle: "官方预置台词（bundle 内 JSON）",
                        systemImage: "shippingbox",
                        action: { importBuiltin() },
                        actionTitle: "导入"
                    )
                }
            }
        }
    }

    /// 单个来源分组：一行摘要 + 展开箭头；展开才显示该组前 20 条。展开状态互不影响。
    private func sampleGroupRow(_ group: PlfSampleGroup) -> some View {
        let expanded = expandedSampleGroups.contains(group.id)
        return VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            Button {
                withAnimation(.easeInOut(duration: 0.15)) {
                    if expanded { expandedSampleGroups.remove(group.id) } else { expandedSampleGroups.insert(group.id) }
                }
            } label: {
                HStack(spacing: KnockTokens.spacingS) {
                    Image(systemName: expanded ? "chevron.down" : "chevron.right")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundStyle(KnockTokens.textTertiary)
                    KnockText(group.title, role: .rowTitle, lineLimit: 1)
                    Spacer(minLength: KnockTokens.spacingS)
                    KnockText("\(group.count) 条", role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
                }
                .padding(.vertical, 6)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            if expanded {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    ForEach(Array(group.items.prefix(20).enumerated()), id: \.element.id) { index, sample in
                        sampleRow(sample)
                        if index < min(group.items.count, 20) - 1 { KnockDivider() }
                    }
                }
                .padding(.leading, KnockTokens.spacingL)
            }
        }
    }

    private func sampleRow(_ sample: PlfSampleRow) -> some View {
        HStack(alignment: .top, spacing: KnockTokens.spacingS) {
            VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                KnockText(sample.text, role: .caption, lineSpacing: 2, lineLimit: 2)
                HStack(spacing: KnockTokens.spacingXS) {
                    KnockBadge(text: Self.provenanceLabel(sample.provenance), variant: .neutral)
                    KnockBadge(text: Self.sceneLabel(sample.scene ?? ""), variant: .neutral)
                    Text(Self.timeText(sample.createdAt))
                        .font(.system(size: 10, design: .monospaced))
                        .foregroundStyle(KnockTokens.textTertiary)
                }
            }
            Spacer(minLength: KnockTokens.spacingS)
            Button {
                pendingDeleteSample = sample
                confirmDeleteSample = true
            } label: {
                Image(systemName: "trash")
                    .font(.system(size: 13, weight: .bold))
                    .foregroundStyle(KnockTokens.dangerBright)
                    .padding(KnockTokens.spacingXS)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("删除该样本")
        }
    }

    private func importPasted() {
        let text = pasteText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { sampleMessage = "请先粘贴内容。"; saveOK = false; return }
        let op = selectedOperatorId
        let scene = importScene
        bg({ bridge in bridge.importPasted(operatorId: op, text: text, scene: scene) }) { json in
            let r = Self.decode(PlfImportResult.self, json)
            sampleMessage = "新增 \(r?.inserted ?? 0) 条 · 重复 \(r?.skippedDuplicate ?? 0) · 拒绝 \(r?.rejected ?? 0)"
            saveOK = (r?.inserted ?? 0) > 0
            if (r?.inserted ?? 0) > 0 { pasteText = "" }
            SelfTestLog.add("plf-settings importPasted scene=\(scene.isEmpty ? "auto" : scene) json=\(json)")
            reloadProfile()
        }
    }

    private func importBuiltin() {
        bg({ bridge in bridge.importBuiltin() }) { json in
            let total = Self.decode(PlfBuiltinImportResult.self, json)?.totalInserted ?? 0
            sampleMessage = "内置样本导入完成：新增 \(total) 条。"
            saveOK = total > 0
            SelfTestLog.add("plf-settings importBuiltin json=\(json)")
            reloadProfile()
        }
    }

    private func importJson() {
        let text = jsonText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { sampleMessage = "请先粘贴 JSON。"; saveOK = false; return }
        bg({ bridge in bridge.importBuiltinFromJson(jsonText: text) }) { json in
            let total = Self.decode(PlfBuiltinImportResult.self, json)?.totalInserted ?? 0
            sampleMessage = "JSON 批量导入完成：新增 \(total) 条。"
            saveOK = total > 0
            if total > 0 { jsonText = "" }
            SelfTestLog.add("plf-settings importBuiltinFromJson inserted=\(total)")
            reloadProfile()
        }
    }

    private func deleteSample(_ sample: PlfSampleRow) {
        let op = selectedOperatorId
        bg({ bridge in bridge.deleteSample(operatorId: op, sampleId: sample.id) }) { json in
            let ok = Self.decode(PlfDeleteResult.self, json)?.ok ?? false
            sampleMessage = ok ? "已删除并重建画像。" : "删除失败。"
            saveOK = ok
            SelfTestLog.add("plf-settings deleteSample id=\(sample.id) json=\(json)")
            reloadProfile()
        }
    }

    // MARK: - 特征浏览

    private var categoryFilters: [(String, String)] {
        [("all", "全部"), ("lexical", "词汇"), ("syntactic", "句法"), ("orthographic", "标点"), ("pragmatic", "语用"), ("emotional", "情绪"), ("discourse", "篇章"), ("negative", "负面")]
    }

    private var featuresGroup: some View {
        SettingsKnockGroup("特征浏览", systemImage: "list.bullet.rectangle") {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: KnockTokens.spacingXS) {
                        ForEach(categoryFilters.indices, id: \.self) { i in
                            chip(categoryFilters[i].1, selected: categoryFilter == categoryFilters[i].0) {
                                categoryFilter = categoryFilters[i].0
                                reloadProfile()
                            }
                        }
                    }
                    .padding(.vertical, 2)
                }

                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: KnockTokens.spacingXS) {
                        chip("全部情境", selected: contextFilter.isEmpty) {
                            contextFilter = ""
                            reloadProfile()
                        }
                        ForEach(contexts.keys.sorted(), id: \.self) { key in
                            chip(Self.contextLabel(key), selected: contextFilter == key) {
                                contextFilter = key
                                reloadProfile()
                            }
                        }
                    }
                    .padding(.vertical, 2)
                }

                KnockPanel {
                    if features.isEmpty {
                        KnockText(loadingProfile ? "读取中…" : "没有符合筛选的特征。", role: .caption, color: KnockTokens.textSecondary)
                    } else {
                        VStack(alignment: .leading, spacing: 0) {
                            ForEach(Array(features.enumerated()), id: \.element.key) { index, feature in
                                featureRow(feature)
                                if index < features.count - 1 { KnockDivider() }
                            }
                        }
                    }
                }
            }
        }
    }

    private func featureRow(_ feature: PlfFeatureRow) -> some View {
        let isExpanded = expandedKeys.contains(feature.key)
        return VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
            Button {
                toggleEvidence(feature)
            } label: {
                HStack(spacing: KnockTokens.spacingS) {
                    Circle().fill(statusColor(feature.status)).frame(width: 8, height: 8)
                    KnockText(feature.name, role: .caption, lineLimit: 1)
                    Spacer(minLength: KnockTokens.spacingS)
                    KnockText("\(Int((feature.confidence * 100).rounded()))%", role: .mono, color: KnockTokens.textSecondary, lineLimit: 1)
                    Image(systemName: isExpanded ? "chevron.up" : "chevron.down")
                        .font(.system(size: 10, weight: .bold)).foregroundStyle(KnockTokens.textTertiary)
                }
                .padding(.vertical, 7)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            if isExpanded {
                VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                    HStack(spacing: KnockTokens.spacingS) {
                        KnockText(Self.categoryLabel(feature.category), role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
                        KnockText("样本 \(feature.sampleCount) · 命中 \(feature.occurrenceCount)", role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
                        Spacer(minLength: KnockTokens.spacingS)
                        Button {
                            requestToggleReject(feature)
                        } label: {
                            KnockText(feature.status == "rejected" ? "恢复该特征" : "否定该特征", role: .caption, color: KnockTokens.dangerBright)
                        }
                        .buttonStyle(.plain)
                    }
                    if let rows = evidence[feature.key], !rows.isEmpty {
                        ForEach(rows) { e in
                            HStack(alignment: .top, spacing: KnockTokens.spacingXS) {
                                Image(systemName: "quote.opening").font(.system(size: 9, weight: .bold)).foregroundStyle(KnockTokens.electric)
                                VStack(alignment: .leading, spacing: 1) {
                                    KnockText(e.excerpt, role: .caption, color: KnockTokens.textPrimary, lineSpacing: 2, lineLimit: 2)
                                    KnockText("\(Self.contextLabel(e.contextTag)) · \(Self.timeText(e.observedAt))", role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
                                }
                            }
                        }
                    } else {
                        KnockText("暂无证据片段。", role: .caption, color: KnockTokens.textSecondary)
                    }
                }
                .padding(KnockTokens.spacingS)
                .background(RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous).fill(KnockTokens.panelInset))
            }
        }
        .padding(.vertical, 2)
    }

    private func statusColor(_ status: String) -> Color {
        switch status {
        case "stable": return KnockTokens.electric
        case "trend": return KnockTokens.chatBlue
        case "rejected": return KnockTokens.dangerBright
        default: return KnockTokens.textTertiary
        }
    }

    private func chip(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            KnockText(title, role: .caption, color: selected ? KnockTokens.onElectric : KnockTokens.textPrimary, lineLimit: 1)
                .padding(.horizontal, KnockTokens.spacingM)
                .padding(.vertical, 6)
                .background(Capsule(style: .continuous).fill(selected ? KnockTokens.electric : KnockTokens.row))
                .overlay(Capsule(style: .continuous).strokeBorder(selected ? KnockTokens.electricRing : KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
        }
        .buttonStyle(.plain)
    }

    private func toggleEvidence(_ feature: PlfFeatureRow) {
        if expandedKeys.contains(feature.key) {
            expandedKeys.remove(feature.key)
            return
        }
        expandedKeys.insert(feature.key)
        guard evidence[feature.key] == nil else { return }
        let op = selectedOperatorId
        bg({ bridge in bridge.evidenceJson(operatorId: op, featureKey: feature.key) }) { json in
            evidence[feature.key] = Self.decode([PlfEvidenceRow].self, json) ?? []
        }
    }

    /// 否定=破坏性（需确认）；恢复=安全（直接执行）。
    private func requestToggleReject(_ feature: PlfFeatureRow) {
        if feature.status == "rejected" {
            let op = selectedOperatorId
            bg({ bridge in bridge.unrejectFeature(operatorId: op, featureKey: feature.key) }) { _ in
                SelfTestLog.add("plf-settings unreject \(feature.key)")
                reloadProfile()
            }
        } else {
            pendingRejectFeature = feature
            confirmReject = true
        }
    }

    private func performReject(_ feature: PlfFeatureRow) {
        let op = selectedOperatorId
        bg({ bridge in bridge.rejectFeature(operatorId: op, featureKey: feature.key) }) { _ in
            SelfTestLog.add("plf-settings reject \(feature.key)")
            reloadProfile()
        }
    }

    // MARK: - 负面偏好（折叠内置清单 + 自定义 chips）

    private let builtinNegatives: [String] = [
        "强行包袱：为抖机灵硬凑笑点",
        "三段式段子：空格断三截，每截都在「安排」",
        "无依据细节/数字：凭空出现次数、金额、时间",
        "虚构人物关系：凭空称呼（长官/老板/亲爱的…）",
        "过度解释：一句日常硬加因果和背景",
        "过度修饰：堆比喻、堆形容词",
        "强行正能量：把丧事说成鸡汤",
        "人生感悟结尾：总结人生大道理",
        "网络流行语堆积：一条里塞多个梗",
    ]

    private var negativesGroup: some View {
        SettingsKnockGroup("负面偏好", systemImage: "hand.raised") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    if explicitNegatives.isEmpty {
                        KnockText("暂无自定义负面短语。", role: .caption, color: KnockTokens.textSecondary)
                    } else {
                        HStack {
                            KnockText("自定义 \(explicitNegatives.count) 条", role: .captionStrong)
                            Spacer(minLength: KnockTokens.spacingS)
                            Button {
                                confirmClearNegatives = true
                            } label: {
                                KnockText("清空自定义", role: .caption, color: KnockTokens.dangerBright)
                            }
                            .buttonStyle(.plain)
                        }
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: KnockTokens.spacingXS) {
                                ForEach(explicitNegatives) { item in
                                    HStack(spacing: 4) {
                                        KnockText(item.term, role: .caption, lineLimit: 1)
                                        Button {
                                            pendingRemoveNegative = item.term
                                            confirmRemoveNegative = true
                                        } label: {
                                            Image(systemName: "xmark.circle.fill")
                                                .font(.system(size: 13, weight: .bold))
                                                .foregroundStyle(KnockTokens.dangerBright)
                                        }
                                        .buttonStyle(.plain)
                                        .accessibilityLabel("移除 \(item.term)")
                                    }
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 5)
                                    .background(Capsule(style: .continuous).fill(KnockTokens.row))
                                    .overlay(Capsule(style: .continuous).strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
                                }
                            }
                        }
                    }

                    HStack(spacing: KnockTokens.spacingS) {
                        KnockTextField(text: $negativeInput, placeholder: "输入想避免的短语，可逗号分隔")
                        Button { addNegative() } label: { pillLabel("添加") }
                            .buttonStyle(.plain)
                    }

                    KnockDivider()

                    Button {
                        withAnimation { showBuiltinNegatives.toggle() }
                    } label: {
                        HStack(spacing: KnockTokens.spacingXS) {
                            Image(systemName: showBuiltinNegatives ? "chevron.up" : "chevron.down")
                                .font(.system(size: 11, weight: .bold)).foregroundStyle(KnockTokens.textTertiary)
                            KnockText("内置负面清单（9 项）", role: .caption)
                            Spacer(minLength: 0)
                        }
                    }
                    .buttonStyle(.plain)

                    if showBuiltinNegatives {
                        VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                            ForEach(builtinNegatives, id: \.self) { item in
                                SettingsKnockBullet(item)
                            }
                        }
                    }
                }
            }
        }
    }

    private func addNegative() {
        let text = negativeInput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        let op = selectedOperatorId
        bg({ bridge in bridge.addNegative(operatorId: op, phrase: text) }) { json in
            sampleMessage = "已添加负面偏好。"
            saveOK = true
            negativeInput = ""
            SelfTestLog.add("plf-settings addNegative json=\(json)")
            reloadProfile()
        }
    }

    private func removeNegative(_ term: String) {
        let op = selectedOperatorId
        bg({ bridge in bridge.removeNegative(operatorId: op, phrase: term) }) { json in
            SelfTestLog.add("plf-settings removeNegative term=\(term) json=\(json)")
            reloadProfile()
        }
    }

    private func clearNegatives() {
        let op = selectedOperatorId
        let terms = explicitNegatives.map { $0.term }
        guard !terms.isEmpty else { return }
        bg({ bridge in terms.map { bridge.removeNegative(operatorId: op, phrase: $0) } }) { _ in
            SelfTestLog.add("plf-settings clearNegatives count=\(terms.count)")
            reloadProfile()
        }
    }

    // MARK: - 维护（底部，全部带确认）

    private var maintenanceGroup: some View {
        SettingsKnockGroup("维护", systemImage: "wrench.and.screwdriver") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    KnockText("重置初值在下方", role: .caption, color: KnockTokens.electric, lineLimit: 1)
                    KnockText("以下操作会重建或清空该角色的画像；样本本身不受影响。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)

                    maintenanceButton("按人设自动初始化", subtitle: "按人设写入保守初值，不覆盖手动校准", systemImage: "wand.and.stars") {
                        confirmAutoInit = true
                    }
                    KnockDivider()
                    maintenanceButton("重建画像", subtitle: "按现有样本重算特征与证据", systemImage: "arrow.triangle.2.circlepath") {
                        confirmRebuild = true
                    }
                    KnockDivider()
                    maintenanceButton("重置初值（破坏性）", subtitle: "清掉自动初值与统计画像，样本保留", systemImage: "trash", destructive: true) {
                        confirmReset = true
                    }

                    if !coldStartMessage.isEmpty {
                        SettingsKnockStatusBanner(kind: saveOK ? .success : .failure, title: coldStartMessage)
                    }

                    KnockDivider()

                    Button {
                        withAnimation { coldStartExpanded.toggle() }
                        if coldStartExpanded { loadColdStartSpec() }
                    } label: {
                        HStack(spacing: KnockTokens.spacingXS) {
                            Image(systemName: coldStartExpanded ? "chevron.up" : "chevron.down")
                                .font(.system(size: 11, weight: .bold)).foregroundStyle(KnockTokens.textTertiary)
                            KnockText("手动校准（可选，8 题）", role: .caption)
                            Spacer(minLength: 0)
                        }
                    }
                    .buttonStyle(.plain)

                    if coldStartExpanded { coldStartForm }
                }
            }
        }
    }

    private func maintenanceButton(_ title: String, subtitle: String, systemImage: String, destructive: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: KnockTokens.spacingM) {
                KnockRowGlyph(systemImage: systemImage, tint: destructive ? KnockTokens.dangerBright : KnockTokens.textPrimary, size: 30)
                VStack(alignment: .leading, spacing: 1) {
                    KnockText(title, role: .rowTitle, color: destructive ? KnockTokens.dangerBright : KnockTokens.textPrimary, lineLimit: 1)
                    KnockText(subtitle, role: .caption, color: KnockTokens.textTertiary, lineLimit: 2)
                }
                Spacer(minLength: KnockTokens.spacingS)
                Image(systemName: "chevron.right").font(.system(size: 12, weight: .bold)).foregroundStyle(KnockTokens.textTertiary)
            }
            .padding(.vertical, 4)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func runAutoInit(force: Bool) {
        let op = selectedOperatorId
        guard !op.isEmpty else { return }
        coldStartMessage = "正在初始化…"
        saveOK = true
        bg({ bridge in
            force ? bridge.autoColdStart(operatorId: op) : bridge.ensureColdStart(operatorId: op)
        }) { json in
            let wrote = Self.decode(PlfAutoInitResult.self, json)?.wrote ?? 0
            let skipped = Self.decode(PlfAutoInitResult.self, json)?.skipped ?? 0
            coldStartMessage = force
                ? "已重算初值：写入 \(wrote) 项，保留手动校准 \(skipped) 项。"
                : "已自动初始化：写入 \(wrote) 项，跳过 \(skipped) 项。"
            saveOK = true
            SelfTestLog.add("plf-settings autoInit force=\(force) wrote=\(wrote) skipped=\(skipped) json=\(json)")
            reloadProfile()
        }
    }

    private func loadColdStartSpec() {
        guard coldStartSpec == nil else { return }
        let op = selectedOperatorId
        bg({ bridge in
            (bridge.coldStartSpecJson(), bridge.personaInfer(operatorId: op))
        }) { result in
            let (json, _) = result
            coldStartSpec = Self.decode(PlfColdStartSpec.self, json)
            SelfTestLog.add("plf-settings coldStartSpec questions=\(coldStartSpec?.questions.count ?? 0)")
        }
    }

    private var coldStartForm: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingL) {
            KnockText("可选；填了会以「用户明确要求」写入稳定特征。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
            if let spec = coldStartSpec, !spec.questions.isEmpty {
                ForEach(spec.questions) { q in
                    VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                        KnockText(q.title, role: .captionStrong)
                        if let prompt = q.prompt, !prompt.isEmpty {
                            KnockText(prompt, role: .caption, color: KnockTokens.textSecondary, lineSpacing: 2)
                        }
                        FlowWrap(options: q.options.map(\.label), selected: q.options.first(where: { $0.value == coldStartAnswers[q.id] })?.label) { pickedLabel in
                            if let option = q.options.first(where: { $0.label == pickedLabel }) {
                                coldStartAnswers[q.id] = option.value
                            }
                        }
                    }
                }
                Button {
                    saveColdStartAnswers()
                } label: {
                    primaryLabel("保存手动校准", systemImage: "checkmark.circle.fill")
                }
                .buttonStyle(KnockPrimaryButtonStyle())
            } else {
                KnockText("问卷加载中…", role: .caption, color: KnockTokens.textSecondary)
            }
        }
    }

    private func saveColdStartAnswers() {
        let op = selectedOperatorId
        guard !op.isEmpty else { return }
        guard let data = try? JSONSerialization.data(withJSONObject: coldStartAnswers),
              let answersJson = String(data: data, encoding: .utf8) else { return }
        bg({ bridge in bridge.saveColdStart(operatorId: op, answersJson: answersJson) }) { json in
            let r = Self.decode(PlfColdStartSaveResult.self, json)
            coldStartMessage = (r?.ok ?? false)
                ? "手动校准已保存：写入 \(r?.saved ?? 0) 项。"
                : "保存失败：\(r?.error ?? "未知错误")"
            saveOK = r?.ok ?? false
            SelfTestLog.add("plf-settings saveColdStart answers=\(answersJson) json=\(json)")
            reloadProfile()
        }
    }

    // MARK: - 高级参数（默认折叠）

    private var advancedGroup: some View {
        SettingsKnockGroup("高级参数", systemImage: "slider.horizontal.3") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    Button {
                        withAnimation { showAdvanced.toggle() }
                    } label: {
                        HStack(spacing: KnockTokens.spacingXS) {
                            Image(systemName: showAdvanced ? "chevron.up" : "chevron.down")
                                .font(.system(size: 11, weight: .bold)).foregroundStyle(KnockTokens.textTertiary)
                            KnockText("阈值 / 衰减 / 上限 / 闸门", role: .caption)
                            Spacer(minLength: 0)
                        }
                    }
                    .buttonStyle(.plain)

                    KnockText("人话：阈值=达到几个样本才升级；衰减=旧证据的置信度随时间打折。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)

                    if showAdvanced {
                        SettingsKnockSliderRow(
                            title: "观察阈值",
                            valueText: "\(config.observeMin) 次",
                            value: intBinding(\.observeMin),
                            range: 1...5, step: 1,
                            hint: "低于该样本数只记「观察」。默认 2。"
                        )
                        SettingsKnockSliderRow(
                            title: "趋势阈值",
                            valueText: "\(config.trendMin) 次",
                            value: intBinding(\.trendMin),
                            range: 1...8, step: 1,
                            hint: "达到该样本数升「趋势」。默认 3。"
                        )
                        SettingsKnockSliderRow(
                            title: "稳定阈值",
                            valueText: "\(config.stableMin) 次",
                            value: intBinding(\.stableMin),
                            range: 1...10, step: 1,
                            hint: "达到且≥3 个独立样本升「稳定」。默认 5。"
                        )

                        KnockDivider()
                        KnockText("衰减档位", role: .captionStrong)
                        KnockSegmentedBar(
                            items: [
                                KnockSegmentItem(value: "30d", title: "30 天"),
                                KnockSegmentItem(value: "90d", title: "90 天"),
                                KnockSegmentItem(value: "off", title: "永久"),
                            ],
                            selection: Binding(
                                get: { config.decayMode },
                                set: { config.decayMode = $0; SelfTestLog.add("plf-settings decayMode=\($0)") }
                            ),
                            height: KnockTokens.segmentedSmallHeight,
                            showsIcons: false
                        )
                        KnockText("只降置信度，不删长期稳定特征。默认 90 天。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)

                        KnockDivider()
                        SettingsKnockSliderRow(
                            title: "每帖最大标志特征",
                            valueText: "\(config.maxSignatureFeatures) 个",
                            value: intBinding(\.maxSignatureFeatures),
                            range: 1...4, step: 1,
                            hint: "主动调用时最多带几个明显特征。默认 2。"
                        )
                        SettingsKnockSliderRow(
                            title: "情境特征上限",
                            valueText: "\(config.contextFeatureLimit) 个",
                            value: intBinding(\.contextFeatureLimit),
                            range: 1...8, step: 1,
                            hint: "单个情境最多检索几条。默认 4。"
                        )

                        KnockDivider()
                        SettingsKnockToggleRow(
                            title: "必要性闸门",
                            detail: "无内容可表达时，允许不生成或只生成极短表达。",
                            isOn: configBinding(\.necessityGateEnabled)
                        )
                    }
                }
            }
        }
    }

    private func intBinding(_ keyPath: WritableKeyPath<PlfConfigModel, Int>) -> Binding<Double> {
        Binding(
            get: { Double(config[keyPath: keyPath]) },
            set: { raw in
                let v = Int(raw.rounded())
                guard v != config[keyPath: keyPath] else { return }
                config[keyPath: keyPath] = v
            }
        )
    }

    // MARK: - 保存（页面底部固定）

    private var saveGroup: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            Button { saveConfig() } label: {
                primaryLabel("保存并重载画像服务", systemImage: "checkmark.circle.fill")
            }
            .buttonStyle(KnockPrimaryButtonStyle())

            if !saveMessage.isEmpty {
                SettingsKnockStatusBanner(kind: saveOK ? .success : .failure, title: saveMessage)
            }
        }
    }

    private func saveConfig() {
        var dict: [String: Any] = [
            "enabled": config.enabled,
            "surfacePrivate": config.surfacePrivate,
            "surfaceGroup": config.surfaceGroup,
            "surfaceMoment": config.surfaceMoment,
            "surfaceProactive": config.surfaceProactive,
            "observeMin": config.observeMin,
            "trendMin": config.trendMin,
            "stableMin": config.stableMin,
            "decayMode": config.decayMode,
            "maxSignatureFeatures": config.maxSignatureFeatures,
            "contextFeatureLimit": config.contextFeatureLimit,
            "necessityGateEnabled": config.necessityGateEnabled,
        ]
        if let halfLife = config.decayHalfLifeDays { dict["decayHalfLifeDays"] = halfLife }
        guard let data = try? JSONSerialization.data(withJSONObject: dict),
              let json = String(data: data, encoding: .utf8) else { return }
        bg({ bridge in bridge.saveConfig(jsonText: json) }) { ok in
            saveOK = ok
            saveMessage = ok ? "已保存，画像服务已重载。" : "保存失败，请重试。"
            SelfTestLog.add("plf-settings saveConfig ok=\(ok) json=\(json)")
            reloadConfig()
        }
    }

    private func rebuild() {
        let op = selectedOperatorId
        bg({ bridge in bridge.rebuild(operatorId: op) }) { json in
            if let r = Self.decode(PlfRebuildResult.self, json) {
                saveMessage = "重建完成：样本 \(r.sampleCount) · 特征 \(r.featureCount) · 稳定 \(r.stableCount)"
                saveOK = true
            } else {
                saveMessage = "重建失败。"
                saveOK = false
            }
            SelfTestLog.add("plf-settings rebuild json=\(json)")
            reloadProfile()
        }
    }

    private var footerGroup: some View {
        KnockText(
            "个人语言指纹在本机用规则/统计计算，不调用模型；关闭总开关后生成时逐字节不注入。",
            role: .caption,
            color: KnockTokens.textTertiary,
            lineSpacing: 2
        )
        .padding(.horizontal, KnockTokens.spacingXS)
    }

    // MARK: - 小控件

    private func pillLabel(_ title: String) -> some View {
        KnockText(title, role: .caption, color: KnockTokens.onElectric, lineLimit: 1)
            .padding(.horizontal, KnockTokens.spacingM)
            .padding(.vertical, 8)
            .background(Capsule(style: .continuous).fill(KnockTokens.electric))
    }

    private func primaryLabel(_ title: String, systemImage: String) -> some View {
        HStack(spacing: KnockTokens.spacingS) {
            Image(systemName: systemImage).font(.system(size: 14, weight: .heavy))
            KnockText(title, role: .rowTitle, color: KnockTokens.onElectric, lineLimit: 1)
        }
        .frame(maxWidth: .infinity)
    }

    private func smallButton(_ title: String, _ systemImage: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 6) {
                Image(systemName: systemImage).font(.system(size: 12, weight: .heavy))
                KnockText(title, role: .caption, color: KnockTokens.textPrimary, lineLimit: 1)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 8)
            .background(Capsule(style: .continuous).fill(KnockTokens.row))
            .overlay(Capsule(style: .continuous).strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
        }
        .buttonStyle(.plain)
    }

    // MARK: - 文案映射

    static func categoryLabel(_ key: String) -> String {
        switch key {
        case "lexical": return "词汇"
        case "syntactic": return "句法"
        case "orthographic": return "标点"
        case "pragmatic": return "语用"
        case "emotional": return "情绪"
        case "discourse": return "篇章"
        case "negative": return "负面"
        default: return key
        }
    }

    static func contextLabel(_ key: String) -> String {
        if key.hasPrefix("scene:") { return sceneLabel(String(key.dropFirst("scene:".count))) }
        switch key {
        case "daily_life": return "日常"
        case "food": return "饮食"
        case "exercise": return "训练"
        case "hobby": return "兴趣"
        case "social": return "社交"
        case "complaint": return "吐槽"
        case "emotional": return "情绪"
        case "achievement": return "成就"
        case "observation": return "观察"
        case "storytelling": return "叙事"
        case "daily_record": return "记录"
        default: return key
        }
    }

    static func sceneLabel(_ key: String) -> String {
        if key.isEmpty { return "自动判定" }
        switch key {
        case "daily": return "日常"
        case "social": return "社交"
        case "story": return "剧情"
        case "combat": return "战斗"
        case "emotional": return "情绪"
        case "unknown": return "未知"
        default: return key
        }
    }

    static func provenanceLabel(_ value: String) -> String {
        switch value {
        case "builtin": return "内置"
        case "user_confirmed": return "已确认"
        case "persona_material": return "人设"
        case "ai_unconfirmed": return "AI未确认"
        case "user_import": return "粘贴"
        default: return value
        }
    }

    static func timeText(_ ms: Int64) -> String {
        guard ms > 0 else { return "" }
        let seconds = ms > 10_000_000_000 ? Double(ms) / 1000 : Double(ms)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.dateFormat = "M/d HH:mm"
        return formatter.string(from: Date(timeIntervalSince1970: seconds))
    }
}

// MARK: - 局部控件

/// 多行文本框：面板底 + 1.5pt 描边（与 SettingsKnockField 同语言，支持多行）。
private struct PlfTextArea: View {
    @Binding var text: String
    var placeholder: String
    var minHeight: CGFloat = 88

    var body: some View {
        ZStack(alignment: .topLeading) {
            if text.isEmpty {
                Text(placeholder)
                    .font(.system(size: 13, weight: .regular, design: .monospaced))
                    .foregroundStyle(KnockTokens.textTertiary)
                    .padding(.horizontal, KnockTokens.spacingM)
                    .padding(.vertical, KnockTokens.spacingS)
            }
            TextEditor(text: $text)
                .font(.system(size: 13, weight: .regular, design: .monospaced))
                .foregroundStyle(KnockTokens.textPrimary)
                .scrollContentBackground(.hidden)
                .tint(KnockTokens.electric)
                .padding(.horizontal, KnockTokens.spacingS)
                .padding(.vertical, KnockTokens.spacingXS)
        }
        .frame(minHeight: minHeight)
        .background(RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous).fill(KnockTokens.row))
        .overlay(RoundedRectangle(cornerRadius: KnockTokens.panelRadiusSmall, style: .continuous).strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
    }
}

/// 单行输入框。
private struct KnockTextField: View {
    @Binding var text: String
    var placeholder: String

    var body: some View {
        TextField(placeholder, text: $text)
            .font(.system(size: 13, weight: .regular, design: .monospaced))
            .foregroundStyle(KnockTokens.textPrimary)
            .tint(KnockTokens.electric)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .padding(.horizontal, KnockTokens.spacingM)
            .frame(minHeight: KnockTokens.searchHeight)
            .background(Capsule(style: .continuous).fill(KnockTokens.row))
            .overlay(Capsule(style: .continuous).strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
    }
}

/// 带操作按钮的行（导入内置样本等）。
private struct NoiseRow: View {
    var title: String
    var subtitle: String
    var systemImage: String
    var action: () -> Void
    var actionTitle: String

    var body: some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockRowGlyph(systemImage: systemImage, tint: KnockTokens.textPrimary, size: 30)
            VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                KnockText(title, role: .rowTitle, lineLimit: 1)
                KnockText(subtitle, role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
            }
            Spacer(minLength: KnockTokens.spacingS)
            Button(action: action) {
                KnockText(actionTitle, role: .caption, color: KnockTokens.onElectric, lineLimit: 1)
                    .padding(.horizontal, KnockTokens.spacingM)
                    .padding(.vertical, 6)
                    .background(Capsule(style: .continuous).fill(KnockTokens.electric))
            }
            .buttonStyle(.plain)
        }
    }
}

/// 选项竖排（冷启动问卷用）：点击选择。
private struct FlowWrap: View {
    var options: [String]
    var selected: String?
    var onPick: (String) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
            ForEach(options, id: \.self) { option in
                let isSelected = selected == option
                Button { onPick(option) } label: {
                    HStack(spacing: KnockTokens.spacingS) {
                        Image(systemName: isSelected ? "largecircle.fill.circle" : "circle")
                            .font(.system(size: 14, weight: .bold))
                            .foregroundStyle(isSelected ? KnockTokens.electric : KnockTokens.textTertiary)
                        KnockText(option, role: .caption, color: KnockTokens.textPrimary, lineLimit: 1)
                        Spacer(minLength: 0)
                    }
                }
                .buttonStyle(.plain)
            }
        }
    }
}

// MARK: - JSON 模型

private struct PlfSampleGroup: Identifiable {
    let id: String
    let title: String
    let items: [PlfSampleRow]
    var count: Int { items.count }
}

private struct PlfRole: Identifiable, Hashable {
    let id: String
    let name: String
}

private struct PlfExplicitNegative: Identifiable {
    let key: String
    let term: String
    let name: String
    var id: String { key }
}

private struct PlfConfigModel: Codable {
    var enabled: Bool = true
    var surfacePrivate: Bool = true
    var surfaceGroup: Bool = true
    var surfaceMoment: Bool = true
    var surfaceProactive: Bool = true
    var observeMin: Int = 2
    var trendMin: Int = 3
    var stableMin: Int = 5
    var decayMode: String = "90d"
    var decayHalfLifeDays: Int? = nil
    var maxSignatureFeatures: Int = 2
    var contextFeatureLimit: Int = 4
    var necessityGateEnabled: Bool = true

    static let `default` = PlfConfigModel()
}

private struct PlfOverview: Codable {
    var ownerId: String?
    var samples: Int?
    var features: Int?
    var stable: Int?
    var trend: Int?
    var observed: Int?
    var rejected: Int?
    var evidence: Int?
    var explicitNegatives: Int?
    var latestObservedAt: Int64?
}

private struct PlfSummary: Codable {
    var categories: [String: Int]?
    var contexts: [String: Int]?
    var scenes: [String: Int]?
}

private struct PlfSampleRow: Codable, Identifiable {
    var id: Int64
    var text: String
    var provenance: String
    var confirmed: Bool
    var createdAt: Int64
    var contexts: [String]
    var scene: String?
}

private struct PlfFeatureRow: Codable, Identifiable {
    var key: String
    var category: String
    var name: String
    var value: Double
    var count: Int
    var samples: Int
    var occurrenceCount: Int
    var sampleCount: Int
    var origin: String
    var confidence: Double
    var status: String
    var lastObservedAt: Int64
    var contexts: [String]

    var id: String { key }
}

private struct PlfEvidenceRow: Codable, Identifiable {
    var featureKey: String
    var sampleId: Int64
    var excerpt: String
    var contextTag: String
    var observedAt: Int64

    var id: String { "\(featureKey)-\(sampleId)-\(observedAt)" }
}

private struct PlfImportResult: Codable {
    var operatorId: String?
    var inserted: Int?
    var skippedDuplicate: Int?
    var rejected: Int?
    var reasons: [String]?
}

private struct PlfBuiltinImportResult: Codable {
    var totalInserted: Int?
}

private struct PlfDeleteResult: Codable {
    var ok: Bool?
    var sampleCount: Int?
    var featureCount: Int?
    var stableCount: Int?
}

private struct PlfRebuildResult: Codable {
    var sampleCount: Int?
    var featureCount: Int?
    var stableCount: Int?
}

private struct PlfAutoInitResult: Codable {
    var ok: Bool?
    var wrote: Int?
    var skipped: Int?
    var traits: [String]?
    var keys: [String]?
}

private struct PlfColdStartSaveResult: Codable {
    var ok: Bool?
    var saved: Int?
    var removed: Int?
    var autoFilled: Int?
    var keys: [String]?
    var error: String?
}

private struct PlfColdStartSpec: Codable {
    var version: Int?
    var optional: Bool?
    var note: String?
    var questions: [PlfQuestion]
}

private struct PlfQuestion: Codable, Identifiable {
    var id: String
    var title: String
    var prompt: String?
    var multiSelect: Bool?
    var options: [PlfOption]
}

private struct PlfOption: Codable, Identifiable {
    var value: String
    var label: String
    var hint: String?
    var featureKey: String?
    var name: String?

    var id: String { value }
}
