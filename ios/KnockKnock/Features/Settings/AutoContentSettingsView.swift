//
//  AutoContentSettingsView.swift
//  H4-B1：设置 → 高级设置 → 自动内容（父页，0.6.0）。
//
//  对齐参考仓库 `ui/settings/DailyContentSettingsScreen.kt` 的结构与文案语义，改成绝区零口径：
//  - 总开关 `auto_ai_enabled`（shared 默认开）；
//  - 每日固定动态：开关 `daily_auto_moment_enabled` + 每角色每日条数 `daily_moment_target`（1–3）；
//  - 主动私聊：开关 `idle_proactive_chat_enabled` + 参与概率 `daily_proactive_chance` +
//    每日上限 `daily_proactive_max` + 同角色上限 `proactive_per_operator_daily_max` +
//    补一句概率 `proactive_followup_chance` + 距上次互动静默 `proactive_min_gap_minutes` +
//    用户发言后静默 `proactive_quiet_after_user_minutes`；
//  - 免打扰：`quiet_hours_enabled` / `quiet_hours_start` / `quiet_hours_end`；
//  - 子页入口「计划诊断」；保存后 `AutomationBridge.rebuildPlan(nowMs)` 让当天计划立即重排。
//
//  视觉：沿用敲敲令牌（SettingsKnockGroup / SettingsKnockToggleRow / SettingsKnockSliderRow / Knock*）。
//  线程：设置读写走 NSUserDefaults（同步轻量）；`rebuildPlan` 由 shared 在后台协程执行，不阻塞 UI。
//
//  截图钩子：`--automation-settings`（见 SettingsView，#if DEBUG）。
//

import SwiftUI

struct AutoContentSettingsView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @EnvironmentObject private var router: AppRouter
    @Environment(\.dismiss) private var dismiss

    // 总开关
    @State private var autoEnabled = true
    @State private var independentLifeEnabled = false
    // 每日固定动态
    @State private var dailyMomentEnabled = true
    @State private var dailyMomentTarget = 1
    // 主动私聊
    @State private var proactiveEnabled = false
    @State private var earlyDrafts = false
    @State private var proactiveChance = 100
    @State private var dailyProactiveMax = 8
    @State private var perOperatorMax = 2
    @State private var followUpChance = 15
    @State private var minGapMinutes = 45
    @State private var quietAfterUserMinutes = 15
    // 免打扰
    @State private var quietHoursEnabled = false
    @State private var quietStart = 1
    @State private var quietEnd = 9

    // 分发对象（仅指定代理人）
    @State private var targetMode: String = "all"          // all / selected
    @State private var targetIds: Set<String> = []
    @State private var knownRoles: [(id: String, name: String)] = []
    @State private var targetSearch: String = ""
    @State private var targetPickerPresented = false
    // 每日固定动态的分发对象（与主动私聊独立）
    @State private var momentTargetMode: String = "all"
    @State private var momentTargetIds: Set<String> = []
    @State private var momentTargetPickerPresented = false
    // 文风（动态 A 随手一记 / B 小情绪吐槽 / C 生活片段；主动消息 A 随口一句 / B 分享当下 / C 半句关心）
    @State private var momentStyle: String = "A"
    @State private var proactiveStyle: String = "A"
    @State private var loaded = false
    @State private var saveMessage = ""
    @State private var saveOK = false
    @State private var scrollOffset: CGFloat = 0

    // shared `SettingsRepository` 键（与 Android / 备份同键，不新建）
    private enum Keys {
        static let auto = "auto_ai_enabled"
        static let independentLife = "independent_life_enabled"
        static let dailyMomentEnabled = "daily_auto_moment_enabled"
        static let dailyMomentTarget = "daily_moment_target"
        static let earlyDrafts = "proactive_prepare_early"
        static let proactiveEnabled = "idle_proactive_chat_enabled"
        static let proactiveChance = "daily_proactive_chance"
        static let dailyProactiveMax = "daily_proactive_max"
        static let perOperatorMax = "proactive_per_operator_daily_max"
        static let followUpChance = "proactive_followup_chance"
        static let minGapMinutes = "proactive_min_gap_minutes"
        static let quietAfterUserMinutes = "proactive_quiet_after_user_minutes"
        static let quietHoursEnabled = "quiet_hours_enabled"
        static let quietStart = "quiet_hours_start"
        static let quietEnd = "quiet_hours_end"
    }

    var body: some View {
        ZStack {
            AmbientBackground(parallax: scrollOffset, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "自动内容", showsBack: true, onBack: { dismiss() })

                ScrollViewReader { proxy in
                ScrollView {
                    VStack(spacing: KnockTokens.spacingXL) {
                        introGroup
                        masterGroup
                        independentLifeGroup
                        dailyMomentGroup
                        proactiveGroup
                        targetGroup.id("target-group")
                        styleGroup
                        quietHoursGroup
                        diagnosticsGroup
                        saveGroup
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingM)
                    .padding(.bottom, KnockTokens.spacingXXL)
                }
                .scrollIndicators(.hidden)
                .settingsKnockScrollEdgeHidden()
                .task {
                    // 截图/验收钩子：滚动到「分发对象」分组（仅启动参数）
                    if ProcessInfo.processInfo.arguments.contains("--automation-target") {
                        try? await Task.sleep(nanoseconds: 900_000_000)
                        withAnimation(.none) { proxy.scrollTo("target-group", anchor: .top) }
                        SelfTestLog.add("automation target group scrolled")
                    }
                }
                .onScrollGeometryChange(for: CGFloat.self) { geometry in
                    geometry.contentOffset.y
                } action: { _, newValue in
                    scrollOffset = newValue
                }
                }
            }
        }
        .navigationTitle("自动内容")
        .settingsKnockNavigationChrome()
        .task { reload() }
        // 取样钩子：`--auto-sample-gen` 用 3 种文风 × 2 位角色生成动态/主动消息样例（不落库，只打日志）
        .task {
            guard ProcessInfo.processInfo.arguments.contains("--auto-sample-gen") else { return }
            try? await Task.sleep(nanoseconds: 1_200_000_000)
            let ops = [("zzz001", "赛维里安"), ("zzz012", "希希芙")]
            // B 文风 × 三种长度档位（展示长尾分布）
            for bucket in ["fragment", "slice", "rant"] {
                for (opId, opName) in ops {
                    environment.bridge.momentsBridge.generateMomentSample(operatorId: opId, styleKey: "B", bucketKey: bucket) { text in
                        SelfTestLog.add("[SAMPLE-MO] style=B bucket=\(bucket) op=\(opName) text=\(text ?? "nil")")
                    }
                    try? await Task.sleep(nanoseconds: 1_600_000_000)
                }
            }
            // A / C 各一条（长度按概率）
            for style in ["A", "C"] {
                for (opId, opName) in ops {
                    environment.bridge.momentsBridge.generateMomentSample(operatorId: opId, styleKey: style, bucketKey: "") { text in
                        SelfTestLog.add("[SAMPLE-MO] style=\(style) bucket=auto op=\(opName) text=\(text ?? "nil")")
                    }
                    try? await Task.sleep(nanoseconds: 1_600_000_000)
                }
            }
            SelfTestLog.add("[SAMPLE] done")
        }
        .sheet(isPresented: $targetPickerPresented) {
            AutoContentTargetPickerView(roles: knownRoles, selectedIds: $targetIds)
                .presentationDetents([.large])
        }
        .sheet(isPresented: $momentTargetPickerPresented) {
            AutoContentTargetPickerView(roles: knownRoles, selectedIds: $momentTargetIds)
                .presentationDetents([.large])
        }
    }

    // MARK: - 数据

    private func reload() {
        autoEnabled = environment.bridge.getBoolSetting(key: Keys.auto, default: true)
        independentLifeEnabled = environment.bridge.getBoolSetting(key: Keys.independentLife, default: false)
        dailyMomentEnabled = environment.bridge.getBoolSetting(key: Keys.dailyMomentEnabled, default: true)
        dailyMomentTarget = environment.bridge.getIntSetting(key: Keys.dailyMomentTarget, default: 1)
        earlyDrafts = environment.bridge.getBoolSetting(key: Keys.earlyDrafts, default: false)
        proactiveEnabled = environment.bridge.getBoolSetting(key: Keys.proactiveEnabled, default: false)
        proactiveChance = environment.bridge.getIntSetting(key: Keys.proactiveChance, default: 100)
        dailyProactiveMax = environment.bridge.getIntSetting(key: Keys.dailyProactiveMax, default: 8)
        perOperatorMax = environment.bridge.getIntSetting(key: Keys.perOperatorMax, default: 2)
        followUpChance = environment.bridge.getIntSetting(key: Keys.followUpChance, default: 15)
        minGapMinutes = environment.bridge.getIntSetting(key: Keys.minGapMinutes, default: 45)
        quietAfterUserMinutes = environment.bridge.getIntSetting(key: Keys.quietAfterUserMinutes, default: 15)
        quietHoursEnabled = environment.bridge.getBoolSetting(key: Keys.quietHoursEnabled, default: false)
        quietStart = environment.bridge.getIntSetting(key: Keys.quietStart, default: 1)
        quietEnd = environment.bridge.getIntSetting(key: Keys.quietEnd, default: 9)
        loaded = true
        targetMode = environment.bridge.automationBridge.targetMode()
        let csv = environment.bridge.automationBridge.targetOperatorsCsv()
        targetIds = Set(csv.split(separator: ",").map { String($0).trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty })
        momentStyle = environment.bridge.automationBridge.momentStyle()
        proactiveStyle = environment.bridge.automationBridge.proactiveStyle()
        momentTargetMode = environment.bridge.automationBridge.momentTargetMode()
        let momentCsv = environment.bridge.automationBridge.momentTargetOperatorsCsv()
        momentTargetIds = Set(momentCsv.split(separator: ",").map { String($0).trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty })
        // 截图钩子（读取之后覆盖，确保生效）：强制进入「仅指定代理人」态，便于验收勾选列表
        if ProcessInfo.processInfo.arguments.contains("--automation-target-selected") {
            targetMode = "selected"
        }

        Task { @MainActor in
            if case .success(let roles) = await environment.bridge.loadRoles() {
                knownRoles = roles.map { (id: $0.id, name: $0.name) }.sorted { $0.name < $1.name }
            }
        }
        SelfTestLog.add(
            "automation-settings load auto=\(autoEnabled) moment=\(dailyMomentEnabled)/\(dailyMomentTarget) proactive=\(proactiveEnabled) chance=\(proactiveChance) max=\(dailyProactiveMax)/\(perOperatorMax) follow=\(followUpChance) gap=\(minGapMinutes) quietAfterUser=\(quietAfterUserMinutes) quietHours=\(quietHoursEnabled) \(quietStart)-\(quietEnd)"
        )
    }

    private func save() {
        // 逐项落盘（与各控件即时写入一致，这里再兜一次，防止极端情况下遗漏）。
        environment.bridge.putBoolSetting(key: Keys.auto, value: autoEnabled)
        environment.bridge.putBoolSetting(key: Keys.independentLife, value: independentLifeEnabled)
        environment.bridge.putBoolSetting(key: Keys.dailyMomentEnabled, value: dailyMomentEnabled)
        environment.bridge.putIntSetting(key: Keys.dailyMomentTarget, value: dailyMomentTarget)
        environment.bridge.putBoolSetting(key: Keys.earlyDrafts, value: earlyDrafts)
        environment.bridge.putBoolSetting(key: Keys.proactiveEnabled, value: proactiveEnabled)
        environment.bridge.putIntSetting(key: Keys.proactiveChance, value: proactiveChance)
        environment.bridge.putIntSetting(key: Keys.dailyProactiveMax, value: dailyProactiveMax)
        environment.bridge.putIntSetting(key: Keys.perOperatorMax, value: perOperatorMax)
        environment.bridge.putIntSetting(key: Keys.followUpChance, value: followUpChance)
        environment.bridge.putIntSetting(key: Keys.minGapMinutes, value: minGapMinutes)
        environment.bridge.putIntSetting(key: Keys.quietAfterUserMinutes, value: quietAfterUserMinutes)
        environment.bridge.putBoolSetting(key: Keys.quietHoursEnabled, value: quietHoursEnabled)
        environment.bridge.putIntSetting(key: Keys.quietStart, value: quietStart)
        environment.bridge.putIntSetting(key: Keys.quietEnd, value: quietEnd)

        environment.bridge.automationBridge.saveStyles(momentStyle: momentStyle, proactiveStyle: proactiveStyle)
        // 每日固定动态的分发对象
        environment.bridge.automationBridge.saveMomentTargetSelection(
            mode: momentTargetMode,
            csv: momentTargetIds.sorted().joined(separator: ",")
        )
        // 分发对象：mode + 指定角色
        environment.bridge.automationBridge.saveTargetSelection(
            mode: targetMode,
            csv: targetIds.sorted().joined(separator: ",")
        )

        // 保存后重排当天计划（shared 内部后台协程执行，不阻塞 UI）。
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        environment.bridge.automationBridge.rebuildPlan(nowMs: nowMs)

        saveOK = true
        saveMessage = autoEnabled
            ? "已保存，今日计划已按新设置重排。"
            : "已保存。独立日程按单独设置运行。"
        SelfTestLog.add("automation settings save auto=\(autoEnabled) rebuiltNowMs=\(nowMs)")
    }

    // MARK: - 开关 / 参数绑定（写即落盘）

    private func boolBinding(_ key: String, _ value: Binding<Bool>) -> Binding<Bool> {
        Binding(
            get: { value.wrappedValue },
            set: { newValue in
                value.wrappedValue = newValue
                environment.bridge.putBoolSetting(key: key, value: newValue)
                AutomationBackgroundTasks.refreshSchedule()
                if key == Keys.independentLife {
                    environment.bridge.automationBridge.rebuildPlan(nowMs: Int64(Date().timeIntervalSince1970 * 1000))
                }
                SelfTestLog.add("automation setting \(key)=\(newValue)")
            }
        )
    }

    private func intBinding(_ key: String, _ value: Binding<Int>) -> Binding<Double> {
        Binding(
            get: { Double(value.wrappedValue) },
            set: { raw in
                let v = Int(raw.rounded())
                guard v != value.wrappedValue else { return }
                value.wrappedValue = v
                environment.bridge.putIntSetting(key: key, value: v)
                if key == Keys.quietStart || key == Keys.quietEnd { AutomationBackgroundTasks.refreshSchedule() }
                SelfTestLog.add("automation setting \(key)=\(v)")
            }
        )
    }

    @ViewBuilder
    private func gated<V: View>(_ enabled: Bool, @ViewBuilder content: () -> V) -> some View {
        content()
            .allowsHitTesting(enabled)
            .opacity(enabled ? 1 : 0.4)
    }

    // MARK: - 说明

    private var introGroup: some View {
        SettingsKnockGroup("自动内容", systemImage: "wand.and.stars") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    KnockText("固定日计划", role: .rowTitle, lineLimit: 2)
                    KnockText(
                        "每天按北京时间 00:00 开始新的内容周期。动态与主动私聊会预先分散安排，并在 App 关闭时由系统后台任务投递；系统省电策略可能让实际到达时间略晚。",
                        role: .caption,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 2
                    )
                    KnockText(
                        "跨天未投的条目会被丢弃；正在免打扰时段则顺延。你手动聊天、手动催发动态不受影响。",
                        role: .caption,
                        color: KnockTokens.textTertiary,
                        lineSpacing: 2
                    )
                }
            }
        }
    }

    // MARK: - 总开关

    private var masterGroup: some View {
        SettingsKnockGroup("总开关", systemImage: "power") {
            KnockPanel {
                SettingsKnockToggleRow(
                    title: "自动内容",
                    detail: "关闭后不生成固定动态或主动私聊。角色独立日程可单独开关。",
                    isOn: boolBinding(Keys.auto, $autoEnabled)
                )
            }
        }
    }

    // MARK: - 每日固定动态

    private var independentLifeGroup: some View {
        SettingsKnockGroup("角色独立日程", systemImage: "clock.arrow.circlepath") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    SettingsKnockToggleRow(
                        title: "维护角色日程",
                        detail: "聊天确认的活动或邀约与日程冲突时，角色会调整原来的安排。",
                        isOn: boolBinding(Keys.independentLife, $independentLifeEnabled)
                    )
                    NavigationLink {
                        TodayAgendaView()
                    } label: {
                        Label("查看今日日程", systemImage: "calendar")
                            .font(.subheadline.weight(.semibold))
                            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private var dailyMomentGroup: some View {
        SettingsKnockGroup("每日固定动态", systemImage: "photo.on.rectangle.angled") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    gated(autoEnabled) {
                        SettingsKnockToggleRow(
                            title: "每日固定动态",
                            detail: "开启动态权限的代理人每天会生成设定数量的公开动态。",
                            isOn: boolBinding(Keys.dailyMomentEnabled, $dailyMomentEnabled)
                        )
                    }

                    KnockDivider()

                    gated(autoEnabled && dailyMomentEnabled) {
                        SettingsKnockSliderRow(
                            title: "每角色每日动态数",
                            valueText: "\(dailyMomentTarget) 条",
                            value: intBinding(Keys.dailyMomentTarget, $dailyMomentTarget),
                            range: 1...3,
                            step: 1,
                            hint: "每个角色每天自动发几条动态。建议 1；超过 3 条信息流会刷屏太快。"
                        )
                    }

                    gated(autoEnabled && dailyMomentEnabled) {
                        momentTargetBlock
                    }
                }
            }
        }
    }

    // MARK: - 主动私聊

    // MARK: - 每日固定动态 · 分发对象

    private var momentTargetBlock: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            KnockDivider()
            KnockSegmentedBar(
                items: [
                    KnockSegmentItem(value: "all", title: "全部代理人", systemImage: "person.2.fill"),
                    KnockSegmentItem(value: "selected", title: "仅指定", systemImage: "checklist"),
                ],
                selection: Binding(
                    get: { momentTargetMode },
                    set: { momentTargetMode = $0; SelfTestLog.add("automation momentTargetMode=\($0)") }
                ),
                height: 30
            )
            if momentTargetMode == "selected" {
                Button {
                    momentTargetPickerPresented = true
                } label: {
                    HStack(spacing: KnockTokens.spacingS) {
                        Image(systemName: "checklist").font(.system(size: 13, weight: .bold))
                        KnockText("选择发布动态的代理人", role: .rowTitle)
                        Spacer()
                        KnockText("已选 \(momentTargetIds.count) 位", role: .caption, color: KnockTokens.textSecondary)
                        Image(systemName: "chevron.right").font(.system(size: 12, weight: .bold)).foregroundStyle(KnockTokens.textTertiary)
                    }
                    .padding(.horizontal, KnockTokens.spacingM)
                    .padding(.vertical, KnockTokens.spacingS)
                    .background(Capsule(style: .continuous).fill(KnockTokens.panelInset))
                }
                .buttonStyle(.plain)
            }
        }
    }

    private var proactiveGroup: some View {
        SettingsKnockGroup("主动私聊", systemImage: "bubble.left.and.bubble.right") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    gated(autoEnabled) {
                        SettingsKnockToggleRow(
                            title: "主动私聊",
                            detail: "开启后，有主动消息权限且有聊天上下文的代理人会在不打扰你的时候主动联系你。",
                            isOn: boolBinding(Keys.proactiveEnabled, $proactiveEnabled)
                        )
                    }

                    gated(autoEnabled && proactiveEnabled) {
                        SettingsKnockToggleRow(
                            title: "提前准备主动消息",
                            detail: "有运行机会时，最多提前 5 分钟起草一条。聊天或行程改变后会重新判断，可能增加模型费用。低电量模式下暂停起草。",
                            isOn: boolBinding(Keys.earlyDrafts, $earlyDrafts)
                        )
                    }

                    KnockText(
                        "自然分散发送：每天从有私聊权限且聊过的角色里轮换，时间打散在一天里；刚聊完一段时间内不会又来，同一角色一天最多说两句话。",
                        role: .caption,
                        color: KnockTokens.textTertiary,
                        lineSpacing: 2
                    )

                    KnockDivider()

                    VStack(alignment: .leading, spacing: KnockTokens.spacingL) {
                        gated(autoEnabled && proactiveEnabled) {
                            SettingsKnockSliderRow(
                                title: "角色参与概率",
                                valueText: "\(proactiveChance)%",
                                value: intBinding(Keys.proactiveChance, $proactiveChance),
                                range: 0...100,
                                step: 5,
                                hint: "每个角色每天进入抽选的概率。建议 100：所有聊过的角色都有机会，具体来几个由下面的条数上限决定。"
                            )
                        }

                        gated(autoEnabled && proactiveEnabled) {
                            SettingsKnockSliderRow(
                                title: "每日主动消息上限",
                                valueText: "\(dailyProactiveMax) 条",
                                value: intBinding(Keys.dailyProactiveMax, $dailyProactiveMax),
                                range: 0...30,
                                step: 1,
                                hint: "每天最多收到几条主动消息（不管来自几个角色）。建议 8；低于 3 一天只有一两条，超过 12 看不过来。"
                            )
                        }

                        gated(autoEnabled && proactiveEnabled) {
                            SettingsKnockSliderRow(
                                title: "同一角色每日上限",
                                valueText: "\(perOperatorMax) 条",
                                value: intBinding(Keys.perOperatorMax, $perOperatorMax),
                                range: 1...5,
                                step: 1,
                                hint: "同一个角色一天最多主动发几次。建议 2，这样有的人会连发两句，更像真人发消息。"
                            )
                        }

                        gated(autoEnabled && proactiveEnabled) {
                            SettingsKnockSliderRow(
                                title: "补一句概率",
                                valueText: "\(followUpChance)%",
                                value: intBinding(Keys.followUpChance, $followUpChance),
                                range: 0...100,
                                step: 5,
                                hint: "主动消息发出后 3~10 分钟再补一句的概率（补充细节或一句关心）。建议 15；设为 0 则不补。若你在这期间回复，补发会自动取消。"
                            )
                        }

                        gated(autoEnabled && proactiveEnabled) {
                            SettingsKnockSliderRow(
                                title: "距上次互动静默",
                                valueText: "\(minGapMinutes) 分钟",
                                value: intBinding(Keys.minGapMinutes, $minGapMinutes),
                                range: 0...240,
                                step: 5,
                                hint: "距离你们双方最后一条消息至少间隔多久，角色才会主动联系。建议 45，避免刚回复完又来一条。"
                            )
                        }

                        gated(autoEnabled && proactiveEnabled) {
                            SettingsKnockSliderRow(
                                title: "用户发言后静默",
                                valueText: "\(quietAfterUserMinutes) 分钟",
                                value: intBinding(Keys.quietAfterUserMinutes, $quietAfterUserMinutes),
                                range: 0...240,
                                step: 5,
                                hint: "你刚发过消息后，角色至少等待多久才会再次主动联系。设为 0 表示不额外等待。"
                            )
                        }
                    }
                }
            }
        }
    }

    // MARK: - 免打扰

    // MARK: - 分发对象（仅指定代理人）

    private var targetGroup: some View {
        SettingsKnockGroup("主动私聊 · 分发对象", systemImage: "person.2.badge.gearshape") {
            VStack(spacing: KnockTokens.spacingS) {
                KnockSegmentedBar(
                    items: [
                        KnockSegmentItem(value: "all", title: "全部代理人", systemImage: "person.2.fill"),
                        KnockSegmentItem(value: "selected", title: "仅指定代理人", systemImage: "checklist"),
                    ],
                    selection: Binding(
                        get: { targetMode },
                        set: { newValue in
                            targetMode = newValue
                            SelfTestLog.add("automation targetMode=\(newValue) selected=\(targetIds.count)")
                        }
                    ),
                    height: 32
                )
                if targetMode == "selected" {
                    KnockText(
                        "只对选中的代理人安排每日动态与主动私聊；未勾选者不会收到任何自动内容。",
                        role: .caption,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 2
                    )
                    .frame(maxWidth: .infinity, alignment: .leading)

                    Button {
                        targetPickerPresented = true
                        SelfTestLog.add("automation target picker opened selected=\(targetIds.count)")
                    } label: {
                        HStack(spacing: KnockTokens.spacingS) {
                            Image(systemName: "checklist")
                                .font(.system(size: 13, weight: .bold))
                                .foregroundStyle(KnockTokens.textPrimary)
                            KnockText("选择代理人", role: .rowTitle)
                            Spacer()
                            KnockText("已选 \(targetIds.count) 位", role: .caption, color: KnockTokens.textSecondary)
                            Image(systemName: "chevron.right")
                                .font(.system(size: 12, weight: .bold))
                                .foregroundStyle(KnockTokens.textTertiary)
                        }
                        .padding(.horizontal, KnockTokens.spacingM)
                        .padding(.vertical, KnockTokens.spacingS)
                        .background(Capsule(style: .continuous).fill(KnockTokens.panelInset))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("选择代理人，已选 \(targetIds.count) 位")

                    if !targetIds.isEmpty {
                        KnockText(
                            targetIds.compactMap { id in knownRoles.first { $0.id == id }?.name }
                                .sorted()
                                .joined(separator: "、"),
                            role: .caption,
                            color: KnockTokens.textTertiary,
                            lineSpacing: 2,
                            lineLimit: 3
                        )
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
            }
        }
    }

    private var quietHoursGroup: some View {
        SettingsKnockGroup("免打扰时段", systemImage: "moon.zzz") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    gated(autoEnabled && proactiveEnabled) {
                        SettingsKnockToggleRow(
                            title: "免打扰时段",
                            detail: "开启后主动私聊会避开这个时段，过后再发；动态照常。",
                            isOn: boolBinding(Keys.quietHoursEnabled, $quietHoursEnabled)
                        )
                    }

                    KnockDivider()

                    VStack(alignment: .leading, spacing: KnockTokens.spacingL) {
                        gated(autoEnabled && proactiveEnabled && quietHoursEnabled) {
                            SettingsKnockSliderRow(
                                title: "免打扰开始时间",
                                valueText: Self.hourLabel(quietStart),
                                value: intBinding(Keys.quietStart, $quietStart),
                                range: 0...23,
                                step: 1,
                                hint: "几点开始不打扰（24 小时制）。建议凌晨 1 点。"
                            )
                        }

                        gated(autoEnabled && proactiveEnabled && quietHoursEnabled) {
                            SettingsKnockSliderRow(
                                title: "免打扰结束时间",
                                valueText: Self.hourLabel(quietEnd),
                                value: intBinding(Keys.quietEnd, $quietEnd),
                                range: 0...23,
                                step: 1,
                                hint: "几点恢复（24 小时制）。建议早上 9 点；与开始时间相同时不启用免打扰。"
                            )
                        }
                    }
                }
            }
        }
    }

    private static func hourLabel(_ hour: Int) -> String {
        String(format: "%02d:00", hour)
    }

    // MARK: - 计划诊断入口

    private var diagnosticsGroup: some View {
        SettingsKnockGroup("计划与诊断", systemImage: "stethoscope") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    KnockListRow(
                        title: "计划诊断",
                        subtitle: "查看今天排了几条、每条状态与未发原因",
                        systemImage: "stethoscope"
                    ) {
                        router.settingsPath.append(Route.settingsAutoContentDiagnostics)
                    }
                    KnockText(
                        "诊断只读本地计划与计数，不包含聊天正文；通知未授权时会提示「仅在打开 App 时补投」。",
                        role: .caption,
                        color: KnockTokens.textTertiary,
                        lineSpacing: 2
                    )
                }
            }
        }
    }

    // MARK: - 保存

    // MARK: - 文风

    private var styleGroup: some View {
        SettingsKnockGroup("文风", systemImage: "text.quote") {
            VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                KnockText("动态文风", role: .captionStrong)
                KnockSegmentedBar(
                    items: [
                        KnockSegmentItem(value: "A", title: "随手一记"),
                        KnockSegmentItem(value: "B", title: "小情绪吐槽"),
                        KnockSegmentItem(value: "C", title: "生活片段"),
                    ],
                    selection: Binding(get: { momentStyle }, set: { momentStyle = $0; SelfTestLog.add("automation momentStyle=\($0)") }),
                    height: 30, showsIcons: false
                )
                KnockText("动态不必围绕你，角色可以分享自己的心情与生活；三种文风只是语气差异。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)

                KnockDivider()

                KnockText("主动消息文风", role: .captionStrong)
                KnockSegmentedBar(
                    items: [
                        KnockSegmentItem(value: "A", title: "随口一句"),
                        KnockSegmentItem(value: "B", title: "分享当下"),
                        KnockSegmentItem(value: "C", title: "半句关心"),
                    ],
                    selection: Binding(get: { proactiveStyle }, set: { proactiveStyle = $0; SelfTestLog.add("automation proactiveStyle=\($0)") }),
                    height: 30, showsIcons: false
                )
                KnockText("一到两句话，不报备、不总结、不解释为什么现在发。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
            }
        }
    }

    private var saveGroup: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            Button {
                save()
            } label: {
                HStack(spacing: KnockTokens.spacingS) {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.system(size: 14, weight: .heavy))
                    KnockText("保存并重排今日计划", role: .rowTitle, color: KnockTokens.onElectric, lineLimit: 1)
                }
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(KnockPrimaryButtonStyle())

            if !saveMessage.isEmpty {
                SettingsKnockStatusBanner(
                    kind: saveOK ? .success : .failure,
                    title: saveMessage
                )
            }
        }
    }
}
