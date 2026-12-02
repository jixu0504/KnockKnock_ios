package com.rhodes.privatechat.shared.platform

/**
 * 系统「通知设置」页 URL（权限被拒后引导用户去改）。
 *
 * iOS = `UIApplicationOpenSettingsURLString`（app-settings:），macOS = 系统偏好设置通知面板深链。
 */
expect val platformSettingsURL: String

/** 用系统方式打开 [platformSettingsURL]（iOS: UIApplication.openURL；macOS: NSWorkspace.open）。 */
expect fun openPlatformSettings()