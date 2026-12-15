# archive/ios-glue-unused（0.7.0 E3 评估结论）

原本在 `shared/src/iosMain/kotlin/com/rhodes/privatechat/shared/platform/` 下的两个文件：

- `IosPlatformServices.kt`（101 行）：给 Swift 用的剪贴板 / 分享 / 设置页跳转薄封装
- `IosServicesSelfTest.kt`（217 行）：对应的运行时自检

**为什么归档**：E3 原本打算把 iosMain 胶水迁到 Swift，按采纳判据逐条核对后结论是**不迁、改为归档**：

| 判据 | 结果 |
|---|---|
| 能被 Swift 现有 `Platform*` 吸收（避免两份） | ❌ Swift 早已有独立实现：`ios/KnockKnock/Platform/PlatformPasteboard.swift`、`PlatformHaptics.swift`、`PlatformNotifier.swift`、`PlatformImage.swift`、`PlatformPhotoSaver.swift` |
| 有调用方 | ❌ 全仓库 grep：没有任何 Swift 或 Kotlin 代码调用 `IosPlatformServices` / `IosServicesSelfTest` |
| 同批清理的 5 个 expect/actual | `showToast` / `copyToClipboard` / `getClipboardText` / `shareText` / `minimizeApp` 在 commonMain、appleMain、macosMain 全部 0 调用；已从 `PlatformUtils.kt`（common）+ `.ios.kt` + `.mac.kt` 删除 |

**注意**：原 `IosPlatformServices.kt` 文件尾部的两个 `actual`（`platformSettingsURL` / `openPlatformSettings`，被 `IosNotificationScheduler` 使用）没有被归档，已搬到 `shared/src/iosMain/.../platform/PlatformSettings.ios.kt`。

**保留了 `upscaleAvatarPng`**：`PhotoBridge.kt:1079` 还在用（照片生成参考图 ≥512px），所以 `PlatformUtils.ios.kt` 现在只剩这一个 actual。

**没有删除**：如需恢复，把两个文件搬回 `shared/src/iosMain/kotlin/com/rhodes/privatechat/shared/platform/` 即可；
`showToast/copyToClipboard/getClipboardText/shareText/minimizeApp` 的 expect/actual 需同时在 `PlatformUtils.kt`、`PlatformUtils.ios.kt`、`PlatformUtils.mac.kt` 里补回（或从 git 历史 0.6.x 取）。
