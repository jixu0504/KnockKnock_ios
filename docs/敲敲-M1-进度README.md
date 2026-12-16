# 敲敲 Persona Runtime 2.0 · M1 进度 README

> 基线：`main` 0.6.0 (22) @ `3a53930`（手机上正式版正在用）。
> 本文件记录 M1（Prompt Engine 基础设施）已完成的部分、开关、测试基线、文件地图与下一步。
> 计划书：`KnockKnock Persona Runtime 2.0开发计划书.md`（工作区外，用户桌面）。

## 一、已完成（M1）

| 子阶段 | Commit | 内容 | 状态 |
|---|---|---|---|
| M1-A | `4cc8301` feat(prompt): introduce unified output contract and parser | `OutputContract`（私聊 10 字段 + legacy 4 字段兼容 / 群聊 7 字段）、`OutputContractRenderer`、`OutputContractParser` + `ParsedOutput`、`ParsedOutputAdapter`；`DefaultReplyCodec.parseScriptResponse` 接入统一解析（修掉旧 `captureTag` 跨行 bug） | ✅ 已提交 |
| M1-B | `cbe5501` feat(prompt): add prompt segment registry and assembler v2 | `PromptSegment` / `PromptRegistry` / `PromptAssembler`（engine v2）/ `PromptAssemblyReport` / `TokenBudgetEstimator`；17 个默认语义段定义；设置 `prompt_engine_v2_enabled`（默认 false） | ✅ 已提交 |
| M1-C | `bb9dfca` feat(prompt): add dual-engine private prompt assembly with unified contract | 私聊 `PrivatePromptAssembler` 双引擎（Legacy / V2，按开关切换，默认 Legacy）；`PrivatePromptSegments`（7 段映射）；`PrivatePromptContractText`（统一 10 字段协议 + 尾部指针）；真实私聊链路生成 `PromptAssemblyReport`（`lastAssemblyReport` / `onAssemblyReport`，不含正文与隐私） | ✅ 已提交 |
| M1-D-0 | 见 `docs/敲敲-M1-D-0-群聊Prompt架构审计.md` | 群聊 Prompt 架构审计（只读，不迁移） | ✅ 完成 |

## 二、关键开关与回滚

- `prompt_engine_v2_enabled`（SettingsRepository，默认 **false**）：关闭 = 0.6.0 Legacy 私聊路径逐字节不变（`PrivatePromptEngineDualTest.switchingFlagBackToLegacyRestoresByteIdenticalLegacyOutput` 证明）。
- 回滚：该开关置回 false 即退回 Legacy；代码级回滚 = `git revert` 对应 commit（M1-A/B/C 互相独立、按顺序）。
- 数据库/迁移/备份代码：M1 全程零改动（schema 仍 35，34 个 `.sqm`）。

## 三、测试基线

- 命令：`JAVA_HOME=$HOME/jdks/jdk-21.0.13.1+2/Contents/Home /Users/jackchen/gradle-8.10.2/bin/gradle --no-daemon --console=plain :shared:macosArm64Test`
- 0.6.0 基线：**947 条 / 7 条既有失败**（GroupPromptSnapshotTest ×2、TempGroupPromptTest ×2、MemoryParsePromotionTest ×3）。
- 当前（M1-C 后）：**1009 条 / 7 条既有失败**（+31 M1-A、+22 M1-B、+9 M1-C；无新增失败、无删除/跳过）。
- 新增测试文件：`prompt/contract/OutputContractTest.kt`、`OutputContractParserTest.kt`、`OutputContractRendererTest.kt`、`domain/chat/DefaultReplyCodecContractTest.kt`、`prompt/engine/PromptRegistryTest.kt`、`PromptAssemblerTest.kt`、`PromptAssemblyReportTest.kt`、`domain/chat/PrivatePromptEngineDualTest.kt`。

## 四、文件地图（M1 产物）

```
shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/
├── prompt/contract/
│   ├── OutputContract.kt            # 唯一输出协议定义（PRIVATE 10 字段 / GROUP 7 字段）
│   ├── OutputContractRenderer.kt    # 契约 → 字段说明文本
│   ├── OutputContractParser.kt      # ParsedOutput + 解析（appearanceOrder / contractOrder / 安全默认 / 假标签防护）
│   ├── ParsedOutputAdapter.kt       # ParsedOutput → OfflineModeResponse（兼容旧模型）
│   └── PrivatePromptContractText.kt # V2 私聊统一协议文本 + 尾部指针 TAIL_POINTER
├── prompt/engine/
│   ├── PromptSegment.kt             # 语义段定义（id/category/priority/type/modes/required/maxChars/dependsOn/source/condition）
│   ├── PromptRegistry.kt            # 注册表 + 17 个默认语义段（DEFAULT_SPECS）
│   ├── PromptAssembler.kt           # V2 组装（条件/依赖/单段上限/预算丢弃核心段保护/报告）+ 开关常量
│   ├── PromptAssemblyReport.kt      # 报告模型 + toText() + FNV-1a 64 hash
│   ├── TokenBudgetEstimator.kt      # 估算 token（ASCII 1 / 其它 2，×1.2）
│   └── PrivatePromptSegments.kt     # 私聊 V2 的 7 段注册表
└── domain/chat/PrivatePromptAssembler.kt   # 双引擎：Legacy / V2（flag 切换）+ lastAssemblyReport + onAssemblyReport
```

文档：
- `docs/敲敲-M1-C-Prompt引擎V2差异报告.md` —— Legacy→Segment 映射、逐项差异、兼容性静态检查、待评估事项。
- `docs/敲敲-M1-D-0-群聊Prompt架构审计.md` —— 群聊 Prompt 审计（M1-D 实施建议）。

## 五、已知遗留（待后续里程碑）

- `AIService.parseScriptResponse`（network 旧解析副本）未收敛，仍与新 Parser 并存。
- V2 自定义模板路径下 `PromptModuleDefaults.privateOutputProtocol` 的写作规则长文本不再注入（已登记为待评估事项）。
- 群聊 Prompt **尚未**迁移到 V2（M1-D 待做）。
- 实机覆盖安装 / 备份恢复验证未执行（静态检查仅说明未发现不兼容因素）。

## 六、下一步（待用户确认）

- **M1-D**：群聊输出协议适配与群聊 Prompt 组装路径迁移（以 `docs/敲敲-M1-D-0-群聊Prompt架构审计.md` §7–§8 为实施建议与预计文件清单）。
- 之后：M1-E（完整回归、兼容性验证、验收报告）。

## 七、提交约定

- 每个子阶段独立 commit，不 squash、不改历史。
- 本地快照/备份目录（`artifacts/prod-backup-20261215/`、`../backups/`）**永不入库**。
