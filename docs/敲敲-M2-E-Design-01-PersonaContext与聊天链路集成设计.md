# 敲敲 M2-E-Design-01：PersonaContext 与聊天链路集成设计

- 版本：1.0（M2-E-Full-01）
- 基线：main `532d3eb`（M2-D 封存），Schema 39
- 约束依据：`docs/敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md` R1.4 与 §19；M2-A~M2-D 已封存实现；M1 Prompt Engine（`prompt/engine/*`）
- 本阶段不修改 Schema（不新增 Migration）、不开启 `prompt_engine_v2_enabled`（默认仍 false）、不删除 Legacy 路径、不重写 PromptAssembler / OutputContract、不接真实 LLM。

---

## 1. 聊天调用链审计（先审计后改动）

### 1.1 私聊真实调用链（`domain/chat/ChatEngine.kt`、`PrivatePromptAssembler.kt`）

入口 `ChatEngine.sendMessage` → `runSendPipeline`：

1. `allocator.allocate()` 分配用户消息 ID（真实 `msgId`）。
2. `store.sendMessageAndCreateReplyTurn(session.id, userMessage, ReplyTurn(replyTurnId, ...))` 在一个存储操作里写入用户消息并创建 reply_turn；其中
   `replyTurnId = TurnStateMachine.turnId(session.id, msgId)`（真实格式 `private:<sessionId>:<msgId>`，由既有测试/回读确认）。
3. **用户消息持久化确认点**：随后 `store.getMessageById(msgId)` 回读校验 `sessionId` 与 `isMe`，`check(persisted)`，然后设置 `userMessagePersisted = true`。
   （非重试分支先存再读回；`retryMessageId != null` 分支复用既有消息并确保 turn 存在/更新消息类型，同样在 `userMessagePersisted = true` 之前完成。）
4. `turns.claim(replyTurnId, leaseToken, ...)` 领租约；`ClaimResult.Denied` 直接返回 false（消息已保存，后续由 `resumePersistedReply`/前台补算以同一 `replyTurnId` 重新进入）。
5. 防抖、批次确认后进入模型重试循环：`assembler.build(PromptBuildRequest(session, userContent, historyLimitOverride, excludeMessageIds, mode, turnId = replyTurnId))`
   → `PrivatePromptAssembler.build`（Legacy 或 V2 分支，由 `settings.promptEngineV2Enabled` 决定；默认 false）。
6. `generateCompleteReply(...)` 请求模型（`StreamingClient.complete`，含内容/段数重试）。
7. 解析后，若有可见回复：`store.sendReplyAndCompleteTurn(session.id, aiMessage(aiMsgId...), replyTurnId, leaseToken, now)`（**AI 回复持久化确认点**：返回 true 或 `check` 抛异常；内部把 turn 置 succeeded 并写入 ai_json 消息），随后 `settings.putPrivateTurnState(...)`、`responseStored = true`、发出 `ReplyStored/Settled/...` 事件。
8. 失败/无可见回复/超时/取消：`markPrivateMessagesUndelivered` 标记 `send_failed`，不会写入 ai_json 回复。

其他私聊入口：`sendEmojiMessage`/礼物（`persistedContentOverride`）走同一 `runSendPipeline`；`sendImageMessage` 走 `runImagePipeline`（占位图片消息 `sendMessageAndCreateReplyTurn` + 回读/claim → vision → `assembler.build(turnId=replyTurnId)` → `sendReplyAndCompleteTurn` 成功 → `ReplyStored`）；`regenerateAiMessage` / `continueAiMessage` 不创建新用户消息、不经过 reply_turns（`replaceReplyIfUnchanged` / `sendMessage` 直接写新 ai_json），因此**没有可用的新 turnId 持久化点**，本阶段不接入其行为生命周期（见 §9 限制）。

### 1.2 群聊真实调用链（`domain/chat/group/GroupChatEngine.kt`、`GroupPromptAssembler.kt`）

入口 `sendGroupMessage` → `runTurn` → `executeGroupTurn`：

1. 非 auto 且需写用户消息时：`allocator.allocate()` → `store.sendMessageAndCreateReplyTurn(groupId, userMessage, ReplyTurn("group:$groupId:$userMsgId", ...))` — **用户群消息持久化点**；gift/image 管线同样是先落消息再建 turn（`auto:<groupId>:<token>` 由 `runScheduledAutoTurn` 预先 `createTurnIfAbsent` + `claim`，无用户消息）。`auto` 轮次没有用户消息，但有真实持久化的 `AutoChatPlan.token` 与 turn id。
2. `prepareGroupTurn`：claim → mutex → 防抖/批次合并 → `assembler.assemble(GroupPromptBuildRequest(..., turnId = runtime.turnId))`。
   `DefaultGroupPromptAssembler.assemble` 内部先解析群会话/成员 → **在此确定 `activeMembers`（去重+禁言过滤）** → 可选上下文 → 模板 → Legacy/V2 system → 历史/runtime context/user 消息 → `GroupPromptBuildResult(apiMessages, activeMembers, ...)`。
3. `requestGroupReply`：模型请求（上下文超限降级/内容重试）→ `ParsedGroupReply(raw, results: List<GroupMsgResult>)`；一条 ai_json 消息可包含多个成员的 `【发言人】` 段落。
4. `persistGroupReply`：`GroupReplyParser.enrichGroupSpeakerIds(filtered, activeMembersByName)` → `store.sendReplyAndCompleteTurn(groupId, aiChatMessage(aiMsgId, type="ai_json", content=storedResults), runtime.turnId, lease, now)` — **AI 群回复持久化点**；`runtime.responseStored = true`；写入 groupTurnState/plotSummary/事件。

关键差异：群聊一条 AI 消息包含多成员发言；成员选择发生在 assembler 内部；群聊 record 粒度是群级 turnId + 成员 characterId。

### 1.3 持久化时序（插入点）

**私聊（文本/表情/礼物）**
```
用户消息 create + reply_turn（同一存储操作）
  → 回读确认 exists（userMessagePersisted）
  → claim 成功
  → [M2-E] Behavior pre（coordinator.decide PRE；turnId=replyTurnId；persistedMessageId=msgId）
  → PromptBuildRequest(turnId=replyTurnId) → PrivatePromptAssembler（V2 分支读 PersonaContext → PromptAssembler）
  → 模型请求/解析
  → store.sendReplyAndCompleteTurn 成功（回复持久化确认）
  → responseStored=true / 事件
  → [M2-E] Behavior post（coordinator.decide POST；turnId=replyTurnId；persistedMessageId=aiMsgId）
```
私聊图片：占位图片消息落库 + claim 成功 → **pre**（persistedMessageId=imageMsgId）→ vision → PromptBuildRequest(turnId=replyTurnId) → 模型 → `sendReplyAndCompleteTurn` 成功 → **post**。

**群聊（manual / gift / 图片走同一组管线；auto）**
```
用户群消息/create + reply_turn（auto: 持久化 plan token + turn 已存在）
  → prepareGroupTurn（claim/批次/成员选择/提示词组装；V2 分支用只读 PersonaContext 生成 group.member.context）
  → [M2-E] 对 prompt.activeMembers 每成员 Behavior pre（characterId=成员 id；sessionId=groupId；turnId=runtime.turnId；
             persistedMessageId= 用户消息 id 或 auto_trigger:<planToken>；临时群跳过并记录诊断）
  → 模型请求/解析
  → store.sendReplyAndCompleteTurn 成功（responseStored=true）
  → [M2-E] 对实际 dialogue 发言成员每成员 Behavior post（persistedMessageId=aiMsgId）
```
（M2-E 初始实现限制，已在 M2-E-Review-02 修复）：初始实现群聊 `pre` 在提示词组装之后；Review-02 将成员选择拆为独立 Resolve 阶段（GroupTurnPlan），真实主路径改为
`claim 成功 → resolveTurnPlan(activeMembers) → 逐成员 Behavior pre → assemble(request, plan)（PersonaContextProvider 读取当轮已持久化 pre 决策）→ 模型请求`。
详见 §12；私聊链路保持「pre → ContextBuilder(已持久化 Decision) → Prompt」不变。

### 1.4 失败路径审计

| 场景 | 已提交数据 | 未提交 / 行为 |
|---|---|---|
| 用户消息保存失败/回读失败 | 无 | 不执行 pre；不建回复 |
| claim 被拒 | 用户消息 + reply_turn | 不执行 pre；返回 false；后续 resume 用同一 turnId 进入并幂等 pre |
| pre 失败（异常/DB busy/locked/error/conflict） | 用户消息 | 记录安全诊断；聊天继续；不撤销用户消息 |
| Prompt 构建失败/超时 | 用户消息 + pre 决策/状态 | 既有引擎错误处理（标记 send_failed/释放 turn）；不执行 post |
| 模型请求失败/流中断 | 用户消息 + pre | 不写回复；不执行 post；pre 保留 |
| 输出解析失败（Parser 异常/无效） | 用户消息 + pre | 不写 ai_json；不执行 post |
| AI 回复入库失败 | 用户消息 + pre | turn release 可重试；不执行 post |
| post 失败（DB busy/locked/error/conflict 或 hook 抛异常） | 用户消息 + 回复 + pre（+可能的 post rejected 决策） | 回复保持已保存；不撤销；诊断记录安全码 |
| 取消/超时 | 已落库部分 | 既有引擎取消/回滚逻辑；未触发 post（reply 未落库） |
| 同 turn/phase 重复执行 | — | Coordinator 幂等：已终态返回 AlreadyDecided；不重复写状态/事件/决策 |

---

## 2. PersonaContext 架构

```
Chat Engine (private / group)
  ├─ pre/post → PersonaBehaviorHooks → DefaultPersonaBehaviorHooks → BehaviorDecisionCoordinator.decide
  │                                                        └→ character_state / character_state_events / behavior_decisions
  └─ Prompt 组装（V2 分支）→ PersonaPromptContextProvider（私聊）/ GroupPersonaPromptContextProvider（群聊）
        → Private/GroupPersonaContextAdapter → PersonaContextBuilder（共享只读核心）
              ├ CharacterDefinitionResolver.resolve(characterId)
              ├ CharacterStateRepository.readGlobal / readSession（同一 nowMs；读时衰减视图）
              ├ BehaviorDecisionRepository.listByTurn(characterId, sessionId, turnId) 过滤 phase（仅 DB 行）
              ├ operators.userRelation / intimacy（只读；DbPersonaRelationshipSource）
              └ PersonaOptionalSources：memory（MemoryV2Pipeline）/ impressions（Impressions 表 active+frozen）/
                    plf（PlfPromptPort）/ knowledge（KnowledgeBaseService）
        → PersonaContextRenderer（纯函数、确定性、限长）→ Map<segmentId, text>
        → PromptAssembler（M1 未改）+ PersonaContextPromptSegments 扩展注册表（仅接线且 V2 开启时）
```

边界：Builder/Renderer 不写 DB、不修改 Definition/Relationship、不实现衰减/规则/记忆检索；PromptAssembler 不读 DB；LLM 不直接接触状态（语义信号端口默认 NONE，未接真实 LLM）；`PersonaContext` 不存原始 privatePrompt 副本。

## 3. 数据源与降级

| 源 | 复用 | 必需/可选 | 失败/缺失处理 |
|---|---|---|---|
| Definition | `CharacterDefinitionResolver` | 必需 | 结构化优先；无/空/非法 → LegacyFallback（reason 记录，不重复注入原文）；读异常 → definitionSource=unavailable + 诊断，不抛 |
| Global/Session Runtime | `CharacterStateRepository.readGlobal/readSession` | 必需 | 捕获异常 → runtime=null + 诊断（不虚构状态）；同一 nowMs；保留 revisions |
| BehaviorDecision | `BehaviorDecisionRepository.listByTurn` | 必需 | 只读持久化行，精确 characterId/sessionId/turnId+phase；applied/partially_applied/fallback 且内容合法才 effective；rejected 永不 effective；读异常 → 空 + 诊断 |
| Relationship | `operators.userRelation/intimacy` 只读 | 可选 | 缺失 → null；不新增表、不写回；Renderer 不输出 intimacy 数值作指令 |
| Memory V2 | `MemoryV2Pipeline`（生产接线 `PrivatePromptWiring` 的 stableImpression/personal/relationship 合并） | 可选 | 异常/空/过期（expiresAtMs<now）→ 跳过 + provenance/diagnostics；不重做检索 |
| impressions | `ImpressionRepository.listForCharacter("operator", id, active/frozen)` | 可选 | 过滤 rejected/空白/重复；确定性排序（layer, -confidence, subject, predicate, value, id）；上限 8 |
| PLF | `PlfPromptPort.systemSuffix`（复用既有） | 可选 | 异常/空/过期 → 跳过；仅模型/溯源，Prompt 仍走既有 `voice.plf` 段（不双注入） |
| Knowledge | `KnowledgeBaseService.recallForPrivateChat`（复用既有） | 可选 | 异常/空/"无" → 跳过；仅模型/溯源，Prompt 仍走既有通道 |

来源追踪：每次构建产生 `provenance`（source/status/detail）与安全 `diagnostics`（只含稳定码 + 异常类名，不含异常 message / SQL / 路径 / 私人内容；不进入 Prompt）。

## 4. 私聊/群聊适配器

- `PrivatePersonaContextAdapter(builder)`：把 `PersonaContextRequest(characterId=session.operatorId, sessionId=session.id, turnId=request.turnId, phase=pre, nowMs, queryText, surface=private, mode)` 委托给共享 Builder。
- `GroupPersonaContextAdapter(builder)`：`GroupPersonaPromptRequest(groupId, turnId, phase, nowMs, mode, isAuto, isTempGroup, members[operatorId,name], userText)` → 成员去重（operatorId）稳定排序后逐个调用 Builder（characterId=member.operatorId, sessionId=groupId, surface=group）；单成员失败只记录诊断；返回 `List<PersonaContext>`。
- 隔离：每成员独立 Builder 调用（独立定义/状态/决策/印象查询）；渲染逐成员块，不把 A 的状态/决策/印象放入 B；Memory/PLF/Knowledge 只在模型内追溯，不进入群聊成员段（避免跨成员泄露与双注入）。

## 5. 上下文模型与渲染

`PersonaContext`：identity（结构化 Definition 引用 `PersonaDefinitionContext`）、runtimeGlobal/runtimeSession（衰减后值 + revisions + protected）、behavior（本 turn+phase 持久化决策列表，effective 视图）、relationship、memories、impressions、plfContext、knowledgeContext、provenance、diagnostics、builtAtMs、globalRevision/sessionRevision。

`PersonaContextRenderer`（纯函数）：
- `renderDefinitionTraits/Values/Canon`：按 trait id / value priority+text / canon 字典序稳定排序；程度转文字（很高/偏高/中等/偏低/很低），不输出数值当指令；空字段不输出。
- `renderStateEmotion` / `renderStateEnergy`：情绪按（-intensity, type）排序；数值格式化 2 位；无情绪/无临时情绪不输出空字段；不输出 revision/diagnostics 到文本。
- `renderBehaviorDecision`：只用 effective 决策；相同内容跨 scope 去重；`partially_applied` 标注「部分范围生效」；明确「不是台词/不要复述规则」；rejected proposal 永不出现。
- `renderImpressions`：去重排序限长（默认 600/520 字符）。
- `renderMemories/Plf/Knowledge/Relationship`：供模型/诊断/测试与 M2-F 收敛，不进入新增 Prompt 段。
- `truncate`：按行边界截断并加省略号；`privateSegmentValues` 每段不超过 spec.maxChars。

## 6. Prompt Segment 集成（不修改 M1 Engine / 默认注册表）

新段定义在 `PersonaContextPromptSegments`：

| id | 适用 | priority | required | maxChars | 来源 |
|---|---|---:|---|---:|---|
| persona.traits | private | 25 | false | 520 | Definition 结构化 traits/social traits/behavioral patterns |
| persona.values | private | 26 | false | 360 | Definition values |
| persona.canon | private | 27 | false | 360 | Definition canon constraints |
| behavior.decision | private | 40 | false | 600 | 已持久化生效 BehaviorDecision |
| state.emotion | private | 45 | false | 320 | 情绪/会话张力/临时情绪 |
| state.energy | private | 46 | false | 180 | 精力/社交电量 |
| impression.context | private | 65 | false | 520 | impressions 有效集 |
| group.member.context | group | 29 | false | 1100 | 群成员各自独立 PersonaContext 摘要 |

- 私聊扩展顺序：app.foundation(10), behavior.base(15), persona.identity(20), persona.traits(25), values(26), canon(27), behavior.decision(40), state.emotion(45), state.energy(46), impression.context(65), output.contract(90), output.narration(92), language.mode(93), voice.plf(95)。
- 群聊扩展顺序：app.foundation(10), behavior.base(15), scene.mode(20), persona.identity(25), scene.temp_group(28), group.member.context(29), relationship.context(50), memory.context(60), knowledge.context(70), user.profile(75), voice.plf(80), output.contract(90), output.narration(92), output.checklist(95)。
- **为什么不改 M1 默认注册表**：M1 已封存测试逐项断言 `PrivatePromptSegments.registry()` 7 段 / `GroupPromptSegments.registry()` 13/12 段的集合、顺序、报告与 skipped 集；因此仅当 Assembler 显式接线 `PersonaPromptContextProvider`（生产 wiring / 新测试）且 `prompt_engine_v2_enabled=true` 时使用扩展注册表；默认构造路径与 Legacy 路径继续使用原注册表，逐字节不变。Memory/Relationship/PLF/Knowledge 保持既有通道，不新增重复段。

V2 开关：`PromptAssembler.DEFAULT_ENABLED=false` 保持不变；未修改 Settings 默认值；Legacy 分支不调用 PersonaContextProvider，不产生 lastPersonaContext/lastAssemblyReport。

## 7. 多 Scope 与部分成功处理

- 直接复用 M2-D `BehaviorDecisionCoordinator`：pre/post 各自调用 `decide`，返回 `Completed / PartiallyCompleted / AlreadyDecided / Skipped / InvalidRequest / Rejected / DatabaseBusy / DatabaseLocked / DatabaseError`。
- hooks 不把任何非成功结果当成功：DefaultPersonaBehaviorHooks 只输出安全结果摘要码（如 `persona_pre_partially_completed:session`）；聊天继续。
- ContextBuilder 只从 DB 读持久化行：applied/partially_applied/fallback 且内容合法才进入 effective；`rejected` 行内容永不进入 Prompt（不把未生效 Proposal/失败 Scope 注入）；partially_applied 渲染标注部分生效；失败 Scope 的状态/事件不存在（事务回滚，无虚构状态）。
- rejected Scope 恢复：按 M2-D D-4 终态不可重开；同一 turn/phase 重放返回 AlreadyDecided（不偷偷重跑）；重新驱动需新 turnId（M2-E 未新增 retry token / 无新 Migration）；记录为明确限制。

## 8. 降级策略

| 失败 | 行为 |
|---|---|
| Definition 缺失/空/非法 | Legacy fallback（既有模板继续提供人格；不重复注入 privatePrompt） |
| Runtime 读取失败 | runtime=null + 诊断；不虚构状态；Prompt 不输出 state 段 |
| Behavior 读取失败/无记录 | behavior 空；不输出 behavior.decision 段 |
| Memory/impressions/PLF/Knowledge 不可用/过期 | 跳过对应来源 + provenance/diagnostics；聊天继续 |
| PersonaContextProvider 抛异常/超时（5s stage timeout） | `prompt_persona_context_degraded` / `persona_context_degraded`；扩展注册表 Persona 段为空被跳过；V2 system 等同基础 7 段；不影响聊天 |
| Behavior pre/post 失败或非成功 Outcome | 记录诊断；不阻断聊天；不撤销已落库消息/回复；失败隔离（除 CancellationException 透传） |
| Renderer 内容超长 | 每段截断到 maxChars；不输出诊断/DB 细节 |
| 模型/解析/回复落库失败 | 既有引擎行为；不执行 post |

## 9. Legacy / V2 兼容与明确限制

- Legacy 私聊与群聊文本逐字节保持（全量回归仅原有 7 条基线失败；M1 V2 对照测试仍通过）。
- V2 开启且接线时新增 Persona 段；不接线（默认测试构造、未配置）时保持原 7 段行为。
- 明确限制（P3，非阻塞）：
  1. ~~群聊 pre 在 prompt 组装之后 → 当轮群聊 PersonaContext 不含当轮 pre 决策~~ → 已在 M2-E-Review-02 修复（Resolve → pre → Final Assembly，见 §12）；当前私聊与群聊当轮 pre 决策均可进入当轮 Prompt。
  2. 群聊临时群（`tmpgroup_*`）本阶段跳过 pre/post 写入（遵守「临时群只写 session」总体设计；未实现 session-only 决策路径），Prompt 仍可只读注入成员上下文。
  3. regenerate / continue 不接入 pre/post（无新用户消息/turn 持久化点，不伪造 turnId）。
  4. iOS 群聊既有 `GroupContextSource`（Memory V2/关系/知识注入）仍为 Empty；群聊 PersonaContext 可选来源当前只接 impressions（另有 relationship 只读列）；Memory/PLF/Knowledge 已为私聊接线并在群聊模型中留接口，未声称已接入群聊记忆。
  5. rejected 终态不可重开；失败 Scope 重试需新 turnId 或后续 retry token。
  6. 语义信号未接真实 LLM（`PersonaSignalProvider.NONE`）；真实聊天 pre 默认无信号 → 规则仅由 definition baseline/状态驱动内容与保守提案。
  7. 平台验证限制沿用：macOS arm64 真实运行；iOS arm64 仅编译；Android/JVM/iOS Simulator 未运行；无真机测试。
  8. `inputRevision` / `applied_event_ids` 等沿用 M2-D 语义；Decision 行不保存 Runtime 快照。
  9. 非 `character_state` 数据库（其他模块）未改。

## 10. 测试设计

- `commonTest`：
  - `PersonaContextPromptIntegrationTest`（6）：V2 默认 false/Legacy 不调用 provider；V2 Persona 段顺序与内容绑定；未接线保留 7 段；provider 失败回退与 skipped；partial context 只渲染非空段；截断与无诊断泄露。
  - `GroupPersonaContextIntegrationTest`（10）：Legacy 不调用、V2 成员段隔离与顺序、provider 失败回退、auto/temp 标志、手动群成员 pre/post 持久化时序、仅发言成员 post、临时群跳过诊断、auto 触发标识不虚构用户消息、成员解析失败跳过生命周期、hook 异常隔离。
- `appleTest`：
  - `PersonaContextBuilderSqlTest`（18）：结构化 Definition/legacy fallback/空定义、Runtime 衰减与 revisions、读取失败不虚构、Decision 精确 turn/phase/effective 过滤、partially/fallback 渲染、无决策、双 scope 去重、关系只读不输出 intimacy、可选源合并/确定性/过期/失败降级/上限/截断/无诊断泄露、群适配器隔离与排序。
  - `PrivateChatPersonaIntegrationTest`（12）：真实 SQLite + 私聊引擎 pre/post 时序/真实决策与 Replay、V2 Prompt 含已持久化决策与结构化人格、用户写入失败不 pre、模型/解析/回复落库失败不 post、post DB 失败不撤销回复、hook 异常/非成功 Outcome 隔离、Legacy 下生命周期仍执行但 Prompt 不变、同 turn 幂等、PartiallyCompleted 只暴露成功 Scope。
  - `GroupPersonaRuntimeSqlTest`（3）：真实 SQLite 成员独立状态/决策/事件/Replay、同 turnId 不交叉、同成员重复 hook 幂等、连续群 turn 独立更新。
- 回归：`:shared:compileKotlinMacosArm64`、`:shared:compileKotlinIosArm64`、`:shared:macosArm64Test`。


---

## 12. M2-E-Review-02 专项：群聊两阶段准备与组装（Group Pre Timing）

### 12.1 原问题

初始 M2-E 群聊真实调用链为：
`prepareGroupTurn（claim/批次/assembler.assemble，内部确定 activeMembers 并完成 Prompt 组装）→ Behavior pre（位于 executeGroupTurn 中，使用 prompt.activeMembers）→ requestGroupReply → persistGroupReply → post`。
因此 pre 决策虽已持久化，但最终 Prompt 已在 pre 之前组装完成，当轮群聊 PersonaContext 无法读到当轮 pre 决策（与私聊「pre → ContextBuilder → Prompt」不一致）。

### 12.2 拆分后的阶段职责（不改成员选择语义）

- 阶段 A · Resolve（`GroupPromptAssembler.resolveTurnPlan(request): GroupTurnPlan`，生产实现 `DefaultGroupPromptAssembler`）：
  原 `assemble` 内成员选择代码逐行抽出（log 唯一实现，不复制第二套）：读取群会话（`required("群会话读取")`）→ 解析 `session.members` → 内存名册/DB 名册回退 → `memberIds.mapNotNull { id -> opsById[id] ?: opsByName[id] }` → 禁言过滤（id/name）→ 权限守卫（全员无法解析 → `GroupMembersUnresolvedException`；全员禁言 → `GroupAllMutedException`）。**不读取/不组装任何 Prompt，不写库**。
  产出不可变 `GroupTurnPlan(groupId, sessionId=groupId, turnId, mode, isAuto, isTempGroup, session, members, activeMembers, triggerMessageIds)`；`activeMembers` 顺序与原实现完全一致；不含已渲染 Prompt 或未提交 Decision Draft。
- 阶段 B · Behavior Pre（`GroupChatEngine.executeGroupTurn`）：使用 `plan.activeMembers` 按稳定顺序逐成员调用 `invokeGroupPersonaHook(PRE)`（characterId=成员 id；sessionId=groupId；turnId=真实群 turnId；persistedMessageId=已持久化用户消息 ID 或 auto 的 `auto_trigger:<token>`；临时群跳过并记录诊断）；单个成员失败不阻断其他成员/群聊；失败不虚构决策。
- 阶段 C · Final Prompt Assembly（`GroupPromptAssembler.assemble(request, plan)`）：使用已确定 plan（session/activeMembers/isTempGroup），**不再重新选择成员**；V2+接线时 `PersonaContextProvider` 此时读取数据库已持久化的当轮 pre Decision（精确 characterId/groupId/turnId/phase=pre，effective 过滤 rejected），生成 `group.member.context`；Legacy 分支不调用 Provider，文本不变。
- 旧入口 `assemble(request)` 保留兼容：内部 `assemble(request, resolveTurnPlan(request))`，Prompt 与直接两步调用逐字节一致。
- 接口默认实现：`resolveTurnPlan` 默认返回 null、`assemble(request, plan)` 默认回退 `assemble(request)`，仅用于兼容未实现新方法的自定义测试 Assembler；真实 Default 实现二者；`GroupChatEngine` 若遇 plan==null 记录 `group_persona_pre_skipped:no_turn_plan` 并回退旧入口（生产不会发生）。

### 12.3 新时序（真实主路径）

```
用户消息落库 / AutoChatPlan 已持久化
  → claim 成功（ClaimDenied 提前返回：不 resolve、不 pre、不组装）
  → resolveTurnPlan（activeMembers 确定，权限 guards 抛原有异常）
  → 逐成员 Behavior pre（每人独立 characterId/decisionId；同一群 turnId；独立事务）
  → assemble(request, plan)：
        PersonaContextProvider 读取该成员当轮已持久化 pre Decision + Runtime + Definition + impressions
        → 最终 system 的 group.member.context
  → requestGroupReply（模型请求）
  → sendReplyAndCompleteTurn 成功（reply_persisted）
  → 实际 dialogue 发音成员 post
```

### 12.4 预算与异常语义

- Resolve 与 Final Assembly 各自在 `withChatStageTimeout("group","prompt_build", minOf(promptBuildBudgetMs, remaining()))` 内执行；pre 阶段位于两者之间（不计入 prompt_build stage 超时，但受整轮 turn budget 限制）。
- Resolve 抛出的 `GroupSessionUnavailableException` / `GroupMembersUnresolvedException` / `GroupAllMutedException` / `ChatStageTimeoutException` 由 `executeGroupTurn` 原有 catch 分支处理，与调整前一致（成员解析失败发生在任何 pre 之前，不产生成员决策）。
- 队列/ClaimDenied/Resume/Auto/Gift/Image 语义保持：它们都经由 `sendGroupMessage → executeGroupTurn`；ClaimDenied 在 prepare 内提前返回，不会进入 Resolve/pre/Assemble。

### 12.5 测试策略（Review-02 新增 9 条）

- 真实 SQLite（appleTest `GroupPersonaRuntimeSqlTest` +4）：
  A 双成员不同信号（amiya=playful → playful_defensive；blaze=insult → guarded/set_boundary/closed + global+session 两决策行）：Provider 读取时 DB 已有各成员 pre 行（amiya=1、blaze=2）；最终模型 system 中成员块各自包含自己的 DB 决策渲染且不交叉；不含 rejected/失败原因/未应用 Proposal；post 在回复落库后；事件↔决策双向一致；双 Replay Ok。
  B 规则命中变化：独立第二 SQLite 连接先将 amiya energy 调至 0.45（turn1 playful → 积极互动）再调至 0.10（新 turn2 → stay_silent_when_exhausted）；turn2 Prompt 使用最新决策（保持沉默/谨慎克制/平淡/封闭），不含过期的俏皮/外露内容；turn1 历史决策仍保留；外部能量事件 decisionId 为空；Decision↔Event 关联；Replay 一致。
  E 部分失败：触发器拒绝 blaze 的 behavior_decisions 插入 → amiya pre applied 进入 amiya 块；blaze pre DatabaseError、无决策/无状态（事务回滚）、blaze 块无行为段且不借用 amiya 决策；诊断安全码不含 secret/SQL；群聊仍成功（不谎称双方成功）。
  D 幂等：重复同 turn pre → AlreadyDecided；状态/事件/决策计数不变；Builder/Context 继续使用既有已持久化决策（同一 decisionId/content）。
- 调用顺序 Trace（commonTest `GroupPersonaContextIntegrationTest` +5）：
  C TraceStore/TracingAssembler/Provider/Client/Hooks 记录并严格断言：`message_persisted < claim_succeeded < members_resolved < pre_amiya/pre_blaze < persona_context_read < prompt_assembled < model_request < reply_persisted < post_amiya/post_blaze`；真实主路径不经过旧 `assemble(request)` 入口。
  D ClaimDenied：对已成功 turn 重复发送（userMessageAlreadyStored=true/同 turnId）→ 拒绝、发 ClaimDenied、无 pre/post/无新回复。
  F 成员选择对照：测试内保留原始选择算法 oracle（不进入生产），覆盖正常/顺序反转/按 id 禁言/按名禁言/部分成员缺失/6 成员（无上限截断，顺序稳定）/临时群/内存名册路径/DB 名册回退/全缺失抛 GroupMembersUnresolvedException/全禁言抛 GroupAllMutedException；断言 `resolveTurnPlan.activeMembers == oracle == assemble(request).activeMembers == assemble(request,plan).activeMembers`，且旧/新入口 Prompt 逐字节一致。
  Legacy 引擎级：V2 默认 false；接线 Provider 但 V2 off → Provider 0 次调用、无 Persona 段/无报告；pre 仍在最终组装前执行。
- 既有 M1 群聊双引擎/快照测试与全量回归保持通过（仅原有 7 条基线失败）。
