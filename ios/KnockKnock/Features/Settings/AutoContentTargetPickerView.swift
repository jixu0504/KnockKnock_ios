//
//  AutoContentTargetPickerView.swift
//  「仅指定代理人」分发对象选择器（0.6.0）
//
//  为什么独立成 sheet：代理人可能 60+ 位，若直接内联在「自动内容」页里，会把下方的
//  「免打扰时段」等设置挤到很远处，用户会以为设置项消失了。这里改成固定高度子页，
//  主页面只保留「已选 N 位 / 选择代理人」一行，页面结构保持稳定。
//

import SwiftUI

struct AutoContentTargetPickerView: View {
    @Environment(\.dismiss) private var dismiss

    /// 全量代理人（id + name）
    let roles: [(id: String, name: String)]
    /// 已选集合（双向绑定，Done 时由调用方保存）
    @Binding var selectedIds: Set<String>

    @State private var searchText: String = ""

    private var filtered: [(id: String, name: String)] {
        let keyword = searchText.trimmingCharacters(in: .whitespaces)
        guard !keyword.isEmpty else { return roles }
        return roles.filter { $0.name.localizedCaseInsensitiveContains(keyword) }
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                KnockSearchBar(placeholder: "搜索代理人", text: $searchText)
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingS)

                if filtered.isEmpty {
                    KnockEmptyState(
                        title: "没有匹配的代理人",
                        message: "换个关键词试试。",
                        systemImage: "magnifyingglass"
                    )
                } else {
                    ScrollView {
                        LazyVStack(spacing: KnockTokens.spacingS) {
                            ForEach(filtered, id: \.id) { role in
                                SettingsKnockToggleRow(
                                    title: role.name,
                                    detail: nil,
                                    footnote: nil,
                                    isOn: Binding(
                                        get: { selectedIds.contains(role.id) },
                                        set: { on in
                                            if on { selectedIds.insert(role.id) } else { selectedIds.remove(role.id) }
                                            SelfTestLog.add("automation target picker \(role.id)=\(on) total=\(selectedIds.count)")
                                        }
                                    )
                                )
                            }
                        }
                        .padding(.horizontal, KnockTokens.screenPadding)
                        .padding(.vertical, KnockTokens.spacingM)
                    }
                }

                HStack {
                    KnockText("已选 \(selectedIds.count) 位", role: .captionStrong)
                    Spacer()
                    Button("清空") { selectedIds.removeAll() }
                        .buttonStyle(.plain)
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(KnockTokens.textSecondary)
                    Button("完成") { dismiss() }
                        .buttonStyle(KnockPrimaryButtonStyle())
                        .frame(width: 96)
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.vertical, KnockTokens.spacingS)
                .background(KnockTokens.panelInset)
            }
            .background(AmbientBackground(parallax: 0, showsStandee: false))
            .navigationTitle("选择代理人")
            .navigationBarTitleDisplayMode(.inline)
        }
    }
}
