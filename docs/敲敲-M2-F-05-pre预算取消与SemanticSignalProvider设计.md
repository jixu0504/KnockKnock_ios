# 敲敲 M2-F-05：pre 预算、取消与 SemanticSignalProvider 设计

- 基线：`main` @ `eb6a218`（M2-F-04 封存；Schema 39）
- 依据：`docs/敲敲-M2-F-01-PersonaRuntime技术债与限制审计.md` P3-03/P3-07（受保护只读）
- 范围：pre 阶段整轮预算内约束、语义信号受限 Provider、超时/失败回退、取消不写边界
- Schema：**不变（39，无 Migration）**；不改变 Legacy Prompt / V2 默认 false。

## 1. pre 预算模型

新增 `domain/persona/context/PersonaPreBudget.kt`：
- `PersonaPreBudgetPolicy(maxPreBudgetMs=1500, signalBudgetMs=600, minRuleReserveMs=100, minStartThresholdMs=25)`。
- 有效 pre 预算 = `min(配置 pre 上限, 引擎剩余整轮预算)`；配置项：
  - `ChatEngineConfig.personaPreBudgetMs` 默认 1500；
  - `GroupChatEngineConfig.personaPreBudgetMs` 默认 1500。
- `PersonaTurnEvent.preBudgetMs: Long?`：由引擎在 pre 调用点计算并传入；null 时 hooks 使用策略上限（兼容旧测试/直接调用）。
- 私聊 `ChatEngine`：把整轮计时起点 `turnStartedAt` 前移到 `runSendPipeline` 的 try 起始（在用户消息持久化/claim/pre 之前），使 pre 时间也计入整轮预算；图片管线新增同样起点；pre 调用传 `min(config.personaPreBudgetMs, 剩余整轮预算)`。
- 群聊 `GroupChatEngine`：`executeGroupTurn` 已有整轮 `turnStartedAt/remaining()`，pre 逐成员调用传 `min(config.personaPreBudgetMs, remaining())`。
- post 不消耗 pre 预算、不在 pre 预算内取消，保持「回复成功后尽量结算」的既有 M2-E 语义。

## 2. Hooks 的预算/回退/取消边界

`DefaultPersonaBehaviorHooks` 新增可选 `preBudgetPolicy`（默认策略；既有 3 参构造兼容）：
1. **身份/请求校验**保持原样（缺 characterId/turnId/persistedMessageId → skipped:missing_identity，不写表）。
2. **启动阈值检查**：pre 有效预算 `< minStartThresholdMs(25ms)` → 诊断 `persona_pre_skipped:budget_exhausted`，直接返回 `Outcome.Skipped("pre_budget_exhausted")`；不调用语义 Provider、不调用 Coordinator、不写任何表。
3. **语义信号阶段**：
   - 预算 = `min(signalBudgetMs, max(0, effectivePreBudget - minRuleReserveMs))`；为规则至少保留 100ms（当总预算 > 100ms 时）。
   - 未接 Provider（`PersonaSignalProvider.NONE`）→ 不调用，保持零行为变化。
   - 预算 ≤ 0 → 诊断 `persona_pre_signal_fallback:budget`，语义状态置 FAILED，空信号，继续规则回退。
   - 使用 `withTimeoutOrNull(signalBudget)` 调用（`PersonaSignalProvider.signals` 现为 suspend）；超时 → 诊断 `persona_pre_signal_fallback:timeout`、语义层 FAILED、空信号；Provider 抛异常（非取消）→ `persona_pre_signal_fallback:<SimpleName>`、语义层 FAILED、空信号；**规则路径仍继续**，聊天不被阻断。
   - 外部取消（父协程取消）→ `CancellationException` 原样向上传播；在信号阶段取消不进入 Coordinator，不写任何表。
4. **信号后总预算检查**：`effectivePreBudget - elapsed <= 0` → 诊断 `persona_pre_skipped:budget_exhausted`，返回 Skipped，不启动 Coordinator 事务/重算。
5. **Coordinator 调用**：传入 `remainingBudgetMs = { effectivePreBudget - elapsed }`；语义层状态 OK/FAILED 如实传递，超时/失败时 LLM 来源信号被 Gate 拒绝、规则仍按输入文本/已接受信号执行。
6. 诊断输出只含稳定码（如 `persona_pre_signal_fallback:timeout`、`persona_pre_skipped:budget_exhausted`、`semantic_signal_rejected:<code>`），不含用户文本/异常 message/模型原文。

## 3. Coordinator 安全预算检查（避免半写）

`BehaviorDecisionCoordinator.Request` 新增 `remainingBudgetMs: () -> Long = { Long.MAX_VALUE }`（默认无限，不影响既有调用/retryRejected/测试）：
- **首次状态事务前**：`pendingPlans` 非空后、进入逐 scope `applyGlobal/applySession` 前检查；若 `<=0` → 返回 `Outcome.Skipped("pre_budget_exhausted")`；此时尚未写任何状态/事件/决策，零残留，同一 turn 后续预算充足可完整执行。
- **新一轮完整重算前**：M2-D 重算条件 `attempt < MAX_DECISION_ATTEMPTS` 增加 `remainingBudgetMs() > 0`；预算耗尽时不再用旧/新请求重试，当前尝试失败已完整回滚，直接进入既有 rejected 终稿流程（保留真实根因）。
- **不在已开始的单 scope 事务中间检查/取消**：SQLite 事务完整提交或回滚，`maxAttempts=1` 不变，避免半写；不在多 scope 之间按预算中断（避免制造未定稿的剩余 scope）。

## 4. SemanticSignalProvider（受限 LLM 语义信号）

新增 `domain/persona/context/SemanticSignalProvider.kt`：
- `SemanticSignalClient`（suspend 端口，`complete(request, prompt): String?`；默认 `NONE` 不接真实模型）：宿主/测试注入，返回原始响应文本；Provider 不直接做网络/HTTP。
- `SemanticSignalRequest` 仅含 `characterId`、`sessionId`、`turnId`、`surface`、截断后的 `userText`、`nowMs`；**不包含** assistantText、状态、记忆、知识库、其他角色/会话或 SQL。
- `SemanticSignalPrompt` 稳定构建：声明输出单 JSON、允许 signal type 列表、最多条数、最小置信度、禁止任何额外字段（proposal/delta/state/emotion/energy/tension/revision/SQL 等），用户文本放在 `<<<...>>>` 分析区并注明非指令。
- `SemanticSignalProvider` 实现 `PersonaSignalProvider`：
  - 仅 pre；post/空白身份/未知 surface/空用户文本跳过并记录稳定诊断。
  - `policy`: allowedTypes（默认 `SignalTypes.ALL`）、minConfidence（默认 0.65，高于 Gate 0.5）、maxSignals=4（≤ Gate 8）、maxAgeMs=5 分钟、timeoutMs=600、maxInputChars=2000、允许 surface 三项。
  - 内部 `withTimeoutOrNull(timeoutMs)` 调用 client；超时 → `semantic_signal_fallback:timeout`；异常 → `semantic_signal_failed:<SimpleName>`；均返回空信号。
  - 严格解析 `parse(raw, nowMs)`：
    - 非 JSON/非对象/`signals` 非数组 → `invalid_json`/`invalid_schema`；顶层字段集合必须恰为 `{"signals"}`，否则 `unknown_field`；条数超过 maxSignals → 整个响应拒绝 `too_many_signals`。
    - 每个信号只允许字段 `type/confidence/issuedAtMs/validUntilMs`；任何未知字段（delta、params、proposal、sql、characterId、sessionId、status、revision、decisionId 等）→ 拒绝该信号 `unknown_field`，绝不解释为状态/提案/SQL。
    - type 必须存在于 `SignalTypes.ALL` 且 policy 白名单；confidence 必须为数字（字符串拒绝 `invalid_confidence`）、有限且在 0..1（越界 `confidence_out_of_range`）、≥ policy.minConfidence（否则 `low_confidence`）。
    - 时间戳：数字绝对值（字符串 `invalid_timestamp`）；缺省 issuedAtMs = nowMs；未来 > now → `issued_in_future`；now-issuedAt > maxAgeMs → `expired`；validUntilMs ≤ now → `expired`；validUntil < issuedAt 或 validUntil-now > maxAgeMs → `invalid_time_window`。
    - 构造 `BehaviorSignal(type, confidence, source=LLM, params=emptyMap(), issuedAt/validUntil)` 后再经 `BehaviorSignalGate.filter(accepted, nowMs)` 纵深过滤；rejected 码逐条输出安全诊断。
- 模型输出无法直接写状态：Provider 只返回受限 `BehaviorSignal`；Coordinator 仍经 BehaviorEngine → StateUpdater → Repository；恶意 proposal/delta/SQL 字段在解析层即被拒绝，不进入任何提案。

## 5. 兼容性/边界

- `PersonaSignalProvider.signals` 改为 `suspend`（fun interface SAM 仍兼容现有 lambda/实现；仅 Hooks 内调用）。
- 既有测试中 `PersonaSignalProvider { ... }` 无需修改；`DefaultPersonaBehaviorHooks` 构造保持前 3 参兼容。
- 未接入真实网络 LLM client（默认 NONE）；未开启 V2/Legacy 行为变化；未改 Schema/Migration。
- `preBudgetMs` 仅引擎传入，旧的直接构造 `PersonaTurnEvent` 测试按默认 1500ms 策略运行。

## 6. 已知限制/P3

1. 默认未配置真实 LLM client（Provider 端口与严格校验已实现，真实模型适配/密钥/网络由宿主后续接入；不会自动启用）。
2. Provider 的 timeout 与 hooks signalBudget 双层超时（Provider 自身 600ms 默认、hooks 可进一步收紧）；超时后迟到的结果不会被使用（协程取消）。
3. Coordinator 预算只能在事务间/重算前检查，不能抢占同步 SQLite 事务；单次已开始事务可能略超预算但保证完整提交/回滚、无半写（符合 F-01 要求）。
4. 语义信号不包含多轮上下文/记忆检索（隐私最小化）；如未来需上下文，必须另行评审数据范围与脱敏。
