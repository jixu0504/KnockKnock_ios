# 敲敲 M2-F-04：regenerate / continue 与 rejected retry 进度记录

- 基线：`main` @ `819c640`（M2-F-03 封存；Schema 39）
- 依据：`docs/敲敲-M2-F-01-PersonaRuntime技术债与限制审计.md` P3-05/P3-06（受保护只读，未修改/未提交）
- 状态：设计、实现、测试、回归、审查完成；本地封存

## 1. 源码审计

- `ChatEngine.regenerateAiMessage`：原实现直接 `replaceReplyIfUnchanged`，无独立 turn/lease/恢复/post；并发依赖 optimistic lock 与 session mutex；无 generation 复核。
- `ChatEngine.continueAiMessage`：原实现直接 `store.sendMessage` 追加 ai_json，无 turn/lease/generation/恢复/post。
- `reply_turns` 已有状态机/租约/恢复/唯一索引；新增 mutation 身份可复用其字段而无需改表（见设计 §1.1）。
- `BehaviorDecisionCoordinator` 已有四终态/幂等/重算/sessionOnly；rejected 不可 reopen，但没有独立 retry API 与审计绑定；可通过新 turnId + validation notes + 重新执行 Engine/Updater 实现，无需 Schema。
- `ChatStore` 为接口（InMemoryChatStore、RepositoryChatStore、测试 SqlChatStore）。新增带默认实现方法避免破坏测试替身；在 InMemory/Repository 实现 mutation 所需能力。

## 2. 本阶段实现

### 2.1 新增
- `shared/src/commonMain/kotlin/.../domain/chat/MutationTurn.kt`：`MutationTurnIdentity`（triggerKind 常量、turnId、metadata 编解码、operationId 校验/生成、FNV-1a64 contentHash）。
- `shared/src/commonTest/kotlin/.../domain/chat/MutationTurnLifecycleTest.kt`（6 条）。
- `shared/src/appleTest/kotlin/.../domain/persona/behavior/RejectedRetrySqlTest.kt`（4 条，真实 SQLite）。
- `shared/src/appleTest/kotlin/.../domain/persona/behavior/MutationPostOnceSqlTest.kt`（2 条，真实 SQLite Coordinator）。

### 2.2 修改
- `ReplyTurns.sq`：新增 `selectRecoverableMutationTurns` 只读查询（pending/running mutation turns；不改表）。
- `ReplyTurnRepository.kt`：新增 `recoverableMutationTurnIds`。
- `ChatEngineProtocols.kt`：`ChatStore` 新增默认方法 `reserveTurnResponseId`、`recoverableMutationTurnIds`。
- `ChatEngine.kt`：
  - `regenerateAiMessage(sessionId, msgId, operationId = null)` / `continueAiMessage(sessionId, msgId, operationId = null)` 重写为独立 mutation turn 流程（claim/lease/generation、PLF/指令注入、PromptBuildRequest.turnId=mutationTurnId、成功后 post、失败不 post、取消 release、幂等重放不重复模型/写库）。
  - continue 预占/复用 `responseMessageId`，通过既有 `sendReplyAndCompleteTurn` 原子写回复+完成 turn。
  - 新增 `resumeMutationTurn(turnId)`、`recoverableMutationTurns(since, now, limit)`：恢复 pending/lease 过期 running；处理已替换（hash 变化）只补 complete+post；已 succeeded 只补幂等 post；重复恢复不重复追加/生成。
  - `RepositoryChatStore` 实现 `reserveTurnResponseId`（同 token 同 ID 幂等）与 `recoverableMutationTurnIds`。
- `BehaviorDecisionCoordinator.kt`：`Request.auditNotes` 合并入 validation.notes；新增 `retryRejected(...)`（校验原终态、新 turnId、attempt/token 审计、重新执行 decide、sessionOnly 继承、原行不变）。
- `TestChatSupport.kt`：`InMemoryChatStore` 实现 `reserveTurnResponseId` 与 `recoverableMutationTurnIds`。

## 3. 测试与实测结果

- 新增测试 12 条全部通过（本次实际运行）：
  - `MutationTurnLifecycleTest` 6/6：身份/metadata/hash 校验；regenerate 独立 turn + post 字段 + 幂等重放不调用模型；continue 独立 turn + responseMessageId 预占 + post 用新消息 ID + 重放不追加；同一 operation 并发只生成/追加一次；失败 mutation 标 failed 且不 post；中断恢复（pending regenerate、lease 过期 continue、已 succeeded 重复恢复、replace 后未 complete 的 hash 检测恢复）。
  - `RejectedRetrySqlTest` 4/4：rejected retry 重新执行 Engine/Updater（旧 boundary/energy Proposal 不复用、新 playful 决策与 joy 事件）、原终态不变、Replay Ok；多轮 attempt1/2 与同 retryTurnId AlreadyDecided 幂等；非法请求（不存在/非 rejected/复用原 turn/空 turn/空原 ID）零写入；session_only rejected 重试仍只写 temp session、不写 global。
  - `MutationPostOnceSqlTest` 2/2（真实 SQLite）：regenerate/continue 成功后 mutation POST 决策 1 条；重复 operationId + resume 已 succeeded 不增加决策/状态/事件/回复；Replay 一致（无状态行时按无行处理）。
- 定向回归：`ChatEngineMutationTest` 10/10 通过（既有 regenerate 原地替换、optimistic lock、无可见回复失败保留原回复、continue 追加新消息等断言保持不变）；`ReplyTurnStateMachineTest` 通过。
- 全量 `:shared:macosArm64Test`（本次实际运行）：**1317 tests completed, 7 failed**（M2-F-03 基线 1305/7 + 本阶段新增 12；7 条失败与既有基线完全一致：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败）。
- 编译：`:shared:compileKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` 通过；`:shared:compileTestKotlinIosArm64` 通过（仅编译，未运行 iOS 测试）。

## 4. 隐私与安全自查

- mutation 元数据只含 type/sourceReplyId/可选 parentTurnId/FNV hash，不含回复正文/用户文本/Prompt；decision validation notes 只含 retry ids/attempt/token（无私人内容/SQL/路径）。
- 失败/诊断沿用 safe code；不写历史/旧决策；不 reopen rejected；不重复 post/state/事件（真实 SQLite 验证）。
- 数据安全：测试仅临时隔离 SQLite/内存 store；未触碰正式备份/正式库/实机/受保护文件。

## 5. P3/限制

1. 未新增 Schema/Migration；mutation 元数据编码在 reply_turns.autoPlanToken（无独立列/表）；parentTurnId 未填充；如需 SQL 级审计/统计可另立 Migration 设计。
2. 失败 mutation 不自动恢复（仅 pending/running）；需重新触发或新 operationId。
3. regenerate/continue 不执行 pre；post 绑定 mutation turnId、无信号时通常无状态变化；长期清理/保留任务未实现。
4. revoked/cancelled `ChatEngine` 取消语义兼容既有测试；`cancelSkipsDbWrites=true` 兼容模式与 mutation release 的交互未做专项（mutation 使用 NonCancellable release，不受该开关影响）。
5. M2-F-05+（pre 预算/取消/SemanticSignalProvider、Assembler 契约/报告/预算、敲敲β/数据恢复、V2 启用）未开始；平台仅 macOS 真实运行/iOS 编译。

## 6. 封存

- 白名单：本阶段 12 个文件（6 M + 4 新增代码/测试 + 2 新增文档），不含受保护 untracked；`git diff --check` 通过；本地 Commit（不 Push/Tag）。
