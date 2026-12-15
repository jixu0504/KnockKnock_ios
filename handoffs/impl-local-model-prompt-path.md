# Handoff：本地部署（其他厂商 / OpenAI 兼容）专用提示词路径

- 日期：2026-12-10
- 来源需求：`/Users/jackchen/Hermes/本地部署计划/敲敲本地模型回复格式异常-分析与改进.md`
- 目标：为「其他厂商（OpenAI 兼容）」(`provider = custom`) 单独一条提示词路径，使用专为本地部署小模型改进的系统提示词，避免 4B 模型只输出状态卡、出现「模型回复内容格式异常，请重试。」

## 1. 行为矩阵

| `settings.provider` | 提示词路径 | 说明 |
|---|---|---|
| `deepseek`（默认） | `DEEPSEEK_OFFICIAL` | 逐字节保持原样（含原 10 字段最终要求、行为层 6 字段状态块） |
| `custom`（其他厂商 OpenAI 兼容） | `OPENAI_COMPAT_LOCAL` | 只使用本地模型专用提示词 |
| 其它（ali/zhipu/google/anthropic/byte/minimax/siliconflow/xiaomi/openai_compat） | `DEEPSEEK_OFFICIAL` | 不变 |

判断入口：`SystemPromptProfile.forProvider(settings.provider)`，仅 `custom` 返回 `OPENAI_COMPAT_LOCAL`。

## 2. 本地模型路径做了什么

1. **输出协议替换为 4 字段 + 强制台词**（`LocalPromptVariants.localPrivateOutputProtocol`）
   - `【状态】【心情】【位置】【本轮简述】`，每个恰好一次；
   - `本轮必须至少输出一条【台词】`，没有台词视为无效；
   - 线上只允许【台词】，不出现【旁白】；
   - 带一条完整 few-shot（线上/线下各一版）。
2. **移除行为层的 6 字段状态卡**（`LocalPromptVariants.localBehavior`）
   - 从 `PromptModuleDefaults.behavior` 中整段删除 `【私聊回合状态】/【当前主线】/【用户本轮作用】/【本轮承接】/【本轮新增推进】/【主线状态】/【未收束事项】`；
   - 角色、口语、连续性、现场边界等不涉及输出格式的规则保留。
3. **最终输出要求并入 system**（`PrivatePromptAssembler`）
   - 线上提示词的消息序列由「参考资料 + 用户本轮消息 + 输出要求」三条连续 user，降为「参考资料 + 用户本轮消息」；
   - 降低小模型把最后一条格式指令当成主任务的风险。
4. **参考资料清理空占位 / 字面量 `null`**（仅本地路径）
   - DeepSeek 路径保持原 `listOf`（可能含 `null` 字面量）以维持逐字节一致；
   - 本地路径用 `listOfNotNull` + `takeIf { isNotBlank }` 过滤。
5. **台词段数钳制**：本地路径 `DIA_SEG_MIN = max(1, settings.diaSegMin)`，即使设置是 0 段也会要求至少 1 段。

## 3. 改动文件

| 文件 | 变更 |
|---|---|
| `shared/src/commonMain/.../prompt/SystemPromptProfile.kt` | 新增；provider → 提示词 profile；仅 `custom` 走本地路径 |
| `shared/src/commonMain/.../prompt/LocalPromptVariants.kt` | 新增；本地模型输出协议、最终要求、行为层剥离 |
| `shared/src/commonMain/.../domain/chat/PrivatePromptAssembler.kt` | 按 profile 选择协议 / 行为层 / 最终要求 / 上下文清理 |
| `shared/src/commonTest/.../prompt/LocalPromptVariantsTest.kt` | 新增；6 条单测 |
| `shared/src/commonTest/.../domain/chat/PromptAssemblyOrderTest.kt` | 新增 2 条端到端组装断言（custom / deepseek） |

`PromptTemplates.kt` 未改动，`PromptTemplates.VERSION` 仍为 41（无需触发存量模板刷新）。

## 4. 验证

```bash
cd rhodeslink_ios
JAVA_HOME=/Users/jackchen/jdks/jdk-21.0.13.1+2/Contents/Home \
  /Users/jackchen/gradle-8.10.2/bin/gradle :shared:compileKotlinIosSimulatorArm64
JAVA_HOME=/Users/jackchen/jdks/jdk-21.0.13.1+2/Contents/Home \
  /Users/jackchen/gradle-8.10.2/bin/gradle :shared:macosArm64Test
```

- 编译：`BUILD SUCCESSFUL`。
- 单测：`LocalPromptVariantsTest` 6/6、`PromptAssemblyOrderTest` 11/11 通过；`GoldenPromptTest`、`PromptVersionMigrationTest`、`PromptCacheLayerTest`、`ChatEngineGoldenReplayTest` 全绿。
- 全量 `macosArm64Test`：955 例，7 例失败，均为**既有基线红**（`GroupPromptSnapshotTest` 2、`TempGroupPromptTest` 2、`MemoryParsePromotionTest` 3），与本次改动无关。

## 5. 未覆盖 / 后续

- 群聊、临时群聊仍走原群聊协议；本地小模型若在群聊出现格式问题，可后续用同样方式加 `LocalPromptVariants.localGroupProtocol`。
- 建库/解析侧的 P0（`normalize` 把状态卡兜底成台词、`ChatEngine.kt:489` 假回复落库等）仍按原分析文档建议处理，本次只做提示词路径，不改解析链路。
- 本地模型参数（温度、上下文、历史轮数）仍由用户在设置 / LM Studio 侧调整。
