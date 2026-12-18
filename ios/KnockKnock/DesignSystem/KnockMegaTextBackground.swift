import SwiftUI

private struct KnockBackgroundMotionVisibleKey: EnvironmentKey {
    static let defaultValue = true
}

extension EnvironmentValues {
    var knockBackgroundMotionVisible: Bool {
        get { self[KnockBackgroundMotionVisibleKey.self] }
        set { self[KnockBackgroundMotionVisibleKey.self] = newValue }
    }
}

#if os(iOS)
import UIKit

struct KnockMegaTextBackground: View {
    var opacityScale: Double = 1

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.knockBackgroundMotionVisible) private var motionVisible
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.knockTextureEnabled) private var textureEnabled

    private var shouldAnimate: Bool {
#if DEBUG && targetEnvironment(simulator)
        if Bundle.main.bundleIdentifier == "com.xsbcjx.knockknock.beta",
           ProcessInfo.processInfo.arguments.contains("--qa-static-background") {
            return false
        }
#endif
        return motionVisible && scenePhase == .active && !reduceMotion
    }

    var body: some View {
        if textureEnabled && !reduceTransparency {
            MegaTextSurface(
                dark: colorScheme == .dark,
                animates: shouldAnimate
            )
            .opacity(min(1, opacityScale))
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
    }
}

private struct MegaTextSurface: UIViewRepresentable {
    let dark: Bool
    let animates: Bool

    func makeUIView(context: Context) -> MegaTextView { MegaTextView() }

    func updateUIView(_ view: MegaTextView, context: Context) {
        view.update(dark: dark, animates: animates)
    }
}

private final class MegaTextView: UIView {
    private static let darkTile = UIImage(named: "MegaTextDark")?.cgImage
    private static let lightTile = UIImage(named: "MegaTextLight")?.cgImage
    private let angled = CALayer()
    private let columns = CAReplicatorLayer()
    private let rows = CAReplicatorLayer()
    private let tile = CALayer()
    private var period: CGFloat = 0
    private var animates = false

    init() {
        super.init(frame: .zero)
        clipsToBounds = true
        isUserInteractionEnabled = false
        layer.addSublayer(angled)
        angled.addSublayer(columns)
        columns.addSublayer(rows)
        rows.addSublayer(tile)
        angled.setAffineTransform(CGAffineTransform(rotationAngle: -.pi / 4))
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) is unavailable") }

    func update(dark: Bool, animates: Bool) {
        tile.contents = dark ? Self.darkTile : Self.lightTile
        self.animates = animates
        updatePlayback()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        // SwiftUI may keep an offscreen tab alive while detaching its layers.
        columns.removeAnimation(forKey: "scroll")
        updatePlayback()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let scale = 0.72 * min(1, bounds.width / 760)
        let width = 849 * scale
        let height = 561 * scale
        guard width > 0, height > 0 else { return }
        let diagonal = hypot(bounds.width, bounds.height)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        angled.position = CGPoint(x: bounds.midX, y: bounds.midY)
        columns.instanceCount = Int(ceil(diagonal / width)) + 3
        columns.instanceTransform = CATransform3DMakeTranslation(width, 0, 0)
        rows.instanceCount = Int(ceil(diagonal / height)) + 2
        rows.instanceTransform = CATransform3DMakeTranslation(0, height, 0)
        tile.frame = CGRect(x: -diagonal / 2 - width, y: -diagonal / 2, width: width, height: height)
        if width != period {
            columns.removeAnimation(forKey: "scroll")
            period = width
        }
        updatePlayback()
        CATransaction.commit()
    }

    private func updatePlayback() {
        guard window != nil, animates, period > 0 else {
            columns.removeAnimation(forKey: "scroll")
            return
        }
        guard columns.animation(forKey: "scroll") == nil else { return }
        let scroll = CABasicAnimation(keyPath: "transform.translation.x")
        scroll.fromValue = 0
        scroll.toValue = period
        scroll.duration = Double(period) / 8
        let now = CACurrentMediaTime()
        scroll.beginTime = columns.convertTime(now, from: nil)
            - now.truncatingRemainder(dividingBy: scroll.duration)
        scroll.repeatCount = .infinity
        scroll.timingFunction = CAMediaTimingFunction(name: .linear)
        columns.add(scroll, forKey: "scroll")
    }
}
#else
//
//  KnockMegaTextBackground.swift
//  「敲敲」0.3.8 背景层：斜向滚动播放的大字块「ZENLESS ZONE ZERO」。
//
//  0.3.9 修订（用户反馈「滚动字块太小」）：
//  - **不再用 SwiftUI 文本排版**，改为 `UIGraphicsImageRenderer` 一次性把整句
//    以超大字号（260 / 300 / 420pt）**绘制成位图**，再对位图做平铺 + offset 动画。
//    原因：SwiftUI 里 `Text` 受布局与字号上限影响，实测不够大；位图方案可以任意放大且更省性能
//    （每帧只改变换矩阵，不重排文字）。
//  - 三行字块尺寸明显加大，旋转 -17° 斜向铺满整屏，低对比、作为背景纹理。
//
//  纪律：
//  - 纯色字形绘制，**不用模糊/渐变**（敲敲体系禁止）；
//  - 位图按 (文案, 字号, 颜色, 深色) 缓存，只绘制一次；
//  - `减弱动态效果` → 停止滚动（保留静态字块）；
//  - `降低透明度` 或全局纹理关闭 → 整层隐藏，只留纯色底。
//

import SwiftUI
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

struct KnockMegaTextBackground: View {
    /// 字块文案（默认按参考图使用 ZENLESS ZONE ZERO）。
    var phrase: String = "ZENLESS ZONE ZERO"
    /// 字块整体不透明度倍率（默认 1）。桌面端窗口小、面板压在上面，需要更强的字块才看得出背景层。
    var opacityScale: Double = 1

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.knockTextureEnabled) private var textureEnabled

    /// 深色底：暗灰字块（不再用纯白，避免抢眼）
    private static let darkInk = UIColor(white: 0.50, alpha: 1.0)
    /// 浅色底：浅灰字块
    private static let lightInk = UIColor(white: 0.62, alpha: 1.0)
    private static let darkOpacity: Double = 0.10
    private static let lightOpacity: Double = 0.10

    /// 固定大字号（用户要求「调大字号」）。行距比字高小，靠大字形填满屏幕。
    private static let uniformFontSize: CGFloat = 560
    /// 行数：4 行，行距 = 屏高/4（明显小于字高 → 紧密铺排）
    private static let targetRowCount = 4
    /// 大写字母实际视觉高度 ÷ 字号（PingFang Black 全大写约 0.74）。
    private static let capHeightRatio: CGFloat = 0.74

    struct Layer: Hashable {
        let centerY: CGFloat
        let fontSize: CGFloat
        let duration: Double
        let opacityScale: Double
    }

    /// 固定字号 + 紧密行距排版：
    /// - 行距 = 屏高 / 行数（明显小于字高，形成密集层叠的斜向大字带）；
    /// - 首尾各溢出半行，避免上下边缘露白。
    static func layers(fittingHeight h: CGFloat) -> [Layer] {
        let rows = max(2, targetRowCount)
        let slot = h / CGFloat(rows)
        let durations: [Double] = [300, 205, 260, 175]
        let scales: [Double] = [0.8, 0.95, 0.85, 0.95]
        return (0..<rows).map { index in
            Layer(
                centerY: slot * (CGFloat(index) + 0.5),
                fontSize: uniformFontSize,
                duration: durations[index % durations.count],
                opacityScale: scales[index % scales.count]
            )
        }
    }

    private var isVisible: Bool { textureEnabled && !reduceTransparency }
    private var isDark: Bool { colorScheme == .dark }

    var body: some View {
        GeometryReader { proxy in
            if isVisible {
                let h = proxy.size.height
                // 统一字号 + 按字形高度排版：行距 = 字高 × 完全不重叠系数，
                // 行数由屏高自动算出（3 行），使字块**铺满整屏且互不重叠**。
                ZStack {
                    ForEach(Array(Self.layers(fittingHeight: h).enumerated()), id: \.offset) { index, layer in
                        band(
                            fontSize: layer.fontSize,
                            opacity: (isDark ? Self.darkOpacity : Self.lightOpacity)
                                * layer.opacityScale
                                * opacityScale,
                            duration: layer.duration,
                            y: layer.centerY,
                            centerX: proxy.size.width / 2
                        )
                    }
                }
            }
        }
        .clipped()
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func band(
        fontSize: CGFloat,
        opacity: Double,
        duration: Double,
        y: CGFloat,
        centerX: CGFloat
    ) -> some View {
        MegaDrawnRow(
            phrase: phrase,
            fontSize: fontSize,
            color: (isDark ? Self.darkInk : Self.lightInk).withAlphaComponent(opacity),
            duration: duration,
            animate: !reduceMotion
        )
        // 斜向：整行沿 -17° 排列；宽度给足，避免旋转后左右露白
        .rotationEffect(.degrees(-17))
        .frame(height: fontSize * 1.35)
        // 居中基准用**自身容器宽度**（旧实现取 UIScreen.main.bounds.width，
        // 在非全屏的宿主里会把字块整体推偏，Mac 分栏窗口尤其明显）
        .position(x: centerX, y: y)
    }
}

// MARK: - 位图绘制

private enum KnockMegaTextRenderer {
    private static let cache = NSCache<NSString, UIImage>()

    /// 把整句按指定字号绘制成位图（白色/黑色纯色字形，无模糊无描边）。
    static func image(phrase: String, fontSize: CGFloat, color: UIColor) -> UIImage? {
        let key = "\(phrase)|\(fontSize)|\(color.description)" as NSString
        if let cached = cache.object(forKey: key) { return cached }

        let font = UIFont.systemFont(ofSize: fontSize, weight: .black)
        let attributes: [NSAttributedString.Key: Any] = [
            .font: font,
            .foregroundColor: color,
            .kern: fontSize * 0.006,
        ]
        let string = NSAttributedString(string: phrase, attributes: attributes)
        let bound = string.size()
        // 上下各留 8% 余量，避免重音字形被裁
        let padding = fontSize * 0.12
        let size = CGSize(width: ceil(bound.width) + padding * 2,
                          height: ceil(bound.height) + padding * 2)

        let format = UIGraphicsImageRendererFormat()
        format.opaque = false
        format.scale = 3
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        let image = renderer.image { _ in
            string.draw(at: CGPoint(x: padding, y: padding))
        }
        cache.setObject(image, forKey: key)
        return image
    }
}

// MARK: - 单行无缝滚动

private struct MegaDrawnRow: View {
    let phrase: String
    let fontSize: CGFloat
    let color: UIColor
    let duration: Double
    let animate: Bool

    @State private var offset: CGFloat = 0
    @State private var didStart = false

    private var spacing: CGFloat { fontSize * 0.18 }

    var body: some View {
        if let image = KnockMegaTextRenderer.image(phrase: phrase, fontSize: fontSize, color: color) {
            let unitWidth = image.size.width / image.scale
            let unitHeight = image.size.height / image.scale
            HStack(spacing: spacing) {
                ForEach(0..<5, id: \.self) { _ in
                    Image(uiImage: image)
                        .resizable()
                        .frame(width: unitWidth, height: unitHeight)
                }
            }
            .fixedSize()
            .offset(x: offset)
            .animation(
                animate && didStart
                    ? .linear(duration: duration).repeatForever(autoreverses: false)
                    : nil,
                value: offset
            )
            .onAppear {
                guard animate, !didStart else { return }
                didStart = true
                offset = 0
                // 位移 = 一份位图宽 + 间距 → 无缝循环
                offset = -(unitWidth + spacing)
            }
        }
    }
}
#endif
