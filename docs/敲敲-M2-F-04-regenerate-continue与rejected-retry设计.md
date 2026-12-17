# 敲敲 M2-F-04：regenerate / continue 与 rejected retry 设计

- 基线：`main` @ `819c640`（M2-F-03 封存；Schema 39）
- 依据：`docs/敲敲-M2-F-01-PersonaRuntime技术债与限制审计.md` P3-05/P3-06（受保护只读）
- 范围：独立 mutation turn 生命周期（regenerate/continue）、进程中断恢复、幂等/并发保护、rejected 决策独立 retry identity
- Schema：**不变（仍 39，无 Migration）**：复用现有 `reply_turns`/`behavior_decisions` 字段与 validation notes，仅新增查询（SQLDelight .sq 追加查询，不改表）。

## 1. regenerate / continue 独立 mutation turn

### 1.1 身份与持久化映射（无 Schema 变更）
新增 `domain/chat/MutationTurn.kt`（`MutationTurnIdentity`）：
- `turnId = mutation:<sessionId>:<type>:<sourceReplyId>:<operationId>`（`type` = regenerate/continue；`operationId` 1..64 位字母数字 `_ -`，缺省生成 24 位 hex）。同一 operationId 重复执行命中同一 turn（幂等键）。
- 复用 `reply_turns`：
  - `triggerKind` = `private_regenerate` / `private_continue`（与 manual/group_auto 区分，不占 manual 恢复查询；`selectRetryableReplyTurns` 仍只选 manual）。
  - `sourceMessageId = NULL`（避免 `reply_turns_manual_source_unique` 限制同一回复多次变更）。
  - `autoPlanToken` 存元数据 `mutation:v1|<type>|<sourceReplyId>|<parentTurnId或->|<sourceReplyHash>`（FNV-1a64）；既有唯一索引仅约束 group_auto，不冲突。
  - `status/lease/claim/complete/fail/release/cancel` 全部沿用既有 reply_turns 状态机（TurnStateMachine/ChatStore）。
  - `responseMessageId`：continue 在回复写入前通过新增 `ChatStore.reserveTurnResponseId` 预占新消息 ID（同 token 幂等；SQL `reserveReplyResponseId` 仅未预占时成功）；regenerate 原地替换不预占（关联由 metadata sourceReplyId 表达）。
- `parentTurnId` 当前写空（旧数据/既有链路未普遍维护 responseMessageId→turn 查询；后续若需要可加查询/迁移）。`sourceReplyId`、类型、operationId、source hash 均完整持久化。

### 1.2 生命周期语义
- **regenerate**
  1. 读取 session/target AI 回复，计算 mutation turnId/metadata（含原回复 hash）。
  2. 同 operationId 已 succeeded → 幂等重放：不调用模型、不替换回复，只调用 post（Coordinator 已终态 → AlreadyDecided，不重复写决策/状态/事件）。
  3. 创建/复用 turn，claim 租约（CAS；同一 operation 并发只有一方 claim 成功，不互相取消旧 job；拿到租约后才取消同会话旧 send job）。
  4. PLF feedback（仅首次驱动）+ 既有重说指令注入 + PromptAssembler（`PromptBuildRequest.turnId = mutationTurnId`）→ 模型 → 校验可见回复。
  5. generation 检查（被 supersede/取消则不覆盖）；`replaceReplyIfUnchanged(originalReply, rawJson)` 乐观锁保护（并发 regenerate/外部修改不覆盖新结果）；清 display events、更新 turn state、发事件。
  6. `turns.complete(mutationTurnId, lease)` 成功后调用 Persona POST：`turnId=mutationTurnId`、`persistedMessageId=sourceReplyId`、`cause=private_regenerate_post`、surface=private。
  7. 失败/无可见回复/异常：保留原回复 + 既有系统失败消息；mutation turn 标 failed；**不执行 post**。
  8. 取消：release 租约（pending 可恢复），不执行 post。
- **continue**
  1. 同上身份/幂等（已 succeeded 重放：不调用模型、不追加回复，只调用幂等 post，需 responseMessageId 对应消息存在）。
  2. claim 后才取消旧 job；预占/复用 `responseMessageId`（候选 ID 在生成前分配用于失败消息；崩溃恢复若已预占则复用同一 ID，失败写新 ID 避免占用预占槽）。
  3. 既有继续指令注入 + PromptAssembler（`turnId = mutationTurnId`）→ 模型 → sanitize/可见校验。
  4. generation 检查；写入回复与完成 turn 通过 `sendReplyAndCompleteTurn(sessionId, aiMessage, mutationTurnId, leaseToken, now)` **同一事务**（消息落库 + turn succeeded），保证不会出现「消息已写但 turn 未完成」或重复追加。
  5. 成功后调用 Persona POST：`turnId=mutationTurnId`、`persistedMessageId=新回复消息 ID`、`cause=private_continue_post`；失败/取消同 regenerate 不执行 post。
- **pre 语义**：regenerate/continue 均**不执行普通 pre**（没有新的普通用户消息；避免重复刺激与重复幂等键；与原 P3-05 建议一致）；仅执行 post 且只在成功持久化之后，绑定独立 mutation turnId（不 reopen 原 turn、不混淆原回复 post）。

### 1.3 进程中断恢复（独立恢复通道）
- `ReplyTurns.sq` 新增 `selectRecoverableMutationTurns`（只读；triggerKind ∈ mutation，status ∈ pending/running，createdAt>=since，nextAttemptAt<=now，running 需 leaseUntil<=now）；`ReplyTurnRepository.recoverableMutationTurnIds`；`ChatStore.recoverableMutationTurnIds` 默认空 + Repository/InMemory 实现；`ChatEngine.recoverableMutationTurns(since, now, limit)` 与 `resumeMutationTurn(turnId)`。
- 恢复逻辑：
  - 已 succeeded：只补跑幂等 POST（不重复生成/落库）；continue 需 responseMessageId 对应消息存在。
  - regenerate 未替换（hash 等于初始 hash）：重新 claim → 走同一 `executeRegenerateMutation` 完整流程。
  - regenerate 崩溃在 replace 成功但 complete 之前（当前回复 hash 已不同初始 hash）：视为已替换，跳过模型/替换，只补 `complete + post`。
  - continue 未发送（含已预占 responseId 或未预占）：重新 claim → 复用/预占 responseMessageId → 生成 → 原子 sendReplyAndCompleteTurn → post；重复恢复不追加第二条。
  - failed/cancelled 不自动恢复（避免占槽/失败循环）；同 operationId 再次由用户触发时可重新 claim failed turn。
- 与 manual 恢复隔离：`recoverableMutationTurnIds` 独立的查询/接口，不改变 `retryableTurnIds`、`resumeSessionTurns`、启动 reconcile 既有行为；`ChatStore` 新方法带默认实现（测试替身/包装零编译破坏）。

## 2. rejected 决策独立 retry identity

`BehaviorDecisionCoordinator`：
- `Request.auditNotes: List<String> = emptyList()` → 合并到 `validation.notes`（去重）；默认空，普通路径零变化。
- 新增 `retryRejected(originalDecisionId, retryTurnId, nowMs, persistedMessageId, rawSignals, semanticLayerStatus, cause): Outcome`：
  1. 校验：原决策必须存在（`ORIGINAL_DECISION_NOT_FOUND`）、状态必须为 `rejected`（`ORIGINAL_DECISION_NOT_REJECTED`）、retryTurnId 非空且 != 原 turnId（`INVALID_RETRY_TURN` / `RETRY_REUSES_ORIGINAL_TURN`），否则 InvalidRequest，不写任何表。
  2. 计算 attempt（同角色/scope/phase 中已有 `retry_of:<orig>` 子决策数 + 1）；生成 `retryToken = retry:<originalDecisionId>:<retryTurnId>`。
  3. 以**新 turnId** 调用 `decide`：重新读取最新 Definition/Runtime/State，重新执行 BehaviorEngine + StateUpdater，新 decisionId；`validation.notes` 写入 `retry_of:<orig>` / `retry_attempt:<n>` / `retry_token:<...>`；原决策若是 session_only（临时群）则重试仍 sessionOnly。
  4. 原 rejected 行**永不修改/不 reopen**（status/applied_event_ids/failure_reason/proposals 保持原样）；不复用旧 Proposal/旧 revision/applied_event_ids。
  5. 同一 retryTurnId 再次调用由 decide 幂等返回 AlreadyDecided，不产生新决策/事件/状态变化。
- 审计链接持久化在既有 `behavior_decisions.validation_json`（notes）与 `cause`，无新增 Schema。

## 3. 兼容性与边界

- 未修改 Schema 39/无 Migration；未改 Legacy Prompt/V2 默认 false；未改普通私聊/群聊发送的 pre/post 语义与幂等；未改 M1/M2-A~M2-E 历史文件（仅新增查询/方法/流程）。
- 既有 `ChatEngineMutationTest` 10 条、`ReplyTurnStateMachineTest` 回归通过；regenerate 失败保留原回复 + 系统失败消息、optimistic lock、continue 追加新 ai_json 消息等既有断言保持。
- 已知限制/P3：
  1. mutation 元数据存于 `autoPlanToken` 文本；`schema` 层无独立 operationType/operationId/sourceReplyId 列/表；若未来需要 SQL 级筛选/统计/跨设备审计，建议另立 Migration（与 F-04 授权一致先验证无 Schema 路径）。
  2. parentTurnId 未填充（需 responseMessageId→turn 查询/旧轮补全）；sourceReplyId/operationId/type/hash 已填充。
  3. failed mutation 不自动恢复（仅 pending/running 崩溃恢复）；需用户重新触发或新 operationId。
  4. regenerate/continue 不执行 pre；post 无信号时通常写无状态变化 applied/fallback 决策，不主动改状态（与现有规则一致）。
  5. 清理/保留策略（mutation reply_turns、retry decisions 长期保留）未新增清理任务；跨 scope 原子性等 M2-D P3 保留。
