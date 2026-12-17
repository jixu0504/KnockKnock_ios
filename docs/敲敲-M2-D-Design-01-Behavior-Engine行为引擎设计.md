# 敲敲 M2-D-Design-01：Behavior Engine 行为引擎设计

- 阶段：M2-D（Behavior Engine：确定性规则 → 行为决策 → 状态建议 → 校验 → 持久化闭环）
- 基线：`main` HEAD `f9bef0f`（M2-C 封存）；schema 38 → **39**
- 最高约束：`docs/敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md`（R1.4 / §19）；本设计在该文档框架内细化 M2-D 并明确列出所有【裁决】
- 范围：BehaviorDecision / StateProposal / 确定性规则引擎 / StateUpdater / 语义信号接口（不接真实 LLM）/ behavior_decisions 持久化（38.sqm）/ pre-post 两阶段生命周期与跨表事务原子性 / 完整测试。**不接入** PromptAssembler、PersonaContextBuilder、Legacy Prompt、真实 LLM、聊天 UI、关系写入、M2-E。

---

## 1. 架构与边界

```
Character Definition (Resolver 只读，LegacyFallback 兼容) ─┐
Character Runtime State (readGlobal/readSession 只读)      ─┼→ BehaviorEngine（纯确定性规则 + 语义信号门限）
User Relationship (operators 只读)                         ─┘        │
                                                                      v
                                                     BehaviorDecisionDraft(content + stateProposals + ruleHits)
                                                                      │
                                                                      v
                                                 StateUpdater（校验/合并/冲突解决/步长与范围/dry-run）
                                                                      │  globalRequests / sessionRequests
                                                                      v
                              BehaviorDecisionCoordinator（幂等预检 → 状态事务 + 决策行同事务提交 → 终态）
                                                                      │
                       CharacterStateRepository（applyGlobal/applySession + txFinalizer 钩子；BUSY/CAS 重试）
                       BehaviorDecisionRepository（behavior_decisions：条件插入 / 定稿 / 查询 / 恢复）
                                                                      │
                                                                      v
                                                       SQLite（唯一状态真相：character_state / character_session_state / events / behavior_decisions 摘要）
```

硬边界：
1. Behavior Engine 不碰数据库/网络/LLM/UI；输入确定 → 输出确定；时间通过 `nowMs` 显式传入；规则按 (priority 降序, id 升序) 固定求值；信号经门限后按固定键排序（输入顺序无关）。
2. LLM（未来）只能提供 `BehaviorSignal`（白名单 type/source/confidence/params/时间窗），**没有**任何字段能表达「把 energy/emotion 设为某值」；非法/低置信度/过期/未知参数一律拒绝并留痕；模型失败/非法 → 规则层独立兜底（origin=rule），不虚构状态。
3. 状态变化只能是注册规则产出的 `StateProposal`，经 StateUpdater 校验并由 CharacterStateRepository 持久化。
4. Definition 通过既有 `CharacterDefinitionResolver`（不重写 Resolver）；`LegacyFallback`/缺失时行为引擎只走信号/状态规则 + 中性兜底，**不读取 privatePrompt 原文**。
5. 用户关系（`operators.userRelation`/`intimacy`）只读取快照放入引擎输入（当前内置规则未使用它改变 proposa/内容；关系只读且不作为可写数据，不新增第二套关系真相）。
6. `behavior_decisions` 只存决策摘要与审计元数据，**不存 Runtime 完整快照**；`character_state` / `character_session_state` 仍是唯一状态真相。

---

## 2. BehaviorDecision 数据模型

### 2.1 逻辑模型

`BehaviorDecisionDraft`（引擎输出，未持久化）：`phase`、`origin`(rule/hybrid/model)、`content`（6 个白名单枚举字段）、`confidence`、`ruleHits`、`proposals`、`fallbackReason`。

`BehaviorDecisionContent`：`intent / interactionStyle / initiative / emotionalExpression / conflictStrategy / socialBoundary`。
白名单：intent `{respond, refuse, boundary, share_initiative, stay_silent}`；style `{warm, playful_defensive, guarded, cold, formal}`；initiative `{none, low, high}`；expression `{expressive, restrained, flat}`；conflict `{none, defend_position, deescalate, set_boundary}`；boundary `{open, cautious, closed}`。

一致性约束（`BehaviorDecisionRules.validateContent`，不合法 → 回退中性 `NEUTRAL` 并记录 fallbackReason）：
- `intent=stay_silent ⇒ initiative=none`
- `conflict_strategy=set_boundary ⇒ interaction_style ∈ {guarded, cold, formal}`
- `intent=refuse ⇒ emotional_expression ∈ {restrained, flat}`
- `canon_constraints` 结构化硬约束：`forbid_<field>=<value>`（field ∈ intent/interaction_style/initiative/emotional_expression/conflict_strategy/social_boundary；未识别文本忽略）→ 命中即判不合法并回退中性。

`RuleHit`：`ruleId, ruleVersion, priority, reason, confidence`。

`BehaviorDecisionRecord`（持久化记录）：`id, decisionId, characterId, sessionId, turnId, phase, scope, origin, status, inputRevision, content(6 字段), confidence, ruleHits, proposals(全部, JSON), validation(DecisionValidationSummary JSON), appliedEventIds(JSON), failureReason, createdAt, updatedAt`。

### 2.2 关联

- Decision → 事件：`behavior_decisions.applied_event_ids`（实际应用的事件 event_id 列表）。
- 事件 → Decision：`character_state_events.decision_id`（Repository 写入时传入；init/system/reset 恒为 ''）。
- 双向一致性由「同一事务写入 + 定稿」保证：`appliedEventIds` 等于该事务写入事件的 event_id（回滚则两边都不存在）。
- 按 turn 查询：`listByTurn(characterId, sessionId, turnId)` 返回该 turn 所有 phase/scope 决策；按 session 查询：`listBySession(characterId, sessionId)`；按状态查询：`listByStatus`。

---

## 3. StateProposal 数据模型

`StateProposal(facet, mode, delta, absolute, emotionType, phase, confidence, reason, ruleId, ruleVersion, priority)`：
- `facet` ∈ `{emotion, energy, social_battery, tension, temp_emotion}`；`scope` 由 facet 决定（emotion/energy/social_battery=global；tension/temp_emotion=session）。
- `mode` ∈ `{none, delta, absolute}`：**`none` 明确表示「未提出变化」**（不得携带 delta/absolute；与 `absolute=0` / `delta=0` 语义完全不同）。
- 数值 facet：`delta` 增量 或 `absolute` 目标值；情绪 facet：`absolute` 为「提高到目标值」的 **max(old, target)** 语义（§19.2 行为层合并口径），`delta` 可表达下降/抵消；必须带 `emotionType`。
- `phase` 必须等于所属决策的 phase。
- 形状非法（mode/值/type/confidence/ruleId/phase）→ 拒绝并记录 `RejectedProposal(code)`。

---

## 4. StateUpdater（确定性边界）

输入：proposals、phase、`globalBase`（读时衰减后的当前全局 facet 值）、`sessionBase`（可空）、`sessionAvailable`、nowMs。
输出 `UpdaterOutcome`：`globalRequests / sessionRequests`（StateChangeRequest 列表）、`accepted / trimmed / rejected / conflicts / overridden`、`dryRunOk / dryRunError`、`statusHint` ∈ {no_op, applied, partially_applied, rejected}、可序列化 `DecisionValidationSummary`。

合并规则（按 facet / 情绪 type 分组；组内按 `(priority 降序, ruleId 升序)`）：
1. 最高优先级层（同 priority 多条）决定该 facet/type；更低层全部记 `overridden`（不应用）。
2. 数值 facet 顶层：
   - 顶层同时存在 ABSOLUTE 与 DELTA → 冲突 `same_tier_absolute_delta_conflict` → 该 facet 全部拒绝；
   - 顶层仅 ABSOLUTE：目标必须在 [0,1]（否则 `target_out_of_range` 拒绝）；同层不同目标（差 >1e-9）→ 冲突 `equal_priority_target_conflict`；同目标去重；结果 = 目标值；
   - 顶层仅 DELTA：求和；超 ±0.35 裁剪到 ±0.35（记 `TrimmedProposal(delta_clamped)`）；
   - 结果 clamp01，实际变化 0 → 不生成请求（记 overridden）。
3. 情绪 facet 顶层（按 type）：
   - 顶层同时 ABSOLUTE + DELTA → 冲突（该 type 拒绝）；
   - 顶层仅 ABSOLUTE：target ∈ [0,1]；取最大 target；新值 = `max(old, maxTarget)`（§19.2：旧值更高保留旧值，不降低）；多个 ABSOLUTE 取最大是确定性 max 语义；
   - 顶层仅 DELTA：新值 = clamp01(old + Σdelta)；
   - 步长 ≤0.35：超出裁剪（记 `emotion_step_clamped`）；
   - 新值 <0.05 → 换算为把强度降到 0 的 delta（Repository 剪除）；|delta|≤0.35；
   - 实际变化 0 → 不生成请求。
4. Session 隔离：无 session 上下文（sessionBase=null 或 sessionAvailable=false）→ session facet 提案全部拒绝 `session_scope_unavailable`，**不**改写进 global。
5. 请求生成：每种 kind 合并为一条 `StateChangeRequest`：`emotion_change`（所有 type 的 EmotionDelta，按 type 升序）、`energy_change`/`social_battery_change`/`energy_and_battery_change`（energy 与 social 同时存在时用合并 kind）、`tension_change`、`temp_emotion_change`。cause=`"behavior:<ruleId>"`（≤80），confidence=提案最小 confidence。
6. **dry-run 复核**：用 M2-B `CharacterStateRules.planGlobal/planSession` 对生成的请求与 base 做一次预演；任一 Invalid → `dryRunOk=false`，清空全部请求并把已接受项转 rejected(`dry_run_invalid`) —— 非法请求永不进入 Repository。
7. 空提案 / 全 NONE / 全零变化 → `no_op`，无请求（避免无意义状态事件）。
8. 复用 M2-B 常量：`MAX_STEP_DELTA=0.35`、`EMOTION_PRUNE_THRESHOLD=0.05`、clamp [0,1]；不维护第二套范围。

语义说明（【裁决 D-1】）：提案为绝对值而 Repository 是 delta 语义——StateUpdater 按「当前读视图 base」把绝对目标换算为 delta；如果写事务内实际物化基准与读视图不同（例如 >24h 残余衰减或并发冲突后重读），Repository 只在最新状态上应用该 delta（M2-B 语义）。因此极端边界下绝对目标为近似值（不保证精确等于 target），但不会产生越界或非法状态。列为 P3 记录，未来可扩展 Repository 的「设为绝对值」请求类型。

---

## 5. 规则架构与内置规则

`BehaviorRule`：`id`(全局唯一)、`version`(≥1)、`priority`、`enabled`、`allowedFacets`、`evaluate(BehaviorRuleInput) → NotMatched | Matched(partialContent, proposals, confidence, reason)`。
`BehaviorRuleRegistry`：构造时校验 id 唯一/非空/version≥1；启用规则固定排序 `(priority desc, id asc)`；求值时强制改写提案元数据（ruleId/ruleVersion/priority/phase = 输入 phase），过滤越权 facet（不在 allowedFacets 的提案被丢弃）；重复 id → `BehaviorInvariantException`。
引擎内容合并：按排序逐字段取第一个非空值；同优先级不同值 → 保留排序靠前者并记录 `ContentConflict`；合并后做白名单/一致性/canon 校验，失败回退 `NEUTRAL`（若 canon 也禁止中性 → 记录 `neutral_violates_canon` 并仍用中性）。

内置规则（id / version / priority / 触发 / 内容 / 提案）：
| 规则 | 优先级 | 触发 | 行为内容 | 状态提案（受 StateUpdater 校验） |
|---|---|---|---|---|
| `insult_boundary` | 100 | 信号 `user_insult`（conf≥0.5） | respond/guarded/low/restrained/set_boundary/closed | emotion anger Δ +0.15*(0.5+0.5*intensity)；social_battery Δ -0.05；有 session 时 tension Δ +0.10 |
| `stay_silent_when_exhausted` | 95 | energy ≤ 0.15 | stay_silent/guarded/none/flat/none/closed | 无（allowedFacets=∅） |
| `apology_deescalate` | 90 | 信号 `user_apology` | respond/warm/low/restrained/deescalate/cautious | emotion anger Δ -0.15；有 session 时 tension Δ -0.10 |
| `affection_warmth` | 80 | `user_affection` 或 `user_gratitude` | respond/warm/low/expressive/none/open | emotion joy ABSOLUTE 0.4（max(old,0.4)）；social_battery Δ +0.05；有 session 时 tension Δ -0.05 |
| `distress_comfort` | 70 | `user_distress` | respond/warm/low/restrained/deescalate/open | emotion calm ABSOLUTE 0.25 |
| `playful_teasing` | 60 | `user_playful` | respond/playful_defensive/low/expressive/none/open | emotion joy Δ +0.10 |
| `high_tension_guarded` | 55 | 会话 tension ≥ 0.6 | -/guarded/low/restrained/deescalate/cautious | tension Δ -0.05（有 session 时） |
| `low_energy_restraint` | 50 | 0.15 < energy < 0.35 | -/-/low/restrained/-/- | 无 |
| `definition_baseline` | 10 | 结构化 Definition 存在且含可映射特征 | 由 trait 表映射（见下） | 无 |
| `neutral_baseline` | 0 | 总是 | NEUTRAL（respond/warm/low/restrained/none/open） | 无 |

Definition trait 映射（【裁决 D-6】首版稳定表，未识别 id 忽略；`profile == null`（LegacyFallback/无定义/无效定义）→ NotMatched，不读原文）：
`warmth≥0.7→style warm`；`reserve≥0.7→guarded`；`expressiveness≥0.7→expressive / ≤0.3→restrained`；`initiative≥0.7→high / ≤0.3→low`；`assertiveness≥0.7→defend_position`；`sociability≥0.7→open / ≤0.3→closed`；`canon forbid_*=*` 在基线阶段规避。

---

## 6. 语义信号接口（LLM 语义层，未接真实 LLM）

- `BehaviorSignal(type, confidence, source, params, issuedAtMs, validUntilMs)`；types 白名单：`user_insult/user_apology/user_affection/user_gratitude/user_distress/user_playful`；sources：`llm/rule/system`；params 白名单仅「强度/程度」：`intensity`(insult/affection/gratitude/distress/playful)、`sincerity`(apology)，范围 [0,1]。
- `BehaviorSignalGate.filter(signals, nowMs, semanticLayerStatus)`：拒绝 `unknown_type`、`unknown_source`、`confidence` 非 [0,1]、`confidence < 0.5`（low_confidence，仅参考）、`unknown_param`、`param_not_finite`、`param_out_of_range`、`issued_in_future`、`expired`、`invalid_time_window`、语义层 FAILED/INVALID 时的 llm 来源信号（`semantic_layer_failed`）；最多接受 8 条（超出按确定性排序截断 → `too_many_signals`）；接受的信号按 `(type, source, confidence, issuedAt)` 排序 → 与输入顺序无关。
- 安全结论：模型无法通过任何字段直接指定最终状态（`set_energy` 等未知类型被拒、`energy` 等参数名不在白名单被拒）；即使合法信号通过，也只能触发白名单规则，规则提案仍需 StateUpdater + Repository 校验。
- origin：语义层 OK 且有被接受的 llm 来源信号 → `hybrid`；否则 `rule`；`model` 保留不使用。语义层 FAILED/INVALID → 强制 `rule` + fallbackReason。
- 降级：语义层失败/非法信号 → 规则层独立产出；若规则层也没有任何被采纳提案 → 决策 `status=fallback`（无状态写入）。

---

## 7. Schema 39 与持久化【裁决 D-5】

依据总体设计 §6.1/§6.5：`38.sqm`（38→39）建 `behavior_decisions` + 索引（只加新表/索引，不改任何旧表/旧数据/旧迁移）。表在 `BehaviorDecisions.sq` 同时声明（fresh 走 .sq，升级走 38.sqm）。

列：`id PK AUTOINCREMENT`、`decision_id TEXT NOT NULL UNIQUE`、`character_id`、`session_id`、`turn_id`、`phase('pre'/'post')`、`scope('global'/'session')`、`origin('rule'/'hybrid')`、`status('proposed'/'applied'/'partially_applied'/'rejected'/'fallback')`、`input_revision`、6 个行为枚举列、`confidence`、`rule_hits_json`、`state_proposal_json`、`validation_json`、`applied_event_ids`、`failure_reason`、`created_at`、`updated_at`。
索引：`behavior_decisions_char_created`(character_id, created_at DESC)、`behavior_decisions_turn_id`(turn_id)、`behavior_decisions_session`(session_id)、部分唯一索引 `behavior_decisions_turn_phase_scope`(character_id, session_id, turn_id, phase, scope) WHERE turn_id <> ''。
相对 §6.1【建议】表的扩展（均为 M2-D 裁决，明确记录）：增加 `phase`、`scope`、`input_revision`、`confidence`、`rule_hits_json`、`validation_json`、`failure_reason` 列；将 `applied_event_ids` 由「逗号分隔/JSON 数组」定为 JSON 数组；增加 turn/phase/scope 部分唯一索引。未包含 Runtime 快照字段。逻辑外键（无 DB FK，项目惯例）；保留/清理策略沿用设计候选 30 天（未实现清理任务，P3）。

`BehaviorDecisionRepository`：
- 事务内原语（供 Coordinator 在同一 `db.transaction` 内调用）：`insertDecisionInTx`（`INSERT … SELECT … WHERE NOT EXISTS (decision_id 相同 OR turn 键相同)` → 1/0 行）、`finalizeDecisionInTx`（`UPDATE … WHERE decision_id=? AND status='proposed'`）。
- 独立事务 API：`createProposed`（幂等：重复 → Duplicate(existing)）、`finalizeProposed`（只允许 proposed→四终态；终态修改 → InvalidTransition；不存在 → NotFound；BUSY 最多 2 次尝试）、`recoverStaleProposed(createdBeforeMs, nowMs)`（proposed → rejected/abandoned_stale_proposed，条件更新仅触 proposed）、查询：`getByDecisionId`、`getByTurnPhaseScope`、`listByCharacter`(created DESC, id DESC)、`listByTurn`(created ASC, id ASC)、`listBySession`、`listByStatus`、`listProposedOlderThan`、`countForCharacter`。
- 错误语义复用 M2-C 分类器（BUSY 重试、LOCKED 不重试、其他保留 cause → DatabaseError）；corrupt JSON → BehaviorInvariantException 上抛。

### 7.1 决策状态流转（【裁决 D-4】）

```
proposed ──► applied
proposed ──► partially_applied
proposed ──► rejected
proposed ──► fallback
applied / partially_applied / rejected / fallback = 终态（不可再修改；任何再次定稿 → InvalidTransition）
```
- `applied`：全部有效提案已应用（或无提案且非语义层失败）；`applied_event_ids` = 本次事务事件 ID（无事件时为空数组）。
- `partially_applied`：状态已应用，但 StateUpdater 有被拒绝/冲突的提案（部分字段被拒）。
- `rejected`：全部提案被拒（无状态写入）/ 状态条件冲突 / 数据库失败 / 部分重复冲突 / 陈旧 proposed 恢复。
- `fallback`：语义层 FAILED/INVALID 且规则层没有任何被采纳提案（不写状态）。
- 终态不可修改；重新提交同一 decisionId / 同 `(character, session, turn, phase)` → `AlreadyDecided(existing)`（不发第二条事件、不推进 revision）。
- 程序中断遗留 `proposed`：Coordinator 真实链路把「决策行插入 + 状态 + 事件 + 终态」放在**同一个 db.transaction** 内，崩溃只会全有或全无，不会提交 proposed；外部显式 `createProposed` 遗留的 proposed 由 `listProposedOlderThan` 识别 + `recoverStaleProposed` 标为 `rejected(abandoned_stale_proposed)`；Coordinator 遇到已有 proposed 不再应用状态（AlreadyDecided(proposed)）。
- pre / post 为**独立决策行**（phase 不同；唯一键含 phase），post 不修改 pre 行【裁决 D-2】。

---

## 8. State Repository 的最小衔接扩展与事务边界【裁决 D-3】

`CharacterStateRepository.applyGlobal/applySession` 新增可选尾部参数 `txFinalizer: ((StateTxSummary) -> Unit)? = null`（默认 null → 既有行为逐字节不变，M2-B/M2-C 全部测试原样通过）。Repository 在状态写入事务内、事件写入之后、事务返回之前调用钩子（Applied / AlreadyApplied / PartialDuplicate / InvalidRequest 非 bootstrap 路径）；钩子抛异常 → SQLDelight 事务 ROLLBACK（状态、事件、决策同生共死）。bootstrap 无效回滚、CAS 冲突、BUSY 重试等异常路径不调用钩子。

事务矩阵（一个 BehaviorDecision 行 = 单角色 × 单 scope × 单 phase × 单 turn）：
| 步骤 | 内容 | 事务 |
|---|---|---|
| 1 | 幂等预检（同 turn/phase 已有任一 scope 决策 → AlreadyDecided，不写） | 只读 |
| 2 | 读取 Definition/关系/状态视图 + Engine + StateUpdater（纯内存） | 无事务 |
| 3 | 对每个有请求的 scope：`applyGlobal/applySession` 单个 db.transaction 内：读行 → 计算 → 条件 UPDATE → INSERT 事件 → 钩子条件 INSERT 决策行（终态 status/applied_event_ids/validation/failure_reason） | 单事务 |
| 4 | 无请求（空/全拒/兜底）：独立小事务 `createProposed` + `finalizeProposed` 写入终态决策行，不写状态/事件 | 单事务 |
| 5 | 状态冲突/BUSY/LOCKED/DB 错误：状态事务已整体回滚 → 独立小事务写入 `status=rejected`（failure_reason=state_conflict/database_busy/database_locked/database_error），无状态/事件变化 | 独立事务 |
| 6 | 决策钩子唯一键冲突（并发失败方 / 重复 decisionId）：抛内部 abort → 状态事务整体回滚 → Coordinator 返回 `AlreadyDecided(existing)` | 回滚 |

一致性不变量：不存在「applied 但无事件」（applied_event_ids 来自同事务事件）；不存在「事件已提交但决策未定稿」（同事务）；不存在「决策行已插入但状态未更新」（同事务）；冲突/BUSY/失败无部分写入。跨 scope（global+session）为两个独立事务/两个决策行（遵循设计 §6.2「单 scope 单事务」）：一个 scope 失败不影响另一 scope 已提交决策，整体 `Outcome` 会报告错误并携带已提交决策列表。pre/post 互不阻塞、互不回滚。

pre / post 生命周期前置条件（【裁决 D-7】）：
- `Request.persistedMessageId` 必须非空白：pre 表示用户消息已成功持久化（传已入库消息 ID），post 表示模型回复已成功持久化；空/空白（消息入库失败、模型失败、解析失败）→ `Outcome.Skipped("user_message_not_persisted"/"reply_not_persisted")`，**不写任何表**（不创建决策、不 bootstrap 状态、不写事件）。
- M2-D 不接聊天链路：由未来调用方在消息落库成功后调用 Coordinator；测试模拟该前置条件。

---

## 9. 测试策略

- commonTest 纯逻辑（37）：BehaviorEngine 19（无/单/多规则、优先级、同优先级冲突、越权 facet 过滤、非法/低置信度/缺失信号、模型失败、Definition 结构化/Legacy/canon、关系只读、Global/Session 分离、低精力/高张力、确定性（重复+乱序输入）、phase 传递）、StateUpdater 13（全应用/部分拒/全拒/空/NONE vs 0/同 facet 合并与优先级/冲突/Global-Session 隔离/超步长与越界/情绪 max(old,new)/下降剪除步长裁剪/形状错误/base 变化重算）、DecisionModels 5（白名单与一致性、canon、状态流转、信号门限边界、NONE vs 0 形状）。
- appleTest SQL（34）：BehaviorDecisionSqlTest 8（schema39/往返查询与排序/重复 decisionId 与 turn 键/终态不可改与非法流转/陈旧 proposed 恢复/重开/38→39 迁移保留状态与事件）、BehaviorLifecycleSqlTest 16（pre/post 完整链路与事件关联、session 双 scope、幂等重复、重复 decisionId 跨 turn 回滚状态、消息未持久化跳过、模型失败/INVALID 不虚构状态、状态 UPDATE 失败回滚+rejected、事件插入失败回滚+rejected、全拒 rejected、部分拒 partially_applied、条件更新 0 行 Conflict rejected、陈旧 proposed 识别恢复、Definition 结构化/Legacy、关系只读、多轮 pre/post 回放一致）、BehaviorConcurrencySqlTest 10（真实两连接同文件：同 decisionId 并发插入、同 pre 决策并发只应用一次、同 turn/phase 无共享 ID 并发、不同信号同 turn 竞争胜者决定、不同 turn 无丢失更新、session 双 scope 并发、multi-scope 与另一连接并发、决策唯一键失败方状态回滚、事件失败回滚只留 rejected 决策、post 与另一连接 pre 并发独立）。

---

## 10. 风险、限制与 P3

- P3-1【裁决 D-1】：绝对目标在「>24h 残余衰减 / 冲突重读后实际基准变化」时按 delta 近似（见 §4 语义说明）。
- P3-2：`input_revision` 记录的是 Coordinator 首次读取的 snapshot revision；Repository 内部 BUSY/CAS 重试后的实际应用 revision 体现在事件的 `snapshot_rev`（可通过 `applied_event_ids` 查得），不额外回写 decision。未在本次修改 M2-B Repository 的既有重试结构。
- P3-3：跨 scope（global + session）非跨表原子（按设计单 scope 事务拆分）；整体调用可能部分成功（已提交决策列表随 Outcome 返回）。
- P3-4：语义层为接口与门限，未接真实 LLM；`origin=model` 不产生。
- P3-5：`behavior_decisions` 保留期/清理任务未实现（设计候选 30 天）。
- P3-6：`finalizeDecisionInTx` 为事务内原语，本身不做状态流转校验（校验在独立 API `finalizeProposed` 与 Coordinator 路径）；外部直接调用需自担约束。
- P3-7：M2-B 既有 P3（dedupe 顺序、created_at 索引、pre/post 空 turnId、合并后步长、不可达 NotInitialized、暂定衰减参数）本次未处理；仅对 CharacterStateRepository 做了必要的 `txFinalizer` 衔接扩展（默认 null，行为不变）。
- P3-8：Definition trait 映射表（§5）与 canon `forbid_*` 标记是 M2-D 首版【裁决】约定，非 Definition schema 正式字段；未来如需调整应版本化规则（规则 `version` 字段已预留）。
- P3-9：并发测试为确定性交错（两连接 + 钩子精确调度），非随机压力/多进程并发；未验证 Android/JVM/iOS Simulator 运行（本地无 target / 无可用 simulator runtime），macOS arm64 NativeSqliteDriver 已验证，iOS arm64 仅编译。
- P3-10：`Session` 的 `listBySession` 返回该 session 下的 global+session 两个 scope 的决策行（按 session_id 关联，不按 scope 过滤）；需要按 scope 过滤时使用 `getByTurnPhaseScope` 或列表过滤。


---

## 11. M2-D-Review-01 专项裁决：完整重算、CAS/BUSY 与双 Scope 部分成功

> 本节记录 M2-D-Review-01 审计发现的问题、最小修复与最终机制；不改变 §1–§10 的模型/规则/Updater/Schema（Schema 39 未变）。

### 11.1 问题（审计发现，已修复）

初版 Coordinator 只在进入时执行一次 `BehaviorEngine.evaluate` + `StateUpdater.validate`，随后调用 M2-B Repository；Repository 的 CAS/BUSY 内部重试（`MAX_ATTEMPTS=2`）会用**同一份旧 `requests`**（旧 Draft 换算出的 delta）重试。虽然状态写入本身有 revision/元数据条件保护、不会产生非法数据，但存在行为语义缺陷：当并发提交改变了规则所依赖的动态状态（如 energy 降到 ≤0.15 触发 `stay_silent_when_exhausted`，或 tension 升高触发 `high_tension_guarded`）时，旧 Draft 的决策内容/规则命中可能已经过期，却仍被提交（**P1，冲突后继续应用过期行为决策**）。

### 11.2 最终机制（最小修改）

1. **`CharacterStateRepository.applyGlobal/applySession` 新增 `maxAttempts: Int = MAX_ATTEMPTS`**（默认 2 → M2-B/M2-C 行为不变）。Coordinator 调用时传 `maxAttempts = 1`：Repository 不再用旧请求内部重试，CAS 冲突（Conflict）或 SQLite BUSY（DatabaseBusy，含 BUSY_SNAPSHOT）立即返回给 Coordinator。
2. **Coordinator 外层「完整决策循环」（`MAX_DECISION_ATTEMPTS = 2`，首次 + 最多 1 次完整重算）**：每轮都重新执行
   `readGlobal/readSession（最新 Runtime）→ BehaviorEngine.decide（最新状态重新求值）→ StateUpdater.validate（最新 base 重新校验/合并/换算 delta/dry-run）→ 尝试原子提交`。
   当本轮出现可重试失败（`state_conflict` / `database_busy`）且**本轮尚无任何 scope 提交成功、也无并发复用**时：立即中止本轮剩余 scope（防止继续用旧状态处理另一 scope），丢弃旧 Draft，进入下一轮重算；重算不需要先写 proposed、不写 rejected 终态，复用同一 Logical Decision 的 decisionId。
3. **Logical Decision 身份**：每个 scope 的 decisionId 在一次 `decide` 调用内按 scope 稳定复用（第一个 scope 用 `requestedDecisionId`（若有）否则生成；其它 scope 首次生成后缓存）。重算不更换 decisionId、不更换 turnId/phase/nowMs/rawSignals/Definition/关系。
4. **输入 revision 与实际应用 revision**：`behavior_decisions.input_revision` 记录最终成功（或最终失败）尝试中读取到的该 scope snapshot revision；实际应用 revision 由事件的 `snapshot_rev`（= 读到的 revision + 1，或竞争下实际行 revision+1）记录，通过 `applied_event_ids` 即可追溯。`input_revision` 与 `snapshot_rev` 语义明确区分（原 P3-2 已收敛为定义清晰的行为）。
5. **CAS Conflict 与 BUSY 的差异**：
   - CAS Conflict（条件 UPDATE 0 行，由我们抛出）：说明读取行已被别的事务改写；本轮放弃，进入完整重算。
   - BUSY / BUSY_SNAPSHOT（SQLite 锁错误，由 M2-C 分类器识别为 BUSY）：同样放弃本轮并完整重算——因为 BUSY_SNAPSHOT 意味着读快照已过期，读到的状态确实可能已变化；普通写锁 BUSY 重算也无害（重新读到同一状态时结果一致）。
   - LOCKED / 其他数据库错误 / 非重试异常：不重算（LOCKED 不重试语义沿用 M2-C），直接作为 scope 失败处理。
   - 重试预算：Coordinator 完整决策最多 2 轮（首次 + 1 次重算）；Repository 在该路径只尝试 1 次，因此每轮对应一次真实事务尝试；耗尽后失败语义与 rejected 决策见 11.3。
6. **Decision ↔ Event 一致性强化**：状态事务钩子中新增硬不变式——`applied` / `partially_applied` 决策必须至少带一个事件 event_id（`AlreadyApplied` 复用既有事件 ID），否则抛 `BehaviorInvariantException` 使事务回滚；`rejected` 决策恒为 `applied_event_ids=[]`。`insertDecisionInTx` / `finalizeDecisionInTx` 改为 `internal`（仅同模块 Coordinator 可用），且 `finalizeDecisionInTx` 自身校验目标状态（proposed → 四终态之外抛异常），关闭原 P3-6 的「原语无流转校验」风险。
7. **双 Scope 独立提交与部分成功**：
   - 同一轮中按 GLOBAL → SESSION 顺序提交；若某 scope 出现可重试失败且本轮尚无提交 → 中止本轮、整体完整重算（两个 scope 都基于最新状态重新生成）。
   - 若某 scope 已提交成功而另一 scope 失败（非重试或已无重算条件）：已成功 scope 保留不回滚；失败 scope 在独立小事务写 `rejected` 终态决策（failure_reason 保留 `state_conflict`/`database_busy`/`database_locked`/`database_error`），返回 **[Outcome.PartiallyCompleted]**（overallStatus=partially_applied、decisions 含两个 scope 行、events 仅成功 scope 的新事件、failures 列出失败 scope/原因/decisionId）——不会谎称全部成功。
   - 本轮无任何成功 scope 时保持既有强类型返回：全部 `state_conflict` → `Rejected(..., "state_conflict")`；含 busy → `DatabaseBusy`；含 locked → `DatabaseLocked`；否则 `DatabaseError`；decisions 附带 rejected 记录。
   - 再次执行同一 turn/phase：每轮重新查询既有决策，已成功 scope 跳过（不重复应用）；已 rejected 的 scope 为终态（D-4 不可重开）→ 整体返回 `AlreadyDecided(既有行)`；**重新驱动被 rejected 的 scope 必须使用新 turnId**（M2-E 约束）。若某 scope 从未写入决策行（例如进程在 scope 之间中断），再次执行只补做该 scope，不影响已成功 scope。
   - 跨 scope 仍**不是**跨表原子（遵循总体设计单 scope 事务拆分）；本机制保证的是：不谎报、不回滚成功 scope、不重复应用、失败可追踪、整体/单 scope 语义明确。
8. **M2-E 调用边界（使用本接口必须遵守）**：
   - pre 在用户消息落库成功后调用、post 在回复落库成功后调用，传真实 turnId 与已持久化消息 ID；同一 turn/phase 只调用一次，重复调用返回 AlreadyDecided；
   - 收到 `PartiallyCompleted` 时按 failures 记录失败 scope；如需重试失败 scope，使用新的 turnId（rejected 终态不可重开）或等待 M2-E 扩展 retry 机制；
   - 原始语义信号（rawSignals）与 nowMs 在同一个 logical decision 的调用内保持一致（重算只重读 Runtime，不更换信号/时间）；
   - 调用方不要直接调用 Repository 的 in-tx 原语（已 internal）；需要决策必须经 Coordinator。

### 11.3 新增审计测试（真实多连接，`BehaviorRecomputeAuditTest` 7 条）

- A（含 E）：A 首次读 rev2（energy 0.45）命中 playful；B 通过第二连接把 energy 改为 0.10（rev3）；A 的旧 Draft UPDATE 触发真实 SQLITE_BUSY_SNAPSHOT（分类器记录 [BUSY]，探针规则计数证明 BehaviorEngine.evaluate 执行 ≥2 次）；A 重算后最终决策内容/ruleHits 等于最新状态期望（`stay_silent_when_exhausted` 命中、intent=stay_silent、style=guarded、initiative=none、expression=flat、boundary=closed），与旧 Draft 不同；`input_revision=3`、事件 `snapshot_rev=4`；状态/事件/决策一致且 Replay Ok。
- B（含 E）：B 修改无关 facet（calm 0.25）后 A 重算，规则命中不变（仍 playful_defensive），仍成功应用 joy +0.10（不因 revision 变化误拒），`input_revision=2`、事件 snapshot_rev=3，无重复决策，Replay Ok。
- C：两次真实 BUSY_SNAPSHOT 耗尽重算预算（分类器 [BUSY, BUSY]）→ `DatabaseBusy` + rejected 决策（failure_reason=database_busy、applied_event_ids=[]），状态只有 B 的两次提交、A 无部分状态/事件，同 turn 重放 AlreadyDecided(rejected)，新 turn 正常。
- D：相同 Logical Decision 并发竞争（同 requestedDecisionId）→ B 成功一次，A 经 BUSY 重算前发现既有决策 → AlreadyDecided(同一决策)，仅一次状态应用/revision 2/单决策，事件关联一致，Replay Ok。
- Global 成功 + Session 失败（session UPDATE 触发器 ABORT）：`PartiallyCompleted(partially_applied)`，Global 决策 applied 且 2 个事件（bootstrap init 在 rev1 不计入本次应用事件）、Session 决策 rejected(database_error) 且无伪造事件、session 行随事务回滚为 null；同 turn 重放 AlreadyDecided；新 turn 两 scope 正常；双 Replay 一致。
- Global 失败 + Session 成功（global UPDATE 触发器 ABORT）：`PartiallyCompleted`，Global 事务整体回滚（无 global 行/事件）+ rejected(database_error)；Session 决策 applied（init+tension，tension 0.10、rev2）未被回滚；同 turn 重放不重复应用；新 turn 恢复正常。
- 两个多 Scope 决策并发：A、B 同 session 不同 turn；A 经 BUSY 完整重算后两 scope 均成功；4 条决策（2 turn × 2 scope）互不覆盖、session_id/scope 正确；global rev3、session rev3、 anger 0.225、social 0.70、tension 0.20；每个决策 applied_event_ids ↔ 事件 decision_id 双向一致；双 Replay Ok。

### 11.4 P3 更新

- 原 P3-2（input_revision 仅首次读取）→ 已解决：input_revision 记录最终尝试读取的 revision，实际应用 revision 见事件 snapshot_rev。
- 原 P3-6（finalizeDecisionInTx 无流转校验）→ 已解决：原语 internal + 目标状态校验。
- 新增 P3-11：跨 scope 重算限制——若某轮已有 scope 提交成功，另一 scope 随后遇到可重试失败时不整体重算（避免重复应用已成功 scope），失败 scope 记 rejected，需要新 turnId 才能重新驱动。
- 新增 P3-12：被 rejected 的终态决策不可重开（按 D-4）；“同一 turn 的失败 scope 再驱动”需 M2-E 决定是否引入 retry token/新 turn 映射。
- 其余 P3（P3-1 绝对目标近似、P3-3 跨 scope 非跨表原子、P3-4 无真实 LLM、P3-5 清理任务、P3-7 M2-B 既有 P3、P3-8 Definition 约定、P3-9 平台/确定性交错范围、P3-10 listBySession）保持不变。
