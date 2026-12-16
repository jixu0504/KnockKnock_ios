# M1-D-C 群聊双引擎迁移差异报告（Legacy vs Prompt Engine V2）

- 阶段：M1-D-C —— `DefaultGroupPromptAssembler` 接入 `GroupPromptSegments`，通过 `prompt_engine_v2_enabled`（默认 **false**）在 Legacy / V2 间切换。
- 关键原则（按用户指示）：**不追求字符级完全相同**。V2 与 Legacy 的 system Prompt 因「协议去重」必然不同；要求的是：业务语义等价、群聊约束完整、消息结构一致、角色身份不丢失、输出解析兼容、差异可追溯。没有把 M1-D-A 删掉的重复协议塞回去。
- 基线：M1-A `4cc8301` / M1-B `cbe5501` / M1-C `bb9dfca` / M1-D-A `23d32b6` / M1-D-B `26a3244`。
- 改动文件：
  - `shared/src/commonMain/.../domain/chat/group/GroupPromptAssembler.kt`（仅 `DefaultGroupPromptAssembler`：新增 `engineV2` 构造参数（默认 `PromptAssembler(GroupPromptSegments.registry(includeChecklist = false))`）、`onAssemblyReport` 回调（默认 no-op）、`lastAssemblyReport`；`assemble()` 内按 `settings.promptEngineV2Enabled` 分支；Legacy 代码原样保留在 else 分支）
  - `shared/src/commonTest/.../domain/chat/group/GroupPromptEngineDualTest.kt`（13 条对照测试）
  - 本文件
- 未修改：`GroupChatEngine`（调用语义不变）、`GroupReplyParser`、`OutputContract`、`GroupPromptContractText`、`PromptTemplates`、`PromptModuleDefaults`、`GroupPromptTexts`（Legacy 文案）、`TempGroupChatSupport`、DB/migration、Swift。

## 一、Legacy → Segment 映射（V2 实际接线）

| Segment id | priority | V2 values 来源（= Legacy 原始变量/函数） | 纳入条件 |
|---|---|---|---|
| app.foundation | 10 | `GroupPromptTexts.safetyBoundary()` | 恒有 |
| behavior.base | 15 | `editableBehavior` = `promptSource.behaviorModule(mode)` | 恒有 |
| scene.mode | 20 | `foundationText + historyBoundaryText`（普通：`GroupPromptTexts.foundation(mode)` + `modeHistoryBoundary(mode)`；临时群：`TempGroupDirectorFrame.foundation()` + `modeHistoryBoundary("offline")`） | 恒有 |
| persona.identity | 25 | `renderedTemplate`（`promptLayers.system`，群聊模板 + 成员名册/群名/群规则/用户资料等占位符） | 恒有 |
| scene.temp_group | 28 | `tempGroupPrivateContext` + `TempGroupDirectorFrame.PRESENCE_BLOCK`（`"\n\n"` 连接） | `flags["isTempGroup"]` |
| relationship.context | 50 | **不提供**（空 → skip=empty） | — |
| memory.context | 60 | **不提供**（空 → skip=empty） | — |
| knowledge.context | 70 | **不提供**（空 → skip=empty） | — |
| user.profile | 75 | **不提供**（空 → skip=empty） | — |
| voice.plf | 80 | `plfSuffix` = `plf.systemSuffix(PlfPromptRequest(surface=GROUP, operatorId=activeMembers.first().id, motive=…, text=requestText, persona=first member 人设, factsPresent=…))` | 端口非空 |
| output.contract | 90 | `GroupPromptContractText.unified(mode, settings)`；若有自定义 protocol 模块：`【用户自定义表达补充】\n<customGroupProtocol>\n\n【应用固定输出协议，必须优先遵守】\n<unified>` | 恒有 |
| output.narration | 92 | `narrationBase` = `PromptModuleDefaults.narrationProtocol(mode)`（**不含**导演群聊旁白约束块——它在 unified 内） | 仅 offline/director（online 不在候选） |
| output.checklist | 95 | 不作为 system 段；V2 用 `GroupPromptContractText.checklist(mode, settings)` 作为**尾部 `AiMessage("user")`**（与 Legacy 位置相同） | 恒有 |

说明：
- relationship/memory/knowledge/user.profile 在 Legacy 中经**模板占位符**注入（`renderedTemplate` 内），因此 V2 不再从 values 提供内容（否则会在 system 里出现第二份）；这 4 段在 V2 报告中 `skip=empty`。注册保留为 M1-D-B 定义的可选段，供后续从模板拆出时启用。
- 自定义 protocol 模块仍使用 Legacy 已计算的 `customGroupProtocol`（同一份 `applyTemplate` 输出）。

## 二、system Prompt 预期差异（全部可追溯）

| # | 差异 | Legacy | V2 | 原因 |
|---|---|---|---|---|
| 1 | 输出协议文本 | `PromptModuleDefaults.outputProtocol("group", mode)`（手写 7 标签字段说明 + 群聊规则） | `GroupPromptContractText.unified(mode, settings)`（`OutputContract.GROUP` 经 Renderer 生成 + 群聊专属规则原文 + 10 字段示例说明等） | M1-D-A 协议去重（唯一字段定义） |
| 2 | 输出协议标题/结构 | 【群聊回复格式】手写行 | 【群聊回复格式】契约 title、`- 第一行必须是【群聊回合状态】。` + `OutputContractRenderer.renderFields(GROUP)` 输出 | 同上 |
| 3 | 导演群聊旁白约束位置 | 在 `narrationProtocol` 之后追加块 | 在 `output.contract`（`unified("director")`）末尾携带；`output.narration` 只有 `narrationProtocol(mode)` | 避免重复（每处只 1 次） |
| 4 | 尾部 `outputChecklist` | `GroupPromptTexts.outputChecklist(...)`（含字段定义 + 成员体 + 台词纯净 + 段数字数） | `GroupPromptContractText.checklist(mode, settings)`（**去重版**：字段定义改为指向 system 协议的一句话；成员体/台词纯净/段数字数原文保留） | M1-D-A 去重 |
| 5 | 临时群 sanitize | 对整个 `rawSystemPrompt` 做一次 `TempGroupDirectorFrame.sanitize` | 对每个 values 分块先 `sanitize` 再组装（等价：替换均为精确长句，不跨段边界；且临时群 `foundation` 已用 TempGroupDirectorFrame 变体，sanitize 只兜底模板/行为模块里的硬约束） | 保持等价，同时让 report 的 hash/字符数与最终 system 一致 |
| 6 | 其余各段（app.foundation / behavior.base / scene.mode / persona.identity / scene.temp_group / voice.plf） | — | 与 Legacy **逐字节相同**（相同变量/字符串，仅连接方式由 list join 变成 Segment 按 priority join，顺序与 `"\n\n"` 一致） | — |
| 7 | `narrationProtocol` online | ""（过滤） | output.narration 不在候选（mode 过滤）→ 文本无【旁白硬规则】 | 等价 |
| 8 | protocol 文本里的数字（段数/字数） | 经 `PromptRender.applyTemplate(grpReplacements)` 渲染占位符 | `GroupPromptContractText.unified(mode, settings)` 直接读 settings | 值一致（settings 同一份） |

**非预期差异**：无（对照测试全部通过）。

## 三、消息结构对照（Legacy vs V2，同一份 `GroupPromptBuildRequest`）

V2 只替换：
- 第 0 条 `system` 的 content（按 §二）。
- 最后一条 `user`（【本轮输出检查清单】）的 content → `GroupPromptContractText.checklist`。

其余全部**逐字节相同**（测试 `messagesStructureIsIdenticalAcrossEnginesForAllModesAndAuto` 对 online/offline/director × isAuto=false/true 六种组合断言）：
- `messages.size` 相同、`role` 序列相同。
- 中间消息（1 until size-1）content 逐字节相同：历史 `AiMessage(user/assistant)`（`GroupReplyParser.recentGroupRounds` + 3 条 system 事件 + `formatGroupHistoryForPrompt`）、`GroupRuntimeContext` runtime user 消息、`【本轮互动变化】`、本轮用户输入（`【用户本轮消息】`/`【导演指令】`/临时群 `userTurnLabel`/`【本轮续聊任务】`）。
- 尾部 checklist 位置相同（最后一条，前一条为 user 输入）。
- 参数传递与模型调用未变（`GroupPromptBuildResult` 字段完全一致：session/activeMembers/groupTurnState/groupPlotSummary/pendingModeTransition/remainingHistoryCount）。
- 历史裁剪（`trimPromptHistory`）、`requireNoUnresolvedTemplateTokens` 调用、模板渲染输入（`grpReplacements`、`isCustomTemplate`、`templateMode`）全部相同且发生在分支之前。

## 四、四种模式 / auto / 临时群 对照

| 场景 | Legacy | V2 | 测试 |
|---|---|---|---|
| online | narration=""（无旁白块） | output.narration 不在候选 → system 无【旁白硬规则】；协议为 online 变体 | `onlineOfflineDirectorAutoNarrationRulesInV2` |
| offline | 有旁白硬规则 | 有 `output.narration` → 有【旁白硬规则】 | 同上 |
| director | 有旁白硬规则 + 【导演群聊旁白约束】1 次 | 有【旁白硬规则】；【导演群聊旁白约束】1 次（由 unified 携带） | 同上 |
| auto（isAuto=true） | `mode` 仍是真实模式（`settings.getGroupMode(groupId)`），只有 `templateMode="auto"` 选 `TAG_GROUP_AUTO`；用户输入为 `【本轮续聊任务】`（autoSpeak）或 auto 占位文本 | 同（`mode` 用于所有段/条件，`templateMode` 仅用于模板；`persona.identity` 的 values 来自已渲染的 `renderedTemplate`） | `messagesStructureIsIdenticalAcrossEnginesForAllModesAndAuto`、`onlineOfflineDirectorAutoNarrationRulesInV2` |
| 普通群 | 无 temp 段 | `scene.temp_group` `condition_false` 跳过 | `enablingV2UsesGroupPromptSegmentsAndProducesReport` |
| 临时群（tmpgroup_） | tempGroupPrivateContext + PRESENCE_BLOCK 在模板后协议前 | `scene.temp_group` included，位置在 persona.identity 之后、output.contract 之前；PRESENCE_BLOCK 只 1 次；`foundation` 用 `TempGroupDirectorFrame.foundation()`；消息结构一致 | `tempGroupSegmentsInsertedOnceInOrder` |
| 临时导演群 | 同上 + 导演约束 1 次 + sanitize | 同上（PRESENCE 1 次、导演约束 1 次、sanitize 后无硬句子） | `tempDirectorGroupKeepsPresenceAndDirConstraintOnce` |

## 五、自定义模板 / 自定义 protocol 模块

- `prompt_group_<templateMode>` 的 `_custom`、`_version`、原文：**未被 V2 覆盖/重置**（测试 `customTemplatePreservedAndUsedByBothEngines`：两引擎都渲染出自定义模板、无残留 `{{`；`isPromptTemplateCustom` 仍 true、`getPromptTemplate` 原文不变）。
- 自定义模板输入同一份：`rawTemplate`/`isCustomTemplate`/`grpTpl`/`promptLayers` 在分支前计算，两引擎共用。
- `prompt_protocol_group_<templateMode>` 自定义模块（`_custom=true`）：Legacy 用「用户自定义表达补充 + 旧 10 字段长协议」；V2 用「用户自定义表达补充 + unified（统一 10 字段）」，且全文“必须先依次输出”只 1 次。
- 未解析占位符检查 `PromptRender.requireNoUnresolvedTemplateTokens(promptLayers.system, "group/$templateMode")` 仍在分支前执行（V2 同样受保护）。

## 六、上下文注入对照（Memory V2 / Knowledge / 关系 / 成员私聊 / 摘要 / PLF）

- 可选上下文读取（`GroupOptionalContext` 固定顺序、`optional()` 超时/失败/预算规则）、`groupInjection`、`grpReplacements`、`unifiedGroupMemory`（Memory V2 + 公开记忆 + 关系网合并）、知识库绑定/召回、`memberProfiles`、`groupContinuityBlock`（含上轮成员情绪）全部在分支前完成，两引擎共用。
- `richContextInjectedEquallyByBothEngines`：8 个 UNIQUE 标记在 Legacy 与 V2 完整消息文本中出现次数相同（不重复注入）；V2 报告中 relationship/memory/knowledge/user.profile 段 `skip=empty`（内容由 Legacy 模板占位符携带）；PLF 在两引擎 system 均出现（`voice.plf` 段，Legacy 同一 `plfSuffix`）。
- 成员关系（`RELATIONSHIP`）、成员私聊背景（`MEMBER_PRIVATE`）需 `setMemoryInjectionAllowed("group_chat", …)` 开启（测试按 Legacy 语义开启）。

## 七、Token / 字符预算差异

- V2 在真实群聊链路生成 `PromptAssemblyReport`（`lastAssemblyReport` + `onAssemblyReport`；默认 no-op；`type=group`、`mode=<实际模式>`）：
  - 可追踪：Segment ID、included/skip、source（builtin）、skipReason（empty / condition_false / missing_dependency / budget_exceeded）、trimmedChars、totalChars、totalEstimatedTokens（**估算**，`token-counting=estimated`，ASCII 1/非 ASCII 2 ×1.2）、contentHash（FNV-1a 64）、budget warnings。
  - 报告不含正文/聊天历史/用户隐私/角色记忆/密钥（测试 `assemblyReportLeaksNoPrivateContent` 逐项断言：不含用户消息、成员名、各 UNIQUE 上下文、系统规则正文、群名、PLF 块、人设字样；只含段 id/计数/skip 原因/hash）。
- 预算：V2 组装当前不传 `PromptBudget`（等价不限）；既有 `trimPromptHistory`（`automaticContextWindow=false` 时）在消息层面两引擎完全相同。群聊 `outputReserveTokens`（4000/2000）、`GroupOutputBudget`（5000 tokens）不变。
- 字符量：V2 system 因协议去重一般比 Legacy 略短（字段定义只一份）；报告 `totalChars` 与最终 system 长度一致（临时群因按段 sanitize，hash/字符数与最终 system 完全一致）。

## 八、数据库 / 备份 / 静态兼容性

- 未改任何 `.sq`/`.sqm`、无 migration（schema 仍 35）、未改备份/恢复/快照代码、`prompt_engine_v2_enabled` 默认 false。
- 静态兼容性检查结论：群聊 Prompt 组装改动仅运行时字符串；0.6.0 数据/备份格式零变化。
- **未执行**实机覆盖安装 / 备份恢复验证；不将静态检查表述为实机恢复测试通过。

## 九、失败与未覆盖项目

- 既有 7 条基线失败保持不变（`GroupPromptSnapshotTest` ×2 群聊快照漂移、`TempGroupPromptTest` ×2 临时群关系等级、`MemoryParsePromotionTest` ×3）——未修改/未跳过任何 Golden Snapshot 或既有预期。
- 未覆盖（本阶段有意不做）：
  - 群聊回合状态 7 字段改由 `OutputContractParser.parseGroup` 解析（M1-D-D 候选；`GroupReplyParser` 仍负责全部群聊解析，成员体与回合状态解析未合并）。
  - `relationship.context`/`memory.context`/`knowledge.context`/`user.profile` 从模板占位符拆出到独立 Segment（仍走模板；拆出属后续里程碑）。
  - 群聊 V2 的 `PromptBudget` 传参 / 按段 maxChars（引擎已支持，M1-D-C 不启用预算上限）。
  - 实机验证 / 发布。
- 回滚：`prompt_engine_v2_enabled=false`（默认）→ 走 Legacy（`switchingFlagBackToLegacyRestoresByteIdenticalOutput` 证明逐字节一致）；代码回滚 = `git revert` 本 commit。
