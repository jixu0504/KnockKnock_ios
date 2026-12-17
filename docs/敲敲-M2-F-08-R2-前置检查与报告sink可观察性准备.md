# 敲敲 M2-F-08-R2：前置检查与 Beta 报告可观察性准备

- 日期：2026-12-17
- Git 基线：分支 main，HEAD `6a1b7da`（R1 封存），工作区仅 4 个受保护 untracked；本阶段改动见提交记录。
- 范围：R2 第一阶段（现状/安全核验）、第二阶段（生产 PromptAssemblyReport 真机可观察性）、第三阶段（Beta V2 开启前检查）。
- **严格边界**：未替用户点击/写入 Beta V2 开关；未通过命令/数据库/调试接口开启 V2；未覆盖安装新 Beta（仅本地构建与签名检查）；未读取/修改正式版数据库或偏好；未修改正式备份。

## 1. 现状与安全核验

- 当前分支 main，HEAD 6a1b7da（parent 871443d）；`git diff` 干净，staged 空；4 个受保护 untracked 原样存在。
- 敲敲β Target `KnockKnockBeta` / shared Scheme `KnockKnockBeta`；Bundle ID `com.xsbcjx.knockknock.beta`，显示名「敲敲β」，版本 0.7.0(23)；正式版 `KnockKnock` / `com.xsbcjx.knockknock` / 0.6.0(22) 未改。
- Beta V2 开关现状：`BetaV2Policy` + `BetaPromptEngineV2Store`；存储键 `beta_prompt_engine_v2_enabled`（仅 Beta 写入，默认缺失=false）与 shared 读取键 `prompt_engine_v2_enabled`（正式版强制 false，Beta 仅在显式开启时同步 true，关闭/回滚/启动对齐 false）。真机 Beta prefs 读取确认两键当前均为 false。
- 正式版 V2：shared `SettingsRepository.promptEngineV2Enabled` 默认 false；正式版不展示 Beta V2 入口、Beta 诊断页不可达；正式版 Bundle ID 配置未改。按边界未读取正式版偏好/数据库。
- PromptAssemblyReport 生产调用链：`PrivatePromptWiring.promptAssembler` 与 `GroupChatBridge` 构造 `PrivatePromptAssembler` / `DefaultGroupPromptAssembler`，均传入默认内存 `PromptAssemblyReportStore` 作为 `assemblySink`；V2 组装完成后经 `publishPromptAssemblyReport` 发布（Legacy 不产生 report）；报告含 correlation(surface/session/turn/mode/templateMode/isAuto/isTempGroup)、segment included/skipReason/chars/estimatedTokens/trimmedChars/maxChars、warnings、budget、memberReport、contentHash 及新增 `assemblyDurationMs`。
- 原缺口：只有内存 Store，没有 Swift/真机可观察入口；本次已补齐。

## 2. R2 新增：Beta 专用报告观察/导出

### 2.1 CommonMain / AppleMain
- `PromptAssemblyReport` 新增 `assemblyDurationMs: Long?`（默认 null，兼容旧构造）；`PromptAssembler.assemble` 用 `TimeSource.Monotonic` 记录单次组装耗时并写入报告（不含模型请求）。
- `PromptAssemblyReportStore.diagnosticsJson(limit=30)`：输出脱敏 JSON 数组，字段：engine/type/mode/surface/sessionTag/turnTag/templateMode/isAuto/isTempGroup/durationMs/totalChars/totalEstimatedTokens/contentHash/includedCount/skippedCount/trimmedCount/warnings/segments(id/category/required/included/chars/estimatedTokens/trimmedChars/maxChars/skipReason)/memberReport(budgetChars/memberCount/rawChars/finalChars/trimmedChars/reason/members[characterTag/status/rawChars/finalChars/keptBlocks/droppedBlocks/reason])。
  - sessionId/turnId/characterId 仅输出 8 位 FNV 短哈希标签（`s_`/`t_`/`m_`），不输出完整标识或姓名；
  - 不含 Prompt 正文、聊天正文、私人记忆、密钥、Token、路径；
  - warnings/skipReason 截断到固定安全码长度；无 IO、无网络。
- `PrivatePromptWiring` / `GroupChatBridge` 暴露 `promptAssemblyDiagnosticsJson()` 与 `clearPromptAssemblyReports()`；`ChatEngineBridge` 透传私聊诊断 JSON。`GroupChatBridge` 普通群聊与自动群聊共用同一 store，按 correlation 区分。
- 新增单测 `PromptAssemblyReportStoreTest.diagnosticsJsonIsSanitizedCorrelatedAndIncludesBudgetTimingStats`：断言 surface/mode/auto/temp、durationMs、字符/估算 token、skipReason、trimmedChars、warnings、member 预算与块名、短哈希标签存在；断言完整 sessionId/turnId、成员名「阿米娅」、api_key、/Users/、Prompt 正文不出现；限条数生效。

### 2.2 iOS / Beta UI
- 新增 `BetaPromptAssemblyDiagnostics.swift`：解码私聊+群聊脱敏 JSON 为 Swift 模型；提供 `load()`、`clear()`、`exportToDocuments()`（写到 Beta 自己的 Documents/prompt-assembly-reports-<n>.json，本地、不联网、不触碰正式容器）。`@MainActor` 保证与 AppGraphClient 主线程约束一致。
- `AppGraphClient` 新增 `privatePromptAssemblyDiagnosticsJson()`、`groupPromptAssemblyDiagnosticsJson()`、`clearPromptAssemblyReports()`（只调用 shared 桥）。
- `BetaV2DiagnosticsView` 新增「Prompt 报告诊断（脱敏）」区（仅 Beta 诊断页可见）：刷新 / 清空内存报告 / 导出 JSON 到 Documents；列表展示最近 10 条：surface/mode/auto/temp/turnTag、engine/durationMs/chars/estTokens/segment 统计/hash 前 8 位、warnings、非完整段（skip/trim 原因）、成员预算与成员状态；不显示正文/完整标识/姓名。
- 正式版无入口、路由不可达、不写正式偏好/数据库；sink 异常隔离保持（report 发布失败不影响聊天）。

## 3. 测试与构建验证（本阶段实际执行）

- `PromptAssemblyReportStoreTest` 定向通过（含新增诊断 JSON 测试）。
- 全量 `:shared:macosArm64Test` 实测：**1346 completed / 7 failed**；7 条与历史基线完全一致（GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3），无新增失败。
- 编译：macOS 与 iOS 主代码/测试源码编译通过。
- 本地签名构建检查：`./scripts/build-beta.sh` 实测 BUILD SUCCEEDED（含当前 HEAD Shared.framework 重建 + xcodebuild 签名构建）；产物 `.build-beta/Build/Products/Debug-iphoneos/KnockKnockBeta.app`，身份 com.xsbcjx.knockknock.beta / 敲敲β / 0.7.0(23)；**未传 --install，未安装/未覆盖手机上的 Beta**。
- 首次 Swift 编译发现 `BetaPromptAssemblyDiagnosticsClient` 非主线程访问 AppGraphClient 报错，已加 `@MainActor` 后构建通过。

## 4. 第三阶段：Beta 开启前检查结果

- 真机当前已安装：正式版 敲敲 0.6.0(22) + 敲敲β 0.7.0(23)；Beta Bundle ID/显示名/版本正确（设备核实）。
- Beta 独立容器与 Keychain group 之前已核实；正式版 DB mtime 未变；Beta prefs 两 V2 键 false。
- **注意**：手机当前安装的 Beta 是 R2 诊断 UI 之前的构建（R1 构建）。需先安装本次本地新构建（仅覆盖 Beta bundle ID，保留 Beta 数据），才能看到「Prompt 报告诊断（脱敏）」区。按指令不擅自覆盖安装。

### 设备更新与手动开启步骤（等用户操作）
1. 将 iPhone 连接 Mac 并解锁/信任；在 Mac 终端执行（仅安装 Beta，绝不使用 build-device.sh）：
   `cd "/Users/jackchen/Hermes/敲敲开发 workplace/rhodeslink_ios" && ./scripts/build-beta.sh --install`
   （脚本硬断言只允许 com.xsbcjx.knockknock.beta；如不想自动启动可先仅运行 `./scripts/build-beta.sh` 再手动用 Xcode 选择 KnockKnockBeta scheme Run；不要选 KnockKnock。）
2. 打开手机上的「敲敲β」→ 设置 → Beta 实验 → 提示词引擎 V2。
3. 在该页确认：构建类型=敲敲β、Bundle ID=com.xsbcjx.knockknock.beta、生效状态=Legacy（默认/已回退）、Prompt 报告诊断当前为 0 条。
4. 手动打开「启用 Prompt Engine V2（Beta 实验）」开关（由用户自己点击；本任务不会代为点击/写入）。
5. 按 R2 后续测试计划在 Beta 中用新建测试会话/合成内容发送一轮私聊与一轮群聊，然后回到该页点「刷新」，确认报告出现并展示 surface/mode/turn 标签/耗时/Token/段统计等；可点「导出 JSON」写到 Beta Documents。
6. 完成后告知，继续做 R2 第四阶段真机 V2 对话验收、性能对照与回滚实测。

## 5. 未做与待用户事项

- 未安装新 Beta（按指令等待用户更新步骤）；未替用户开启 V2；未开始第四阶段真机 V2 对话与性能/回滚实测；正式版 V2 仍 false。
- 待用户手动完成：更新 Beta → 开启 Beta V2 → 在 Beta 新建测试会话运行合成测试对话并反馈；随后执行 R2 第四~六阶段验收并生成最终《敲敲-M2-F-08-R2-Beta真机V2运行与回滚验收报告.md》。
