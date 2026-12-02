package com.rhodes.privatechat.shared.ui.util

expect fun showToast(message: String)

expect fun copyToClipboard(text: String)

expect fun getClipboardText(): String?

expect fun shareText(text: String)

expect fun minimizeApp()

/**
 * 头像 PNG 等比放大到 side×side（照片生成参考图 ≥512px 硬要求）。
 *
 * iOS 走 UIKit（UIGraphics 上下文），macOS 走 AppKit/CoreGraphics；返回 PNG 字节。
 * 解码失败返回 null，调用方回退原始字节。
 */
expect fun upscaleAvatarPng(data: ByteArray, side: Int): ByteArray?
