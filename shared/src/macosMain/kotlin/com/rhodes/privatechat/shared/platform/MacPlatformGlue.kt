@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.platform

import platform.AppKit.NSWorkspace
import platform.Foundation.NSURL

/**
 * macOS 平台胶水（对应 [PlatformSettings] 的 2 个 expect）。
 *
 * `getPlatformName()` / `logError` 来自 appleMain：`kotlin.native.Platform.osFamily` 判定 "macOS"，
 * `NSLog` 在 iOS/macOS 语义一致，无需 mac 专有实现。
 */

/** 系统「通知」设置面板深链。 */
actual val platformSettingsURL: String = "x-apple.systempreferences:com.apple.preference.notifications"

/** 用 NSWorkspace 打开系统设置深链（macOS 无 UIApplication.openURL）。 */
actual fun openPlatformSettings() {
    val url = NSURL(string = platformSettingsURL) ?: return
    NSWorkspace.sharedWorkspace.openURL(url)
}