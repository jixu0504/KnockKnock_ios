# 敲敲门 · Mac 端开发参考（同步就绪版）v1.0

> 版本：v1.0（2026-12-02）
> 受众：接手 Mac 端开发的工程师 / agent
> 关联文档：`docs/敲敲-多设备消息同步-开发计划书-v1.1-iCloud版.md`（下称「同步计划书」）
> **本文件是施工约束与接口预留说明，不是需求文档。**

---

## 0. 一句话目标

**本阶段不实现任何同步逻辑；本阶段要保证「同步将来能挂上去，且不需要返工」。**

判断标准只有一条：等同步功能开发时，只需要在预留的接缝里加实现，不需要改 Mac 端已经写好的界面、数据访问路径和生命周期代码。

已确定的环境前提（需求方已就绪）：

| 项 | 值 |
|---|---|
| iCloud Drive 同步目录 | `敲敲同步`（iPhone 与 Mac 同一 Apple ID 下均可见） |
| iCloud 剩余空间 | 47 GB |
| iPhone 设备短名 | `iphone-jack` |
| Mac 设备短名 | `mac-jack` |
| 现状备份 | 已导出完整备份 zip（可用于 Mac 端灌数据验证） |

---

## 1. 工程现状（精确事实，先读完再动手）

| # | 事实 | 位置 |
|---|---|---|
| E1 | Xcode 工程只有一个 target，`SDKROOT = iphoneos`、`IPHONEOS_DEPLOYMENT_TARGET = 18.0`、`TARGETED_DEVICE_FAMILY = "1,2"`、`MARKETING_VERSION = 0.4.5` | `ios/KnockKnock.xcodeproj/project.pbxproj:175,180,280` |
| E2 | 团队是 `7PPJKDAPJZ`（免费 Personal Team，7 天有效） | 同上 `:250`、`docs/实机签名续签指南.md` |
| E3 | Framework **手工链接**，按 SDK 分路径；`OTHER_LDFLAGS = -framework Shared -lsqlite3`；**工程里没有任何 gradle 构建阶段** | 同上 `:252-273` |
| E4 | `shared` 只声明了两个 target：`iosArm64`、`iosSimulatorArm64` | `shared/build.gradle.kts:27-31` |
| E5 | **仓库里没有 gradle wrapper，本机也没有 Gradle**（`which gradle` 为空、`~/.gradle` 不存在、`shared/build/` 不存在） | 实测 |
| E6 | 本机 JDK 是 **25**（Microsoft OpenJDK），Xcode 是 **27.2** | 实测 |
| E7 | Swift 源码 109 个文件，其中 **23 个**依赖 UIKit / PhotosUI / UserNotifications | `ios/KnockKnock/**` |
| E8 | `Info.plist` 含 iOS 专用键：`LSRequiresIPhoneOS`、`UIApplicationSceneManifest`、`UILaunchScreen`、`UIBackgroundModes`、`UIAppFonts`、`UISupportedInterfaceOrientations*` | `ios/Config/Info.plist` |
| E9 | 自定义字体 `InpinHongMengTi_ZZZ_SC_Regular.ttf` 通过 `UIAppFonts` 注册 | 同上、`Resources/Fonts/` |
| E10 | 深链 scheme：`knock:`、`knockknock:` | `Info.plist` `CFBundleURLTypes` |
| E11 | 资源目录：`Assets.xcassets`、`AvatarsKnock`（内置 147 头像）、`Emoji`、`Fonts`、`PhotoStyleRefs` | `ios/KnockKnock/Resources/` |
| E12 | Kotlin 侧入口是 `AppGraphClient.shared`（包 `RhodesAppGraph`），SwiftUI 只碰它，不碰 Kotlin 类型 | `ios/KnockKnock/Bridge/AppGraphClient.swift:1-20`、`AppEnvironment.swift` |

**E5 是本阶段第一优先级**：`Shared.framework` 现在编不出来，iOS 端同样编不出来。Mac 端动工前必须先恢复构建链（§4.1）。

---

## 2. 硬约束（违反任一条都会让同步返工）

| # | 约束 | 为什么 |
|---|---|---|
| C1 | **Swift 端禁止直接读写 SQLite**；所有数据访问必须经 `AppGraphClient` → Kotlin 桥接 | 同步引擎在 Kotlin 里，要独占 DB 连接、在事务内写 `sync_map`；第二条写入路径会破坏游标一致性与触发器语义 |
| C2 | **不得自建第二份数据真相**（SwiftData / Core Data / JSON 缓存 / UserDefaults 存消息） | 同步以 SQLite 为唯一真相；副本必然分叉 |
| C3 | **不得改 `chat_messages.id` 的语义**（本地自增、删除不回退）与既有排序 `ORDER BY timestamp ASC, id ASC` | 跨设备身份用影子表 `uid`，不靠改主键；改主键会牵动 47 件金样与全部历史查询 |
| C4 | **不得把 `rhodes.db` 放进 iCloud Drive 或任何同步目录** | iCloud 按文件块传输，不理解 `-wal`/`-shm`，活动库必被写坏（同步计划书 R1） |
| C5 | **媒体文件只能经 Kotlin `MediaRepository` 落盘**，Swift 不直接写 `Application Support/media/` | 同步搬运的是 `media/<uuid>.<ext>` 这个 ID；绕过 ID 层会造出同步端看不见的孤儿文件 |
| C6 | **不得自行生成跨设备可比较的唯一 ID**（含时间戳拼接、UUID 当消息主键） | `uid` 由 Kotlin 触发器统一生成；多处生成必然重复或无法去重 |
| C7 | **不得新增或修改 DB schema / 迁移** | schema 归属 `shared` 的 `.sqm`；Mac 端擅自加表会与同步迁移 `33.sqm` 冲突 |
| C8 | **文件系统访问必须收敛到单一组件**（将来的 `FolderSyncClient`），禁止在 View 里零散 `FileManager` 调用 | 同步要求所有 iCloud 目录读写走 `NSFileCoordinator` + security-scoped bookmark；散落的调用点无法统一协调 |
| C9 | **保持免费签名可编译**：不得添加 iCloud 容器 entitlement | 免费 Personal Team 拿不到该能力（同步计划书 §9.1）；一旦加上，本地就跑不起来 |
| C10 | **生命周期要有统一触发点**（启动 / 窗口获得焦点 / 发送完成），不得散落在 View 里 | 同步靠这些时机驱动（无后台投递） |

---

## 3. 生成结果的结构（Mac 端要长成什么样）

```
ios/
├── KnockKnock.xcodeproj          # 新增 macOS App target（与 iOS target 并列）
├── Config/
│   ├── Info.plist                # iOS 专用（保持不动）
│   └── Info-macOS.plist          # 新增：去掉 iOS 键，加 ATSApplicationFontsPath
├── KnockKnock/                   # 现有 iOS 代码（按平台条件编译改造）
│   └── Platform/                 # 新增：平台抽象层（§5.2）
└── KnockKnockMac/                # 新增：Mac 专属
    ├── KnockKnockMacApp.swift
    ├── MacRootView.swift         # NavigationSplitView 三栏
    ├── Entitlements/KnockKnock.entitlements
    └── MacFeatures/              # 仅放 Mac 特有布局，业务复用 iOS 的
```

**不要**为 Mac 单开一套业务逻辑。`Features/Chat`、`Features/Settings` 等的 ViewModel 应当两边共用，只把「布局 + 平台服务」分叉。

---

## 4. 施工步骤

### 4.1 先恢复构建链（阻塞项）

```bash
# 1) 装一个 Gradle（仓库无 wrapper，必须外部提供）
brew install gradle          # 或 SDKMAN / 手工下载 8.x 稳定版
gradle --version

# 2) 用 JDK 21 跑 Gradle，不要用系统默认的 25
#    Gradle 8.x 对 JDK 25 支持不完整，Kotlin/Native 链接可能直接失败
#    注意：本机目前只装了 JDK 25，`java_home -v 21` 会静默回落到 25，所以必须显式安装并核对版本
brew install openjdk@21
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
"$JAVA_HOME/bin/java" -version    # 必须显示 21.x，否则不要往下走

# 3) 先证明现有 iOS 产物能编出来（当前 checkout 里 shared/build 不存在）
cd shared && gradle :shared:linkReleaseFrameworkIosArm64 && cd ..
ls shared/build/bin/iosArm64/releaseFramework/Shared.framework
```

**若 `gradle` 与 Kotlin 2.3.21 报兼容性警告/错误**：调整 Gradle 版本（优先 8.x 稳定分支），不要动 `gradle/libs.versions.toml` 里的 Kotlin 版本——那会牵动整个 iOS 构建链。

### 4.2 `shared` 加 macOS target

`shared/build.gradle.kts`：

```kotlin
val macosTarget = macosArm64()
macosTarget.binaries.framework { baseName = "Shared"; isStatic = true }
```

产物路径：`shared/build/bin/macosArm64/releaseFramework/Shared.framework`。验证：

```bash
cd shared && gradle :shared:linkReleaseFrameworkMacosArm64
```

### 4.3 拆分 `appleMain` 源集（关键：让 iOS/macOS 共用 50 个文件）

现状 `iosMain` 共 **54** 个 Kotlin 文件，其中**只有 4 个**依赖 UIKit：

| 留在 `iosMain` | 依赖 |
|---|---|
| `ui/util/PlatformUtils.ios.kt` | UIKit |
| `platform/IosNotificationScheduler.kt` | UIKit / UserNotifications |
| `platform/IosPlatformServices.kt` | UIKit |
| `iosbridge/PhotoBridge.kt` | UIKit |

其余 50 个（`files/`、`db/DatabaseLocations.ios.kt`、`settings/SettingsFactory.ios.kt`、`settings/JsonSettingsStore.ios.kt`、`security/KeychainStore.ios.kt`、`PlatformSync.ios.kt`、`PlatformLog.ios.kt`、`iosbridge/*` 绝大部分）**全部上移到 `appleMain`**：

```kotlin
val appleMain = sourceSets.create("appleMain")
val iosMain = sourceSets.getByName("iosMain")
val macosMain = sourceSets.getByName("macosMain")
iosMain.dependsOn(appleMain)
macosMain.dependsOn(appleMain)
appleMain.dependsOn(commonMain)
```

要点：

- 逐个移动文件、**移一个编一次**，不要一次性 `git mv` 50 个文件——出错时无法定位。
- `iosbridge/*Bridge.kt` 大多只依赖 Foundation/Kotlin，可直接上移；`PhotoBridge.kt` 例外。
- `DatabaseLocations.ios.kt` 的 macOS 路径语义相同（`Application Support/rhodes.db`），上移后无需改实现。
- **`KeychainStore.ios.kt` 单独验证**：macOS 的 Keychain 访问组语义与 iOS 不同，可能需要 `kSecAttrAccessible` 之外的参数；这是同步计划书 R6 的已知风险。
- 拆分完成后的**验收**：iOS 端 `gradle :shared:linkReleaseFrameworkIosArm64` + Xcode 出包，功能与改动前一致（跑一遍现有自检 `App/SelfTest.swift`）。

### 4.4 Xcode 加 macOS target

在 `project.pbxproj`（或 Xcode UI）中新增 macOS App target，与 iOS target 并列。必需的 build settings：

| 设置 | 值 |
|---|---|
| `SDKROOT` | `macosx` |
| `MACOSX_DEPLOYMENT_TARGET` | `14.0` |
| `FRAMEWORK_SEARCH_PATHS[sdk=macosx*]` | `$(inherited) $(SRCROOT)/../shared/build/bin/macosArm64/releaseFramework` |
| `OTHER_LDFLAGS` | `$(inherited) -framework Shared -lsqlite3` |
| `LD_RUNPATH_SEARCH_PATHS` | `$(inherited) @executable_path/../Frameworks` |
| `INFOPLIST_FILE` | `Config/Info-macOS.plist` |
| `PRODUCT_BUNDLE_IDENTIFIER` | 建议 `com.rhodeslink.app.mac`（与 iOS 区分，便于同机共存） |
| `CODE_SIGN_ENTITLEMENTS` | `KnockKnockMac/Entitlements/KnockKnock.entitlements` |
| `DEVELOPMENT_TEAM` | `7PPJKDAPJZ`（免费团队，Mac 无需注册设备） |

> 若沿用同一个 bundle id：iOS 与 macOS 沙盒容器会共用 `Application Support`，**数据库会互相锁死**。因此 Mac 端二选一——独立 bundle id（推荐，可同机共存），或在首次启动时把 DB 复制到 Mac 自有容器。这一条要在写代码前定下来。

### 4.5 `Info-macOS.plist`

从 iOS 的 `Config/Info.plist` 派生，**删除** `LSRequiresIPhoneOS`、`UIApplicationSceneManifest`、`UILaunchScreen`、`UIBackgroundModes`、`UISupportedInterfaceOrientations*`、`UIAppFonts`；**保留** `CFBundleURLTypes`（深链 `knock:`、`knockknock:`）、`CFBundleDisplayName`、版本号键；**新增**：

```xml
<key>ATSApplicationFontsPath</key><string>Fonts</string>
```

（`UIAppFonts` 在 macOS 无效，字体要靠 `ATSApplicationFontsPath` 指向 bundle 内字体目录。）

### 4.6 Entitlements（沙盒）

```xml
<key>com.apple.security.app-sandbox</key><true/>
<key>com.apple.security.files.user-selected.read-write</key><true/>   <!-- 同步目录授权 -->
<key>com.apple.security.network.client</key><true/>                    <!-- 调 AI 供应商 API -->
<key>com.apple.security.files.downloads.read-write</key><false/>       <!-- 按需 -->
```

- **不要**加 `com.apple.security.icloud` 相关键（C9）。
- 沙盒开启后，AI 供应商请求、图片保存都要显式授权，逐个验证。

### 4.7 平台服务适配清单

| iOS 实现 | macOS 对应 | 归属任务 |
|---|---|---|
| `BGTaskScheduler`（`App/A7BackgroundRefresh.swift`） | macOS 无此 API：删除或改 `Timer`；A7 延迟任务退化为「前台 tick + 启动补算」（现有行为，见 `specs/a7-delay-task-spec.md`） | 必做 |
| `UNUserNotificationCenter` | macOS 可用，但需申请用户权限、且通知样式不同 | 必做 |
| `UIImageWriteToSavedPhotosAlbum`（`Bridge/KnockPhotoSaver.swift`） | macOS 无相册：改为保存到 `~/Pictures` 或 `NSSavePanel` | 必做 |
| `PHPickerViewController` / `UIImagePickerController`（`Bridge/PhotoReferenceProvider.swift`） | 改 `NSOpenPanel` | 必做 |
| `UIPasteboard` | `NSPasteboard` | 必做 |
| `UIImpactFeedbackGenerator` 触感 | macOS 无触感：封装空实现 | 必做 |
| Keychain（`security/KeychainStore.ios.kt`） | 可用，但访问组/`kSecAttrAccessible` 需验证 | 必做（C6 风险点） |
| 深链 `knock://` | macOS 走 `CFBundleURLTypes` + `NSAppleEventManager` / `onOpenURL` | 可延后 |

### 4.8 Swift 的平台绑定文件（23 个）

**策略：条件编译 + 抽象层，不逐文件重写。**

| 分组 | 文件 | 处理 |
|---|---|---|
| DesignSystem（9） | `EmojiImage`、`KnockSwipeBack`、`GlassInputBar`、`GlassTokens`、`RoleAvatar`、`KnockTexture`、`KnockTypography`、`KnockMegaTextBackground`、`KnockContextMenu` | 用 `#if os(iOS)` / `#if os(macOS)` 拆分支；`KnockSwipeBack`（边缘右划）在 Mac 上直接不编译 |
| 相册/图片（2） | `Bridge/KnockPhotoSaver`、`Bridge/PhotoReferenceProvider` | 抽出 `PlatformPhotoSaver` / `PlatformPhotoPicker` 两个协议，两端各写实现 |
| 设置（3） | `Features/Settings/BackupSettingsView`、`SettingsView`、`SettingsKnockStyle` | 主要是布局与 `UIImage` 使用；条件编译 |
| 聊天（4） | `Features/Chat/ChatViewModel`、`ChatOpsAutomation`、`ChatView`、`ChatRefreshAutomation` | 粘贴板/触感抽象掉；`ChatViewModel` 是业务核心，**尽量保持两端共用** |
| 群聊（1） | `Features/GroupChat/GroupChatViewModel` | 同上 |
| 角色（3） | `Features/Roles/AvatarRenderAutomation`、`RolesView`、`RoleEditView` | 头像裁剪/渲染走 `PlatformImage`（`UIImage` ↔ `NSImage`） |
| 动态（1） | `Features/Moments/MomentsView` | 条件编译 |

新增的抽象层（建议放 `ios/KnockKnock/Platform/`）：

```
PlatformPasteboard.swift      // UIPasteboard / NSPasteboard
PlatformHaptics.swift         // 触感 / 空实现
PlatformImage.swift           // UIImage ↔ NSImage、裁剪、缩放
PlatformPhotoPicker.swift     // PHPicker / NSOpenPanel
PlatformNotifier.swift        // 通知权限与投递
```

---

## 5. 为同步预留的接缝（本阶段只留位置，不写实现）

### 5.1 设备标识

设置页「同步」分组里显示一行：

```
本机设备名：mac-jack        [修改]
```

- 本阶段**只做 UI 占位 + 读取展示，不新增任何设置键**（避免与同步开发分支冲突，§7 边界表）。
- 将来键名约定为 `sync_device_name`（默认 `mac-jack`）。改名等于新设备，所以 UI 上要有「改名会被视作新设备」的提示位。

### 5.2 同步目录入口

设置页预留一个分组，本阶段处于禁用态：

```
同步目录：未接入（开发中）
[选择同步目录]  ← 禁用，点击显示「同步功能尚未开放」
```

将来调用 `NSOpenPanel`（`canChooseDirectories = true`）选 `敲敲同步`，存 security-scoped bookmark。

### 5.3 统一触发点（C10）

**本阶段就建好这个单例，哪怕里面是空实现**——这是让同步能挂上去的关键接缝：

```swift
final class SyncTrigger {
    static let shared = SyncTrigger()
    private init() {}

    func onAppLaunch() { /* 同步接入点 1 */ }
    func onWindowFocus() { /* 同步接入点 2（scenePhase == .active / NSWindow didBecomeKey） */ }
    func onLocalWrite() { /* 同步接入点 3（发送消息、删除、改角色后调用，内部应去抖 3s） */ }
    func onManualRequest() { /* 设置页「立即同步」按钮 */ }
}
```

调用位置（**现在就要埋**）：

| 时机 | 位置 |
|---|---|
| App 启动 | `KnockKnockMacApp` 的 `.task` |
| 窗口获得焦点 | `MacRootView` 的 `.onChange(of: scenePhase)` 或 `NSWindow.didBecomeKeyNotification` |
| 本地写入后 | 发送消息、删除消息/会话、编辑角色、保存设置之后（各 ViewModel 的写操作尾部各一行） |

这些埋点现在是空调用、零副作用；同步开发时只改 `SyncTrigger` 内部，**不改调用方**——这就是「不返工」的含义。

### 5.4 `FolderStore` 协议（将来的实现点，签名先定好）

```swift
protocol FolderStore {
    func ensureAuthorized() -> Bool                       // 校验 bookmark 是否仍有效
    func requestAccess() -> URL?                           // 触发目录选择（NSOpenPanel）
    func fileSize(of relativePath: String) -> Int64?       // nil = 不存在
    func read(from relativePath: String, offset: Int64) -> Data?
    func append(_ data: Data, to relativePath: String) throws
    func listFiles(prefix: String) -> [String]
    func copyInto(url: URL, as relativePath: String) throws
    func remove(relativePath: String) throws
}
```

Swift 侧实现它并传给 Kotlin（Kotlin 定义同名接口，Swift 侧 conformance）。**本阶段只需把协议文件建好、留空实现**，不接任何调用。

### 5.5 数据访问路径（必须遵守）

```
SwiftUI → AppGraphClient / XxxClient → Kotlin Bridge → Repository → SQLDelight
```

不允许出现第二条路径。审查方法：`grep -rn "sqlite3_\|SQLite3\b" ios/` 应当**零命中**（`-lsqlite3` 只供 Kotlin/Native 静态链接使用）。

### 5.6 媒体路径

图片一律 `MediaRepository.ingest()` 落盘 → `media/<uuid>.<ext>`；读取用桥接给出的解析 URL。Swift 不得拼接 `Application Support/media/...` 路径。

---

## 6. 验收标准（Mac 端「同步就绪」的 DoD）

| # | 项 | 判定方式 |
|---|---|---|
| M1 | `gradle :shared:linkReleaseFrameworkMacosArm64` 成功 | 产物存在 |
| M2 | iOS target 构建与改动前一致（未回归） | iOS 出包 + `SelfTest` 通过 |
| M3 | Mac App 能启动、能打开 DB、显示会话与消息 | 用已导出的备份 zip 灌入数据后目视 |
| M4 | Mac 上能发一条消息并落库（复用 Kotlin 引擎） | 重启后仍在 |
| M5 | 设置页存在「同步」分组：设备名（`mac-jack`）、目录占位（禁用）、`SyncTrigger` 已有手动按钮位置（禁用） | 目视 |
| M6 | `SyncTrigger` 的 4 个接入点在代码中被真实调用（空实现） | 代码审查 + 断点 |
| M7 | `FolderStore` 协议文件存在、有 iOS/macOS 各一份空实现 | 代码审查 |
| M8 | `grep -rn "sqlite3_" ios/` 零命中 | 命令 |
| M9 | 无 iCloud entitlement，免费签名可在本机运行 | 工程设置 |
| M10 | 字体、147 内置头像、Emoji 资源在 Mac 上正常渲染 | 目视 |

---

## 7. 并行开发边界（重要：同一仓库里有另一个 agent 在做同步）

| 区域 | 归属 | 说明 |
|---|---|---|
| `ios/**`（含新 macOS target、`Platform/`、`KnockKnockMac/`） | **Mac agent 独占** | 同步 agent 不动这里 |
| `shared/build.gradle.kts` 的 target 声明与 `appleMain` 拆分 | **Mac agent 负责**（§4.2/4.3） | 同步 agent 若也要改，先合并本阶段 |
| `shared/**/sync/`、`db/33.sqm`、`db/SyncMap.sq`、`iosbridge/SyncBridge.kt` | 同步 agent 独占 | Mac agent 不动 |
| `shared/iosMain/.../iosbridge/IosAppGraph.kt` | **双方都会碰**（Mac 挂载点 / 同步挂载点） | 建议：本阶段只由 Mac agent 改一次（加 macOS 分支），同步 agent 后续再改 |
| `docs/**`、`specs/**` | 各自新建文件，不互相改 | — |
| 设置键（`sync_*`） | 同步 agent | Mac 端本阶段只做 UI 占位，**不写 key**（§5.1） |

---

## 8. 建议的任务顺序

| 步骤 | 内容 | 验证 |
|---|---|---|
| M-1 | 恢复 Gradle + JDK 21，编出 iOS framework（§4.1） | `ls shared/build/bin/iosArm64/releaseFramework` |
| M-2 | 加 `macosArm64` target，编出 macOS framework（§4.2） | 产物存在 |
| M-3 | `appleMain` 拆分（每移 5 个文件编一次）（§4.3） | iOS 构建不回归 |
| M-4 | Xcode macOS target + plist + entitlements（§4.4–4.6） | Mac App 能启动到空界面 |
| M-5 | 数据打通：DB 路径、备份导入灌数据、会话列表可见 | M3 |
| M-6 | 平台抽象层 + 23 个文件的条件编译（§4.8） | 聊天可发消息（M4） |
| M-7 | Mac 三栏 UI（`NavigationSplitView`） | 目视 |
| M-8 | 同步接缝：`SyncTrigger` + `FolderStore` + 设置页占位（§5） | M5–M7 |

---

## 9. 已知坑

| # | 坑 | 现象 | 对策 |
|---|---|---|---|
| P1 | 用 JDK 25 跑 Gradle 8.x | Kotlin/Native 链接失败或 Gradle 直接拒绝 | 固定 `JAVA_HOME` 到 JDK 21 |
| P2 | macOS framework 没编就改 pbxproj | 链接报 `framework not found Shared` | 先出产物再配置路径 |
| P3 | 沙盒下访问 `Application Support` | 首次运行 DB 打不开 | 用 App 容器内路径（`FileManager.containerURL`），不要拼绝对路径 |
| P4 | iOS/macOS 同 bundle id | 两端争同一 DB 文件，写入冲突崩溃 | 用不同 bundle id（§4.4 注） |
| P5 | 字体不生效 | Mac 上回退系统字体，品牌字形丢失 | `ATSApplicationFontsPath` 指向 bundle 内 `Fonts` |
| P6 | `UIImage` 相关 API 在 macOS 不存在 | 编译报错一大片 | 先建 `PlatformImage`，再逐文件改；不要边改边猜 |
| P7 | Keychain 在 macOS 上读写失败 | 供应商 API Key 读不到，聊天退回演示模式 | `appleMain` 拆分后第一时间验证 Keychain；必要时 macOS 分支用 `kSecAttrAccessibleAfterFirstUnlock` |
| P8 | 通知权限未申请 | Mac 上 A7 主动消息不弹 | 首次启动申请 `UNUserNotificationCenter` 授权 |
| P9 | `-lsqlite3` 漏配 | 链接报 sqlite3 符号缺失 | `OTHER_LDFLAGS` 保留 `-lsqlite3` |
| P10 | 把同步目录选到「桌面」等非 iCloud 路径 | 后续同步只在单机生效，误以为坏了 | 选目录时校验路径包含 `Mobile Documents`（iCloud Drive），否则提示 |

---

## 10. 与同步功能的对接清单（后续交接用）

同步 agent 接手时，Mac 端只需提供这四样东西，其余全在 Kotlin：

1. `FolderStore` 的 macOS 实现（`NSOpenPanel` + security-scoped bookmark + `NSFileCoordinator`）
2. `SyncTrigger` 内部的真实调度（去抖、互斥、状态回调到 UI）
3. 设置页「同步」分组的启用（设备名、目录、状态、立即同步、诊断）
4. `IosAppGraph` 里新增 `sync` 桥接字段的 Swift 侧包装（`AppGraphClient` 加一个 `sync` 访问器）

Kotlin 侧（同步 agent 负责）：`SyncEngine`、`SyncWire`、`LamportClock`、`SyncMapRepo`、`MediaSync`、`SyncBridge`，以及迁移 `33.sqm`。详见同步计划书 §7。

---

## 附录 A：关键路径速查

| 用途 | 路径 |
|---|---|
| Xcode 工程 | `ios/KnockKnock.xcodeproj` |
| iOS Info.plist | `ios/Config/Info.plist` |
| KMP 构建 | `shared/build.gradle.kts` |
| 版本目录（Kotlin 2.3.21 / Ktor 3.0.3 / SQLDelight 2.2.1） | `gradle/libs.versions.toml` |
| iOS 框架产物 | `shared/build/bin/iosArm64/releaseFramework/Shared.framework` |
| macOS 框架产物（新增） | `shared/build/bin/macosArm64/releaseFramework/Shared.framework` |
| Kotlin 入口 | `shared/src/iosMain/.../iosbridge/IosAppGraph.kt` |
| Swift 唯一入口 | `ios/KnockKnock/Bridge/AppGraphClient.swift` |
| 备份/恢复（灌数据用） | `ios/KnockKnock/Bridge/DataBackupClient.swift`、`specs/backup-full-restore-spec.md` |
| 平台绑定文件清单（23） | 本文 §4.8 |

## 附录 B：给 Mac agent 的第一条命令

```bash
cd "/Users/jackchen/Downloads/敲敲开发 workplace/rhodeslink_ios"
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
"$JAVA_HOME/bin/java" -version   # 先确认是 21.x
gradle :shared:linkReleaseFrameworkIosArm64 --project-dir shared
```

跑通这一步之前不要改任何 Xcode 工程文件。