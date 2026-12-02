# 敲敲 Mac 端 使用说明（v1，2026-12-02）

> 适用产物：`KnockKnock.app`（target `KnockKnockMac`，bundle id `com.xsbcjx.knockknock.mac`，仅 arm64 / macOS 15+）
> 分发方式：ad-hoc 签名、自用，不上架、不公证（决策 D-M4）

## 1. 启动

- 开发构建：
  ```bash
  xcodebuild -project ios/KnockKnock.xcodeproj -scheme KnockKnockMac \
    -configuration Debug -destination 'platform=macOS,arch=arm64' build
  ```
  产物在 DerivedData 的 `Build/Products/Debug/KnockKnock.app`，双击或 `open` 启动。
- **用 Finder 双击 / `open` 启动，不要直接执行 `Contents/MacOS/KnockKnock`**：直接跑二进制有时拿不到窗口（LaunchServices 未激活）。
- 首次启动会自动播种：63 位干员、22 个阵营群 + 1 个私聊会话（共 23 个会话）、1 条演示记忆。
- 未配置模型供应商时自动进入**演示模式**，可直接发消息验证链路（回复带「演示模式」字样）。

## 2. 数据位置

沙盒容器内，卸载 App 前请先备份：

| 内容 | 路径 |
|---|---|
| 数据库 | `~/Library/Containers/com.xsbcjx.knockknock.mac/Data/Library/Application Support/rhodes.db` |
| 媒体（头像等） | 同目录 `media/` |
| 设置 | `~/Library/Containers/com.xsbcjx.knockknock.mac/Data/Library/Preferences/com.xsbcjx.knockknock.mac.plist` |
| API Key | 系统钥匙串（service `com.rhodeslink.shared.keychain`）；Keychain 不可用时回退到容器内 `Application Support/provider-secrets/` |
| 调试日志 | 容器内 `Application Support/logs/rhodes.log`（按需生成） |

Mac 端 bundle id 与 iOS 独立，可同机共存，但**配置不共享**：Mac 上需要重新填一次供应商 API Key。

## 3. 备份导入

设置 → 数据与备份 → 完整备份 → 导入：选 iPhone 导出的 zip 即可（`.fileImporter`，沙盒下走用户选择文件授权）。
导入的备份会覆盖本机数据，导入前请确认。

## 4. 当前限制

- **同步未开放**：本版只埋了接缝（`SyncTrigger` / `FolderStore`），设置页「同步」分组为禁用占位，不要指望多设备自动同步。
- **三栏布局未做**：当前为标签页形态，三栏 `NavigationSplitView` 属后续迭代。
- 仅 Apple Silicon（arm64），无 Intel / Universal 构建。
- 后台刷新不存在（macOS 无 BGTaskScheduler）：A7 主动消息退化为前台 tick + 启动补算；通知需在设置页授权。
- 「保存图片」在 Mac 上弹 `NSSavePanel`（默认 `~/Pictures`），不写系统相册。
- 动态字体三档在 Mac 上不生效（固定字号）。
- 生图需要单独配置 imagegen 供应商；未配置时该功能不可用，但入口保留。

## 5. 已知问题（v1）

- 首次启动播种后，聊天列表要等下一次刷新（切 Tab/重启）才显示新会话；播种完成已补发刷新通知，若仍有空列表，切一次 Tab 即可。
- 强制结束 App（`kill`）后立刻重开，偶发出现「有进程无窗口」，此时退出 App 再打开一次即可。