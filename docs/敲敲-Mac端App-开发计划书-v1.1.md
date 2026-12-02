# 敲敲门 · Mac 端 App 开发计划书 v1.1（同步就绪）

> 版本：v1.1（2026-12-02）｜**替代 v1.0**
> v1.1 变更：并入 `docs/敲敲-Mac端开发参考-同步就绪-v1.0.md` 的约束 C1–C10、接缝（`SyncTrigger` / `FolderStore` / 设置占位）与验收 M1–M10；同步就绪从「将来注意」升为**必做阶段 P6**；修正 bundle id、沙盒、JDK、iosMain 拆分四处与参考文档的冲突（见附录 B）。
> 目标：**在同一个代码库、同一套业务逻辑上，加一个 macOS 原生 target**；不重写、不重设计、不上架，但**要为跨设备同步留好接缝，将来不返工**。
> 适用仓库：`jixu0504/KnockKnock_ios`（本地 `rhodeslink_ios`，v0.4.5 / build 19）
> 关联文档：`docs/敲敲-多设备消息同步-开发计划书-v1.1-iCloud版.md`（下称「同步计划书」）、`docs/敲敲-Mac端开发参考-同步就绪-v1.0.md`（下称「参考文档」）

---

## 0.1 已确认决策（需求方 2026-12-02）

| # | 决策 | 值 | 影响 |
|---|---|---|---|
| D-M1 | bundle id | **`com.xsbcjx.knockknock.mac`**（独立值） | 与 iOS 分容器，可同机共存；Mac 端需重填供应商配置 |
| D-M2 | Mac UI 形态 | **改为两栏桌面布局**（2026-12-02 修订，见 §0.2）：背景大字 + 顶部品牌栏 + 左栏（会话列表）+ 右栏（聊天），不做三栏 | 原「标签页」方案作废；P5 由「三栏」改为「两栏」，已实施 |
| D-M3 | 生图（角色照片生成） | **首版保留** | 仅多写 mac 头像放大实现（~30 行 CoreGraphics）；兼容层本就要做 |
| D-M4 | 分发 | **只自用**：ad-hoc 签名，不上架、不公证、不做 Developer ID | 无 $99/年、无 7 天过期；产物拷 `/Applications` 即用 |
| D-M5 | 同步 | 本阶段只留接缝（P6），不实现 | 见 §4、§9.2 |

> 依据 D-M2，**本期交付范围 = P0–P4 + P6 + P7 + P8**（可压缩），P5 不排期。

### 0.2 Mac UI 规格（2026-12-02 定稿，按需求方参考图）

**布局三层（悬浮感是核心）**

```
第 1 层：背景 —— 深色 canvas + ZENLESS 大字滚动块 + 斜切纹理（KnockMegaTextBackground / KnockTexture，规格同 iOS）
第 2 层：顶部品牌栏 —— 独立圆角面板，左侧黄色手机 logo + 「knock knock」白粗体小写字；
        右侧红色 X 关闭键【不做，留空】
第 3 层：下方两栏 —— 左栏（约 320pt）+ 右栏（自适应），各自独立圆角面板，中间留缝
```

三个面板圆角 20pt、实色（非毛玻璃）、1.5pt 描边，与窗口边缘留 18pt 边距。

**左栏**
- 顶部胶囊分段栏：左「单人图标」= 私聊会话；右「双人图标」= 群聊。选中 = 电光黄胶囊 + 黑图标。
- 会话列表：胶囊行（高约 62pt），圆形头像 + 名字 + 摘要；选中 = 电光黄底 + 黑字。
- 空态：`KnockNoDataRow` 占位行（沿用设计系统既有样式）。
- 底部角色胶囊「日常信息 ▲」：展开后三项，均作用于右侧当前角色 ——
  | 项 | 行为 |
  |---|---|
  | 日常信息 | 人设编辑（`RoleEditView`） |
  | 关键信息 | 聊天模式切换（线上/线下/导演） |
  | 活动信息 | 添加关系（`RelationsView`） |
  无选中角色时置灰不可用。

**右栏**
- 顶栏：小图标 + 角色名/群名 + 右侧操作（群聊含模式胶囊、成员、更多）。
- 消息区：复用 `MessageBubble`；顶部有**滚动渐隐边界**（macOS 26+ 用 `scrollEdgeEffectStyle(.soft, for: .top)`，低版本 34pt 同色渐变兜底）。
- 底部：复用 `GlassInputBar`。

**明确不做**
- 红色 X 关闭键（留空）
- 临时群聊（Mac 端完全不可见、无入口）
- 三栏 `NavigationSplitView`

**实施记录**：`ios/KnockKnockMac/` 新增 6 文件（MacRootView / MacSidebar / MacSidebarModel / MacChatPane / MacRoleMenu / MacCommands）；共享层改动均为**可选参数、默认值保持 iOS 原行为**（ChatView/GroupChatView/RelationsView/KnockBars/KnockSurfaces/KnockTexture/KnockMegaTextBackground）。

**顺带修复的既有缺陷**：`MacRootContent` 原是 `private struct`，mangled name 含地址导致每次编译都变 → 窗口状态恢复失败后 AppKit 不补建窗口（表现「有进程无窗口」），改为 internal 后稳定。

**P0/P1 实测结论（2026-12-02）**：工具链装在 `toolchain/`（Temurin JDK 21.0.13.1 + Gradle 8.14，`env.sh` 统一导出 `JAVA_HOME`/`GRADLE_USER_HOME`/`KONAN_DATA_DIR`；官方 adoptium 源约 50KB/s，改用清华/Tencent 镜像）。`macosArm64` framework 与 iOS framework 均产出 arm64，**iOS 无回归**；`appleMain` 51 文件、`iosMain` 3 文件、`macosMain` 2 文件，与 §7.1 预期一致。

---

## 0. 一句话结论

Mac 端**不新写一个 App**：现有工程是「KMP 共享领域层 + SwiftUI 壳」，Mac 端要做的是**新增一个 macOS target、隔离 UIKit、换一个 Mac 外壳，并把同步的 4 个接缝先埋好（空实现）**。业务代码（聊天、群聊、记忆、印象、动态、日记、备份、生图）一行不改就能复用。

| 路线 | 新写代码 | 工期（单人，参考值） | 含同步接缝 | 体验 |
|---|---|---|---|---|
| **L0**「Designed for iPad」直接跑在 Mac | 0 行 | **0 人日** | ❌ | iPad 版塞进 Mac 窗口，固定比例、无 Mac 菜单 |
| **L1** 能聊天的 Mac 版（沿用 TabView 壳） | ~1,200 行 | **约 9 人日** | ✅ | 功能 100% 在，布局仍是手机形态 |
| **L2** 日常可用（三栏壳） | ~1,600 行 | 约 11.5 人日 | ✅ | 分栏布局；**本期不做，列为后续迭代（D-M2）** |
| **L3** 完整（通知、保存、验收、打包） | ~1,800 行 | **约 14 人日** | ✅ | 与 iOS 功能对齐，ad-hoc 签名装到「应用程序」 |
| Mac Catalyst | — | 不可行 | — | Kotlin/Native 没有 `macabi` target |
| 重写 Mac 原生界面 | 4 万行起 | 数月 | — | 明确不做 |

**选型：L2 + 复用现有代码，14 人日封顶；先做 L1 验证链路（含 P6 接缝），再补三栏壳。**

---

## 1. 现状盘点（数字为本仓库实测）

### 1.1 可复用资产

| 资产 | 规模 | 位置 | Mac 端能否直接用 |
|---|---|---|---|
| Kotlin 共享领域层（DB / 聊天 / 群聊 / 记忆 / 印象 / 备份 / 生图） | `commonMain` 全部 | `shared/src/commonMain` | **能**，只差一个 macOS 编译目标 |
| KMP 平台实现（文件、Keychain、设置、HTTP、SQLite） | 54 个 `iosMain` 文件 | `shared/src/iosMain` | **能**，除 3 个 UIKit 文件与 2 处 UIKit 调用外都可上移复用 |
| SwiftUI 业务界面 | 109 文件 / 41,397 行 | `ios/KnockKnock/Features` | **能**，绝大多数零改动 |
| 设计系统 | 24 文件 | `ios/KnockKnock/DesignSystem` | 能，少量 UIKit 适配 |
| 资源（头像、表情、字体、风格参考图） | 随包资源 | `ios/KnockKnock/Resources` | 能 |
| 备份管线（灌历史数据用） | 已有 | `backup/` + 设置页 | 能，**Mac 首装的历史来源**（§9.1） |

### 1.2 平台耦合清单（Mac 端真正要处理的部分）

| 耦合点 | 文件数 | 具体 | 处理方式 |
|---|---|---|---|
| UIKit 图像 / 字体绘制 | 7 | `UIImage`、`UIGraphicsImageRenderer`、`UIColor`、`UIFont`、`UIFontMetrics`（`KnockTexture`、`KnockMegaTextBackground`、`KnockTypography`、`PhotoReferenceProvider`、`AvatarRenderAutomation` 等） | 兼容层 + 个别文件分支 |
| UIKit 交互探针 | 2 | `KnockSwipeBack`（导航手势）、`KnockContextMenu`（滚动锁 / 触觉） | Mac 直接关掉 |
| `UIApplication` / `UIResponder` / `UIWindowScene` | 2 | `GlassInputBar`（键盘通知）、`RolesView` | 兼容层空实现 |
| `UIPasteboard` | 2 | `ChatViewModel`、`GroupChatViewModel` | `PlatformPasteboard`（§7.2） |
| `Photos`（保存到相册） | 1 | `KnockPhotoSaver` | `PlatformPhotoSaver` → `NSSavePanel` |
| `BackgroundTasks` | 1 | `A7BackgroundRefresh` | Mac 不注册 |
| `PhotosUI` / `PhotosPicker` | 3 | 选图（`ChatView`、`RoleEditView`、`MomentsView`） | **跨平台可用，零改动** |
| iOS 专属 SwiftUI 修饰符 | 14 | `.toolbar(.hidden, for: .navigationBar/.tabBar)` | 封装成 no-op（§7.2） |
| iOS 专属输入修饰符 | 9 | `.textInputAutocapitalization`、`.keyboardType` | `#if os(iOS)` 或兼容层 |
| iOS 独占视图 | 4 | `.fullScreenCover` | Mac 上用 `.sheet` |

**已确认 macOS 可用的**：`presentationDetents`、`scrollDismissesKeyboard`、`submitLabel`（macOS 13+）、`onScrollGeometryChange`（macOS 15+）、`NavigationStack`、`fileImporter`、`PhotosPicker`、`UNUserNotificationCenter`、`NSUserDefaults`、Ktor Darwin、SQLDelight native driver、multiplatform-settings、Keychain（GenericPassword）。

### 1.3 环境与前置条件

| 项 | 值 | 影响 |
|---|---|---|
| Xcode | 27.2（macOS 27.2 SDK） | `MACOSX_DEPLOYMENT_TARGET` 取 **15.0**（`onScrollGeometryChange` 是 macOS 15 API，见附录 B-1） |
| 机器 | Apple Silicon / macOS 27.0.1 / 16 GB / 剩余 53 GB | 只做 `macosArm64`，不做 Intel / Universal |
| JDK | 本机 **25**（Microsoft OpenJDK） | **必须另装 JDK 21** 跑 Gradle（参考文档 P1） |
| **Gradle** | **本机没有**（无 `gradlew`、无 `~/.gradle`、无 `~/.konan`、无 `shared/build`） | P0 第一件事；首次下载 Kotlin/Native 约 2 GB |
| 现有工程形态 | 单 target、`PBXFileSystemSynchronizedRootGroup`（文件夹自动纳入编译）、框架走 `FRAMEWORK_SEARCH_PATHS`、`OTHER_LDFLAGS = -framework Shared -lsqlite3` | 加 target 成本低，但**两个 target 编译同一批 Swift** |
| 同步侧环境（需求方已就绪） | iCloud 目录 `敲敲同步`、剩余 47 GB、设备短名 `iphone-jack` / `mac-jack`、已导出备份 zip | 本阶段只用备份 zip 灌数据；同步目录不碰 |

### 1.4 上游已定决策

同步计划书 **D9**：Mac 用原生 macOS target（`macosArm64`），不用 Catalyst；**D5**：iOS 18 / macOS 14 起。参考文档 **C1–C10**：本阶段不得违反的十条同步约束（§4）。

---

## 2. 路线选择

### 2.1 L0：Designed for iPad（0 人日，只作过渡）

Xcode 运行目标选「My Mac (Designed for iPad)」，现有 iOS 包直接在 Apple Silicon Mac 上跑。零代码、今天可用；但固定比例窗口、无 Mac 菜单、鼠标当手指。**用途**：P0 阶段验证「共享层数据能打开、聊天能跑」，同时给 Mac 端定 UI 基线。**不作为交付形态，也不满足同步就绪要求**。

### 2.2 Mac Catalyst（不可行）

Catalyst 需要 `maccatalyst` ABI 的 `Shared.framework`，Kotlin/Native 至今没有 `macabi` 目标；社区拼链接参数的做法与 KGP 2.3.21 不兼容。**结论：不走**（与 D9 一致）。

### 2.3 原生 macOS target（推荐，本计划）

```
shared/  ──macosArm64()──►  Shared.framework (macOS)
         ──iosArm64()────►  Shared.framework (iOS)
ios/KnockKnock/*.swift   ──►  KnockKnock (iOS target)
                         └──►  KnockKnockMac (macOS target，新增)
                                 ├─ 共享组：编译 KnockKnock/ 里全部业务与设计系统
                                 └─ 专有组：ios/KnockKnockMac/ 里的入口、外壳、平台实现
```

复用率：业务逻辑 100%，界面 95%+；新写的是「兼容层 + 平台抽象 + Mac 外壳 + 同步接缝」。

### 2.4 重写 Mac 原生界面（不选）

4 万行 SwiftUI 重做一遍才「像 Mac App」，与「尽量减少工作量」直接冲突。明确不做。

---

## 3. 目标与非目标

### 3.1 目标（全部继承，不开发新业务功能）

| 模块 | Mac 上 | 说明 |
|---|---|---|
| 私聊（流式、停止、重试、引用、撤回、图片、三模式） | ✅ | 沿用 `ChatView` + 共享引擎 |
| 群聊 / 临时群 / 成员管理 | ✅ | 沿用 `GroupChatView` |
| 联系人 / 角色 / 人设 / 关系网 | ✅ | 沿用 `RolesView` |
| 动态 / 日记 / 印象 / 排行榜 / 记忆 / 知识库 | ✅ | 沿用各 Feature 页 |
| 设置（供应商、外观、聊天表现、提示词、通知、备份、日志） | ✅ | 少数项 Mac 上只读/隐藏 |
| 完整备份 / 聊天导入导出 / 角色卡 | ✅ | macOS 原生 `fileImporter` / `fileExporter` |
| 角色照片生成 | ✅（可延后） | 参考图缩放走 UIKit，需 mac 实现；砍掉省 1–1.5 人日 |
| 本地通知 | ✅（P7） | `UNUserNotificationCenter` macOS 可用 |
| **同步就绪接缝** | ✅（P6，必做） | 见 §4、§6-P6 |
| 多设备同步**功能** | ❌ 本阶段不实现 | 见同步计划书；Mac 端只留接缝 |

### 3.2 非目标（写清楚，防工作量膨胀）

- ❌ 本阶段实现任何同步逻辑、写任何 `sync_*` 设置键、改任何 schema
- ❌ Mac App Store 上架、公证、自动更新
- ❌ Intel Mac / Universal Binary（只 arm64）
- ❌ 多窗口、菜单栏常驻、全局快捷键
- ❌ 像素级 Mac 视觉规范（不重做设计系统）
- ❌ 把 iOS 代码改成「跨平台正确写法」的大重构（只加兼容层与条件编译）
- ❌ 记忆 / 印象 / 动态跨设备同步（同步计划书已明确不同步）

---

## 4. 同步就绪约束（本阶段不实现同步，但不得让同步返工）

### 4.1 十条硬约束与本计划的落点

| # | 约束（来自参考文档 §2） | 本计划怎么保证 |
|---|---|---|
| C1 | Swift 禁止直接读写 SQLite，数据只经 `AppGraphClient` → Kotlin 桥 | Mac 端不新增任何数据访问；P4/P6 验收含 `grep -rn "sqlite3_" ios/` 零命中 |
| C2 | 不得自建第二份数据真相（SwiftData / Core Data / JSON / UserDefaults 存消息） | Mac 壳只持 UI 状态；`SyncTrigger` 不缓存数据 |
| C3 | 不得改 `chat_messages.id` 语义与 `ORDER BY timestamp, id` | 本计划不动 schema、不动查询 |
| C4 | `rhodes.db` 绝不放 iCloud / 同步目录 | §9.1 明确：同步只搬 `.jsonl` + `media/`，库留在本地容器 |
| C5 | 媒体只能经 Kotlin `MediaRepository` 落盘 | 兼容层只读不写；`MacPhotoSaver` 只做「导出到用户选的路径」，不写 `media/` |
| C6 | 不得自造跨设备唯一 ID | Mac 端不生成任何 ID；`uid` 留给同步的触发器 |
| C7 | 不得新增 / 修改 DB schema 与迁移 | 本阶段 schema 保持 33；`33.sqm` 属同步 agent |
| C8 | 文件系统访问收敛到单一组件（将来的 `FolderStore`） | 现有 `.fileImporter`（备份/知识库）是用户选区导入，允许；**新增文件访问一律走 `Platform/` 或 `Sync/`** |
| C9 | 不加 iCloud 容器 entitlement，免费签名可编 | entitlements 只有沙盒 + 用户选区读写 + 网络（§8） |
| C10 | 生命周期触发点统一，不散落在 View | P6 建 `SyncTrigger` 单例，4 个接入点统一埋 |

### 4.2 接缝设计（P6 交付，本阶段全为空实现）

```swift
// ios/KnockKnock/Sync/SyncTrigger.swift —— 现在只有空调用，同步时只改内部
final class SyncTrigger {
    static let shared = SyncTrigger()
    func onAppLaunch() {}     // 启动
    func onWindowFocus() {}   // 窗口获得焦点 / scenePhase == .active
    func onLocalWrite() {}    // 发送、删除、改角色后调用（将来内部去抖 3s）
    func onManualRequest() {} // 设置页「立即同步」（本阶段按钮禁用）
}

// ios/KnockKnock/Sync/FolderStore.swift —— 签名先定，mac 实现留空
protocol FolderStore {
    func ensureAuthorized() -> Bool
    func requestAccess() -> URL?
    func fileSize(of relativePath: String) -> Int64?
    func read(from relativePath: String, offset: Int64) -> Data?
    func append(_ data: Data, to relativePath: String) throws
    func listFiles(prefix: String) -> [String]
    func copyInto(url: URL, as relativePath: String) throws
    func remove(relativePath: String) throws
}
```

设置页「同步」分组（本阶段禁用态，**不写任何设置键**）：

```
本机设备名：mac-jack        （只读展示；改名 = 新设备，提示位预留）
同步目录：未接入（开发中）
[选择同步目录]  ← 禁用，点击 toast「同步功能尚未开放」
[立即同步]      ← 禁用
```

调用点必须现在埋好（空调用、零副作用）：

| 时机 | 位置 |
|---|---|
| App 启动 | `KnockKnockMacApp` 的 `.task` |
| 窗口获得焦点 | `MacRootView` 的 `.onChange(of: scenePhase)`（Mac 上用 `.active`） |
| 本地写入后 | `ChatViewModel.send/delete`、`GroupChatViewModel`、`RolesView` 保存、设置保存 —— 各写操作尾部一行 |
| 手动 | 设置页禁用按钮（不接实现） |

> 判断标准（参考文档原话）：同步开发时**只改 `SyncTrigger` 内部与 `FolderStore` 实现，不改调用方**。

**刷新接缝（本计划新增，成本≈0）**：远端合并后 UI 必须能更新，且不得为 Mac 另建一套刷新机制。工程里已有成熟链路：

- `Notification.Name.chatDataDidChangeExternally`（`ChatViewModel.swift:1221`）已被 `ChatListView:113` 与 `ChatViewModel:120` 监听，备份恢复就是靠它即时刷新（`BackupSettingsView:1053`）；
- 同步合并完成后 `post` 同一个通知即可，列表与已打开的聊天页都会 `reload()`，不需要退出重进。

因此 P6 只做一件事：**确认 Mac 壳没有绕过 `reload()` / 没有把消息缓存在 `@State` 里**；同步 agent 不需要改 UI。

### 4.3 代码审查命令（P6/P8 验收用）

```bash
grep -rn "sqlite3_\|SQLite3\b" ios/ --include="*.swift"   # 期望零命中
grep -rn "Application Support/media" ios/ --include="*.swift"  # 期望零命中（媒体只经桥）
grep -rn "com.apple.security.icloud" ios/ -r             # 期望零命中
grep -rn "sync_" ios/ --include="*.swift"                # 本阶段期望零命中
```

---

## 5. 架构

### 5.1 分层

```
┌──────────────────────────── 同一个仓库 ────────────────────────────┐
│ shared/ (Kotlin)                                                   │
│   commonMain  业务与数据语义（schema 33、聊天、群聊、记忆…）          │
│   appleMain   新增：iOS 与 macOS 共用的 Foundation 实现（约 51 文件） │
│   iosMain     只剩 3 个 UIKit 文件（平台服务 + 自检）                 │
│   macosMain   新增：2 个小文件（剪贴板/平台名/日志/路径/放大）         │
├────────────────────────────────────────────────────────────────────┤
│ ios/KnockKnock/ (SwiftUI，iOS + Mac 共享)                            │
│   Features/ DesignSystem/ Bridge/ App/   ← 复用，个别文件加 #if      │
│   Platform/                              ← 新增：5 个平台抽象（§7.2） │
│   Sync/SyncTrigger.swift                 ← 新增：4 个空接入点        │
│   Sync/FolderStore.swift + 空实现        ← 新增：协议先定            │
│   KnockMacCompat.swift                   ← 新增：图像/字体 no-op 兼容层│
├────────────────────────────────────────────────────────────────────┤
│ ios/KnockKnockMac/ (仅 Mac target，不参与 iOS 编译)                   │
│   KnockKnockMacApp.swift    MacRootView.swift    MacCommands.swift   │
│   Entitlements/KnockKnock.entitlements                              │
│   MacFeatures/  ← 只放 Mac 特有布局，业务复用 iOS 的                  │
└────────────────────────────────────────────────────────────────────┘
```

### 5.2 三条硬约束

1. **业务逻辑只在 Kotlin**：Mac 端不允许出现第二套聊天逻辑，读写全走 `Shared.framework`。
2. **平台差异只在兼容层 + `Platform/`**：`#if os(macOS)` 只出现在兼容层与少数语义不同的文件；Feature 页尽量零改动。
3. **iOS 不许回归**：所有改动对 iOS 必须是「语义不变的条件编译」；改完跑现有自检（`--selftest` 等启动参数仍在）。

---

## 6. 分阶段计划

> 工期为单人参考值（熟悉本仓库、无外部阻塞）。**P0 是 go/no-go**；P6 不可砍（同步就绪是本期交付物）。

### P0 · 环境与可行性验证（0.5 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① 装 Gradle 8.x + **JDK 21**（显式 `JAVA_HOME`）；② 先编 **iOS** framework 证明链路恢复（参考文档 M-1）；③ 加 `macosArm64()`，编 macOS framework；④ 5 行 SwiftUI 测试 App 链接 macOS `Shared`，打开 DB、`bootstrap()` |
| 命令 | 见 §10.1 |
| 验收 | iOS framework 产物存在；`shared/build/bin/macosArm64/releaseFramework/Shared.framework` 存在且 `file` 显示 `arm64`；测试 App 读回会话数 |
| 失败回退 | Gradle/Kotlin 兼容问题只调 Gradle 版本，**不动** `gradle/libs.versions.toml` 的 Kotlin 2.3.21（会牵动整条 iOS 链）；仍不行则停在 L0 |

### P1 · 共享层 macOS 化（1.5 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① `shared/build.gradle.kts` 加 `macosArm64()`；② 新建 `appleMain`，`iosMain`/`macosMain` 都 `dependsOn`；③ 把 51 个 Foundation-only 文件 `git mv` 到 `appleMain`（**每移 5 个编一次**）；④ `macosMain` 写 2 个文件；⑤ 两处小重构（下表） |
| 留在 `iosMain` | `ui/util/PlatformUtils.ios.kt`、`platform/IosPlatformServices.kt`、`platform/IosServicesSelfTest.kt` |
| 验收 | `gradle :shared:linkReleaseFrameworkMacosArm64` 成功；iOS framework 仍能编、Xcode 出包、自检通过；`iosMain` 只剩上述 3 个 |
| 风险 | Keychain 在 macOS 的访问组语义（参考文档 P7）：拆完第一时间跑供应商配置读写验证 |

**必须一起上移的两个文件与两处小重构（约 1 小时）**

| 文件 | 为什么不能留在 `iosMain` | 改法 |
|---|---|---|
| `iosbridge/PhotoBridge.kt` | `IosAppGraph.kt`（上移）要 `new PhotoBridge(...)`，留在 iosMain 会「跨源集引用」编译失败 | 把头像放大 3 个 UIKit 调用抽成 `expect fun upscaleAvatarPng(data: ByteArray, side: Int): ByteArray?`；iOS 用 UIKit，macOS 用 CoreGraphics（约 30 行） |
| `platform/IosNotificationScheduler.kt` | `NotificationBridge.kt` 与 `A7Channels.kt`（都上移）直接调用它 | 抽 `expect val platformSettingsURL: String`（mac 用 `x-apple.systempreferences:com.apple.preference.notifications`）与 `expect fun openPlatformSettings()`（iOS `UIApplication.openURL` / mac `NSWorkspace.openURL`）；`UNAuthorizationOptionProvisional` **在 macOS klib 里存在**，无需改常量（实测修正：其真实值是 `1<<6 = 64`，原先误写的 8 实为 CarPlay 选项） |

### P2 · Xcode macOS target 骨架（1 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① 新建 macOS App target `KnockKnockMac`，同时引用两个同步组：`KnockKnock`（共享源码）+ `KnockKnockMac`（Mac 专有）；② `Config/Info-macOS.plist`；③ 框架路径与链接参数；④ entitlements（沙盒开，§8）；⑤ `KnockKnock/App/KnockKnockApp.swift` 的 `@main` 用 `#if os(iOS)` 包住 |
| Build Settings | `SDKROOT=macosx`、`MACOSX_DEPLOYMENT_TARGET=15.0`、`FRAMEWORK_SEARCH_PATHS[sdk=macosx*]=$(inherited) $(SRCROOT)/../shared/build/bin/macosArm64/releaseFramework`、`OTHER_LDFLAGS=$(inherited) -framework Shared -lsqlite3`、`INFOPLIST_FILE=Config/Info-macOS.plist`、`PRODUCT_BUNDLE_IDENTIFIER=com.xsbcjx.knockknock.mac`、`CODE_SIGN_ENTITLEMENTS=KnockKnockMac/Entitlements/KnockKnock.entitlements` |
| Info-macOS.plist | 删 `LSRequiresIPhoneOS`、`UIApplicationSceneManifest`、`UILaunchScreen`、`UIBackgroundModes`、`UISupportedInterfaceOrientations*`、`UIAppFonts`；留 `CFBundleURLTypes`（`knock:`、`knockknock:`）、名称与版本；加 `LSMinimumSystemVersion=15.0`、`ATSApplicationFontsPath=Fonts` |
| 验收 | `xcodebuild -scheme KnockKnockMac build` 走到「Swift 编译报错」这一层（说明 target 配好），`Shared` 链接成功；空窗口能启动 |
| 签名 | ad-hoc（Sign to Run Locally）；Mac 开发签名不像 iOS 有 7 天过期 |

> **bundle id 用独立值**：与 iOS 共用会让沙盒容器共用同一 `Application Support`，两端同机运行会争同一 `rhodes.db`（参考文档 P4）。代价是 Mac 全新配置、需重填 API Key，属预期。

### P3 · Swift 编译打通（3 人日，最不确定）

| 项 | 内容 |
|---|---|
| 做什么 | ① 新增 `KnockMacCompat.swift`（图像/字体/修饰符 no-op）；② 新增 `Platform/` 5 个抽象（§7.2）；③ 14 处 `.toolbar(.hidden, …)` 换封装；④ 9 处输入修饰符 `#if`；⑤ 4 处 `.fullScreenCover` 换 `.knockFullScreen()`；⑥ 用编译器把剩余语义错误逐个修 |
| 工作方式 | 先让 95% 文件编译通过（兼容层兜住），再逐个修 5% —— **不要提前手改 50 个调用点** |
| 验收 | `xcodebuild` 0 error（warning 可留） |
| 风险 | `UIGraphicsImageRenderer` 兼容层是最大不确定项。**兜底**：纹理退回纯色、头像退回首字占位、生图入口先隐藏；聊天主链路不受影响 |

### P4 · 运行时打通（2 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① 启动 → DB（容器内 `Application Support`）→ 播种 63 干员 / 22 阵营群；② 备份 zip 恢复历史（AirDrop → `fileImporter`）；③ 供应商配置（Keychain）与演示模式回退；④ 会话 → 私聊发送 → 流式回复 → 停止/重试；⑤ 图片消息收发与渲染；⑥ 设置读写；⑦ `knock://` 深链 |
| 验收 | 恢复备份后历史可见；配好供应商能流式对话；发图正常；重启后数据仍在 |
| 常见坑 | 沙盒下路径一律走 `NSApplicationSupportDirectory`（现有代码已如此），**不要拼绝对路径**（参考文档 P3）；Keychain 首次可能弹授权，点「始终允许」 |

### P5 · Mac 三栏外壳（2.5 人日，**本期不做**，后续迭代）

| 项 | 内容 |
|---|---|
| 做什么 | ① `MacRootView.swift`：`NavigationSplitView` 三栏（侧栏 Tab + 列表 / 聊天 / 详情）；② `List(selection:)` 驱动 `AppRouter`；③ 窗口 `defaultSize(1200×800)`、最小 900×600；④ `MacCommands.swift`：⌘N 新建、⌘, 设置、⌘1–4 切 Tab、⌘[ 返回；⑤ 输入：Return 发送、Shift+Return 换行；⑥ 窗口焦点调用 `SyncTrigger.onWindowFocus()` |
| 复用 | 不改 `ChatListView` / `ChatView` / `SettingsView` 内部，只放进分栏 |
| 验收 | 三栏可拖拽折叠；快捷键可用；窗口缩放后布局不破 |
| 本期状态 | 不做（D-M2）。本期 Mac 端直接复用 `RootTabView`，在 macOS 上渲染为顶部标签页；`SyncTrigger.onWindowFocus()` 的埋点改在 `KnockKnockMacApp` 的 `scenePhase` 里 |

### P6 · 同步就绪接缝（1 人日，**不可砍**）

| 项 | 内容 |
|---|---|
| 做什么 | ① 建 `Sync/SyncTrigger.swift`（4 个空方法），在启动 / 窗口焦点 / 发送 / 删除 / 角色保存 / 设置保存处埋空调用；② 建 `Sync/FolderStore.swift` 协议 + `EmptyFolderStore`（两端各一份空实现）；③ 设置页加「同步」分组：设备名只读展示 `mac-jack`（改名提示位）、目录行禁用、立即同步禁用；④ 确认 Mac 壳沿用 `reload()` 与 `.chatDataDidChangeExternally` 刷新链路（§4.2）；⑤ **不写任何 `sync_*` 键、不建目录、不碰 iCloud** |
| 验收 | §12.2 的 S5–S9；`grep -rn "sync_" ios/` 零命中（只有常量 `mac-jack` 展示不落键） |
| 互斥 | 与同步 agent 的分工见参考文档 §7：`ios/**` 归本计划；`shared/**/sync/`、`33.sqm`、`SyncBridge.kt` 归同步 agent |

### P7 · 平台差异收尾（1.5 人日，可延后）

| 项 | 内容 |
|---|---|
| 做什么 | ① 通知：授权、调度、点击跳转（`openSettings` 换 mac URL）；② 「保存到相册」→ `NSSavePanel`（默认 `~/Pictures`）；③ 分享（`NSSharingServicePicker` 或空实现）；④ 字体：`CTFontManagerRegisterFontsForURL` 注册 `InpinHongMengTi_ZZZ_SC_Regular.ttf`，失败回退系统字体；⑤ 日志导出用 `NSSavePanel`；⑥ A7 后台刷新 Mac 不注册（退化前台 tick，现有行为） |
| 验收 | 通知能出现；图片能保存到选定目录；字体生效；日志能导出 |

### P8 · 验收与打包（1 人日）

| 项 | 内容 |
|---|---|
| 做什么 | ① 走 §12 全部验收（含参考文档 M1–M10）；② Release 构建；③ ad-hoc 签名产物拷到 `/Applications/敲敲.app`；④ 可选 DMG；⑤ 写 `docs/Mac端-使用说明.md`（启动、数据位置、备份导入、同步未开放） |
| 验收 | 双击即开、重启后仍在、不弹「已损坏」；`sqlite3_` 零命中；无 iCloud entitlement |

### 工期汇总

| 阶段 | 人日 | 能否砍 |
|---|---|---|
| P0 环境与 go/no-go | 0.5 | 不能 |
| P1 共享层 macOS 化 | 1.5 | 不能 |
| P2 Xcode target 骨架 | 1.0 | 不能 |
| P3 编译打通 | 3.0 | 不能（可压到 2，靠砍生图/纹理） |
| P4 运行打通 | 2.0 | 不能 |
| P6 同步就绪接缝 | 1.0 | **不能** |
| **L1 小计（能聊天 + 接缝就绪）** | **9.0** | — |
| P5 Mac 三栏壳 | —（不排期） | 本期不做（D-M2），后续迭代 |
| P7 平台差异 | 1.5 | 可延后 |
| P8 验收打包 | 1.0 | 可简化到 0.5 |
| **本期合计（L1）** | **9.0** | — |
| 后续（P5 三栏） | +2.5 | 二期 |

---

## 7. 改造清单

### 7.1 Kotlin 侧

**`shared/build.gradle.kts`**

```kotlin
val macosTarget = macosArm64()
listOf(iosArm64Target, iosSimulatorTarget, macosTarget).forEach { t ->
    t.binaries.framework { baseName = "Shared"; isStatic = true }
}

sourceSets {
    // ⚠️ appleMain 由 KGP 默认层级模板（apple 组）**自动创建**，iosMain/macosMain 已自动 dependsOn。
    //    不要再写 `create("appleMain")` —— 那会造出一个未挂编译任务的孤儿源集，文件放进去不参与编译。
    appleMain.dependencies {
        implementation(libs.sqldelight.native)
        implementation(libs.ktor.client.darwin)
    }
}
```

> **实测修正（P1 落地后）**：`appleMain` 已由 KGP 自动创建，只需给它加依赖，不要手动 create。这一点是 build-agent 实际踩到的坑。

**上移清单（`git mv`，内容基本零改动）**

| 从 `iosMain` → `appleMain` | 数量 | 备注 |
|---|---|---|
| `iosbridge/` 全部桥接（含 `IosAppGraph`、`PhotoBridge`） | ~35 | `IosAppGraph` 引用 `PhotoBridge`，必须一起走 |
| `db/`、`files/`、`network/`、`settings/`、`security/`、`backup/`、`platform/`（含通知调度器） | ~13 | 通知调度器要做 2 处小改（§6-P1） |
| `Platform.ios.kt`、`PlatformLog.ios.kt`、`PlatformSync.ios.kt` | 3 | actual，macOS 同样适用 |

**新增 `macosMain`（约 150 行，2 个文件）**

| 文件 | 内容 |
|---|---|
| `ui/util/PlatformUtils.mac.kt` | `showToast` 空实现、`NSPasteboard` 读写、`shareText` 走 `NSSharingService` 或空、`minimizeApp` 空 |
| `platform/MacPlatformGlue.kt` | `getPlatformName()="macOS"`、`logError` → `NSLog`、`platformSettingsURL`、`upscaleAvatarPng`（CoreGraphics） |

**改动点（全部非业务）**：`DatabaseLocations` / `MediaDirectory` 不用改（`NSApplicationSupportDirectory` 在沙盒内自动落到容器）；`KeychainStore` 不改代码，但 P1 要验证一次。

### 7.2 Swift 侧

**新增 `ios/KnockKnock/KnockMacCompat.swift`（约 300–380 行，仅 macOS 编译）**

| 职责 | 内容 |
|---|---|
| 类型别名 | `UIImage = NSImage`、`UIColor = NSColor`、`UIFont = NSFont` |
| SwiftUI 桥 | `Image(uiImage:)` → `Image(nsImage:)`（保住 52 处调用点） |
| 工具栏 | `.knockHideToolbar()` / `.knockHideTabBar()`（iOS 分别转 `.toolbar(.hidden, for:…)`） |
| 全屏 | `.knockFullScreen(item:)` / `(isPresented:)`：iOS `fullScreenCover`，macOS `sheet` |
| 输入修饰符 | `keyboardType` / `textInputAutocapitalization` 的 macOS no-op 版本 |
| 应用/窗口 | `UIApplication`、`UIResponder`、`UIWindowScene`、`UIScreen` 空实现（键盘通知永不触发） |
| 字体度量 | `UIFontMetrics`（恒等）、`UIContentSizeCategory`、`UITraitCollection` |
| 位图 | `UIGraphicsImageRenderer` / `Format` 最小实现（`NSBitmapImageRep` + `NSGraphicsContext`） |

**新增 `ios/KnockKnock/Platform/`（5 个抽象，与参考文档 §4.8 对齐）**

| 文件 | 两端实现 |
|---|---|
| `PlatformPasteboard.swift` | iOS `UIPasteboard` / mac `NSPasteboard` |
| `PlatformHaptics.swift` | iOS `UIImpactFeedbackGenerator` / mac 空 |
| `PlatformImage.swift` | `UIImage ↔ NSImage`、裁剪、缩放（供头像/参考图） |
| `PlatformPhotoSaver.swift` | iOS 相册 / mac `NSSavePanel` |
| `PlatformNotifier.swift` | 统一通知授权与投递（底层都是 `UNUserNotificationCenter`） |

**必须加 `#if` 分支的文件（6 个）**

| 文件 | 改法 |
|---|---|
| `DesignSystem/KnockSwipeBack.swift` | macOS 侧变空 View（返回用 ⌘[） |
| `DesignSystem/KnockContextMenu.swift` | 只关滚动锁探针与触觉；面板本身是纯 SwiftUI，照常用 |
| `Bridge/KnockPhotoSaver.swift` | macOS 分支 → `PlatformPhotoSaver` |
| `App/A7BackgroundRefresh.swift` | macOS 侧 `register()` / `schedule()` 空实现 |
| `App/KnockKnockApp.swift` | `@main` 用 `#if os(iOS)` |
| `DesignSystem/KnockTypography.swift` | `CTFontManager` 注册字体 + `UIFontMetrics` 空转 |

**机械替换**

```bash
# 14 处隐藏工具栏（10 处 navigationBar + 4 处 tabBar）
grep -rl 'toolbar(.hidden, for: .navigationBar)' ios/KnockKnock --include='*.swift' \
  | xargs sed -i '' 's/\.toolbar(\.hidden, for: \.navigationBar)/.knockHideToolbar()/g'
grep -rl 'toolbar(.hidden, for: .tabBar)' ios/KnockKnock --include='*.swift' \
  | xargs sed -i '' 's/\.toolbar(\.hidden, for: \.tabBar)/.knockHideTabBar()/g'
```

`.textInputAutocapitalization`（8）与 `.keyboardType`（1）：优先在兼容层给 macOS 同名 no-op（参数用本地枚举），调用点零改动；若与 SwiftUI 同名类型冲突，再退化为 9 处 `#if os(iOS)`。

### 7.3 新增 Mac 专有文件（`ios/KnockKnockMac/`，约 450 行）

| 文件 | 职责 |
|---|---|
| `KnockKnockMacApp.swift` | `@main`、`WindowGroup`、`.defaultSize`、`.commands`、启动时 `SyncTrigger.shared.onAppLaunch()` |
| `MacRootView.swift` | `NavigationSplitView` + 侧栏 + 详情 + 注入 `AppEnvironment` / `AppRouter`；窗口焦点调 `SyncTrigger.onWindowFocus()` |
| `MacCommands.swift` | ⌘N / ⌘, / ⌘1–4 / ⌘[ |
| `Entitlements/KnockKnock.entitlements` | 见 §8 |
| `MacFeatures/` | 仅 Mac 特有布局 |

### 7.4 同步接缝文件（`ios/KnockKnock/Sync/`，约 150 行，全空实现）

| 文件 | 职责 |
|---|---|
| `SyncTrigger.swift` | 4 个接入点单例 |
| `FolderStore.swift` | 协议（§4.2 签名） |
| `EmptyFolderStore.swift` | 两端空实现（`ensureAuthorized=false`、`requestAccess=nil`） |
| `SyncSettingsSection.swift` | 设置页「同步」分组占位（禁用态） |

---

## 8. 平台能力对照（含同步相关的两个决策）

| 能力 | iOS 现状 | Mac 做法 | 新代码 |
|---|---|---|---|
| 共享数据库 | `Application Support/rhodes.db` | 沙盒容器内同一 API；**不要拼绝对路径** | 0 |
| 设置持久化 | `NSUserDefaults` | 同 API；bundle id 独立 → Mac 全新配置 | 0 |
| API Key | Keychain GenericPassword | 同 API；P1 验证一次访问组语义 | 0 |
| 图片选择 | SwiftUI `PhotosPicker` | **macOS 13+ 可用**，零改动 | 0 |
| 文件导入/导出 | `.fileImporter` + security-scoped | 沙盒下同 API 可用（entitlement 已开） | 0 |
| 保存图片 | `PHPhotoLibrary` 写相册 | `NSSavePanel` 存 `~/Pictures` | ~50 |
| 分享 | `UIActivityViewController` | `NSSharingServicePicker` 或空 | ~30 |
| 剪贴板 | `UIPasteboard` | `NSPasteboard` | ~15 |
| 通知 | `UNUserNotificationCenter` | 同 API；设置页 URL 不同 | ~10 |
| 字体 | `UIAppFonts` | `ATSApplicationFontsPath=Fonts` + 运行时注册兜底 | ~20 |
| 深链 | `knock://` + `onOpenURL` | Info.plist 注册 + `onOpenURL` | 0 |
| 键盘避让 | `UIResponder` 键盘通知 | 不需要，兼容层空通知 | 0 |
| 边缘右划返回 | `KnockSwipeBack` | 不做；⌘[ / 侧栏 | ~10 |
| 触觉 | `UIImpactFeedbackGenerator` | 空实现 | 0 |
| 后台刷新 | `BGTaskScheduler` | 不注册（前台 tick 退化，现有行为） | 0 |
| 动态字体 | `UIFontMetrics` | 固定字号（设置页三档在 Mac 失效） | 0 |
| **bundle id** | `com.xsbcjx.knockknock` | **`com.xsbcjx.knockknock.mac`**（独立容器，可同机共存） | 0 |
| **沙盒** | 无 | **开**：`app-sandbox` + `files.user-selected.read-write` + `network.client`；**不加** iCloud 能力 | 0 |

> 沙盒下 AI 供应商请求必须有 `network.client`；漏了会表现为「所有对话失败、自动退回演示模式」。

---

## 9. 数据

### 9.1 首装历史：先用备份 zip（0 新代码）

1. iPhone：设置 → 数据与备份 → 导出完整备份（zip）——已导出；
2. Mac：`fileImporter` 选 zip → 恢复。

备份管线在 `shared` 里，与平台无关；媒体经 `MediaDirectory` 落到容器内 `Application Support/media/`。**验证成本 0.5 人日（含在 P4）**。

> ⚠️ **备份灌库只在开发验证阶段用。** 同步计划书 §5.6 明确：备份 zip 里的行没有跨设备 `uid`，恢复后会被当成「本地新行」再推一遍，导致重复。正式接入同步时，Mac 应**清空本地库、由同步从 iPhone 的 `.jsonl` 全量重放**（零种子路径），不要两台设备各自恢复同一份备份。

> C4 红线：`rhodes.db` 永远留在本地容器，不放进 `敲敲同步`。同步搬的是 `.jsonl` 与 `media/`。

### 9.2 之后上同步：按同步计划书，不在本计划内

Mac 成为第二台设备（短名 `mac-jack`）后，交接只需四样东西（参考文档 §10）：

1. `FolderStore` 的 macOS 实现（`NSOpenPanel` + security-scoped bookmark + `NSFileCoordinator`）
2. `SyncTrigger` 内部真实调度（去抖、互斥、状态回调）
3. 设置页「同步」分组启用（设备名、目录、状态、立即同步、诊断）
4. `AppGraphClient` 增加 `sync` 访问器（包 `IosAppGraph.sync()`）

Kotlin 侧（同步 agent）：`SyncEngine`、`SyncWire`、`LamportClock`、`SyncMapRepo`、`MediaSync`、`SyncBridge`、`33.sqm`。

### 9.3 数据位置

| 内容 | 路径 |
|---|---|
| 数据库 | `~/Library/Containers/com.xsbcjx.knockknock.mac/Data/Library/Application Support/rhodes.db` |
| 媒体 | 同上 `/media/…`（只经 `MediaRepository`，C5） |
| 设置 | `~/Library/Containers/…/Data/Library/Preferences/` |
| 日志 | 现有 `IosDebugLogger` 目录（P7 加导出） |

---

## 10. 构建与运行手册

### 10.1 一次性环境

```bash
# 1) Gradle 8.x + JDK 21（本机默认 25，不能直接用；Gradle 8.x 对 25 支持不完整）
brew install gradle openjdk@21
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
"$JAVA_HOME/bin/java" -version        # 必须 21.x，否则不要往下走

# 2) 先证明 iOS 链路恢复（当前 checkout 没有 shared/build）
cd rhodeslink_ios
gradle :shared:linkReleaseFrameworkIosArm64
ls shared/build/bin/iosArm64/releaseFramework/Shared.framework

# 3) 再编 macOS framework（P0 后）
gradle :shared:linkReleaseFrameworkMacosArm64
file shared/build/bin/macosArm64/releaseFramework/Shared.framework/Shared   # 期望 arm64
```

### 10.2 构建 Mac App

```bash
xcodebuild -project ios/KnockKnock.xcodeproj -scheme KnockKnockMac \
  -configuration Debug -destination 'platform=macOS,arch=arm64' build
```

### 10.3 常见报错

| 报错 | 原因 | 处理 |
|---|---|---|
| Gradle 拒绝启动 / Kotlin/Native 链接失败 | 用了 JDK 25 | 显式 `JAVA_HOME` 到 21 |
| `framework 'Shared' not found` | macOS framework 没编 / 路径指向 iOS 目录 | 先编 `linkReleaseFrameworkMacosArm64`，核对 search path |
| `building for macOS, but linking in object file built for iOS` | 链到了 iosArm64 产物 | 同上 |
| `sqlite3` 符号缺失 | 漏 `-lsqlite3` | `OTHER_LDFLAGS` 补上 |
| `UIImage` 等不可用 | 兼容层没覆盖 | 补兼容层，不改调用点 |
| 启动后 DB 打不开 | 沙盒容器路径被手拼 | 一律走 `NSApplicationSupportDirectory` |
| 所有对话失败、退回演示模式 | 缺 `network.client` entitlement | 补 entitlement 重签 |
| Keychain 读不到 API Key | 访问组语义 | P1 验证；必要时 mac 分支用 `kSecAttrAccessibleAfterFirstUnlock` |
| 字体回退系统字体 | `UIAppFonts` 在 Mac 无效 | `ATSApplicationFontsPath` + 运行时注册 |
| 选目录选到非 iCloud 路径 | 后续同步单机生效 | 同步阶段再校验 `Mobile Documents`，本阶段不涉及 |

---

## 11. 风险与回退

| # | 风险 | 概率 | 影响 | 对策 |
|---|---|---|---|---|
| R1 | Kotlin 2.3.21 的 macOS 目标与 Xcode 27.2 不兼容 | 中 | 阻塞 P0 | P0 验证；只调 Gradle 版本，不动 Kotlin |
| R2 | 缺 Gradle / Kotlin/Native 缓存，下载慢或失败 | 中 | 阻塞 P0 | 网络已验证可达 Maven/Gradle；预留半天 |
| R3 | `UIGraphicsImageRenderer` 兼容层画不出纹理/头像 | 中 | 视觉降级 | 纹理纯色、头像首字、生图入口隐藏；聊天不受影响 |
| R4 | `NSImage`/`NSFont` 语义差异反复编译错 | 高 | 拖慢 P3 | 兼容层兜住 + 编译器驱动，不逐点手改 |
| R5 | 沙盒下 Keychain / 网络 / 文件权限遗漏 | 中 | 功能不可用 | P4 逐项验证三个 entitlement；对照 §10.3 |
| R6 | 同步接缝埋点漏调用（C10 违反） | 中 | 同步返工 | P6 用 §12 的 S5/S6 逐点核对，且 P8 代码审查 |
| R7 | 与同步 agent 冲突（同改 `IosAppGraph`） | 中 | 合并冲突 | 按参考文档 §7 划界：本阶段只由 Mac 侧改一次 |
| R8 | iOS 回归 | 低 | 严重 | 改动全是条件编译；跑 iOS 自检与单测 |
| R9 | 输入法 Return 与发送冲突 | 中 | 体验 | 判断 marked text，或改 ⌘Enter 发送 |
| R10 | 用备份 zip 在 Mac 灌历史，之后与同步的 `uid` 分叉 → 同一条消息出现两份 | 中 | 数据重复 | 备份只用于开发验证；正式启用同步前清空 Mac 库，由同步全量重放（§9.1） |

**回退路径**：任一阶段卡住超 2 人日 → 退回 L0（Designed for iPad）；**P1/P6 的成果不白做**，它们是同步计划里 Mac 端的前置。

---

## 12. 验收清单

### 12.1 App 可用（M1–M4）

- [ ] Mac 上双击启动、窗口出现、无崩溃
- [ ] 备份 zip 恢复后历史可读、顺序正确、图片可见
- [ ] 配置供应商后可流式对话；停止、重试、撤回、引用、删除可用
- [ ] 群聊多发言人气泡正常；临时群可创建、删除
- [ ] 关闭重开数据仍在（容器内 `rhodes.db`）
- [ ] iOS 仍可构建、自检无新增失败（M2）

### 12.2 同步就绪（S1–S11，对齐参考文档 §6）

- [ ] **S1** `gradle :shared:linkReleaseFrameworkMacosArm64` 成功，产物存在
- [ ] **S2** iOS target 构建与改动前一致，`SelfTest` 通过
- [ ] **S3** Mac App 能启动、打开 DB、显示会话与消息
- [ ] **S4** Mac 上发消息落库，重启仍在
- [ ] **S5** 设置页「同步」分组存在：设备名 `mac-jack`（只读 + 改名提示）、目录行禁用、立即同步禁用
- [ ] **S6** `SyncTrigger` 四个接入点在代码里被真实调用（空实现）：启动 / 窗口焦点 / 本地写入 / 手动
- [ ] **S7** `FolderStore` 协议与两端空实现存在
- [ ] **S8** `grep -rn "sqlite3_" ios/` 零命中；`grep -rn "media/" ios/ --include="*.swift"` 无拼接路径
- [ ] **S9** 无 iCloud entitlement；免费团队签名可本机运行
- [ ] **S10** 字体、内置头像、Emoji 资源在 Mac 正常渲染
- [ ] **S11** 手动 `post(.chatDataDidChangeExternally)` 后，列表与已打开的聊天页立即刷新（不重开 App）

### 12.3 日常可用（L2，+P5）

- [ ] 三栏布局：侧栏切 Tab、中栏列表、右栏聊天
- [ ] ⌘N / ⌘, / ⌘1–4 / ⌘[ 可用；Enter 发送、Shift+Enter 换行
- [ ] 窗口缩放 / 全屏后布局不破；中文候选框位置正常

---

## 13. 明确不做（省工作量的边界）

| 不做 | 省下 | 说明 |
|---|---|---|
| 同步**功能**（引擎/协议/迁移） | 见同步计划书 | 本阶段只留接缝 |
| Mac App Store / 公证 / 自动更新 | 2–3 人日 + $99/年 | ad-hoc 签名够用，不过期 |
| Mac Catalyst | 不可行 | K/N 无 `macabi` |
| 重写 Mac 原生视觉 | 数月 | 沿用敲敲设计系统 |
| 多窗口 / 菜单栏常驻 / 全局热键 | 1–2 人日 | 单窗口足够 |
| 三栏 `NavigationSplitView` 外壳 | 2.5 人日 | D-M2：本期沿用标签页，二期再做 |
| Intel / Universal | 0.5 人日 | 只 arm64 |
| iOS 代码大重构（去 UIKit） | 5 人日+ | 只加兼容层 |
| Mac 专属新功能 | — | 明确不在范围 |

---

## 14. 你需要做的准备

| # | 事项 | 时机 |
|---|---|---|
| C1 | 允许安装 Gradle 与 **JDK 21**，首次构建下载 ~2 GB | P0 前 |
| C2 | ~~确认分发方式~~ 已定：只自用，ad-hoc（D-M4） | — |
| C3 | 备份 zip 已导出 → AirDrop 到 Mac 备用 | P4 前 |
| C4 | ~~确认 UI 形态~~ 已定：本期标签页（D-M2） | — |
| C5 | ~~生图是否保留~~ 已定：保留（D-M3） | — |
| C6 | ~~确认 bundle id~~ 已定：`com.xsbcjx.knockknock.mac`（D-M1） | — |

---

## 附录 A：关键路径速查

| 用途 | 路径 |
|---|---|
| Xcode 工程 | `ios/KnockKnock.xcodeproj` |
| iOS Info.plist | `ios/Config/Info.plist` |
| macOS Info.plist（新增） | `ios/Config/Info-macOS.plist` |
| KMP 构建 | `shared/build.gradle.kts` |
| 版本目录（Kotlin 2.3.21 / Ktor 3.0.3 / SQLDelight 2.2.1） | `gradle/libs.versions.toml` |
| iOS framework 产物 | `shared/build/bin/iosArm64/releaseFramework/Shared.framework` |
| macOS framework 产物（新增） | `shared/build/bin/macosArm64/releaseFramework/Shared.framework` |
| Kotlin 入口 | `shared/src/iosMain/.../iosbridge/IosAppGraph.kt` |
| Swift 唯一数据入口 | `ios/KnockKnock/Bridge/AppGraphClient.swift` |
| 入口与 Tab 壳 | `ios/KnockKnock/KnockKnockApp.swift:131-232` |
| 路由表 | `ios/KnockKnock/App/AppRouter.swift` |
| 输入栏 | `ios/KnockKnock/DesignSystem/GlassInputBar.swift` |
| 备份/恢复 | `Bridge/DataBackupClient.swift`、`specs/backup-full-restore-spec.md` |
| 同步接缝（新增） | `ios/KnockKnock/Sync/` |
| Mac 专有（新增） | `ios/KnockKnockMac/` |

## 附录 B：与参考文档的差异说明（施工时以本附录为准）

| # | 参考文档写法 | 本计划 | 依据 |
|---|---|---|---|
| B-1 | `MACOSX_DEPLOYMENT_TARGET = 14.0` | **15.0** | 工程用了 `onScrollGeometryChange`（9 处），该 API 在 macOS 上从 15.0 起可用（已查 SDK swiftinterface）；压到 14 要么改 9 个滚动监听，要么放弃吸顶行为，不划算 |
| B-2 | `iosMain` 留 4 个 UIKit 文件（含 `PhotoBridge`、`IosNotificationScheduler`） | 留 **3 个**，上述两者上移并做两处小重构 | `IosAppGraph`（上移）要引用 `PhotoBridge`；`NotificationBridge`、`A7Channels`（都上移）要引用调度器。留在 iosMain 会造成跨源集引用编译失败 |
| B-3 | 沙盒 entitlements 含 `files.downloads.read-write` | 只留 **3 个**：沙盒、用户选区读写、网络 | 下载目录用不到（备份走 `fileImporter`）；少一个能力少一处验证 |
| B-4 | bundle id 建议 `com.rhodeslink.app.mac` | `com.xsbcjx.knockknock.mac` | 与 iOS `com.xsbcjx.knockknock` 同前缀、便于识别；独立容器这点与参考文档一致 |
| B-5 | `PhotoReferenceProvider` 负责 `PHPicker` / `UIImagePickerController` | 选图实际是 SwiftUI **`PhotosPicker`**（`ChatView`/`RoleEditView`/`MomentsView`），跨平台可用；`PhotoReferenceProvider` 只做参考图缩放 | 代码实测 |
| B-6 | 新增 5 个 `Platform*` 抽象，逐文件改 | 再叠加一个 `KnockMacCompat` 兼容层 | 5 个抽象管行为差异（粘贴板/触觉/通知/保存/选图）；图像与字体是**渲染类型**差异，用兼容层可保住 52 处调用点，省 1–2 人日 |
| B-7 | 参考文档未提估工 | 14 人日（L3）/ 9 人日（L1） | 基于本仓库文件量与 P0 门槛 |
| B-8 | 参考文档 §4.3 给出 `sourceSets.create("appleMain")` | **不要 create**，KGP 默认层级模板已自动创建 | P1 实测：手动 create 会造出未挂编译任务的孤儿源集 |
| B-9 | 参考文档未提 macOS 测试资源 | iOS 有 `copyIosTestResources`，macOS 需等价任务 | P1 实测：缺它时 `macosArm64Test` 43 例因测试资源缺失/临时库路径失败（非业务逻辑问题） |

> 参考文档的 C1–C10、S1–S10、§10 交接清单**全部保留**，本计划只做上述施工层面的修正。