//
//  KnockMegaTextBackground.swift
//  「敲敲」0.3.8 背景层：斜向滚动播放的大字块「ZENLESS ZONE ZERO」。
//
//  设计依据（用户提供的参考图）：
//  - 深色底上有**斜向**（自左下向右上）排列的超大号英文标题块，低对比、作为纹理存在；
//  - 字块会缓慢**沿自身方向滚动**（近似无缝循环），不抢内容；
//  - 多行不同字号/透明度/速度，形成前后层次（近大远小、近快远慢）。
//
//  纪律：
//  - 纯 `Text` 实体渲染，**不用模糊/渐变**（敲敲体系禁止）；
//  - 仅变换 offset，不做逐帧重排（性能友好）；一行只测量一次宽度；
//  - `减弱动态效果` → 停止滚动（保留静态字块轮廓）；
//  - `降低透明度` 或全局纹理关闭 → 整个字块层隐藏，只留纯色底。
//

import SwiftUI

struct KnockMegaTextBackground: View {
    /// 字块文案（默认按参考图使用 ZENLESS ZONE ZERO）。
    var phrase: String = "ZENLESS ZONE ZERO"

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.knockTextureEnabled) private var textureEnabled

    private var isVisible: Bool { textureEnabled && !reduceTransparency }
    private var isDark: Bool { colorScheme == .dark }

    /// 深色底用白字（低透明度），浅色底用黑字（更低透明度），避免压住正文。
    private var ink: Color {
        isDark ? Color.white : Color.black
    }

    var body: some View {
        GeometryReader { proxy in
            if isVisible {
                let w = proxy.size.width
                let h = proxy.size.height
                ZStack {
                    // 三条字块带：大→中→小，透明度递增（越小越淡），速度错开
                    band(fontSize: 132, opacity: isDark ? 0.10 : 0.055, duration: 150, y: h * 0.20, width: w)
                    band(fontSize: 84, opacity: isDark ? 0.075 : 0.045, duration: 210, y: h * 0.50, width: w)
                    band(fontSize: 168, opacity: isDark ? 0.06 : 0.035, duration: 120, y: h * 0.82, width: w)
                }
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func band(fontSize: CGFloat, opacity: Double, duration: Double, y: CGFloat, width: CGFloat) -> some View {
        MegaTextRow(
            phrase: phrase,
            fontSize: fontSize,
            color: ink.opacity(opacity),
            duration: duration,
            animate: !reduceMotion
        )
        // 斜向：文本沿 -17° 排列，整体略超出屏幕左右边界以免旋转后露白
        .rotationEffect(.degrees(-17))
        .frame(width: width * 1.35, height: fontSize * 1.5)
        .position(x: width / 2, y: y)
    }
}

/// 单条无缝循环字块：重复 N 份文案，按「一份 + 间距」的整数倍位移，循环即无痕。
private struct MegaTextRow: View {
    let phrase: String
    let fontSize: CGFloat
    let color: Color
    let duration: Double
    let animate: Bool

    @State private var unitWidth: CGFloat = 0
    @State private var offset: CGFloat = 0

    private var spacing: CGFloat { fontSize * 0.85 }
    private let repeatCount = 5

    var body: some View {
        HStack(spacing: spacing) {
            ForEach(0..<repeatCount, id: \.self) { _ in
                label
            }
        }
        .fixedSize()
        .offset(x: offset)
        .animation(
            animate && unitWidth > 0
                ? .linear(duration: duration).repeatForever(autoreverses: false)
                : nil,
            value: offset
        )
        .onAppear {
            guard animate, unitWidth > 0 else { return }
            offset = -(unitWidth + spacing)
        }
    }

    private var label: some View {
        Text(phrase)
            .font(.system(size: fontSize, weight: .black))
            .kerning(fontSize * 0.03)
            .foregroundStyle(color)
            .fixedSize()
            .background {
                // 只测一次单份宽度：位移量 = 一份宽度 + 间距，恰好是无缝循环步长
                GeometryReader { g in
                    Color.clear
                        .onAppear { if unitWidth == 0 { unitWidth = g.size.width } }
                }
            }
    }
}