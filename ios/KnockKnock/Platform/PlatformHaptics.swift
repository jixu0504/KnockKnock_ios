//
//  PlatformHaptics.swift
//  触觉反馈平台抽象（计划书 v1.1 §7.2、§8「触觉 → 空实现」）。
//
//  iOS：`UIImpactFeedbackGenerator`（现有唯一调用点是自绘长按菜单的 `.light`）；
//  macOS：没有触感马达，一律空实现 —— 调用方零改动，也不需要 `#if`。
//

import Foundation

#if os(iOS)
import UIKit
#endif

enum PlatformHaptics {
    /// 撞击强度（与 `UIImpactFeedbackGenerator.FeedbackStyle` 一一对应，避免调用点依赖 UIKit 类型）。
    enum Impact {
        case light
        case medium
        case heavy
    }

    /// 一次撞击反馈（macOS 空实现）。
    static func impact(_ intensity: Impact = .light) {
        #if os(iOS)
        let generator = UIImpactFeedbackGenerator(style: style(for: intensity))
        generator.prepare()
        generator.impactOccurred()
        #endif
    }

    /// 选择器变化反馈（分段栏 / 滑块的轻微反馈；macOS 空实现）。
    static func selectionChanged() {
        #if os(iOS)
        UISelectionFeedbackGenerator().selectionChanged()
        #endif
    }

    #if os(iOS)
    private static func style(for intensity: Impact) -> UIImpactFeedbackGenerator.FeedbackStyle {
        switch intensity {
        case .light: return .light
        case .medium: return .medium
        case .heavy: return .heavy
        }
    }
    #endif
}