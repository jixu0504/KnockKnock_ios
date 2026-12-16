# 敲敲 Persona Runtime 2.0 · M1 进度 README（已封存）

> 基线：`main` 0.6.0 (22) @ `3a53930`（手机上正式版正在用）。
> 本文件记录 M1（Prompt Engine 基础设施）已完成部分、开关、测试基线、文件地图、封存状态与后续待办。
> 计划书：`KnockKnock Persona Runtime 2.0开发计划书.md`（工作区外，用户桌面）。

## 〇、封存状态（M1-A ~ M1-D-C）

**M1 Prompt 基础设施阶段已封存**：

- 基线 commit：`cc4b3ea`（M1-D-C，HEAD）；Git tag：**`m1-prompt-infra`**（annotated，指向 `cc4b3ea`，已推送远端）。
- 阶段内不开启 V2：`prompt_engine_v2_enabled` 默认 **false**（正式用户仍走 Legacy 0.6.0 路径，逐字节一致）。
- 全量测试基线：`:shared:macosArm64Test` = **1045 条 / 7 条既有失败**（失败集合与 0.6.0 基线 947 条时的 7 条完全相同）。
- 数据库：M1 全程零改动（schema 仍 35，34 个 `.sqm`，无新增 migration）；备份/恢复代码未动；正式备份留在电脑本地（见 §六，不入库）。

### M1 提交链（历史不可改写）

| 阶段 | Commit | Message |
|---|---|---|
| （基线） | `3a53930` | 0.6.0 (22) |
| M1-A | `4cc8301` | feat(prompt): introduce unified output contract and parser |
| M1-B | `cbe5501` | feat(prompt): add prompt segment registry and assembler v2 |
| M1-C | `bb9dfca` | feat(prompt): add dual-engine private prompt assembly with unified contract |
| M1-D-0 | `220ed86` | docs(prompt): add M1-D-0 group prompt architecture audit |
| （docs） | `b240af2` | docs: add M1 progress README |
| M1-D-A | `23d32b6` | feat(prompt): unify group output contract text |
| M1-D-B | `26a3244` | feat(prompt): add group prompt segment registry |
| M1-D-C | `cc4b3ea` | feat(prompt): migrate group prompt assembly to dual engine |

## 一、已完成（M1）

| 子阶段 | 内容 | 文档 |
|---|---|---|
| M1-A | `OutputContract`（私聊 10 字段 + legacy 4 字段兼容 / 群聊 7 字段）、`OutputContractRenderer`、`OutputContractParser` + `ParsedOutput`（appearanceOrder / contractOrder / 安全默认 / 台词假标签防护）、`ParsedOutputAdapter`；`DefaultReplyCodec.parseScriptResponse` 接入统一解析（修 `captureTag` 跨行 bug） | — |
| M1-B | `PromptSegment` / `PromptRegistry` / `PromptAssembler`(engine v2) / `PromptAssemblyReport` / `TokenBudgetEstimator`；17 默认语义段；设置 `prompt_engine_v2_enabled`（默认 false） | — |
| M1-C | 私聊 `PrivatePromptAssembler` 双引擎（Legacy / V2 按开关切换）；`PrivatePromptSegments`（7 段）；`PrivatePromptContractText`（统一 10 字段协议 + 尾部指针）；真实私聊链路生成 `PromptAssemblyReport` | `docs/敲敲-M1-C-Prompt引擎V2差异报告.md` |
| M1-D-0 | 群聊 Prompt 架构只读审计 | `docs/敲敲-M1-D-0-群聊Prompt架构审计.md` |
| M1-D-A | 群聊统一输出协议 `GroupPromptContractText`（unified 7 字段 + 群聊专属规则 + 去重 checklist + `DIRECTOR_NARRATION_CONSTRAINT`） | `docs/敲敲-M1-D-A-群聊协议统一差异报告.md` |
| M1-D-B | 群聊段注册表 `GroupPromptSegments`（13 段 + 映射自检表 + `LEGACY_BLOCK_TO_SEGMENT`） | `docs/敲敲-M1-D-B-群聊Segment注册表设计.md` |
| M1-D-C | 群聊 `DefaultGroupPromptAssembler` 双引擎（V2 分支复用 GroupPromptSegments；Report；消息结构一致；`lastAssemblyReport` / `onAssemblyReport`） | `docs/敲敲-M1-D-C-群聊双引擎迁移差异报告.md` |

## 二、关键开关与回滚

- `prompt_engine_v2_enabled`（SettingsRepository，默认 **false**）：关闭 = 私聊与群聊都走 Legacy 0.6.0 路径，逐字节一致（`PrivatePromptEngineDualTest.switchingFlagBackToLegacyRestoresByteIdenticalLegacyOutput`、`GroupPromptEngineDualTest.switchingFlagBackToLegacyRestoresByteIdenticalOutput` 证明）。
- 回滚：开关置回 false 即退回 Legacy；代码级回滚 = 按 commit 逐个 `git revert`（各阶段独立）；或 `git checkout m1-prompt-infra` 复核。
- 数据库/迁移/备份代码：M1 全程零改动（schema 仍 35，34 个 `.sqm`）。

## 三、测试基线

- 命令：`JAVA_HOME=$HOME/jdks/jdk-21.0.13.1+2/Contents/Home /Users/jackchen/gradle-8.10.2/bin/gradle --no-daemon --console=plain :shared:macosArm64Test`
- 0.6.0 基线：**947 条 / 7 条既有失败**（GroupPromptSnapshotTest ×2、TempGroupPromptTest ×2、MemoryParsePromotionTest ×3）。
- 封存时（M1-D-C 后）：**1045 条 / 7 条既有失败**（+31 M1-A、+22 M1-B、+9 M1-C、+10 M1-D-A、+13 M1-D-B、+13 M1-D-C；无新增失败、无删除/跳过）。
- 新增测试文件：`prompt/contract/{OutputContractTest,OutputContractParserTest,OutputContractRendererTest,GroupPromptContractTextTest}.kt`、`domain/chat/{DefaultReplyCodecContractTest,PrivatePromptEngineDualTest}.kt`、`prompt/engine/{PromptRegistryTest,PromptAssemblerTest,PromptAssemblyReportTest,GroupPromptSegmentsTest}.kt`、`domain/chat/group/GroupPromptEngineDualTest.kt`。

## 四、文件地图（M1 产物）

```
shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/
├── prompt/contract/
│   ├── OutputContract.kt              # 唯一输出协议定义（PRIVATE 10 字段 / GROUP 7 字段）
│   ├── OutputContractRenderer.kt      # 契约 → 字段说明文本
│   ├── OutputContractParser.kt        # ParsedOutput + 解析（appearanceOrder/contractOrder/安全默认/假标签防护）
│   ├── ParsedOutputAdapter.kt         # ParsedOutput → OfflineModeResponse（continuity 不冒充）
│   ├── PrivatePromptContractText.kt   # V2 私聊统一协议文本 + TAIL_POINTER
│   └── GroupPromptContractText.kt     # V2 群聊统一协议文本 + 去重 checklist + DIRECTOR_NARRATION_CONSTRAINT
├── prompt/engine/
│   ├── PromptSegment.kt / PromptRegistry.kt / PromptAssembler.kt / PromptAssemblyReport.kt / TokenBudgetEstimator.kt
│   ├── PrivatePromptSegments.kt       # 私聊 V2 7 段注册表
│   └── GroupPromptSegments.kt         # 群聊 V2 13 段注册表 + LEGACY_BLOCK_TO_SEGMENT 映射表
├── domain/chat/PrivatePromptAssembler.kt          # 私聊双引擎 + Report
└── domain/chat/group/GroupPromptAssembler.kt      # 群聊双引擎（DefaultGroupPromptAssembler）+ Report
```

## 五、后续待办（已登记，未开始）

1. **对照测试增强（ChatGPT 建议，M1-D-C 验收后登记）**：`GroupPromptEngineDualTest.richContextInjectedEquallyByBothEngines` 目前主要比较「上下文标记出现次数」；后续应增加更严格的对照——对关系 / 记忆 / 知识 / 用户资料等内容，**逐条比较新旧引擎最终生成的实际消息内容及其所在位置**（不只是计数）。不返工 M1-D-C；列为回归测试增强项。
2. **M1-A ~ M1-D-C 整体架构审计（建议的下一步，只读）**：检查私聊与群聊是否真正共享同一套 Engine / OutputContract / 报告机制，以及两条链路是否仍有重复实现（如 `AIService.parseScriptResponse` 旧解析副本、PromptModuleDefaults 的 Legacy 文本保留、`PromptRender` 双用等）。
3. **不急着开启 V2**：`prompt_engine_v2_enabled` 保持 false；开启前应先做上述审计 + 实机验证。
4. **不急着推进后续人格系统里程碑**（M2+ 结构化人格 / 状态引擎 / 行为引擎等）：等审计结论与用户确认。
5. 既有遗留（未变）：`AIService.parseScriptResponse` 旧解析副本未收敛；V2 自定义模板路径下旧写作规则长文本不再注入（已登记）；`GroupReplyParser` 仍独立承担群聊成员体解析；实机覆盖安装 / 备份恢复验证未执行（静态检查结论不等于实机验证）。

## 六、正式备份追溯（未入库，仅电脑本地）

路径：`~/Hermes/敲敲开发 workplace/backups/`

| 目录 | 内容 | rhodes.db sha256 | plist sha256 |
|---|---|---|---|
| `prod-0.6.0-before-overwrite-20261215/` | 0.6.0 正式版数据（rhodes.db 29.2MB + wal/shm + plist） | `843d1242aded4db199feb324615df78f4a87a659d816346a9939bbf25a6f3ae1` | `893d6c76d7688cc0e46bd5fd3f0376c9ca299896587d35f8c315930cebc4f1c9` |
| `prod-0.6.0-snapshot-m1c/` | M1-C 期间只读快照（rhodes.db 29.4MB，PRAGMA user_version=35，70 角色 / 52 会话 / 3918 消息 / 14 印象 + plist） | `72cb32d407e500d43d154a3a6ac204e3d38e1573e3c98fd1a7e6f6dcd7abffd5` | `2c3e48aec9260d3882a5840277826b84c7dd9e51b05a4a01fe4ea661ea9d9176` |

- 以上备份目录**永不入库**（仓库 .gitignore / 提交约定排除 `artifacts/prod-backup-20261215/` 与 `../backups/`）；`rhodes.db` 做了 `PRAGMA integrity_check` = ok。
- 静态兼容性结论：schema 未变（35）、备份格式/导入导出代码未改、静态检查未发现明确不兼容因素；**未做/未声称**实机覆盖安装与备份恢复验证（待后续单独执行）。
- 备份恢复铁律（2026-12）：从 0.6.0 起任何正式版备份都必须能在后续版本恢复，或通过明确、可测试的迁移流程恢复。

## 七、提交约定

- 每个子阶段独立 commit，不 squash、不改历史。
- 本地快照/备份目录（`artifacts/prod-backup-20261215/`、`../backups/`）永不入库。
- 阶段封存用 annotated tag（本阶段：`m1-prompt-infra`）。
