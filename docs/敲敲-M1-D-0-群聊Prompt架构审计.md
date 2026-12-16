# 敲敲 M1-D-0：群聊 Prompt 架构审计

- 审计性质：**只读**（未改任何 Kotlin/Swift 源码、测试、数据库、Prompt 文本或用户模板）。
- 基线：`main`，HEAD `bb9dfca`（M1-C）；M1-A=`4cc8301`、M1-B=`cbe5501`、M1-C=`bb9dfca`；工作区干净（仅未入库 `artifacts/prod-backup-20261215/`）。
- 审计目标：在正式迁移群聊 Prompt 之前，摸清 0.6.0 群聊 Prompt 生产链路，确定与 M1-A / M1-B / M1-C 新架构的适配方式。

---

## 1. 完整调用链（真实文件 / 函数）

### 1.1 入口到组装

| 步骤 | 文件 | 函数 / 行 | 说明 |
|---|---|---|---|
| ① 用户发群消息 | `domain/chat/group/GroupChatEngine.kt` | `sendGroupMessage(...)`（L150） | 落库 → `runTurn(...)` |
| ② 自动群聊轮次 | `GroupChatEngine.kt` | `refreshAutoGroupChats()` / `setAutoGroupChatEnabled()`（L1122/L1148）→ `runTurn(isAuto=true)` | 与用户消息共用链路 |
| ③ 回合编排 | `GroupChatEngine.kt` | `runTurn(...)`（L214）→ `executeGroupTurn(...)`（L336）→ `prepareGroupTurn(...)`（L439） | 合并批次、建 `requestText`/`userMessage`、超时预算 |
| ④ **Prompt 组装调用点** | `GroupChatEngine.kt` L540–556 | `assembler.assemble(GroupPromptBuildRequest(groupId, groupName, mode, isAuto, autoSpeak, requestText, originalUserText, userMessage, batchIds, retryMessageId, sourceMessageId, userMessageAlreadyStored, turnElapsedMs))` | 接口 `GroupPromptAssembler.assemble`（`GroupPromptAssembler.kt` L58） |

### 1.2 组装器内部（`DefaultGroupPromptAssembler.assemble`，`GroupPromptAssembler.kt` L266–671）

1. **required 阶段**：`store.getSession(groupId)`（L274）→ 成员解析 `session.members` + `contextSource.inMemoryOperators()` / `extras.allOperators()`（L276–288）→ `activeMembers`（去 muted）→ 权限守卫（`GroupMembersUnresolvedException` / `GroupAllMutedException`，L292–295）→ `settings.getGroupTurnState(groupId)` / `getGroupPlotSummary(groupId)`（L297–303）→ `promptSource.userProfile()`（L305）。
2. **可选上下文（固定顺序）**：`GroupOptionalContext` 定义于 `GroupChatProtocols.kt` L198–205：`RELATIONSHIP → MEMBER_PRIVATE → GROUP_MEMORY → PUBLIC_MEMORY → RECENT_SOCIAL → KNOWLEDGE_BINDINGS → KNOWLEDGE_RECALL`（由 `contextSource.optionalBlock(...)` 提供；`settings.isMemoryInjectionAllowed("group_chat", …)` 门控，L311–386；超时/失败/预算不足一律跳过 `optional()` / `optionalSummary()` L220–264）。
3. **模板与替换表**：`promptSource.template(templateMode)`（未自定义时 `PromptRender.stripLegacyChatJsonInstructions(rawTemplate)`，L391–393）→ `grpReplacements`（L399–447，**约 45 个占位符**）→ `PromptRender.buildCachePromptLayers(grpTpl, grpReplacements, keysPort.runtimeKeys(templateMode))`（L448）→ `PromptRender.requireNoUnresolvedTemplateTokens(promptLayers.system, "group/$templateMode")`（L449）→ `PromptRender.buildNaturalRuntimeContext("group", grpReplacements)`（L450）。
4. **连续性块**：`groupContinuityBlock`（L464–476，含【已验证的群聊连续性状态】+【上轮成员情绪】，后者由 `GroupEmotionRules.promptEmotions` + `GroupReplyParser.trackedEmotionsFromHistory` 生成）。
5. **临时群**：`isTempGroup = TempGroupIds.isTempGroup(groupId)`（`tmpgroup_` 前缀，L271）；`tempGroupPrivateContextBuilder.build(...)`（`TempGroupChatSupport.kt`，L480–491）；`TempGroupDirectorFrame.foundation()/PRESENCE_BLOCK/sanitize()/userTurnLabel()`。
6. **system 拼接**（L493–563）：
   `finalSystemPrompt`（L503）= `GroupPromptTexts.safetyBoundary()` + `\n\n` + `promptSource.behaviorModule(mode)` + `\n\n` + `foundationText`（`GroupPromptTexts.foundation(mode)`；临时群走 `TempGroupDirectorFrame.foundation()`）+ `historyBoundaryText`（`GroupPromptTexts.modeHistoryBoundary(mode)`）+ `\n\n` + `renderedTemplate`
   然后 `rawSystemPrompt`（L530–557）= `finalSystemPrompt` +（临时群 private context、PRESENCE_BLOCK）+ `groupProtocol` + `narrationProtocol` + `LanguageModeRule.TEXT` + `plf.systemSuffix(PlfPromptRequest(surface=PlfSurface.GROUP, operatorId=activeMembers.first().id, …))`，以 `"\n\n"` 连接并过滤空串；临时群再经 `TempGroupDirectorFrame.sanitize`。
   - `groupProtocol`（L505–511）：`customGroupProtocol`（自定义 protocol 模块）存在 → `【用户自定义表达补充】\n<custom>\n\n【应用固定输出协议，必须优先遵守】\n<requiredGroupProtocol>`；否则仅 `requiredGroupProtocol = PromptRender.applyTemplate(PromptModuleDefaults.outputProtocol("group", mode), grpReplacements)`。
   - `narrationProtocol`（L514–528）= `PromptModuleDefaults.narrationProtocol(mode)` +（`mode=="director"` 时）【导演群聊旁白约束】长块。
7. **历史**：`promptSource.historyMessages()`（= `settings.historyMessages`，L566）→ `allHistory = GroupReplyParser.recentGroupRounds(currentConversation.filter{…}, historyLimit)` + 最近 3 条 `system` 事件（L568–581）→ 剔除 batch/retry/source 与重复末条 → `apiMessages = [AiMessage("system", systemWithCustomProtocol)]` + 每条 `GroupReplyParser.formatGroupHistoryForPrompt(msg, activeNames, directorMode)`（L586–596）→ `trimPromptHistory`（仅 `automaticContextWindow=false` 时，L598–602）。
8. **runtime 上下文**：`GroupRuntimeContext(keysPort.runtimeKeys(templateMode)).build(...)`（L609–619，`GroupRuntimeContext.kt` L13；别名族去重）。
9. **追加消息**（L620–661）：非 auto → `AiMessage("user", 可能含 【本轮互动变化】 + runtimeContext)`（有内容才加）+ 本轮 user 消息（`【本轮续聊任务】` / `临时群 userTurnLabel` / `【导演指令】\n导演：…` / `【用户本轮消息】\n用户：…`）；auto → runtimeContext 或 transition；**最后一条固定是 `GroupPromptTexts.outputChecklist(...)`**（`【本轮输出检查清单】`，L651，含段数/字数设置值）。
10. 返回 `GroupPromptBuildResult(apiMessages, session, activeMembers, groupTurnState, groupPlotSummary, pendingModeTransition, remainingHistoryCount)`（L662）。

### 1.3 组装后的生成与解析

| 步骤 | 文件 | 位置 | 说明 |
|---|---|---|---|
| 请求生成 | `GroupChatEngine.kt` | `requestGroupReply(...)`（L561） | 复制 `prompt.apiMessages`；内容重试/上下文降级；`GroupOutputBudget.groupMaxOutputTokens(provider)` 设输出上限（`GroupOutputBudget.kt`，5000 tokens；zhipu/minimax/siliconflow/custom 返回 null）|
| **解析** | `GroupReplyParser.kt` | `parseGroupReply(rawBase, activeMembers, groupName, mode)`（L298；在 `GroupChatEngine.kt` L601/L612 调用） | 解析【群聊回合状态】字段、`【发言人: 标识】` 分段、`【心情】`（`enrichGroupSpeakerIds` L644）、三级降级 |
| 错误分类 | `GroupReplyParser.kt` | `classifyGroupError`（engine L313/L422） | |
| 落库 | `GroupChatEngine.kt` | `persistGroupReply`（L624）+ `GroupReplyParser.encodeStoredResults` | 历史/情绪追踪 `trackedEmotionsFromHistory`（L661） |

### 1.4 相关默认文本/模块资产

| 资产 | 位置 | 内容 |
|---|---|---|
| `GroupPromptTexts` | `GroupPromptAssembler.kt` L66–155 | `safetyBoundary()`、`foundation(mode)`（三模式【群聊回复原则】）、`modeHistoryBoundary(mode)`、`modeFormat(mode)`、`observingText(mode)`、`outputChecklist(...)`、`contentRetryRequirement(mode)`、`TEMP_GROUP_PRIVATE_CONTEXT` |
| 群聊模板 | `PromptTemplates.kt` | `get("group", mode)`：`TAG_GROUP_ONLINE`(L82) / `TAG_GROUP_OFFLINE`(L96) / `TAG_GROUP_DIRECTOR`(L110) / `TAG_GROUP_AUTO`(L133)（`templateMode = if (isAuto) "auto" else mode`，L390） |
| 群聊 behavior | `PromptModuleDefaults.groupBehavior(mode)`（L106） | 经 `promptSource.behaviorModule(mode)`（`SettingsGroupPromptSource` 在 `GroupChatProtocols.kt` L289） |
| 群聊输出协议 | `PromptModuleDefaults.groupOutputProtocol(mode)`（`PromptModuleDefaults.kt` L299 起；经 `outputProtocol("group", mode)` L218） | 群聊回合状态 7 标签 + 成员 `【发言人: 标识】`/`【心情】` + 段数规则 + 示例 |
| 群聊 runtime 占位符 | `PromptModuleDefaults.runtime("group", mode)`（L351） | 与 `PromptPlaceholderRegistry.runtimeKeys("group", templateMode)` 配套 |
| 渲染/替换 | `prompt/PromptRender.kt` | `buildCachePromptLayers`、`buildNaturalRuntimeContext`、`applyTemplate`、`stripLegacyChatJsonInstructions`、`requireNoUnresolvedTemplateTokens` |
| 占位符登记 | `prompt/PromptPlaceholderRegistry.kt` | `runtimeKeys("group", templateMode)` |
| 源适配 | `GroupChatProtocols.kt` `SettingsGroupPromptSource`（L274）、`GroupContextSource`（L212）、`GroupChatExtras`（L345）、`GroupPromptKeysPort`（`GroupRuntimeContext.kt` L107） | |
| 临时群 | `TempGroupChatSupport.kt` | `TempGroupIds`、`TempGroupPromptTexts`、`TempGroupDirectorFrame`、`TempGroupPrivateContextBuilder` |

---

## 2. 群聊 Prompt 内容清单

| # | 内容 | 实际来源 / 注入位置 | 必需？ | 可能为空？ |
|---|---|---|---|---|
| 1 | 应用保护规则 | `GroupPromptTexts.safetyBoundary()`（4 条，含「不得替用户发言 / 程序仍会过滤名单外成员」）→ system 第一段（L503） | 必需 | 否 |
| 2 | 群聊行为层 | `promptSource.behaviorModule(mode)` → `PromptModuleDefaults.groupBehavior(mode)` 或自定义模块 `prompt_behavior_group_<mode>` → system（L503） | 必需 | 理论上自定义为空串时变空 |
| 3 | 群聊身份与场景规则（回复原则） | `GroupPromptTexts.foundation(mode)`（online/offline/director 三份；临时群用 `TempGroupDirectorFrame.foundation()`）→ system（L497/L504） | 必需 | 否 |
| 4 | 历史边界 | `GroupPromptTexts.modeHistoryBoundary(mode)`（online 空；offline/director 各一句）→ 接在 foundation 后（L504） | offline/director 需要 | online 为空 |
| 5 | 群聊模板（成员名单/资料/规则/群名/时间等由占位符注入） | `promptSource.template(templateMode)` → `PromptTemplates.TAG_GROUP_*`（online/offline/director/auto），含 `{{MEMBER_PROFILES}}`/`{{GROUP_RULES}}`/`{{GROUP_NAME}}`/`{{CURRENT_TIME}}` 等 → `renderedTemplate`（L494） | 必需 | 否 |
| 6 | 群成员列表及角色身份 | `MEMBER_PROFILES` = `memberProfiles`（L369–375：名字/性别/头衔/发言标识=operator.id/人设 `groupPrompt→privatePrompt→description`）；`MEMBER_NAMES`；按 id 排序 | 必需 | activeMembers 非空（守卫保证） |
| 7 | 多角色发言规则 | `PromptModuleDefaults.groupOutputProtocol(mode)` 内（`【发言人: 标识】`体、每人至少一段、发言标识照抄、成员间差异、`【心情】`） | 必需 | 否 |
| 8 | 群聊行为规则（群约定） | `{{GROUP_RULES}}` ← `session.rules.ifBlank{"无"}`（L409） | 否 | 可空→「无」 |
| 9 | 群成员关系上下文 | `RELATIONSHIP` 可选块 → `{{GROUP_RELATION_HINTS}}`/`{{RELATION_HINTS}}`/`GROUP_INJECTION`；`{{USER_RELATION}}` 固定句「群聊成员对用户的关系以各自人设与关系提示为准。」 | 否 | 可空→「无」 |
| 10 | 群成员私聊背景（被提起成员） | `MEMBER_PRIVATE` 可选块（仅 `recalledMembers`，≤2 人）→ `{{MEMBER_PRIVATE_CONTEXT}}` | 否 | 可空→「无」 |
| 11 | 群聊历史消息 | `GroupReplyParser.recentGroupRounds` + 最近 3 条 system 事件 → `formatGroupHistoryForPrompt`（按 member 名字/稳定 id/directorMode）→ `AiMessage(user/assistant)` | 必需 | 首轮可为空 |
| 12 | 群滚动摘要 | `extras.shortTermSummary(groupId)` → `{{GROUP_SUMMARY}}`/`{{SHORT_TERM_SUMMARY}}`/`{{GROUP_CONTEXT}}` | 否 | 可空 |
| 13 | 每日摘要 | `extras.latestDailySummary(groupId)` → `{{DAILY_SUMMARY}}` | 否 | 可空→「无」 |
| 14 | Memory V2（群聊向量记忆） | `GROUP_MEMORY` 可选块 → `unifiedGroupMemory` → `{{MEMORY_V2_CONTEXT}}`/`{{SHARED_MEMORIES}}`/`{{MEMORY_ANCHORS}}`（`mergeBlocks` ≤`contextBlockLimit(2)`） | 否 | 可空→「无」 |
| 15 | 公开动态/评论记忆 | `PUBLIC_MEMORY` 可选块合并进 `unifiedGroupMemory` | 否 | 可空 |
| 16 | 近期社交 | `RECENT_SOCIAL` 可选块 → `{{RECENT_SOCIAL_CONTEXT}}` | 否 | 可空→「无」 |
| 17 | **impressions** | 群聊路径**无独立 impressions 注入**；`{{LONG_TERM_IMPRESSION}}` 硬编码 `"无"`（L422） | 否 | 恒空/「无」 |
| 18 | Knowledge | `KNOWLEDGE_BINDINGS` + `KNOWLEDGE_RECALL` 可选块 → `{{__KNOWLEDGE_BASE_CONTEXT}}` | 否 | 可空→「无」 |
| 19 | PLF | `plf.systemSuffix(PlfPromptRequest(surface=GROUP, operatorId=activeMembers.first().id, motive=群聊线上/导演群聊/群聊面对面, text=requestText, persona=first member 人设, factsPresent=…))` → system 尾部（L540–555） | 否 | 端口关闭时为空 |
| 20 | 群聊输出协议 | `PromptModuleDefaults.outputProtocol("group", mode)`（或自定义 `protocol` 模块 + 固定协议）→ system（`groupProtocol` L505–511） | 必需 | 否 |
| 21 | 旁白协议（+导演群聊旁白约束） | `PromptModuleDefaults.narrationProtocol(mode)` +（director 时）长约束块 → system（L514–528） | offline/director | online 为空 |
| 22 | 语言模式 | `LanguageModeRule.TEXT` → system（L538） | 必需 | 否 |
| 23 | 群聊连续性状态 + 上轮成员情绪 | `groupContinuityBlock`（L464–476）→ 传 `GroupRuntimeContext.build(continuity=…)` → runtime 上下文 user 消息 | 否（首轮无） | 可空 |
| 24 | 运行时上下文（时间/用户资料/群背景/记忆等别名去重） | `GroupRuntimeContext.build(...)` → `AiMessage("user", …)`（L609–650） | 通常有 | 可空 |
| 25 | 本轮用户消息 / 导演指令 / 自动续聊任务 / 用户观察状态 | L620–650（`【用户本轮消息】`/`【导演指令】`/`TempGroupDirectorFrame.userTurnLabel`/`【本轮续聊任务】`） | 否（auto 时替换） | 取决于模式 |
| 26 | 互动变化提示 | `settings.getPendingGroupModeTransition(groupId)` → `【本轮互动变化】`（L626–630） | 否 | 可空 |
| 27 | 群聊输出检查清单（尾部、最后一条固定） | `GroupPromptTexts.outputChecklist(mode, groupNar*/groupMsg*/groupSpeech* settings)` → `AiMessage("user", …)`（L651–661） | 必需 | 否 |
| 28 | 临时群专属 | `TempGroupPrivateContextBuilder.build(...)`、`TempGroupDirectorFrame.PRESENCE_BLOCK`、`sanitize`、`userTurnLabel`（仅 `tmpgroup_` 会话） | 否 | 非临时群恒空 |
| 29 | 内容重试要求 | `GroupPromptTexts.contentRetryRequirement(mode)` 仅在内容重试时追加到 messages（不进 assemble 输出） | 否 | 重试时才加 |

---

## 3. Legacy → Candidate Segment 映射表

> 候选方案（M1-D 实施时按此设计群聊 V2 registry；不改任何现有文本）。优先级按 system 拼接顺序编号，`required` 仅标注必须保护的段。

| Legacy system 块 | Candidate Segment id | category | priority | required | 备注 |
|---|---|---|---|---|---|
| `GroupPromptTexts.safetyBoundary()` | `app.foundation`（复用） | FOUNDATION | 10 | ✅ | 与私聊同 id 但**不同内容源**（群聊带「不得替用户发言」第 4 条）；由各 type 的 registry/spec 提供 |
| `promptSource.behaviorModule(mode)` | `behavior.base`（复用 id，群聊专属内容） | BEHAVIOR | 15 | | 自定义 `prompt_behavior_group_<mode>` 或 `groupBehavior(mode)` |
| `GroupPromptTexts.foundation(mode)+(historyBoundary)` | `group.frame`（新 id） | SCENE | 20 | | 三模式差异 + 临时群变体（`TempGroupDirectorFrame`） |
| `renderedTemplate`（模板 system 层） | `persona.identity`? → 建议 `group.template`（新 id） | SCENE/PERSONA | 30 | ✅ | 群聊模板含 `MEMBER_PROFILES` 等；与私聊 persona.identity 语义不完全等价 → **独立 id** 更清晰 |
| 连续性状态 + 上轮情绪 | `scene.continuity` | SCENE | 35 | | 目前不在 system，在 runtime user 消息；迁移时可保留在 runtime 侧（或拆成可选段） |
| `MEMBER_PROFILES`（成员名册） | `group.members`（新 id） | PERSONA | 40 | | 可作独立段或留在模板内（由模板占位符渲染）— M1-D 决策点 |
| `groupProtocol` | `output.contract`（复用 id） | OUTPUT | 90 | ✅ | 用群聊 `OutputContract.GROUP`（7 字段）+ 群聊协议排版规则 |
| `narrationProtocol`（+导演约束块） | `output.narration`（复用 id） | OUTPUT | 92 | | director 专属导演旁白约束可并入此段内容 |
| `LanguageModeRule.TEXT` | `language.mode`（复用 id） | VOICE | 93 | | 同私聊 |
| `plf.systemSuffix(...)` | `voice.plf`（复用 id） | VOICE | 95 | | |
| 临时群 private context / PRESENCE_BLOCK | `group.temp_private_context`（新 id，条件：`isTempGroup`） | CONTEXT | 88 | | 条件段（`condition` 或 spec.type/modes 无法表达 → 用 `condition` 或 provider 返回空串） |

**结论**：可复用的段 id：`app.foundation`、`behavior.base`、`output.contract`、`output.narration`、`language.mode`、`voice.plf`（共 6 个，但每个段的内容 provider 按 type 分开，不可共用同一个 `context.values` 假定）。需独立的：群聊回复原则/历史边界（`group.frame`）、群聊模板（`group.template`，或保留模板段）、成员名册（`group.members`，若拆出）、临时群段。

---

## 4. 群聊与私聊的结构差异

| 维度 | 私聊（PrivatePromptAssembler，0.6.0 Legacy） | 群聊（DefaultGroupPromptAssembler） |
|---|---|---|
| **输出协议** | 默认 4 字段（状态/心情/位置/本轮简述）+ 尾部 10 字段 `【输出要求】`（M1-C V2：统一 10 字段） | **群聊回合状态 7 标签**：`群聊回合状态`(marker)、`当前主线`、`用户本轮作用`（13 值含`无用户发言`）、`本轮承接`、`本轮新增推进`、`主线状态`（4 值，无`不确定`）、`下轮焦点`；成员体：`【发言人: 标识】` + 换行 `【心情】2~6字` + 台词。协议定义在 `PromptModuleDefaults.groupOutputProtocol`，**另有尾部固定 `outputChecklist`**（`AiMessage("user")`，两处重复字段要求：协议文本 + checklist） |
| **角色身份** | 单一 operator 人设（`{{OPERATOR_PERSONA}}`） | 多成员名册 `MEMBER_PROFILES`（名字/性别/头衔/发言标识/人设 text block）+ `MEMBER_NAMES`；成员人设取 `groupPrompt → privatePrompt → description` |
| **多角色发言格式** | 旁白/台词段 | 每成员 `【发言人: 稳定 id】` 行 → `【心情】` 行 → 台词正文；每人必须发言；`【旁白】` 单独行 |
| **角色切换与归属** | 无 | `GroupReplyParser.parseGroupReply`：发言人标签 → operator id 映射（`enrichGroupSpeakerIds`）、心情归属前一个发言人、旁白块内心情丢弃、给「我」的心情丢弃 |
| **历史组织** | `readPrivateHistoryWindow` 15 轮（按用户发言轮） | `recentGroupRounds(all, historyLimit)` + 最近 3 条 system 事件 → 按 timestamp/id 排序；`formatGroupHistoryForPrompt` 带成员名/稳定 id/directorMode 标签；剔除 batch/retry/source |
| **上下文注入顺序** | 固定 7 段 system + 历史 + 参考资料 + 用户消息 + 尾部 10 字段 | 21→29 顺序：safety → behavior → frame → template →（临时群块）→ protocol → narration → language → PLF；之后 runtime user、本轮 user、checklist（**无【本轮参考资料】块**；上下文用 runtime user 消息 + 模板占位符） |
| **Token 预算** | `trimPromptHistory` 仅当 `automaticContextWindow=false`（`maxContextTokens-512`）；`mergeContextBlocksWithinBudget(1600/3200)` | 可选块 `optional()` 用 `promptBuildBudgetMs` 时间预算；`trimPromptHistory`（`maxContextTokens - outputReserveTokens`，deepseek thinking 4000 / 其他 2000）；`contextBlockLimit`（economy 1000/full 5000/默认 2500 × weight）；`GroupOutputBudget` 输出上限 5000 |
| **自定义模板** | `prompt_private_<mode>` + `_custom`/`_version`；自定义时运行 `naturalRuntimeContext`/`templateRuntimeContext` 等并入【本轮参考资料】 | `prompt_group_<templateMode>`（templateMode 含 `auto`）+ `_custom`/`_version`；自定义时 `groupTemplateRuntimeSupplement` 补占位符；自定义 protocol 模块 → 补充+固定协议两段 |
| **模式** | online / offline / director | online / offline / director **+ auto**（`templateMode="auto"`，`TAG_GROUP_AUTO`，自动群聊轮次；`isAuto/autoSpeak` 改变用户消息形态） |
| **群聊专属业务规则** | — | 成员权限守卫（全部禁言/名册未同步）；`【本轮输出检查清单】`；`【重新生成要求】` 内容重试；`【本轮续聊任务】`；`【互动变化】`；`【导演群聊旁白约束】`；临时群 `TempGroupDirectorFrame`（在场判定/净化）；`【群聊回复原则】` 三模式；`本轮提及成员私聊背景`；群名/群约定/成员禁言 |

---

## 5. M1-A OutputContract 适配分析

- **已有**：`OutputContract.GROUP`（M1-A 已定义，7 字段：群聊回合状态 header / 当前主线 / 用户本轮作用（13 值含`无用户发言`）/ 本轮承接 / 本轮新增推进 / 主线状态（4 值）/ 下轮焦点（默认`无`）；`contentLabels=["旁白"]`，`contentLabelPrefixes=["发言人"]`）。
- 结论：
  1. **群聊拥有独立 OutputContract**（`OutputContract.GROUP`），字段与私聊**语义有差异**：群聊没有 状态/心情/位置；私聊的 `用户本轮作用` 没有`无用户发言`、群聊 `主线状态` 没有`不确定`、群聊有 `下轮焦点` 而无 `未收束事项`；群聊还有成员体（`【发言人: id】` + `【心情】`），**不在 7 字段契约内** → 需在群聊协议的「成员体」部分单独描述（不属于回合状态字段），Parser 需保留现有 `GroupReplyParser` 的成员解析。
  2. **群聊 Parser 需要独立实现**（或适配现有 `GroupReplyParser`）：回合状态 7 字段可用 `OutputContractParser.parseGroup`（已验证：7 字段 + `【旁白】`/`【发言人:】` 起点检测），但**成员段落/心情解析**（`GroupReplyParser.parseGroupReply` 的 300+ 行、三级降级、心情归属规则）是群聊专属，不能硬塞进 `OutputContractParser`；建议 M1-D 只把「回合状态 7 字段」改由 `OutputContractParser` 解析，成员解析保留现有 `GroupReplyParser`（两者拼装成 `ParsedGroupReply`）。
  3. **存在旧协议与新协议重复注入**（已知）：`groupOutputProtocol`（system 的 `groupProtocol` 段）与尾部 `outputChecklist`（`AiMessage("user")`）**两份都要求回合状态字段**（类似私聊 0.6.0 的 4 字段 vs 10 字段双份）。M1-D 迁移时应收敛为**一份统一契约**（system 内，Renderer 生成；尾部 checklist 降为排版/段数/成员体/台词纯净要求的指针或合并进统一协议，避免重复字段定义），并登记差异。
  4. **旧格式兼容**：`OutputContractParser.parseGroup` 已支持 7 字段缺失→默认（`不明`/`继续`/`下轮焦点=无`），且 `GroupReplyParser` 是当前生产解析器 → 迁移期可双读（过渡期先启用 `OutputContractParser` 的回合并状态解析，`GroupReplyParser` 成员解析不变）；`GroupReplyParser` 的兼容性测试（`GroupTaggedReplyParserTest`）必须保持全绿。
  5. 本阶段不改 `OutputContract` 定义、不改 `GroupReplyParser`。

---

## 6. M1-B Prompt Engine 适配评估

| 组件 | 能否承载群聊需求 | 需要的**最小**扩展 |
|---|---|---|
| `PromptSegment` / `PromptSegmentSpec` | ✅ 能：已有 `type`/`modes`/`condition`/`required`/`maxChars`/`dependsOn`/`source` | 无（群聊 `auto` 通过 `PromptAssemblyContext.mode = "auto"` 或 `modes` 集合表达；临时群条件用 `condition`） |
| `PromptRegistry` | ✅ 能：已有 `candidates(type, mode)` + `type` 过滤 | 新增 `GroupPromptSegments.registry()`（类似 `PrivatePromptSegments`，注册群聊 7–8 段）；**不需要**改 `PromptRegistry` |
| `PromptAssembler` | ✅ 能：priority/condition/dependsOn/budget/required 保护 | 可选小扩展：`PromptAssemblyContext` 已有 `values`/`flags`，群聊条件段（临时群）用 `flags ["isTempGroup"]` 即可；**不需要**改 Engine 主体 |
| `PromptAssemblyReport` | ✅ 能 | 无（engine 字段 `type`/`mode` 可写 `group`/`offline` 等；报告结构不变） |
| `TokenBudgetEstimator` | ✅ 能（公式与群聊 `estimateTokens` 一致：ASCII 1/其它 2 ×1.2） | 无 |
| 额外注意 | `GroupPromptAssembler` 现有一个 **`PromptRender.requireNoUnresolvedTemplateTokens`** 强校验（private 没有） | M1-D 迁移时必须保留该调用；V2 的段组装是在**渲染之后**承接 `renderedTemplate` 文本，不影响该校验 |

**结论**：M1-B 的 5 个基础件能直接承载群聊；**不需要重建 Engine**；只需新增 `GroupPromptSegments`（群聊专属段注册表）+ 群聊协议文本（Renderer/`OutputContract.GROUP` + 群聊排版/成员体规则）与可选 `GroupPromptContractText`。

---

## 7. 测试覆盖与风险

### 现有群聊相关测试（`shared/src/commonTest/.../domain/chat/group/`）

| 测试类 | 覆盖 | 状态 |
|---|---|---|
| `GroupPromptSnapshotTest` | 群聊线上/导演提示词与 0.4.2 快照逐字节（长度 5981 / 11125） | ❌ **既有失败 2 条**（实际长度 6145 / 11289，+164 字符漂移 — 0.6.0 期间实现改动未更新 golden；**属于已知基线，不得改/删 golden 制造全绿**） |
| `TempGroupPromptTest` | 临时群提示词注入 `TEMP_GROUP_PRIVATE_CONTEXT`、隐私开关 | ❌ **既有失败 2 条**（「关系等级必须注入」、`Expected <熟悉> actual <陌生>`） |
| `GroupPromptAssemblyTest`、`GroupRuntimeContextTest`、`GroupPromptKeysPort` / 别名去重 | ✅ 通过 |
| `GroupTaggedReplyParserTest` | 群聊回复解析（发言人/心情/三级降级） | ✅ 通过 |
| `GroupTurnStateMachineTest`、`GroupTurnStatePolicyTest`、`GroupEmotionTest`、`GroupEmotionFallbackWindowTest`、`GroupAutoChatPlanTest`、`GroupChatEngineRecoveryTest`、`GroupMediaJsonContractTest` | ✅ 通过 |
| 群聊自定义模板测试 | 存在于 `GroupPromptAssemblyTest` / `GroupRuntimeContextTest` 中（`isTemplateCustom`/`runtimeKeys` 路径） | 需在 M1-D 迁移时补专门的对照测试 |

**既有基线 7 条失败中 4 条与群聊相关**（`GroupPromptSnapshotTest` ×2 + `TempGroupPromptTest` ×2）；另外 3 条属 `MemoryParsePromotionTest`。M1-D 期间**不得**修改/删除/跳过这些测试或改 Golden Snapshot；若 V2 迁移使群聊文本变化，需单独的差异报告而非改 golden。

### 风险

1. **两份协议**（`groupOutputProtocol` + `outputChecklist`）→ M1-D 收敛时必须给出差异报告（与私聊 M1-C 同款），并保留 `GroupReplyParser` 成员解析不动。
2. **成员体/心情解析与回合状态字段耦合**（`parseGroupReply` 200+ 行、三级降级、情绪 fallback）→ 迁移范围要**最小化**：只动 system 组装与回合状态字段契约，不动成员体解析。
3. **临时群分流**（`isTempGroup` + `TempGroupDirectorFrame` 文本替换/净化 + `PRESENCE_BLOCK` + `userTurnLabel`）→ M1-D 需以条件段 + flags 表达，且验证 `group_*` 与 `tmpgroup_*` 两条路径都无回归（TempGroupPromptTest 现有 2 条失败属基线）。
4. **auto 模式**（`templateMode="auto"` → `TAG_GROUP_AUTO`）→ `PromptSegmentSpec.modes`/Registry 的 `candidates(type, mode)` 以 `mode="auto"` 过滤；私聊无 auto。
5. **`requireNoUnresolvedTemplateTokens`**：V2 路径必须仍然调用（渲染后校验），否则占位符泄漏。
6. **PLF/GROUP `operatorId`**：群聊 PLF 取 `activeMembers.first().id`（按成员顺序），迁移时保留。
7. **既有 4 条失败**：M1-D 不应把它算成新失败；验收应比较「M1-D 前后失败集合不变」。

---

## 8. M1-D 实施建议（供下一阶段确认，不在本阶段实施）

**原则**：先做协议层（M1-D-A）→ 再做 system 段骨架（M1-D-B）→ 最后在私有/`group` 双引擎切换（M1-D-C），全程默认开关 false、Legacy 完整保留。

- **M1-D-A 群聊协议统一**：新增 `GroupPromptContractText`（`OutputContract.GROUP` 7 字段由 Renderer 生成 + 保留群聊排版/成员体/台词纯净/段数规则 + 示例）；把尾部 `outputChecklist` 的「字段定义」部分收敛为指针（保留段数/字数、成员体格式、台词纯净、旁白要求）。不动 `GroupReplyParser`；新增对照测试与差异报告。
- **M1-D-B 群聊 V2 段注册表**：新增 `GroupPromptSegments`（`app.foundation` / `behavior.base` / `group.frame` / `group.template` /（条件）`group.temp_private_context` / `output.contract` / `output.narration` / `language.mode` / `voice.plf`），条件用 `PromptAssemblyContext.flags`（`isTempGroup`）与 `condition`；不改 Engine。
- **M1-D-C 双引擎接入**：`DefaultGroupPromptAssembler` 内按 `settings.promptEngineV2Enabled` 分支（默认 Legacy 完全不动）；V2 分支把现有计算好的块放进 `PromptAssemblyContext.values`，用 `PromptAssembler(GroupPromptSegments.registry()).assemble(ctx)` 得到 system，并同时生成 `PromptAssemblyReport`（`lastAssemblyReport` + `onAssemblyReport` 回调，不含正文）。
- **M1-D-D 回归**：对照测试（Legacy vs V2：messages 条数/顺序、历史、members、runtime 上下文、PLF、三模式+auto、自定义模板、临时群、checklist 指针、报告）；全量 `1009+` 测试，7 条既有失败集合不变。

---

## 9. 预计修改文件清单（M1-D 实施时）

**新增（commonMain）**
- `prompt/contract/GroupPromptContractText.kt`（群聊统一输出协议文本 + 指针/checklist 精简文案）
- `prompt/engine/GroupPromptSegments.kt`（群聊 V2 段注册表）

**修改（commonMain）**
- `domain/chat/group/GroupPromptAssembler.kt`：`DefaultGroupPromptAssembler` 增 `engineV2`/`onAssemblyReport`/`lastAssemblyReport` 与 `settings.promptEngineV2Enabled` 双分支；`GroupPromptTexts.outputChecklist` 的字段定义部分改为引用群聊统一协议（仅 V2 路径使用新文案；Legacy 文案保持原样）
- （可选）`prompt/contract/OutputContract.kt`：仅当发现 `GROUP` 契约字段需微调（如 `nextFocus` 默认/允许值）才动；本审计未发现必须改的点

**新增测试（commonTest）**
- `domain/chat/group/GroupPromptEngineDualTest.kt`（对照测试：日常群/临时群、online/offline/director/auto、自定义模板、checklist、报告）
- `prompt/contract/GroupPromptContractTextTest.kt`

**新增文档**
- `docs/敲敲-M1-D-群聊Prompt引擎V2差异报告.md`

**明确不改**：`GroupReplyParser.kt`（成员体解析/心情/三级降级）、`GroupChatProtocols.kt`（`SettingsGroupPromptSource`/`GroupOptionalContext` 等）、`PromptModuleDefaults.outputProtocol("group")`（Legacy 仍用）、`PromptTemplates`、`GroupPromptTexts` 其余文案、数据库/迁移、Swift 代码。

---

## 10. 回滚方案

- 开关：`prompt_engine_v2_enabled` 默认 **false** → 群聊与私聊都走 Legacy（M1-D 完成后仍默认 false，正式用户无感）。置回 false 即回退群聊 Legacy（逐字节一致由对照测试证明）。
- 代码回滚：M1-D 各子阶段独立 commit，可单独 `git revert`；新增文件（`GroupPromptContractText`/`GroupPromptSegments`）删除即恢复。
- 数据库/备份：M1-D 同样零 DB 改动（schema 仍 35，无 migration）→ 0.6.0 正式版备份的静态兼容性不受影响；实机覆盖安装与备份恢复验证仍属未执行项（不作「已通过」表述）。
