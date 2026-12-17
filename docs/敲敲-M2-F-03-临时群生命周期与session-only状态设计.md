# 敲敲 M2-F-03：临时群生命周期与 session-only 状态设计

- 项目：敲敲 iOS（KnockKnock）
- 基线：`main` @ `a21479d`（M2-F-02 封存；Schema 39）
- 依据：`docs/敲敲-M2-F-01-PersonaRuntime技术债与限制审计.md` P3-03（受保护只读）
- 范围：统一临时群生命周期/识别入口、session-only Persona pre/post 与清理服务
- Schema：不变（仍 39；仅新增 SQLDelight 查询文件，不新增表/不新增 Migration）

## 1. 现状与目标

M2-E 及之前：`tmpgroup_*` 会话跳过全部 Persona pre/post（诊断 `temp_group_session_only_deferred`），临时群没有生命周期状态、没有 session-only 状态/决策，也没有临时群 Persona 数据清理接口；识别直接散落使用 `startsWith("tmpgroup_")`；删除临时群只清聊天消息/会话，不处理可能存在的 Persona session 数据。

M2-F-03 目标：
1. 统一 `TempGroupLifecycle` 识别与状态定义（ACTIVE / EXPIRED / ENDED / NOT_TEMP_GROUP）与策略（sessionOnly、不写 global、不读私聊可选来源）。
2. 临时群在活跃状态下执行 pre/post，但 BehaviorDecision 严格 session-only：只写 `character_session_state` 与 session scope 决策/事件；绝不写 `character_state`（global 快照）、global 决策/事件。
3. 结束/过期后停止 pre/post；聊天本身仍可完成（Persona 不影响聊天）。
4. 提供可审计、可恢复（事务原子 + 幂等可重试 + dry-run）的 session-only 数据清理；`deleteTempGroup` 会话删除后自动清理；批量清理只处理 ended/expired 的临时群。

## 2. 生命周期语义（应用层；无 Migration）

- 识别：`TempGroupLifecycle.isTempGroup(sessionId)` 委托 `TempGroupIds.isTempGroup`（`tmpgroup_` 前缀）；`group_` / `session_` 永不命中。
- 状态：
  - `NOT_TEMP_GROUP`：非临时群。
  - `ENDED`：临时群会话行不存在（既有 `deleteTempGroup` 删除会话后的状态）。
  - `EXPIRED`：会话存在且 `lastTime > 0`，`nowMs - lastTime > ttlMs`（默认 `DEFAULT_TTL_MS = 24h`，可显式传 ttlMs）。
  - `ACTIVE`：会话存在且未超过 TTL；`lastTime <= 0` 的旧数据无时间信息，按 ACTIVE 兼容。
- 时间基准：`lastTime` 视为最后活跃时间；**在 `runTurn` 用户消息落库之前固化本轮临时群生命周期状态**，避免过期临时群因新消息更新 `lastTime` 而在同一轮被“复活”后写入 Persona 状态。活跃群正常刷新 lastTime；已过期群本轮 pre/post 跳过（诊断 `temp_group_expired`），聊天仍继续。
- 策略：`PersonaPolicy(sessionOnly=true, writesGlobalState=false, allowPrivateOptionalSources=false)`；仅 ACTIVE 的临时群允许 Persona hooks（`allowsPersonaHooks`）。

## 3. session-only Coordinator 语义

`BehaviorDecisionCoordinator.Request` 增 `sessionOnly: Boolean = false`（普通私聊/群聊默认 false，零行为变化）。当 `sessionOnly=true`：
- 必须传非空 `sessionId`，否则返回 `InvalidRequest("SESSION_REQUIRED_FOR_SESSION_ONLY")`，不写任何表。
- BehaviorEngine 仍读取 Definition/Global/Session Runtime（读取 global 仅用于规则求值，不产生写入）并产出 Draft content/ruleHits。
- 提案过滤：仅保留 session scope 提案（`tension` / `temp_emotion`）；global 提案（emotion/energy/social_battery）不进入 StateUpdater、不记录在 `state_proposal_json`、不应用、不产生 global 事件。
- StateUpdater 仅基于过滤后的 session 提案计算/校验/dry-run；`validation.notes` 追加 `"session_only"` 供审计。
- 查询已有决策时忽略 global scope；无状态请求也写 `scope=SESSION` 的决策行（不写 GLOBAL）；重算/幂等/终态/CAS/BUSY/PartiallyCompleted 等机制沿用既有 Coordinator 路径。
- 应用仅调用 `applySession`（单事务：状态 + session 事件 + session 决策终态 + applied_event_ids 关联）；绝不调用 `applyGlobal`。

## 4. 群聊引擎接线

- `invokeGroupPersonaHook`：移除临时群早退；事件 `surface = temporary_group`（普通群仍 `group`，私聊仍 `private`）；`sessionId=groupId`、真实 turnId/persistedMessageId 不变。
- `DefaultPersonaBehaviorHooks`：`sessionOnly = (event.surface == SURFACE_TEMPORARY_GROUP)` 传给 Coordinator。
- `GroupChatEngine.executeGroupTurn`：
  - 本轮临时群状态 `tempGroupStateForTurn` 来自 `runTurn` 在用户消息落库前固化的状态（回退到 prepare 的 plan.session 状态）。
  - 非 ACTIVE（EXPIRED/ENDED）→ 跳过 pre，诊断 `group_persona_pre_skipped:temp_group_<state>`；跳过 post，诊断 `group_persona_post_skipped:temp_group_<state>`；聊天/回复落库仍正常完成。
  - ACTIVE → 对 `plan.activeMembers` 逐成员 pre、对实际 dialogue 发言成员逐成员 post；所有调用仍遵守单成员失败隔离与安全诊断。
- 普通 `group_*` 与私聊路径时序/语义不变；Legacy Prompt 文本不变；V2 默认 false 不变；临时群可选上下文继续遵守 M2-F-02 策略（temporary_group 仅接受显式 public_group/public_group_context，不注入私聊 Memory/PLF/Knowledge）。

## 5. 清理服务（审计/恢复）

新增 `TempGroupCleanup.sq`（仅查询，不改表）与 `TempGroupLifecycleService(db, ttlMs)`：
- `purgeSessionOnlyData(sessionId, nowMs, dryRun=false, forceActive=false): TempGroupCleanupReport`
  - 非临时群 → `eligible=false, reason=not_temp_group`，不删除任何行。
  - ACTIVE 且未 force → `eligible=false, reason=session_active`，不删除。
  - ENDED / EXPIRED → 在单 `transactionWithResult` 中统计并（非 dryRun 时）删除精确匹配该 sessionId 的：
    - `character_session_state`；
    - `character_state_events`（`scope='session'`）；
    - `behavior_decisions`（`scope='session'`）。
    绝不触碰 `character_state`、global 事件、global 决策、`character_definitions`、聊天/记忆/私聊 session 数据。
  - 报告字段：state、dryRun、eligible、reason、counted/deleted(state/events/decisions)、`globalRowsTouched=false`、`auditLine()`（不含私人内容/异常 message/SQL/路径）。
  - 失败整体回滚；重复执行幂等（第二次 counted/deleted=0）；dry-run 只统计。
- `sweepExpired(nowMs, dryRun=false): TempGroupSweepReport`
  - 扫描三张表里 `tmpgroup_` 前缀 session 数据候选，逐 session 检查 chat_sessions lastTime/存在性：只清理 ENDED/EXPIRED，跳过 ACTIVE；非 tmpgroup 前缀进 skippedNotTemp；逐 session 独立事务；幂等。
- `GroupChatBridge.deleteTempGroup`：在既有删除临时群消息/会话逻辑成功、会话行确认不存在后，调用 `purgeSessionOnlyData(ended)`；若清理抛异常返回可重试错误（会话已删除，清理幂等可重试），不影响记忆表既有红线。

## 6. 不做/边界（P3 保留）

- 不新增 Schema/Migration；不持久 createdAt/endedAt/owner/visibility/cleanup audit 表（若后续需要可靠跨设备生命周期/TTL 审计，按 M2-F-01 §14 另立 Migration 设计并在隔离副本验证）。
- 既有 Legacy `TempGroupPrivateContextBuilder` 不改（Legacy Prompt 不变）；临时群 legacy 私聊背景块的访问控制/收敛仍归后续 Beta 隐私评审。
- 群聊/临时群 Memory/PLF/Knowledge 实际接入、regenerate/continue/rejected retry、pre 超时/LLM 信号、报告/预算、敲敲β/数据恢复、V2 启用分别归 F-04~F-08。
- Android/JVM/Simulator/真机未运行验证；macOS 真实运行。

## 7. 测试策略

- commonTest `TempGroupLifecycleTest`（3 条）：生命周期状态/边界/TTL/策略；活跃临时群 pre/post 使用 temporary_group surface；过期临时群跳过 pre/post 但聊天完成。
- appleTest `TempGroupSessionOnlySqlTest`（5 条，真实 SQLite + 群聊引擎）：sessionOnly insult 只写 session state/事件/决策；仅 global 提案时只写无事件 session 决策；缺 sessionId 拒绝且普通 private/global 数据不受影响；清理服务 ended/expired/active/dry-run/幂等/sweep/非临时群拒绝且 global/private 数据完好；真实引擎活跃临时群 session-only pre/post 与过期跳过。
- 既有 M2-E 临时群用例更新为 F-03 行为（临时群执行 session-only hooks）；全量回归对照既有 7 条失败。
