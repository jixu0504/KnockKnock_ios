> ⚠️ 本文档已被 `docs/敲敲-Mac端App-开发计划书-v1.1.md` 替代（v1.1 并入同步就绪约束与接缝，并修正 bundle id / 沙盒 / JDK / iosMain 拆分）。保留本文仅作历史参考。

# 敲敲门 · Mac 端 App 开发计划书 v1.0

> 版本：v1.0（2026-12-02）
> 目标：**在同一个代码库、同一套业务逻辑上，加一个 macOS 原生 target**，不重写、不重设计、不上架。
> 适用仓库：`jixu0504/KnockKnock_ios`（本地目录 `rhodeslink_ios`，当前 v0.4.5 / build 19）
> 前置阅读：`docs/敲敲-多设备消息同步-开发计划书-v1.1-iCloud版.md`（§8 Mac 端、决策 D9）、`docs/RhodesLink-iOS可行性分析报告.md`

---

## 0. 一句话结论

Mac 端**不新写一个 App**：现有 iOS 工程已经是「KMP 共享领域层 + SwiftUI 壳」的结构，Mac 端要做的是**新增一个 macOS target、把 UIKit 那 21 个文件隔离掉、换一个 Mac 外壳**。业务代码（聊天引擎、群聊、记忆、印象、动态、日记、备份、生图）一行不改就能复用。

| 路线 | 新写代码 | 工期（单人，参考值） | 体验 |
|---|---|---|---|
| **L0**「Designed for iPad」直接跑在 Mac | 0 行 | **0 人日** | iPad 版塞进 Mac 窗口，固定比例、无 Mac 菜单，临时凑合 |
| **L1** 能聊天的 Mac 版（复用现有 TabView 壳） | ~900 行 | **约 8 人日** | 窗口可缩放，功能 100% 在，但布局仍是手机形态 |
| **L2** 日常可用的 Mac 版（三栏壳） | ~1,300 行 | **约 10.5 人日** | 会话列表 / 聊天 / 详情分栏，菜单与快捷键可用（**推荐**） |
| **L3** 完整打磨（通知、保存、验收、打包） | ~1,500 行 | **约 13 人日** | 与 iOS 版功能对齐，本地签名直接装到「应用程序」 |
| Mac Catalyst | — | 不可行 | Kotlin/Native 没有 `macabi` target，共享框架链不上 |
| 重写 Mac 原生界面 | 4 万行起 | 数月 | 明确不做 |

**一句话选型：L2 + 复用现有代码，13 人日封顶；先做 L1 验证链路，再补三栏壳。**

---

## 1. 现状盘点（数字均为本仓库实测）

### 1.1 可复用资产

| 资产 | 规模 | 位置 | Mac 端能否直接用 |
|---|---|---|---|
| Kotlin 共享领域层（DB / 聊天 / 群聊 / 记忆 / 印象 / 备份 / 生图） | `commonMain` 全部 | `shared/src/commonMain` | **能**，只差一个 macOS 编译目标 |
| KMP 平台实现（文件、Keychain、设置、HTTP、SQLite） | 54 个 `iosMain` 文件 | `shared/src/iosMain` | **能**，除 3 个 UIKit 文件与 2 处 UIKit 调用外都可上移复用 |
| SwiftUI 业务界面（109 文件 / 41,397 行） | 聊天、群聊、联系人、动态、日记、印象、排行榜、记忆、知识库、设置全部页面 | `ios/KnockKnock/Features` | **能**，绝大多数零改动 |
| 设计系统（敲敲视觉、气泡、顶栏、菜单、纹理、字体） | 24 文件 | `ios/KnockKnock/DesignSystem` | 能，少量 UIKit 适配 |
| 资源（头像、表情、字体、风格参考图） | 随包资源 | `ios/KnockKnock/Resources` | 能 |
| 备份 / 导入导出管线 | 已有 | `backup/` + 设置页 | 能，且**可当 Mac 首装的历史数据来源**（§8.1） |

### 1.2 平台耦合清单（Mac 端真正要处理的部分）

| 耦合点 | 文件数 | 具体 | 处理方式 |
|---|---|---|---|
| UIKit 图像 / 字体绘制 | 7 | `UIImage`、`UIGraphicsImageRenderer`、`UIColor`、`UIFont`、`UIFontMetrics`（`DesignSystem/KnockTexture.swift`、`KnockMegaTextBackground.swift`、`KnockTypography.swift`、`Bridge/PhotoReferenceProvider.swift`、`Features/Roles/AvatarRenderAutomation.swift` 等） | 兼容层 + 个别文件分支 |
| UIKit 交互探针 | 2 | `KnockSwipeBack.swift`（导航手势）、`KnockContextMenu.swift`（滚动锁 / 触觉） | Mac 直接关掉 |
| `UIApplication` / `UIResponder` / `UIWindowScene` | 2 | `GlassInputBar.swift`（键盘通知）、`RolesView.swift` | 兼容层空实现 |
| `UIPasteboard` | 2 | `ChatViewModel.swift`、`GroupChatViewModel.swift` | 兼容层转 `NSPasteboard` |
| `Photos`（保存到相册） | 1 | `KnockPhotoSaver.swift` | Mac 改存文件 |
| `BackgroundTasks` | 1 | `A7BackgroundRefresh.swift` | Mac 不注册 |
| `PhotosUI` / `PhotosPicker` | 3 | 选图（`ChatView`、`RoleEditView`、`MomentsView`） | **跨平台可用，零改动** |
| iOS 专属 SwiftUI 修饰符 | 13 | `.toolbar(.hidden, for: .navigationBar/.tabBar)` | 换成自带 no-op 的封装（§6.2） |
| iOS 专属输入修饰符 | 9 | `.textInputAutocapitalization`、`.keyboardType` | `#if os(iOS)` 包裹 |
| iOS 独占视图 | 4 | `.fullScreenCover` | 换成 Mac 上用 `.sheet` 的封装 |

**已确认 macOS 可用的**：`presentationDetents`、`scrollDismissesKeyboard`（macOS 13+）、`submitLabel`、`NavigationStack`、`fileImporter`、`PhotosPicker`、`UNUserNotificationCenter`、`NSUserDefaults`、Ktor Darwin、SQLDelight native driver、multiplatform-settings、Keychain（GenericPassword）。

### 1.3 环境实测

| 项 | 值 | 影响 |
|---|---|---|
| Xcode | 27.2（macOS 27.2 SDK） | 够用；`MACOSX_DEPLOYMENT_TARGET` 取 **15.0**（因为用了 `onScrollGeometryChange`，iOS 18 / macOS 15 API） |
| 机器 | Apple Silicon / macOS 27.0.1 / 16 GB / 剩余 53 GB | 只做 `macosArm64`，不做 Intel、不做 Universal |
| Java | 25.0.1 | 可用 |
| **Gradle** | **本机没有**（无 `gradlew`、无 `~/.gradle`、无 `~/.konan`、无 `shared/build`） | **这是 P0 的第一件事**：装 Gradle + 首次下载 Kotlin/Native（约 2 GB） |
| 现有工程形态 | 单 target、`PBXFileSystemSynchronizedRootGroup`（文件夹自动纳入编译）、框架走 `FRAMEWORK_SEARCH_PATHS` 而不是 embed 脚本 | 加 target 成本低，但**两个 target 编译同一批 Swift**，iOS 专属代码必须能条件编译 |

### 1.4 已定的上游决策

`docs/敲敲-多设备消息同步-开发计划书-v1.1-iCloud版.md` 的 **D9**：Mac 用原生 macOS target（`macosArm64`），不用 Mac Catalyst；**D5**：iOS 18 / macOS 14 起的系统要求。本计划沿用，并把 macOS 下限提到 **15.0**（SwiftUI API 需要）。同步本身仍是**另一个计划**，不并入本计划（§8.2）。

---

## 2. 路线选择

### 2.1 L0：Designed for iPad（0 人日，只作过渡）

在 Xcode 里把运行目标选「My Mac (Designed for iPad)」，现有 iOS 包直接在 Apple Silicon Mac 上跑。**今天就能用，零代码**，但它是 iPad App 套壳：固定比例窗口、没有 Mac 菜单、没有分栏、鼠标当手指用、输入法行为按 iPad 走。

**用途**：P0 阶段先用它确认「共享层数据能打开、聊天能跑」，同时给 Mac 端定 UI 基线。**不作为交付形态**。

### 2.2 Mac Catalyst（不可行）

Catalyst 需要一份 `maccatalyst` ABI 的 `Shared.framework`，而 Kotlin/Native 至今没有 `macabi` 编译目标；社区做法要自己拼链接参数，跟 Kotlin 2.3.21 的 KGP 不兼容。**结论：不走**（与 D9 一致）。

### 2.3 原生 macOS target（推荐，本计划）

一份 Swift 源码、两个 target：

```
shared/  ──macosArm64()──►  Shared.framework (macOS)
         ──iosArm64()────►  Shared.framework (iOS)
ios/KnockKnock/*.swift ──►  KnockKnock (iOS target)
                      └──►  KnockMac  (macOS target)   ← 新增，编译同一批文件
```

复用率：业务逻辑 100%，界面 95%+，需要新写的只有「兼容层 + Mac 外壳」。

### 2.4 重写 Mac 原生界面（不选）

4 万行 SwiftUI 重做一遍才能「像 Mac App」，与本计划「尽量减少工作量」直接冲突。明确不做。

---

## 3. 目标与非目标

### 3.1 Mac 端目标（全部继承，不需要新功能开发）

| 模块 | Mac 上是否可用 | 说明 |
|---|---|---|
| 私聊（流式、停止、重试、引用、撤回、图片、三模式） | ✅ | 沿用 `ChatView` + 共享引擎 |
| 群聊 / 临时群 / 成员管理 | ✅ | 沿用 `GroupChatView` |
| 联系人 / 角色 / 人设 / 关系网 | ✅ | 沿用 `RolesView` |
| 动态 / 日记 / 印象 / 排行榜 / 记忆 / 知识库 | ✅ | 沿用各 Feature 页 |
| 设置（供应商、外观、聊天表现、提示词、通知、备份、日志） | ✅ | 少数项在 Mac 上为只读或隐藏 |
| 完整备份 / 聊天导入导出 / 角色卡 | ✅ | `.fileImporter` / `.fileExporter` 在 macOS 原生可用 |
| 角色照片生成 | ✅（可延后） | 参考图处理走 UIKit 图像 API，需兼容层；实在不行先隐藏入口，省 1–1.5 人日 |
| 本地通知 | ✅（P6） | `UNUserNotificationCenter` macOS 可用，URL 常量要换 |
| 多设备同步 | 不在本计划 | 见 v1.1 计划；Mac 端额外接线约 1 人日 |

### 3.2 非目标（写清楚，避免工作量膨胀）

- ❌ Mac App Store 上架、公证（notarization）、自动更新
- ❌ Intel Mac / Universal Binary（只 arm64）
- ❌ 多窗口、多实例、菜单栏常驻、全局快捷键
- ❌ 像素级 Mac 视觉规范（不重做设计系统，不引入 macOS 原生控件风格）
- ❌ Mac 专属新功能（不做桌面独有的东西）
- ❌ 把 iOS 代码改成跨平台「正确写法」的大重构（只在必要时加 `#if`）
- ❌ 记忆 / 印象跨设备同步（v1.1 已明确不同步）

---

## 4. 架构

### 4.1 分层

```
┌──────────────────────────── 同一个仓库 ────────────────────────────┐
│ shared/ (Kotlin)                                                   │
│   commonMain  业务与数据语义（DB schema 33 → 34、聊天、群聊、记忆…）  │
│   appleMain   新增：iOS 与 macOS 共用的 Foundation 实现（约 50 文件） │
│   iosMain     只剩 3 个 UIKit 文件（平台服务 + 自检）                 │
│   macosMain   新增：3 个小 actual 文件（剪贴板/平台名/日志）          │
├────────────────────────────────────────────────────────────────────┤
│ ios/KnockKnock/ (SwiftUI，一份源码两个 target)                       │
│   Features/ DesignSystem/ Bridge/ App/    ← 复用，个别文件加 #if     │
│   KnockMacCompat.swift                    ← 新增：兼容层            │
│   App/Mac/KnockMacApp.swift               ← 新增：@main + 窗口/菜单  │
│   App/Mac/MacRootShell.swift              ← 新增：NavigationSplitView│
│   App/Mac/Platform/MacPhotoSaver.swift 等 ← 新增：平台差异实现       │
└────────────────────────────────────────────────────────────────────┘
```

### 4.2 三条硬约束

1. **业务逻辑只在 Kotlin**：Mac 端不允许出现「另一套聊天逻辑」，所有读写都走 `Shared.framework`。
2. **平台差异只在兼容层**：`#if os(macOS)` 只出现在兼容层和少数语义不同的文件里（§6.2），Feature 页尽量零改动。
3. **iOS 不许回归**：所有改动对 iOS 必须是「语义不变的条件编译」，改完跑一遍现有 iOS 自检（`--selftest` 等启动参数仍在）。

---

## 5. 分阶段计划

> 工期为单人参考值，假设：熟悉本仓库、无外部阻塞、按阶段验收。**P0 是 go/no-go 门槛**，P0 失败不谈后面的估算。

### P0 · 环境与可行性验证（0.5 人日，必做）

| 项 | 内容 |
|---|---|
| 做什么 | ① 装 Gradle（推荐 8.14 线，配 Kotlin 2.3.21）；② `shared/build.gradle.kts` 加 `macosArm64()` 临时目标；③ 跑 `linkReleaseFrameworkMacosArm64`；④ 建一个 5 行的 SwiftUI 测试 App，链接 macOS `Shared.framework`，调 `RhodesAppGraph` 打开 DB、`bootstrap()` |
| 验收 | ① 生成 `shared/build/bin/macosArm64/releaseFramework/Shared.framework` 且 `file Shared` 显示 `Mach-O ... arm64`；② 测试 App 能创建 `~/Library/Application Support/rhodes.db` 并读回会话数；③ 无 linker 警告阻塞 |
| 失败回退 | 若 Kotlin 2.3.21 与 Xcode 27.2 的 macOS 目标不兼容：升 Kotlin（改 `gradle/libs.versions.toml` 一处）或改用同版本 Kotlin 的 `macosX64` 交叉验证；**仍不行则停在 L0，重新评估** |
| 产出 | 一份「构建命令 + 结果」记录，追加到本文档附录或 `handoffs/mac-p0.md` |

### P1 · 共享层 macOS 化（1.5 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① `shared/build.gradle.kts` 正式加入 `macosArm64()`，与两个 iOS target 并列；② 新建 `appleMain` 源集，`iosMain`、`macosMain` 都 `dependsOn(appleMain)`；③ 把 `iosMain` 里**不依赖 UIKit 的 50 个文件** `git mv` 到 `appleMain`（保留 git 历史）；④ 写 `macosMain` 的 3 个小 actual（剪贴板、平台名、日志）；⑤ `IosNotificationScheduler` 里 `UIApplicationOpenSettingsURLString` 换成 macOS 设置 URL |
| 关键文件 | `shared/build.gradle.kts:22-24`（target 列表）、`shared/src/iosMain/.../Platform.ios.kt`、`SettingsFactory.ios.kt`、`KeychainStore.ios.kt`、`files/`、`db/`、`network/`（后四组整体移动，零改动） |
| 验收 | `gradle :shared:macosArm64Test` 通过；iOS 两个 target 仍能链 framework；`iosMain` 只剩 3 个 UIKit 文件（`PlatformUtils.ios.kt`、`IosPlatformServices.kt`、`IosServicesSelfTest.kt`） |
| 风险 | `NativeSqliteDriver` 的 `basePath` 语义在 macOS 相同，属低风险；若 `NSApplicationSupportDirectory` 需要区分目录，再改 `MediaDirectory`（一处） |

### P2 · Xcode macOS target 骨架（1 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① Xcode 新建 macOS App target `KnockMac`，**与 iOS target 共用同一个 `PBXFileSystemSynchronizedRootGroup`**（同一批 Swift 全量参与编译，靠 `#if` 区分）；② 新增 `Config/Info-macOS.plist`；③ `FRAMEWORK_SEARCH_PATHS = $(SRCROOT)/../shared/build/bin/macosArm64/releaseFramework`、`OTHER_LDFLAGS = -framework Shared`；④ `MACOSX_DEPLOYMENT_TARGET = 15.0`、`SDKROOT = macosx`；⑤ 关闭 App Sandbox（本地自用）；⑥ `KnockKnockApp.swift` 的 `@main` 用 `#if os(iOS)` 包住，新增 `KnockMacApp.swift` |
| Info.plist 差异 | 删：`LSRequiresIPhoneOS`、`UIBackgroundModes`、`UIApplicationSceneManifest`、`UISupportedInterfaceOrientations`、`UIAppFonts`；留：`CFBundleURLTypes`（`knock://` 深链）；加：`LSMinimumSystemVersion = 15.0`、字体注册（见 §7 字体） |
| 验收 | `xcodebuild -scheme KnockMac -configuration Debug build` 能走到「Swift 编译报错」这一层（说明 target 配好了），`Shared` 链接成功 |
| 注意 | 签名先用 **Sign to Run Locally**（ad-hoc）。Mac 开发签名不像 iOS 有 7 天过期，装到 `/Applications` 也不会失效 |

### P3 · Swift 编译打通（3 人日，**最不确定的一段**）

| 项 | 内容 |
|---|---|
| 做什么 | ① 新增 `KnockMacCompat.swift`（§6.2 的职责表）；② 13 处 `.toolbar(.hidden, …)` 换成 `.knockHideToolbar()` / `.knockHideTabBar()`；③ 9 处 `.textInputAutocapitalization` / `.keyboardType` 用 `#if os(iOS)` 包裹；④ 4 处 `.fullScreenCover` 换成 `.knockFullScreen()`（Mac 走 `.sheet`）；⑤ 逐个修编译器报的语义错误（`NSImage` 与 `UIImage` 的 `pngData` / `cgImage` / `jpegData` 差异，`NSFont` 与 `UIFont` 的 descriptor 差异） |
| 工作方式 | 先让 95% 文件编译通过（兼容层兜住），再用编译器把剩余 5% 一个个改，**不要提前手动改 100 个调用点** |
| 验收 | `xcodebuild` 0 error；`warning` 允许保留（`#if` 兼容层会有少量 unused） |
| 风险 | `UIGraphicsImageRenderer` 兼容层是最大不确定项（纹理 / 头像 / 生图参考图都靠它）。**兜底**：Mac 上纹理退回纯色底、头像退回首字占位、生图入口先隐藏 —— 都不影响聊天主链路，省下 1–1.5 人日 |

### P4 · 运行时打通（2 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① 启动：DB 路径、`bootstrap()` 播种 63 干员 + 22 阵营群；② 会话列表 → 私聊发送 → 流式回复 → 停止/重试；③ 供应商配置（Keychain 读写）与「演示模式」回退；④ 图片消息收发与渲染；⑤ 设置页读写落盘（`NSUserDefaults` domain 与 iOS 不同，Mac 是全新配置，属预期）；⑥ 深链 `knock://` 在 Mac 的注册与处理 |
| 验收 | 手动跑通：新建会话 → 配置供应商 → 发 3 条消息 → 收到流式回复 → 发一张图 → 重启 App 数据仍在（`~/Library/Application Support/rhodes.db`） |
| 常见坑 | Keychain 首次写入可能弹「允许访问钥匙串」，点「始终允许」即可；不影响非敏感设置 |

### P5 · Mac 外壳（2.5 人日，**可砍**，砍掉就退回 L1）

| 项 | 内容 |
|---|---|
| 做什么 | ① `MacRootShell.swift`：`NavigationSplitView` 三栏 —— 侧栏 `AppTab`（聊天 / 联系人 / 功能 / 设置）+ 当前 Tab 的列表，中栏聊天，右栏详情（可折叠）；② 选中态驱动：`List(selection:)` 接 `AppRouter.chatPath`；③ 窗口：`defaultSize(1200×800)`、最小 900×600、`windowResizability(.contentMinSize)`；④ 菜单：`CommandGroup` 增加「新建聊天 ⌘N」「设置 ⌘,」「聊天/联系人/功能/设置 ⌘1–4」「返回 ⌘[」；⑤ 输入栏：Return 发送、Shift+Return 换行（`TextField(axis: .vertical)` 上做按键判断） |
| 复用 | 不改 `ChatListView` / `ChatView` / `SettingsView` 内部，只把它们放进分栏；iOS 的 `KnockTabBar` 在 Mac 壳里不出现 |
| 验收 | 三栏可拖拽、可折叠；⌘N 新建聊天；Enter 发送；窗口缩放后气泡与输入栏不错位 |
| 可砍性 | 如果只要「能聊天」，P5 整段跳过，直接沿用 `RootTabView`（macOS 上 `TabView` 渲染成顶部标签页），省 2.5 人日 |

### P6 · 平台差异收尾（1.5 人日，可延后）

| 项 | 内容 |
|---|---|
| 做什么 | ① 通知：授权、调度、点击跳转（`UNUserNotificationCenter` macOS 可用；`openSettings` 换成 `x-apple.systempreferences:com.apple.preference.notifications` 或 `NSWorkspace.open`）；② 「保存到相册」→ Mac 版 `MacPhotoSaver`（`NSSavePanel`，默认 `~/Pictures`）；③ 分享面板（`shareText` / `shareFile`）：Mac 先 no-op 或 `NSSharingServicePicker`；④ 字体注册：用 `CTFontManagerRegisterFontsForURL` 注册包内 `InpinHongMengTi_ZZZ_SC_Regular.ttf`，失败则回退系统字体（`KnockFonts.isAvailable` 已有回退）；⑤ 调试日志导出：`NSSavePanel`；⑥ A7 后台刷新在 Mac 不注册 |
| 验收 | 通知能在通知中心出现；保存图片落到选定位置；字体生效（不是系统字体）；日志能导出 |

### P7 · 验收与打包（1 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① 走一遍 §11 的验收清单；② Release 构建；③ ad-hoc 签名产物拷到 `/Applications/敲敲.app`；④ 可选：`hdiutil` 打 DMG；⑤ 写 `docs/Mac端-使用说明.md`（启动、数据位置、备份导入、卸载） |
| 验收 | 双击即开；重启 Mac 后仍能开；聊天记录在；不弹「已损坏」 |

### 工期汇总

| 阶段 | 人日 | 能否砍 |
|---|---|---|
| P0 环境与 go/no-go | 0.5 | 不能 |
| P1 共享层 macOS 化 | 1.5 | 不能 |
| P2 Xcode target 骨架 | 1.0 | 不能 |
| P3 编译打通 | 3.0 | 不能（可压缩到 2，靠砍生图/纹理） |
| P4 运行打通 | 2.0 | 不能 |
| **L1 小计（能聊天）** | **8.0** | — |
| P5 Mac 三栏壳 | 2.5 | 可砍（退回 L1） |
| P6 平台差异 | 1.5 | 可延后 |
| P7 验收打包 | 1.0 | 可简化到 0.5 |
| **L3 合计** | **13.0** | — |

---

## 6. 改造清单

### 6.1 Kotlin 侧

**`shared/build.gradle.kts`（改动集中在这一处）**

```kotlin
val iosArm64Target = iosArm64()
val iosSimulatorTarget = iosSimulatorArm64()
val macosTarget = macosArm64()

listOf(iosArm64Target, iosSimulatorTarget, macosTarget).forEach { t ->
    t.binaries.framework { baseName = "Shared"; isStatic = true }
}

sourceSets {
    val appleMain by creating { dependsOn(commonMain.get()) }
    iosMain.get().dependsOn(appleMain)
    macosMain.get().dependsOn(appleMain)
    // macosMain 依赖与 iosMain 相同：sqldelight.native + ktor.client.darwin
}
```

**文件迁移（`git mv`，绝大部分内容零改动）**

| 从 `iosMain` 移到 `appleMain` | 数量 | 备注 |
|---|---|---|
| `iosbridge/` 全部桥接（`ChatEngineBridge`、`GroupChatBridge`、`MemoryBridge`、`SettingsBridge`、`IosAppGraph`、`PhotoBridge`…） | 约 35 | `IosAppGraph` 引用了 `PhotoBridge`，所以二者必须一起走 |
| `db/`、`files/`、`network/`、`settings/`、`security/`、`backup/`、`platform/` | 约 15 | `platform/` 里包含通知调度器，见下方两处小改 |
| `Platform.ios.kt`、`PlatformLog.ios.kt`、`PlatformSync.ios.kt` | 3 | actual 实现，macOS 同样适用 |

**留在 `iosMain`（3 个，都是 UIKit）**：`ui/util/PlatformUtils.ios.kt`（`UIPasteboard` / 分享面板）、`platform/IosPlatformServices.kt`（宿主注入，只被自检用）、`platform/IosServicesSelfTest.kt`

**两处必须改的小重构（约 1 小时）**

| 位置 | 问题 | 改法 |
|---|---|---|
| `IosNotificationScheduler.openSettings()` | `UIApplicationOpenSettingsURLString` 是 UIKit 常量 | 抽 `expect val platformSettingsURL: String`，iOS 返回 `app-settings:`，macOS 返回 `x-apple.systempreferences:com.apple.preference.notifications` |
| 同文件 `requestProvisionalAuthorization()` | `UNAuthorizationOptionProvisional` 是 iOS 独有（macOS 绑定可能没有该常量） | appleMain 里改用数值常量（provisional = 8），或在 macOS 上直接走完整授权 |
| `PhotoBridge` 头像放大（`UIGraphicsBeginImageContextWithOptions` 三连） | 只能 iOS 编译 | 把「PNG 字节 → 放大 → PNG 字节」抽成 `expect fun upscaleAvatarPng(data: ByteArray, side: Int): ByteArray?`；iOS 用 UIKit，macOS 用 CoreGraphics（约 30 行） |

**新增 `macosMain`（约 150 行，2 个文件）**

| 文件 | 内容 |
|---|---|
| `ui/util/PlatformUtils.mac.kt` | `showToast` 空实现、`copyToClipboard` / `getClipboardText` 用 `NSPasteboard`、`shareText` 走 `NSSharingService` 或空实现、`minimizeApp` 空实现 |
| `platform/MacPlatformGlue.kt` | `getPlatformName() = "macOS"`、`logError` 走 `NSLog`、`platformSettingsURL`、`upscaleAvatarPng`（CoreGraphics） |

> 生图可砍时：`upscaleAvatarPng` 的 macOS 实现可以先「原样返回字节 + 记一条诊断」，UI 上把生图入口隐藏，等 P6 再补；不影响聊天主链路。

### 6.2 Swift 侧：一个兼容层 + 少量分支

**新增 `ios/KnockKnock/KnockMacCompat.swift`（约 300–380 行，只在 macOS 编译）**

| 职责 | 内容 |
|---|---|
| 类型别名 | `UIImage = NSImage`、`UIColor = NSColor`、`UIFont = NSFont` |
| SwiftUI 桥 | `extension Image { init(uiImage: NSImage) }`（保住 52 处调用点） |
| 修饰符 no-op | `.knockHideToolbar()`、`.knockHideTabBar()`（iOS 分别转 `.toolbar(.hidden, for: .navigationBar/.tabBar)`） |
| 输入修饰符 | `keyboardType(_:)`、`textInputAutocapitalization(_:)` 的 macOS 版本（参数用本地 shim 枚举） |
| 全屏 | `.knockFullScreen(item:)` / `(isPresented:)`：iOS 用 `.fullScreenCover`，macOS 用 `.sheet` |
| 粘贴板 | `UIPasteboard` 静态门面 → `NSPasteboard` |
| 应用/窗口 | `UIApplication`（`shared.open`、键盘通知常量）、`UIResponder`、`UIWindowScene`、`UIScreen` 的空实现 |
| 触觉 | `UIImpactFeedbackGenerator` 空实现 |
| 字体度量 | `UIFontMetrics`（恒等缩放）、`UIContentSizeCategory`、`UITraitCollection` |
| 位图 | `UIGraphicsImageRenderer` / `UIGraphicsImageRendererFormat`：用 `NSBitmapImageRep` + `NSGraphicsContext` 实现 `image { ctx in … }` 的最小版本（纹理、头像、参考图共用） |

**必须加 `#if` 分支的文件（6 个）**

| 文件 | 改法 |
|---|---|
| `DesignSystem/KnockSwipeBack.swift` | macOS 侧整个 `KnockSwipeBackEnabler` 变空 View（`EmptyView`），手势在 Mac 用 ⌘[ 代替 |
| `DesignSystem/KnockContextMenu.swift` | 只关掉滚动锁探针与触觉；菜单面板本身是纯 SwiftUI，照常用（Mac 上可后续加右键入口） |
| `Bridge/KnockPhotoSaver.swift` | macOS 分支 → `MacPhotoSaver.save(url:)`（`NSSavePanel`） |
| `App/A7BackgroundRefresh.swift` | macOS 侧 `register()` / `schedule()` 空实现 |
| `App/KnockKnockApp.swift` | `@main` 用 `#if os(iOS)`；macOS 走 `KnockMacApp` |
| `DesignSystem/KnockTypography.swift` | 字体注册（`CTFontManager`）+ `UIFontMetrics` 空转；字号缩放退化为固定字号 |

**机械替换（可用 sed，逐条 review）**

```bash
# 13 处隐藏工具栏（9 处 navigationBar + 4 处 tabBar）
grep -rl 'toolbar(.hidden, for: .navigationBar)' ios/KnockKnock --include='*.swift' \
  | xargs sed -i '' 's/\.toolbar(\.hidden, for: \.navigationBar)/.knockHideToolbar()/g'
grep -rl 'toolbar(.hidden, for: .tabBar)' ios/KnockKnock --include='*.swift' \
  | xargs sed -i '' 's/\.toolbar(\.hidden, for: \.tabBar)/.knockHideTabBar()/g'
```

`.textInputAutocapitalization`（8 处）与 `.keyboardType`（1 处）建议**保留原样**，在兼容层给出 macOS 同名 no-op 版本（参数类型用本地定义的 `KnockKeyboardType`），这样调用点一处不改；若与 SwiftUI 同名类型冲突，再退化为 9 处 `#if os(iOS)` 包裹。

### 6.3 新增 Mac 壳文件（约 350 行）

| 文件 | 职责 |
|---|---|
| `App/Mac/KnockMacApp.swift` | `@main`、`WindowGroup`、`.defaultSize`、`.commands` |
| `App/Mac/MacRootShell.swift` | `NavigationSplitView` + 侧栏 + 详情 + `AppEnvironment`/`AppRouter` 注入 |
| `App/Mac/MacCommands.swift` | 菜单与快捷键（⌘N / ⌘, / ⌘1–4 / ⌘[） |
| `App/Mac/Platform/MacPhotoSaver.swift` | `NSSavePanel` 保存图片 |
| `App/Mac/Platform/MacNotifier.swift` | `UNUserNotificationCenter` 授权/调度（可复用共享调度器，只换 URL） |

---

## 7. 平台能力对照

| 能力 | iOS 现状 | Mac 做法 | 新代码 |
|---|---|---|---|
| 共享数据库 | `Application Support/rhodes.db` | 同一个 `NSApplicationSupportDirectory` API，落到 `~/Library/Application Support/rhodes.db` | 0 |
| 设置持久化 | `NSUserDefaults` | 同 API；domain 随 bundle id，Mac 上是全新配置 | 0 |
| API Key | Keychain GenericPassword | 同 API；首次可能弹钥匙串授权 | 0 |
| 图片选择 | `PhotosPicker`（SwiftUI） | **macOS 13+ 可用**，零改动 | 0 |
| 文件导入/导出 | `.fileImporter` + security-scoped | macOS 原生可用（沙盒关闭时无需 scope，代码里已兼容） | 0 |
| 保存图片 | `PHPhotoLibrary` 写相册 | `NSSavePanel` 存 `~/Pictures` | ~50 行 |
| 分享 | `UIActivityViewController` | `NSSharingServicePicker` 或先 no-op | ~30 行 |
| 剪贴板 | `UIPasteboard` | `NSPasteboard` | ~15 行（兼容层） |
| 通知 | `UNUserNotificationCenter` | 同 API；设置页跳转 URL 不同 | ~10 行 |
| 字体 | `UIAppFonts` 自动注册 | 运行时 `CTFontManagerRegisterFontsForURL`；失败回退系统字体 | ~20 行 |
| 深链 | `knock://` + `onOpenURL` | Info.plist 注册 + `onOpenURL`（同一套 `AppRouter`） | 0 |
| 键盘避让 | 监听 `UIResponder` 键盘通知 | 不需要（Mac 无软键盘），兼容层给空通知 | 0 |
| 边缘右滑返回 | `KnockSwipeBack`（UIKit） | 不做；用 ⌘[ 或侧栏返回 | ~10 行 |
| 触觉反馈 | `UIImpactFeedbackGenerator` | 空实现 | 0 |
| 后台刷新 | `BGTaskScheduler` | Mac 常驻前台，不注册 | 0 |
| 动态字体 | `UIFontMetrics` | Mac 不缩放，固定字号（设置页「小/标准/大」在 Mac 失效） | 0 |
| 沙盒 | 无 | **关闭沙盒**（本地自用；上架才需要） | 0 |

---

## 8. 数据

### 8.1 首装历史：先用备份 zip（0 新代码）

Mac 版首次启动只会播种「63 干员 + 22 阵营群」，聊天历史是空的。**不需要为此先做同步**：

1. iPhone：设置 → 数据与备份 → 导出完整备份（zip）→ AirDrop 到 Mac；
2. Mac：设置 → 数据与备份 → 恢复备份。

备份管线在 `shared` 里，与平台无关；媒体路径经 `MediaDirectory` 解析，Mac 上同样落到 `Application Support/media/`。**验证成本 0.5 人日（含在 P4）**。

> 注意：备份恢复会批量删插，与将来的同步触发器有 `paused` 守卫（v1.1 §6.1 已设计），本阶段不涉及。

### 8.2 之后上同步：按 v1.1 计划，不在本计划内

Mac 成为 v1.1 里的第二台设备后，`FolderSyncClient`（Swift）与 `SyncEngine`（Kotlin）是两端共用的一份代码，Mac 端额外成本只在「设置页入口 + 目录选择 + 冲突副本处理」的联调，**约 1 人日**。建议顺序：**先有 Mac App，再上同步**，否则同步要在两个都没跑通的平台上同时调。

### 8.3 数据位置

| 内容 | 路径 |
|---|---|
| 数据库 | `~/Library/Application Support/rhodes.db` |
| 媒体 | `~/Library/Application Support/media/…` |
| 设置 | `~/Library/Preferences/<bundle id>.plist` |
| 日志 | 现有 `IosDebugLogger` 目录（P6 加导出） |

---

## 9. 构建与运行手册

### 9.1 一次性环境

```bash
# 1) Gradle（本机当前没有；推荐 8.14 线，兼容 Kotlin 2.3.21）
brew install gradle            # 或下载 gradle-8.14-bin.zip 解压后加 PATH
gradle -v                      # 确认 JVM 25 被识别

# 2) 首次构建会下载 Kotlin/Native（~2 GB）与依赖
cd rhodeslink_ios
gradle :shared:linkReleaseFrameworkMacosArm64

# 3) 确认产物
ls shared/build/bin/macosArm64/releaseFramework/Shared.framework
file shared/build/bin/macosArm64/releaseFramework/Shared.framework/Shared   # 期望 arm64
```

### 9.2 构建 Mac App

```bash
xcodebuild -project ios/KnockKnock.xcodeproj -scheme KnockMac \
  -configuration Debug -destination 'platform=macOS,arch=arm64' build
```

### 9.3 常见报错与处理

| 报错 | 原因 | 处理 |
|---|---|---|
| `framework 'Shared' not found` | macOS framework 没构建，或 search path 写的是 iOS 目录 | 先跑 `linkReleaseFrameworkMacosArm64`；确认 `FRAMEWORK_SEARCH_PATHS` 指向 `macosArm64/releaseFramework` |
| `building for macOS, but linking in object file built for iOS` | 链到了 `iosArm64` 的 framework | 同上，检查 target 的 search path 顺序 |
| `Cannot find 'UIImage' in scope` 等 | 兼容层文件没加入 Mac target | 确认 `KnockMacCompat.swift` 在同步组内（会自动纳入） |
| `UIApplication is unavailable in macOS` | 兼容层没覆盖到该符号 | 在兼容层补空实现，而不是改调用点 |
| 启动即崩、`NSApplicationSupportDirectory` 不可写 | 沙盒开着但没配 entitlement | 本地自用直接关闭 App Sandbox |
| Keychain `errSecMissingEntitlement` | 用了 Data Protection Keychain | 本项目用的是 GenericPassword，不受影响；若改过则回退 |
| 字体不生效 | `UIAppFonts` 在 Mac 无效 | P6 的 `CTFontManager` 注册 |

---

## 10. 风险与回退

| # | 风险 | 概率 | 影响 | 对策 |
|---|---|---|---|---|
| R1 | Kotlin 2.3.21 的 macOS 目标与 Xcode 27.2 工具链不兼容 | 中 | 阻塞 P0 | P0 先验证；升 Kotlin（只改版本目录一处）；再不行停在 L0 |
| R2 | 本机缺 Gradle / Kotlin/Native 缓存，首次下载失败或极慢 | 中 | 阻塞 P0 | 网络已验证可通 Maven/Gradle；预留半天 |
| R3 | `UIGraphicsImageRenderer` 兼容层画不出纹理/头像 | 中 | 视觉降级 | 纹理退回纯色、头像退回首字占位、生图入口先隐藏；聊天不受影响 |
| R4 | `NSImage`/`NSFont` 语义差异导致编译错误反复 | 高（预计） | 拖慢 P3 | 用「兼容层兜住 + 编译器驱动」的方式，不逐点手改 |
| R5 | 长按/右键菜单在 Mac 不顺手 | 中 | 体验 | P5 加右键入口；P3 只保证长按可用 |
| R6 | 输入法（中文）与 Return 发送冲突 | 中 | 体验 | 用 `NSTextView`/`TextField` 的 marked text 判断，或改 ⌘Enter 发送 |
| R7 | iOS 侧回归 | 低 | 严重 | 所有改动条件编译；改完跑 iOS 自检与现有单测 |
| R8 | 数据路径与将来沙盒化冲突 | 低 | 迁移 | 本地自用关闭沙盒；若要上架再统一改 `MediaDirectory`（一处） |

**回退路径**：任一阶段卡住超过 2 人日 → 退回 L0（Designed for iPad），保住「Mac 上能用」的底线；已完成的 P1（KMP macOS 化）不会白做，它是同步计划里 Mac 端的前置。

---

## 11. 验收清单

### M1 · 能聊天（P0–P4 完成）

- [ ] Mac 上双击启动，窗口出现，无崩溃
- [ ] 首次启动播种 63 干员 / 22 阵营群
- [ ] 从备份 zip 恢复后，历史会话可读、顺序正确、图片可见
- [ ] 配置供应商后可流式对话；停止、重试、撤回、引用、删除均可用
- [ ] 群聊多发言人气泡正常；临时群可创建、可删除
- [ ] 关闭重开，数据仍在原位
- [ ] iOS 版仍可构建、自检无新增失败

### M2 · 日常可用（+P5）

- [ ] 三栏布局：侧栏切 Tab、中栏列表、右栏聊天
- [ ] ⌘N 新建聊天、⌘, 设置、⌘1–4 切 Tab、⌘[ 返回
- [ ] Enter 发送、Shift+Enter 换行
- [ ] 窗口缩放 / 全屏后布局不破
- [ ] 中文输入法下候选框位置正常

### M3 · 完整（+P6/P7）

- [ ] 通知授权、到点提醒、点击跳转到对应会话
- [ ] 保存图片到指定目录
- [ ] 字体为绝区零字体（非系统回退）
- [ ] 调试日志可导出
- [ ] 产物在 `/Applications` 下可长期运行（重启机器后仍可打开）

---

## 12. 明确不做（这就是「省工作量」的边界）

| 不做 | 省下 | 说明 |
|---|---|---|
| Mac App Store / 公证 / 自动更新 | 2–3 人日 + $99/年 | 本地 ad-hoc 签名够用，且不会 7 天过期 |
| Mac Catalyst | 不可行 | K/N 无 `macabi` |
| 重写 Mac 原生视觉 | 数月 | 沿用敲敲设计系统，不追 macOS 原生控件风格 |
| 多窗口 / 菜单栏常驻 / 全局热键 | 1–2 人日 | 单窗口足够 |
| Intel / Universal | 0.5 人日 | 只 arm64 |
| 像素级三栏之外的页面改造 | 3–5 人日 | 功能页原样塞进右栏 |
| 记忆 / 印象 / 动态跨设备同步 | 见 v1.1 | 本机生成，Mac 独立 |
| iOS 代码大重构（去掉 UIKit） | 5 人日+ | 只加兼容层，不动调用点 |
| Mac 专属新功能（桌面小组件、快捷指令） | — | 明确不在范围 |

---

## 13. 你需要做的准备

| # | 事项 | 时机 |
|---|---|---|
| C1 | 确认 Mac 只给自己用（本地签名）还是要给别人装（需要 Developer ID） | 现在 |
| C2 | 允许我安装 Gradle、并让首次构建下载 ~2 GB Kotlin/Native | P0 前 |
| C3 | iPhone 先导出一份完整备份 zip，放到 Mac（AirDrop） | P4 前 |
| C4 | 确认 Mac 端 UI 形态：三栏（推荐）还是先沿用手机形态标签页 | P5 前 |
| C5 | 确认生图功能是否要在 Mac 首版保留（不保留可省 1–1.5 人日） | P3 前 |

---

## 附录 A：本计划涉及的现有文件索引

| 用途 | 文件 |
|---|---|
| KMP 目标配置 | `shared/build.gradle.kts:22-24` |
| iOS 平台 actual 示例 | `shared/src/iosMain/.../settings/SettingsFactory.ios.kt`、`security/KeychainStore.ios.kt`、`db/DatabaseLocations.ios.kt` |
| 通知调度器 | `shared/src/iosMain/.../platform/IosNotificationScheduler.kt` |
| 入口与 Tab 壳 | `ios/KnockKnock/KnockKnockApp.swift:196-232` |
| 路由表 | `ios/KnockKnock/App/AppRouter.swift` |
| 执行环境 | `ios/KnockKnock/App/AppEnvironment.swift` |
| 设计系统入口 | `ios/KnockKnock/DesignSystem/KnockChrome.swift`、`KnockTokens.swift` |
| 输入栏 | `ios/KnockKnock/DesignSystem/GlassInputBar.swift` |
| 图片保存 | `ios/KnockKnock/Bridge/KnockPhotoSaver.swift` |
| 备份导入导出 | `ios/KnockKnock/Features/Settings/BackupSettingsView.swift`、`Bridge/DataBackupClient.swift` |
| 同步计划（后续） | `docs/敲敲-多设备消息同步-开发计划书-v1.1-iCloud版.md` §8 |