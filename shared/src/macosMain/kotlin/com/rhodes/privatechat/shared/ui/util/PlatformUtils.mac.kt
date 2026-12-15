@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.ui.util

import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.security.toNSData
import platform.AppKit.NSBitmapImageFileType
import platform.AppKit.NSBitmapImageRep
import platform.AppKit.NSDeviceRGBColorSpace
import platform.AppKit.NSGraphicsContext
import platform.AppKit.NSImage
import platform.AppKit.representationUsingType
import platform.Foundation.NSMakeRect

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
