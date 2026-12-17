# 敲敲 M2-D 进度记录：Behavior Engine（未提交）

- 阶段：M2-D（Behavior Engine 设计、开发、测试、审计与文档）
- 基线：`main` HEAD `f9bef0f`（M2-C 封存）；Schema 38 → **39**（新增 `38.sqm`）
- 状态：**本地未提交**（等待用户审查与封存授权）；未 commit / 未 push / 未 tag；未进入 M2-E
- 设计文档：`docs/敲敲-M2-D-Design-01-Behavior-Engine行为引擎设计.md`

## 1. M2-D 目标

在 M2-A（Character Definition）/ M2-B（State Persistence）/ M2-C（并发与恢复）基础上，建立 Behavior Engine 与行为决策闭环：BehaviorDecision / StateProposal 模型、确定性规则引擎、StateUpdater 校验合并、语义信号接口（不接真实 LLM）、`behavior_decisions` 持久化（Schema 39）、pre/post 两阶段生命周期、幂等与跨表事务原子性、完整自动化测试与只读复核。不接 Prompt/Chat/LLM/UI/M2-E。

## 2. 设计裁决（详见设计文档）

- D-1：StateProposal 绝对目标由 StateUpdater 按读视图 base 换算为 delta；极端基准变化时按 delta 近似（P3-1）。
- D-2：pre / post 为独立决策行（唯一键含 phase）；post 不改 pre 行。
- D-3：一个 BehaviorDecision = 单角色 × 单 scope × 单 phase × 单 turn；global/session 两类请求拆分两个决策行、各自单事务（遵循 M2 总体设计 §6.2 单 scope 事务）；通过 CharacterStateRepository 新增的 `txFinalizer` 钩子把「状态 + 事件 + 决策插入 + 终态」放入同一 `db.transaction`。
- D-4：`proposed → applied/partially_applied/rejected/fallback`；四终态不可修改；重复 decisionId / 同 (character,session,turn,phase) → AlreadyDecided；遗留 proposed 由 `recoverStaleProposed` 标 rejected(abandoned_stale_proposed)。
- D-5：Schema 39 `behavior_decisions` 在 §6.1 建议表基础上增加 phase/scope/input_revision/confidence/rule_hits_json/validation_json/failure_reason 列与 turn_phase_scope 部分唯一索引；不存 Runtime 快照。
- D-6：Definition 结构化 trait 映射表（warmth/reserve/expressiveness/initiative/assertiveness/sociability）与 canon `forbid_<field>=<value>` 结构化硬约束；LegacyFallback 不读 privatePrompt 文本。
- D-7：消息前置条件由 `persistedMessageId` 显式表达；空/空白（消息未落库、模型/解析失败）→ Skipped，不写任何表。
- B：沿用设计 §19.2——情绪 max(old,new) 在 Behavior Engine 层（StateUpdater 合并）实现，Repository 仍执行 delta 请求。

## 3. 实际文件修改

修改（既有文件，5 个）：
1. `shared/src/commonMain/kotlin/.../persona/state/CharacterStateRepository.kt`：新增 `StateTxSummary` 数据类；`applyGlobal` / `applySession` 增加可选尾部参数 `txFinalizer: ((StateTxSummary) -> Unit)? = null`，在事务内 Applied / AlreadyApplied / PartialDuplicate / InvalidRequest（非 bootstrap）路径调用（+约 40 行，默认 null 行为不变）；不修改任何既有逻辑/P3。
2. `shared/src/appleTest/.../definition/CharacterDefinitionSqlTest.kt`：版本断言 38→39 与 behavior_decisions 存在断言（原「不得提前创建」改为 M2-D 后应存在）。
3. `shared/src/appleTest/.../state/CharacterStateSqlTest.kt`：版本/对象集断言更新（fresh 39；v36 形态同时删 behavior_decisions；迁移新增对象 = 4 表 + 8 索引）。
4. `shared/src/appleTest/.../plf/PlfSqlStoreTest.kt`：Schema 版本 39。
5. `shared/src/iosTest/.../db/DatabaseMigrationTest.kt`：版本 39 + currentSchemaTables 增加 behavior_decisions。

新增（生产 9 个 + SQL 2 个 + 测试 6 个 + 文档 2 个）：
- `shared/src/commonMain/sqldelight/.../38.sqm`（迁移 38→39）
- `shared/src/commonMain/sqldelight/.../BehaviorDecisions.sq`（表 + 12 条查询/更新）
- `shared/src/commonMain/kotlin/.../persona/behavior/BehaviorDecisionModels.kt`
- `.../behavior/StateProposalModels.kt`
- `.../behavior/StateUpdater.kt`
- `.../behavior/BehaviorSignalModels.kt`
- `.../behavior/BehaviorRule.kt`
- `.../behavior/BuiltInBehaviorRules.kt`
- `.../behavior/BehaviorEngine.kt`
- `.../behavior/BehaviorDecisionRepository.kt`
- `.../behavior/BehaviorDecisionCoordinator.kt`
- 测试：`commonTest/.../behavior/{BehaviorEngineTest,StateUpdaterTest,BehaviorDecisionModelsTest}.kt`；`appleTest/.../behavior/{BehaviorDecisionSqlTest,BehaviorLifecycleSqlTest,BehaviorConcurrencySqlTest}.kt`
- 文档：`docs/敲敲-M2-D-Design-01-Behavior-Engine行为引擎设计.md`、`docs/敲敲-M2-D-Behavior-Engine进度记录.md`

未改：M1、M2-A、M2-B 业务逻辑与 SQL/迁移（仅上述 Repository 钩子扩展）、M2-C 并发基础设施（复用 `SqliteConcurrencyHarness` 未改）、Prompt/Chat/群聊私聊调用链、依赖版本、正式备份。

## 4. Migration

- 新增 `38.sqm`：schema 38 → 39，`CREATE TABLE IF NOT EXISTS behavior_decisions (...)` + 3 个普通索引 + 1 个部分唯一索引（`WHERE turn_id <> ''`），只加新表/新索引，不触碰旧表/旧数据。
- `BehaviorDecisions.sq` 有等价 DDL（fresh 安装）；`RhodesDatabase.Schema.version = 39`（38 个迁移 + 1）。
- 测试验证：fresh schema 39 含 52 张表（含 behavior_decisions）与全部索引/列；v36→39 与 v38→39 迁移保留 operators/privatePrompt/character_state/events/definitions，重开幂等；既有 35/36/37.sqm 未改。

## 5. 数据模型

- BehaviorDecision 逻辑模型与持久化记录（见设计 §2）：decisionId、characterId、sessionId、turnId、phase、scope、origin、status、inputRevision、6 个行为枚举、confidence、ruleHits（JSON）、proposals（JSON）、validation 摘要（JSON）、appliedEventIds（JSON 数组）、failureReason、createdAt/updatedAt。
- StateProposal（见设计 §3）：facet/mode(none|delta|absolute)/delta/absolute/emotionType/phase/confidence/reason/ruleId/ruleVersion/priority；`none` 与 `absolute=0` 严格区分。
- 关联：`behavior_decisions.applied_event_ids ↔ character_state_events.decision_id`（双向一致，同事务写入）。

## 6. 规则与 Proposal

- `BehaviorRule`/`BehaviorRuleRegistry`：ID 唯一校验、优先级 `(desc, id asc)` 固定排序、启用开关、版本、allowedFacets 越权过滤、元数据强制改写；重复/空白 ID → BehaviorInvariantException。
- 10 条内置规则（insult_boundary 100、stay_silent_when_exhausted 95、apology_deescalate 90、affection_warmth 80、distress_comfort 70、playful_teasing 60、high_tension_guarded 55、low_energy_restraint 50、definition_baseline 10、neutral_baseline 0）。
- StateUpdater：结构校验、优先级分层合并、同层冲突（absolute+delta / 不同目标）、超步长裁剪（±0.35）与越界拒绝、情绪 max(old,new) 绝对语义与 delta 下降/剪除/步长、Global/Session 隔离（无 session 上下文时拒绝篡改入 global）、请求按 kind 合并、M2-B 规则 dry-run 复核、零变化不生成事件。

## 7. Behavior Engine

纯函数 `BehaviorEngine(registry).decide(BehaviorEngineInput)`：内部先跑 `BehaviorSignalGate`，再规则求值，再按优先级合并内容字段（同优先级冲突保留排序靠前者并记录 ContentConflict），再做白名单+一致性+canon 校验（失败回退 NEUTRAL），产出 `BehaviorDecisionDraft`（content/confidence/ruleHits/proposals/origin/fallbackReason）与 accepted/rejected signals、matches、contentConflicts。无系统时钟/全局状态/IO；相同输入与乱序信号输出完全相等（测试覆盖）。

## 8. StateUpdater

见设计 §4 与测试；是提案进入持久化前的唯一确定性边界：所有请求在输出前经 M2-B `CharacterStateRules.planGlobal/planSession` dry-run；非法请求不会到达 Repository；部分字段被拒/裁剪/冲突均留痕在 validation_json。

## 9. Decision Repository

`BehaviorDecisionRepository`：事务内原语 insertDecisionInTx / finalizeDecisionInTx；独立 API createProposed（幂等）/ finalizeProposed（proposed→四终态、终态 InvalidTransition、NotFound）/ recoverStaleProposed / 查询 8 个（按 id、turn+phase+scope、character、turn、session、status、stale proposed、count）；BUSY 最多 2 次尝试（复用 M2-C 分类器）；corrupt JSON 抛 BehaviorInvariantException。

## 10. pre / post 生命周期

- Coordinator 流程：请求校验 → persistedMessageId 门（空 → Skipped 不写）→ 同 turn/phase 幂等预检（已有任一 scope 决策 → AlreadyDecided）→ Resolver/关系只读/状态读视图 → Engine → StateUpdater → 按 scope 计划 → 每 scope 在 applyGlobal/applySession 的同一事务内由 txFinalizer 插入终态决策（失败回滚全部）→ 返回 Completed/AlreadyDecided/Rejected/Skipped/InvalidRequest/Database*。
- pre 与 post 独立（phase 区分、独立决策行、独立事件 dedupe key）；同 turn 同 phase 重复调用幂等；并发失败方事务回滚后返回 AlreadyDecided（含 BUSY_SNAPSHOT 后被对端抢先提交的情形）。
- 模型失败/语义层 INVALID：llm 信号整体拒绝，规则层兜底；无采纳提案 → status=fallback，不写状态/事件。回复未持久化 → Skipped，不产生 post 决策。

## 11. 测试结果

- M2-D 主体阶段：新增测试 71 条全部通过；M2-D-Review-01 追加 7 条审计测试（见 §17），合计 78/78 通过。
  - `BehaviorEngineTest` 19/19；`StateUpdaterTest` 13/13；`BehaviorDecisionModelsTest` 5/5（纯逻辑 37）。
  - `BehaviorDecisionSqlTest` 8/8；`BehaviorLifecycleSqlTest` 16/16；`BehaviorConcurrencySqlTest` 10/10（SQL/生命周期/并发 34）；`BehaviorRecomputeAuditTest` 7/7（Review-01 审计）。
- 全量 `:shared:macosArm64Test`（审查补强后）：**1232 tests completed, 7 failed**（M2-C 基线 1154/7 + 71 主体 + 7 审计新增 = 1232；7 条失败与基线逐一相同：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败、无删除/跳过/放宽断言）。
- 编译：`:shared:compileKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` 通过。
- 覆盖要点：纯逻辑（无规则/单规则/多规则/优先级/同优先级冲突/多情绪/多 facet/Global-Session/非法值/超限 delta/缺失/低置信度/格式错误信号/Definition 缺失与解析失败/关系缺失/确定性）；Updater（全应用/部分拒/全拒/空/NONE vs 0/同 facet 合并/隔离/越界/情绪合并 max/旧残留 vs 新 base 重算）；Repository（proposed/定稿/重复 decisionId/同 turn+phase 重复/不同 session/character/phase/scope/查询排序/非法流转/重开/迁移兼容）；生命周期（pre/post 完整链路、Decision↔Event 关联、状态成功、重复不重复写、模型失败、回复解析失败、用户消息入库失败、状态更新失败、拒绝、部分应用、fallback、遗留 proposed 恢复）；并发（同 decisionId 并发插入、同决策并发应用、不同决策并发状态、同 turn/phase 竞争、Decision+Event 事务一致性、BUSY 后重读重算、幂等并发重复）。

## 12. 审计结果

- 自检（重读实际源码与测试）：检查引擎纯净性/确定性、Proposal 结构、Updater 拦截、信号门禁、状态流转、幂等键、Decision↔Event、Global/Session 隔离、生命周期可恢复、事务原子、Migration 保留旧数据、Replay 与快照一致、既有模块未受影响。自检中发现并修复：① StateUpdater 对 `mode=NONE` 未先做形状校验（带值 NONE 未被拒绝）→ 调整校验顺序；② 状态全拒时 statusHint 误判为 no_op → statusHint 逻辑修正；③ `isTerminal(unknown)=true` → 修正为 false；④ 语义层失败时无提案决策的 fallbackReason 被覆盖丢失 → 修正 no-state 分支 failureReason；⑤ 引擎需在 sessionId 不可用时忽略传入 sessionState → 增加防御投影；⑥ 并发测试首写 bootstrap 写锁阻塞导致测试交错失真 → 预置状态后重测；⑦ 并发测试对 classify 记录期望补全（BUSY + NONE 为决策重复 abort）。
- 独立复核（只读重读全部 M2-D 代码/测试/SQL；说明：自检与复核均由同一 Agent 执行，属于同一执行者的独立审查流程，**非外部第二方审计**）：逐项 A 架构边界（Engine 与 Prompt 无混合；无第二套 Runtime 真相；未重写 Resolver；关系只读）、B 决策正确性（确定性测试、优先级无歧义、提案冲突由 Updater 拒绝、情绪 max 在行为层、非法 Proposal 被 dry-run 拦截）、C LLM 信号安全（未知 type/参数/越界/低置信度/过期全部拒绝；无法直接指定最终状态；确定性规则为最终边界）、D 持久化一致性（状态/定稿在单事务；并发与回滚测试；applied_event_ids 与事件一致）、E Lifecycle（消息未持久化 Skipped；模型失败不虚构；同 turn 幂等；遗留 proposed 恢复；fallback 边界）、F Migration（38→39 只加新表，旧数据保留）——无 P0/P1/P2。
- 修复轮数：开发内 1 轮（上述自检修复 + 复验）；独立复核后 0 轮（未发现新增 P0-P2）。
- 最终复验：state/behavior 专项 71/71 通过；全量 1225/7 与基线一致；macOS + iOS 编译通过。

## 13. P0–P3 遗留项

无 P0/P1/P2。P3：
1. 绝对目标经 delta 近似（极端基准变化，D-1）。
2. `input_revision` 记首次读取 revision，重试后实际 revision 见事件 snapshot_rev（P3-2）。
3. 跨 scope（global+session）非跨表原子（单 scope 事务，设计 §6.2；部分成功时 Outcome 携带已提交决策）。
4. 语义层仅接口与门限，未接真实 LLM；`origin=model` 不产生。
5. `behavior_decisions` 保留期/清理任务未实现（候选 30 天）。
6. `finalizeDecisionInTx` 原语自身不做流转校验（独立 API/Coordinator 路径已校验）。
7. M2-B 既有 P3（dedupe 顺序、created_at 索引、pre/post 空 turnId、合并后步长、NotInitialized、暂定衰减参数）未处理；仅做必要 `txFinalizer` 扩展。
8. Definition trait 映射表与 canon `forbid_*` 标记为首版裁决约定（规则 version 字段预留；非 Definition schema 正式字段）。
9. 并发测试为确定性交错（两连接 + 钩子），非随机压测/多进程；Android/JVM/iOS Simulator 运行未验证；真机未测试（M2-D 无 UI/Prompt 集成，默认不需实机）。
10. `listBySession` 返回该 session 的 global+session 两 scope 决策行。

## 14. 跨平台验证情况

| 平台 | 编译 | 运行测试 | 说明 |
|---|---|---|---|
| macOS arm64（NativeSqliteDriver / sqliter 1.3.3） | 通过 | **通过**：新增 71/71；全量 1225/7（与基线一致） | M2-D 主要真实验证平台（SQL/生命周期/多连接并发） |
| iOS arm64 | **通过**（`:shared:compileKotlinIosArm64`） | 未运行（无真机安装；M2-D 无 UI） | 仅编译验证 |
| iOS Simulator arm64 | 未单独（同 appleMain 源码集） | 未运行（本机无可用 simulator runtime） | 不声称通过 |
| Android / JVM | 无该 target（本地仅 Apple targets） | 未运行 | 不声称通过；复用 Apple BUSY 分类器，Android actual 仍未实现 |
| 真机 / 敲敲β | — | 未安装 | M2-D 无 UI/Prompt 集成，无实机验证必要；未触碰正式版 App |

## 15. 最终验收结论

**CONDITIONAL PASS**：M2-D 全部功能、持久化、事务一致性、幂等/恢复、并发与 Migration 在 Apple 驱动（macOS arm64 NativeSqliteDriver）上真实通过，无 P0/P1/P2，M2-D 行为专项 78/78 通过（主体 71 + Review-01 审计 7，见 §17），全量 1232/7 无新增失败，macOS/iOS 编译通过；条件 = 明确范围的非阻塞限制：Android/JVM/iOS Simulator 运行未验证、真机未测、无真实 LLM 接入、§13 的 P3 项。不声称跨平台完全通过。达到本地封存条件（需用户审查）。

## 16. 后续 M2-E 前置条件

1. 用户审查并授权 M2-D 本地封存（commit 白名单待定：5 个修改文件 + 11 个新增生产/SQL + 6 个测试 + 2 个文档）。
2. M2-E（Context Integration / PersonaContextBuilder / Prompt 接入）需：
   - 在真实聊天链路中保证「用户消息落库成功后才调用 pre」「模型回复落库成功后才调用 post」，并传入真实 turnId（事件 dedupe_key 需要；空 turnId 不去重为 M2-B 已知 P3）；
   - 决定 LLM 语义信号上游实现（输出只能走 BehaviorSignal 白名单；confidence<0.5 被拒）；
   - 处理跨 scope 决策的多行查询（按 turn 聚合 global/session）；
   - 视需要处理 §13 P3（清理任务、绝对目标精确化等）。


---

## 17. M2-D-Review-01 专项审计与补强（BehaviorDecision 并发重算与事务一致性）

### 17.1 审计触发与基线

- 触发：M2-D 主体完成后的专项只读审计（并发重算 / 完整 Coordinator 双连接测试 / Global-Session 独立提交一致性）。
- 基线：HEAD f9bef0f，Schema 39；审计前 M2-D 行为专项 71/71、全量 1225/7。
- 审计方式：先读实际源码（Engine/Coordinator/Updater/Models/Signals/Rule/DecisionRepository/StateRepository/全部 .sq/全部 M2-D 测试/设计文档/R1.4+§19），再做真实多连接端到端测试；自检与外层复核均由同一 Agent 执行（同一执行者的独立检查流程，非外部第二方审计）。

### 17.2 发现的问题

- **P1（已修复）**：初版 Coordinator 只在进入时执行一次 BehaviorEngine.evaluate + StateUpdater.validate，随后依赖 Repository 内部重试（MAX_ATTEMPTS=2）用**同一份旧 requests/旧 Draft** 重试。Repository 重算的是状态 delta，不是行为规则；并发改变动态状态（如 energy→≤0.15、tension≥0.6）后，旧 Draft 的规则命中/决策内容可能已过期却被提交。属于「冲突后继续应用过期行为决策」。
- **P2（已修复）**：双 Scope 部分成功未显式表达（初版某 scope 失败会中断后续 scope 并只返回 DatabaseError/DatabaseBusy 等，未区分「已有 scope 成功」与「全部失败」；再次执行时按「任一 scope 已存在 → AlreadyDecided」导致另一个尚未写入的 scope 无法补做）。
- **P3（已修复）**：`finalizeDecisionInTx` 为 public 原语且自身不校验目标状态（仅靠调用方）；`insertDecisionInTx` / `finalizeDecisionInTx` 未限制可见性；applied 决策必须带事件的约束仅隐含在调用路径。
- 已核查无问题项：txFinalizer 确实在同一 db.transaction 内执行（Applied/AlreadyApplied/PartialDuplicate/InvalidRequest 非 bootstrap 路径；异常导致整体回滚）；决策终态不可改（条件 UPDATE WHERE status='proposed'，重复/终态 → InvalidTransition）；BUSY/LOCKED/CAS 失败路径不会提前写 applied 决策；rejected 决策保留 failure_reason 根因；DatabaseEvent 无孤立（事件必与决策同事务）；唯一约束与 Coordinator 幂等键一致（decision_id UNIQUE + turn/phase/scope 部分唯一索引）。

### 17.3 修复内容（最小范围）

修改文件（在 M2-D 范围内，3 个生产 + 1 个测试）：
1. `CharacterStateRepository.kt`：`applyGlobal` / `applySession` 新增可选尾部参数 `maxAttempts: Int = MAX_ATTEMPTS`（默认 2 保持 M2-B/C 行为；<1 抛 StateInvariantException）；循环边界与重试判断使用 maxAttempts。Coordinator 传 1 → 禁止用旧请求内部重试。
2. `BehaviorDecisionRepository.kt`：`insertDecisionInTx` / `finalizeDecisionInTx` 改为 `internal`；`finalizeDecisionInTx` 增加目标状态合法性校验（proposed → applied/partially_applied/rejected/fallback，其余抛 BehaviorInvariantException）。
3. `BehaviorDecisionCoordinator.kt`：重写 decide 为完整决策循环（MAX_DECISION_ATTEMPTS=2）：每轮重读 Runtime → 重跑 BehaviorEngine → 重跑 StateUpdater → 尝试原子提交（Repository maxAttempts=1）；可重试失败（state_conflict/database_busy）且本轮无任何 scope 提交成功且无并发复用时：中止本轮剩余 scope、丢弃旧 Draft、进入下一轮重算；decisionId 按 scope 稳定复用；input_revision 记录最终尝试读取的 revision；每轮重查既有决策（已成功/终态 scope 跳过并复用；并发唯一键冲突复用既有）；新增 `Outcome.PartiallyCompleted(overallStatus, decisions, events, validation, failures)`；状态事务 finalizer 增加硬不变式（applied/partially_applied 必带事件 ID；rejected 恒为空）；失败 scope 在耗尽后写 rejected 终态（failure_reason: state_conflict/database_busy/database_locked/database_error）；单 scope/全失败保持既有强类型返回（Rejected/DatabaseBusy/DatabaseLocked/DatabaseError + rejected 决策）。
4. `BehaviorConcurrencySqlTest.kt`：两条既有测试的 classify 断言由 `[BUSY, NONE]` 更新为 `[BUSY]`（新机制下 A 首次 BUSY 后重算前发现既有决策直接 AlreadyDecided，不再走决策钩子 abort 路径；断言更严格而非放宽：仍要求真实 BUSY 且状态只应用一次）。

新增文件（1 个测试）：
5. `shared/src/appleTest/kotlin/.../behavior/BehaviorRecomputeAuditTest.kt`：7 条真实多连接审计测试（见 17.4）。

未修改：Schema 39 / 38.sqm / BehaviorDecisions.sq、Engine/StateUpdater/Rules/Models/Signals 逻辑、BehaviorDecisionSqlTest、BehaviorLifecycleSqlTest、其余既有测试、M1/M2-A/M2-B/M2-C 历史与迁移、依赖。

### 17.4 新增审计测试与结果（7/7 通过）

真实环境：两个独立 NativeSqliteDriver 指向同一临时 SQLite 文件（TempSqliteDir），HookedSqlDriver 在指定写语句前阻塞（CompletableDeferred + runBlocking），60s 超时，finally 关闭连接并清理目录。
- A `recomputeRerunsBehaviorEngineWhenStateChangeAltersRuleHits`：真实触发 BUSY_SNAPSHOT（classify=[BUSY]）；探针规则计数 prove BehaviorEngine.evaluate ≥2 次；旧状态（energy 0.45）命中 playful_defensive，新状态（energy 0.10）命中 stay_silent_when_exhausted（intent=stay_silent/style=guarded/initiative=none/expression=flat/boundary=closed）；最终决策内容与 ruleHits 等于最新状态期望且不等于旧 Draft；inputRevision=3、事件 snapshotRev=4；状态/事件/决策一致，Replay Ok。
- B `recomputeKeepsRuleHitWhenStateChangeDoesNotAffectRulesAndUpdatesInputRevision`：B 改 calm 0.25 后 A 重算，规则命中不变（playful_defensive），仍应用 joy +0.10（不误拒），inputRevision=2、事件 snapshotRev=3，无重复决策，Replay Ok。
- C `recomputeExhaustionYieldsRejectedDecisionWithoutPartialStateWrite`：两次真实 BUSY_SNAPSHOT 耗尽（classify=[BUSY, BUSY]）→ DatabaseBusy + rejected 决策（failure_reason=database_busy，applied_event_ids=[]）；状态仅含 B 两次提交，A 无任何状态/事件写入；同 turn 重放 AlreadyDecided(rejected)；新 turn 正常；Replay Ok。
- D `concurrentSameLogicalDecisionAppliedOnceOtherGetsAlreadyDecidedWithoutStaleApply`：同 requestedDecisionId 并发，B 成功一次（rev2），A 重算前发现既有决策 → AlreadyDecided(同一决策)，单决策、单次事件应用、Replay Ok。
- `globalSuccessSessionFailureIsExplicitPartialAndNoFabricatedSessionEvent`：session UPDATE 触发器 ABORT → PartiallyCompleted；global applied + 2 事件 + 决策关联一致；session rejected(database_error)、无事件、session 行回滚为 null；同 turn 重放 AlreadyDecided 不重复应用；新 turn 正常两会话应用；双 Replay 一致。
- `globalFailureSessionSuccessKeepsSessionAppliedAndDoesNotRollItBack`：global UPDATE 触发器 ABORT → PartiallyCompleted；global 回滚 + rejected(database_error)；session applied（init+tension，tension 0.10、rev2）未被回滚；同 turn 重放不重复；新 turn 正常；Replay 一致。
- `twoMultiScopeDecisionsConcurrentlyKeepBothScopesIsolatedAndConsistent`：两连接各自多 Scope 决策并发；A 经 BUSY 完整重算后两 scope 均成功；4 条决策（2 turn × 2 scope）互不覆盖、session_id/scope 正确；global rev3/session rev3，anger 0.225、social 0.70、tension 0.20；每个决策 applied_event_ids ↔ 事件 decision_id 双向一致；双 Replay Ok。

### 17.5 回归结果（Review-01 后）

- 行为专项：**78/78**（Logic/Engine/Updater/Models 37、DecisionSql 8、Lifecycle 16、Concurrency 10、RecomputeAudit 7）。
- 全量 `:shared:macosArm64Test`：**1232 tests completed, 7 failed**（原基线 7 条逐一相同：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败、无删除/跳过/放宽）。
- `:shared:compileKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` 通过。
- 既有 71 条行为测试在重算改造后全部通过（仅 2 条 classify 断言按新机制收紧更新）。

### 17.6 P0–P3 最终清单（Review-01 后）

- 无 P0/P1/P2。
- 已解决：P1 过期 Draft 复用（完整重算）；P2 双 Scope 部分成功表达（PartiallyCompleted + 每轮重查既有决策 + 失败 scope rejected 可追踪）；P3 原语可见性/流转校验（internal + 校验）；P3 input_revision 语义（记录最终尝试读取 revision，与实际应用的 snapshot_rev 区分）；P3 applied 必须带事件（finalizer 硬不变式）。
- 明确限制（P3，不阻塞）：P3-1 绝对目标经 delta 近似；P3-3 跨 scope 非跨表原子（单 scope 事务 + PartiallyCompleted 表达）；P3-4 无真实 LLM / origin=model 不产生；P3-5 决策清理任务未实现；P3-7 M2-B 既有 P3 未处理；P3-8 Definition trait/canon 约定；P3-9 平台验证范围（macOS 真实 + iOS 编译；Android/JVM/iOS Simulator 未验证）与确定性交错（非随机压测）；P3-10 listBySession 含两 scope；P3-11 跨 scope 已成功后的另一 scope 可重试失败不整体重算（记 rejected，需新 turnId）；P3-12 rejected 终态不可重开，失败 scope 再驱动需 M2-E 决定 retry token / 新 turn 映射。

### 17.7 结论

M2-D-Review-01 专项审计 **PASS**（完整重算、CAS/BUSY 恢复、Decision↔Event 一致、双 Scope 部分成功语义清晰、新增 7 条真实多连接测试全部通过、无 P0/P1/P2）。M2-D 整体验收等级仍为 **CONDITIONAL PASS**（仅因平台验证范围：Android/JVM/iOS Simulator 未运行、无真实 LLM；核心正确性已在 Apple 驱动真实通过）。达到 M2-D 本地封存条件，建议进入 M2-D-Seal-01。
