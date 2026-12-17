# 敲敲 M2-F-08-R1：language.mode 修复、生产报告 sink 与性能对照实现记录

- 基线：`main` @ `d3630a7`（M2-F-08 封存；Schema 39；`prompt_engine_v2_enabled=false`）
- 范围：R1-01 群聊 language.mode、R1-02 生产 PromptAssemblyReport sink、R1-03 性能/Token 对照、R1-05 组合回归（R1-04 与最终验收另见对应文档）
- 不修改 Legacy Prompt 原文、私聊行为、V2 默认开关、Schema/Migration。

## 1. R1-01 群聊 language.mode

- `GroupPromptSegments` 新增段 `language.mode`（复用 `PrivatePromptSegments.ID_LANGUAGE_MODE`，category=VOICE，priority=93，type=group），`LEGACY_BLOCK_TO_SEGMENT` 映射 `"LanguageModeRule.TEXT" → language.mode`。
- `DefaultGroupPromptAssembler` V2 值表新增 `language.mode = v2Sanitize(LanguageModeRule.TEXT)`，每个 V2 群聊 system 只注入一次；普通群、自动群（isAuto）与临时群（tmpgroup_*，经 v2Sanitize）均生效；Legacy 分支未改，私聊未改（私聊原有 language.mode 不变）。
- 测试更新与新增：
  - `GroupPromptSegmentsTest`：注册表 13→14 段、system 段 12→13、离线顺序包含 `language.mode`（位于 output.narration 之后、output.checklist 之前），Legacy 映射断言覆盖新段。
  - `GroupPromptEngineDualTest`：完整 apiMessages 白名单矩阵改为断言 Legacy/V2 均含且只含一次 LanguageModeRule.TEXT、V2 report included `language.mode`；`language_mode_present` 命中；新增 `languageModeGoldenOrderingAcrossModesAndTempGroups` 覆盖 3 模式 × 普通/临时群，断言 language 位于输出协议之后、旁白协议之后、hash/长度与 report 一致；临时群测试补充唯一性断言。
  - `GroupPersonaContextIntegrationTest` 期望 includedIds 加入 language.mode。
- 结果：差异已消除；无重复注入；Legacy 原文未修改。

## 2. R1-02 生产 PromptAssemblyReport sink

- 新增 `PromptAssemblyReportStore`（commonMain prompt.engine）：实现 `PromptAssemblySink`，使用 StateFlow 原子 update 追加，最多保留 64 条（可配置），按 `(surface, sessionId, turnId)` / turnId / latest 查询；仅存已脱敏的 `PromptAssemblyReport`（无正文/记忆/密钥/路径），publish 不抛异常、不写库、不落日志正文。
- 生产接线（appleMain）：
  - `PrivatePromptWiring` 新增可选构造参数 `promptAssemblySink: PromptAssemblySink = PromptAssemblyReportStore()`，传给 `PrivatePromptAssembler(assemblySink=...)`，暴露 `promptAssemblyReports` 供只读诊断；私聊 V2 报告带 correlation(surface=private, sessionId, turnId, mode)。
  - `GroupChatBridge` 新增可选构造参数 `promptAssemblySink: PromptAssemblySink = PromptAssemblyReportStore()`，传给 `DefaultGroupPromptAssembler(assemblySink=...)`；普通群聊与自动群聊共用该 store，通过 correlation(surface=group, sessionId=groupId, turnId, mode, templateMode=auto/真实模式, isAuto, isTempGroup) 关联，不串报告。
  - 失败隔离沿用 F-06 `publishPromptAssemblyReport`（sink 异常吞掉不阻断组装/聊天）。
- 测试 `PromptAssemblyReportStoreTest`（3 条）：correlation 路由/跳段/警告/trim/token/成员统计保留且 toText 不输出关联；40 条并发 publish 不丢不串、有界裁剪、clear；sink 异常隔离与敏感词扫描。
- 未改生产默认 V2 开关；Legacy 仍不产生 report/sink 事件；报告不落库。

## 3. R1-03 性能与 Token 对照

- 新增 `shared/src/commonTest/.../PromptPerfTokenComparisonTest.kt`，19 个场景（私聊 3 模式/富上下文/长 PersonaContext/历史裁剪/预算降级/异常；群聊普通/自动/临时群/6 成员长 Persona 与 7 类 OptionalSource/多来源/历史裁剪/预算跳过/Provider 失败/sink 失败），每场景每引擎 7 次采样，输出 680 条 `PERF_METRIC`。
- 修复 subagent harness 编译问题（inner class receiver）后实际运行 `:shared:macosArm64Test --tests PromptPerfTokenComparisonTest` BUILD SUCCESSFUL。
- 实测数据已回填 `docs/敲敲-M2-F-08-R1-性能与Token对照报告.md`（非占位）：13 个主场景 p50/p95/token/system chars/成员截断表 + 特殊语义场景 + 阈值建议与限制说明。摘要：V2/Legacy assembly p50 比值约 1.13x~2.49x，最大绝对 p50 为 private 历史裁剪 37.120ms（Legacy 35.728ms）；群聊普通/自动/多来源 V2 Token 略低，6 成员长 Persona V2 Token +4.4%、成员段按预算截断（trimmed=11176）不丢成员；私聊 V2 Token +2.6%~+28.5%（Persona/统一协议新增，非删减）。Persona pre 仅合成 provider（非真实 SQLite Builder），报告已注明。

## 4. R1-05 组合与全量回归

- 定向测试：GroupPromptSegmentsTest、GroupPromptEngineDualTest、GroupPersonaContextIntegrationTest、PromptAssemblyReportStoreTest、PromptPerfTokenComparisonTest 全部通过。
- 全量 `:shared:macosArm64Test`（本次实际运行）：**1345 tests completed, 7 failed**；7 条失败与历史基线完全一致（GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3）；相对 F-06 基线 1338 新增 7 条测试（golden 1 + report store 3 + perf 3），无新增失败。
- 编译：`:shared:compileKotlinMacosArm64` / `compileTestKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` / `compileTestKotlinIosArm64` 均 BUILD SUCCESSFUL（仅编译未运行 iOS 测试）。
- 组合覆盖：Legacy/V2、private/group/temp surface、普通/自动群、多成员/长 Persona、Persona 多来源、预算/截断、Provider 异常、sink 异常、预算降级、取消/超时（F-05 PersonaPreBudgetSqlTest 既有实测）；Beta/正式版配置隔离由 R1-04 脚本实测。

## 5. 未做/限制

- 未运行 iOS Simulator/真机；未执行正式备份读取/恢复/回滚演练；未安装任何 App；未开启正式版或 Beta 默认 V2；性能为 macOS 测试宿主合成数据，不代表真机发布包/真实 SQLite PersonaContextBuilder。
