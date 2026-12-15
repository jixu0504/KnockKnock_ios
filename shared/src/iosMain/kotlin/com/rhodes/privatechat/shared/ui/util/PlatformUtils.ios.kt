@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.ui.util

import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.security.toNSData
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIGraphicsBeginImageContextWithOptions
import platform.UIKit.UIGraphicsEndImageContext
import platform.UIKit.UIGraphicsGetImageFromCurrentImageContext

/** UIKit 放大：`UIGraphicsBeginImageContextWithOptions` 三连（1×，不做高质量插值）。 */
actual fun upscaleAvatarPng(data: ByteArray, side: Int): ByteArray? {
    val nsData = data.toNSData() ?: return null
    val image = UIImage.imageWithData(nsData) ?: return null
    val target = CGSizeMake(side.toDouble(), side.toDouble())
    UIGraphicsBeginImageContextWithOptions(target, true, 1.0)
    image.drawInRect(CGRectMake(0.0, 0.0, side.toDouble(), side.toDouble()))
    val scaled = UIGraphicsGetImageFromCurrentImageContext()
    UIGraphicsEndImageContext()
    if (scaled == null) return null
    return UIImagePNGRepresentation(scaled)?.toByteArray()
}
