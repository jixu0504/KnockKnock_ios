@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.ui.util

import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.security.toNSData
import platform.AppKit.NSApplication
import platform.AppKit.NSBitmapImageFileType
import platform.AppKit.NSBitmapImageRep
import platform.AppKit.NSDeviceRGBColorSpace
import platform.AppKit.NSGraphicsContext
import platform.AppKit.NSImage
import platform.AppKit.NSPasteboard
import platform.AppKit.NSPasteboardTypeString
import platform.AppKit.NSSharingServicePicker
import platform.AppKit.representationUsingType
import platform.Foundation.NSMakeRect
import platform.Foundation.NSMaxYEdge
import platform.Foundation.NSOperationQueue

/**
 * macOS 平台工具 actual 实现（对应 [PlatformUtils] 的 6 个 expect）。
 *
 * 线程约定：剪贴板可任意线程；分享面板在主队列（AppKit 视图上下文）。
 */
actual fun showToast(message: String) {
    // macOS 无系统级轻提示；Swift 侧自绘 HUD，共享层 no-op
}

actual fun copyToClipboard(text: String) {
    val pasteboard = NSPasteboard.generalPasteboard
    pasteboard.clearContents()
    pasteboard.setString(text, forType = NSPasteboardTypeString)
}

actual fun getClipboardText(): String? =
    NSPasteboard.generalPasteboard.stringForType(NSPasteboardTypeString)

/** 系统分享（NSSharingServicePicker，锚到 keyWindow 内容视图左上角）。 */
actual fun shareText(text: String) {
    if (text.isEmpty()) return
    NSOperationQueue.mainQueue.addOperationWithBlock {
        val anchor = NSApplication.sharedApplication.keyWindow?.contentView ?: return@addOperationWithBlock
        NSSharingServicePicker(items = listOf(text)).showRelativeToRect(
            rect = NSMakeRect(0.0, 0.0, 1.0, 1.0),
            ofView = anchor,
            preferredEdge = NSMaxYEdge,
        )
    }
}

actual fun minimizeApp() {
    // Swift 侧走 NSWindow.miniaturize（⌘M），共享层 no-op
}

/** AppKit 放大：NSBitmapImageRep + NSGraphicsContext 重绘到 side×side 后编码 PNG。 */
actual fun upscaleAvatarPng(data: ByteArray, side: Int): ByteArray? {
    val image = NSImage(data = data.toNSData() ?: return null) ?: return null
    val rep = NSBitmapImageRep(
        bitmapDataPlanes = null,
        pixelsWide = side.toLong(),
        pixelsHigh = side.toLong(),
        bitsPerSample = 8,
        samplesPerPixel = 4,
        hasAlpha = true,
        isPlanar = false,
        colorSpaceName = NSDeviceRGBColorSpace,
        bytesPerRow = 0,
        bitsPerPixel = 0,
    ) ?: return null
    NSGraphicsContext.saveGraphicsState()
    val context = NSGraphicsContext.graphicsContextWithBitmapImageRep(rep) ?: return null
    NSGraphicsContext.currentContext = context
    image.drawInRect(NSMakeRect(0.0, 0.0, side.toDouble(), side.toDouble()))
    NSGraphicsContext.restoreGraphicsState()
    return rep.representationUsingType(
        NSBitmapImageFileType.NSBitmapImageFileTypePNG,
        emptyMap<Any?, Any?>(),
    )?.toByteArray()
}