package com.rhodes.privatechat.shared.ui.util

/**
 * 头像 PNG 等比放大到 side×side（照片生成参考图 ≥512px 硬要求）。
 *
 * iOS 走 UIKit（UIGraphics 上下文），macOS 走 AppKit/CoreGraphics；返回 PNG 字节。
 * 解码失败返回 null，调用方回退原始字节。
 *
 * 0.7.0 E3 清理：原有 showToast / copyToClipboard / getClipboardText / shareText / minimizeApp
 * 五个 expect 在共享层与 Swift 侧都没有任何调用方（Swift 有自己的 PlatformPasteboard 等实现），
 * 已连同 iosMain 的 IosPlatformServices / IosServicesSelfTest 归档到 archive/ios-glue-unused/。
 */
expect fun upscaleAvatarPng(data: ByteArray, side: Int): ByteArray?
