//
//  KnockMacCompat.swift
//  macOS 兼容层（计划书 v1.1 §7.2 / §6-P3）。
//
//  本文件是整个 P3 的主战场：**iOS target 不编译这里的任何一行**（文件级 `#if os(macOS)`
//  之外只有两个 `@ViewBuilder` 转发，iOS 分支与改动前逐字等价）。
//
//  覆盖（按计划书 §7.2「职责」表逐条落地）：
//  - 类型别名：`UIImage` / `UIColor` / `UIFont` → `NSImage` / `NSColor` / `NSFont`
//    （保住 60 处 `UIImage`、28 处 `UIColor`、12 处 `UIFont` 调用点零改动）；
//  - SwiftUI 桥：`Image(uiImage:)` → `Image(nsImage:)`、`Color(uiColor:)`、`UIColor(String)`；
//  - 位图：`UIGraphicsImageRenderer` / `Format`（`NSBitmapImageRep` + `NSGraphicsContext`，CG 坐标）、
//    `UIBezierPath`（`NSBezierPath` 扩展）、`NSImage.cgImage` / `pngData` / `jpegData`；
//  - 字体度量：`UIFontMetrics`（恒等）+ `UIContentSizeCategory` + `UITraitCollection` + `UIFont.TextStyle`；
//  - 工具栏 / 全屏：`.knockHideToolbar()` / `.knockHideTabBar()` / `.knockFullScreen(...)`；
//  - 输入修饰符：`.keyboardType(_:)` / `.textInputAutocapitalization(_:)` / `.autocorrectionDisabled(_:)` no-op；
//  - 应用/窗口：`UIPasteboard`（转发 `NSPasteboard`）、`UIApplication` / `UIResponder` / `UIScreen` /
//    `UIWindowScene` / `UIWindow` 空实现（键盘通知永不触发，Mac 不需要键盘避让）。
//
//  iOS 分支只放「两端调用点零差异」的修饰符转发，iOS 行为与改动前完全一致。
//

import SwiftUI

#if os(macOS)
import AppKit
#endif

// MARK: - 工具栏 / 全屏修饰符（两端同名，调用点零改动）

extension View {
    /// 隐藏系统导航栏（iOS）；macOS 没有该导航栏，空实现。
    @ViewBuilder
    func knockHideToolbar() -> some View {
        #if os(iOS)
        self.toolbar(.hidden, for: .navigationBar)
        #else
        self
        #endif
    }

    /// 隐藏系统 TabBar（iOS）；macOS 的标签页由 SwiftUI 自行渲染，空实现。
    @ViewBuilder
    func knockHideTabBar() -> some View {
        #if os(iOS)
        self.toolbar(.hidden, for: .tabBar)
        #else
        self
        #endif
    }

    /// 全屏呈现：iOS `fullScreenCover`；macOS 退化为 `sheet`（没有全屏模态语义）。
    @ViewBuilder
    func knockFullScreen<Item: Identifiable, Content: View>(
        item: Binding<Item?>,
        onDismiss: (() -> Void)? = nil,
        @ViewBuilder content: @escaping (Item) -> Content
    ) -> some View {
        #if os(iOS)
        self.fullScreenCover(item: item, onDismiss: onDismiss, content: content)
        #else
        self.sheet(item: item, onDismiss: onDismiss, content: content)
        #endif
    }

    /// 全屏呈现（Bool 版）。
    @ViewBuilder
    func knockFullScreen<Content: View>(
        isPresented: Binding<Bool>,
        onDismiss: (() -> Void)? = nil,
        @ViewBuilder content: @escaping () -> Content
    ) -> some View {
        #if os(iOS)
        self.fullScreenCover(isPresented: isPresented, onDismiss: onDismiss, content: content)
        #else
        self.sheet(isPresented: isPresented, onDismiss: onDismiss, content: content)
        #endif
    }
}

#if os(macOS)

// MARK: - 类型别名（UIKit → AppKit）

typealias UIImage = NSImage
typealias UIColor = NSColor
typealias UIFont = NSFont

// MARK: - SwiftUI 桥

extension Image {
    /// macOS 上 `Image(uiImage:)` 直接转 `Image(nsImage:)`（保住既有调用点）。
    init(uiImage: NSImage) {
        self.init(nsImage: uiImage)
    }
}

extension Color {
    /// `Color(uiColor:)` 的 macOS 同名桥（`rhodesHex` 的动态颜色走这里）。
    init(uiColor: NSColor) {
        self.init(nsColor: uiColor)
    }
}

// MARK: - 颜色：`UIColor(named:)` / `UIColor(r:g:b:a:)` 与 AppKit 同名不同参

extension NSColor {
    /// macOS 用 `NSColor(named:)`（参数是 `NSColor.Name`），这里保住 `UIColor(named:)` 的 String 口径。
    convenience init?(named name: String) {
        self.init(named: NSColor.Name(name))
    }

    /// UIKit 的 `UIColor(red:green:blue:alpha:)` 在 AppKit 是 `deviceRed:`；
    /// 设计 token 一率用 sRGB 数值，用 `deviceRed:` 与 iOS 观感一致。
    convenience init(red: CGFloat, green: CGFloat, blue: CGFloat, alpha: CGFloat) {
        self.init(deviceRed: red, green: green, blue: blue, alpha: alpha)
    }

    /// UIKit `UIColor { trait in ... }` 的动态颜色构造（`GlassTokens.rhodesHex` 用）。
    /// AppKit 侧对应 `NSColor(name:dynamicProvider:)`，provider 的 `appearance` 用
    /// `bestMatch(from:)` 判深浅，与 `trait.userInterfaceStyle == .dark` 同义。
    static func knockDynamic(build: @escaping (DynamicColorTraits) -> NSColor) -> NSColor {
        NSColor(name: nil) { appearance in
            let match = appearance.bestMatch(from: [.aqua, .darkAqua])
            return build(DynamicColorTraits(isDark: match == .darkAqua))
        }
    }
}

/// 动态颜色的深浅输入（对齐 `UITraitCollection.userInterfaceStyle`）。
struct DynamicColorTraits {
    let isDark: Bool

    var userInterfaceStyle: KnockUserInterfaceStyle {
        isDark ? .dark : .light
    }
}

enum KnockUserInterfaceStyle {
    case light
    case dark
}

// MARK: - 位图渲染：`UIGraphicsImageRenderer` → `NSBitmapImageRep` + `NSGraphicsContext`

/// 渲染配置。`scale` 在 macOS 上是**像素倍率**（与 UIKit 同义）：
/// `scale = 1` 时 `cgContext` 的 1 用户单位 = 1 像素（`KnockTexture` / `PlatformImage` 依赖这一点）。
final class UIGraphicsImageRendererFormat {
    var scale: CGFloat = 1
    var opaque: Bool = false
    var prefersExtendedRange: Bool = false

    init() {}

    static func `default`() -> UIGraphicsImageRendererFormat {
        UIGraphicsImageRendererFormat()
    }
}

/// 离屏位图渲染器。
///
/// 关键约束：`image { context in ... }` 闭包里的 `context.cgContext` 必须是**CG 坐标**
/// （原点左上、y 向下），且 1 用户单位 = 1 像素 —— 否则 `KnockTexture` 的旋转/填充、
/// `KnockMegaTextBackground` 的 `NSString.draw(at:)` 都会上下颠倒。
/// 实现方式是 `NSBitmapImageRep` 直接包一层 `CGContext`，绕开 `NSGraphicsContext` 的翻转矩阵。
final class UIGraphicsImageRenderer {
    /// 渲染上下文：暴露 `cgContext` 与 `fill(_:)`（`KnockTexture` 棋盘格用到）。
    final class Context {
        let cgContext: CGContext

        init(_ cgContext: CGContext) {
            self.cgContext = cgContext
        }

        /// 用当前填充色填一个矩形（UIKit 同义：`context.fill(rect)`）。
        func fill(_ rect: CGRect) {
            cgContext.fill(rect)
        }
    }

    let format: UIGraphicsImageRendererFormat
    let size: CGSize

    init(size: CGSize, format: UIGraphicsImageRendererFormat = UIGraphicsImageRendererFormat()) {
        self.size = size
        self.format = format
    }

    /// 在指定区域渲染并返回图片（`actions` 内绘制，返回结果已落地为位图，不持有上下文）。
    ///
    func image(actions: (Context) -> Void) -> UIImage {
        render(actions)
    }

    /// 渲染核心（唯一的实现体）。
    private func render(_ actions: (Context) -> Void) -> UIImage {
        let scale = format.scale > 0 ? format.scale : 1
        let pixelWidth = max(1, Int((size.width * scale).rounded()))
        let pixelHeight = max(1, Int((size.height * scale).rounded()))
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue

        guard let context = CGContext(
            data: nil,
            width: pixelWidth,
            height: pixelHeight,
            bitsPerComponent: 8,
            bytesPerRow: 0,
            space: colorSpace,
            bitmapInfo: bitmapInfo
        ) else {
            return UIImage(size: size)
        }

        context.scaleBy(x: scale, y: scale)
        if format.opaque {
            context.setFillColor(CGColor(gray: 0, alpha: 1))
            context.fill(CGRect(origin: .zero, size: size))
        }

        let state = NSGraphicsContext(cgContext: context, flipped: true)
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = state
        actions(Context(context))
        NSGraphicsContext.current?.flushGraphics()
        NSGraphicsContext.restoreGraphicsState()

        guard let cgImage = context.makeImage() else {
            return UIImage(size: size)
        }
        return NSImage(cgImage: cgImage, size: NSSize(width: size.width, height: size.height))
    }
}

// MARK: - 图像：`UIImage` 专属方法在 NSImage 上补齐

extension NSImage {
    /// 首选位图表示（`draw` / 裁剪 / 编解码统一入口）。
    var knockCGImage: CGImage? {
        cgImage(forProposedRect: nil, context: nil, hints: nil)
    }

    /// UIKit `UIImage.scale`（1x / 2x / 3x）。macOS 没有这个属性：
    /// 这里用「点尺寸 ÷ 位图像素宽」反推，1x 渲染的位图自然得到 1，
    /// `KnockMegaTextBackground` 的 `image.size.width / image.scale` 据此还原像素宽。
    var scale: CGFloat {
        guard let rep = representations.first, rep.pixelsWide > 0, size.width > 0 else { return 1 }
        let ratio = CGFloat(rep.pixelsWide) / size.width
        return ratio > 0 ? ratio : 1
    }

    /// UIKit `renderer.image { }` 的返回值会被直接拿去 `pngData()` / `jpegData()`；
    /// AppKit 的 `NSImage.tiffRepresentation` 对 CGImage 构造的图片可能为 nil，这里统一走 CGImage。
    ///
    /// **注意（踩过的坑）**：NSImage 上没有 `pngData()` 方法，如果这里声明成 `var pngData`，
    /// 调用点 `image.pngData()` 会被 Swift 解析成「把返回值当函数调」而不是「成员不存在」，
    /// 报错信息是误导性的 `cannot call value of non-function type 'Data?'`。
    /// 因此 macOS 主动作名用 `knockPNGData`（属性），调用点加 `#if os(macOS)` 分支。
    var knockPNGData: Data? {
        guard let cgImage = knockCGImage else {
            return tiffRepresentation.flatMap { NSBitmapImageRep(data: $0)?.representation(using: .png, properties: [:]) }
        }
        return NSBitmapImageRep(cgImage: cgImage).representation(using: .png, properties: [:])
    }

    /// UIKit `jpegData(compressionQuality:)` 的 macOS 同名实现。
    func jpegData(compressionQuality: CGFloat) -> Data? {
        let properties: [NSBitmapImageRep.PropertyKey: Any] = [.compressionFactor: compressionQuality]
        guard let cgImage = knockCGImage else {
            return tiffRepresentation.flatMap {
                NSBitmapImageRep(data: $0)?.representation(using: .jpeg, properties: properties)
            }
        }
        return NSBitmapImageRep(cgImage: cgImage).representation(using: .jpeg, properties: properties)
    }
}

extension NSImage {
    /// `UIImage(cgImage:scale:orientation:)` 的 macOS 对应物。
    /// `orientation` 在 macOS 侧没有对应概念（CGImage 已是正立位图），故只接 scale 语义。
    convenience init(knockCGImage cgImage: CGImage) {
        self.init(cgImage: cgImage, size: NSSize(width: cgImage.width, height: cgImage.height))
    }
}

// MARK: - 路径：`UIBezierPath` 圆角矩形（`KnockTexture` 的迷彩块面）

/// UIKit `UIBezierPath` 在 AppKit 是 `NSBezierPath`，且没有 `init(roundedRect:cornerRadius:)`。
/// 这里只补本项目用到的「填充一个圆角矩形」语义（macOS 10.14+ 的 `roundedRect` 与 UIKit 同义）。
typealias UIBezierPath = NSBezierPath

extension NSBezierPath {
    convenience init(roundedRect rect: CGRect, cornerRadius: CGFloat) {
        self.init(roundedRect: rect, xRadius: cornerRadius, yRadius: cornerRadius)
    }
}

// MARK: - 字体度量（恒等实现 · macOS 固定字号）

/// Dynamic Type 档位（macOS 无系统级档位，保留常量以免调用点写死）。
enum UIContentSizeCategory: String {
    case extraSmall
    case small
    case medium
    case large
    case extraLarge
    case extraExtraLarge
    case extraExtraExtraLarge
    case accessibilityMedium
    case accessibilityLarge
    case accessibilityExtraLarge
    case accessibilityExtraExtraLarge
    case accessibilityExtraExtraExtraLarge

    /// 系统默认档（与原 `.large` 一致）。
    static let defaultCategory: UIContentSizeCategory = .large
}

/// 最小化的 trait 集合：只携带动态字体档位。
struct UITraitCollection {
    var preferredContentSizeCategory: UIContentSizeCategory = .defaultCategory

    init(preferredContentSizeCategory: UIContentSizeCategory) {
        self.preferredContentSizeCategory = preferredContentSizeCategory
    }
}

/// `UIFontMetrics` 恒等实现：`scaledValue` 原样返回（Mac 不缩放字号）。
final class UIFontMetrics {
    init(forTextStyle textStyle: UIFont.TextStyle) {}

    func scaledValue(for value: CGFloat, compatibleWith traits: UITraitCollection? = nil) -> CGFloat {
        value
    }
}

// MARK: - 剪贴板（转发 NSPasteboard）

/// `UIPasteboard.general.string` 的 macOS 同名转发（现有复制调用点零改动）。
final class UIPasteboard {
    static let general = UIPasteboard()

    private init() {}

    var string: String? {
        get { NSPasteboard.general.string(forType: .string) }
        set {
            NSPasteboard.general.clearContents()
            guard let newValue else { return }
            NSPasteboard.general.setString(newValue, forType: .string)
        }
    }
}

// MARK: - 应用 / 窗口 / 响应者 / 屏幕（空实现）

/// 窗口场景占位：只为 `$0 as? UIWindowScene` 这类写法能编译（恒为空）。
final class UIWindowScene {
    var windows: [UIWindow] = []
}

/// 窗口占位：`GlassInputBar` 用它读底部安全区（Mac 无键盘避让需求，恒 0）。
final class UIWindow {
    var frame: CGRect = .zero
    var isKeyWindow: Bool { false }
    var safeAreaInsets: NSEdgeInsets { NSEdgeInsets() }
}

/// 响应者占位：`resignFirstResponder` 由 `NSResponder` 直接提供（`#selector` 同名可用）。
class UIResponder: NSResponder {
    /// 键盘通知名占位：macOS 永不触发（Mac 不需要键盘避让）。
    static let keyboardWillShowNotification = Notification.Name("knock.mac.noop.keyboardWillShow")
    static let keyboardWillHideNotification = Notification.Name("knock.mac.noop.keyboardWillHide")
    static let keyboardFrameEndUserInfoKey = "UIKeyboardFrameEndUserInfoKey"
}

/// 应用占位：没有 `UIApplication` 生命周期，焦点/安全区查询一律空。
final class UIApplication {
    static let shared = UIApplication()

    private init() {}

    /// 恒为空：`compactMap { $0 as? UIWindowScene }` 之后自然无结果 → 底部安全区按 0 处理。
    var connectedScenes: [AnyObject] { [] }

    /// 转发到 AppKit 的响应链（`resignFirstResponder` 收起输入焦点）。
    @discardableResult
    func sendAction(_ action: Selector, to target: Any?, from sender: Any?, for event: Any?) -> Bool {
        NSApp.sendAction(action, to: target, from: sender)
    }
}

/// 屏幕占位：取主屏可视区域（`UIScreen.main.bounds` 调用点用）。
final class UIScreen {
    static let main = UIScreen()

    private init() {}

    var bounds: CGRect { NSScreen.main?.visibleFrame ?? .zero }
}

// MARK: - 输入修饰符（macOS no-op）

/// `TextInputAutocapitalization` 占位：SwiftUI 的这个类型只在 iOS 系 SDK 里存在，
/// macOS 上补同名枚举承接 `.never` / `.sentences` 等取值（行为一律 no-op）。
enum TextInputAutocapitalization {
    case never
    case words
    case sentences
    case characters
}

/// `UIKeyboardType` 占位：`SettingsKnockField` 的构造参数与 3 处 `keyboardType: .URL` 用它，
/// Mac 没有软键盘，取值只做透传。
enum UIKeyboardType {
    case `default`
    case asciiCapable
    case URL
    case emailAddress
    case numberPad
    case decimalPad
    case phonePad
    case webSearch
}

extension View {
    /// 软键盘类型（iOS 有、macOS 无软键盘）：macOS 空实现。
    func keyboardType(_ type: UIKeyboardType) -> some View {
        self
    }

    /// 首字母大写策略：macOS 无软键盘，空实现。
    func textInputAutocapitalization(_ style: TextInputAutocapitalization) -> some View {
        self
    }

}

// MARK: - iOS 26 新外观 API（macOS 无对应物，仅 macOS 侧补 no-op）

#if os(macOS)
extension View {
    /// iOS 26+ 关闭滚动边缘玻璃效果；macOS 空实现（Mac 没有该效果，也不需要关）。
    /// 调用点是 `ChatView` 里仍保留 iOS 版本实现的 `knockScrollEdgeEffectHidden()`，
    /// 以及本文件下游 helpers；iOS 侧同名实现位于 `ChatView.swift`，此处不得重复声明。
    func knockScrollEdgeEffectHidden(_ hidden: Bool = true) -> some View {
        self
    }

    /// iOS 26+ 固定纯色工具条背景（兜底自定义顶栏）；macOS 空实现。
    func knockToolbarBackgroundHiddenCompat() -> some View {
        self
    }
}
#endif

#endif