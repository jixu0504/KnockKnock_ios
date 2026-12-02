@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package com.rhodes.privatechat.shared

import kotlin.native.OsFamily
import kotlin.native.Platform

/**
 * 共享层平台名（appleMain）：同一份 actual 服务 iOS 与 macOS，按运行时 osFamily 区分。
 *
 * 这样 `getPlatformName()` 不必在两个叶子源集各写一份（iosMain 只剩 3 个 UIKit 文件）。
 */
actual fun getPlatformName(): String =
    if (Platform.osFamily == OsFamily.MACOSX) "macOS" else "iOS"