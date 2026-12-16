# M1-D-B 群聊 Prompt Segment 注册表设计

- 阶段：M1-D-B（仅新增 `GroupPromptSegments` 注册表 + 测试 + 文档；**未接入** `DefaultGroupPromptAssembler`，`prompt_engine_v2_enabled` 仍默认 false）。
- 文件：`shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/prompt/engine/GroupPromptSegments.kt`
- 复用：M1-B 的 `PromptSegmentSpec` / `PromptRegistry` / `PromptAssemblyContext` / `PromptSegmentCondition` / `PromptCategory`；M1-D-A 的 `GroupPromptContractText`；未新建 Registry/Assembler，未改 Engine 预算策略。

## 一、注册表（13 段，按 priority 升序）

| # | Segment id | category | priority | type | modes | required | dependsOn | 默认 provider | 来源（Legacy） |
|---|---|---|---|---|---|---|---|---|---|
| 1 | app.foundation | FOUNDATION | 10 | group | 全部 | ✅ | — | ctx.values[id] | `GroupPromptTexts.safetyBoundary()` |
| 2 | behavior.base | BEHAVIOR | 15 | group | 全部 | | — | ctx.values[id] | `promptSource.behaviorModule(mode)`（自定义 `prompt_behavior_group_<mode>` / `PromptModuleDefaults.groupBehavior`） |
| 3 | scene.mode | SCENE | 20 | group | 全部 | | — | ctx.values[id] | `GroupPromptTexts.foundation(mode)` + `modeHistoryBoundary(mode)`（临时群：`TempGroupDirectorFrame.foundation()` + `modeHistoryBoundary("offline")`） |
| 4 | persona.identity | PERSONA | 25 | group | 全部 | ✅ | — | ctx.values[id] | `renderedTemplate`（群聊模板 system 层，含 `MEMBER_PROFILES`/群名/群规则/用户资料等占位符渲染结果） |
| 5 | scene.temp_group | SCENE | 28 | group | 全部 | | — | ctx.values[id] | `tempGroupPrivateContext` + `TempGroupDirectorFrame.PRESENCE_BLOCK`（仅 `tmpgroup_`） |
| 6 | relationship.context | RELATIONSHIP | 50 | group | 全部 | | — | ctx.values[id] | `RELATION_HINTS`/`GROUP_RELATION_HINTS`（Legacy 经模板占位符注入） |
| 7 | memory.context | MEMORY | 60 | group | 全部 | | — | ctx.values[id] | `MEMORY_V2_CONTEXT`/`SHARED_MEMORIES`/`MEMORY_ANCHORS`（Legacy 经模板占位符注入） |
| 8 | knowledge.context | KNOWLEDGE | 70 | group | 全部 | | — | ctx.values[id] | `__KNOWLEDGE_BASE_CONTEXT`（Legacy 经模板占位符注入） |
| 9 | user.profile | USER | 75 | group | 全部 | | — | ctx.values[id] | `USER_NAME`/`USER_GENDER`/`USER_BIO`（Legacy 经模板占位符注入） |
| 10 | voice.plf | VOICE | 80 | group | 全部 | | — | ctx.values[id] | `plf.systemSuffix(PlfSurface.GROUP)` |
| 11 | output.contract | OUTPUT | 90 | group | 全部 | ✅ | — | ctx.values[id] | `GroupPromptContractText.unified(mode, settings)`（回合状态 7 字段唯一字段定义） |
| 12 | output.narration | OUTPUT | 92 | group | offline / director | | — | ctx.values[id] | `PromptModuleDefaults.narrationProtocol(mode)`（online 返回空且不在候选；导演群聊约束已在 unified 内，不在此重复） |
| 13 | output.checklist | OUTPUT | 95 | group | 全部 | | `output.contract` | ctx.values[id] | `GroupPromptContractText.checklist(mode, settings)`（去重版：不复述字段定义） |

辅助常量/函数：
- `TEMPLATE_MODE_AUTO = "auto"`、`templateMode(mode, isAuto)` —— Legacy 的 `templateMode` 语义（只决定模板选择，不是 Segment 的 mode）。
- `FLAG_IS_TEMP_GROUP = "isTempGroup"` —— `PromptAssemblyContext.flags` 的键；`scene.temp_group.condition = { ctx -> ctx.flag(FLAG_IS_TEMP_GROUP) }`（不新增运行时状态系统）。
- `registry(includeChecklist: Boolean = true)` —— 默认读 `ctx.values[段 id]`；M1-D-C 组装 system 时传 `false`。
- `SYSTEM_SEGMENT_IDS`（12 个，不含 output.checklist）、`REQUIRED_SEGMENT_IDS`（= app.foundation / persona.identity / output.contract）。
- `LEGACY_BLOCK_TO_SEGMENT` —— Legacy → Segment 映射自检表（null = 有意不迁移），测试与文档共用。

与候选表的差异（已核对真实 Legacy 来源后调整，均在同语义下）：
- `scene.mode` 用 priority **20**（群聊回复原则+历史边界在 Legacy 中位于模板之前），`persona.identity` 用 **25**（模板 system 层，承载成员名册/身份资料）——与候选表 20/30 对调，只为保持 V2 拼接顺序与 Legacy 完全一致；ID 与语义未变。
- 候选表 `scene.continuity` **不注册**（见 §二）。
- 新增 `scene.temp_group`（候选表没有，但 Legacy 有临时群专属块，需要条件段）。

## 二、Legacy 群聊 Prompt 内容 → Segment 完整对照表

### A. 迁移为 system Segment

| Legacy 原始函数/变量 | 原始注入位置 | Segment ID | 必需 | 可为空 | 适用模式 | 条件/依赖 | 保留原文 |
|---|---|---|---|---|---|---|---|
| `GroupPromptTexts.safetyBoundary()` | system 首段（L503） | app.foundation | ✅ | 否 | 全 | — | 原文（M1-D-C 由 values 传入） |
| `promptSource.behaviorModule(mode)` | system 第 2 段 | behavior.base | 否 | 可为空（自定义模块为空时） | 全 | — | 原文 |
| `GroupPromptTexts.foundation(mode)` + `modeHistoryBoundary(mode)`（临时群变体） | system（L497/L504） | scene.mode | 否 | historyBoundary online 为空 | 全（online 无 history） | — | 原文 |
| `renderedTemplate`（`promptLayers.system`） | system（L494） | persona.identity | ✅ | 否 | 全（templateMode=auto 时内容来自 `TAG_GROUP_AUTO`） | — | 原文 |
| `tempGroupPrivateContext` + `TempGroupDirectorFrame.PRESENCE_BLOCK` | system（L533/L535） | scene.temp_group | 否 | 非临时群恒空 | 全 | condition `flags["isTempGroup"]` | 原文 |
| `RELATION_HINTS`/`GROUP_RELATION_HINTS` | 模板占位符（Legacy） | relationship.context | 否 | 可为空（无关系→「无」） | 全 | — | 原文（M1-D-C 暂由模板携带，不填该段） |
| `MEMORY_V2_CONTEXT`/`SHARED_MEMORIES`/`MEMORY_ANCHORS` | 模板占位符 | memory.context | 否 | 可空 | 全 | — | 同上 |
| `__KNOWLEDGE_BASE_CONTEXT` | 模板占位符 | knowledge.context | 否 | 可空 | 全 | — | 同上 |
| `USER_NAME`/`USER_GENDER`/`USER_BIO` | 模板占位符 | user.profile | 否 | 否（有默认「未知/无」） | 全 | — | 同上 |
| `plf.systemSuffix(PlfPromptRequest(surface=GROUP,…))` | system 尾（L540–555） | voice.plf | 否 | 可空（PLF 关闭） | 全 | — | 原文（由端口决定） |
| `groupProtocol`：`promptSource.customModuleOrNull("protocol", templateMode)` + `PromptModuleDefaults.outputProtocol("group", mode)`（L505–511） | system（L536） | output.contract | ✅ | 否 | 全 | — | **V2 用 `GroupPromptContractText.unified`**（M1-D-A 统一文本；字段定义来自 `OutputContract.GROUP`） |
| `PromptModuleDefaults.narrationProtocol(mode)` +（director）【导演群聊旁白约束】（L514–528） | system（L537） | output.narration | 否 | online 为空 | offline / director | modes={offline,director} | narration 原文；**导演约束改由 output.contract（unified）携带**，不重复 |
| `GroupPromptTexts.outputChecklist(...)`（L651，`AiMessage("user")` 尾条） | 尾部 user 消息 | output.checklist | 否 | 否 | 全 | dependsOn `output.contract` | **V2 用 `GroupPromptContractText.checklist`（去重版）**；集成方式见 §三 |

### B. 有意不迁移（保留在原有链路）

| Legacy 内容 | 原位置 | 为何不迁移为 system Segment |
|---|---|---|
| `groupContinuityBlock`（含【已验证的群聊连续性状态】+【上轮成员情绪】） | runtime 上下文 user 消息（`GroupRuntimeContext.build(continuity=…)`，L609–619） | 每轮变化的动态资料；Legacy 放在 user 消息，不能放进可缓存的 system 前缀；且 `PromptAssemblyContext.values` 不能表达“放进 user 消息”的位置 |
| `scene.continuity`（候选表提出的段） | — | 同上：Legacy 无 system 级连续性段；强行注册会造出与 runtime 重复的来源 |
| 历史消息（`recentGroupRounds` + 3 条 system 事件 → `formatGroupHistoryForPrompt`） | AiMessage(user/assistant)（L566–596） | 结构化消息序列，不是 system 文本 |
| `GroupRuntimeContext` runtime 上下文（别名去重后的时间/用户/记忆/连续性块） | AiMessage("user")（L609–650） | 同上；动态、每轮变化 |
| 本轮用户消息（`【用户本轮消息】`/`【导演指令】`/`【本轮续聊任务】`/`TempGroupDirectorFrame.userTurnLabel`/`userMessage`） | AiMessage("user")（L620–650） | 用户输入通道，不能混进 system |
| `【本轮互动变化】`（pendingModeTransition） | 同上 | 同上 |
| 成员权限守卫（`GroupAllMutedException` / `GroupMembersUnresolvedException` / 全员禁言系统消息） | 业务代码（L292–295） | 确定性业务逻辑，不是 Prompt 条件（任务要求不改权限校验） |
| `GroupOutputBudget.groupMaxOutputTokens(provider)` | 请求参数（GroupOutputBudget.kt） | 模型请求参数，不是 Prompt 文本 |
| `GroupPromptTexts.contentRetryRequirement(mode)` | 内容重试时追加到 system（重试路径） | 重试分支的确定性追加，不是装配期段；保留原链路 |
| 手动裁剪 `trimPromptHistory`（`automaticContextWindow=false`） | 组装尾 | 确定性逻辑，保留原链路（M1-D-C 不改） |

## 三、`output.checklist` 的集成注意（给 M1-D-C）

- Legacy 里 checklist 是 **最后一条 `AiMessage("user")`**，不是 system 段。因此 `GroupPromptSegments.registry(includeChecklist = false)` 用于组装 system（12 段，`SYSTEM_SEGMENT_IDS`）；`output.checklist` 段的定义/文案（`GroupPromptContractText.checklist`）保留在注册表中（默认 registry 与测试用 `SYSTEM_SEGMENT_IDS` 区分），M1-D-C 可单独把 `GroupPromptContractText.checklist(mode, settings)` 作为尾部 user 消息追加。
- 依赖：`output.checklist.dependsOn = ["output.contract"]` —— checklist 的指针句指向 system 的【群聊回复格式】；契约缺席时 checklist 以 `missing_dependency:output.contract` 跳过。其余段没有依赖（无意义依赖不建）。

## 四、required 与预算保护（不改 Engine）

- `REQUIRED_SEGMENT_IDS = [app.foundation, persona.identity, output.contract]` —— 安全边界、成员身份/角色资料（模板层）、群聊回合状态契约。
- M1-B `PromptAssembler` 既有规则：预算超限时按 priority 从低到高整段丢弃**可选段**（`skipReason=budget_exceeded`），required 段永不被丢弃、永不被 maxChars 截断；仅核心也放不下时 `warning core_budget_exceeded`、核心内容原样保留（测试 `requiredSegmentsAreProtectedFromBudgetTrimming`）。
- 未发现需要修改 M1-B 预算策略的问题。

## 五、无虚构内容来源

- 所有段的默认 provider = `ctx.value(段 id)`；空上下文下每段都返回 `""`（测试 `noFabricatedContentSources`）。没有任何硬编码 fallback 文本、没有虚构数据来源。
- relationship/memory/knowledge/user.profile 在 Legacy 中经模板占位符注入（属真实来源）；M1-D-C 初期不从 values 提供 → 这 4 段 `skip=empty`（不会与模板重复）。若后续从模板拆出，可逐段启用。

## 六、模式语义（online/offline/director/auto）

- online：`candidates("group","online")` 不含 `output.narration`（online 模式不得意外注入旁白规则）；协议文本为 online 变体（无旁白规则、无导演约束）。
- offline / director：含 narration；director 的【导演群聊旁白约束】由 `output.contract`（`GroupPromptContractText.unified("director")`）携带，全组文本中只出现一次。
- auto：Legacy 中 auto 轮次的 `mode` 仍是真实模式（`settings.getGroupMode(groupId)`，`GroupChatEngine.kt` L1230），只有模板 `templateMode="auto"`。注册表不把 "auto" 当作 online/offline：`GroupPromptSegments.templateMode(mode, isAuto)` 表达该语义；直接把 `"auto"` 传给 `candidates` 不会被当作 offline（narration 被过滤）。M1-D-C 应按真实 mode 组装、按 `templateMode` 取 `persona.identity` 的模板内容。

## 七、测试

新增 `shared/src/commonTest/.../prompt/engine/GroupPromptSegmentsTest.kt`（13 条）：
1. `defaultRegistryBuildsSuccessfullyWithUniqueIds`（13 段、id 唯一、不注册 scene.continuity、全部 type=group）
2. `orderIsStableAndSortedByPriority`（等于预期顺序、priority 升序、重复调用稳定）
3. `fourModesFilterNarrationCorrectly`（online 无 narration / offline·director 有；offline 与 director 集合一致）
4. `autoTemplateModeDoesNotChangeSegmentMode`
5. `tempGroupSegmentFollowsIsTempGroupFlag`（condition_false / 含 content / 位于模板与契约之间）
6. `outputContractSegmentCarriesGroupPromptContractText`（内容 === unified；文本含【群聊回复格式】+ 字段顺序链；映射表指向 output.contract）
7. `outputChecklistDoesNotRedefineRoundStateFields`（无“必须先依次输出”、无 7 个字段标签；整段文本字段顺序定义只 1 次）
8. `directorNarrationConstraintOnlyInDirectorMode`（director 文本出现 1 次；narrationProtocol 本身不含；online/offline 不含）
9. `requiredSegmentsAreProtectedFromBudgetTrimming`（required 3 段；小块预算丢可选段不丢 required；极小预算 → core_budget_exceeded 且核心不截断）
10. `noFabricatedContentSources`
11. `dependencyOnlyWhereRealAndChecklistDependsOnContract`
12. `legacyMappingCoversAllSegmentsAndDeclaresNonMigrated`
13. `systemRegistryExcludesChecklistTailSegment`

## 八、回滚

- 本阶段纯新增文件（`GroupPromptSegments.kt` + 测试 + 本设计文档）；无生产调用方 → 回滚 = 删除文件。
- `prompt_engine_v2_enabled` 仍默认 false；`DefaultGroupPromptAssembler` 未改；DB/迁移未动（schema 35）。
