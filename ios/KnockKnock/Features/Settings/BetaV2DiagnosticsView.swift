//
//  BetaV2DiagnosticsView.swift
//  M2-F-08-R1-04：敲敲β 专用「提示词引擎 V2（Beta）」诊断 / 开关页。
//
//  仅敲敲β（com.xsbcjx.knockknock.beta）可见/可用：
//  - 默认关闭（beta_prompt_engine_v2_enabled 缺失 = false），不会自动开启；
//  - 打开开关：写 Beta 自有键 true，并同步 shared 读取键 prompt_engine_v2_enabled=true；
//  - 关闭 / 「立即回退 Legacy」：写 false 并同步 shared 键 false，回到 Legacy 组装；
//  - 正式版永远不会进入本页（SettingsView 入口与 AppRouter 深链均按 bundle id 过滤）。
//

import SwiftUI

struct BetaV2DiagnosticsView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss
    @State private var scrollOffset: CGFloat = 0
    @State private var reports: [BetaPromptReportDiagnostic] = []
    @State private var reportStatus: String = ""
    @State private var perfSamples: [BetaPromptPerfSample] = []
    @State private var perfStatus: String = ""

    private var store: BetaPromptEngineV2Store { environment.betaV2 }

    var body: some View {
        ZStack {
            AmbientBackground(parallax: scrollOffset, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "提示词引擎 V2", showsBack: true, onBack: { dismiss() })

                ScrollView {
                    VStack(spacing: KnockTokens.spacingXL) {
                        if !store.isBeta {
                            notBetaNotice
                        }
                        statusGroup
                        runStatusGroup
                        introGroup
                        switchGroup
                        rollbackGroup
                        reportGroup
                        perfGroup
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
            }
        }
        .navigationTitle("提示词引擎 V2")
        .settingsKnockNavigationChrome()
        .task {
            // 进入页面再次按策略对齐（正式版恒 false；Beta 按显式开关恢复）。
            store.enforcePolicy(reason: "diagnostics-open")
            reloadReports()
            reloadPerf()
        }
    }

    private var notBetaNotice: some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                KnockText("当前不是敲敲β", role: .rowTitle)
                KnockText(
                    "Prompt Engine V2 只能在敲敲β中显式开启；当前构建已强制保持 Legacy（prompt_engine_v2_enabled=false）。",
                    role: .caption,
                    color: KnockTokens.textSecondary,
                    lineSpacing: 2
                )
            }
        }
    }

    private var statusGroup: some View {
        SettingsKnockGroup("当前状态", systemImage: "info.circle") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    statusRow("构建类型", store.variantLabel)
                    KnockDivider()
                    statusRow("Bundle ID", store.bundleId ?? "nil")
                    KnockDivider()
                    statusRow("Beta 显式开关键", BetaV2Policy.betaOptInKey)
                    KnockDivider()
                    statusRow("shared 读取键", BetaV2Policy.sharedFlagKey)
                    KnockDivider()
                    statusRow("生效状态", store.effectiveV2Enabled ? "V2（已显式开启）" : "Legacy（默认 / 已回退）")
                    KnockDivider()
                    KnockText(store.diagnosticsLine, role: .mono, color: KnockTokens.textTertiary)
                }
            }
        }
    }

    /// R4：一眼看清当前 Prompt Engine 运行状态（部署开关 + 最近一轮实际走的引擎 + 内存样本统计）。
    private var runStatusGroup: some View {
        SettingsKnockGroup(
            "运行状态总览",
            systemImage: "waveform.path.ecg",
            footer: "反映本机 Beta 当前设置与内存中的最近样本（重启后样本清空，设置不丢）；正式版没有本页，也不会写入这些 Beta 统计。"
        ) {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    HStack(alignment: .top, spacing: KnockTokens.spacingS) {
                        KnockText("当前生效引擎", role: .caption, color: KnockTokens.textSecondary)
                        Spacer(minLength: KnockTokens.spacingS)
                        KnockText(store.effectiveV2Enabled ? "Prompt Engine V2" : "Legacy（原组装）", role: .captionStrong)
                            .foregroundStyle(store.effectiveV2Enabled ? KnockTokens.electric : KnockTokens.textPrimary)
                    }
                    KnockDivider()
                    statusRow("最近一轮实际引擎", latestEngineLabel)
                    KnockDivider()
                    statusRow("内存样本统计", "V2 报告 \(v2ReportCount) · V2 样本 \(v2PerfCount) · Legacy 样本 \(legacyPerfCount)")
                    if let r = latestReport {
                        KnockDivider()
                        KnockText("最近 V2 回合", role: .captionStrong)
                        KnockText(
                            "\(r.surface) · \(r.mode)\(r.isAuto ? " (auto)" : "")\(r.isTempGroup ? " (temp)" : "") · \(r.turnTag) · \(r.durationUs ?? -1)us · estTokens=\(r.totalEstimatedTokens) · trimmed=\(r.trimmedCount)",
                            role: .mono,
                            color: KnockTokens.textTertiary
                        )
                    }
                    if let p = latestPerf {
                        KnockDivider()
                        KnockText("最近一次构建样本", role: .captionStrong)
                        KnockText(
                            "\(p.engine) · \(p.surface) · \(p.mode)\(p.isAuto ? " (auto)" : "")\(p.isTempGroup ? " (temp)" : "") · \(p.turnTag) · build=\(p.promptBuildUs)us · pre=\(p.personaPreUs)us · estTokens=\(p.estimatedTokens)",
                            role: .mono,
                            color: KnockTokens.textTertiary
                        )
                    }
                    if latestReport == nil && latestPerf == nil {
                        KnockDivider()
                        KnockText("暂无运行样本：在 Beta 发送一条消息后回到本页点刷新。", role: .caption, color: KnockTokens.textSecondary)
                    }
                }
            }
        }
    }

    private var latestReport: BetaPromptReportDiagnostic? { reports.last }
    private var latestPerf: BetaPromptPerfSample? { perfSamples.last }
    private var v2ReportCount: Int { reports.filter { $0.engine == "prompt-engine-v2" }.count }
    private var v2PerfCount: Int { perfSamples.filter { $0.engine == "prompt-engine-v2" }.count }
    private var legacyPerfCount: Int { perfSamples.filter { $0.engine == "legacy" }.count }

    private var latestEngineLabel: String {
        if let p = latestPerf {
            return p.engine == "prompt-engine-v2" ? "Prompt Engine V2" : "Legacy（原组装）"
        }
        if let r = latestReport {
            return r.engine == "prompt-engine-v2" ? "Prompt Engine V2" : "Legacy（原组装）"
        }
        return store.effectiveV2Enabled ? "V2（尚无本轮样本）" : "Legacy（尚无本轮样本）"
    }

    /// 面向用户的白话说明（Beta 页内；正式版不展示）。
    private var introGroup: some View {
        SettingsKnockGroup("V2 会做什么（白话说明）", systemImage: "sparkles") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    KnockText(
                        "把 V2 想成回复前的一张「整理台」：它先把你和角色的关系、角色当下的心情和状态、长期印象、角色说话习惯、记忆与知识、以及这一轮希望怎么回复，分门别类整理好，再交给模型。",
                        role: .body,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 3
                    )
                    KnockText(
                        "这样角色更不容易忘记设定、串台或忽略格式要求；它不会删改你的聊天记录，也不会替你说话。想回到原来的方式，随时点「立即回退 Legacy」即可。",
                        role: .body,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 3
                    )
                }
            }
        }
    }

    private var switchGroup: some View {
        SettingsKnockGroup(
            "显式开关（默认关闭）",
            systemImage: "switch.2",
            footer: "默认关闭；只有在本页手动开启后才会把 prompt_engine_v2_enabled 同步为 true。重启后按本开关恢复，不会自动开启。"
        ) {
            KnockPanel {
                Button {
                    guard store.isBeta else { return }
                    let target = !(store.betaOptIn && store.isBeta)
                    store.setBetaV2Enabled(target)
                    SelfTestLog.add("betaV2 row-toggle requested=\(target) \(store.diagnosticsLine)")
                } label: {
                    HStack(spacing: KnockTokens.spacingM) {
                        VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                            KnockText("启用 Prompt Engine V2（Beta 实验）", role: .rowTitle)
                            KnockText(
                                store.isBeta
                                    ? "开启后本轮及后续请求走 V2 整理；关闭后立即回到原来的回复方式。"
                                    : "仅敲敲β可用，当前构建已锁定为关闭。",
                                role: .caption,
                                color: KnockTokens.textSecondary,
                                lineSpacing: 2
                            )
                            KnockText(
                                "beta_prompt_engine_v2_enabled = \(store.betaOptIn ? "true" : "false")",
                                role: .mono,
                                color: KnockTokens.textTertiary,
                                lineLimit: 1
                            )
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .multilineTextAlignment(.leading)
                        Spacer(minLength: KnockTokens.spacingS)
                        // 普通 Button 自绘开关（整行可点，避免 ToggleStyle 在某些系统版本上的命中问题）
                        ZStack(alignment: (store.betaOptIn && store.isBeta) ? .trailing : .leading) {
                            Capsule(style: .continuous)
                                .fill((store.betaOptIn && store.isBeta) ? KnockTokens.electric : KnockTokens.searchField)
                                .overlay(
                                    Capsule(style: .continuous)
                                        .strokeBorder(
                                            (store.betaOptIn && store.isBeta) ? KnockTokens.electricRing : KnockTokens.strokeSecondary,
                                            lineWidth: KnockTokens.strokeWidth
                                        )
                                )
                            Circle()
                                .fill((store.betaOptIn && store.isBeta) ? KnockTokens.onElectric : KnockTokens.textSecondary)
                                .padding(3)
                        }
                        .frame(width: 52, height: 30)
                        .animation(.easeOut(duration: 0.16), value: store.betaOptIn)
                        .accessibilityHidden(true)
                    }
                    .contentShape(Rectangle())
                    .frame(minHeight: 44)
                }
                .buttonStyle(.plain)
                .disabled(!store.isBeta)
                .accessibilityElement(children: .combine)
                .accessibilityLabel("启用 Prompt Engine V2（Beta 实验）")
                .accessibilityValue((store.betaOptIn && store.isBeta) ? "开" : "关")
                .accessibilityHint("双击切换")
            }
        }
    }

    private var rollbackGroup: some View {
        SettingsKnockGroup("回滚", systemImage: "arrow.uturn.backward") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    KnockText(
                        "立即回退 Legacy：把 Beta 显式开关与 shared 读取键同时写为 false；已完成的对话不受影响，后续请求回到原有组装路径。",
                        role: .caption,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 2
                    )
                    Button("立即回退 Legacy") {
                        store.rollbackToLegacy()
                        SelfTestLog.add("betaV2 rollback \(store.diagnosticsLine)")
                    }
                    .buttonStyle(KnockSecondaryButtonStyle())
                }
            }
        }
    }

    /// M2-F-08-R2：生产 PromptAssemblyReport 的脱敏诊断观察/本地导出（仅内存统计，不含任何正文）。
    private var reportGroup: some View {
        SettingsKnockGroup(
            "Prompt 报告诊断（脱敏）",
            systemImage: "doc.text.magnifyingglass",
            footer: "仅展示最近 30 条生产 sink 的脱敏统计：surface/mode/turn 短标签/耗时/字符与估算 token/段 skip/trim/warning/成员预算块名。不含 Prompt 正文、聊天原文、私人记忆、密钥、路径、完整 sessionId 或成员姓名；不联网。"
        ) {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    HStack(spacing: KnockTokens.spacingS) {
                        Button("刷新") { reloadReports() }
                            .buttonStyle(KnockSecondaryButtonStyle())
                        Button("清空内存报告") {
                            BetaPromptAssemblyDiagnosticsClient.clear()
                            reloadReports()
                            reportStatus = "已清空内存诊断报告（不影响聊天与数据库）"
                        }
                        .buttonStyle(KnockSecondaryButtonStyle())
                        Button("导出 JSON") {
                            if let name = BetaPromptAssemblyDiagnosticsClient.exportToDocuments() {
                                reportStatus = "已导出到 Documents/\(name)"
                            } else {
                                reportStatus = "导出失败（无报告或无 Documents 权限）"
                            }
                        }
                        .buttonStyle(KnockSecondaryButtonStyle())
                    }
                    if !reportStatus.isEmpty {
                        KnockText(reportStatus, role: .caption, color: KnockTokens.textSecondary)
                    }
                    if reports.isEmpty {
                        KnockText("暂无报告：先在 Beta 中发送一轮私聊或群聊消息，再回到本页刷新。", role: .caption, color: KnockTokens.textSecondary)
                    } else {
                        KnockText("共 \(reports.count) 条生产报告（显示最近 \(min(reports.count, 10)) 条）", role: .captionStrong)
                        ForEach(Array(reports.reversed().prefix(10))) { report in
                            reportRow(report)
                            KnockDivider()
                        }
                    }
                }
            }
        }
    }

    private func reportRow(_ report: BetaPromptReportDiagnostic) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            KnockText(
                "\(report.surface) · \(report.mode)\(report.isAuto ? " (auto)" : "")\(report.isTempGroup ? " (temp)" : "") · \(report.turnTag)",
                role: .captionStrong
            )
            KnockText(
                "engine=\(report.engine) duration=\(report.durationUs ?? -1)us chars=\(report.totalChars) estTokens=\(report.totalEstimatedTokens) "
                    + "segments \(report.includedCount)+/\(report.skippedCount)- trimmed=\(report.trimmedCount) hash=\(report.contentHash.prefix(8))",
                role: .mono,
                color: KnockTokens.textTertiary
            )
            if !report.warnings.isEmpty {
                KnockText("warnings: \(report.warnings.joined(separator: ", "))", role: .caption, color: KnockTokens.textSecondary)
            }
            let notable = report.skippedSegments
            if !notable.isEmpty {
                KnockText(
                    "非完整段: " + notable.prefix(6).map { s in
                        "\(s.id)\(s.included ? "(trim \(s.trimmedChars))" : "(skip \(s.skipReason))")"
                    }.joined(separator: " · "),
                    role: .caption,
                    color: KnockTokens.textSecondary
                )
            }
            if let m = report.memberReport {
                KnockText(
                    "成员预算: \(m.memberCount) 人 \(m.rawChars)→\(m.finalChars)/\(m.budgetChars) trimmed=\(m.trimmedChars) reason=\(m.reason)",
                    role: .caption,
                    color: KnockTokens.textSecondary
                )
                KnockText(
                    m.members.prefix(8).map { "\($0.characterTag):\($0.status) \($0.finalChars)ch" }.joined(separator: " · "),
                    role: .mono,
                    color: KnockTokens.textTertiary
                )
            }
        }
    }

    /// M2-F-08-R3：Legacy/V2 双侧 Prompt 构建性能样本（微秒原始值；无正文）。
    private var perfGroup: some View {
        SettingsKnockGroup(
            "构建性能样本（Legacy / V2）",
            systemImage: "stopwatch",
            footer: "生产组装器每次成功构建后记录（Legacy 与 V2 都记录）：单调时钟微秒耗时（promptBuildUs=完整构建 / segmentAssemblyUs=V2 段组装 / personaPreUs=Persona pre）、system/total 字符与估算 token。session/turn 仅短哈希；不含正文、记忆、密钥、路径；不联网。模型请求与整轮耗时未在此采集。"
        ) {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    HStack(spacing: KnockTokens.spacingS) {
                        Button("刷新性能样本") { reloadPerf() }
                            .buttonStyle(KnockSecondaryButtonStyle())
                        Button("清空性能样本") {
                            BetaPromptAssemblyDiagnosticsClient.clearPerf()
                            reloadPerf()
                            perfStatus = "已清空内存性能样本（不影响聊天与数据库）"
                        }
                        .buttonStyle(KnockSecondaryButtonStyle())
                        Button("导出性能 JSON") {
                            if let name = BetaPromptAssemblyDiagnosticsClient.exportPerfToDocuments() {
                                perfStatus = "已导出到 Documents/\(name)"
                            } else {
                                perfStatus = "导出失败（无样本或无 Documents 权限）"
                            }
                        }
                        .buttonStyle(KnockSecondaryButtonStyle())
                    }
                    if !perfStatus.isEmpty {
                        KnockText(perfStatus, role: .caption, color: KnockTokens.textSecondary)
                    }
                    if perfSamples.isEmpty {
                        KnockText("暂无性能样本：在 Beta 发送一轮消息后回到本页刷新。", role: .caption, color: KnockTokens.textSecondary)
                    } else {
                        KnockText("共 \(perfSamples.count) 条构建样本（显示最近 \(min(perfSamples.count, 10)) 条）", role: .captionStrong)
                        ForEach(Array(perfSamples.reversed().prefix(10))) { sample in
                            VStack(alignment: .leading, spacing: 2) {
                                KnockText(
                                    "\(sample.engine) · \(sample.surface) · \(sample.mode)\(sample.isAuto ? " (auto)" : "")\(sample.isTempGroup ? " (temp)" : "") · \(sample.turnTag)",
                                    role: .captionStrong
                                )
                                KnockText(
                                    "build=\(sample.promptBuildUs)us segment=\(sample.segmentAssemblyUs)us pre=\(sample.personaPreUs)us "
                                        + "systemChars=\(sample.systemChars) totalChars=\(sample.totalChars) estTokens=\(sample.estimatedTokens)",
                                    role: .mono,
                                    color: KnockTokens.textTertiary
                                )
                            }
                            KnockDivider()
                        }
                    }
                }
            }
        }
    }

    private func reloadReports() {
        reports = BetaPromptAssemblyDiagnosticsClient.load()
    }

    private func reloadPerf() {
        perfSamples = BetaPromptAssemblyDiagnosticsClient.loadPerf()
    }

    private var footerGroup: some View {
        KnockText(
            "隔离说明：正式版（\(BetaV2Policy.productionBundleID)）永远不能开启 V2，启动与回滚都会把 shared 键强制对齐为 false，且不会写入任何 Beta 专用键；Beta 使用独立的 app 沙盒偏好，不读写正式版容器。",
            role: .caption,
            color: KnockTokens.textTertiary,
            lineSpacing: 2
        )
        .padding(.horizontal, KnockTokens.spacingXS)
    }

    private func statusRow(_ key: String, _ value: String) -> some View {
        HStack(alignment: .top, spacing: KnockTokens.spacingS) {
            KnockText(key, role: .caption, color: KnockTokens.textSecondary)
            Spacer(minLength: KnockTokens.spacingS)
            KnockText(value, role: .captionStrong)
                .multilineTextAlignment(.trailing)
        }
    }
}
