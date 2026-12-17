# 敲敲 M2-E-PersonaContext 与聊天链路集成进度记录

## 1. 初始 Git 基线

- Branch：main；HEAD：`532d3eb54f1a3a670a5a2e4ed13c20fd0dc8e1dd`（`feat(persona): implement M2-D behavior engine`，父 `f9bef0f`）；Schema：39。
- 初始工作区：仅 2 个受保护 untracked（`artifacts/prod-backup-20261215/`、`docs/敲敲-M1-Prompt基础设施整体架构审计.md`），staged 为空。
- 历史基线：M2-E 前全量 `:shared:macosArm64Test` 1232 tests / 7 既有失败；行为专项 78/78；macOS/iOS 编译通过。

## 2. 聊天链路审计（实际源码）

详细时序见 `docs/敲敲-M2-E-Design-01-PersonaContext与聊天链路集成设计.md` §1。要点：

- 私聊：`ChatEngine.sendMessage → runSendPipeline`。用户消息与 reply_turn 通过 `store.sendMessageAndCreateReplyTurn` 落库，随后 `getMessageById` 回读确认；`replyTurnId = TurnStateMachine.turnId(session.id, msgId)` = `private:<sessionId>:<msgId>`。领 lease 成功后进入 prompt 构建与模型循环。回复通过 `store.sendReplyAndCompleteTurn` 落库并确认后才 `responseStored = true`。图片管线独立但同样先落占位消息 + 回读/claim → prompt → `sendReplyAndCompleteTurn`。regenerate/continue 无新用户消息/turn，不接入。
- 群聊：`GroupChatEngine.sendGroupMessage → runTurn → executeGroupTurn`。非 auto 时先落用户群消息 + `group:<groupId>:<id>` reply_turn；gift/image 复用；auto 由 `runScheduledAutoTurn` 用持久化 plan token 与 turn id（`auto:<groupId>:<token>`）驱动、无用户消息。`prepareGroupTurn` 内 assembler 决定 `activeMembers` 并组装群提示词；`persistGroupReply` 通过 `sendReplyAndCompleteTurn` 落库一条 ai_json（含多成员发言）后 `responseStored=true`。
- 既有引擎缺少可直接调用的 Behavior/Persona 端口；因此新增 `PersonaBehaviorHooks` 与 `PersonaPromptContextProvider` / `GroupPersonaPromptContextProvider` 端口，默认 NONE（零行为变化），在真实持久化确认点接线。

## 3. 设计决策

1. **共享核心 + 双适配器**：`PersonaContextBuilder`（只读聚合 + 降级 + 来源追溯） + `PrivatePersonaContextAdapter` / `GroupPersonaContextAdapter`（映射私聊/群聊成员），Renderer 纯函数，独立于 PromptAssembler。
2. **不改 M1 默认注册表**：M1 封存测试对 7 段/13 段有精确断言 → 新增 `PersonaContextPromptSegments` 扩展注册表（private 7 新段 + group 1 新段），仅当装配器显式接线 Provider 且 V2 开启时使用；默认构造/Legacy 路径逐字节不变。
3. **Memory/Relationship/PLF/Knowledge 不双注入**：这些来源进入 `PersonaContext` 模型（用于来源追溯/诊断，以及未来 M2-F 收敛），但不放进私聊/群聊新增 Prompt 段；Prompt 仍由既有通道注入。关系数值（intimacy）不转为模型指令。
4. **pre/post 持久化点**：pre 仅在「用户消息事务已提交并读回 + lease 成功」之后；post 仅在 `sendReplyAndCompleteTurn` 成功之后。post 失败不撤销已保存回复；pre 失败不撤销用户消息；hooks 不抛异常到聊天（除 CancellationException）。
5. **群聊成员隔离**：每个成员独立 characterId、独立 Builder 调用、独立决策/状态（sessionId=群 ID，turnId=群 turnId，decisionId 由 Coordinator 生成）；临时群本阶段跳过 pre/post 写状态（diagnostic 记录），遵守总体设计「临时群只写 session」（避免写全局）。
6. **不新增 Schema 39 之后的 Migration**；不改 M1/M2-A~M2-D 已封存逻辑（仅消费其公开 API；未修改其文件）。
7. **V2 开关保持 false**；不接真实 LLM；语义信号端口默认 NONE。
8. **群聊 pre 在 prompt 组装之后**（activeMembers 由 assembler 决定）：当轮群聊 PersonaContext 不含当轮 pre 决策，作为明确限制记录；私聊 pre 在 assembler 之前，上下文可读到已持久化 pre 决策。
9. **失败降级**：所有可选源独立 try/catch + 过期/空白过滤 + provenance/diagnostics 安全码；Provider 失败回退基础 V2 system；Legacy 不调用 PersonaProvider。

## 4. 新增文件（13 = 生产 6 + 测试 5 + 文档 2）

生产：
1. `shared/src/commonMain/kotlin/.../domain/persona/context/PersonaContextModels.kt`
2. `shared/src/commonMain/kotlin/.../domain/persona/context/PersonaContextSources.kt`（含 `PersonaContextBuilder`、数据源端口、Db 关系源）
3. `shared/src/commonMain/kotlin/.../domain/persona/context/PersonaContextRenderer.kt`
4. `shared/src/commonMain/kotlin/.../domain/persona/context/PersonaContextPromptSegments.kt`
5. `shared/src/commonMain/kotlin/.../domain/persona/context/PersonaChatIntegration.kt`（Hooks/Adapters/Providers）
6. `shared/src/appleMain/kotlin/.../iosbridge/PersonaRuntimeWiring.kt`（生产接线 + impressions 复用）

测试：
7. `shared/src/commonTest/kotlin/.../domain/persona/context/PersonaContextPromptIntegrationTest.kt`（6）
8. `shared/src/commonTest/kotlin/.../domain/persona/context/GroupPersonaContextIntegrationTest.kt`（10）
9. `shared/src/appleTest/kotlin/.../domain/persona/context/PersonaContextBuilderSqlTest.kt`（18）
10. `shared/src/appleTest/kotlin/.../domain/persona/context/PrivateChatPersonaIntegrationTest.kt`（12）
11. `shared/src/appleTest/kotlin/.../domain/persona/context/GroupPersonaRuntimeSqlTest.kt`（3）

文档：
12. `docs/敲敲-M2-E-Design-01-PersonaContext与聊天链路集成设计.md`
13. `docs/敲敲-M2-E-PersonaContext与聊天链路集成进度记录.md`

## 5. 修改文件（8）

1. `shared/src/commonMain/kotlin/.../domain/chat/ChatEngine.kt`：构造参数 `personaHooks` / `onPersonaDiagnostic`（默认 NONE / 空）；文本/表情/礼物管线在用户消息持久化+claim 后调用 pre、在回复落库 `responseStored=true` 后调用 post；图片管线同样接入；PromptBuildRequest 传真实 `turnId=replyTurnId`。
2. `shared/src/commonMain/kotlin/.../domain/chat/ChatEngineProtocols.kt`：`PromptBuildRequest` 新增 `turnId: String = ""`（默认兼容）。
3. `shared/src/commonMain/kotlin/.../domain/chat/PrivatePromptAssembler.kt`：新增 `personaContextProvider`（默认 NONE）与 `personaEngineV2`；仅 V2 分支调用 Provider（5s stage timeout、异常降级），用扩展注册表装配并注入 `PersonaContextRenderer.privateSegmentValues`；新增 `lastPersonaContext`；Legacy 分支完全不调用。
4. `shared/src/commonMain/kotlin/.../domain/chat/group/GroupChatEngine.kt`：构造参数 `personaHooks` / `onPersonaDiagnostic`；executeGroupTurn 在 prepare 之后、模型请求前对 activeMembers 调用 pre（临时群跳过并诊断；auto 使用 `auto_trigger:<token>` 真实触发标识）；persistGroupReply 回复落库后对实际 dialogue 发言成员调用 post；prepare 传 `turnId=runtime.turnId`。
5. `shared/src/commonMain/kotlin/.../domain/chat/group/GroupPromptAssembler.kt`：`GroupPromptBuildRequest` 新增 `turnId`；新增 `personaContextProvider` / `personaEngineV2`；仅 V2 分支构建群成员 PersonaContext（5s timeout，失败降级）并注入 `group.member.context`；新增 `lastPersonaContexts`。
6. `shared/src/appleMain/kotlin/.../iosbridge/PrivatePromptWiring.kt`：构造生产 `PersonaRuntimeWiring`（复用 MemoryV2Pipeline / KnowledgeBaseService / PlfPromptPort / Impressions）；PrivatePromptAssembler 注入 `PrivatePersonaContextAdapter`。
7. `shared/src/appleMain/kotlin/.../iosbridge/ChatEngineBridge.kt`：ChatEngine 注入 `promptWiring.personaWiring.hooks` 与诊断回调。
8. `shared/src/appleMain/kotlin/.../iosbridge/GroupChatBridge.kt`：构造群聊 `PersonaRuntimeWiring`（可选来源 impressions + 关系只读列）；DefaultGroupPromptAssembler 注入 group provider；GroupChatEngine 注入 hooks；诊断回调为空实现。

未修改：M1 PromptAssembler/Parser/OutputContract/默认注册表；M2-A~M2-D 任何文件/Schema/迁移；Memory V2 管线实现；Legacy 模板与 OutputContract 协议；`prompt_engine_v2_enabled` 默认值。

## 6. 私聊集成结果

- 文本/表情/礼物：用户消息落库回读 + claim → pre；回复落库成功 → post。真实 DB 测试验证：pre 执行时用户消息可在 store 读回（isMe=true）；post 执行时 ai_json 回复可读回；turnId=`private:sess_1:<msgId>`；决策/事件/状态/Replay 一致；V2 开启且接线时 system 含 persona.traits/values/canon/behavior.decision（读到已持久化 pre 决策 playful_defensive）/state.emotion/state.energy，原始 privatePrompt 仍仅出现一次；Legacy 下 system 不含新段且 Provider 不被调用。
- 图片：占位图片消息落库 + claim → pre；回复落库成功 → post。
- regenerate/continue：未接入（明确限制，无新 turn 持久化点，不伪造 turnId）。

## 7. 群聊集成结果

- 手动/gift/图片管线：prepare 成功（成员解析、prompt 组装）→ 活跃成员逐个 pre（同一群 turnId，各自 characterId，sessionId=群 ID）；回复落库成功 → 仅实际 dialogue 发音成员 post。
- auto：无用户消息，pre 使用 `auto_trigger:<planToken>`（真实持久化计划 token；测试断言 store 无 isMe 消息）；turnId=`auto:<groupId>:<token>`。
- 临时群（`tmpgroup_*`）：跳过 pre/post，diagnostic `group_persona_pre_skipped:temp_group_session_only_deferred` / `group_persona_post_skipped:...`，回复仍正常。
- 真实 SQLite 测试：amiya/blaze 各自独立 character_state/events/decisions，同 turnId 不交叉；重复成员 pre 幂等（AlreadyDecided，无新状态/事件/决策）；连续群 turn 各自 revision 2→3、joy 0.10→0.20、每人 4 条决策（2 turn × pre/post）。
- 成员解析失败（GroupMembersUnresolvedException）：在 pre 之前失败，不执行任何成员决策、不伪造回复（测试覆盖）。

## 8. PersonaContextSource 集成情况

| 来源 | 状态 | 说明 |
|---|---|---|
| Definition | 已接入（必需） | CharacterDefinitionResolver；结构化优先；Legacy fallback 不重复注入原文 |
| Runtime Global/Session | 已接入（必需） | readGlobal/readSession 同一 nowMs；读时衰减视图 + revisions；失败不虚构 |
| BehaviorDecision | 已接入（必需） | listByTurn + phase 过滤；effective=applied/partially_applied/fallback 且内容合法；rejected 不进入 |
| Relationship | 已接入（可选） | operators.userRelation 只读（DbPersonaRelationshipSource）；intimacy 仅模型，不作为 Prompt 指令 |
| Memory V2 | 已接入（私聊生产接线 + 可选端口；群聊未接） | PrivatePromptWiring 复用 MemoryV2Pipeline（stable impression + personal + relationship）；群聊 PersonaContext 模型支持注入但生产 GroupChatBridge 未接 Memory（既有 GroupContextSource 仍 Empty） |
| impressions | 已接入（私聊+群聊生产接线） | ImpressionRepository.listForCharacter("operator", id, active/frozen)，过滤 rejected/空白/去重，排序确定性，上限 8 |
| PLF | 已接入（私聊生产接线 + 可选端口；群聊未接） | 复用 PlfPromptPort.systemSuffix；仅模型/溯源，Prompt 仍走既有 voice.plf |
| Knowledge | 已接入（私聊生产接线 + 可选端口；群聊未接） | 复用 KnowledgeBaseService；仅模型/溯源，Prompt 仍走既有通道 |

## 9. Prompt Segment 集成

- 私聊（仅 V2 + 接线）：persona.traits(25)、persona.values(26)、persona.canon(27)、behavior.decision(40)、state.emotion(45)、state.energy(46)、impression.context(65)，全部 required=false，带 maxChars，可被预算安全裁剪/整段丢弃；核心段 app.foundation/persona.identity/output.contract 保持 required 不受影响。
- 群聊（仅 V2 + 接线）：group.member.context(29, type=group, maxChars 1100)，成员按 characterId 稳定排序、块内一致。
- 默认构造（未接线）继续使用 M1 原注册表（7 段 / 13 段），M1 对照测试不变。
- Provider 失败/超时：扩展注册表 Persona 段为空被跳过（skipReason=empty），文本等同基础 V2 system；诊断不进入 Prompt。
- Report 稳定：includedIds 顺序固定；同输入重跑 system 逐字节一致（测试断言）。

## 10. pre / post 调用时机

- 私聊文本/表情/礼物：`runSendPipeline` 中 `userMessagePersisted=true` 且 `claim` 成功后（prompt build 前）调用 pre；`sendReplyAndCompleteTurn` 成功、`responseStored=true` 与事件后调用 post。
- 私聊图片：占位消息落库+claim 后 pre；图片回复 `sendReplyAndCompleteTurn` 成功后 post。
- 群聊手动/gift/图片：`executeGroupTurn` 内 `prepareGroupTurn` 返回后、`requestGroupReply` 前 pre；`persistGroupReply` 回复落库+`responseStored=true`+事件后 post（仅对话发言成员）。
- 群聊 auto：同上，persistedMessageId=`auto_trigger:<planToken or turnId>`，turnId=`auto:<group>:<token>`。
- 所有 turnId/persistedMessageId 均来自真实引擎对象（replyTurnId / msgId / aiMsgId / plan token），不伪造。

## 11. 失败路径

已注入并验证：
- 用户消息保存失败（FaultyStore 抛异常）→ pre/post 均不执行、无决策/状态/消息。
- 模型请求抛异常（StreamingClient 抛）→ pre 执行、用户消息保留、pre 状态保留、无回复、post 不执行。
- 解析/Codec 抛异常（Parser 异常）→ pre 执行、无 ai_json、post 不执行。
- AI 回复入库失败（sendReplyAndCompleteTurn 返回 false）→ pre 执行、无回复、post 不执行、仅 pre 决策。
- post 阶段 DB 失败（触发器阻止 behavior_decisions 写入）→ 回复保留、聊天成功、诊断 `persona_post_database_error`、无 post 决策。
- hooks 抛异常（私聊/群聊 pre/post 均抛）→ 聊天/群回复仍成功；诊断 `persona_pre_failed:RuntimeException` 等（不含异常 message/路径/secret）。
- hooks 返回 DatabaseBusy Outcome → 聊天成功；诊断 `persona_pre_database_busy` / `persona_post_database_busy`；无状态写入。
- 群聊成员解析失败 → prepare 抛 GroupMembersUnresolvedException，无 pre/post、无回复、无决策。
- PartiallyCompleted：session UPDATE 触发器 ABORT → global applied + session rejected(database_error, applied_event_ids=[])：ContextBuilder 仅 effective(global) 渲染一次；rejected 内容/根因不进入 Prompt；session 状态行不存在（事务回滚）；重复 pre 同 turn → AlreadyDecided 不重跑。
- 同 turn 重复 pre/post → AlreadyDecided，状态/事件/决策计数不变。
- 可选源异常/过期/空白/超长 → 独立降级 + provenance/diagnostics；诊断不含异常 message/路径。

## 12. 测试结果

新增 M2-E 测试 49 条全部通过：
- `PersonaContextPromptIntegrationTest`：6/6
- `GroupPersonaContextIntegrationTest`：10/10
- `PersonaContextBuilderSqlTest`：18/18
- `PrivateChatPersonaIntegrationTest`：12/12
- `GroupPersonaRuntimeSqlTest`：3/3
全量 `:shared:macosArm64Test`：**1281 tests completed, 7 failed**（1232 基线 + 49 新增；7 条失败逐一相同：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败、无删除/跳过/放宽断言）。
编译：`:shared:compileKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` 通过。
说明：macOS arm64 为真实 NativeSqliteDriver 运行；iOS 仅编译通过，未在 iOS Simulator/真机运行（无可用 runtime，且按要求不安装 App）。

## 13. 独立审计

- 自检（同一 Agent）：重读全部修改与新增代码，检查调用链时序、失败路径、幂等、Scope 隔离、Prompt 顺序、Legacy 不变、数据安全。
- 独立复核（同一 Agent 的只读复核流程，非外部第二方审计）：逐项核对 A 调用链（用户消息先落库→pre；回复落库→post；重复/取消/流式异常不触发 post）、B 上下文构建（Resolver/Repository/持久化决策/可选源/来源追踪/Scope 隔离）、C Prompt 集成（PromptAssembler 未改、Persona 段稳定、预算、Legacy、V2 默认 false）、D 群聊（成员独立上下文、多角色不重复应用、auto 来源、不泄露私人数据）、E 故障恢复、F 数据安全（无新 DB 真相源、无新 Migration、正式数据未触碰）。结论：无 P0/P1/P2。
- 修复轮数：开发自检期间 0 轮跨大类修复（属于实现内联调试：测试期望/接线细节）；独立复核后 0 轮。自检与独立复核均由同一 Agent 完成。

## 14. P0–P3 清单

- 无 P0/P1/P2。
- P3（明确限制，非阻塞）：
  1. ~~群聊当轮 PersonaContext 不含当轮 pre 决策（pre 在 prompt 组装后；activeMembers 由 assembler 内部决定）~~ → 已在 M2-E-Review-02 修复（Resolve → pre → Final Assembly，见 §18）。
  2. 临时群 `tmpgroup_*` 跳过 pre/post 状态/决策写入（未实现 session-only 决策路径）；群聊只读 PersonaContext 仍可注入成员信息。
  3. regenerate / continue 不接入 Behavior 生命周期（无新 turn 持久化点）。
  4. iOS 群聊既有 `GroupContextSource` 仍为 Empty（群聊 Memory V2/关系/知识未走该通道）；群聊 PersonaContext 可选源当前仅 impressions + 关系列；Memory/PLF/Knowledge 群聊未接（模型与端口已留）。
  5. rejected 终态不可重开；失败 Scope 重试需新 turnId（无 retry token/Migration）。
  6. 语义信号未接真实 LLM（signalProvider NONE）；真实聊天默认无 LLM 语义信号，规则仅按 definition/状态基线给出保守内容与提案。
  7. pre hook 在聊天协程内同步执行 Coordinator（含最多 2 轮重算）；极端 DB 卡顿耗时受上界限制但不设独立超时；post/pre 失败均不阻断聊天。
  8. V2 开关保持 false；M2-E 完成不等于正式开放 V2；需要独立 V2 启用验收（报告消费者、对照测试、实机验证）。
  9. 平台验证范围：macOS arm64 真实运行；iOS 仅编译；Android/JVM/iOS Simulator 未运行；未做真机/实机测试。
  10. 其他 M2-D 既有 P3（绝对目标近似、跨 scope 非跨表原子等）保持不变。

## 15. 跨平台验证限制

- 本地 shared 仅启用 iosArm64 / iosSimulatorArm64 / macosArm64（无 Android/JVM target）；Xcode 无可用 iOS Simulator runtime；本阶段不安装真机 App（用户实机为正式版「敲敲」）。
- 因此：macOS arm64 NativeSqliteDriver 真实执行全部 49 条新测试（含真实 SQLite 并发/回滚/Replay 场景）；iOS arm64 仅编译；不声称 iOS/Android 运行通过。

## 16. M2-E 最终验收

**CONDITIONAL PASS**：核心集成完成（私聊/群聊真实调用链审计与接线、pre/post 持久化时序、PersonaContextBuilder/Adapters/Renderer、Prompt Segment 集成、可选源复用与降级、多 Scope 部分成功处理、真实 SQLite 集成测试全部通过），无 P0/P1/P2；仍有明确限制（见 §14 P3：群聊 pre 顺序、临时群 session-only、群聊 Memory/PLF/Knowledge 通道、rejected 重试、无真实 LLM、V2 默认关闭、平台验证范围）。未 Commit/Push/Tag，未进入下一阶段，等待用户审查。

## 17. 后续全局启用 V2 的前置条件

1. 决策是否在正式用户上开启 `prompt_engine_v2_enabled`（单独验收，不在 M2-E 内做）。
2. V2 开启时私聊扩展注册表 new 段 + 生产 wiring PersonaContext（含 Memory/Knowledge/PLF 来源耗时预算）需要实机性能/时延验证；当前 Persona 读取有 5s stage 超时与降级。
3. 群聊 V2 若开启：需确认 `group.member.context` 的成员信息在群聊模板中的重复度与 token 预算（当前 maxChars 1100）；补齐群聊 `GroupContextSource` 真实实现或明确保持 Empty；处理 auto/临时群策略。
4. 实机运行验证（iOS 真机/模拟器）与 V2 输出对照/回放；报告消费者与隐私审查。
5. 若需要失败 Scope 自动重试：设计 retry token / 新 turn 映射（可能需要 Migration，需单独评审）；当前明确不支持自动重试 rejected Scope。


---

## 18. M2-E-Review-02：Group Pre Timing Review

### 18.1 原始调用链

`sendGroupMessage → runTurn → executeGroupTurn → prepareGroupTurn（claim → 防抖/批次 → assembler.assemble：内部确定 activeMembers 并完成最终 Prompt 组装）→ Behavior pre（executeGroupTurn 内、使用 prompt.activeMembers）→ requestGroupReply → persistGroupReply（回复落库成功后 post）`。

### 18.2 原问题

- activeMembers 在 `DefaultGroupPromptAssembler.assemble` 内部（原第 317-338 行：群会话读取 → 名册解析/回退 → 禁言过滤 → 权限守卫）确定；prompt 主体随后在同一 `assemble` 内完成。
- pre 在 assemble 返回之后执行 → 当轮 pre 决策虽持久化，但最终 system 的 `group.member.context` 已在此前由 PersonaContextProvider 读取生成，无法包含当轮 pre 决策（与私聊「pre → ContextBuilder → Prompt」顺序不一致）。M2-E 最终报告与设计 §9 P3-1 已如实记录该限制。

### 18.3 activeMembers 解析位置（调整前）

`DefaultGroupPromptAssembler.assemble` 开头（`GroupPromptAssembler.kt` 原 309-338 行）；依赖：`ChatStore.getSession(groupId)`、`GroupContextSource.inMemoryOperators()`、`GroupExtras.allOperators()`、`session.mutedMembers`；顺序 = `session.members.split(",")` 的 `mapNotNull` 解析顺序经禁言过滤（不做重新排序/截断）。

### 18.4 拆分后的阶段职责

- 阶段 A · Resolve（`GroupPromptAssembler.resolveTurnPlan(request): GroupTurnPlan`）：原成员选择代码逐行抽出为**唯一实现**（不复制第二套算法）；只读群会话/名册/禁言，执行原权限守卫异常；产出不可变 `GroupTurnPlan(groupId, sessionId=groupId, turnId, mode, isAuto, isTempGroup, session, members, activeMembers, triggerMessageIds)`；不组装 Prompt、不写库、不含未提交 Draft。
- 阶段 B · Behavior pre（`GroupChatEngine.executeGroupTurn`）：使用 `plan.activeMembers` 逐成员 pre（独立 characterId、真实 group sessionId、同一真实 turnId、真实 persistedMessageId 或 auto_trigger:<token>；临时群跳过并诊断；单成员失败不阻断）。
- 阶段 C · Final Assembly（`GroupPromptAssembler.assemble(request, plan)`）：使用 plan 的 session/activeMembers/isTempGroup，不再重新选择成员；PersonaContextProvider 此时读取 DB 中当轮已持久化 pre Decision（characterId/groupId/turnId/phase=pre；effective 过滤 rejected）；Legacy 不调用 Provider。旧入口 `assemble(request) = assemble(request, resolveTurnPlan(request))` 保留兼容；接口默认方法仅兼容自定义测试 Assembler。

### 18.5 修改文件（本任务）

- `shared/src/commonMain/kotlin/.../domain/chat/group/GroupPromptAssembler.kt`：新增 `GroupTurnPlan`；接口新增 `resolveTurnPlan`（默认 null）与 `assemble(request, plan)`（默认回退旧入口）；`DefaultGroupPromptAssembler` 抽出 `resolveTurnPlan` 唯一实现，`assemble(request, plan)` 使用计划不再选人，旧 `assemble(request)` 委托两步；`require(plan.groupId == request.groupId)` 防错配。
- `shared/src/commonMain/kotlin/.../domain/chat/group/GroupChatEngine.kt`：`prepareGroupTurn` 改为只做 claim/防抖/批次/构建请求/调用 `resolveTurnPlan`（不再 assemble），返回私有 `PreparedGroupTurn(request, plan)`；`executeGroupTurn` 顺序改为 prepare →（plan!=null）逐成员 pre → `assemble(request, plan)` → `requestGroupReply` → `persistGroupReply`（post）。pre 触发标识计算使用 `prepared.request` 与 runtime；plan==null 时记录 `group_persona_pre_skipped:no_turn_plan` 并回退旧入口（仅自定义 Assembler，生产不触发）。
- 测试：`GroupPersonaContextIntegrationTest.kt` +5（trace 顺序、ClaimDenied 幂等、成员选择 oracle 对照、权限守卫/名册回退、Legacy 引擎路径）；`GroupPersonaRuntimeSqlTest.kt` +4（当轮 pre 进入当轮 Prompt、规则命中变化、部分失败、重复 pre 幂等 + 既有决策读取）。
- 文档：本进度记录 §18、设计文档 §12 及 P3/限制条目状态更新。
- 未新增测试文件；未修改私聊链路、M2-D 模型/幂等/终态、M1 核心、Legacy Prompt、V2 默认开关、Schema/Migration、群聊 Memory/PLF/Knowledge 接入。

### 18.6 调整后的时序图

```
用户消息落库 / AutoChatPlan 持久化
  → claim 成功（ClaimDenied 提前返回）
  → resolveTurnPlan（activeMembers 确定；原守卫异常仍在此抛出）
  → 逐成员 Behavior pre（独立事务/decisionId；同一群 turnId；失败隔离）
  → assemble(request, plan)：
        PersonaContextProvider 从 DB 读取当轮已持久化 pre 决策 + Runtime + Definition + impressions
        → system group.member.context
  → requestGroupReply（模型请求）
  → sendReplyAndCompleteTurn 成功
  → 实际 dialogue 发言成员 post
```
（Resolve 与 Final Assembly 各自包在 `prompt_build` stage 上限内；pre 位于两者之间，受整轮 turn budget 约束。）

### 18.7 activeMembers 前后对照结果

- 生产仅保留一份算法（Resolve 内），对照 oracle 仅存在于测试文件内。
- 对照用例全部一致：正常 `amiya,blaze`；顺序反转 `blaze,amiya`（保持 session.members 顺序）；按 id 禁言 `amiya`；按姓名禁言 `煌`；部分成员缺失 `amiya,ghost,blaze` → 解析出 `amiya,blaze`；6 成员全保留且顺序稳定；临时群 `tmpgroup_1`；全部成员无法解析 → `GroupMembersUnresolvedException`；全员禁言 → `GroupAllMutedException`；内存名册路径（extras 空）；DB 名册回退路径（内存空）。
- 断言：`resolveTurnPlan.activeMembers == legacyOracleActiveMembers(...) == assemble(request).activeMembers == assemble(request, plan).activeMembers`；旧入口与两步入口 Prompt `apiMessages` 逐字节一致。M1 既有群聊快照/双引擎测试保持通过。

### 18.8 当轮 Decision 进入 Prompt 的真实 DB 证据

- 真实临时 SQLite + 真实 `DefaultPersonaBehaviorHooks/Coordinator/Builder/GroupPersonaContextAdapter` + `DefaultGroupPromptAssembler`（V2=true，Provider 接线）+ 假模型捕获请求。
- 双成员不同信号：amiya=user_playful(0.9, LLM) → pre 决策 content `playful_defensive/expressive/open`（ruleHits 含 playful_teasing），1 条 global 决策；blaze=user_insult(0.9, LLM) → pre 决策 content `guarded/set_boundary/closed`（ruleHits 含 insult_boundary），按 D-3 拆分 global+session 两条决策（global 应用 emotion anger+social battery，session 应用 tension）。
- Provider 读取时 DB 行数快照：`amiya=1,blaze=2`（说明读取发生在 pre 持久化之后，且来自数据库行而非内存 Draft）。
- 最终 system：amiya 成员块含 `俏皮中带一点防备`/`情绪外露`/`joy 0.1`；blaze 块含 `谨慎克制`/`明确设定边界`/`封闭、保护自己`/`anger 0.11`；均标注 `【本轮行为决策`；Prompt 不含 rejected/failure_reason/proposal/delta 等内部字段。
- 独立再用 Builder 对该 turn 构建：`effectiveDecisions` 的 decisionId/content 与 DB 行一致（blaze 两条同内容 scope 行渲染一次）；事件↔决策双向关联；两名成员 `verifyGlobalConsistency` / blaze `verifySessionConsistency` 均 Ok。
- 规则命中变化（Test B）：独立第二连接先写 amiya energy=0.45（turn1 play→turn1 决策 playful_defensive，Prompt1 含俏皮、不含保持沉默）；派生第二连接再写 energy→0.10（rev3），新真实 turn2 pre 命中 stay_silent_when_exhausted（intent=stay_silent/guarded/none/flat/closed），Prompt2 amiya 块含 `保持沉默`/`谨慎克制`/`平淡、少情绪波动`/`封闭、保护自己`，不含 `俏皮中带一点防备`/`情绪外露`；turn1 历史决策保留；外部 energy 事件 decisionId 为空；turn2 决策事件关联正确；`verifyGlobalConsistency("amiya", t0+1)` Ok。

### 18.9 双成员隔离测试

- 信号 Provider 按 characterId 返回不同信号；每个成员独立 Coordinator 调用/独立 decisionId/独立 state/events；Prompt 中 amiya 块不含 blaze 的 `明确设定边界/谨慎克制`，blaze 块不含 amiya 的 `俏皮中带一点防备/情绪外露`。
- 成员块渲染排序按 characterId 稳定；Builder/适配器仍只按自身 characterId 查询（未改）。
- 既有 `PersonaContextBuilderSqlTest` 群适配器隔离用例与 `GroupPersonaRuntimeSqlTest` 原有成员独立状态用例保持通过。

### 18.10 Legacy Regression

- `prompt_engine_v2_enabled` 默认仍 false；Legacy 引擎级测试（V2=false、Provider 已接线）断言 Provider 调用 0 次、无 `group.member.context`/无报告，pre 仍在最终组装之前执行；默认 `DefaultGroupPromptAssembler` 旧行为不变（M1 群聊双引擎/快照与全量测试通过情况见 §18.11）。
- 私聊链路未改动；M1 PromptAssembler/Parser/OutputContract/默认注册表未修改。

### 18.11 测试结果（Review-02 后）

- 新增 Review-02 测试 9 条全部通过：`GroupPersonaContextIntegrationTest` 15/15（原 10 + 新 5）；`GroupPersonaRuntimeSqlTest` 7/7（原 3 + 新 4）。
- M2-E 全部新增测试合计 **58/58**（PersonaContextBuilderSqlTest 18、PersonaContextPromptIntegrationTest 6、PrivateChatPersonaIntegrationTest 12、GroupPersonaContextIntegrationTest 15、GroupPersonaRuntimeSqlTest 7）。
- 全量 `:shared:macosArm64Test`：**1290 tests completed, 7 failed**（1281 基线 + 9 新增；7 条失败逐一为 GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败、无删除/跳过/放宽断言）。
- 编译：`:shared:compileKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` 通过（iOS 仅编译，未运行）。

### 18.12 P0–P3 遗留问题（Review-02 后）

- 无 P0/P1/P2（原 P1「群聊 pre 在最终 Prompt Assembly 之后」已修复并有真实 DB/Prompt/Trace 证据）。
- P3（保留或新增，均非阻塞）：
  1. Resolve 与 Final Assembly 各有独立 `prompt_build` stage 预算；pre 阶段不在该 stage 超时内（受整轮 turn budget 限制）。
  2. 自定义 `GroupPromptAssembler` 实现未覆盖 `resolveTurnPlan` 时（返回 null）走兼容回退并跳过 pre（诊断 `group_persona_pre_skipped:no_turn_plan`）；生产 Default 永远返回计划。
  3. 临时群仍跳过 pre/post 状态/决策写入（未实现 session-only），成员选择/Prompt 组装语义未变。
  4. regenerate/continue 不接入；群聊 Memory/PLF/Knowledge 未额外接入（既有 GroupContextSource 仍 Empty）；rejected 终态无自动重试；无真实 LLM 语义信号；V2 默认关闭；iOS/Android/Simulator 运行未验证（macOS 真实运行）。
  5. 群聊成员 `activeMembers` 本身无数量上限截断（沿原算法）；6 成员顺序保留用例已覆盖。

### 18.13 是否达到 M2-E 封存条件

达到：核心时序问题已修复（activeMembers 解析在 pre 前、pre 在最终 Prompt 组装前、Provider 从 DB 读取当轮已持久化 pre 决策、决策进入对应成员上下文且严格隔离），成员选择语义未改变，Legacy 兼容与 V2 默认开关不变，58 条 M2-E 测试全部通过、全量 1290/7 无新增失败、macOS/iOS 编译通过，无 P0/P1/P2。M2-E 最终验收维持 **CONDITIONAL PASS**（限制见 §18.12 P3 与 §15 平台验证范围）；建议进入 M2-E-Seal-01（需用户另行授权；本次未提交）。
