//
//  PromptEngineV2StatusView.swift
//  R4：提示词引擎 V2 正式状态页。
//
//  展示：
//  - 当前 V2 开关与生效引擎；
//  - 每个角色当前的情绪、精力、心情、状态/动作（来自本机 CharacterState / BehaviorDecision，
//    无状态记录时回退角色资料里的情绪/活动/位置，不读取或展示聊天正文）。
//

import SwiftUI

struct CharacterRuntimeStatusItem: Codable, Identifiable, Hashable {
    let characterId: String
    let name: String
    let avatarId: String
    let emotion: String
    let energyPercent: Int
    let energyLabel: String
    let socialBatteryPercent: Int
    let socialBatteryLabel: String
    let mood: String
    let action: String
    let hasState: Bool
    let updatedAt: Int64
    let chatCount: Int
    let lastChatAt: Int64

    var id: String { characterId }
}

struct PromptEngineV2StatusView: View {
    @EnvironmentObject private var v2: PromptEngineV2RuntimeStore
    @Environment(\.dismiss) private var dismiss
    @State private var characters: [CharacterRuntimeStatusItem] = []
    @State private var loadError: String = ""
    @State private var scrollOffset: CGFloat = 0
    @State private var lastRefreshedAt: Date?
    @State private var semanticOptIn = false
    @State private var showRemainingCharacters = false

    var body: some View {
        ZStack {
            AmbientBackground(parallax: scrollOffset, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "提示词引擎 V2", showsBack: true, onBack: { dismiss() })

                ScrollView {
                    VStack(spacing: KnockTokens.spacingXL) {
                        statusGroup
                        toggleGroup
                        if v2.isEnabled {
                            KnockPanel {
                                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                                    Toggle("辅助判断语气", isOn: Binding(
                                        get: { semanticOptIn },
                                        set: { value in
                                            AppGraphClient.shared.putBoolSetting(key: "persona_semantic_opt_in", value: value)
                                            semanticOptIn = AppGraphClient.shared.optionalBoolSetting(key: "persona_semantic_opt_in") ?? false
                                        }
                                    ))
                                    KnockText("默认关闭。开启后，遇到难以判断的私聊语气时，会额外将本轮文字发给当前聊天模型，可能产生费用。超时则跳过，群聊不使用。", role: .caption, color: KnockTokens.textSecondary)
                                }
                            }
                        }
                        introGroup
                        characterGroup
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
            semanticOptIn = AppGraphClient.shared.optionalBoolSetting(key: "persona_semantic_opt_in") ?? false
            v2.refresh()
            reloadCharacters()
        }
    }

    private var statusGroup: some View {
        SettingsKnockGroup("当前状态", systemImage: "info.circle") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    HStack(alignment: .top, spacing: KnockTokens.spacingS) {
                        KnockText("当前生效", role: .caption, color: KnockTokens.textSecondary)
                        Spacer(minLength: KnockTokens.spacingS)
                        KnockText(v2.isEnabled ? "Prompt Engine V2（推荐）" : "旧版 Legacy", role: .captionStrong)
                            .foregroundStyle(v2.isEnabled ? KnockTokens.electric : KnockTokens.textPrimary)
                    }
                    KnockDivider()
                    statusRow("开关键", PromptEngineV2RuntimeStore.flagKey)
                    statusRow("开关值", v2.isEnabled ? "true（已开启）" : "false（已关闭）")
                    KnockDivider()
                    KnockText(
                        v2.isEnabled
                            ? "现在发消息时，会先由 V2 把角色设定、情绪状态、长期印象、说话习惯、记忆与知识以及回复要求整理好，再交给模型。"
                            : "当前使用旧版回复方式；聊天记录、角色和记忆都不会丢失，随时可以再打开 V2。",
                        role: .caption,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 2
                    )
                }
            }
        }
    }

    private var toggleGroup: some View {
        SettingsKnockGroup(
            "开关",
            systemImage: "switch.2",
            footer: "开启后下一轮回复立即使用 V2；关闭后下一轮回到旧版。默认开启，你的选择会记在这台设备上。"
        ) {
            KnockPanel {
                HStack(alignment: .center, spacing: KnockTokens.spacingM) {
                    VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                        KnockText("启用提示词引擎 V2", role: .rowTitle)
                        KnockText(
                            v2.isEnabled ? "正在使用 V2；关闭可改回旧版。" : "当前使用旧版；打开即可启用 V2。",
                            role: .caption,
                            color: KnockTokens.textSecondary,
                            lineSpacing: 2
                        )
                    }
                    Spacer(minLength: KnockTokens.spacingS)
                    Toggle("", isOn: Binding(
                        get: { v2.isEnabled },
                        set: { v2.setEnabled($0) }
                    ))
                    .labelsHidden()
                    .toggleStyle(SwitchToggleStyle(tint: KnockTokens.electric))
                    .accessibilityLabel("启用提示词引擎 V2")
                    .accessibilityValue(v2.isEnabled ? "开" : "关")
                }
                .frame(minHeight: 44)
            }
        }
    }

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
                        "这样角色更不容易忘记设定、串台或忽略格式要求；它不会删改你的聊天记录，也不会替你说话。",
                        role: .body,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 3
                    )
                }
            }
        }
    }

    private var characterGroup: some View {
        SettingsKnockGroup(
            "角色当前状态",
            systemImage: "person.2.wave.2",
            footer: "情绪、精力、心情与状态/动作来自本机角色运行状态；还没触发过状态记录的角色会显示角色资料里的默认情绪/活动。这里只展示状态标签，不展示聊天正文或记忆正文。"
        ) {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                HStack(spacing: KnockTokens.spacingS) {
                    KnockText(lastRefreshedAt.map { "上次刷新：\(Self.timeText($0))" } ?? "默认展示最常聊天的 2 个角色", role: .caption, color: KnockTokens.textSecondary)
                    Spacer(minLength: KnockTokens.spacingS)
                    Button("刷新") {
                        v2.refresh()
                        reloadCharacters()
                    }
                    .buttonStyle(KnockSecondaryButtonStyle())
                }
                if characters.count > 2 {
                    KnockText("默认只展示最常聊天的 2 个角色，其余角色折叠在下方；点折叠栏可展开/收起。", role: .caption, color: KnockTokens.textTertiary)
                }
                if !loadError.isEmpty {
                    KnockErrorPanel(title: "角色状态读取失败", message: loadError) {
                        reloadCharacters()
                    }
                } else if characters.isEmpty {
                    KnockPanel {
                        KnockText("还没有角色状态数据：添加角色或聊一轮后再回来看看。", role: .caption, color: KnockTokens.textSecondary, lineSpacing: 2)
                    }
                } else {
                    let topCharacters = Array(characters.prefix(2))
                    let remainingCharacters = Array(characters.dropFirst(2))
                    ForEach(topCharacters) { item in
                        characterCard(item)
                    }
                    if !remainingCharacters.isEmpty {
                        Button {
                            showRemainingCharacters.toggle()
                        } label: {
                            HStack(spacing: KnockTokens.spacingS) {
                                Image(systemName: "person.2.fill")
                                    .font(.system(size: 13, weight: .heavy))
                                    .foregroundStyle(KnockTokens.textSecondary)
                                    .accessibilityHidden(true)
                                KnockText(
                                    showRemainingCharacters
                                        ? "收起其余 \(remainingCharacters.count) 个角色"
                                        : "其余 \(remainingCharacters.count) 个角色（已折叠，点此展开）",
                                    role: .sectionTitle
                                )
                                Spacer(minLength: KnockTokens.spacingS)
                                Image(systemName: showRemainingCharacters ? "chevron.up" : "chevron.down")
                                    .font(.system(size: 11, weight: .heavy))
                                    .foregroundStyle(KnockTokens.textTertiary)
                                    .accessibilityHidden(true)
                            }
                            .padding(.horizontal, KnockTokens.spacingM)
                            .padding(.vertical, KnockTokens.spacingM)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(
                                RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                                    .fill(KnockTokens.panel)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                                    .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
                            )
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(showRemainingCharacters ? "收起其余角色" : "展开其余角色")
                        .accessibilityValue(showRemainingCharacters ? "已展开" : "已折叠")
                        if showRemainingCharacters {
                            ForEach(remainingCharacters) { item in
                                characterCard(item)
                            }
                        }
                    }
                }
            }
        }
    }

    private func characterCard(_ item: CharacterRuntimeStatusItem) -> some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                HStack(spacing: KnockTokens.spacingS) {
                    KnockRowGlyph(systemImage: "person.fill", tint: KnockTokens.electric, size: 36)
                    VStack(alignment: .leading, spacing: 2) {
                        KnockText(item.name, role: .rowTitle, lineLimit: 1)
                        KnockText(
                            "聊天 \(item.chatCount) 条 · \(item.hasState ? "已有状态记录" : "默认状态（等待互动更新）")",
                            role: .caption,
                            color: KnockTokens.textTertiary,
                            lineLimit: 1
                        )
                    }
                    Spacer(minLength: KnockTokens.spacingS)
                    KnockBadge(text: item.mood, variant: .neutral)
                }
                KnockDivider()
                stateLine("情绪", item.emotion)
                stateLine("精力", "\(item.energyPercent)% · \(item.energyLabel)")
                ProgressView(value: Double(item.energyPercent), total: 100)
                    .tint(KnockTokens.electric)
                stateLine("心情", item.mood)
                stateLine("状态 / 动作", item.action)
                stateLine("社交电量", "\(item.socialBatteryPercent)% · \(item.socialBatteryLabel)")
            }
        }
    }

    private func stateLine(_ key: String, _ value: String) -> some View {
        HStack(alignment: .top, spacing: KnockTokens.spacingS) {
            KnockText(key, role: .caption, color: KnockTokens.textSecondary)
            Spacer(minLength: KnockTokens.spacingS)
            KnockText(value, role: .captionStrong)
                .multilineTextAlignment(.trailing)
        }
    }

    private var footerGroup: some View {
        KnockText(
            "说明：V2 的开关与设置只保存在本机；关闭后下一轮回复回到旧版。正式版与敲敲β各自保存自己的设置，不会互相覆盖。",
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

    private func reloadCharacters() {
        let json = AppGraphClient.shared.characterRuntimeStatesJson()
        guard let data = json.data(using: .utf8) else {
            characters = []
            loadError = "状态数据格式异常"
            return
        }
        do {
            let decoded = try JSONDecoder().decode([CharacterRuntimeStatusItem].self, from: data)
            let sorted = decoded.sorted {
                if $0.chatCount != $1.chatCount { return $0.chatCount > $1.chatCount }
                if $0.lastChatAt != $1.lastChatAt { return $0.lastChatAt > $1.lastChatAt }
                return $0.name < $1.name
            }
            characters = sorted
            loadError = ""
            lastRefreshedAt = Date()
        } catch {
            characters = []
            loadError = "状态数据读取失败，请稍后重试。"
        }
    }

    private static func timeText(_ date: Date) -> String {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        return formatter.string(from: date)
    }
}
