//
//  PlatformPasteboard.swift
//  剪贴板平台抽象（计划书 v1.1 §7.2 / 参考文档 §4.8）。
//
//  现有调用点只做「写一段文字」（复制消息 / 复制显示段），macOS 没有 `UIPasteboard`，
//  统一走本文件；对外 API 刻意收窄到「字符串读写」，不加图片/多类型（用不到，别提前抽象）。
//
//  iOS：`UIPasteboard.general`；macOS：`NSPasteboard.general`（写入前必须 clearContents）。
//

import Foundation

#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

enum PlatformPasteboard {
    /// 读当前字符串（空串按 nil 处理，与两端语义对齐）。
    static func string() -> String? {
        #if os(iOS)
        let value = UIPasteboard.general.string
        #elseif os(macOS)
        let value = NSPasteboard.general.string(forType: .string)
        #endif
        guard let value, !value.isEmpty else { return nil }
        return value
    }

    /// 写字符串（覆盖剪贴板内容）。
    static func setString(_ text: String) {
        #if os(iOS)
        UIPasteboard.general.string = text
        #elseif os(macOS)
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.setString(text, forType: .string)
        #endif
    }

    /// 是否有可粘贴的字符串（粘贴入口启用态判定用）。
    static var hasString: Bool { string() != nil }
}