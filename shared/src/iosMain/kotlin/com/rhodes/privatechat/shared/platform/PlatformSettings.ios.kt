@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.platform

import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString
/** iOS 系统设置页 URL（app-settings:）。 */
actual val platformSettingsURL: String = UIApplicationOpenSettingsURLString
/** iOS 打开系统设置页：UIApplication.openURL。 */
actual fun openPlatformSettings() {
    val url = NSURL(string = platformSettingsURL) ?: return
    UIApplication.sharedApplication.openURL(
        url,
        options = emptyMap<Any?, Any>(),
        completionHandler = null,
    )
}
