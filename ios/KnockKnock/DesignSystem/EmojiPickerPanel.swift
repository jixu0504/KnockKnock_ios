//
//  EmojiPickerPanel.swift
//  表情选择面板的「非弹窗」形态：浮在输入栏上方，随输入栏一起贴在聊天区底部。
//
//  为什么需要两份形态：
//  - iOS 用 `EmojiPickerSheet`（`.sheet` + detents），符合触屏从底部升起的习惯；
//  - macOS 用本组件（输入栏上方的内联面板），点表情按钮时在聊天框附近向上展开，
//    而不是弹出独立窗口——桌面端弹窗会打断输入焦点，且被系统窗口管理接管。
//
//  内容与 `EmojiPickerSheet` 共用同一套 `EmojiItem` 目录与 44pt 网格，
//  只是去掉 sheet 的取消按钮与 presentation 修饰符（点外部/再点表情按钮收起）。
//

import SwiftUI

struct EmojiPickerPanel: View {
    @EnvironmentObject private var environment: AppEnvironment

    var onPick: (EmojiItem) -> Void
    var onClose: () -> Void

    private var emojis: [EmojiItem] { environment.bridge.emojiCatalog() }

    private let columns = [GridItem(.adaptive(minimum: 44, maximum: 56), spacing: KnockTokens.spacingS)]

    /// 面板最大高度：约 5 行表情，超出后内部滚动。
    private let maxHeight: CGFloat = 236

    var body: some View {
        VStack(spacing: 0) {
            header
            ScrollView {
                LazyVGrid(columns: columns, spacing: KnockTokens.spacingS) {
                    ForEach(emojis) { emoji in
                        Button {
                            onPick(emoji)
                        } label: {
                            EmojiImage(assetName: emoji.assetName, size: 40)
                                .frame(width: 48, height: 48)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("表情：\(emoji.label)，\(emoji.detail)")
                    }
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.top, KnockTokens.spacingS)
                .padding(.bottom, KnockTokens.spacingM)
            }
            .scrollIndicators(.hidden)
            .frame(maxHeight: maxHeight)
        }
        .background(KnockTokens.panel)
        .overlay {
            RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
        .clipShape(RoundedRectangle(cornerRadius: KnockTokens.panelRadius, style: .continuous))
        .shadow(color: .black.opacity(0.35), radius: 18, y: 6)
        .accessibilityElement(children: .contain)
    }

    private var header: some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockText("选择表情", role: .sectionTitle, lineLimit: 1)
            Spacer(minLength: 0)
            Button(action: onClose) {
                Image(systemName: "xmark")
                    .font(.system(size: 12, weight: .heavy))
                    .foregroundStyle(KnockTokens.textSecondary)
                    .frame(width: 28, height: 28)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("收起表情面板")
        }
        .padding(.horizontal, KnockTokens.screenPadding)
        .padding(.vertical, KnockTokens.spacingS)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(KnockTokens.stroke)
                .frame(height: KnockTokens.hairline)
                .accessibilityHidden(true)
        }
    }
}