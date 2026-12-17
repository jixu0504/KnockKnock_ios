# 敲敲 M2-F-07：Beta 隔离构建设计

- 基线：`main` @ `274721b`（M2-F-05 封存）
- 范围：独立 Beta Xcode target / Info / Entitlements / Scheme、BGTask 身份派生、`scripts/build-beta.sh`、Beta 隔离设计与验证方案
- 约束：不触碰正式 `KnockKnock` target 配置（Bundle ID `com.xsbcjx.knockknock`、显示名「敲敲」、`Config/Info.plist`、版本 `0.6.0(22)`、`KnockKnock.xcscheme`、`scripts/build-device.sh` 均保持不变）；不构建、不安装、不连接设备、不读取正式备份/正式数据。
- 本次仅完成配置与脚本实现及只读静态校验，**未执行 xcodebuild build/archive、未安装、未实机验证、未运行 `build-beta.sh`**。

## 1. 改动文件（白名单）

新增：
- `ios/Config/Info-Beta.plist`
- `ios/Config/KnockKnockBeta.entitlements`
- `ios/KnockKnock.xcodeproj/xcshareddata/xcschemes/KnockKnockBeta.xcscheme`
- `scripts/build-beta.sh`
- `docs/敲敲-M2-F-07-Beta隔离构建设计.md`

修改：
- `ios/KnockKnock.xcodeproj/project.pbxproj`：纯新增对象（0 删除行），未改动既有正式 target / 配置。
- `ios/KnockKnock/App/A7BackgroundRefresh.swift`
- `ios/KnockKnock/App/AutomationBackgroundTasks.swift`

## 2. 独立 Beta target 设计

同一源码目录（`ios/KnockKnock` 文件系统同步组 `7B0000000000000000000004`）被正式 `KnockKnock` 与新增 `KnockKnockBeta` 两个 target 共同引用；不复制源码、不改业务代码，只在 build settings/配置层隔离身份。

| 维度 | 正式 KnockKnock | Beta KnockKnockBeta |
|---|---|---|
| target / scheme | `KnockKnock` / `KnockKnock`（既有共享 scheme） | `KnockKnockBeta` / `KnockKnockBeta`（新增共享 scheme） |
| Bundle ID | `com.xsbcjx.knockknock` | `com.xsbcjx.knockknock.beta` |
| 显示名 | 敲敲 | 敲敲β |
| PRODUCT_NAME / 产物 | `KnockKnock` / `KnockKnock.app` | `KnockKnockBeta` / `KnockKnockBeta.app` |
| 版本 | `0.6.0 (22)` | `0.7.0 (23)` |
| Info 文件 | `Config/Info.plist` | `Config/Info-Beta.plist` |
| Entitlements | 无（正式 target 未配置） | `Config/KnockKnockBeta.entitlements` |
| URL schemes | `knock`、`knockknock` | `knockbeta`、`knockknockbeta` |
| BGTask 标识符前缀 | `com.xsbcjx.knockknock.*` | `com.xsbcjx.knockknock.beta.*` |
| DerivedData | `.build-device` | `.build-beta` |

`project.pbxproj` 新增对象 ID（与既有 ID 不冲突）：
- `7B0000000000000000000020`：`PBXNativeTarget KnockKnockBeta`（`productType = com.apple.product-type.application`，`productName = KnockKnockBeta`，共享 `KNockKnock` 同步组与新建 Sources/Frameworks/Resources phase）
- `7B0000000000000000000021`：产物引用 `KnockKnockBeta.app`
- `7B0000000000000000000022/23/24`：Beta Sources/Frameworks/Resources build phases
- `7B0000000000000000000028`：Beta 资源 build file（复用同一 `plf_builtin_samples.json` fileRef `7B00000000000000000000F2`；独立 build file 避免跨 phase 复用）
- `7B0000000000000000000025/26/27`：Beta 配置列表与 Debug/Release 配置
- `PBXProject` 的 `TargetAttributes` 与 `targets` 仅追加 Beta；`Products` 组仅追加 `KnockKnockBeta.app`。

构建关键设置（Debug/Release 相同）：`GENERATE_INFOPLIST_FILE=NO`、`INFOPLIST_FILE=Config/Info-Beta.plist`、`CODE_SIGN_ENTITLEMENTS=Config/KnockKnockBeta.entitlements`、`PRODUCT_BUNDLE_IDENTIFIER=com.xsbcjx.knockknock.beta`、`PRODUCT_NAME=KnockKnockBeta`、`MARKETING_VERSION=0.7.0`、`CURRENT_PROJECT_VERSION=23`、`IPHONEOS_DEPLOYMENT_TARGET=18.0`、`DEVELOPMENT_TEAM=7PPJKDAPJZ`、`CODE_SIGN_STYLE=Automatic`，framework 搜索路径/链接参数与正式 target 一致（`Shared.framework`、`-lsqlite3`、`OTHER_SWIFT_FLAGS=-disable-sandbox`）。

## 3. 隔离机制

1. **数据容器**：iOS 按 Bundle ID 分配独立 sandbox 容器；Beta 的 SQLite 数据库、`NSUserDefaults`、Documents/Library/Caches 与正式版完全分离（首次安装 Beta 为空库/默认设置，不读取正式版容器）。
2. **Keychain**：`Config/KnockKnockBeta.entitlements` 只声明
   `keychain-access-groups = [$(AppIdentifierPrefix)com.xsbcjx.knockknock.beta]`，
   不包含正式版 group，也不声明任何 App Group（`com.apple.security.application-groups` 不出现）。
   注释中说明：若免费个人团队无法通过该显式 access group 的签名校验，可移除该 key/value，让系统按 Beta Bundle ID 默认隔离；不得改成正式版 group。
3. **URL scheme**：`Info-Beta.plist` 只注册 `knockbeta` / `knockknockbeta`，URL name 为 `com.xsbcjx.knockknock.beta.deeplink`；正式版 `knock` / `knockknock` 不注册到 Beta。
4. **BGTask**：`Info-Beta.plist` 的 `BGTaskSchedulerPermittedIdentifiers` 为
   - `com.xsbcjx.knockknock.beta.a7.refresh`
   - `com.xsbcjx.knockknock.beta.automation.plan`
   - `com.xsbcjx.knockknock.beta.automation.deliver`

   Swift 侧不再硬编码正式标识符，而是按当前安装的 Bundle ID 派生：
   - `A7BackgroundRefresh`：`bundleIdentifier = Bundle.main.bundleIdentifier ?? "com.xsbcjx.knockknock"`；`taskIdentifier = "\(bundleIdentifier).a7.refresh"`
   - `AutomationBackgroundTasks`：同源 `bundleIdentifier`；`planIdentifier = "\(bundleIdentifier).automation.plan"`、`deliverIdentifier = "\(bundleIdentifier).automation.deliver"`

   正式版解析仍为 `com.xsbcjx.knockknock.a7.refresh` / `.automation.plan` / `.automation.deliver`，与既有 `Info.plist` 完全一致；Beta 解析为 `.beta.*`，与 `Info-Beta.plist` 完全一致。若只改 plist 不改 Swift 常量，`BGTaskScheduler.register` 会因标识符未列入 permitted identifiers 而失败；派生方案避免双份硬编码漂移。
5. **构建产物/DerivedData**：Beta scheme 产物为 `KnockKnockBeta.app`，`-derivedDataPath .build-beta`，与正式 `.build-device/KnockKnock.app` 不共享目录、不覆盖产物。
6. **签名**：Beta 使用独立 App ID（`.beta` 后缀），可生成独立 provisioning profile 与描述文件；系统通知权限也按 bundle 独立申请。

## 4. `scripts/build-beta.sh` 设计

- 固定常量：`SCHEME=KnockKnockBeta`、`TARGET=KnockKnockBeta`、`PRODUCT_NAME=KnockKnockBeta`、`APP_NAME=KnockKnockBeta.app`、`BETA_BUNDLE_ID=com.xsbcjx.knockknock.beta`、`PROD_BUNDLE_ID=com.xsbcjx.knockknock`、`DERIVED=$ROOT/.build-beta`。
- **构建前硬断言**：
  - `BETA_BUNDLE_ID != PROD_BUNDLE_ID` 且必须是正式 ID 的独立子域；
  - Beta scheme 文件存在且 `BlueprintName=KnockKnockBeta`、`BuildableName=KnockKnockBeta.app`、`BlueprintIdentifier=7B0000000000000000000020`；
  - `plutil -lint` 校验 Info-Beta / entitlements；
  - entitlements 不得包含正式版 Keychain group、不得包含 App Group；
  - Info-Beta 必须含 Beta URL schemes 与三个 `.beta.*` BGTask ID，不得含三个正式版 BGTask ID；
  - 通过 `xcodebuild -showBuildSettings`（只读查询，带入 `.build-beta`）解析实际 build settings 并断言 `PRODUCT_BUNDLE_IDENTIFIER=com.xsbcjx.knockknock.beta`、`PRODUCT_NAME=KnockKnockBeta`、`INFOPLIST_FILE=Config/Info-Beta.plist`、`CODE_SIGN_ENTITLEMENTS=Config/KnockKnockBeta.entitlements`、版本 `0.7.0(23)`；解析到正式 Bundle ID 立即失败。
- **构建后硬断言**：
  - 产物必须为 `${DERIVED}/Build/Products/${CONFIGURATION}-iphoneos/KnockKnockBeta.app`；
  - 产物 `Info.plist` 的 `CFBundleIdentifier` 必须等于 Beta ID（等于正式 ID 或其它值即失败）、显示名 `敲敲β`、版本 `0.7.0(23)`；
  - 产物 `BGTaskSchedulerPermittedIdentifiers` 含且仅含 Beta 命名空间（检查三个 `.beta.*` 存在、正式版 ID 不存在）；
  - 检查嵌入签名 entitlements 不含正式 group / App Group。
- **安装默认关闭**：不带 `--install` 时第 5 步只提示「仅构建，不安装、不启动」并退出；只有显式 `--install` 才在再次断言 Beta ID 后查找物理设备、`devicectl install` 并启动 `com.xsbcjx.knockknock.beta`。脚本永不安装/启动正式 ID。
- 支持 `CONFIGURATION=Release`、`DEVELOPMENT_TEAM=...`、`--help`；未知参数报错退出。

## 5. 验证命令（只读 / 本次已执行与后续实机）

本次已执行的静态校验：
```bash
plutil -lint ios/Config/Info.plist \
  ios/Config/Info-Beta.plist \
  ios/Config/KnockKnockBeta.entitlements \
  ios/KnockKnock.xcodeproj/project.pbxproj
xcodebuild -list -project ios/KnockKnock.xcodeproj
bash -n scripts/build-beta.sh
```
结果：plist/pbxproj 全部 `OK`；`xcodebuild -list` 显示 Targets `KnockKnock / KnockKnockBeta / KnockKnockMac`、Schemes `KnockKnock / KnockKnockBeta / KnockKnockMac`；`bash -n` 通过；`project.pbxproj` diff 为 146 行纯新增、0 删除，正式 target 配置未改。

后续构建后（需显式执行，本次未运行）：
```bash
# 仅构建，不安装
./scripts/build-beta.sh
# 显式安装（需物理设备 + 签名）
./scripts/build-beta.sh --install
```
构建产物身份核对：
```bash
APP=.build-beta/Build/Products/Debug-iphoneos/KnockKnockBeta.app
/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$APP/Info.plist"       # 期望 com.xsbcjx.knockknock.beta
/usr/libexec/PlistBuddy -c 'Print :CFBundleDisplayName' "$APP/Info.plist"      # 期望 敲敲β
/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$APP/Info.plist"
/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$APP/Info.plist"
/usr/libexec/PlistBuddy -c 'Print :BGTaskSchedulerPermittedIdentifiers' "$APP/Info.plist"
/usr/libexec/PlistBuddy -c 'Print :CFBundleURLTypes' "$APP/Info.plist"
codesign -d --entitlements :- "$APP"
```

## 6. 实机隔离证明步骤（设计；本次明确未执行）

1. **共存**：正式版与 Beta 同时安装，主屏幕应同时出现「敲敲」和「敲敲β」；`xcrun devicectl device info apps --device <UDID>` 应同时列出 `com.xsbcjx.knockknock` 与 `com.xsbcjx.knockknock.beta`。
2. **容器隔离**：先在正式版产生若干聊天/设置数据，再首次启动 Beta：Beta 应为全新状态（无正式版会话、设置、记忆）；在 Beta 写入测试数据后卸载 Beta，正式版数据与设置不变。
3. **Keychain 隔离**：正式版保存 API Key 后，Beta 的供应商设置不应读取到该 Key（反之亦然）；可用两端的「密钥存储诊断」验证已配置状态互不影响。
4. **版本/身份**：设置/关于页显示 Beta 为 `0.7.0(23)`、正式版仍为 `0.6.0(22)`；Beta 日志前缀标识符为 `com.xsbcjx.knockknock.beta.*`。
5. **BGTask 注册**：真机 Console 过滤进程 `KnockKnockBeta`，启动日志 `[KnockKnock][A7][BG] register id=com.xsbcjx.knockknock.beta.a7.refresh ok=1`、`[KnockKnock][Auto][BG] register plan=com.xsbcjx.knockknock.beta.automation.plan ok=1 deliver=com.xsbcjx.knockknock.beta.automation.deliver ok=1`；正式版日志仍为无 `.beta` 的标识符。模拟器上 BGTask submit 仍按既有口径失败并降级前台。
6. **URL scheme**：`xcrun simctl openurl booted knockbeta://...`（或真机 Safari 打开 `knockknockbeta://...`）只应唤起「敲敲β」，不应唤起正式版；正式 `knock://` 仍只唤起正式版。
7. **构建产物互不覆盖**：分别执行正式与 Beta 脚本后，`.build-device/.../KnockKnock.app` 与 `.build-beta/.../KnockKnockBeta.app` 同时存在且各自 Bundle ID/版本正确。

## 7. 风险与已知限制

1. **免费个人团队签名**：Beta 新增独立 App ID（`com.xsbcjx.knockknock.beta`）需要对应 App ID/描述文件；工程沿用 `DEVELOPMENT_TEAM=7PPJKDAPJZ` 与 Automatic 签名，若团队无权限或免费团队限制，构建前需改用可用 Team 或由 Xcode 自动注册。若显式 `keychain-access-groups` 导致签名失败，按 entitlements 注释移除该 key/value，以 Bundle ID 默认隔离兜底。
2. **深链路由未适配（本阶段白名单限制）**：`Info-Beta.plist` 已只注册 `knockbeta`/`knockknockbeta`，但 `AppRouter.handle(url:)` 目前仅接受 `knock`/`rhodes`（不允许修改 `AppRouter.swift`）。因此 Beta 的独立 scheme 目前能保证唤起隔离，但深链解析不会生效；后续需在允许修改 `AppRouter.swift` 的任务中按 Beta scheme 扩展路由，同时保持正式版行为不变。
3. **Info 双份维护**：`Info-Beta.plist` 与 `Info.plist` 是两份文件；未来新增必需 Info key 时需同步两份，否则 Beta 缺失能力。BGTask 标识符已由 Bundle ID 派生降低漂移风险。
4. **同步组共享**：两 target 共享 `KnockKnock` 同步根组，新增 Swift 文件会自动进入两个 target；这符合「同源码、仅身份独立」要求，但不支持仅 Beta 编译的源码文件（如后续需要须显式调整 target membership）。
5. **未编译验证**：本次未运行 `xcodebuild build`，Swift 派生改动仅经静态审阅；实机构建需确认 `Bundle.main.bundleIdentifier` 在 SwiftUI App 启动早期已可用（iOS 应用启动时 `Info.plist` 已加载，正常可用；缺失时 fallback 正式 ID，仅理论兜底路径）。
6. **版本差异与升级路径**：Beta 版本高于正式版且 Bundle ID 不同，不会覆盖或升级正式版；Beta 的数据库 schema/迁移独立运行，后续若需从正式版迁移数据必须另行设计显式导出/导入，严禁直接读取正式容器或备份。
7. **BGTask 实机调度**：iOS 对 BGTask 触发时机不保证；隔离证明以注册 `ok=1` 与标识符一致为准，无需强依赖后台实际触发。
