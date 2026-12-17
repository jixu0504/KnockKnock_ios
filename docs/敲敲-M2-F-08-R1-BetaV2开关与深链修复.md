# 敲敲 M2-F-08-R1-04 · Beta 专用 V2 显式开关 / 回滚 + Beta 深链修复

- 日期：2026-12-17
- 基线：`main` HEAD `d3630a7`
- 范围：仅 `ios/` 下 Swift 文件 + 本新文档；未改 `shared/`、`scripts/`、`ios/Config/`、`Info.plist`、正式 target、`project.pbxproj`；未 commit / push / tag；未构建 / 安装 / 连接设备。
- 说明：新文件位于 `ios/KnockKnock/Features/Settings/`，工程使用 `PBXFileSystemSynchronizedRootGroup`（`KnockKnock` 组同时被 KnockKnock / KnockKnockBeta / KnockKnockMac 三个 target 引用），因此无需改 `project.pbxproj` 即自动纳入编译；`BetaV2DiagnosticsView` 等入口均按 bundle id 隔离，非 Beta 构建不可达。

## 1. 改动文件

### 新增（ios/）

| 文件 | 职责 |
| --- | --- |
| `ios/KnockKnock/Features/Settings/BetaV2Policy.swift` | 纯逻辑（仅 Foundation，无副作用）：bundle 变体判定、`canEnableV2(bundleId:)`、`shouldPersistEnabled(bundleId:requested:)`、`resolve(...)` / `resolveStartup(...)` 写入决策、深链白名单与 host/path 统一解析 `DeepLinkPolicy.parse(url:bundleId:)` |
| `ios/KnockKnock/Features/Settings/BetaPromptEngineV2Store.swift` | `@MainActor ObservableObject` 运行时控制器：启动 / 回滚 / 切换时按 `BetaV2Policy` 决策写键并回读；`@Published` 状态供 UI 与自检日志使用 |
| `ios/KnockKnock/Features/Settings/BetaV2DiagnosticsView.swift` | 敲敲β 专用诊断页：状态展示、显式开关、立即回退 Legacy |

### 修改（ios/）

| 文件 | 改动 |
| --- | --- |
| `ios/KnockKnock/Bridge/AppGraphClient.swift` | 新增 `optionalBoolSetting(key:) -> Bool?`：用 `UserDefaults.standard.object(forKey:)` 区分「从未写入」与显式 false；读写仍走 shared `SettingsBridge`（`graph.settings()`） |
| `ios/KnockKnock/App/AppEnvironment.swift` | 新增 `let betaV2: BetaPromptEngineV2Store`（初始化即执行启动策略）；`start()` 再次 `enforcePolicy(reason: "app-start")` |
| `ios/KnockKnock/KnockKnockApp.swift` | `RootShell` 注入 `.environmentObject(environment.betaV2)` |
| `ios/KnockKnock/App/AppRouter.swift` | `handle(url:)` 改用 `DeepLinkPolicy.parse(url:bundleId:)`（scheme 按 bundle id 白名单，host/path 统一解析）；新增 `Route.settingsBetaV2` 与 `settings/beta-v2`（及别名 `betav2` / `beta-v2-diagnostics` / `prompt-engine-v2`），仅 Beta 进入诊断页，正式版维持原通用占位行为 |
| `ios/KnockKnock/Features/Common/RouteView.swift` | `Route.settingsBetaV2` → `BetaV2DiagnosticsView()` |
| `ios/KnockKnock/Features/Settings/SettingsView.swift` | 仅当 `environment.betaV2.isBeta` 时渲染「Beta 实验 → 提示词引擎 V2」入口行 |

### 未修改（已确认现状）

- `ios/Config/Info-Beta.plist` 已包含 `CFBundleURLSchemes = [knockbeta, knockknockbeta]`（基线已有），本次无需修改。
- `ios/Config/Info.plist` 仍只有 `[knock, knockknock]`，正式版未动。
- 未改 `ios/KnockKnock.xcodeproj/project.pbxproj`。

## 2. 存储链路确认（源码核对）

- shared 读取：`shared/src/commonMain/kotlin/.../settings/SettingsRepository.kt`
  - `promptEngineV2Enabled` → `getBoolean("prompt_engine_v2_enabled", false)`（默认 **false**）。
- iOS 桥：`shared/src/appleMain/kotlin/.../iosbridge/SettingsBridge.kt` → `repo.getBoolean(key)` / `repo.putBoolean(key, value)`。
- 平台实现：`shared/src/appleMain/kotlin/.../settings/SettingsFactory.ios.kt` → `NSUserDefaultsSettings(NSUserDefaults.standardUserDefaults)`。
- Swift 入口：`AppGraphClient.graph.settings()`（`getBoolean/putBoolean`），新增 `optionalBoolSetting(key:)` 同源。
- 结论：iOS 上正式版与敲敲β 各自运行在独立 bundle id 沙盒，`NSUserDefaults.standardUserDefaults` 属于各自 app 容器；Beta 写入不会落到正式版容器/偏好。

## 3. 开关键与隔离策略

| 键 | 归属 | 默认 | 写入方 |
| --- | --- | --- | --- |
| `beta_prompt_engine_v2_enabled` | 敲敲β 自有显式开关（正式版永不读写） | false（缺失即 false） | 仅 `BetaPromptEngineV2Store`，且仅当 `BetaV2Policy.canEnableV2(bundleId:) == true` |
| `prompt_engine_v2_enabled` | shared `SettingsRepository` 读取键 | false | 仅 `BetaPromptEngineV2Store` 按决策写入 |

决策函数（`BetaV2Policy.resolve`）：

- `canEnableV2(bundleId:)`：仅 `com.xsbcjx.knockknock.beta` 返回 true；`com.xsbcjx.knockknock`、`com.xsbcjx.knockknock.mac`、`nil` 及其他一律 false。
- `shouldPersistEnabled(bundleId:requested:) = canEnableV2(bundleId:) && requested`。
- 非 Beta：
  - `effectiveV2Enabled` 恒 false；`betaOptInDesired` 恒 false；
  - 永不写 `beta_prompt_engine_v2_enabled`（`shouldWriteBetaOptIn == false`）；
  - 若 shared 键残留 true，则启动 / 回滚时写回 false（`shouldWriteSharedFlag = (sharedFlag != false)`）；缺失或已是 false 时不写。
- Beta：
  - 目标值 = 用户显式请求值（若无请求则取已存 `beta_prompt_engine_v2_enabled`，缺失=false）；
  - 两份键按需对齐：Beta 键变化时写 Beta 键；shared 键与目标不一致时同步写 shared 键；
  - 默认缺失 → 不写、false，**不自动开启**；重启按已存显式开关恢复（显式开过=true，否则=false）；回滚 = 请求 false → 两键都写 false，回到 Legacy 组装。

### 行为矩阵

| 构建 | 场景 | Beta 键（存） | shared 键（存） | 写入动作 | 生效状态 |
| --- | --- | --- | --- | --- | --- |
| 正式版 `com.xsbcjx.knockknock` | 默认（缺失） | 不读写 | 缺失 | 无写入 | Legacy（false） |
| 正式版 | 缓存/备份残留 shared=true | 不读写（即使有值也忽略） | true | 强制写 shared=false | Legacy（false） |
| 正式版 | 任何 UI/开关/缓存请求开启 | 不写 Beta 键 | 任意 | 仅 shared=true 时纠偏为 false | 永远 false |
| 正式版 | 回滚 / 启动 / 进入诊断（若被绕过） | 不写 Beta 键 | 任意 | 强制 shared=false | Legacy（false） |
| 敲敲β `com.xsbcjx.knockknock.beta` | 默认（两键缺失） | 缺失→false | 缺失→false | 无写入 | Legacy（false，不自动开） |
| 敲敲β | 显式开启 | false→true | false→true | 写 Beta=true，同步 shared=true | V2 |
| 敲敲β | 显式关闭 | true→false | true→false | 写 Beta=false，同步 shared=false | Legacy |
| 敲敲β | 启动恢复（此前显式开启） | true | 缺失/false/true | Beta 键不变；shared 对齐为 true | V2 |
| 敲敲β | 启动恢复（默认/此前关闭，shared 残留 true） | false/缺失 | true | 写 shared=false | Legacy |
| 敲敲β | 「立即回退 Legacy」 | 任意 | 任意 | 写 Beta=false，shared=false | Legacy |
| macOS / 其他 bundle | 默认 / 残留 true / 请求开启 | 不写 Beta 键 | 任意 | 仅 shared=true 时纠偏为 false | Legacy（false） |

### 不回写正式版证明

1. 唯一写入入口为 `BetaPromptEngineV2Store.apply`，其写入条件由纯函数 `BetaV2Decision` 决定；非 Beta 分支 `shouldWriteBetaOptIn == false`，且 `apply` 内再以 `decision.isBeta && ...` 双保险。
2. 非 Beta 时对 shared 键的写入目标恒为 `false`（`sharedFlagDesired = false`），不存在写入 `true` 的路径。
3. 静态检查：`grep -rn "prompt_engine_v2_enabled\|beta_prompt_engine_v2_enabled" ios/KnockKnock --include=*.swift` 仅命中 `BetaV2Policy.swift` 的两个键常量，以及 `BetaPromptEngineV2Store.swift` / `BetaV2DiagnosticsView.swift` / `AppGraphClient.swift` 中的注释与展示文案；可执行写入仅有 `BetaPromptEngineV2Store.apply` 里的 `putBoolSetting`（键常量来自策略）。
4. 启动双点执行：`BetaPromptEngineV2Store.init`（`AppEnvironment` 初始化）与 `AppEnvironment.start()`，以及诊断页 `.task`；回滚按钮直接走 `rollbackToLegacy()`。
5. iOS 沙盒按 bundle id 分隔容器，Beta 的 `UserDefaults.standard` 不是正式版容器；代码中不存在跨容器/suiteName 写入。
6. 正式版 UI：`SettingsView` 的「Beta 实验」分组仅在 `environment.betaV2.isBeta` 时渲染；`BetaV2DiagnosticsView` 对非 Beta 显示锁定提示且开关 `.disabled`；`Route.settingsBetaV2` 仅经 Beta scheme 或 Beta bundle 的 `settings/beta-v2` 深链可达，正式版 `knock://settings/beta-v2` 仍走原通用占位页。

## 4. 深链行为

解析统一收口到 `DeepLinkPolicy`（纯函数）：

- scheme 白名单：
  - 正式版：仅 `knock`、`rhodes`（大小写不敏感，规范化小写）；`knockbeta` / `knockknockbeta` 直接返回 `false`（`handle(url:)` 不处理，行为与基线一致）。
  - 敲敲β：额外接受 `knockbeta`、`knockknockbeta`（同时保留 `knock` / `rhodes` 兼容）。
- host/path 一致：
  - `knockbeta://settings/beta-v2`、`knockknockbeta://settings/beta-v2` → `host=settings, segments=[beta-v2]`；
  - `knockbeta:///settings/beta-v2`（host 为空）→ 取 path 首段作 host，结果相同；
  - `scheme://chat?sessionId=abc` 查询回退保持原行为；
  - 之后路由分发逻辑与正式版共用同一 `AppRouter.handle` 主体。
- Beta 深链示例：
  - `knockbeta://settings/beta-v2` → 设置 Tab → 诊断页（仅 Beta）；
  - `knockknockbeta://chat/{sessionId}` → 聊天页；
  - `knockbeta://memory/123` → 记忆详情。
- 正式版 `knock://settings/beta-v2`：仍落到「设置 / beta-v2」占位页（与改动前未知 section 行为一致）。

## 5. 自动化验证（已实际执行）

无独立测试 target（`xcodebuild -list` 确认 Targets 仅 `KnockKnock` / `KnockKnockBeta` / `KnockKnockMac`，无 test target）。纯逻辑已抽成无副作用文件，实际执行如下静态检查与可执行断言：

```bash
cd "/Users/jackchen/Hermes/敲敲开发 workplace/rhodeslink_ios"

# 1) 纯逻辑类型检查
swiftc -typecheck ios/KnockKnock/Features/Settings/BetaV2Policy.swift
# 结果：退出码 0（TYPECHECK_OK）

# 2) 其余改动文件语法解析检查（不构建 target、不产设备产物）
for f in \
  ios/KnockKnock/Features/Settings/BetaPromptEngineV2Store.swift \
  ios/KnockKnock/Features/Settings/BetaV2DiagnosticsView.swift \
  ios/KnockKnock/Features/Settings/SettingsView.swift \
  ios/KnockKnock/App/AppRouter.swift \
  ios/KnockKnock/App/AppEnvironment.swift \
  ios/KnockKnock/KnockKnockApp.swift \
  ios/KnockKnock/Features/Common/RouteView.swift \
  ios/KnockKnock/Bridge/AppGraphClient.swift; do
  swiftc -parse "$f"
done
# 结果：全部退出码 0（PARSE_OK）

# 3) 只读工程信息
xcodebuild -list -project ios/KnockKnock.xcodeproj
# 结果：Targets = KnockKnock / KnockKnockBeta / KnockKnockMac；Schemes 同名三套；无测试 target

# 4) 纯逻辑断言 harness（临时目录，不写仓库）
#    harness 见下方附录；执行：
swiftc ios/KnockKnock/Features/Settings/BetaV2Policy.swift main.swift -o policy_check && ./policy_check
# 结果：36 项断言全部 PASS，输出 ALL_CHECKS_PASSED，退出码 0
```

覆盖断言（36/36 PASS）：

- 变体/能力：正式版、Beta、mac、nil 的 `variant` / `canEnableV2` / `shouldPersistEnabled`。
- 正式版：默认无写入；残留 shared=true 强制写 false；永不写 Beta 键；请求开启被忽略；回滚恒 false。
- Beta：缺失默认 false 且无写入（不自动开启）；显式开启两键写 true；关闭/回滚两键写 false；启动按显式开关恢复；shared 残留 true 被回退。
- 深链：正式版仅接受 knock/rhodes 且拒绝 knockbeta/knockknockbeta；Beta 接受四种；host 形式与 path 形式解析一致；查询回退与原有 `knock://chat/{id}` 行为不变。

## 6. 未执行项 / 已知限制

- 未运行 `xcodebuild build` / 安装 / 真机或模拟器（按任务约束），因此未验证完整工程链接（依赖 `Shared.framework`），`BetaPromptEngineV2Store` / `BetaV2DiagnosticsView` / 修改的 SwiftUI 文件仅做了语法解析检查，未做完整类型检查。
- 未运行 Xcode 单元测试（工程无 test target）。
- 未在运行时实测 NSUserDefaults 跨进程/重装持久化行为，亦未做 UI 截图验证；需后续在有模拟器/设备环境时补：正式版启动后查看 `prompt_engine_v2_enabled` 为 false；Beta 默认关闭 → 开启 → 重启恢复 → 回滚后读回 false；`knockbeta://` / `knockknockbeta://` 深链打开冒烟。
- 未修改 `docs/` 既有文档（仅新增本文件）。

## 附录：纯逻辑验证 harness（main.swift，临时目录执行）

```swift
import Foundation

var failures = 0
func check(_ cond: Bool, _ name: String) {
    if cond { print("PASS \(name)") } else { failures += 1; print("FAIL \(name)") }
}
let prod = BetaV2Policy.productionBundleID
let beta = BetaV2Policy.betaBundleID
let mac = "com.xsbcjx.knockknock.mac"

check(BetaV2Policy.variant(bundleId: prod) == .production, "variant production")
check(BetaV2Policy.variant(bundleId: beta) == .beta, "variant beta")
check(BetaV2Policy.variant(bundleId: mac) == .other, "variant mac other")
check(BetaV2Policy.variant(bundleId: nil) == .other, "variant nil other")
check(!BetaV2Policy.canEnableV2(bundleId: prod), "prod cannot enable v2")
check(!BetaV2Policy.canEnableV2(bundleId: mac), "mac cannot enable v2")
check(!BetaV2Policy.canEnableV2(bundleId: nil), "nil cannot enable v2")
check(BetaV2Policy.canEnableV2(bundleId: beta), "beta can enable v2")
check(!BetaV2Policy.shouldPersistEnabled(bundleId: prod, requested: true), "prod persist always false")
check(BetaV2Policy.shouldPersistEnabled(bundleId: beta, requested: true), "beta persist requested true")
check(!BetaV2Policy.shouldPersistEnabled(bundleId: beta, requested: false), "beta persist requested false")

var d = BetaV2Policy.resolveStartup(bundleId: prod, betaOptIn: false, sharedFlag: false)
check(!d.isBeta && !d.v2CanBeEnabled && !d.shouldWriteBetaOptIn && !d.shouldWriteSharedFlag && !d.sharedFlagDesired && !d.effectiveV2Enabled, "prod startup clean: no writes, false")
d = BetaV2Policy.resolveStartup(bundleId: prod, betaOptIn: true, sharedFlag: true)
check(!d.shouldWriteBetaOptIn, "prod startup never writes beta key")
check(d.shouldWriteSharedFlag && !d.sharedFlagDesired && !d.effectiveV2Enabled, "prod startup forces shared false")
d = BetaV2Policy.resolve(bundleId: prod, betaOptIn: false, sharedFlag: false, requestedOptIn: true)
check(!d.shouldWriteBetaOptIn && !d.shouldWriteSharedFlag && !d.effectiveV2Enabled, "prod toggle true ignored")
d = BetaV2Policy.resolveStartup(bundleId: mac, betaOptIn: true, sharedFlag: true)
check(!d.v2CanBeEnabled && d.shouldWriteSharedFlag && !d.sharedFlagDesired && !d.effectiveV2Enabled, "mac forced legacy")

d = BetaV2Policy.resolveStartup(bundleId: beta, betaOptIn: false, sharedFlag: false)
check(d.isBeta && d.v2CanBeEnabled && !d.betaOptInDesired && !d.shouldWriteBetaOptIn && !d.shouldWriteSharedFlag && !d.effectiveV2Enabled, "beta default off, no auto enable")
d = BetaV2Policy.resolveStartup(bundleId: beta, betaOptIn: true, sharedFlag: false)
check(!d.shouldWriteBetaOptIn && d.shouldWriteSharedFlag && d.sharedFlagDesired && d.effectiveV2Enabled, "beta startup restores opt-in -> shared true")
d = BetaV2Policy.resolveStartup(bundleId: beta, betaOptIn: false, sharedFlag: true)
check(!d.shouldWriteBetaOptIn && d.shouldWriteSharedFlag && !d.sharedFlagDesired && !d.effectiveV2Enabled, "beta stale shared true rolled back")
d = BetaV2Policy.resolve(bundleId: beta, betaOptIn: false, sharedFlag: false, requestedOptIn: true)
check(d.shouldWriteBetaOptIn && d.betaOptInDesired && d.shouldWriteSharedFlag && d.sharedFlagDesired && d.effectiveV2Enabled, "beta toggle on writes both keys")
d = BetaV2Policy.resolve(bundleId: beta, betaOptIn: true, sharedFlag: true, requestedOptIn: false)
check(d.shouldWriteBetaOptIn && !d.betaOptInDesired && d.shouldWriteSharedFlag && !d.sharedFlagDesired && !d.effectiveV2Enabled, "beta toggle off/rollback writes both false")

check(DeepLinkPolicy.acceptedSchemes(bundleId: prod) == ["knock", "rhodes"], "prod schemes only knock/rhodes")
check(DeepLinkPolicy.parseScheme("knock", bundleId: prod) == "knock", "prod accepts knock")
check(DeepLinkPolicy.parseScheme("RHODES", bundleId: prod) == "rhodes", "prod accepts uppercase rhodes")
check(DeepLinkPolicy.parseScheme("knockbeta", bundleId: prod) == nil, "prod rejects knockbeta")
check(DeepLinkPolicy.parseScheme("knockknockbeta", bundleId: prod) == nil, "prod rejects knockknockbeta")
check(DeepLinkPolicy.parseScheme("knockbeta", bundleId: beta) == "knockbeta", "beta accepts knockbeta")
check(DeepLinkPolicy.parseScheme("knockknockbeta", bundleId: beta) == "knockknockbeta", "beta accepts knockknockbeta")
check(DeepLinkPolicy.parseScheme("knock", bundleId: beta) == "knock", "beta also accepts knock")

let p1 = DeepLinkPolicy.parse(urlString: "knockbeta://settings/beta-v2", bundleId: beta)!
let p2 = DeepLinkPolicy.parse(urlString: "knockknockbeta://settings/beta-v2", bundleId: beta)!
let p3 = DeepLinkPolicy.parse(urlString: "knockbeta:///settings/beta-v2", bundleId: beta)!
check(p1.host == "settings" && p1.segments == ["beta-v2"] && p1.isBetaScheme, "knockbeta host form")
check(p2.host == "settings" && p2.segments == ["beta-v2"] && p2.scheme == "knockknockbeta", "knockknockbeta host form")
check(p3.host == p1.host && p3.segments == p1.segments, "path form consistent with host form")
let p4 = DeepLinkPolicy.parse(urlString: "knock://chat/session-9", bundleId: prod)!
check(p4.host == "chat" && p4.segments == ["session-9"] && !p4.isBetaScheme, "prod knock chat unchanged")
let p5 = DeepLinkPolicy.parse(urlString: "rhodes://chat?sessionId=abc", bundleId: prod)!
check(p5.host == "chat" && p5.segments == ["abc"], "query fallback unchanged")
check(DeepLinkPolicy.parse(urlString: "knockbeta://chat/x", bundleId: prod) == nil, "prod parse nil for beta scheme")
check(DeepLinkPolicy.parse(urlString: "knockknockbeta://settings/beta-v2", bundleId: prod) == nil, "prod parse nil for knockknockbeta")

print(failures == 0 ? "ALL_CHECKS_PASSED" : "FAILURES=\(failures)")
exit(failures == 0 ? 0 : 1)
```
