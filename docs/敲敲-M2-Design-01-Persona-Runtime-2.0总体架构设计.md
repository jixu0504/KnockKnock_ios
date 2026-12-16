# 敲敲 M2-Design-01：Persona Runtime 2.0 总体架构设计

- 文档性质：**架构设计（Design Only）**——不实现代码，不建表，不修改任何现有文件，不开启 V2。
- 基线：`main` HEAD `7a28452`（封存文档提交；代码 = tag `m1-prompt-infra` → `cc4b3ea`）。
- 设计日期：2026-12-16 20:08 CST；**修订 R1**：2026-12-16（M2-Design-01-R1：统一两阶段互动生命周期 / 重定义衰减 / 会话级状态表定案 / 事件模型与幂等 / SQLite 外键描述 / migration 编号规划 / relationship 主体客体 / 原始 Prompt 回退规则 / BehaviorDecision 与事件关联）；**修订 R1.1**：2026-12-16（三项补充：异常时间前进处理 / StateEvent delta 正式格式与回放 / pre-post 事务边界与 decision 一致性）；**修订 R1.2**：2026-12-16（R1.2-01 异常时间前跳的**累计**物化保护（time_anomaly 三态 + 阈值 + 冻结）；R1.2-02 **revision 级回放**（每个 revision 衰减只执行一次、同 rev 多事件顺序与同 facet 唯一约束）；R1.1 中「逐事件 decay」与「仅单次 24h 上限」规则已被 R1.2 替代）；**修订 R1.3**：2026-12-16（R1.3-01 保护**解除机制**修订：R1.2 的自动解除条件 `now−anomaly_anchor_at ≤72h` 对真实离线 >30 天**永不触发** → 新增「**用户确认解除**（建立新时间基准，丢弃不可信跨度，不补扣）+ 自动解除仅限时钟回到锚点附近」；新增字段 `anomaly_discarded_ms`；纯元数据迁移不推进 revision、不写 StateEvent；**旧 R1.2 的『唯一解除路径 = now−anchor≤72h』不再是现行规则**）；**修订 R1.3.2**：2026-12-16（**修正 R1.3.1 并发论证**：确认解除不推进 revision → 普通状态写入只查 `revision` 无法发现元数据已变更；改为**两层保障**=SQLite 写事务 + **元数据条件 UPDATE**（条件含本次计算依赖的 `time_anomaly`/`last_decay_at`/（保护态）`anomaly_anchor_at` + `revision`）+ 冲突后**回滚→重读→重算**；新增操作矩阵、12 条并发测试、M2-C 强制验证门槛；旧「双方共享 revision CAS 串行点即安全」表述**已撤销**）；**修订 R1.3.1**：2026-12-16（用户确认解除的边界修订：**`now < last_decay_at` 时拒绝确认解除（`last_decay_at` 单调不减）**、`anomaly_discarded_ms` 只累计实际放弃的非负跨度、用户确认解除的 **SQLite 写事务 + CAS（含 `last_decay_at`）+ 受影响行数检查 + 重试 ≤2 + 幂等 no-op** 并发语义；补充 14 条时间/并发边界测试用例）。
- **修订 R1.4**（2026-12-16，M2-B-Fix-01 裁决同步）：新增 §19——Decision-01 首次写自动 bootstrap / Decision-02 情绪 delta 与 max(old,new) 分层 / Decision-03 replay baseline 与 current 对账口径 / Decision-04 dedupe_key NULL 语义 / M2-B 实现参数表（【事实】与【暂定】区分）。
- 唯一新增文件：`docs/敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md`。
- 证据标识：**【事实】**= 已在源码/DB 定义/测试中证实；**【建议】**= 本次提出的未来设计；**【待确认】**= 需后续确认。
- 修订标记：文中「R1-xx」对应本轮审阅意见的落实情况。

---

## 1. 项目背景与设计目标

### 1.1 为什么需要 Persona Runtime 2.0

当前（0.6.0 基线）角色人格就是一段静态文本：`operators.privatePrompt` / `groupPrompt`（`Operators.sq` L1–23 已核实：`privatePrompt TEXT NOT NULL DEFAULT ''`、`groupPrompt`、`userRelation`、`intimacy INTEGER DEFAULT 0`、`emotion TEXT DEFAULT '平静'`、`location`、`activity`、`title`、`description` 等）。运行时没有任何结构化人格、情绪/精力的动态状态机或行为决策层；对话行为完全由 Prompt 中的自然语言规则 + 模型采样决定。0.7.0 / 0.7.1 的两次尝试（六态情绪状态机 + 本地词表触发 + operator_state 等）已被用户封存为废案（`archive/0.7.0-persona-system-abandoned`、`archive/0.7.1-persona-memory-abandoned`），不可合回，仅作经验参考。

M1 已经封存了一套可复用的 Prompt 基础设施（PromptAssembler/Registry/Segment/Report/Estimator、OutputContract/Renderer/Parser、私聊/群聊双引擎 + 开关 `prompt_engine_v2_enabled` 默认 false；详见 `docs/敲敲-M1-Prompt基础设施整体架构审计.md`、`docs/敲敲-M1-进度README.md`）。

### 1.2 设计目标

1. 角色拥有**结构化、可持久化、可版本管理**的静态人格（Character Definition）。
2. 角色拥有**独立于模型调用**的动态状态（Character Runtime）+ **可追溯**的状态事件（State Persistence）。
3. 行为决策（Behavior Engine）把「人格 × 状态 × 关系 × 上下文 × 互动事件」转成结构化行为倾向，交给 Prompt 表达。
4. 复用现有 Memory V2 / impressions / relationships / PLF / Knowledge / 模板占位符 / M1 Prompt Engine，**不重复造记忆系统、不重写 Prompt Engine**。
5. 私聊与群聊**共享 Persona Runtime 核心能力**，保留各自业务差异（单角色 vs 多成员、auto/临时群/导演模式）。
6. 全程**渐进兼容**：旧 `privatePrompt` 原文保留；V2 开关默认关；每个阶段可回退；0.6.0 正式版备份必须可恢复或经可测试迁移恢复。

### 1.3 严格边界（本轮不做的）

本设计不修改 M1 生产代码、测试、Golden、Schema、migration、备份、Git 历史；不开启 `prompt_engine_v2_enabled`；不执行 M1 审计 R0–R3；不创建任何 `.sqm`/`.sq`；不 commit/push。

---

## 2. 当前架构与已有资产

### 2.1 现状核对（本次重读代码后，与 M1 审计一致；如有差异已标出）

| 项 | 状态 | 证据 |
|---|---|---|
| Git | HEAD `7a28452`；tag `m1-prompt-infra` → `cc4b3ea`；工作区 untracked：`artifacts/prod-backup-20261215/` + `docs/敲敲-M1-Prompt基础设施整体架构审计.md`（上一轮审计产物，未提交） | `git status --short` / `git rev-parse` |
| 数据库 Schema | **35**（`shared/src/commonMain/sqldelight/.../db/` 34 个 `.sqm`，最新 `34.sqm`；下一个迁移文件应为 `35.sqm` → schema 36） | 文件计数 + `PlfSqlStoreTest` 口径 |
| 角色表 `operators` | `id PK, name, title, description, gender, avatarUri, location, activity, emotion, intimacy, privatePrompt, groupPrompt, memoryInjection, userRelation, lmb, attack, defense, meldPref, activityLevel, voiceName, voiceSpeed, voicePitch` | `Operators.sq` L1–23 |
| 会话表 `chat_sessions` | `id PK, operatorId, operatorName, lastMessage, lastTime, mode, isPinned, unreadCount, members, rules, avatarUri, mutedMembers` | `ChatSessions.sq` L1–14 |
| 关系表 `relationships` | `id PK, operatorId, relatedOperatorId, relatedOperatorName, type, intimacy, isPreset, note`；唯一索引 (operatorId, relatedOperatorId) | `Relationships.sq` |
| 印象表 | `impressions`（ownerType/ownerId/characterId/layer/subject/predicate/value/polarity/factKey/confidence/tone/evidenceCount/firstSeenAt/lastConfirmedAt/status/updatedAt；UNIQUE(ownerType,ownerId,factKey)）+ `impression_history`（人工纠正审计） | `Impressions.sq`；`ImpressionEvidence.sq` |
| 记忆表 | `memories`（老 SHORT_TERM/LONG_TERM）、`memory_items`（L1/L2/L3）、`memory_facts`、`memory_relations`、`memory_links`、`memory_source_queue`、`memory_batches`、`memory_entities`、`memory_lexical`、`memory_anchors`、`memory_usage`、`vector_memories` | `.sq` 清单（M1-D-0 审计 §1.4） |
| PLF | `plf_samples / plf_features / plf_evidence / plf_feedback` 表 + `PlfPromptPort`（私聊/群聊 system 后缀注入） | `PlfSqlStore`、`PrivatePromptWiring`、`GroupPromptBridge` |
| 其它相关表 | `reply_turns`（回复轮次/租约）、`diaries`、`moments*`、`knowledge_bases`、`daily_deliveries`、`gift_records`、`shared_experiences`、`sync_*`、`dispatch_records` 等 | db 目录 |
| Prompt Engine（M1） | `PromptSegment/PromptRegistry/PromptAssembler/PromptAssemblyReport/TokenBudgetEstimator`；`OutputContract(+Renderer/Parser/ParsedOutput(+Adapter))`；`PrivatePromptSegments`(7) / `GroupPromptSegments`(13)；`PrivatePromptAssembler` / `DefaultGroupPromptAssembler` 双引擎按 `settings.promptEngineV2Enabled`（默认 **false**）切换；`PromptRegistry.DEFAULT_SPECS`(17 个参考语义段，含 `persona.traits/values/canon`、`behavior.decision`、`state.emotion/energy`、`impression.context`、`relationship.context` 等**预留 id**，但生产未用) | `prompt/engine/*`、`prompt/contract/*`、`domain/chat/PrivatePromptAssembler.kt`、`domain/chat/group/GroupPromptAssembler.kt`、`SettingsRepository.kt` |
| 私聊入口 | `ChatEngine` → `domain.chat.PromptAssembler` 接口 → `PrivatePromptAssembler.build`（`PrivatePromptWiring` L90 构造，默认 Legacy） | `ChatEngine.kt` L466/920/1095/1151；`PrivatePromptWiring.kt` L90–97 |
| 群聊入口 | `GroupChatEngine.sendGroupMessage/runTurn/prepareGroupTurn` → `GroupPromptAssembler` 接口 → `DefaultGroupPromptAssembler.assemble`（`GroupChatBridge.kt` L121 构造；其 `contextSource = EmptyGroupContextSource` L124/L1205） | `GroupChatEngine.kt` L540–556；`GroupChatBridge.kt` L118–132 |
| 群聊解析 | `GroupReplyParser.parseGroupReply`（L298；回合状态 7 字段 + 成员体【发言人: 标识】/【心情】/旁白/三级降级） | `GroupReplyParser.kt` |
| 私聊解析 | `DefaultReplyCodec.normalize` → `parseScriptResponse`（L387）→ `OutputContractParser.parsePrivate` + `ParsedOutputAdapter.toOfflineModeResponse`；`AIService.parseScriptResponse` 无生产调用方（M1 审计 P2-1） | `ReplyCodec.kt` |
| 记忆/印象/关系/知识/PLF 进入 Prompt 的通道 | 私聊：`PrivateContextProviders`（`stableImpression` 仍走 `memoryV2.buildPrivateStableImpression` 而非 impressions 表；`personalMemory/relationshipMemory/publicMemory/knowledgeContext/shortTermMemory/groupContext`）+ 模板占位符 + `plf.systemSuffix`。群聊：`GroupOptionalContext` 7 槽通过 `GroupContextSource.optionalBlock`（**iOS 生产为 Empty → 恒空**）+ 模板占位符 + PLF。**impressions 尚未进入任何 Prompt 路径** | `PrivatePromptWiring.kt` L125–127；`GroupPromptAssembler.kt` L311 起；M1 审计 P2-8 / C6 |
| 状态语义的既有字段 | `operators.emotion`（默认 `平静`，JSON 模式下写入原始字符串，非结构化状态机）、`operators.intimacy`（0–100 展示用；0.6.0 起不进 Prompt）、`operators.location/activity`（文本）、`PrivateTurnState`（settings `private_turn_state_<sessionId>` 的 continuity/turn 字段）、`settings.groupTurnState`（群聊回合状态） | `Operators.sq`；`ChatEngine.buildNextTurnState` L765；`PromptModuleDefaults` |
| 当前生产实际路径 | 私聊 + 群聊 **Legacy**（V2 关闭）。M1 封存测试基线：1045 tests / 7 existing failures（**记录值**，未重跑） | M1 README |

> 与 M1 审计报告差异：无代码层差异；仅新增了一份未提交的 M1 审计文档（untracked）。Schema 仍 35，与审计一致。

### 2.2 风险与约束（设计必须绕开的坑）

- 0.7.0/0.7.1 失败教训（已封存，**不得复用其代码，只能借用已验证的事实**）：① 提示词改了错误的层（模板常量 ≠ 运行时组装路径）；② 正则解析多行标签 bug；③ 行为层「宠着接住」与情绪冲突；④ 模型自报情绪不稳定（永远低档）；⑤ 好感自动增减需要明确规则。→ 本设计要求：单一权威数据源 + 本地规则边界 + 双端测试 + golden 回归。
- M1 审计 P2 项（不阻塞设计，但影响本设计的落地顺序）：报告无消费者（P2-3）、群聊回合状态解析与契约两处（P2-2）、`EmptyGroupContextSource`（P2-8）、impressions 未入 Prompt（C6）、Legacy 双轨协议文本（P2-4）。

---

## 3. Persona Runtime 2.0 总体架构

### 3.1 六层职责（【建议】）

| 层 | 负责 | 不负责 |
|---|---|---|
| **Character Definition**（静态人格） | 结构化人格数据、版本、原始人设兼容、渲染成段文本 | 运行时变化、情绪/精力 |
| **Character Runtime**（动态状态） | 状态读取、规则约束、状态机转换、时间衰减（纯计算）、作用域、生命周期 | 直接写 Prompt、直接调模型 |
| **State Persistence** | 状态快照 + 追加事件（同事务）、幂等、并发修订号、读取时**不写回**、从备份恢复 | 业务判断 |
| **Behavior Engine** | 结合人格/状态/关系/上下文/互动事件产出结构化 `BehaviorDecision`（含状态变更**提议**） | 直接改数据库、直接拼 Prompt |
| **PersonaContextBuilder**（Context & Memory 整合） | 读 definition/state/decision + 复用 Memory V2/impressions/relationships/PLF/Knowledge，渲染成段文本 → 填 `PromptAssemblyContext.values` | 不拼 system、不解析输出、不写状态 |
| **Prompt Integration（M1 复用）** | `PromptAssembler` + 注册表 + `OutputContract` + 报告 | 不读数据库、不做决策（保持 M1 纯净边界） |

### 3.2 数据流方向（**单向**）与两阶段互动生命周期（R1-01）

数据流：`ChatRuntime(私聊/群聊) → 互动理解/规则信号 → BehaviorEngine → StateProposal → StateUpdater(校验) → 事务写 state/events → PersonaContextBuilder → M1 PromptAssembler → 模型 → 输出解析 → ChatRuntime 落库`。**Prompt Engine 永不反向写状态**。

一次互动严格分两个阶段（两阶段在所有图/流程/测试中一致）：

**阶段 A —— 用户输入阶段（pre，模型调用之前）**
1. 用户消息**成功持久化**（`chat_messages` 落库；失败则整轮中止，不做后续）。
2. 互动语义理解：本地规则信号（确定性）+ 可选 LLM 语义信号（可关、可超时降级）。
3. `BehaviorDecision` 生成（`decision_id` 此时分配；`status='proposed'`）。
4. `StateProposal`（该 decision 的）生成。
5. Runtime/StateUpdater 规则校验 → 应用**仅「已确认的用户输入影响」**（`phase='pre'` 事件），**必须**是确定性可判定的：规则层信号（如用户明确辱骂/明确拒绝/明确道歉 → emotion 下限/上限、energy/social_battery 消耗）、用户本轮互动导致能量/社交电量下降等；**不得**提前假定角色会回复、假定回复内容、假定道歉会被接受。
6. 同事务（单角色，`transaction {}`）写：`phase='pre'` 事件 + 快照（state/session，revision+1）+ `behavior_decisions`（status/applied_event_ids）——提交成功后才进入第 7 步（见 §6.2 / 图 6）。
7. `PersonaContextBuilder` 构建上下文（读取**已提交**的 state，读时衰减 → 内存计算，不写回）。
8. `PromptAssembler` 组装（V2 开时）；Legacy 不变。
9. 模型调用生成回复。

**阶段 B —— 回复完成阶段（post，回复成功落库之后）**
1. 模型回复返回。
2. 输出解析（私聊 `DefaultReplyCodec`/`OutputContractParser`；群聊 `GroupReplyParser`）。
3. 回复消息与 turn 持久化（`chat_messages` + `reply_turns` 状态更新——沿用现有流程）。
4. **成功落库后**：评估「依赖实际回复结果的后续状态变化」（如 `phase='post'` 事件：回复成功带来的情绪强化/回落、角色主动行为后的能量支出、对方已回应的安全感恢复等），由 BehaviorEngine 产出的 post proposal 或规则层评估。
5. StateUpdater 校验 → 同事务写快照 + `phase='post'` 事件；`decision_id` 关联到该 decision 的 `status` 更新。

**两阶段边界规则**
1. **可发生在模型调用之前的变化**：仅由**已确认的用户输入**决定的状态（用户消息已落库 + 规则/语义信号 + 确定性校验）；写 `phase='pre'`。
2. **必须等待回复成功落库的变化**：任何依赖「角色实际回复了/回复了什么/对方收到并回应」的后果（回复成功奖励、关系缓和/恶化、主动发起后消耗、道歉被接受）；写 `phase='post'`。**不得**在 A 阶段假定回复成功而提前记 post 变化。
3. **模型失败时哪些状态保留**：A 阶段的 `pre` 变化（已提交）**保留**（它们只依赖已落库的用户消息）；不产生 `post` 变化；`decision.status` 记 `applied/partially_applied/rejected` 按 pre 结果定，post 部分标 `pending` 未发生（或不产生）；回复失败本身按现有回复失败/重试策略处理，不改状态。
4. **不得提前假定**：角色会回复、回复成功、角色态度变化、道歉/示好被接受、对方会回复/会同意；也不要为「未发生的 post」记占位事件。
5. **两阶段的幂等标识**：同一 turn 用不同 `phase` 区分 → `dedupe_key = "<scope>|<characterId>|<sessionId>|<turnId>|<phase>|<kind>"`（`phase ∈ {pre, post, system}`；`scope ∈ {global, session}`；system 为 init/reset 等无 turn 事件用 `turnId=''`、`phase='system'`）。同一 turn 的 pre 与 post 事件互不冲突；重复请求（网络重试/回调重复/应用重启恢复）按 `dedupe_key UNIQUE` 去重。
6. **关联**：`behavior_decisions.decision_id` ↔ `character_state_events.decision_id`（可空：纯规则/系统事件为 `''`）；一个 decision 可对应 0..N 条事件（pre 若干 + post 若干），用 `decision_id` + `phase` 均可查；`decision.status` 由实际应用结果汇总（§7.5）。

### 3.3 与现有模块的对齐

- 可复用的 M1 语义段 id（`PromptRegistry.DEFAULT_SPECS` 已预留，生产注册表 M2-F 时按需增加 specs）：`persona.identity`（现有）、`persona.traits`、`persona.values`、`persona.canon`、`behavior.decision`、`state.emotion`、`state.energy`、`relationship.context`（群聊已注册）、`impression.context`、`memory.context`、`knowledge.context`、`user.profile`、`voice.plf`、`output.contract`、`output.narration`。
- 现有 `operators` 字段继续作为**兼容数据**：`privatePrompt`/`groupPrompt` 原文不删；`emotion`/`intimacy`/`location`/`activity` 逐步由新 Runtime 接管（见 §5.4 迁移）。
- `impressions` / `relationships` / `memory_items` / `plf_*` / `knowledge_bases` 原样复用，不建第二套。

## 4. Character Definition 数据模型（模块一）

### 4.1 数据形态（【建议】）

**双轨并存**：
- **原文轨**：`operators.privatePrompt` / `groupPrompt`（及 `description`/`title` 等）**保持原样**，仍是人工编辑入口与回退源。
- **结构化轨**：新表 `character_definitions`（按 `character_id` 版本化，`profile_json` 存结构化人格）。结构化数据由「规则抽取 + 人工确认 / 用户手工编辑 / 导入」产生，**不自动覆盖原文**。

`profile_json`（schema_version=1，候选结构）：

```json
{
  "schema_version": 1,
  "identity": { "role": "", "background": [], "affiliation": [] },
  "core_traits": [ { "id": "independence", "level": 0.85, "note": "…可观察行为解释…" } ],
  "values": [ { "value": "…", "priority": 1, "note": "…" } ],
  "social_traits": [ { "id": "…", "level": 0.6, "behavior": "…" } ],
  "behavioral_patterns": [ { "situation": "被贬低", "tendency": "…" } ],
  "canon_constraints": [ "…原作不可改事实…" ],
  "speech_profile_ref": "plf:operatorId",
  "extra_dimensions": [ { "id": "……", "note": "…角色专属维度…" } ]
}
```

- `core_traits/social_traits` 的 `level` 是**倾向参考**，不作为硬数值直接进 Prompt（渲染为自然语言“倾向描述 + 可观察行为”）。
- 每个维度可带可观察行为解释（遵循计划书 §3.1）。
- 角色可拥有专属维度（`extra_dimensions`），不强制统一七维模型。
- 字段 JSON vs 关系型：**结构化人格整块适合 JSON（版本整体替换、差异比较、导入导出）；需要查询/过滤的只有 `character_id/version/source/updated_at/active` 等元数据列**。

### 4.2 表设计（候选，M2-A 才建）

`character_definitions`：

| 字段 | 类型 | 必填 | 含义 | 默认/约束 |
|---|---|---|---|---|
| character_id | TEXT | 是 | = `operators.id` | 逻辑外键引用 operators(id)（SQLite 支持 FK 但本项目未启用/未声明，见 §6.1 外键说明；完整性由 Repository/事务维护） |
| version | INTEGER | 是 | 该角色的人格版本，自 1 递增 | PK 之一；`UNIQUE(character_id, version)` |
| schema_version | INTEGER | 是 | profile_json 结构版本 | DEFAULT 1 |
| profile_json | TEXT | 是 | 结构化人格 JSON | DEFAULT '{}' |
| source | TEXT | 是 | manual / extracted / imported / migrated | DEFAULT 'manual' |
| private_prompt_hash | TEXT | 否 | 生成草稿时的 `operators.privatePrompt` 哈希（仅用于检测原文已变更/过期提示） | DEFAULT '' |
| is_active | INTEGER | 是 | 当前生效版本 | 0/1；每角色仅 1 条 active（部分唯一索引 `WHERE is_active=1`） |
| group_prompt_hash | TEXT | 否 | 生成草稿时的 `operators.groupPrompt` 哈希（与 private 分开追踪；群聊模板用） | DEFAULT '' |
| created_at | INTEGER | 是 | epoch millis | DEFAULT 0 |
| updated_at | INTEGER | 是 | epoch millis | DEFAULT 0 |

### 4.3 必须回答的问题

1. **保存形式**：`character_definitions` 版本表 + `profile_json`（JSON 存内容，关系列存元数据）；原文仍在 `operators.privatePrompt`。
2. **原文 vs 结构化**：`operators.privatePrompt` = 原文轨（保留、可编辑、无结构化时作为 fallback 人格文本）；`character_definitions` = 结构化轨（可派生 Prompt 段、可版本比较）。没有 active definition 的角色，Prompt 行为与现在相同（使用原文/模板）。
3. **版本管理**：每次修改新增一行 version+1 并把旧行 `is_active=0`（同一事务）；保留全部历史版本（不删），可回滚到任意版本（设 active）。`private_prompt_hash` / `group_prompt_hash` 分别追踪 `privatePrompt` 与 `groupPrompt`（两个渠道的原文可能各自变化）；用于 UI 提示「原文已变，结构化定义可能过期」，**不自动重置**。
4. **保留原文避免信息丢失**：抽取只生成**有损草稿**（`source='extracted'`，需确认才 active；**不能假定自由文本可无损映射到每个结构化字段**）；原文永不改写；结构化里放 `"unstructured_notes": ["…"]` 保留无法归类/未能映射的内容；见 §4.4 回退与去重规则。
5. **原作设定 vs 用户自定义优先级**：`canon_constraints` 与 `core values` 默认标记为「不可被自动演化修改」；用户手工编辑可覆盖任意字段（用户优先级最高），但 UI 标注「与 canon 冲突」。冲突解决顺序（【建议】）：用户显式设定 > 角色原始 canon > 自动抽取 > 默认值；运行时 Behavior Engine 不得改 `canon_constraints`/核心 values。
6. **不同角色不同维度**：`core_traits.extra_dimensions` 自由列表；schema_version 演进时用 `schema_version` + migration 函数升级 JSON（读时升写时存）。
7. **用户自定义/局部编辑/导入导出**：编辑基于版本表 = 简单；导入导出 = `profile_json` + version + schema_version 的 JSON 文件（选项：包含原文）。局部编辑只需 PATCH JSON 后新建 version。

### 4.4 原始 Prompt 与结构化人格的回退与去重规则（R1-08，【建议】）

| 状态 | Prompt 中的表现（V2 路径） | 说明 |
|---|---|---|
| 无 active definition（或未抽取） | 不注入 `persona.traits/values/canon`；`persona.identity` 仍由模板渲染 `privatePrompt`/`groupPrompt` 原文 → 与 0.6.0 等价的 persona 信息，新段全空（report skip=empty） | 默认状态；70 预置/未迁移角色零变化 |
| 有 active definition，但 `profile_json` 解析失败 / 不支持 `schema_version` | **整体回退**：不注入任何结构化段（等同无 active definition），记 warning；不改库、不写状态 | 解析失败 = 回退，不做部分渲染 |
| active 且解析成功，部分字段缺失 | **只渲染存在字段**；`persona.traits` 只出已有 core_traits；`values`/`canon` 为空则该段为空（skip=empty）；`identity` 为空则 `persona.identity` 继续用模板原文（不重复） | 不用原文补填结构化字段，不虚构 |
| active 且字段齐全 | `persona.identity` 仍承载模板渲染的原文层；新增 `persona.traits`/`persona.values`/`persona.canon` 来自 `profile_json`（**只放结构化要点、不整段复制原文**；每段≤300–400 字；`identity.background` 写摘要≤200 字） | 防重复注入 |

- **避免 raw Prompt 与结构化段重复**：① identity 承载原文整段；② 新增段来自 profile_json 派生要点，抽取器生成时只保留结构化要点（长句截短或移入 `unstructured_notes` 不渲染）；③ 若 M2-F 测试发现重复（canon 原文 vs identity），以「结构化段压缩」为准；④ 用户只要原文时 `active=0` 或关闭结构化段。
- `source_prompt_hash` 拆为 `private_prompt_hash` + `group_prompt_hash`（两渠道分开追踪；只提示过期，不自动重置）。
- **自由文本不能无损映射**：`profile_json` 是有损草稿（`source='extracted'` 需确认才 active；未能归类的放 `unstructured_notes`）；原文永不删、永不改写。
- **回退顺序**：active 且解析成功 → 结构化段 + identity 原文；否则纯原文模式（0.6.0 行为）。

### 4.5 旧数据迁移与失败回退（【建议】，M2-A 设计，不在本轮实现）

- 迁移入口：用户触发/首次打开角色编辑页时「从原文生成结构化草稿」；不自动批量改所有角色（避免对 70 个预置角色 + 自定义角色造成意外行为）。
- 规则抽取：明确字段先规则抽（身份/价值观关键词/风格），模糊处留空；可选 LLM 辅助生成草稿（仅草稿，不覆盖）。
- 回退：若某角色无 active 定义或 `profile_json` 解析失败 → 运行时自动回退「原文模式」（与 0.6.0 相同），不影响聊天；DB 层不删任何旧数据。
- 备份兼容：新表与旧数据无关；旧版本应用读新库不识别新表（SQLDelight schema 迁移 forward-only；降级需用备份恢复——沿用项目铁律）。

---

## 5. Character Runtime 状态模型（模块二）

### 5.1 状态维度、作用域与表归属（R1-03）

| 维度 | 说明 | 范围/边界 | 动态模型（R1-02） | 作用域 | 存哪 |
|---|---|---|---|---|---|
| **Emotion** | 情绪条目 `{type, intensity, startedAt, cause?, source, confidence?}`；类型可扩展（候选：joy/sadness/anger/anxiety/curiosity/embarrassment/frustration/calm/loneliness/excitement） | intensity 0.0–1.0；最多并发 4 条；非线性等级 | 强度指数衰减回 0（半衰期按类型：anger 2h、curiosity 1h、joy 4h、sadness 8h、其余 4–6h；`< 0.05` 剪除） | **全局**（全局快照） | `character_state.emotion_json` |
| **Energy** | 精力 0.0–1.0 | 轮次/活动消耗；向自然基准恢复 | 向基准 0.8 半衰期 8h 回归（E(t)=Ebase+(E0-Ebase)·0.5^(t/h)） | **全局** | `character_state.energy` |
| **Social Battery** | 社交电量 0.0–1.0 | 高频互动下降；向基准恢复 | 向基准 0.85 半衰期 2h 回归 | **全局** | `character_state.social_battery` |
| **Social Desire** | 交流意愿 0..1 | 由 Energy/Battery/情绪推导，只算不存（每轮由 Runtime 按当前值计算） | 派生值 | 全局 | 不存 |
| **Relationship** | 见 §5.1-R 专节（R1-07） | 复用既有字段/表；首版 Runtime 不自动改关系表 | 信任不自动衰减；会话张力在会话表 | 全局（对用户/对角色）+ 会话（张力） | `operators.userRelation/intimacy`（对用户）、`relationships`（角色间）、`character_session_state.tension`（会话张力） |
| **Tension（会话张力）** | 0.0–1.0，当前会话冲突张力 | 会话级（按 sessionId）；临时群只有会话级状态 | 读时向 0 衰减（半衰期 30min） | **会话级** | `character_session_state.tension` |
| **Temporary / 临时群情绪** | 临时群内的短情绪；不进入角色长期情绪 | 0..1 条目列表；量小 | 向 0 衰减（半衰期 15–30min） | **会话级（tmpgroup_ 专用写此表，不写全局快照）** | `character_session_state.temp_emotion_json` |
| **Social Context** | 当前社交情境（由 ChatRuntime/模板提供） | 不进 Runtime 状态表（属 prompt/场景） | — | — | 模板/runtime（不改） |

### 5.1-R Relationship 数据模型（R1-07）

| 关系 | 主体 | 客体 | 存储 | 方向/来源 | 是否属于角色全局状态 |
|---|---|---|---|---|---|
| 角色 → 当前用户 | 角色（`operators.id`） | 用户（单机用户，无独立表） | `operators.userRelation`（文本）+ `operators.intimacy`（0–100，展示用） | 单向（角色→用户）；来源：用户编辑 / 预置 / 旧数据；**首版 Runtime 只读，不自动写** | 是（全局，对应用户） |
| 角色 → 另一角色 | `relationships.operatorId` | `relationships.relatedOperatorId`（+ `relatedOperatorName`） | `relationships(id, operatorId, relatedOperatorId, relatedOperatorName, type, intimacy, isPreset, note)`；唯一索引 (operatorId, relatedOperatorId) | **单向**（A→B 与 B→A 是两行）；来源：预置 `isPreset` / 关系网编辑 / 后续 Runtime 提议（M2 不自动写） | 是（全局角色间），但**归 relationships 表，不归 character_state_events** |
| 角色 → 群成员（同群临时关系/张力） | 角色 | 群成员（另一角色）或群 | 会话级：`character_session_state.tension`（对会话）；对成员的方向性暂无独立字段（M2 不建；群聊如有需要由 `GroupOptionalContext` 模板提供） | 会话级，不持久化为长期关系 | 否（会话级；**不自动写 relationships**） |

规则：
- **首版不扩展 `relationships` 表结构**（不新增 trust/tension 列）；`type/intimacy/note` 沿用；若未来要 trust 轴，单独立项（待确认）。
- Runtime 的 `stateProposal` 里出现 `kind='relationship_change'` → **StateUpdater 拒绝**（`skip_reason='unsupported_kind'`），不写 `relationships`/`operators.intimacy`；只把该 proposal 记进入 `behavior_decisions.state_proposal_json` 并标记 rejected 计数。
- 角色删除时：`relationships` 中作为主体的行由现有删除逻辑处理（按项目既有惯例，逻辑外键由代码维护）；不改 relationships 语义。
- 临时群：只写 `character_session_state`（session_id=`tmpgroup_*`），事件 `session_id=tmpgroup_*` + `scope='session'`；**不写 character_state（全局长期状态）**（全局情绪/精力不被临时群改变；`pre/post` 事件对临时群只写 session 作用域）。

### 5.2 状态取值范围与约束（确定性规则层，【建议】）

- 所有 0–1 连续值 clamp 到 `[0,1]`；单次事件步长上限 ±0.35；同一 `dedupe_key` 只应用一次。
- 情绪：最多 4 条；同类事件 → `intensity = max(old, new)` 并刷新 `startedAt`；新事件可增强/抵消/覆盖旧条目（规则表定义允许的转换，如 calm 不能直接和 anger 同存为最高强度时以新事件为准）。
- 数值/枚举白名单；未知 `kind`/非法枚举 → 整个 proposal 拒绝（不部分应用；`applied` 计数用于 decision.status）。
- **canon/values 不可被状态事件修改**：StateUpdater 只允许 `emotion_change/energy_change/social_battery_change/tension_change/temp_emotion_change/init/reset`（+ 未来明确加的）；Character Definition 只能通过版本表流程修改。
- Runtime 不认识 Prompt：只存/算状态；表达交给 BehaviorEngine + Prompt。

### 5.3 两阶段状态更新 + 时间衰减模型（R1-01 / R1-02）

#### A) 生命周期（与 §3.2 一致）

- **A. 用户输入阶段（pre）**：用户消息已落库 → 规则信号（+可选 LLM 信号）→ BehaviorDecision(`proposed`) → proposal → StateUpdater 校验 → **单个事务**：写 `phase='pre'` 事件 + 快照（revision+1）+ decision.status/applied_event_ids（同事务，§6.2）→ 提交成功后才进 ContextBuilder → Prompt → 模型。
- **B. 回复完成阶段（post）**：模型回复 → 解析 → 回复消息 + turn 落库成功 → post proposal（依赖回复结果的）→ StateUpdater 校验 → **单个事务**：写 `phase='post'` 事件 + 快照（revision+1）+ decision.status/applied_event_ids 追加/重算（同事务）→ 提交。post 失败只回滚 post，不影响已提交的 pre。
- 模型失败：pre 已提交保留；post 不产生；decision.status 按 pre 应用情况定（`applied`/`partially_applied`/`rejected`），post 未执行不加"未发生事件"。
- 幂等：`dedupe_key = "<scope>|<characterId>|<sessionId>|<turnId>|<phase>|<kind>"`；scope∈{global,session}。
- 群聊多角色：见 §5.3-C。

#### B) 衰减公式与边界（【建议】，**读取时纯内存计算，不写回**）

决策（R1-02）：**选择方案「读取时只计算、不落库；在下一次真实状态写入时把衰减结果物化后一起写入」**：
- 读：`loadState(characterId, sessionId?, now)` 读取快照 → 在**内存**应用衰减 → 返回 `DecayedState`；**不 UPDATE、不递增 revision、不写事件**（无副作用、不改库、不产生锁竞争）。
- 写（任何真实状态更新，pre/post/init/reset 的同一事务）：先对快照当前值按 `last_decay_at → now` 物化衰减，再应用本次 delta，写回 `values` + `last_decay_at = now` + `revision = revision + 1`。
- 代价/影响对比（R1-02 要求）：
  - 读时写回：每次读一次 UPDATE（含衰减）→ 读多写多、与业务写抢 revision → 需额外乐观锁重试；且「读失败要不要回滚」引入副作用语义，测试复杂。
  - 读时纯计算：读零写入、无并发冲突面；衰减结果只在下次真实写入时落库；**代价**：同一时刻不同读者可能各自算（结果一致，无副作用）；`last_decay_at` 只在写时推进；事件回放与快照的一致性已明确（见 §6.4）。
  - 结论：选**纯计算**（推荐）；实现最简、行为可预测、不污染 DB/revision。
- 公式与边界：
  - 情绪强度（衰减回 0）：`I(t) = I0 * 0.5 ^ (elapsed / halfLife(type))`；`< 0.05` 时视为消失（剪除）；`halfLife` 按情绪类型（表可配置，候选见 §5.1）。
  - Energy（回归基准 0.8）：`E(t) = 0.8 + (E0 - 0.8) * 0.5 ^ (elapsed / 8h)`（E0>0.8 向下衰减，E0<0.8 向上恢复）。
  - Social Battery（回归基准 0.85，半衰期 2h）：`B(t) = 0.85 + (B0 - 0.85) * 0.5 ^ (elapsed / 2h)`。
  - Tension（会话张力，回 0）：`T(t) = T0 * 0.5 ^ (elapsed / 30min)`；临时群 temp_emotion 半衰期 15–30min。
  - 不衰减：Character Definition、values/canon、关系类型/信任（不随时间衰减）、`relationships` 表。
  - `elapsed = max(0, now - last_decay_at)`（UTC epoch millis，全部 UTC 存储；展示用本地时区）。**时间回拨（now < last_decay_at）：elapsed = 0，不衰减，且绝不把 `last_decay_at` 往回写**；下一次真实写入时 `last_decay_at = old + span`（单调不减）。**异常时间保护（R1.2-01/R1.3-01，§5.3-B2）：`time_anomaly=1` 时 `effective_elapsed = 0`（读写均不做时间衰减）；解除 = 路径 1 自动（时钟回锚点 ±72h，写事务）或路径 2 用户确认（重置 `last_decay_at=now`、记 `anomaly_discarded_ms`、不物化）。**
  - **不再使用旧的「72h cap 截断后推进到 now」**（旧稿缺陷）：读时按真实 elapsed 全量计算（`pow(0.5, elapsed/h)` 对任意长时长数值安全）；写时按 §5.3-B2 的「单次物化跨度上限 24h、只推进已物化部分」分块物化（remainder 永不丢失，指数衰减分段等价）；数值防下溢只需 clamp 到 [0,1] 并保留剪除阈值。
  - 数值 clamp：写回前 `clamp(value, 0..1)`；NaN/Inf 防护（elapsed<0 已处理；非法记录视为 elapsed=0）。
  - 重启/离线：状态在 SQLite；重启 = 再读快照 + 读时衰减；长时间离线后再读，`elapsed` 大 → 情绪衰减接近 0、energy/battery 回到基准，正确。
  - 衰减不写事件（避免事件表膨胀）：回放语义见 §6.4。

#### B2) 异常系统时间处理（R1.1-01 → R1.2-01 → **R1.3-01 定稿**：累计物化保护 + 双路径解除）

> R1.2-01 的**进入保护/冻结**规则保留有效；其**自动解除条件 `now − anomaly_anchor_at ≤ 72h` 是唯一解除路径**这一点被 R1.3-01 修订：真实离线 40 天时 `anchor = last_decay_at` 指向 40 天前，`now − anchor = 40d > 72h`，**自动解除永不触发 → 永久冻结**（R1.2 缺陷）。R1.3 新增 **用户确认解除路径** + 明确信任假设与信息损失。

**无法完全区分（诚实声明）**
> **没有可信外部时间源时，仅凭设备本地墙钟无法准确区分「真实离线时间过长 / 时钟错误前跳 / 时钟被改后又恢复 / 保护态持续但用户正常使用 / 长期不开应用 / 多次前跳回拨」，也无法同时保证「自动恢复」与「绝不错误衰减」两个目标都成立。** 本设计不引入网络时间/后台同步/第三方依赖；采用显式信任假设与用户确认来打破僵局，并如实记录信息损失。

**方案比较（解除机制）**

| 方案 | 长期离线适应性 | 误判风险 | 用户成本 | 持久化复杂度 | 对 StateEvent/revision 回放影响 | 结论 |
|---|---|---|---|---|---|---|
| A 完全自动解除（仅本地时间规则） | 差：40 天真实离线永远不满足 `now−anchor≤72h` | 高：任何「稳定前进」的规则都会被错误时钟（也在前进）确认 → 错误跨度被累计物化 | 0 | 低 | 小 | 否 |
| B 完全人工解除 | 好 | 无自动误判 | 每次都要点（但仅异常时） | 低 | 无（纯元数据，不写事件） | 部分（作为不确定路径） |
| **C 自动解除 + 用户确认解除** | **好**：时钟回锚点附近自动恢复；真实离线 40 天/时钟异常由用户确认恢复 | 自动路径只在「`now` 回到锚点 ±72h」内触发（不可能由 5 年前跳满足）→ 低；用户误确认仅丢弃不可信跨度、不损坏 facet | 异常时 1 次确认（可先看将丢弃的跨度） | 低（+1 字段） | 无（不写 facet 事件、不推进 revision） | **选定 C** |
| D 分阶段恢复（先解除标记再逐步恢复衰减，设恢复期最大物化跨度） | 好 | 中（恢复期仍在物化未知跨度） | 0 | 高（额外恢复态） | 中 | 不采纳（复杂度高，且「逐步物化未知跨度」本身就是错误衰减来源；被 C 覆盖） |

**最终机制（R1.3-01）**：`time_anomaly` 两态（0=normal，1=protected/awaiting_confirmation；**不引入 recovering 态**），解除有**两条路径**：
- **路径 1（自动，可信返回）**：写入事务观察到 `time_anomaly=1` 且 `now ≥ anomaly_anchor_at` 且 `now − anomaly_anchor_at ≤ ANOMALY_GAP(72h)`（= 时钟已回到进入保护时的可信锚点附近，如用户纠正时钟/误跳后回拨）。此时 `elapsed = now − last_decay_at = now − anomaly_anchor_at ≤ 72h` → 同事务：清 `time_anomaly=0 / anomaly_anchor_at=0 / anomaly_detected_at=0`，随后按 **normal** 规则物化 `span=min(elapsed,24h)` 并应用 delta（**不会补偿跳跃年份**，因为 last_decay_at 从未被推进到跳跃值）。**只有写事务能清 flag**（读路径不改库，只按 `effective_elapsed=0` 返回，并由 UI 提示可解除）。
- **路径 2（用户确认，用于不可判定的情形：真实离线 >30 天、时钟异常持续中、多次前跳/回拨）**：UI 显示「时间保护已开启；若当前设备时间已正确，请确认恢复时间流逝」（并在确认前展示「将丢弃的不可信跨度 = now − last_decay_at」，前提 `now ≥ last_decay_at`）。**边界（R1.3.1）：`now < last_decay_at`（设备时间仍早于可信基准，说明回拨未纠正）→ 拒绝本次确认解除**：不清保护字段、不改 `last_decay_at`、不改 `anomaly_discarded_ms`、不改 facet/revision/updated_at；向用户提示「当前设备时间早于可信时间基准，请先纠正系统时间后再确认」；保持 protected 状态直到 `now ≥ last_decay_at`；**禁止用 `last( max(old, now) )` 之类「取大后直接清保护」绕过**（会掩盖时间未纠正的事实）；**不把负跨度计入 `anomaly_discarded_ms`**。
  **确认执行（`now ≥ last_decay_at` 时）**，**单事务、纯元数据变更**（并发语义权威定义见 §6.2「用户确认解除的事务并发保护」）：
  - 在 SQLDelight 写事务（`db.transaction { }`，与项目既有事务封装一致，见 §6.2）内**先读后校验**：记录存在；`revision == 读取时预期 rev`；`time_anomaly == 1`；`now ≥ last_decay_at`；全部通过才更新；
  - `discarded_delta_ms = now − last_decay_at`（≥0）；`anomaly_discarded_ms += discarded_delta_ms`；
  - `time_anomaly=0`；`anomaly_anchor_at=0`；`anomaly_detected_at=0`；`last_decay_at = now`（等于旧值时不变，**永不倒退**）；
  - **不物化任何时间衰减**（`decay_span_ms=0`）、**不改 facet**、**不写 StateEvent**、**不推进 revision**、**不改 `updated_at`**；
  - UPDATE 条件：`WHERE character_id=? AND revision=? AND time_anomaly=1 AND last_decay_at=?`（`last_decay_at` 为读取时原值，防止时间基准被并发修改）；**检查受影响行数**：恰好 1 行 → 提交成功；0 行 → 视为并发冲突/状态已变化，**不得报成功** → ROLLBACK → 重读最新状态：若已 `time_anomaly=0` → 幂等 **no-op（already_normal）**；若仍 protected 且 `now ≥ last_decay_at` → 重算后重试，**最多 2 次**；超过 → 返回明确失败 `confirm_failed_conflict`（无部分提交）；异常 → ROLLBACK；
  - **幂等**：已 normal（重复确认/已自动解除后再确认）→ 影响 0 行 → no-op，不重复累计 `anomaly_discarded_ms`，不改任何字段；
  - 并发关系（R1.3.2 修正）：确认解除**不推进 revision**，因此普通状态写入**不能只靠 `revision` 判断元数据是否仍有效**（例：状态写读 rev=5/time_anomaly=1/last=100 → 确认解除提交（time_anomaly=0,last=200,rev 仍 5）→ 状态写 `WHERE revision=5` 仍成立）。防护见 §6.2「两层保障」：确认解除的条件 UPDATE 含 `revision/time_anomaly=1/last_decay_at=:old_last`；普通状态写 UPDATE 的条件**同时含其计算所依赖的元数据**（`time_anomaly/last_decay_at`，保护态再用 `anomaly_anchor_at`），任一方先提交都会让对方 UPDATE 0 行 → ROLLBACK → 重读最新状态 → 重算（span/衰减/delta/proposal）→ 重试 ≤2；已提交的一方结果保留、不覆盖；细节与操作矩阵见 §6.2。
  - 应用日志 `time_anomaly_user_confirmed{discarded_ms, prev_last_decay_at, now}` 或 `time_anomaly_confirm_refused_clock_behind{now, last_decay_at}` / `time_anomaly_confirm_conflict`。

- **确认操作用户确认的是什么**：确认的是「**当前设备时间是可信的，从现在起作为新的时间基准；保护期间未处理的时间跨度无法验证，放弃补扣**」——不是「确认把旧跨度衰减掉」。**信息损失如实记录**：`anomaly_discarded_ms` 保存丢失的跨度（例如真实离线 40 天 → 用户确认后这 40 天**不补扣**衰减，情绪/精力保持当前值；`discarded_ms = 40d`）。若用户误确认：**facet 数值没有被改、没有删数据**；只重置了时间基准并记 `anomaly_discarded_ms` → 损失仅为「该段未补扣」，可诊断、不可逆（无时间旅行）；UI 在确认前必须显示将丢弃的跨度 + 二次确认。
- **protected 持续 30 天且用户正常使用**：仍保持 protected（不会因为「保护持续久」就自动信任时间）；每次写入冻结时间衰减、非时间 delta 照常（`time_anomaly_entered` 后无 `exit`）；只能由路径 1/2 解除。场景四的答案：**不自动解除，但也不永久冻结——用户可随时确认解除**。
- **protected 期间长期不启动应用**：字段（`time_anomaly/anomaly_anchor_at/anomaly_detected_at/last_decay_at`）持久化在行里，重启一致；再次写入时按当前 `now` 重新评估路径 1；否则保持 protected，确认入口可用。
- **多次前跳和回拨**：protected 中 `now` 变化不改变 flag（除路径 1 条件）；回拨到 `now < anchor` → 维持 protected（elapsed 视为 0）；回拨/前进到 `anchor ≤ now ≤ anchor+72h` → 路径 1 自动解除；解除后再次前跳 `elapsed>30d` → 重新进入保护并**重设** `anomaly_anchor_at=last_decay_at`、`anomaly_detected_at=now`（不覆盖 `anomaly_discarded_ms`——它是累计审计值）；已物化的衰减不会重复应用（revision/dedupe/last_decay_at 单调）。

**三态表（含两态解除）**

| 状态 | 判定（写入事务） | 行为 |
|---|---|---|
| **normal（time_anomaly=0）** | `elapsed ≤ MAX_PLAUSIBLE_GAP(30d)` | `effective_elapsed = elapsed`；写：`span=min(elapsed, DECAY_STEP=24h)`，物化 span 后应用 delta，`last_decay_at += span`，revision+1（有 facet/衰减写即 +1 并写事件）；读：全量 elapsed 内存计算 |
| **protected（time_anomaly=1）** | 进入：`time_anomaly=0 且 elapsed > 30d` → 本次置 `time_anomaly=1, anomaly_anchor_at=last_decay_at, anomaly_detected_at=now`；或已在保护且未满足路径 1 | **时间衰减冻结**：`effective_elapsed=0`（读与写都不做时间衰减）；写：`span=0`（`decay_span_ms=0`），只应用 delta，`last_decay_at` 不推进；非时间状态变化照常提交、事务一致、`updated_at=now`、revision+1（有 facet 写时）；**累计物化 0** |
| **recovered（退出保护）** | 路径 1（自动，写入事务）：`now−anomaly_anchor_at ≤ 72h`且`now ≥ anchor` → 清 3 列后按 normal 本次处理；路径 2（用户确认，纯元数据写事务 + CAS，不推进 revision）：**仅当 `now ≥ last_decay_at`** → 清 3 列 + `anomaly_discarded_ms += now−last_decay_at`（非负）+ `last_decay_at=now`（永不倒退）+ 不物化、不改 facet、不写事件；`now < last_decay_at` → **拒绝**（保持 protected） | 见上 + §6.2 |

**新增/调整字段**（`character_state` 与 `character_session_state` 都加；未来 migration 设计，**本轮不建**）

| 字段 | 类型 | 默认 | 用途 | 生命周期 |
|---|---|---|---|---|
| `time_anomaly` | INTEGER NOT NULL | 0 | 0=normal / 1=protected（awaiting_confirmation） | 进入保护置 1；路径 1/2 置 0；随行删除 |
| `anomaly_anchor_at` | INTEGER NOT NULL | 0 | 进入保护时的可信锚点 = 当时 `last_decay_at`；仅用于路径 1 判定 | 进入写；解除清 0 |
| `anomaly_detected_at` | INTEGER NOT NULL | 0 | 进入保护时设备 now（诊断/日志） | 进入写；解除清 0 |
| `anomaly_discarded_ms` | INTEGER NOT NULL | 0 | **累计**用户确认解除时**实际放弃的、非负的**不可信跨度（ms）；>0 表示曾手动确认解除；**不是**异常总时长/自动解除时长/估算损失；审计/诊断/未来人工参考 | **仅路径 2 且 `now ≥ last_decay_at` 时** `+= now−last_decay_at`（≥0，**绝不出现负数累计**）；不随保护进入/自动解除改变；随行删除 |

字段语义再澄清（R1.3）：
- `last_decay_at` = 最后一次**已物化衰减的可信基准**；normal 物化时 `+=span`；路径 2 确认时 **重置为 now**（新基准）；受保护期/回拨时不回退、不前进。
- `anomaly_anchor_at` = 保护开始时的锚点（仅路径 1 判自动解除用）；不用于物化计算。
- `anomaly_detected_at` = 进入时设备 now（诊断）。
- `updated_at` = 最后一次 **facet 状态写**（有事件/衰减的事务）时间；**纯元数据迁移（进入/退出保护、用户确认）不修改 `updated_at`**。
- `decay_span_ms` = 该 revision 事务物化跨度（R1.2-02 revision 级语义不变）：normal 且非冻结时 `min(elapsed,24h)`；protected / 纯元数据 / 确认解除 = `0`。
  - 事务关系：路径 1 的清除动作发生在**同一个写事务**（与 delta/衰减事件同事务 → 原子）；路径 2 是**独立的纯元数据事务**（不读写 facet、不写 events、不动 decision；`WHERE character_id=? AND revision=? AND time_anomaly=1 AND last_decay_at=?` 全条件（R1.3.2）保证不覆盖并发写）；**确认解除不推进 revision 是有意选择**——推进会破坏「`revision == 最后一条事件 snapshot_rev`」回放不变量与幂等语义（独立方案已评估放弃，改由元数据条件保护，见 §6.2）；路径 1 的 UPDATE 条件同样含其依赖元数据（`time_anomaly=1 AND anomaly_anchor_at=? AND last_decay_at=?`）。
- 删除：角色删除/会话删除同事务删除该行（元数据随行删除）；**不写 `character_state_events`**、**异常只进应用日志**（回放只重建 facet，不依赖异常日志）。

**场景示例（时间戳自洽）**：设 T0=1765929600000（2026-12-16 00:00 UTC），角色 op_kaisa。
1. **真实离线 40 天**：关闭于 T0；重开 T1=T0+40d。写事务：`elapsed=40d > 30d` → 进入保护（`time_anomaly=1, anchor=last=T0, detected=T1`），`span=0`、不改 `last_decay_at`；此写仅应用 delta（若有）。UI 显示「将丢弃 40d 不可信跨度」。用户点确认：`time_anomaly=0, anchor=detected=0, anomaly_discarded_ms=40d, last_decay_at=T1`，不物化、不改 facet、不写事件、**revision 不变**、`updated_at` 不变。之后正常写：`elapsed` 从 T1 起算 → `span=min(elapsed,24h)` 正常衰减（40 天不补扣，已如实记录）。**无永久冻结**。
2. **时钟前跳 5 年**：写：`elapsed≈5y>30d` → 保护（anchor=last，detected=now_jump），`span=0`；随后 10 次写入：仍 `now−anchor≈5y>72h` → 仍保护，每次 `span=0`、delta 照常、`decay_span_ms=0`、revision 随 facet 写递增；累计物化 = 0。确认解除（可选）：丢弃 5y 计 `anomaly_discarded_ms += 5y`，`last=now_jump`（新基准）。
3. **前跳后纠正**：写：`now` 恢复到 T0+2h → `now−anchor = 2h ≤72h` → **路径 1 自动解除**：清 3 列 + normal 物化 `span=min(2h,24h)=2h`（2h 真实时间，不补偿 5 年），同事务写该写的事件（`decay_span_ms=2h`）。
4. **protected 持续 30 天、正常使用**：每次写检查 `now−anchor`: 若仍是 5 年前跳值 → 保护未解除；30 天后仍 protected（不自动信任）；非时间 delta 正常；`anomaly_discarded_ms` 仍为 0；用户可点确认。
5. **确认解除后的时间基准**：确认前 `last=T0`、`now=T0+40d` → 确认后 `last=T0+40d`、`discarded=40d`；下一次写 `elapsed=now−last` 很小（如 5 分钟）→ `span=5min` → 情绪/精力按 5 分钟衰减（而不是 40 天）。
6. **多次前跳/回拨**：`normal → 前跳>30d → protected(anchor=A) → 回拨到 A+1h → 路径 1 自动解除(物化 1h) → 再前跳>30d → protected(anchor=新 last) → 再回拨 >72h 仍保护 → 确认解除(discarded += 新 now−last)`；全程 `last_decay_at` 单调不减（除路径 2 向前重置为 now），已物化衰减不重复。

#### C) 群聊多角色与事务边界（R1-03）

- 群聊一轮可能有 N 个成员（`activeMembers`）。**事务按角色独立提交**：每个成员的 `pre`（及后续 `post`）事件 + 其全局快照各一个事务（`transaction {}` per character），**不是整轮整体事务**。
  - 理由：群聊一轮可能只成功部分角色（成员回复失败/静默/解析失败）——按角色独立提交避免一个成员的状态失败回滚全员；也与"`StateUpdater` 一次只写一个 character_state 行"的修订号逻辑一致（一行一锁）。
  - 失败处理：某成员 commit 失败/冲突 → 重试 ≤2；仍失败 → 该成员本轮跳过（warning 日志），其它成员不受影响；回复不受影响。
  - 会话级张力（`character_session_state`）按 (characterId, sessionId) 独立行，独立事务（与全局状态不在同一事务；两者无原子约束，见 §6.2）；如需要「全局+会话」联动，用同一 `transaction {}` 块内写两条表亦可（两者都是 SQLite 同库，建议同事务提交，只要都是单角色即可——不跨角色）。
- 顺序：`pre` 阶段对所有要回复的成员各自 apply（每成员事务）→ 构造上下文 → 模型 → 各成员回复解析 → 各成员 `post` apply（每成员事务，成功落库的才做）。
- 临时群：只写 `character_session_state`（session 级）+ session 事件；不写全局 `character_state`。

### 5.4 初始化、重置、删除与旧字段迁移

- **初始化**：快照不存在时：纯**读** → 返回默认内存状态（emotion=[]、energy=0.8、social_battery=0.8，`revision=0`，`last_decay_at=now`），**不写库**；首次**写**（pre/post 或 reset）在事务中创建快照行并先写一条 `kind='init'` 事件（`source='system'`, `phase='system'`, `before_json='{}'`, `after_json`=初始快照的完整字段 JSON）→ 之后同事务写本次事件；`init` 保证「事件回放有确定起点」（不能无 init 就回放）。
- **重置**：`kind='reset'`（`phase='system'`, `source='manual'`），after=默认状态，before=重置前；同事务写回；revision+1；可追溯（reset 不删事件）。
- **删除角色**：合法生命周期操作——同一代码事务里删 `character_definitions` / `character_state` / `character_state_events` / `behavior_decisions` / `character_session_state`（append-only 约束针对**业务运行期**：Runtime 代码只有 INSERT events，无 UPDATE/DELETE；删除角色是用户主动的数据生命周期操作，不是业务修改）。
- **旧字段**：`operators.emotion`（文本）保留兼容（旧 UI/模板可读）；M2-C 起 Prompt 中由 `state.emotion` 段提供；`operators.emotion` 不再被 Runtime 写入（或可选由 Runtime 回写最新 label——【待确认】）。`operators.intimacy` 保留（对用户好感展示；Runtime 只读不改）。`operators.location/activity` 继续由 `PrivateTurnState`/群聊回合状态管理，不进 Runtime。
- **会话状态生命周期（R1-03）**：`character_session_state` 首版**必建**（`37.sqm`）：行在首次需要（首次写 tension/temp_emotion 或首次群聊/私聊互动）时惰性创建；会话删除（删除群聊/清空会话/删除角色）时同一事务删除对应行（代码维护，逻辑外键）；临时群解散后其行随临时群会话删除；不设 TTL（会话在则行在；量级 = 角色×会话，小）。

## 6. State Persistence 与事件系统（模块三）

### 6.1 表（5 张，全部【建议】，按 §6.5 migration 编号分配）

1. `character_definitions`（§4.2，M2-A `35.sqm`）
2. `character_state`（全局快照，M2-B `36.sqm`）
3. `character_state_events`（追加事件，M2-B `36.sqm`）
4. `character_session_state`（会话级状态，**首版必建**，M2-C `37.sqm`）
5. `behavior_decisions`（关键决策摘要，M2-D `38.sqm`）

> 外键说明（R1-05）：SQLite **支持**外键约束（需 `PRAGMA foreign_keys=ON` 且建表时声明 `FOREIGN KEY ... REFERENCES ...`）。本项目现状（【事实】）：34 个 `.sqm` 与所有 `.sq` 中**没有任何** `FOREIGN KEY`/`REFERENCES` 声明，全仓也没有 `PRAGMA foreign_keys` 设置（`NativeSqliteDriver` ios / `AndroidSqliteDriver` android 均未开启）→ **项目惯例是逻辑外键（无 DB 级约束，完整性由 Repository/事务代码保证）**。新表沿用同一惯例（不声明 FK、不开 PRAGMA），Repository 在事务内负责参照完整性与级联删除（删除角色/会话时同事务删子行）；**不使用 `ON DELETE CASCADE`**（因为既无 FK 也无 PRAGMA）。若未来想启用 DB 外键，需单独评估既有孤儿数据与连接配置，不在 M2 范围。

#### `character_state`（全局快照，每角色 1 行）

| 字段 | 类型 | 必填 | 含义 | 默认/约束 |
|---|---|---|---|---|
| character_id | TEXT | 是 | = operators.id | PK |
| schema_version | INTEGER | 是 | 状态结构版本 | DEFAULT 1 |
| emotion_json | TEXT | 是 | `[{type,intensity,startedAt,cause,source,confidence}]` JSON 数组 | DEFAULT '[]' |
| energy | REAL | 是 | 0..1 | DEFAULT 0.8 |
| social_battery | REAL | 是 | 0..1 | DEFAULT 0.8 |
| updated_at | INTEGER | 是 | 最后一次 **facet 状态写**（有事件/衰减的事务）时间；纯元数据迁移（进/出保护、用户确认）不改它 | DEFAULT 0 |
| last_decay_at | INTEGER | 是 | 衰减锚点（单调不减；只在 normal 态物化时 `+= span`；保护态不推进） | DEFAULT 0 |
| revision | INTEGER | 是 | 乐观并发修订号（每次真实写 +1，含保护态 delta 写） | DEFAULT 0 |
| time_anomaly | INTEGER | 是 | 时间保护态：0=normal / 1=protected（R1.2-01） | DEFAULT 0 |
| anomaly_anchor_at | INTEGER | 是 | 进入保护时的可信锚点（= 当时 `last_decay_at`）；解除清 0 | DEFAULT 0 |
| anomaly_detected_at | INTEGER | 是 | 进入保护时观察到的设备 now（诊断/日志） | DEFAULT 0 |
| anomaly_discarded_ms | INTEGER | 是 | 累计用户确认解除时实际放弃的非负跨度（R1.3-01/R1.3.1；仅路径 2 且 `now ≥ last_decay_at` 时 `+= now−last_decay_at`；0=从未确认解除；无负数累计） | DEFAULT 0 |

#### `character_state_events`（只 INSERT；append-only 业务约束）

| 字段 | 类型 | 必填 | 含义 | 约束/索引 |
|---|---|---|---|---|
| id | INTEGER | 是 | 自增 PK | AUTOINCREMENT |
| event_id | TEXT | 是 | 全局唯一事件 ID（UUID） | UNIQUE |
| character_id | TEXT | 是 | 角色（逻辑 FK → operators.id） | 索引 (character_id, created_at DESC) |
| session_id | TEXT | 否 | 关联会话（''=无/全局） | DEFAULT ''；索引 (session_id, created_at DESC) |
| scope | TEXT | 是 | `global` / `session` | DEFAULT 'global' |
| turn_id | TEXT | 否 | 关联轮次（reply_turns.turnId 或消息 ID） | DEFAULT '' |
| phase | TEXT | 是 | `pre` / `post` / `system` | NOT NULL DEFAULT 'system' |
| kind | TEXT | 是 | `init / emotion_change / energy_change / social_battery_change / energy_and_battery_change / tension_change / temp_emotion_change / reset` | — |
| source | TEXT | 是 | `rule / model / manual / system` | — |
| decision_id | TEXT | 否 | 关联 behavior_decisions.decision_id（纯规则/系统事件为 ''） | DEFAULT '' |
| cause | TEXT | 否 | 触发原因短描述（≤80 字或消息 id；不存长原文） | DEFAULT '' |
| before_json | TEXT | 否 | **facet 局部值对象**（key=facet 名: emotion/energy/social_battery/tension/temp_emotion，只含本次受影响 facet；facet 内为该 facet 完整值） | DEFAULT '{}'（见 §6.4 格式与示例） |
| after_json | TEXT | 否 | 同结构；`init` 时为该 scope **全部 facet** 的初始值（回放起点） | DEFAULT '{}' |
| snapshot_rev | INTEGER | 是 | 该事件应用后对应 state/session 行的 revision（= 应用前 revision+1）；同一事务多条事件共享同值，回放按 (snapshot_rev, id) 排序 | DEFAULT 0 |
| decay_span_ms | INTEGER | 是 | **属于 revision（事务）的物化跨度**（ms；0=无时间衰减/保护态）；同一 `snapshot_rev` 的所有事件**同值**；回放按 revision **只应用一次**（R1.2-02 定稿，替代 R1.1「逐事件 decay」） | DEFAULT 0 |
| confidence | REAL | 否 | 语义判断置信度 0..1（可空） | — |
| dedupe_key | TEXT | 否 | 幂等键：`<scope>|<characterId>|<sessionId>|<turnId>|<phase>|<kind>` | UNIQUE（NULL 不冲突；仅 system 事件可 NULL） |
| created_at | INTEGER | 是 | UTC epoch millis | 索引 (created_at) |

语义约定（R1-04）：
- **before/after = 变化面 delta（只含受影响字段），不是完整快照**；完整快照由「回放 + 事件后 revision」重建。
- **同类多次事件**：同一 turn 同一 phase 同一 kind 的多次变化（如两次 emotion_change：先 anger 0.3 再 +0.1）→ **多条行**，`dedupe_key` 加序号后缀（或同一 key 只允许一条，合并为一条 delta：建议 **合并为一条**（`intensity` 最终值），即同一 key 重复 → upsert 语义改为同事务内先算后写一条；若需保留过程，另用 `seq` 字段；**首版：同 turn 同 phase 同 kind 单条，取合并结果**，避免 key 冲突与歧义）。不同 kind（emotion_change + energy_change）= 两条（key 不同）。跨 phase（pre 与 post）各自一条（phase 不同）。
- **relationship 变化不属于 `character_state_events`**：见 §5.1-R（StateUpdater 拒绝 `relationship_change`，不写状态/事件；只留在 decision 的 proposal 里）。
- **decision 关联**：每条事件 `decision_id` 指向产生它的 `BehaviorDecision`（纯规则/init/reset/系统事件为 ''）；`decision.status` 见 §7.5。
- **decay 不写事件**：事件回放结果是「**未衰减的基线状态**（decay-free baseline）」，当前快照 = 在回放状态基础上对每个可衰项应用 `elapsed = now - last_decay_at` 衰减后的值；因为写入时总是先物化衰减再写 delta 并推进 `last_decay_at=now`，所以「回放 → 应用 last_decay_at→now 的衰减」= 当前快照。**回放可恢复**：所有通过事件写入的状态（emotion/energy/social_battery/tension/temp_emotion 的每次变化与 init/reset）；**不能恢复**：纯时间经过造成的衰减量（只能由公式重算，但公式需要的 halfLife/时钟参数是确定的，因此可由「回放基线 + last_decay_at + now」完全重算 → 实际可恢复）；不能恢复「被剪除的 `<0.05` 情绪」的历史强度细节（剪除即丢弃，事件 before/after 仍有记录）。
- **删角色** = 合法生命周期删除（同事务删 5 表该角色行）；runtime 代码对 events 只有 INSERT（append-only），无 UPDATE/DELETE。

#### `character_session_state`（会话级状态，R1-03 首版必建）

| 字段 | 类型 | 必填 | 含义 | 默认/约束 |
|---|---|---|---|---|
| character_id | TEXT | 是 | 角色 | PK 之一 |
| session_id | TEXT | 是 | 会话（chat_sessions.id：`session_*`/`group_*`/`tmpgroup_*`） | PK 之一；索引 (session_id) |
| tension | REAL | 是 | 0..1 会话张力 | DEFAULT 0 |
| temp_emotion_json | TEXT | 是 | 临时群/会话局部短情绪 `[{type,intensity,startedAt,...}]` | DEFAULT '[]' |
| revision | INTEGER | 是 | 本行乐观修订号 | DEFAULT 0 |
| updated_at | INTEGER | 是 | 最后一次 facet 状态写时间（元数据迁移不改它） | DEFAULT 0 |
| last_decay_at | INTEGER | 是 | 衰减锚点（单调不减；保护态不推进） | DEFAULT 0 |
| time_anomaly | INTEGER | 是 | 时间保护态 0/1（与全局表同规则） | DEFAULT 0 |
| anomaly_anchor_at | INTEGER | 是 | 保护锚点 | DEFAULT 0 |
| anomaly_detected_at | INTEGER | 是 | 保护检测时刻（诊断） | DEFAULT 0 |
| anomaly_discarded_ms | INTEGER | 是 | 累计被用户确认丢弃的不可信跨度（同全局表） | DEFAULT 0 |

- 作用域：按 (character_id, session_id)；全局 `emotion/energy/social_battery` 在 `character_state`，会话 `tension/temp_emotion` 在此表。
- **临时群**：`scope='session'`；只写本表 + `scope='session'` 事件（`session_id=tmpgroup_*`）；**不写 character_state**（全局）。临时群会话删除时随会话删除本表行。
- 初始化：惰性（首次写时在事务内创建行；初始 tension=0、temp_emotion=[]、revision=0、last_decay_at=now，写一条 `kind='tension_change'` 或 `temp_emotion_change` 事件即可；不需要单独 init 事件——但若要求回放一致，创建行时同事务写 `kind='init'` 且 `scope='session'`（recommended，保持与全局一致））。
- 并发：独立 `revision` 乐观锁（按行）；跨角色不共享事务。
- 删除生命周期：会话删除（删群聊/删私聊会话/删角色/临时群过期解散）同事务 DELETE 行（代码维护，逻辑外键）；不设 TTL。

#### `behavior_decisions`（关键决策摘要，R1-09）

| 字段 | 类型 | 必填 | 含义 | 约束 |
|---|---|---|---|---|
| id | INTEGER | 是 | PK 自增 | — |
| decision_id | TEXT | 是 | 唯一 ID（UUID） | UNIQUE |
| character_id | TEXT | 是 | 角色 | 索引 (character_id, created_at DESC) |
| session_id | TEXT | 否 | 会话 | DEFAULT '' |
| turn_id | TEXT | 否 | 轮次 | DEFAULT ''；索引 (turn_id) |
| intent | TEXT | 否 | 如 respond / refuse / share_initiative / stay_silent | DEFAULT '' |
| interaction_style | TEXT | 否 | warm / playful_defensive / guarded / cold / formal | DEFAULT '' |
| initiative | TEXT | 否 | none / low / high | DEFAULT '' |
| emotional_expression | TEXT | 否 | expressive / restrained / flat | DEFAULT '' |
| conflict_strategy | TEXT | 否 | none / defend_position / deescalate / set_boundary | DEFAULT '' |
| social_boundary | TEXT | 否 | open / cautious / closed | DEFAULT '' |
| state_proposal_json | TEXT | 否 | 提议列表（每个 proposal：kind/delta/confidence/reason/phase） | DEFAULT '[]' |
| origin | TEXT | 是 | rule / hybrid / model（降级时 = rule，见 §7.5 fallback） | DEFAULT 'rule' |
| status | TEXT | 是 | proposed / applied / partially_applied / rejected / fallback | DEFAULT 'proposed' |
| applied_event_ids | TEXT | 否 | 实际应用产生的事件 event_id 列表（JSON 数组或逗号分隔） | DEFAULT '' |
| created_at | INTEGER | 是 | UTC millis | 索引 (created_at) |
| updated_at | INTEGER | 是 | 状态迁移时间 | DEFAULT 0 |

生命周期（R1-09）：`proposed`（行创建，A 阶段开始）→ StateUpdater 处理完 pre（及 post）proposal 后：全部应用=`applied`；部分=`partially_applied`；全部拒绝=`rejected`；若 LLM 层失败/非法而规则兜底=`fallback`（origin='rule'、status='applied' 或 'partially_applied' 同时标 fallback 用 origin 表达；status 枚举值 `fallback` 仅用于「无法产出任何 proposal、纯兜底」的情况，二选一执行：**决定**：LLM 失败 → `origin='rule'`；若因此没有采纳任何 proposal → `status='fallback'`）。结果**持久化**（轻量，1 行/轮/角色）；追溯：`character_state_events.decision_id` → decision；反向 `applied_event_ids`。

### 6.2 事务一致性（R1.1-03）

**一个事务 = 单角色 × 单 scope × 单 phase，一个 `transaction {}` 内含：**

| # | 操作 | 说明 |
|---|---|---|
| 1 | 读当前 state/session 行（拿 `revision`）与（若已有）decision 行 | 用于条件更新/幂等判断 |
| 2 | 计算：按 §5.3-B2 物化 `span = min(now−last_decay_at, 24h)` 衰减 + 应用本 phase delta + 校验（clamp/kind 白名单/步长/情绪合并/条数/dedupe） | 纯内存 |
| 3 | `INSERT character_state_events`（每条：`phase`、`dedupe_key` UNIQUE、`decision_id`、`snapshot_rev = rev+1`、`before_json/after_json`=facet 局部值） | dedupe SELECT 命中 → 跳过整事务（幂等成功） |
| 4 | `UPDATE character_state SET <values>, revision=rev+1, updated_at=now, last_decay_at=old+span, time_anomaly=<new>, anomaly_anchor_at=<new>, anomaly_detected_at=<new> WHERE character_id=? AND revision=:rev AND time_anomaly=:dep_anomaly AND last_decay_at=:dep_last_decay_at`（**元数据条件 = 本次计算实际依赖的元数据**；保护态写/路径 1 再加 `AND anomaly_anchor_at=:dep_anchor`；session 同，另含 `session_id=?`） | 计算与条件一一对应（R1.3.2）；**影响行数 ≠ 1 → 冲突 → ROLLBACK** |
| 5 | `INSERT`（首次）或 `UPDATE behavior_decisions SET status=?, applied_event_ids=?, updated_at=?` | **必须与 3/4 同事务** |

**一致性 invariants（事务失败不得部分成功）**
- 3/4/5 任一失败 → `ROLLBACK` 全部 → 不允许出现：事件已写但快照未更新 / 快照更新了但无事件 / `applied_event_ids` 指向不存在的事件 / decision.status 与已应用事件不符。
- **任意条件不满足（`revision` 或元数据 `time_anomaly/last_decay_at/(anomaly_anchor_at)`）→ 影响行数 0 → ROLLBACK → 重读最新整行（revision + 全部元数据 + facet）→ 重新计算（span 衰减、delta、proposal 校验、是否进出保护）→ 重试 ≤2 次**（**不得只重复执行旧 UPDATE**，不得复用旧衰减结果/旧 StateProposal）；仍冲突 → 放弃该角色本轮变更（不写事件、不改快照），并以独立小事务把 decision 标 `rejected`（`applied_event_ids=''`），warning 日志，回复照常。
- 幂等：事务前按 `dedupe_key` SELECT（命中 → 直接返回既有 event_id，不做任何写、不改 revision）；并发同 key → UNIQUE 冲突 → ROLLBACK → 视为已应用。
- 两阶段隔离：
  - **pre tx**（阶段 A）：第 1 步包含 decision 行创建（`status='proposed'`，`origin`，`state_proposal_json`）→ 3/4/5 提交一次；**COMMIT 成功后**才进 ContextBuilder/模型。提交成功后模型失败/解析失败/应用被杀 → **pre 结果永久保留**，不回滚。
  - **post tx**（阶段 B）：回复解析并落库成功后开始；第 1 步读到的 revision 已含 pre（或含其它并发提交）；3/4/5 提交一次（decision：`applied_event_ids` 追加、`status` 重算：pre=applied + post 被拒 → `partially_applied` 等）；**post 失败 → 只回滚 post，pre 已提交状态与 decision（pre 后状态）不受影响**；post 可在重试/下次按 dedupe 幂等再评估。
- 群聊多角色：**按角色独立事务**（每个角色自己的 pre tx、post tx；不跨角色原子；成员 A 回滚不影响 B）。
- 顺序：同一事务内多条事件按插入序（自增 id），共享 `snapshot_rev`；跨事务按 `(snapshot_rev, id)`；pre 的 snapshot_rev 小于 post 的。
- 冲突后重试会消耗 revision（无事件写入的冲突不推进 revision，因为回滚）；事件 `snapshot_rev` 记录实际应用时的 revision，回放按其排序（允许跳号，只要单调）。
- 定期快照：不需要（快照即最新；事件只作审计/回放）。
- **同 revision 约束（R1.2-02）**：同一事务内多条事件共享 `snapshot_rev` 且 `decay_span_ms` 必须相同（同一值）；**同一 revision 内同一 facet 只允许被一个事件修改**（StateUpdater 在写前合并为单事件：before=事务开始值、after=最终值；发现同 facet 多事件 → 拒绝并回滚，不依赖 DB 约束）；不同 facet 可各一条（按 id 排序）。
- **纯元数据事务（R1.3-01，用户确认解除 / 元数据标记）**：单独小事务，只 `UPDATE` 保护/基准字段（`time_anomaly/anomaly_anchor_at/anomaly_detected_at/anomaly_discarded_ms/last_decay_at`），**不改 facet、不 INSERT state_events、不改 decision、不推进 `revision`、不改 `updated_at`**；条件 `WHERE character_id=? AND revision=? AND time_anomaly=1`（幂等：已 normal → 0 行 → no-op）；因此 **revision 始终 == 最后一条事件的 snapshot_rev**（回放不变量不受元数据迁移影响）。进入保护发生在写事务内（随该写事务一起 +1 并写事件），若该写没有任何 facet 变化则整笔不写（无事件、不 +1，只读路径不写库）。
- **用户确认解除与状态写入的并发保护（R1.3.1 → R1.3.2 定稿）**：
  - **技术现状【事实】**：项目统一使用 SQLDelight 事务 `db.transaction { }`（`RhodesDatabase.transaction`；恢复路径 `ChatRepository.runRestoreTransaction`），`shared` 内没有裸 `BEGIN IMMEDIATE` 惯例。**具体隔离级别/锁升级/竞争回滚行为未在本阶段验证**（→ M2-C 门槛）。
  - **R1.3.2 修正（撤销旧结论）**：**「确认解除与状态写共享 `revision` CAS 串行点即保证安全」的旧表述已撤销**——确认解除不推进 revision，所以只含 `revision` 的条件无法识别确认解除已改 `time_anomaly/last_decay_at`（反例：状态写读 rev=5、anomaly=1、last=100 → 确认解除提交（anomaly=0、last=200、rev 仍 5）→ 状态写 `WHERE revision=5` 仍可能成立 → 用过期的冻结判断继续写）。**现采用两层保障 + 冲突后完整重读重算**：
  - **第一层 · SQLite 写事务串行**：两操作都在同一 SQLite 库、同一写事务机制（SQLDelight `db.transaction { }`，与 `ChatRepository.runRestoreTransaction` 同封装）；写事务在同一驱动连接上执行。**但仅凭 API 名称不能证明隔离级别/读取一致性/锁升级行为**（`shared` 内无 `BEGIN IMMEDIATE`、无显式隔离级别设置；SQLDelight 驱动实现细节本阶段未验证）→ 列为 **M2-C 强制验证门槛**（§16，7 项；实现阶段实测；不得在设计中假设已验证）。因此**设计不把并发安全建立在第一层之上**，第一层只是减少交错窗口。
  - **第二层 · 元数据条件保护（安全性的充分依据，纯 SQL 可验证）**：普通状态写入的 UPDATE 条件 = `revision` + **本次计算实际依赖的元数据**（不做无意义全列检查）：
    - normal 写（含衰减物化）：`AND time_anomaly=:dep_anomaly(0) AND last_decay_at=:dep_last`
    - protected delta 写：`AND time_anomaly=:dep_anomaly(1) AND last_decay_at=:dep_last AND anomaly_anchor_at=:dep_anchor`
    - 进入保护（0→1，随该写事务同柜）：条件用读到的 `time_anomaly=0 AND last_decay_at=:dep_last`
    - 路径 1 自动解除（1→0，写事务内）：`AND time_anomaly=1 AND anomaly_anchor_at=:dep_anchor AND last_decay_at=:dep_last`
    - 路径 2 确认解除：`AND revision=:expected AND time_anomaly=1 AND last_decay_at=:old_last`（已含）
    - `dep_*` = 该次读到的原值；任一列被别的事务改过 → 0 行 → 冲突。
  - **两种交错结论**：
    - **A 确认解除先提交、状态写后执行**：状态写按旧（anomaly=1/frozen）算出 `dep_anomaly=1, dep_last=旧, dep_anchor=旧`；确认解除提交后这些列已变（anomaly=0、last=now、anchor=0）→ 状态写 UPDATE **0 行** → **发现旧数据** → ROLLBACK → 重读最新（anomaly=0、last=now、rev 不变）→ **重算**（normal 规则 `span=min(now−last,24h)`，重算 delta / 校验 proposal / 是否重新进入保护）→ 重试 ≤2 → 成功则 rev+1。确认解除结果保留、不被覆盖。
    - **B 状态写先提交、确认解除后执行**：状态写提交（rev 5→6，且可能改 `last_decay_at/time_anomaly`）→ 确认解除 UPDATE `WHERE revision=5 AND time_anomaly=1 AND last_decay_at=:old` **0 行** → ROLLBACK → 重读最新 → 已 normal → **幂等 no-op**（不重复累计）；仍 protected 且 `now ≥ last` → 用新 `last` 重算 `delta` 重试 ≤2；耗尽 → `confirm_failed_conflict`。
    - 两种交错都**不丢失任何已提交变化、不旧盖新、不重复衰减/事件、不产生错误 revision、无部分提交**。
  - **为什么不让确认解除推进 revision（独立方案，评估后放弃）**：会使 `revision` 与事件 `snapshot_rev` 失配（`replay_rev_mismatch` / 伪 `replay_revision_gap`）、破坏幂等与乐观锁语义、需额外「元数据 revision」概念 → 改用元数据条件（第二层）+ 事务（第一层）。
  - **冲突处理总则**：任何 0 行冲突 → **ROLLBACK 整个事务 → 完整重读（revision+元数据+facet）→ 完整重算（span/衰减/delta/proposal/进出保护/路径判定）→ 重试 ≤2**；禁止「只重复旧 UPDATE」、禁止复用旧计算结果；重试耗尽 → 明确失败/放弃本轮（decision 按规则标 rejected），无部分提交。
  - **操作矩阵（R1.3.2）**：

| 操作 | 表/scope | 推进 revision? | 读并依赖的元数据 | UPDATE/SET 条件 | 写 StateEvent? |
|---|---|---|---|---|---|
| init（首次建行） | state / session | 是（0→1，含 init 事件） | 无（INSERT；并发首写 INSERT 冲突 → ROLLBACK 重读重试） | INSERT（唯一键冲突 → 重试） | 是（init） |
| pre/post 状态写（normal，含物化衰减） | state（global）/ session | 是（rev+1） | `time_anomaly(=0)`、`last_decay_at` | `revision=? AND time_anomaly=0 AND last_decay_at=?` | 是（`decay_span_ms=span`） |
| pre/post 状态写（protected，冻结 delta） | 同上 | 是（rev+1） | `time_anomaly(=1)`、`last_decay_at`、`anomaly_anchor_at` | `revision=? AND time_anomaly=1 AND last_decay_at=? AND anomaly_anchor_at=?` | 是（`decay_span_ms=0`） |
| 进入保护（0→1，随该写事务同柜） | 同上 | 随该写 +1 | `time_anomaly(=0)`、`last_decay_at` | `revision=? AND time_anomaly=0 AND last_decay_at=?` | 仅该写的 delta 事件（无专用保护事件） |
| 路径 1 自动解除（1→0 并物化，写事务内） | 同上 | 随该写 +1 | `time_anomaly(=1)`、`anomaly_anchor_at`、`last_decay_at` | `revision=? AND time_anomaly=1 AND anomaly_anchor_at=? AND last_decay_at=?` | 是（该写的 delta/衰减事件） |
| 路径 2 用户确认解除 | 同上 | **否**（纯元数据） | `revision`、`time_anomaly(=1)`、`last_decay_at` | `character_id=? AND revision=? AND time_anomaly=1 AND last_decay_at=?`（session 加 `session_id=?`） | **否** |
| reset | state / session | 是（rev+1） | 同 normal/protected 对应态条件 | 同对应态条件 | 是（reset，全 facet） |
| 衰减物化 | 不单独执行（只在上列 normal 写/路径 1 事务内物化） | 随该写 | — | — | 不单独写 |
| 元数据写入（`anomaly_discarded_ms`） | 仅路径 2 | 否 | 同上 | 同上 | 否 |

- 事务边界图：§13 图 6。

### 6.3 状态衰减的存储（R1.2：读取不写回；normal 分块物化；protected 冻结）

- **读取（纯内存）**：normal → `effective_elapsed = max(0, now − last_decay_at)` 全量计算；protected → `effective_elapsed = 0`（冻结，返回存值）；不改库、不改 revision、不推进 `last_decay_at`。
- **写入（normal）**：`span = min(elapsed, DECAY_STEP=24h)`；旧值先 `decay(span)` 再应用 delta；同事务写 `values + last_decay_at += span + updated_at=now + revision+1`；remainder 留待后续写入（读永远按全量 elapsed 展示，故显示与分块无关）。
- **写入（protected）**：`span=0`，不物化；只应用 delta；`last_decay_at` 不推进；`updated_at=now`、revision+1；进入/退出保护按 §5.3-B2（三态）。
- 长时间离线（≤30 天）：normal，每次交互推进 ≤24h，累计等价全量；>30 天：进入保护（冻结、`effective_elapsed=0`、`span=0`、`last_decay_at` 不推进、累计物化 0）；解除=路径 1 自动（`now−anomaly_anchor_at ≤72h`，写事务内清标志并按 normal 本次物化，不补偿跳跃年份）或路径 2 用户确认（纯元数据写事务 + CAS，**仅 `now ≥ last_decay_at`**：`last_decay_at=now` 新基准、`anomaly_discarded_ms += now−last`、不物化/不改 facet/不写事件/不 +revision；`updated_at` 不变；`now < last_decay_at` → 拒绝、保持 protected）。确认前 UI 展示将丢弃跨度；重复确认 no-op。
- `last_decay_at` 单调不减（normal 只加 span；不带 cap 的推进不存在）；时间回拨 elapsed=0；不使用定时任务。
- 测试关注见 §15（时间异常 + revision 回放两组）。

### 6.4 StateEvent delta 格式与 revision 级确定性回放（R1.1-02 → **R1.2-02 定稿**）

#### A. Delta 格式（facet 局部值对象，不变）

- `before_json` / `after_json` = JSON 对象，**key = facet 名**（只含本事件受影响的 facet），value = 该 facet 的完整值（整体替换）。

| facet key | value | scope |
|---|---|---|
| `emotion` | `[{type,intensity,startedAt,cause?,source?,confidence?}]`（≤4；<0.05 写入物化时剪除） | global |
| `energy` | number 0..1 | global |
| `social_battery` | number 0..1 | global |
| `tension` | number 0..1 | session |
| `temp_emotion` | 同 emotion | session |

- **kind → facet 白名单**：`emotion_change→{emotion}`、`energy_change→{energy}`、`social_battery_change→{social_battery}`、`energy_and_battery_change→{energy,social_battery}`、`tension_change→{tension}`、`temp_emotion_change→{temp_emotion}`、`reset→{scope 全 facet}`、`init→{scope 全 facet}`；越界 → 校验拒绝。
- **同 turn/phase/kind 合并为一条**（before=首次前值，after=最终值）；**同 revision 内同一 facet 只允许一条事件**（多 facet 可各一条；同 facet 多次改由 StateUpdater 写前合并；见 §6.2）。
- 排序：回放顺序 `(snapshot_rev, id)` 升序；同 rev 多条事件按 id 升序（插入序）。
- **`decay_span_ms` 属于 revision（事务）而不是单事件**：同 `snapshot_rev` 的所有事件该列**同值**（冗余存于每行便于按事件读取）；回放时按 revision **只取一次**、只应用一次 decay。
- `init`：快照首次创建（首个写事务）插入 `kind='init'`、`phase='system'`、`before_json='{}'`、`after_json` = scope **全部 facet** 初始值（global: `emotion:[] , energy:0.8, social_battery:0.8`；session: `tension:0, temp_emotion:[]`）、`snapshot_rev = 行初始 revision`（建行 revision=0 → init 同事务写后 revision=1，init 的 snapshot_rev=1）、`decay_span_ms=0`。
- `snapshot_rev` = 该事务应用后行的 `revision`（= 应用前 +1）；同一事务多条事件共享；**最后一条事件的 snapshot_rev 必须 == 行当前 revision**。

#### B. 回放算法 —— **revision 级（每 revision 衰减只执行一次）**（R1.2-02 定稿，替代 R1.1「逐事件 decay」）

```
replay(scope) -> Either<State, ReplayError>      // 纯函数、只读
  events = SELECT * FROM character_state_events
           WHERE scope=? AND character_id=? AND session_id=?
           ORDER BY snapshot_rev ASC, id ASC
  if events 为空 → replay_empty
  # 1) 按 snapshot_rev 分组（同一 revision 一个组），必须从 init 开始
  groups = groupBy(snapshot_rev, events)
  if groups.first.rev != 1 或 groups.first 不含且仅含 init → replay_init_missing/…
  # 2) 起点
  state := init.after_json           # 全 facet
  last_rev := groups.first.rev (=1)
  for g in groups[1..]:
     if g.rev != last_rev + 1 → replay_revision_gap(last_rev, g.rev) → STOP
     # 2a) 组内一致性校验（先校验，后衰减）
     if g 内 decay_span_ms 不全相等 → replay_decay_span_mismatch(g.rev) → STOP
     if g 内某事件 before/after 的 facet key 集合与 kind 白名单不符 → replay_invalid_facets → STOP
     if g 内同一 facet 出现在多个事件 → replay_duplicate_facet(g.rev, facet) → STOP   # 写入端本应已合并；出现即违例
     # 2b) 该 revision 的衰减：只执行一次（不属于任何单个事件）
     state := decay(state, g.decay_span_ms)   # effective span；对 global 的 energy/battery/emotion 或 session 的 tension/temp_emotion
     # 2c) 组内按 id 升序逐事件：校验 before → 应用 after
     for e in g sorted by id:
         for k in e.before_json.keys:
             if |e.before_json[k] − state[k]| > 1e-9 → replay_before_mismatch(g.rev, e.event_id, k) → STOP
         for k in e.before_json.keys:  state[k] := e.after_json[k]   # 整体替换
     last_rev := g.rev
  # 3) 收尾校验
  assert facetKeys(state) == scope 规定 facet 集
  assert last_rev == 行.revision  (≠ → replay_rev_mismatch)
  baseline = state
  effective_elapsed = 0 if row.time_anomaly==1 else max(0, now − row.last_decay_at)
  current = decay(baseline, effective_elapsed)
  assert |current − stored row values| ≤ 1e-6 (否则 replay_snapshot_mismatch)
  return baseline, current
```
**诊断/失败处理**：任何 STOP 都返回 `ReplayError`（含 code / rev / event_id / key / 期望 / 实际）+ 应用日志告警；**绝不用回放结果覆盖生产快照**；对账只读；修复工具/人工审核机制【待确认】。

**其它规则**：
- dedupe 命中 / revision 冲突回滚：都不产生新 revision、不写事件 → 回放自然不受影响（事件表无对应行）。
- init / pre / post：各自是独立 revision（各自一个事务）；pre 与 post 之间可能插入其它会话/其它提交的 revision，只要同 scope 的 revision 连续即可（多角色：每角色各自 revision 序列连续，互不共享）。
- 独立验证：`replay()` 为纯函数（输入 events + row 元数据，输出），可在单测/对账任务中独立运行；不依赖运行时对象。
- 时间异常与回放：`time_anomaly=1` 期间 `decay_span_ms=0`（无衰减）→ 回放得出 baseline == 存值（`current=baseline`）；`time_anomaly`/`anomaly_*`/`anomaly_discarded_ms` 列属于快照**元数据**，不在 facet 内、不由事件回放（回放不依赖异常日志）；回放只重建 facet；元数据由写入路径维护。**R1.3-01 元数据迁移（路径 1 清标志 / 路径 2 用户确认）不写事件、不推进 revision，故 `last_rev == 行.revision` 不变量保持；`effective_elapsed` 按当前 `time_anomaly` 与（未变的）`last_decay_at`/（确认后的）`last_decay_at=now` 计算。**
- 回放不能恢复：被剪除情绪的历史条目细节（仅事件数值可见）；被删会话行的 session scope（事件仍在但不投影）。

#### C. 示例 A —— 同 revision 两个不同 facet（一次 decay，两个事件）

```json
// revision 11 → 12 的一个事务（单角色 op_kaisa, scope=global, phase=pre, turn_20261216_000125）
// 物化 span = 1200000 ms（20 分钟）；两个事件 decay_span_ms 相同；同 rev 按 id 排序
{"event_id":"evt_A","character_id":"op_kaisa","session_id":"session_op_kaisa","scope":"global",
 "turn_id":"turn_20261216_000125","phase":"pre","kind":"emotion_change","source":"rule",
 "decision_id":"dec_125","cause":"用户玩笑式调侃",
 "before_json":{"emotion":[{"type":"calm","intensity":0.40,"startedAt":1765930000000}]},
 "after_json":{"emotion":[{"type":"calm","intensity":0.35,"startedAt":1765930000000},
                           {"type":"curiosity","intensity":0.20,"startedAt":1765931000000,"source":"rule","confidence":0.7}]},
 "snapshot_rev":12,"decay_span_ms":1200000,
 "dedupe_key":"global|op_kaisa|session_op_kaisa|turn_20261216_000125|pre|emotion_change",
 "created_at":1765931000120}

{"event_id":"evt_B","character_id":"op_kaisa","session_id":"session_op_kaisa","scope":"global",
 "turn_id":"turn_20261216_000125","phase":"pre","kind":"energy_and_battery_change","source":"rule",
 "decision_id":"dec_125","cause":"本轮互动消耗",
 "before_json":{"energy":0.7000002,"social_battery":0.6500003},
 "after_json":{"energy":0.66,"social_battery":0.61},
 "snapshot_rev":12,"decay_span_ms":1200000,
 "dedupe_key":"global|op_kaisa|session_op_kaisa|turn_20261216_000125|pre|energy_and_battery_change",
 "created_at":1765931000121}

// 回放：rev12 组 → state := decay(state, 1200000) 一次 →
//   evt_A: before.emotion 与 state.emotion 相等 ✓ → 替换为 after.emotion
//         （注意 energy/battery 不在 evt_A 的 before/after 中 → 不被其影响）
//   evt_B: before.energy == decay 后的 energy ✓；before.social_battery ✓ → 替换
// → 得 rev12 末态 baseline；后续 current = decay(baseline, effective_elapsed)
```
> 注：示例中的 `before.energy`（0.7000002）是**该 revision 的 decay(1200000ms) 之后**的值（`0.72` 衰减 20 分钟后 ≈ 0.7000002）；回放先做 rev 级 decay 再比 before，所以能对上，**不会**因两个事件各做一次 decay 而衰减两次。

#### D. 示例 B —— 同 revision 两个事件修改同一个 facet：**不允许**

- **规则**：同一 revision 内同一 facet 只允许被一个事件修改。若同一事务中该 facet 被多次更新（如 pre 阶段先因规则再因合并信号改 `emotion`），**StateUpdater 写前合并为单事件**：`before_json` = 事务开始时（物化 decay 后）的值，`after_json` = 合并后的最终值；中间步骤不落库。
- **阻止方式（应用层，非 DB 约束）**：StateUpdater 在拼事件时断言「同 rev 内 facet → 唯一事件」，重复即抛内部错误 → 事务 ROLLBACK（不写任何行）；`replay()` 侧也会以 `replay_duplicate_facet` 拒绝。**不建 DB 唯一索引**（facet 在 JSON 内，无法直接建；且合并是写入端职责）。
- 示例（若错误地写了两条，回放会拒绝）：
```text
rev=12 group: [evt_1 emotion_change before.emotion=X after.emotion=Y],
              [evt_2 emotion_change before.emotion=Y after.emotion=Z]
→ replay_duplicate_facet(rev=12, facet="emotion") → STOP + 告警
正确写法（合并）：[evt_1 emotion_change before.emotion=X after.emotion=Z]（decay_span_ms 同值）
```

#### E. 示例 C —— 连续三个 revision：init(1) → pre(2) → post(3)

```text
scope=global, character=op_kaisa, session=session_op_kaisa
行初始写入时（rev 0 → 1）：last_decay_at=T0=1765929000000, time_anomaly=0, anomaly_*=0

rev=1  init (phase=system, kind=init, decay_span_ms=0)
  before_json={}
  after_json={"emotion":[], "energy":0.8, "social_battery":0.8}
  snapshot_rev=1   dedupe_key=NULL   created_at=T0

---- 用户发消息（phase A pre），现在 now=T1=T0+1200000 (20min) ----
rev=2  pre 事务：读 revision=1；elapsed=T1−T0=1200000；span=min(1200000,24h)=1200000
       (1) state := decay_0 的旧值 by 1200000  [energy: 0.8→0.8（已在基准）; emotion:[]; battery 0.8]
       (2) 应用 delta
       INSERT evt_pre (phase=pre, kind=emotion_change, snapshot_rev=2, decay_span_ms=1200000,
         decision_id=dec_201,
         before_json={"emotion":[]},
         after_json={"emotion":[{"type":"anger","intensity":0.30,"startedAt":T1,"source":"rule","confidence":0.8}]})
       UPDATE character_state SET emotion_json=…, revision=2, last_decay_at=T1, updated_at=T1 WHERE revision=1
       UPDATE behavior_decisions SET status='applied', applied_event_ids='evt_pre', updated_at=T1
  --- 模型调用 → 回复落库（成功）→ now=T2=T1+600000 (10min) ---
rev=3  post 事务：读 revision=2；elapsed=T2−last=T2−T1=600000；span=600000
       (1) state := decay(state, 600000)  [anger 0.30 → 0.30*0.5^(600000/7200000)=0.30*0.9439≈0.2832]
       (2) 应用 delta
       INSERT evt_post (phase=post, kind="energy_and_battery_change", snapshot_rev=3, decay_span_ms=600000,
         decision_id=dec_201,
         before_json={"energy":0.8,"social_battery":0.8},
         after_json={"energy":0.74,"social_battery":0.70})
       UPDATE character_state SET energy=0.74, social_battery=0.70, emotion_json=[anger≈0.2832], revision=3,
             last_decay_at=T2, updated_at=T2 WHERE revision=2
       UPDATE behavior_decisions SET status='applied', applied_event_ids='evt_pre,evt_post', updated_at=T2

回放对账（now = T2 + 3600000，1h 后；time_anomaly=0）：
  state := rev1.after = {emotion:[], energy:0.8, social_battery:0.8}
  rev2组: decay(state,1200000) → energy/battery 仍 0.8, emotion []
          evt_pre: before.emotion=[] == state.emotion ✓ → after.emotion=[anger 0.30]  (energy/battery 不变)
  rev3组: decay(state,600000) → anger 0.2832 ; energy/battery 0.8
          evt_post: before.energy=0.8 ✓, before.social_battery=0.8 ✓ → energy=0.74, social_battery=0.70
  baseline = {emotion:[anger 0.2832], energy:0.74, social_battery:0.70}
  last_rev=3 == 行 revision=3 ✓
  current = decay(baseline, now−last_decay_at = 3600000)
           energy = 0.8+(0.74−0.8)*0.5^(1h/8h) ≈ 0.7658 ; battery = 0.85+(0.70−0.85)*0.5^(1h/2h) ≈ 0.7440
           anger  = 0.2832*0.5^(1h/2h) ≈ 0.2002
  |current − stored| ≤ 1e-6 ✓（stored 为 baseline；读取时按 elapsed 展示 current）
```

### 6.5 Migration 编号分配（R1-06）

原则：每个 migration 文件**唯一职责**；编号连续无冲突；可选功能不得导致后续编号错位（若某表取消，其迁移整体取消、后续编号在**集成阶段统一顺延/重排**，由单一集成者持有编号）；**不允许 M2-A 与 M2-B 并行各自创建 migration 文件**（开发串行合并，或同一分支按序）。

| 阶段 | 迁移文件 | 新 schema 版本 | 内容 | 职责 |
|---|---|---|---|---|
| 当前 | — | 35（34 个 .sqm，最新 `34.sqm`） | — | — |
| M2-A | **`35.sqm`** | 36 | `character_definitions` + 索引 | 人格定义表 |
| M2-B | **`36.sqm`** | 37 | `character_state` + `character_state_events` + 索引 | 状态快照与事件 |
| M2-C | **`37.sqm`** | 38 | `character_session_state` + 索引 | 会话级状态（首版必建，R1-03 决定） |
| M2-D | **`38.sqm`** | 39 | `behavior_decisions` + 索引 | 决策摘要（若决定不持久化：取消 38.sqm，schema 止于 38） |

- 每阶段只加表/加索引，不改旧表；`DatabaseMigrationTest`/`PlfSqlStoreTest`（若有 schema 版本断言）随阶段更新。
- 若 M2-C 因故删除可选字段，仍用 `37.sqm`（同一迁移内调整）；新增其它可选功能（如未来 trust 列）另起 `39.sqm` 由集成阶段分配。
- 本轮（Design Only）**未创建任何 migration**。

## 7. Behavior Engine（模块四）

### 7.1 定位（【建议】）

Behavior Engine **不是** Prompt 模板管理器，也**不是**简单的情绪标签解析器；它是「把（人格 × 状态 × 关系 × 上下文 × 互动事件）变成结构化行为倾向 + 状态变更提议」的混合层：
- **确定性规则层**（本地代码，必须）：边界/白名单/数值范围/合法转换/状态机合法迁移/降级/兜底。
- **LLM 语义层**（可选、可关闭）：理解反讽、真实冒犯、是否真诚道歉、情境复杂度；输出**结构化信号**（JSON，容忍解析，≤有限字段），不是直接改状态。
- **合并/状态机层**：综合（规则信号 + LLM 信号 + 既有状态）生成最终的 `BehaviorDecision` 与 state change proposals。

### 7.2 输入 / 输出

**输入**（`BehaviorInput`，概念结构）：`characterId, sessionId, turnId, scope(private/group/director/auto), userMessage, recentContext?（可选摘要/最近 N 消息）, stateSnapshot, definition?, relationshipSignals?, memorySignals?（复用已有检索结果，不重新查）`。
**输出**（`BehaviorDecision`，结构化；非回复脚本）：

```kotlin
data class BehaviorDecision(
    val intent: String,               // respond / refuse / boundary / share_initiative / stay_silent ...
    val interactionStyle: String,     // warm / playful_defensive / guarded / cold / formal ...
    val initiative: String,           // none / low / high
    val emotionalExpression: String,  // expressive / restrained / flat ...
    val conflictStrategy: String,     // none / defend_position / deescalate / set_boundary
    val socialBoundary: String,       // open / cautious / closed
    val stateProposal: List<StateChangeProposal>, // 提议，不是直接写
    val origin: String,               // rule / hybrid / model
    val confidence: Double,
)
data class StateChangeProposal(val kind: String, val phase: String /* pre | post */, val delta: String /* JSON: 变化面 */, val confidence: Double?, val reason: String)
```

### 7.3 BehaviorDecision 生命周期与事件关联（R1-09）

- `BehaviorDecision` 在阶段 A 创建（`status='proposed'`，`decision_id` 分配），`state_proposal_json` 记录**所有** proposals（含 phase: pre/post，含被拒绝的 kind 如 relationship_change）。
- StateUpdater 处理完后更新 `status`：`applied`（全部 proposal 已应用）/ `partially_applied`（部分）/ `rejected`（全部被拒或无法应用）/ `fallback`（LLM 层失败/非法，走规则兜底且无 proposal 被采纳）；`origin` 记录 `rule/hybrid/model`；`applied_event_ids` 记录实际生成事件的 `event_id` 列表。`updated_at` 为最后迁移时间。
- 事件→决策：`character_state_events.decision_id`；决策→事件：`behavior_decisions.applied_event_ids`。
- 持久化：是（轻量 1 行/轮/角色摘要；不存完整模型原文/Prompt）；保留期候选 30 天（A7 清理），【待确认】。
- 被拒绝的 `relationship_change`：不写 state/events，只在 decision 的 proposal 与状态计数里留痕（可追溯「提过但未应用」）。
- **事务一致性（R1.1-03）**：`status` 与 `applied_event_ids` 的更新与对应 `character_state_events` + 快照**同一事务**提交（§6.2 第 5 步）；不允许「事件已写而 decision 未更新」或反之；失败统一 ROLLBACK；pre 提交成功后模型失败只保留 pre 结果，post 失败只回滚 post。

### 7.4 行为决策一致性校验（规则层，必须）

- 白名单枚举（intent/interaction_style/initiative/emotional_expression/conflict_strategy/social_boundary）。
- 一致性：`intent=stay_silent ⇒ initiative=none`；`conflict_strategy=set_boundary ⇒ interaction_style ∈ {guarded, cold, formal}`（不得 warm）；`intent=refuse ⇒ emotional_expression ∈ {restrained, flat}`；`canon_constraints` 被违反（如明确禁止的行为）→ 拒绝该决策并回退规则决策。
- 置信度门限：LLM 信号 `confidence < 0.5` 不采纳（仅参考），由规则层决定；安全边界（辱骂/威胁等）规则层优先。

### 7.5 规则 vs 模型（必须明确分工）

| 决策 | 负责方 | 说明 |
|---|---|---|
| 数据格式校验、范围 clamp、合法迁移、幂等、去重、衰减 | **本地规则（Runtime）** | 模型输出不可直接改状态 |
| 极端/明显事件的安全边界（明确辱骂/威胁/明确道歉/明确拒绝） | **本地规则**（可做关键词+模式的最强边界兜底） | 0.7.1 的 `UserEmotionTrigger` 已验证「本地规则更稳」，可借鉴思路（不复制废案代码） |
| 反讽、玩笑 vs 恶意、真诚道歉、复杂混合情境 | **LLM 语义信号**（可选） | 输出小 JSON（枚举+置信度），不做最终决定 |
| 意图/风格/主动性/冲突策略/边界 | **规则骨架 + LLM 细化**（混合） | 规则先定下限/合法性（如被辱骂不能 `intimacy` 上升、不能 `conflictStrategy=none`），LLM 可细化风格 |
| 状态变更 | Runtime（校验后事务写） | 模型只能 proposal |
| 最终状态合法性（例如 energy 不够时 initiative 强制 none） | **本地规则** | 一致性约束 |

- 模型输出校验（【建议】）：严格 schema/枚举白名单；非法/超时 → 降级 `origin='rule'`，用规则层结果；`confidence < 阈值` 不采纳提议；同一 turn 的规则与模型冲突时规则优先（尤其安全边界）。
- 防止自相矛盾：BehaviorDecision 是一组受约束的枚举 + 规则一致性检查（如 `conflictStrategy=set_boundary` 时 `interactionStyle` 不得 warm；`intent=stay_silent` 则 `initiative=none`）；stateProposal 必须被 Runtime 合法性校验。
- 原作约束/人格一致：`canon_constraints` 与 `core values` 作为 Behavior Engine 的硬约束（规则层检查：决策不得违背；Prompt 渲染也带 `persona.canon`）。
- 与状态更新的区分：Behavior Decision 是「这轮想怎么反应」；State Update 是「这轮之后角色状态变成什么」（由 proposal 经 Runtime 校验应用）。
- 模式：`scope=private` 单角色；`scope=group` 多成员（每位成员各自的人格/状态；群体上下文由 Group 侧传入）；`director`/`auto` 仅影响上下文与是否允许旁白（不改 Behavior Engine 主体）。
- 持久化：建议只持久化**关键决策摘要**（`behavior_decisions`，§6.1）；不存完整模型原文；若无需，可关闭（保留 decision 在内存/日志）。
- 降级策略：模型失败 → 规则层单独产出（`origin='rule'`）；两者都失败 → 使用 `neutral` 决策（respond/warm/low/none）并**不变更状态**，回复照常（不影响聊天可用性）。

---

## 8. Context & Memory 整合（模块五）

### 8.1 新增 `PersonaContextBuilder`（【建议】；独立于 PromptAssembler）

- **职责**：读 Character Definition（active 或原文）、Character State（含读时衰减）、最近 BehaviorDecision、关系（relationships + operators.intimacy）、Memory V2（现有 `PrivateContextProviders`/`build*` 函数）、impressions（有效集：active/frozen；拒绝不注入）、Knowledge、PLF 等 → 渲染为文本块 → 产出 `PersonaPromptInput(values: Map<String,String>)`（段 id → 文本），供两条链路各自的 Assembler 填进 `PromptAssemblyContext.values`。
- **独立于 PromptAssembler**：`PersonaContextBuilder` 不拼 system、不知道模板/契约；`PromptAssembler` 不读 DB。两层通过 `values` 字符串解耦（符合 M1 审计 §7 边界与计划书 §3）。
- **私聊/群聊共享核心**：共用 `PersonaContextBuilder` 核心（读 definition/state/decision + Memory/impressions 渲染）；业务适配：私聊用 `PrivateContextProviders`/私聊 session id；群聊用 `GroupContextSource`（需补齐真实实现，P2-8）/成员集合/群聊 session id；渲染出的段 id 相同（`persona.traits/values/canon/state.emotion/state.energy/behavior.decision/impression.context`），由各自 `PrivatePromptSegments`/`GroupPromptSegments` 注册表决定是否纳入/优先级。
- **作用域**：definition/state（全局）；impressions（ownerType/ownerId：对用户/对角色/群）；relationships（operator→related）；会话张力（sessionId）；群聊成员各自的成员状态（多角色，群聊默认只注入**发言成员**或第一受理成员的状态/决策，避免 70 个角色的段爆 Prompt——【建议】按 `activeMembers` 每人简短块或仅主响应成员，具体在 M2-F 决定）。
- **冲突/新旧**：时间新者优先（impressions lastConfirmedAt、memory createdAt）；人工 frozen 的 impression 优先；state 的当前状态 > summary 描述；`canon_constraints` > 用户印象/记忆推断冲突时标「不确定」；不编造。
- **长度控制**：每段 `maxChars`（`PromptSegmentSpec.maxChars`）：persona.traits/values/canon ≤ 300–500 字/段，state.emotion ≤ 120，state.energy ≤ 60，behavior.decision ≤ 300，impression.context ≤ 500；total 预算由 M1 Engine（后续可传 `PromptBudget`）控制；超长按规则截断（核心段不截断——见 M1 Engine required 规则）。
- **避免重复注入**：`impression.context` 上线后，把私聊 `stableImpression`（长期印象）改为统一走 impressions 有效集（或明确两者不同：stableImpression 是 L3 top3、impression.context 是人工确认的印象；二选一或合并且去重——【待确认】，本设计建议：**impression.context = impressions 有效集（active+frozen，edited 优先）；`LONG_TERM_IMPRESSION` 旧通道保留至 V2 稳定后收敛**）。Memory/relationship/PLF 保持现有通道（不要双注入）；PersonaContextBuilder 只负责 persona/state/behavior/impression 等新增段，不重做 Memory 检索。
- **权限**：私聊只读该 operator + 用户级数据；群聊只读 `activeMembers` + 群共享 + 用户级；不得读其它角色私聊记忆（沿用现有 allowedSources/`isMemoryInjectionAllowed` 逻辑）。
- **失败隔离**：ContextBuilder 任何数据源失败/超时 → 该段为空（记录 skip），不影响角色状态与既有回复；异常不得回滚已提交状态。

### 8.2 两条实际数据流（【建议】，与 §3.2 两阶段一致）

**私聊**：
```
用户消息 → ChatEngine
  [A pre] 持久化用户消息 → 规则信号(+可选LLM信号) → BehaviorDecision(proposed) →
          StateUpdater(pre proposals) → tx: events(phase=pre,dedupe_key,decision_id) + character_state(全局,revision) [per 角色]
  [A] PersonaContextBuilder.buildPrivate(characterId, userId, sessionId, userText)
        · definition(active) → persona.traits/values/canon（失败→回退原文模式，§4.4）
        · character_state → 内存衰减 → state.emotion / state.energy
        · character_session_state(characterId, session_id) → tension（私聊可选）
        · 本轮 BehaviorDecision → behavior.decision
        · 复用 PrivateContextProviders：relationships/impressions/Memory V2/Knowledge/PLF → 现有段
        → values map
  [A] PrivatePromptAssembler.build(...)（V2 flag on → PromptAssembler；flag off → Legacy 忽略新段）
  [B] 模型 → DefaultReplyCodec(OutputContractParser) → 回复落库(chat_messages + reply_turns 成功)
  [B] post 评估 → StateUpdater(post proposals) → tx: events(phase=post) + character_state(revision+1)
  [B] UPDATE behavior_decisions.status / applied_event_ids
  （模型失败/解析失败：pre 已提交保留；不产生 post；回复失败按现有策略）
```
**群聊**：
```
GroupChatEngine.prepareGroupTurn →（群聊一轮可能 N 个 activeMembers）
  [A pre] 用户消息落库 → 每个成员：规则信号(可选LLM) → BehaviorDecision(per 角色, proposed)
          → StateUpdater: **每角色独立事务** tx: events(phase=pre, scope=global) + character_state [per character]
            临时群：仅 scope=session + character_session_state（不写全局）
  [A] DefaultGroupPromptAssembler.assemble → PersonaContextBuilder.buildGroup(groupId, activeMembers, mode, isAuto, isTemp)
        · 主响应成员/成员各自：definition → state（内存衰减）→ decision → relationship（成员间/对用户）
        · 会话张力：character_session_state(characterId, group_*)；临时群只读会话级
        · GroupContextSource（需补真实实现，当前 Empty）→ memory/knowledge/relationship 块
        · impressions（ownerType=group/operator）可选
        → values map
  [A] V2 分支：PromptAssembler(GroupPromptSegments.registry(false))（M2-F 增新段 specs）；Legacy 不变
  [B] 模型 → GroupReplyParser（成员体+回合状态）→ 成员回复消息 + turn 落库成功
  [B] 每个有回复落库的成员：post 评估 → StateUpdater（per-角色事务）：events(phase=post) + 各自 state/session(revision+1)
  [B] 更新各自 behavior_decisions.status
  （某成员失败/静默：不影响其它成员（按角色提交）；该成员无 post）
```
## 9. Prompt Engine 接入方案（模块六）

### 9.1 方案（【建议】，基于 M1 不重写）

- **谁读人格/状态**：`PersonaContextBuilder`（读 DB/服务）→ 产出文本块 → 调用方（`PrivatePromptAssembler`/`DefaultGroupPromptAssembler`）填进 `PromptAssemblyContext.values`。**Assembler/Engine 不直接访问数据库**。
- **谁转文本**：PersonaContextBuilder 内的各 `render*` 纯函数（definition→`persona.traits/values/canon`；state→`state.emotion/state.energy`；decision→`behavior.decision`；impressions→`impression.context`）；有 golden 单测。
- **是否要改 `PromptAssemblyContext`**：**目前足够**——`values: Map<String,String>` + `flags: Map<String,Boolean>` 可承载所有新段（结构化数据在 Builder 里转文本）；**不新增 `typedValues`**（避免过度扩展；若未来需结构化报告再评估）。`PromptAssembler`/`Registry`/`Report`/`Estimator` **不改**。
- **是否要加 placement**：**暂不需要**（M1 审计 P3-1：群聊 checklist 通过 `includeChecklist=false` 外部拼接、私聊 TAIL_POINTER 已是特例，不影响 Persona Runtime；等真有第 3 类尾部段再考虑）。
- **新增段是否同时支持私聊和群聊**：语义 id 共用（`persona.traits/values/canon`、`behavior.decision`、`state.emotion/state.energy`、`impression.context`）；具体注册到 `PrivatePromptSegments.SPECS`（M2-F）与 `GroupPromptSegments.SPECS`（M2-F）；`GroupPromptSegments` 已有 `relationship.context`（当前 skip=empty，可启用）。
- **私聊/群聊分别处理角色状态**：段文本由同一 Builder 渲染；群聊多成员 → 每成员一个短块（或仅主响应成员，M2-F 决策）；会话级张力对两个链路各自按 sessionId 读取；会话级状态表 `character_session_state` 首版已建（M2-C `37.sqm`）。
- **Legacy 兼容**：`prompt_engine_v2_enabled=false` 时 Legacy 文本不变（新值不进 Legacy）；M2-F 的 V2 注册表新增 specs 仅在开关打开时生效；原文 `privatePrompt` 仍是 Legacy 模板占位符 `{{OPERATOR_PERSONA}}` 来源。
- **必须修改的最低清单（M2-F）**：`PrivatePromptSegments.SPECS` 增段；`GroupPromptSegments.SPECS` 增段；两个 Assembler 在 V2 分支的 `values` map 加 Builder 产出（调用 `PersonaContextBuilder`）；`PromptModuleDefaults`/Legacy 文本**不改**。不经改 Engine。

### 9.2 对审计建议的评估

| 建议 | 必要性 | 决定 |
|---|---|---|
| `PromptAssemblyContext.typedValues` | 低（当前可全转文本） | **暂不做**（待确认，若 M2-E 的报告/调试需要结构化字段再评估） |
| `PromptSegmentSpec.placement` | 低（现在只有 2 类尾段，且已工作） | **暂不做**（记录为 P3 未来候选） |
| 新增段 id（persona.*/state.*/behavior.decision/impression.context） | 高 | 已在 `PromptRegistry.DEFAULT_SPECS` 预留；M2-F 加入两条生产注册表（V2 生效） |
| Prompt Engine 本身改动 | 无 | **不修改** |

---

## 10. 私聊与群聊共享架构（【建议】）

| 能力 | 共享方式 | 私聊特有 | 群聊特有 |
|---|---|---|---|
| Character Definition | 共享的 `character_definitions` 表 + renderer | `persona.identity` 仍由私聊模板/人设提供；结构化 traits/values/canon 段新增 | 群聊成员名册仍在模板；结构化段同样可用（按成员） |
| Character Runtime | 共享 `character_state`（全局）+ `character_session_state`（会话）+ `StateUpdater` + 读时纯计算衰减 + 单角色事务两阶段（pre/post） | 单角色，sessionId=`session_<operatorId>`；tension 在会话表 | 多成员（每位 operator，各自全局 state；**按角色独立事务**）；会话张力按 `group_*`/`tmpgroup_*` 写 session 表；**临时群只写会话级（不写全局）**；pre 每成员事务 → 模型 → post 每成员事务 |
| State Persistence | 共用表与事务/幂等/事件模型 | — | 事件 `session_id` 区分 group/tmpgroup |
| Behavior Engine | 共享引擎（输入带 scope） | scope=private | scope=group（多成员，每成员决策；导演/auto 仅影响上下文/旁白许可） |
| PersonaContextBuilder | 共享核心 + 两种 build（buildPrivate/buildGroup） | 复用 PrivateContextProviders | 复用 GroupContextSource（需补真实实现）+ activeMembers |
| Prompt Integration | 共享 M1 Engine/契约/报告/开关 | PrivatePromptSegments | GroupPromptSegments（+ 群聊专属成员体/checklist 不动） |
| OutputContract/Parser | 共享契约定义/Parser 核心 | DefaultReplyCodec→OutputContractParser.parsePrivate | GroupReplyParser（成员体+回合状态，保持独立；`parseGroup` 可用但不强改） |
| Legacy | 两条链路各自保留 Legacy 分支与文本 | — | auto/临时群/director 继续原逻辑 |

保留的业务差异（不得合并）：群聊多角色、成员关系、发言归属、`GroupReplyParser` 成员体、`groupTurnState`、`TempGroupDirectorFrame`、auto 群聊计划、权限守卫、`GroupOutputBudget`；私聊的 `【本轮参考资料】` 结构、`PrivateTurnState`/continuity、用户本轮消息。Persona Runtime **不碰**这些业务机制，只提供「角色层」数据与决策。

---

## 11. 数据库实体及字段草案（汇总）

（字段表见 §4.2、§6.1；ER 图见 §13 图 5。）

| 表 | 状态 | 迁移 | 主键 | 关联（逻辑外键，见 §6.1 外键说明） | 作用域 |
|---|---|---|---|---|---|
| `character_definitions` | 新增 | M2-A `35.sqm` | (character_id, version) | character_id → operators.id | 每角色版本化 |
| `character_state` | 新增 | M2-B `36.sqm` | character_id | → operators.id | 全局角色（emotion/energy/social_battery） |
| `character_state_events` | 新增 | M2-B `36.sqm` | id（event_id UNIQUE, dedupe_key UNIQUE） | character_id → operators.id；session_id → chat_sessions.id（弱引用，可空）；turn_id → reply_turns（弱）；decision_id → behavior_decisions.decision_id（弱，可空） | global / session 事件 |
| `character_session_state` | 新增（首版必建，R1-03） | M2-C `37.sqm` | (character_id, session_id) | character_id → operators.id；session_id → chat_sessions.id | 会话级（tension / temp_emotion） |
| `behavior_decisions` | 新增（建议，R1-09 持久化） | M2-D `38.sqm` | id（decision_id UNIQUE） | character_id → operators.id；session_id；turn_id | 每轮每角色摘要 |
| `operators` | 复用不改 | — | id | — | 原文轨（privatePrompt/groupPrompt）+ 旧字段 emotion/intimacy/userRelation 兼容 |
| `chat_sessions` / `chat_messages` / `reply_turns` | 复用不改 | — | — | — | 会话/消息/turn |
| `relationships` | 复用（不外扩列，R1-07） | — | id | (operatorId 主体, relatedOperatorId 客体) 单向 | 角色→用户的 intimacy 在 operators；角色→角色在 relationships；会话张力在 session_state |
| `impressions` / `impression_evidence` / `impression_history` | 复用 | — | id | ownerType/ownerId/characterId | 印象 |
| `memory_items/memory_facts/...` | 复用 | — | — | — | 记忆 |
| `plf_*` | 复用 | — | — | operatorId | 语言指纹 |

**外键约定（R1-05）**：SQLite 支持 `FOREIGN KEY` 约束（需 `PRAGMA foreign_keys=ON` + 建表声明），但**本项目未启用**（全仓无 `PRAGMA foreign_keys`，34 个 `.sqm`/全部 `.sq` 无 `FOREIGN KEY`/`REFERENCES`）→ 新表沿用**逻辑外键 + Repository/事务内维护完整性**（参照校验、级联删除在同事务由代码执行；不使用 `ON DELETE CASCADE`）。**修正旧稿错误**：旧稿「SQLite 不自带 FK 约束」应改为「SQLite 支持外键，但本项目未开启/未声明」。

JSON vs 关系列：`profile_json / emotion_json / temp_emotion_json / before_json / after_json / state_proposal_json` = 版本化/变长结构；id/kind/source/phase/scope/时间戳/状态枚举/版本号/revision = 关系列（可索引可查询）；不重复存 Memory/Relationship/Knowledge 原数据。

---

## 12. 架构方案比较与最终决策（必须比较的 8 项）

| 决策 | 候选方案 | 优点 | 缺点 | 推荐 |
|---|---|---|---|---|
| **D1 状态作用域** | A 全局 / B 会话独立 / C 混合 | A 简单、符合角色连续人设；B 完全隔离但私聊群聊情绪割裂；C 兼顾连续与场景（张力/临时群） | A 多会话冲突需并发控制；B 状态重复、"人格分裂"；C 需两张表（全局 + 会话），稍复杂 | **C 混合（首版即建会话表）**：全局 `character_state`（emotion/energy/social_battery）+ 会话 `character_session_state`（tension/temp_emotion，`37.sqm`，M2-C）；临时群只写会话级不写全局；与 operators 全局行 + chat_sessions 结构一致 |
| **D2 状态衰减** | A 后台定时 / B 每次互动更新 / C 读取时计算（C1 读时写回 / C2 读时纯计算+下次真实写入物化） | C2 读无副作用、无锁竞争、离线正确、实现简单；A 依赖 BGTask 不可靠；B 互动少时衰减停滞；C1 读即写库、与业务写抢 revision、语义复杂 | C2 衰减只在下次写时落库（读取时内存值正确）；无其它缺点 | **C2 读取时纯计算 + 下次真实写入物化（R1-02）**：`I(t)=I0·0.5^(t/h)`（<0.05 剪除）；`E(t)=0.8+(E0-0.8)·0.5^(t/8h)`；`B(t)=0.85+(B0-0.85)·0.5^(t/2h)`；tension 向 0（h=30min）；`elapsed=max(0, now-last_decay_at)`；now<last → elapsed=0 且**不回写 last_decay_at**（单调不减）；**无旧 72h 截断**；写时按 §5.3-B2 分块物化：normal 单次 `span=min(elapsed,24h)`、`last=old+span`（remainder 不丢，分段等价）；`elapsed>30d` → 保护态冻结时间衰减（`effective_elapsed=0`，累计物化 0，不无限消耗）、非时间 delta 照常写；解除双路径：路径 1 自动 `now−anchor≤72h`（时钟回锚点，写事务内，按 normal 本次物化不补偿跳跃年）+ 路径 2 **用户确认**（纯元数据：`last_decay_at=now`、`anomaly_discarded_ms += now−last`、不物化/不写事件/不 +revision）；读不写库/revision |
| **D3 状态保存** | A 仅快照 / B 快照+事件（B1 每阶段事务 / B2 整轮事务） | B 可审计/可回放/可对账；A 无法解释"为什么变"；B1 两阶段各一事务、模型失败保留 pre；B2 整轮原子但模型失败会回滚 pre 或阻塞 | B 事件表增长（索引+保留期）；B1 需明确 pre/post 边界与幂等 key | **B（快照+事件，两阶段两个事务、单角色事务）**：`character_state_events` 只 INSERT（业务期）、`dedupe_key=scope\|char\|session\|turn\|phase\|kind`、revision 乐观锁、事件携带 `phase/decision_id/snapshot_rev`、before/after=变化面 delta；init 事件必有；群聊多角色**按角色独立提交**（R1-01/R1-03/R1-04） |
| **D4 行为决策** | A 纯规则 / B 纯 LLM / C 混合 | C 兼顾稳定与语义（规则边界+LLM 语义信号）；A 反讽识别差；B 不稳定/可能违背 canon | C 实现与测试成本较高 | **C 混合**：规则负责边界/范围/合法性/兜底；LLM 只产信号（结构化小 JSON、可关、可降级、置信度门限）；decision 生命周期 proposed→applied/partially_applied/rejected/fallback 持久化（§7.3/§7.5） |
| **D5 人格存储** | A 仅原文 Prompt / B 仅结构化 / C 双轨 | C 不丢信息、渐进迁移、可回退；B 一次性大迁移且丢原文；A 无演进 | C 需处理原文/结构化同步与去重（§4.4） | **C 双轨**：`operators.privatePrompt/groupPrompt` 原文保留 + `character_definitions` 版本化 JSON；抽取仅草稿（有损）+ `private_prompt_hash`/`group_prompt_hash` 追踪；解析失败整体回退原文模式 |
| **D6 ContextBuilder** | A 私聊群聊完全独立 / B 共享核心 + 业务适配 | B 复用渲染/规则/测试、避免漂移；A 简单但两套渲染迟早不一致 | B 需 buildPrivate/buildGroup 两入口与作用域参数 | **B 共享核心 + 业务适配**：`PersonaContextBuilder` 核心 + `buildPrivate`/`buildGroup`；私聊用 PrivateContextProviders，群聊用 GroupContextSource（需补真实实现） |
| **D7 状态更新** | A 模型直接更新 / B 本地规则校验后更新 | B 安全可控、可审计、可回滚、并发安全；A 幻觉/越权/重复/事务不一致 | B 需转换/校验成本 | **B 本地规则校验后更新**：模型只提 proposal（白名单+置信度）；StateUpdater 校验 clamp/合法 kind/步长/幂等/revision 乐观锁；拒 relationship_change；事务提交/回滚 |
| **D8 Prompt 输入** | A 普通字符串 / B 类型化结构 / C 分层适配 | A 零改 M1 Engine（`Map<String,String>`）；B 调试友好但要改 context/测试；C=A+Builder | A 结构化只在 Builder 层，不进 Engine | **A + 分层适配**：Builder 渲染文本 → 现有 `PromptAssemblyContext.values`；**不改 Engine/不加 typedValues/placement**（M1 审计建议暂缓） |

---

## 13. Mermaid 架构图与时序图

### 图 1：Persona Runtime 2.0 总体架构图（数据流单向）

```mermaid
flowchart TB
  subgraph UI[Chat Runtime 业务侧]
    PM[私聊 ChatEngine
PrivatePromptAssembler
Legacy / V2]
    GM[群聊 GroupChatEngine
DefaultGroupPromptAssembler
Legacy / V2]
  end
  subgraph PR[Persona Runtime 2.0 建议新增]
    BE[Behavior Engine
规则 + 可选LLM语义信号 + 合并]
    SU[StateUpdater
校验/clamp/合法kind/幂等/revision 乐观锁
单角色事务 pre/post 两阶段]
    CR[Character Runtime
读取(纯内存衰减,不写回) / 作用域 / 生命周期]
    CD[Character Definition
character_definitions 版本表]
    PC[PersonaContextBuilder
buildPrivate / buildGroup]
    SP[State Persistence
character_state(全局)
character_session_state(会话)
character_state_events
behavior_decisions]
  end
  subgraph EXIST[已有资产复用]
    MEM[Memory V2 / impressions / relationships
PLF / Knowledge / 模板占位符]
    PE[Prompt Engine V2 (M1)
PromptAssembler / Registry / Segment / Report]
    CT[OutputContract / ParsedOutput
DefaultReplyCodec / GroupReplyParser]
  end
  PM --> CR
  GM --> CR
  PM --> BE
  GM --> BE
  CR -->|DecayedState 只读| BE
  CD -->|active definition| BE
  BE -->|BehaviorDecision + stateProposal| SU
  SU -->|同事务: events + state/session 快照| SP
  CR -->|快照 read-only 投影| SP
  SP --> CD
  CR --> PC
  CD --> PC
  BE -->|decision 摘要| SP
  MEM --> PC
  PC -->|values: Map段id→文本| PE
  PE -->|messages + AssemblyReport| PM
  PE -->|messages + AssemblyReport| GM
  PM --> CT
  GM --> CT
  CT -->|回复落库成功| SU
  SP -.备份/迁移/恢复.-> BAK[(本地备份 不入 iCloud/不入库)]
```

> 禁止反向：`Prompt Engine` 不写 `State Persistence`；`Behavior Engine` 不直接写库（只经 StateUpdater）；`Character Definition` 不被状态事件/模型修改。

### 图 2：一次完整互动的时序图（两阶段：A 用户输入 / B 回复完成）

```mermaid
sequenceDiagram
  autonumber
  participant U as 用户(私聊/群聊)
  participant RT as ChatRuntime
ChatEngine/GroupChatEngine
  participant CR as CharacterRuntime
  participant BE as BehaviorEngine (+规则层)
  participant SU as StateUpdater
  participant SP as StatePersistence(SQLite)
  participant PC as PersonaContextBuilder
  participant PE as M1 PromptEngine
  participant LLM as 模型
  participant CT as 输出解析
OutputContractParser/GroupReplyParser
  rect rgb(230,245,255)
  Note over U,PE: 阶段 A —— 用户输入阶段 (pre，模型调用前)
  U->>RT: 发送消息
  RT->>SP: 持久化用户消息 chat_messages (失败→整轮中止)
  RT->>CR: loadState(读快照, 内存衰减, 不写库)
  RT->>RT: 本地规则信号(确定) / 规则层
  RT->>BE: BehaviorInput(state/definition/关系/上下文/规则信号)
  opt LLM 语义层开启(可关,超时/非法→降级)
    BE->>LLM: 小JSON语义判断(独立请求, 非回复)
    LLM-->>BE: 结构化信号 或 不可用→丢弃(origin=rule)
  end
  BE->>BE: 合并(规则边界优先) → BehaviorDecision(proposed) + pre/post proposals
  BE->>SU: pre proposals (已确认的用户输入影响)
  SU->>SP: tx: INSERT events(phase=pre,dedupe) + UPDATE state/session(revision) [per 角色]
  SP-->>SU: committed (校验失败→ROLLBACK/跳过, 不影响流程)
  RT->>PC: 构建上下文(读已提交 state, 内存衰减)
  PC->>SP: 读 definition/state/decision + 复用 Memory/impressions/relationships/PLF/Knowledge
  PC-->>RT: values map
  RT->>PE: PromptAssembler.assemble(context) → messages + Report
  end
  rect rgb(240,255,240)
  Note over RT,CT: 阶段 B —— 回复完成阶段 (post，回复落库后)
  RT->>LLM: 发送消息(system+历史+本轮)
  alt 模型超时/空/非法
    RT->>RT: 回复失败(现有重试/失败策略); pre 已提交保留; 不产生 post
    Note over BE,SU: decision.status 按 pre 结果定; 不写"未发生"事件
  else 成功
    LLM-->>RT: raw 回复
    RT->>CT: 解析(私聊4/10字段兼容; 群聊回合状态+成员体)
    alt 解析失败
      CT-->>RT: 丢弃/降级(现有逻辑); 不产生 post
    else 解析成功
      CT-->>RT: ParsedOutput / OfflineModeResponse / ParsedGroupReply
      RT->>SP: 回复消息 + reply_turns 落库 (失败→不产生 post)
      RT->>BE: post 评估(依赖实际回复结果的后续变化)
      BE->>SU: post proposals
      SU->>SP: tx: INSERT events(phase=post,dedupe) + UPDATE state/session(revision) [per 角色]
      RT->>SP: UPDATE behavior_decisions.status/event_ids (applied/partially_applied/rejected/fallback)
    end
  end
  end
```

### 图 3：状态更新与事件持久化流程图（含读取衰减与写入物化）

```mermaid
flowchart TD
  A[读取: loadState(characterId, sessionId?, now)] --> B{快照行存在?}
  B -- 否 --> B1[返回默认内存值
emotion=[] energy=.8 battery=.8
不写库] --> Z0[用到 Prompt/决策]
  B -- 是 --> C[elapsed = max(0, now - last_decay_at)
now<last 时 elapsed=0 且不回写 last_decay_at]
  C --> D[纯内存计算衰减:
emotion I*0.5^(t/h), <0.05剪除
energy/battery 向基准回归
tension/temp_emotion 向0衰减]
  D --> Z0
  E[真实写入: pre/post proposal 或 init/reset] --> F{快照行存在?}
  F -- 否 --> F1[同事务: 创建快照行 + INSERT init事件(phase=system)
revision=0] --> G
  F -- 是 --> G[同事务: 先物化衰减 last_decay_at→now
再应用本次 delta]
  G --> H[StateUpdater 校验:
kind白名单(clamp/步长/合法迁移/情绪条数)
relationship_change→拒绝 unsupported_kind
去重 dedupe_key SELECT/UNIQUE]
  H --> I{校验通过?}
  I -- 否 --> I1[拒绝该proposal
更新 decision.status(rejected/partially)
不写事件] --> Z1[流程继续]
  I -- 是 --> J[tx: INSERT character_state_events
(before/after=变化面 delta, phase, decision_id, snapshot_rev)
UPDATE character_state SET values, revision=revision+1,
 updated_at=now, last_decay_at=max(old,now)
 WHERE character_id=? AND revision=?]
  J --> K{提交成功?}
  K -- 是 --> L[快照与事件一致; revision 递增]
  K -- 否 --> M[ROLLBACK → 重读重算重试≤2 → 仍失败则放弃该角色本轮变更]
  L --> N[对账/恢复:
replay events(从 init) → baseline
再对 baseline 应用 last_decay_at→now 衰减 == 当前快照
(可 A7 对账, 不一致只告警)]
```

### 图 4：私聊与群聊共享架构图

```mermaid
flowchart LR
  subgraph SHARED_CORE[共享 Persona Runtime 核心]
    DEF[character_definitions 表 + definition renderer]
    STATE[character_state 全局表
global emotion/energy/social_battery]
    SESS[character_session_state 会话表
(character_id, session_id) tension/temp_emotion]
    EVENTS[character_state_events + StateUpdater
单角色事务, dedupe_key, revision]
    BE2[BehaviorEngine 规则+可选LLM]
    PCB[PersonaContextBuilder 核心
渲染 persona.* / state.* / behavior.decision / impression.context]
    PE2[M1 PromptEngine
PromptAssembler / Registry / Report / OutputContract]
  end
  subgraph PRIV[私聊专属]
    PCE[PrivatePromptAssembler
Legacy / V2 分支]
    PCP[PrivateContextProviders
shortTerm/stableImpression/personal/relationship/public/knowledge]
    PSEG[PrivatePromptSegments 现有7段
+ M2-F: persona.*/state.*/behavior.decision/impression.context]
  end
  subgraph GRP[群聊专属]
    GCE[DefaultGroupPromptAssembler
Legacy / V2 分支]
    GCS[GroupContextSource 需补真实实现
当前 EmptyGroupContextSource]
    GSEG[GroupPromptSegments 现有13段
+ M2-F: persona.*/state.*/behavior.decision/impression.context]
    GPR[GroupChatEngine
多成员/自动群聊/权限守卫/导演/临时群]
    GRP2[GroupReplyParser 成员体+回合状态解析]
  end
  PCE --> PCB
  GCE --> PCB
  PCB --> DEF
  PCB --> STATE
  PCB --> SESS
  PCB --> EVENTS
  PCB --> BE2
  PCB --> PE2
  PCP --> PCB
  GCS --> PCB
  PSEG --> PE2
  GSEG --> PE2
  PE2 --> PCE
  PE2 --> GCE
  GCE --> GPR
  GCE --> GRP2
  NOTE[私聊 session_id=session_*: 全局state共享 + 本会话 tension
群聊 group_*: 各成员全局state + 会话 tension
临时群 tmpgroup_*: 仅会话级(不写全局)]
  SESS -.-> NOTE
```

### 图 5：数据库实体关系图（建议新增 + 复用；逻辑外键，无 DB FK 约束）

```mermaid
erDiagram
  OPERATORS ||--o{ CHARACTER_DEFINITIONS : "character_id (0..n 版本, PK(character_id,version))"
  OPERATORS ||--o| CHARACTER_STATE : "character_id PK (全局快照)"
  OPERATORS ||--o{ CHARACTER_STATE_EVENTS : "character_id"
  OPERATORS ||--o{ BEHAVIOR_DECISIONS : "character_id"
  OPERATORS ||--o{ CHARACTER_SESSION_STATE : "character_id (PK 之一)"
  CHAT_SESSIONS ||--o{ CHARACTER_SESSION_STATE : "session_id (PK 之一)"
  CHAT_SESSIONS ||--o{ CHARACTER_STATE_EVENTS : "session_id (弱引用,可空)"
  CHAT_SESSIONS ||--o{ REPLY_TURNS : "session_id"
  BEHAVIOR_DECISIONS ||--o{ CHARACTER_STATE_EVENTS : "decision_id (1..n, 可空)"
  OPERATORS ||--o{ RELATIONSHIPS : "operatorId (主体) ; relatedOperatorId (客体)"
  OPERATORS ||--o{ IMPRESSIONS : "ownerId/characterId"
  OPERATORS ||--o{ PLF_SAMPLES : "ownerId"
  OPERATORS {
    TEXT id PK
    TEXT name
    TEXT privatePrompt "原文轨 保留"
    TEXT groupPrompt "原文轨 保留"
    TEXT emotion "旧字段 兼容"
    INTEGER intimacy "旧字段 保留"
    TEXT userRelation
    TEXT description
    TEXT title
  }
  CHARACTER_DEFINITIONS {
    TEXT character_id PK
    INTEGER version PK
    INTEGER schema_version
    TEXT profile_json
    TEXT source
    TEXT private_prompt_hash
    TEXT group_prompt_hash
    INTEGER is_active
    INTEGER created_at
    INTEGER updated_at
  }
  CHARACTER_STATE {
    TEXT character_id PK
    INTEGER schema_version
    TEXT emotion_json
    REAL energy
    REAL social_battery
    INTEGER updated_at
    INTEGER last_decay_at
    INTEGER revision
    INTEGER time_anomaly
    INTEGER anomaly_anchor_at
    INTEGER anomaly_detected_at
    INTEGER anomaly_discarded_ms
  }
  CHARACTER_SESSION_STATE {
    TEXT character_id PK
    TEXT session_id PK
    REAL tension
    TEXT temp_emotion_json
    INTEGER revision
    INTEGER updated_at
    INTEGER last_decay_at
    INTEGER time_anomaly
    INTEGER anomaly_anchor_at
    INTEGER anomaly_detected_at
    INTEGER anomaly_discarded_ms
  }
  CHARACTER_STATE_EVENTS {
    INTEGER id PK
    TEXT event_id UK
    TEXT character_id
    TEXT session_id
    TEXT scope
    TEXT turn_id
    TEXT phase
    TEXT kind
    TEXT source
    TEXT decision_id
    TEXT cause
    TEXT before_json
    TEXT after_json
    INTEGER snapshot_rev
    INTEGER decay_span_ms
    REAL confidence
    TEXT dedupe_key UK
    INTEGER created_at
  }
  BEHAVIOR_DECISIONS {
    INTEGER id PK
    TEXT decision_id UK
    TEXT character_id
    TEXT session_id
    TEXT turn_id
    TEXT intent
    TEXT interaction_style
    TEXT initiative
    TEXT emotional_expression
    TEXT conflict_strategy
    TEXT social_boundary
    TEXT state_proposal_json
    TEXT origin
    TEXT status
    TEXT applied_event_ids
    INTEGER created_at
    INTEGER updated_at
  }
  CHAT_SESSIONS {
    TEXT id PK
    TEXT operatorId
    TEXT mode
    TEXT members
    TEXT rules
    TEXT mutedMembers
  }
  REPLY_TURNS {
    TEXT turnId PK
    TEXT sessionId
  }
  RELATIONSHIPS {
    INTEGER id PK
    TEXT operatorId
    TEXT relatedOperatorId
    TEXT relatedOperatorName
    TEXT type
    INTEGER intimacy
    INTEGER isPreset
    TEXT note
  }
  IMPRESSIONS {
    INTEGER id PK
    TEXT ownerType
    TEXT ownerId
    TEXT characterId
    TEXT factKey
    TEXT status
    REAL confidence
  }
  PLF_SAMPLES {
    INTEGER id PK
    TEXT ownerId
  }
```

> 全部关系为**逻辑外键**（无 `FOREIGN KEY` 声明；SQLite 支持但本项目未开启 `PRAGMA foreign_keys`，见 §6.1 说明）；`||--o{` 表示 `0..n`（`CHARACTER_DEFINITIONS` 每角色多版本），`||--o|` 表示 `0..1`（`CHARACTER_STATE` 每角色 1 行）。

### 图 6：pre / post 两阶段事务边界图（R1.1-03）

```mermaid
flowchart TB
  subgraph A[阶段 A · 用户输入 pre]
    A1[保存用户消息 chat_messages<br/>独立事务; 失败→整轮中止]
    A2[规则信号 + 可选 LLM 语义信号]
    A3[BehaviorDecision 生成 decision_id<br/>status=proposed]
    subgraph TXPRE[事务 TX-PRE · 单角色 · 1 个 transaction{}]
      P1[读 state/session revision<br/>span=min(now-last,24h) 物化 + 应用 pre delta + 校验]
      P2[INSERT character_state_events phase=pre<br/>dedupe_key UNIQUE, decision_id, snapshot_rev=rev+1, decay_span_ms=span]
      P3[UPDATE character_state/session SET vals, revision=rev+1,<br/>last_decay_at=old+span, updated_at=now<br/>WHERE revision=rev AND time_anomaly=<dep> AND last_decay_at=<dep><br/>(保护态/路径1再加 anomaly_anchor_at=<dep>)]
      P4[INSERT/UPDATE behavior_decisions<br/>status=applied/partially_applied/rejected, applied_event_ids]
    end
    A1 --> A2 --> A3 --> TXPRE
    TXPRE -->|COMMIT| OK1[pre 结果永久保留<br/>模型/解析/应用失败也不回滚]
    TXPRE -->|任一失败或影响行数=0| RB1[ROLLBACK 全部 → 重读最新 rev 重算 → 重试≤2<br/>仍冲突: 放弃该角色本轮变更, decision 标 rejected, 回复照常]
  end
  subgraph B[阶段 B · 回复完成 post]
    B1[模型调用 → 输出解析]
    B2[保存回复消息 + reply_turns<br/>独立事务; 失败→不产生 post]
    B3[post proposals 评估]
    subgraph TXPOST[事务 TX-POST · 单角色 · 1 个 transaction{}]
      Q1[读最新 revision（含 pre）<br/>span 物化 + 应用 post delta + 校验]
      Q2[INSERT character_state_events phase=post<br/>decay_span_ms=span, snapshot_rev=rev+1]
      Q3[UPDATE character_state/session SET revision=rev+1, last_decay_at=old+span<br/>WHERE revision=rev AND time_anomaly=<dep> AND last_decay_at=<dep><br/>AND anomaly_anchor_at=<dep>]
      Q4[UPDATE behavior_decisions SET status 重算,<br/>applied_event_ids 追加, updated_at]
    end
    B3 --> TXPOST
    TXPOST -->|COMMIT| OK2[post 已提交; revision 再+1]
    TXPOST -->|失败| RB2[ROLLBACK 仅 post<br/>pre 已提交状态与 decision 不受影响; 重试按 dedupe 幂等]
  end
  OK1 --> B1
  RB1 -.回复照常, 本轮无状态变更.-> B1
  B1 --> B2
  B2 -->|成功| B3
  B2 -->|失败| NO1[无 post; pre 保留]
```

> 图 6 注（R1.3.2）：任意 0 行冲突（`revision` 或元数据条件不满足）→ **ROLLBACK 整个事务 → 重读最新整行（revision+元数据+facet）→ 重算（span/delta/proposal/进出保护）→ 重试 ≤2**；不得仅重复旧 UPDATE。确认解除（路径 2）虽不推进 revision，仍用 `revision/time_anomaly=1/last_decay_at` 条件；两类事务互让 0 行，不互相覆盖。

### 图 7：时间保护状态转换图（R1.3-01：normal ⇄ protected，双路径解除）

```mermaid
stateDiagram-v2
    [*] --> normal: init 建行 (time_anomaly=0, last_decay_at=now, anomaly_discarded_ms=0)

    normal --> normal: 写入 elapsed ≤ 30d
span=min(elapsed,24h) 物化
last_decay_at += span, revision+1, 写事件(decay_span_ms=span)
读: 全量 elapsed 内存计算(不写库)
    normal --> normal: 回拨 now < last_decay_at
elapsed=0, last 不回退

    normal --> protected: 写入 elapsed > 30d (MAX_PLAUSIBLE_GAP)
置 time_anomaly=1
anomaly_anchor_at=last_decay_at
anomaly_detected_at=now
span=0 (零物化)

    protected --> protected: 写入/读取 now−anchor > 72h
冻结: effective_elapsed=0, span=0, last 不推进
delta 照常提交(decay_span_ms=0, revision 随 facet 写 +1)
累计物化 = 0
    protected --> protected: 回拨 still now−anchor > 72h
维持保护; elapsed 视为 0
    protected --> protected: 重启应用 / 长期未启动
字段持久, 重新评估

    protected --> normal: 路径1 自动解除 (仅写事务)
now ≥ anchor 且 now−anchor ≤ 72h (ANOMALY_GAP)
清 time_anomaly/anchor/detected
本次按 normal 物化 span=min(elapsed,24h)
(不补偿跳跃年份)

    protected --> protected: 路径2 但 now < last_decay_at
拒绝确认(时钟未纠正) 保持保护 ; 字段全不变 ; 提示先纠正系统时间
(禁止 max(old,now) 取大后清保护)

    protected --> normal: 路径2 用户确认解除 (now ≥ last_decay_at; 纯元数据写事务 + CAS)
校验 revision/time_anomaly/last_decay_at; changes()==1 才提交
冲突(0行)→ROLLBACK 重读: 已normal→no-op; 仍protected→重试≤2; 耗尽→失败
清 time_anomaly/anchor/detected
anomaly_discarded_ms += max(0, now−last_decay_at)
last_decay_at = now (新基准)
不物化 / 不改 facet / 不写事件 / 不 +revision / 不改 updated_at

    note right of protected
      两态: 0=normal, 1=protected(awaiting_confirmation)
      不引入 recovering 态 (R1.3 评估: 分阶段恢复会把未知跨度逐步物化)
      确认前 UI 显示将丢弃跨度; 重复确认 no-op (WHERE time_anomaly=1)
      旧 R1.2 规则 "唯一解除= now−anchor≤72h" 已被 R1.3 替代
      R1.3.1: last_decay_at 单调不减; now<last 拒绝确认；CAS 含 last_decay_at + changes() 检查
    end note
```

## 14. 数据迁移和备份恢复方案（设计；不实现）

1. **Schema 与 migration 编号（R1-06 定案）**：当前 schema 35（34 个 `.sqm`，最新 `34.sqm`）。后续：
   - M2-A **`35.sqm`** → schema 36：`character_definitions` + 索引；
   - M2-B **`36.sqm`** → schema 37：`character_state` + `character_state_events` + 索引；
   - M2-C **`37.sqm`** → schema 38：`character_session_state` + 索引；
   - M2-D **`38.sqm`** → schema 39：`behavior_decisions` + 索引。
   - 规则：一文件一职责、编号连续、并行开发不得各自建迁移（由集成阶段统一分配/合并后顺延）；取消某表则其迁移整体取消、后续编号统一顺延；每阶段只加表/加索引不改旧表。**本轮未创建任何 migration**。
2. **旧数据兼容**：不改 `operators`/`chat_sessions` 等旧表；无 active definition 走原文模式（§4.4）；无 state 快照懒读取为默认内存值（读不写库），首次写入时建行 + init 事件；`operators.emotion/intimacy/userRelation` 保留兼容。
3. **降级**：schema forward-only（同现状）。新版本写过的库旧版本不识别 → 降级 = 用升级前本地备份恢复；不做 down migration。
4. **从 0.6.0 备份升级测试方案（铁律：必须可恢复或可测试迁移恢复）**：
   - 夹具：`backups/prod-0.6.0-snapshot-m1c/rhodes.db` 的**副本**（schema 35，70 角色 / 52 会话 / 3918 消息 / 14 印象；严禁改原件）；
   - 新版本打开 → 依次执行 35/36/37/38.sqm → 断言 schema 39、旧表行数一致、`PRAGMA integrity_check=ok`、新表存在且为空、旧角色可聊天（原文模式）、PLF/impressions 可读；
   - 备份导入/导出往返（在测试库/β 容器）；新版本数据（有 definition/state/events）导出后再导入验证；
   - 每个 `.sqm` 单独一个迁移测试（沿用项目 `DatabaseMigrationTest` 模式），schema 版本断言语随阶段更新；
   - 失败恢复：migration 在 SQLite 事务内；失败 → 旧库完整可用；上报错误不破坏旧库；用户可重试或从本地备份恢复；不删旧库。
5. **未验证声明**：本设计不声称已做任何实机/备份恢复验证；以上为 M2 各阶段必须执行的测试计划（静态兼容性检查 ≠ 实机恢复测试）。
6. **与 0.7.x 废案关系**：`archive/0.7.0/0.7.1` 的 `operator_state/operator_traits` 表结构**不复用**；新表在本设计重新定义（可借鉴其「衰减/事件/本地规则优先」经验）。

## 15. 测试与可靠性设计（规划，不执行）

| 类别 | 测试项 |
|---|---|
| 单元测试 | definition JSON schema 版本兼容/解析容错/版本切换/`private_prompt_hash`·`group_prompt_hash` 过期检测；**衰减公式**（各 halfLife；`elapsed=max(0,now-last)`；now<last 不回退不重复；长 elapsed 数值 clamp；`<0.05` 剪除；energy/battery 向基准回归；tension 向 0）；state clamp/步长/合法 kind/情绪条数；StateUpdater 校验（未知 kind 拒绝、relationship_change 拒绝 unsupported_kind、幂等）；BehaviorDecision 一致性校验（stay_silent⇒none 等）与生命周期枚举；LLM 信号解析容错（非法 JSON/超范围/缺字段/低置信度→降级）；PersonaContextBuilder 渲染（全量/部分字段缺失/解析失败回退原文/去重上限）；prompt 段 golden |
| 集成测试 | **两阶段**：pre 提交后模型失败 → pre 保留、无 post、decision.status 正确；回复落库后才产生 post；**快照+事件同事务**（模拟 UPDATE 失败→ROLLBACK 且事件不存在；INSERT 事件失败→快照不变、revision 不变）；**重复事件**（同 dedupe_key 二次 apply → 幂等、revision 不变）；**并发**（两会话/两协程同角色 pre → revision 冲突重试 ≤2 / 放弃；群聊 N 成员并发按角色独立提交互不影响）；**事件回放**（init 起回放 + last_decay_at→now 衰减 == 当前快照；删除角色后再回放无该角色）；**读不写库**（多次 loadState 不改变 DB/revision/last_decay_at）；session_state（惰性创建、删除会话级联、临时群不写全局）；私聊/群聊上下文隔离（群聊不读私聊 memory、不读其它角色记忆）；Memory/impressions/relationship/knowledge 整合且不重复注入；M1 PromptEngine 注入新段 + Report；GroupPromptSegments/PrivatePromptSegments 新 specs 过滤/required/依赖 |
| R1.1 增补（Delta / 事务；时间/回放项已由 R1.2 定稿替代） | **时间**（旧 R1.1 规则→已由 R1.2-01 累计保护替代，保留回归用例）normal 态写入 span=min(elapsed,24h)、last+=span、remainder 保留、分段等价 == 全量；时间回拨后 last 不回退；回拨再前进不重复衰减；读不改库。**Delta/回放**（旧「逐事件 decay」→已由 R1.2-02 revision 级回放替代；回归用例保留）：init（全 facet）→ 多条事件按 (snapshot_rev,id) 重建；before 相等校验（不匹配 → `replay_before_mismatch` 停止+告警，不覆盖快照）；after 整体替换 facet；情绪 <0.05 剪除；最后 snapshot_rev == 行 revision；`decay(replay, elapsed)==stored` 误差 ≤1e-6；缺 init 不可回放。**事务**：在 INSERT 事件 / UPDATE state / UPDATE decision 各点注入失败 → 全部 ROLLBACK（events/state/decision 三者一致）；`WHERE revision` 影响 0 行 → 重读重算重试；pre COMMIT 后模拟模型失败 → pre 保留、无 post；post 失败 → pre 与 decision 不动；`applied_event_ids` ↔ events 双向一致；dedupe 重复请求 → 幂等无写；群聊多角色按角色事务互不回滚；并发同角色 pre → 一胜一重试/放弃；
| R1.2 增补（时间异常累计保护 / revision 级回放） | **时间**：正常离线 21d（≤30d）→ normal，分 24h/次物化且累计==全量；前跳 5y → 进入保护零物化（`time_anomaly=1`、anchor=last_decay_at）；前跳后连续 10 次写入 → 累计物化 == 0（非每次 24h）、delta 正常提交、revision 递增、`decay_span_ms=0`、读 `effective_elapsed=0`；前跳后纠正时间 → `now−anchor≤72h` 解除、不补偿跳跃年份、真实 gap 正常物化；前跳后重启（锚点持久化）仍冻结；多次前跳/回拨序列；保护期间非时间状态变化仍提交且事务一致；`time_anomaly_entered/exit` 日志与状态一致。**回放**：同 rev 多事件 → 该 rev 只 decay 一次（构造两事件 rev 值验证不等双衰减）；同 rev 不同 facet 按 id 顺序校验/应用；同 rev 同 facet 两条 → `replay_duplicate_facet` 拒绝（写入端合并为一条）；`decay_span_ms` 同 rev 不相等 → `replay_decay_span_mismatch`；连续 rev（init/pre/post）回放 == 快照 ≤1e-6；init 缺失/rev 跳号 → 对应 error；pre/post 独立事务各自 rev；dedupe 命中不新增 rev；before 不匹配 → `replay_before_mismatch` 停止；`last_rev != 行.revision` → `replay_rev_mismatch`；`time_anomaly=1` 时回放 current==baseline；
| R1.3 增补（保护解除机制） | **真实离线 40 天**：进入保护 → `time_anomaly=1, anchor=last, detected=now, span=0`，`last_decay_at` 不变 → UI 提示可确认 → 用户确认：`time_anomaly=0, anchor=detected=0, anomaly_discarded_ms=40d, last_decay_at=now`、facet 不变、无 state_event、**revision 不变**、`updated_at` 不变 → 之后写 `elapsed` 从新基准起算、正常物化（40 天不补扣）。**前跳 5 年**：保护后连续 10 次写 → 每次 `now−anchor>72h` 仍保护、`span=0`、累计物化 0、delta 正常、revision 随 facet 写 +1、`decay_span_ms=0`。**前跳后纠正**：`now−anchor=2h ≤72h` → 路径 1 自动解除 + 本次物化 2h + 事件 `decay_span_ms=2h`（不补偿 5 年）。**protected 持续 30 天**：正常使用不自动解除、不自动信任；delta 正常；`anomaly_discarded_ms` 不变。**protected 期间重启**：字段持久一致；再写重新评估路径 1。**多次前跳/回拨**：`normal→protected→路径1→protected(新 anchor)→确认(累加 discarded)→…`；`last_decay_at` 只在 normal 物化时增、路径 2 重置为 now；已物化不重复。**用户重复确认**：第二次 `WHERE time_anomaly=1` 影响 0 行 → no-op、revision 不变。**确认与事务并发失败**：纯元数据事务 ROLLBACK 后重试；与状态写并发时 `WHERE revision=?` 冲突 → 重读（若已 normal → no-op）→ 不重复物化。**回放一致性**：确认后 `last_rev == 行.revision` 仍成立；`effective_elapsed` 按新 `last_decay_at` 计算后 `decay(replay) == stored` ≤1e-6；保护元数据列不出现在 facet 回放中，回放不读异常日志。**元数据与快照一致**：`time_anomaly/anchor/detected/discarded_ms` 与日志 `time_anomaly_entered/exit/user_confirmed` 一致；角色/会话删除后相关行与元数据一并删除。
| R1.3.1 增补（确认解除时间边界 + 并发） | **时间边界**：① `now == last_decay_at` → 允许确认，discarded 增量 0；② `now > last_decay_at` → 允许，累计 = now−last；③ `now < last_decay_at` → 拒绝（`confirm_refused_clock_behind`），保护字段/last/discarded/facet/revision/updated_at 全不变；④ 回拨后纠正到 `now ≥ last_decay_at` → 可重新确认成功；⑤ 连续重复确认 → 仅第一次生效，第二次 no-op，discarded 不重复累计；⑥ 自动解除路径（路径 1）→ `anomaly_discarded_ms` 不变。**并发边界**：⑦ 两个确认请求并发 → 最多一个 changes()==1 成功，另一个 0 行 → no-op；⑧ 确认解除与 pre 状态写入并发 → 两方提交结果都保留、无丢失；⑨ 确认解除与 post 写入并发 → 不覆盖最新 facet/revision；⑩ 状态写入先完成 → 确认解除 CAS 0 行 → 重读最新状态后按新 revision/新 last 重判；⑪ 确认解除先完成 → 后续状态写基于解除后的 `last_decay_at/time_anomaly`；⑫ CAS 0 行 → 不报成功；⑬ 重试耗尽 → 返回 `confirm_failed_conflict` 且无部分提交（不变量：`last_decay_at` 从不倒退、`anomaly_discarded_ms` 从不减少且 ≥0、无伪造 StateEvent、revision 不变、facet 不变）；⑭ 已自动解除后再确认 → 幂等 no-op、不改任何列；
| R1.3.2 增补（revision 不足以识别元数据变化 / 元数据条件 / 冲突重读重算） | ① 确认解除先提交、普通状态写后执行（rev 相同、anomaly/last 已变）→ 状态写 UPDATE **0 行**（`time_anomaly/last_decay_at` 条件不匹配）→ ROLLBACK→重读→重算→成功，确认解除结果保留；② 普通状态写先提交、确认解除后执行 → `revision/time_anomaly/last_decay_at` 不匹配 0 行 → 重读：已 normal → no-op；仍 protected 且 now≥last → 重算 delta 重试≤2；③ 两事务同读相同 revision、仅一方改元数据 → 另一方**不得**凭 revision 相同继续用旧数据（0 行）；④ 确认解除 ⨯ pre 写交错（两顺序）→ 不丢状态变化、无旧盖新；⑤ 确认解除 ⨯ post 写交错（两顺序）→ 同上；⑥ global 与 session 竞争 → 互不跨 scope 覆盖（session 条件另含 `session_id`）；⑦ 模拟写锁竞争/事务升级失败 → 整事务回滚、无部分提交（events/state/decision 一致）；⑧ 冲突后**完整重读重算**：断言不复用旧 span/旧衰减/旧 proposal（重算后 `decay_span_ms`/值改变）；⑨ 连续冲突重试耗尽 → 返回失败/放弃本轮、无部分提交、不误报成功；⑩ 元数据条件不匹配但 revision 相同 → UPDATE 必须失败（0 行）；⑪ revision 与元数据都变 → 正确识别冲突；⑫ 重复确认解除 → `anomaly_discarded_ms` 不重复累计。**总检查**：不用过期元数据完成写、不丢已提交变化、无旧盖新、无重复衰减/重复事件、无错误 revision、无部分提交、重试必须用最新状态重算；
| 数据迁移测试 | 0.6.0 备份（schema 35）→ 每阶段 schema；行数/完整性/旧角色可聊；旧角色原文保留；新表空；中断迁移（迁移中 kill）→ 旧库完好；备份导出导入往返；schema 版本断言；旧版本打开新 schema 的明确失败行为 |
| 故障测试 | 模型超时/空/非法结构→回复失败/降级（pre 保留、无 post、状态不变）；重复请求→幂等；状态提交失败→不影响回复、下轮重试（或放弃本轮变更 warning）；应用在互动中途退出→重开恢复（快照+事件一致，无半写）；DB 并发冲突→乐观锁重试/放弃；时间戳异常（回拨/跳跃/时区）→衰减正确且 last_decay_at 单调不减；可选上下文源不可用→该段空、不影响聊天与状态 |
| 降级 vs 阻止 | 阻止互动：仅「用户消息落库失败」（整轮中止）；其余全部降级继续：状态校验失败→放弃该 proposal 但回复照常；LLM 语义层失败→规则层兜底（origin=rule，必要时 status=fallback）；ContextBuilder 某源失败→该段空；状态事务失败→回复已出则记录 warning、下一轮再试；崩溃→现有 reply_turns 恢复策略 + 状态事务保证无半写 |
| 回归 | M1 基线 1045 / 7 既有失败不得新增；`prompt_engine_v2_enabled=false` 时私聊/群聊逐字节不变（双引擎对照测试）；新段只在 V2 注册表，Legacy 文本不动；Golden Snapshot 不改 |
| 兼容 | 备份恢复铁律测试（0.6.0 正式备份可恢复/可测试迁移）；`operators.emotion/intimacy` 旧字段读写不被破坏 |

（以上为规划；本轮未运行任何测试。）

## 16. 后续开发里程碑（M2-A ~ M2-F）

> 依赖：M2-A 与 M2-B 可并行开发但**迁移文件由集成阶段统一分配**（R1-06）；M2-C 依赖 A/B；M2-D 依赖 A/B/C；M2-E 依赖 A/C；M2-F 依赖 A/C/D/E，且**开 V2 前需完成 R1 收敛（报告消费者/更严格对照测试）+ 实机验证**。每阶段独立 commit、可 `git revert`、前向兼容（只加表）。

### M2-A：Character Definition

- 目标：结构化人格模型 + 旧人设兼容 + 版本管理 + 抽取草稿工具。
- 模块：`character_definitions` 表（`35.sqm`→schema 36）、`CharacterDefinitionRepository`、`CharacterDefinitionCodec`（JSON 解析/schema_version 升级/校验）、规则抽取器（有损草稿，仅 `source='extracted'` 需确认）、`private_prompt_hash`/`group_prompt_hash` 追踪、回退规则（§4.4）。
- 前置：无（M1 已封存）。
- 代码区域：新增 `domain/persona/definition/*`、`sqldelight/.../db/CharacterDefinitions.sq`、`35.sqm`；不动 `PromptEngine`/`PromptModuleDefaults`；UI（Swift）另列。
- DB 影响：+1 表（`character_definitions`），schema 36；旧表不变。
- 测试：schema 迁移（0.6.0 夹具）、repo CRUD/版本/回滚/唯一 active、JSON 容错/schema_version 升级、抽取器、hash 过期提示、原文不被覆盖、解析失败回退。
- 验收：预置/自定义角色均可生成草稿并确认；无 active definition 行为与 0.6.0 等价（V2 下新段 skip=empty）；0.6.0 备份恢复测试通过；全量无新增失败。
- 回滚：`prompt_engine_v2_enabled=false` + 不调用抽取；`git revert`（表保留不影响旧路径）。
- 风险：抽取失真（仅草稿）；用户误以为覆盖原文（UI 文案 + 原文只读）。

### M2-B：State Persistence

- 目标：状态快照 + 事件表 + 同事务/幂等/乐观锁 + init 事件 + 两阶段（pre/post）幂等键 + decision 关联列（为空）。
- 模块：`character_state`、`character_state_events`（`36.sqm`→schema 37）、`StateRepository`、`StateUpdater`（事务实现）、`StateEvent` 模型。
- 前置：无（可并行 A，但 migration 编号由集成阶段定）。
- 代码区域：`domain/persona/state/*`、`sqldelight/.../CharacterState.sq`、`36.sqm`、`DatabaseMigrationTest`/schema 断言。
- DB 影响：+2 表 + 索引；schema 37。
- 测试：同事务一致性/回滚、幂等 dedupe、revision 并发、事件回放（含 init 必有）、两阶段 key 区分、迁移/恢复、空/边界值。
- 验收：无模型调用即可驱动 StateUpdater；并发/幂等/回滚测试全绿；0.6.0 备份迁移通过。
- 回滚：新表无旧依赖；降级用备份。
- 风险：事件增长（保留策略在 C/D 定）；绕过 repo 直接写表（封装）。

### M2-C：Character Runtime

- 目标：状态读取（读时纯计算衰减，不写回）、写入物化衰减、合法 kind 规则、作用域（全局/会话）、会话表（**首版必建**）、初始化/重置/删除级联、临时群只写会话级、与 operators.emotion 兼容。
- 模块：`CharacterRuntime`（loadState/applyProposals/decay/reset）、`character_session_state`（`37.sqm`→schema 38）+ repo、情绪表/半衰期参数（可配置）、StateUpdater 扩展（写时物化 + session 行同事务）、群聊按角色独立事务策略实现。
- 前置：M2-B。
- 代码区域：`domain/persona/runtime/*`、`sqldelight/.../CharacterSessionState.sq`、`37.sqm`、repo 使用、可选 A7 对账任务。
- DB 影响：+1 表（会话级）+ schema 38。
- 测试：衰减（公式/回拨/cap 不存在/不衰减项/读不写库）、clamp/步长、并发/幂等、多会话共享、临时群隔离、会话级联删除、reset/删除角色、旧字段兼容。
- **M2-C 强制验证门槛（R1.3.2，逐项实测、不通过不得继续依赖本并发设计）**：① 实际 SQLDelight 驱动（iOS `NativeSqliteDriver` / Android `AndroidSqliteDriver` / 测试 JVM 内存驱动）的事务隔离与写锁行为；② `db.transaction { }` 是否满足 §6.2 设计要求；③ 是否需要更明确的 SQLite 写事务启动方式（如显式 `BEGIN IMMEDIATE`）；④ 写锁竞争/事务升级失败（SQLITE_BUSY 等）时的真实错误行为与重试策略；⑤ 两个独立写入任务并发操作同一角色状态（global/session 两种 scope）时的实际表现；⑥ 元数据条件 UPDATE 是否真正阻止旧数据覆盖（确认解除 ⨯ 状态写两个交错顺序）；⑦ 回滚→重读→重算→重试链路完整生效（含重试耗尽路径）。**验证失败 → 先修事务实现/写入策略，再继续；不得把待验证事项写成已通过。**
- 验收：连续互动状态合理；重启一致；无后台定时依赖；临时群不污染全局；不碰 Legacy prompt。
- 回滚：未接 Prompt/Behavior 前无用户可见变化；功能 flag 可关。
- 风险：参数需调（配置化 + 测试）；会话表行数（小）。

### M2-D：Behavior Engine

- 目标：规则层 + 可选 LLM 语义信号 + 合并 → `BehaviorDecision`（含 pre/post proposal、phase 标注）+ 生命周期状态持久化 + 与事件 decision_id 关联 + 一致性校验/降级。
- 模块：`BehaviorEngine`、`BehaviorRules`（边界/一致性）、`BehaviorDecision`/`BehaviorSignal`/`StateChangeProposal`、LLM 信号 prompt（小 JSON）+ 宽容解析、`behavior_decisions` 表（`38.sqm`→schema 39）+ repo、状态机更新 status（applied/partially_applied/rejected/fallback）。
- 前置：A/B/C。
- 代码区域：`domain/persona/behavior/*`、`sqldelight/.../BehaviorDecisions.sq`、`38.sqm`、provider 封装（不碰 M1 PromptEngine）。
- DB 影响：+1 表（可选但推荐；若不做则取消 38.sqm，schema 止 38）。
- 测试：规则边界（辱骂/威胁 vs 玩笑/反讽的规则下限）、一致性、LLM 容错/超时→降级（origin=rule，fallback）、proposal 被拒路径（relationship_change→unsupported_kind）、pre/post 区分（哪些必须等回复落库）、scope(private/group/director/auto)、decision 生命周期迁移、决策与事件可互查。
- 验收：决策不直接写 DB；LLM 不可用时规则层独立工作；不改变 Legacy（未接 Prompt 前）；回放/追溯链可查。
- 回滚：关闭 LLM 层 flag；未接 Prompt 零可见变化。
- 风险：模型信号不稳（规则优先/置信度门限）；讨好倾向（规则保底 + canon 约束）。

### M2-E：Context Integration

- 目标：`PersonaContextBuilder`（buildPrivate/buildGroup，读 definition/state/decision/impressions/relationships/Memory/Knowledge/PLF 并渲染段文本）；补 `GroupContextSource` 真实实现（替换 `EmptyGroupContextSource`）；impressions 接入（`impression.context`）与 `stableImpression` 收敛决策；回退/去重规则实现（§4.4）。
- 前置：A/C（D 可选；无 D 则 behavior 段空）。
- 代码区域：`domain/persona/context/*`、`appleMain` 的 `GroupChatBridge`/`PrivatePromptWiring` 适配注入、`GroupContextSource` 实现；不改 M1 Engine。
- DB 影响：无新表（读既有表）。
- 测试：Builder golden（全量/部分/回退原文）、数据源失败隔离、私聊/群聊 scope 隔离、长度预算与上限、impressions 过滤（active/frozen/rejected）、不重复注入（计数与位置对照：增强型比较，逐条比实际消息内容与位置）、群聊真实 context source 集成、`GroupPromptEngineDualTest.richContextInjectedEquallyByBothEngines` 强化版。
- 验收：Builder 输出可直接填入 `PromptAssemblyContext.values`；Legacy 不受影响（仅 V2 用）；群聊上下文可产出；0.6.0 备份迁移不受影响。
- 回滚：未接 Prompt 前零影响；接入仅 V2 flag 下。
- 风险：注入过多/重复/超长（预算 + golden + 对照测试）。

### M2-F：Prompt Integration

- 目标：V2 路径接入 Persona Segment：`PrivatePromptSegments.SPECS` / `GroupPromptSegments.SPECS` 增 `persona.traits/values/canon`、`behavior.decision`、`state.emotion`、`state.energy`、`impression.context`，启用 `relationship.context`；两个 Assembler 的 V2 分支调用 `PersonaContextBuilder` 填 values；Legacy 原样；报告仍生成；开 V2 前完成 R1 收敛（报告消费者 + 群聊回合状态解析一致性）+ 实机/备份验证；开关仍默认 false，需用户授权后才开。
- 前置：E（+A/B/C/D）。
- 代码区域：`PrivatePromptSegments.kt`/`GroupPromptSegments.kt`（+specs）、`PrivatePromptAssembler.kt`/`GroupPromptAssembler.kt`（V2 values map 加 Builder 输出）；不改 Legacy 分支；测试扩展（DualTest/golden）。
- DB 影响：无（无新表）。
- 测试：双引擎对照（新段只影响 V2）；`prompt_engine_v2_enabled=false` 逐字节回退；required 保护（persona.* 可 required；state/behavior/impression 可选）；预算/截断；报告 hash/无泄漏；两套注册表过滤；重复注入检查（identity vs traits/values/canon）；Prompt 长度对比；群聊多成员注入策略（M2-F 决定）。
- 验收：V2（测试环境）下 persona/state/decision/impression 段入 system 且不冲突；关开关 = Legacy 逐字节；M1 1045/7 基线不变；实机/备份验证计划执行。
- 回滚：开关 = 唯一总闸；新段 specs 单独 revert。
- 风险：Prompt 变长/风格漂移（golden + 逐场景验收标准先写）；与 identity 原文重复（§4.4 规则）。

## 17. 风险清单与未决问题

### 17.1 风险

| 级别 | 风险 | 缓解 |
|---|---|---|
| 中 | 模型语义信号不稳定（0.7.x 教训） | 规则边界优先；LLM 只做信号 + 置信度门限；proposal 过 StateUpdater；降级不影响回复 |
| 中 | 人格结构化抽取信息丢失/失真（自由文本非无损） | 原文永保留；草稿需确认；unstructured_notes；回退原文模式（§4.4） |
| 中 | 两阶段边界写错（把 post 变化提前到 pre） | 明确规则（§3.2/§5.3-A）：pre 只依赖已落库用户输入；post 必须等回复落库；测试覆盖模型失败/解析失败 |
| 中 | 状态事件/快照不一致（事件成功但快照失败） | 同事务 + 幂等 dedupe + revision 乐观锁 + 回滚测试 + 迁移/恢复测试 |
| 中 | Prompt 变长/重复注入/风格漂移 | Builder 段上限（traits/values/canon ≤300–400 字）+ identity/结构化去重规则 + golden + 双引擎对照测试 |
| 中 | 群聊多成员状态段塞爆 Prompt | 每成员短块或仅主响应成员（M2-F 决定）+ 预算 |
| 中 | Schema 升级影响 0.6.0 备份恢复 | 仅加表；每步迁移测试 + 备份恢复测试（0.6.0 夹具副本）；不破坏旧表 |
| 中 | 群聊 `EmptyGroupContextSource`（既有缺口） | M2-E 补真实实现；不补则群聊上下文仍空（已知限制） |
| 低 | iOS 后台执行不确定 | 不做依赖定时任务的状态；读时纯计算衰减 |
| 低 | 并发多会话写同一角色 | revision 乐观锁 + 冲突重试上限 + 放弃该角色本轮变更（不影响回复） |
| 低 | 临时群污染角色长期状态 | 临时群只写 `character_session_state` + scope=session 事件，不写全局 `character_state` |
| 低 | 设备时间前跳/误调未来导致过度衰减 | R1.2-01：`elapsed>30d` → 保护态冻结（累计物化 0），非时间 delta 照常；`now−anchor≤72h` 解除；normal 态保留单次 24h 上限 + remainder 不丢；日志 `time_anomaly_entered/exit`（R1.1 的「单次有界」不构成累计有界，已由 R1.2-01 替代） |
| 中 | 真实离线 >30 天被当异常 → 时间衰减冻结；且 R1.2 自动解除路径永不触发（永久冻结） | R1.3-01 新增**用户确认解除**（路径 2）+ 自动解除仅在时钟回锚点 ±72h（路径 1）；确认前展示将丢弃跨度；信息损失记入 `anomaly_discarded_ms`；不引入网络时间 |
| 中 | 设备时间仍被回拨（`now < last_decay_at`）时用户点确认 → 若直接清保护会把基准倒退、掩盖时间未纠正 | R1.3.1：`now < last_decay_at` **拒绝确认**（保持 protected、不改任何字段、提示先纠正系统时间）；禁止 `max(old,now)` 取大后清保护；`last_decay_at` 单调不减；`anomaly_discarded_ms` 只加非负跨度 |
| 中 | 确认解除（不推进 revision）与状态写入并发互相覆盖；**只靠 revision CAS 无法发现元数据变化**（R1.3.1 论证不足，R1.3.2 已撤销该结论） | 两层保障：SQLite 写事务（仅降低窗口，不单独作证明）+ **元数据条件 UPDATE**（状态写条件含其依赖的 `time_anomaly/last_decay_at`（保护态再加 `anomaly_anchor_at`））+ 冲突 0 行 ROLLBACK → 完整重读重算 → 重试 ≤2 + 幂等；驱动隔离级别列为 M2-C 强制实测门槛 |
| 中 | 用户误点确认 → 真实离线跨度未被补扣（信息损失） | 确认只重置时间基准（`last_decay_at=now`）+ 记录 `anomaly_discarded_ms`，**不改 facet、不删数据、不写事件**；UI 二次确认并显示将丢弃跨度；损失可诊断不可逆（已如实声明信任假设） |
| 低 | 同 revision 多事件被逐事件重复衰减 | R1.2-02 revision 级回放：每 rev 只 decay 一次；`decay_span_ms` 同 rev 必须同值（不同即 `replay_decay_span_mismatch`）；同 rev 同 facet 写前合并 + 回放 `replay_duplicate_facet` 拒绝 |
| 低 | 事件回放与快照失配（before 与重建不一致） | 回放每步校验 before 相等，不匹配 → 停止 + `replay_before_mismatch` 告警，不自动覆盖；`decay_span_ms` 列使 span 确定可重放；对账（§6.4） |
| 低 | 事件表增长 | 按 (character_id, created_at) / (session_id, created_at) 索引；保留/清理策略在 M2-C/D 定（先不删） |
| 低 | 读时衰减与回放/对账不一致误解 | 规则写明：回放 baseline + `last_decay_at→now` 衰减 = 当前快照（§6.4）；A7 对账可选 |

### 17.2 未决问题（待确认）

1. `impressions` 与旧 `stableImpression`（L3 top3）的收敛策略：`impression.context` 只读 impressions 有效集，还是两者并存去重？【待确认】
2. 群聊多成员：每活跃成员都注入 `state.emotion/behavior.decision` 段，还是只注入主响应成员/合并成一块？【待确认，M2-F】
3. 情绪类型集合与 halfLife 参数最终取值（候选 10 类 + 表：anger 2h/curiosity 1h/joy 4h/sadness 8h/…；energy 8h 回归 0.8；battery 2h 回归 0.85；tension 30min）【待确认，M2-C 可配置】
4. `behavior_decisions` 保留期（候选 30 天 + A7 清理）【待确认，M2-D】
5. `operators.emotion` 是否由 Runtime 回写最新 label，还是仅保留只读兼容【待确认，M2-C】
6. 人格抽取是否允许调用 LLM 辅助（成本/隐私：原文外发）——默认规则抽取，可选 LLM【待确认】
7. `relationships` 是否未来增加 trust 轴（新增列/新表）【待确认，M2 之后】
8. M1 审计 P2 项在 M2 前的处理顺序：建议至少 M2-F 开 V2 前完成「报告消费者 + 群聊回合状态解析一致性 + 严格对照测试」【待确认】
9. 群聊多成员事务是否永远按角色独立（当前决定），若未来出现"群体事件需全员原子"（如集体重置）再评估【待确认，暂不需】
10. `MAX_DECAY_STEP_MS` 具体取值（候选 24h，可配置）【待确认，M2-C 定稿】
11. 回放不一致时是否需要自动修复工具（当前：只读对账 + 告警，不自动修复）【待确认】
12. `MAX_PLAUSIBLE_GAP_MS`（候选 30 天）、`ANOMALY_GAP_MS`（候选 72h）、`DECAY_STEP_MS`（候选 24h）最终取值与可配置 UI【待确认，M2-C】
13. ~~真实离线 >30 天被冻结后的用户解除入口~~ → **R1.3-01 已定**：用户确认解除（路径 2，设置/横幅入口「恢复时间流逝」+ 二次确认显示将丢弃跨度）；UI 具体位置/文案与是否提供 A7 诊断页【待确认】
14. 同一 revision 同 facet 的合并在 StateUpdater 层实现（首版）；未来是否需要把 facet 集提到列以建 DB 唯一索引（不必要，默认不做）【待确认/默认不做】
15. 用户确认解除时是否应额外提供「尝试按估算衰减」选项（当前：不提供、丢弃不补扣，`anomaly_discarded_ms` 只作审计/未来人工参考）【待确认】
16. `anomaly_discarded_ms` 是否需要在 UI 中展示（如「已忽略 40 天不可信时间」）【待确认】
17. 是否在确认解除的 UI 上也显示自动解除路径提示（「设备时间已恢复正常时系统会自动解除」）【待确认】
18. SQLDelight 驱动的具体隔离级别/是否显式使用 `BEGIN IMMEDIATE`/`PRAGMA busy_timeout` 配置（当前沿用 `db.transaction {}` 惯例）→ 列为 **M2-C 强制验证门槛**（§16，7 项，需实测证据，不通过则先修事务实现）【待确认，实现阶段验证】
19. 是否需要在 M2-B 的 StateRepository 就加「元数据条件」参数（当前设计：写事务构造的条件 UPDATE 自带 `revision + 元数据` 条件；接口签名细节 M2-B 定）【待确认】

（已解决：旧稿「character_session_state 是否首版建表」→ R1-03 决定**首版必建**（`37.sqm`），不再是候选；「衰减是否读时写回」→ R1-02 决定**不写回**；「migration 编号冲突」→ R1-06 定案。）

## 18. 最终架构决策摘要

- **六层架构（不变，细节按 R1 修订）**：Character Definition（双轨；`private_prompt_hash`/`group_prompt_hash`）→ Character Runtime（全局 `character_state` + 会话 `character_session_state`（首版必建）；**读时纯计算衰减、不写回**；写时物化衰减）→ State Persistence（快照+事件 同事务；init 事件必有；`dedupe_key = scope|char|session|turn|phase|kind`；before/after=变化面 delta；`decision_id` 关联；revision 每次真实写 +1）→ Behavior Engine（规则边界 + 可选 LLM 信号 + 生命周期 proposed/applied/partially_applied/rejected/fallback；只提议）→ PersonaContextBuilder（共享核心 + buildPrivate/buildGroup；§4.4 回退/去重）→ M1 Prompt Engine（**不修改**；新段在 M2-F 加入 V2 注册表）。
- **两阶段互动生命周期（R1-01）**：A 阶段 pre（用户消息已落库后，仅「已确认的用户输入影响」写入 `phase='pre'` 事件，事务提交后才构建上下文/调模型）；B 阶段 post（模型回复 → 解析 → 回复与 turn 落库成功 → 依赖回复结果的后续变化写 `phase='post'`）。模型/解析失败：pre 保留、不产生 post；不提前假定回复结果；同一 turn 两阶段用不同 phase 幂等键；事件与 decision 双向可查。
- **衰减（R1-02）**：读取时纯内存计算（不改库/revision/last_decay_at）；下次真实写入时物化并推进 `last_decay_at=max(old,now)`；情绪 `I0·0.5^(t/h)`（<0.05 剪除）；Energy 回归 0.8（h=8h）；Battery 回归 0.85（h=2h）；tension 向 0（h=30min）；`elapsed=max(0,now-last)`；时间回拨不回退 last、不重复衰减；**取消 72h cap**（不丢失剩余衰减）；UTC millis；clamp [0,1]。
- **作用域（R1-03）**：全局（emotion/energy/social_battery）在 `character_state`；会话（tension/temp_emotion）在 `character_session_state`（`37.sqm`，惰性创建、随会话级联删除）；临时群只写会话级、不写全局；私聊/群聊共享全局状态；群聊多角色**按角色独立事务**（不整轮原子）。
- **Relationship（R1-07）**：角色→用户 = `operators.userRelation/intimacy`（首版 Runtime 只读）；角色→角色 = `relationships`（operatorId 主体 → relatedOperatorId 客体，单向）；会话张力 = `character_session_state.tension`；不改 relationships 结构；`relationship_change` proposal 被 StateUpdater 拒绝（unsupported_kind）。
- **DB/外键（R1-05）**：5 张新表（definitions / state / events / session_state / behavior_decisions），全部**逻辑外键**（SQLite 支持 FK 但本项目未 PRAGMA 开启、未声明 → 沿用惯例，Repository/事务保证完整性；不使用 ON DELETE CASCADE）；ER 图基数修正（每角色 0..n definitions）。
- **Migration（R1-06）**：M2-A `35.sqm`→36；M2-B `36.sqm`→37；M2-C `37.sqm`→38；M2-D `38.sqm`→39；一文件一职责、编号连续、并行不各建迁移（集成阶段统一管理）；本轮未建任何 migration。
- **8 项决策（§12）**：D1 混合作用域（含会话表）｜D2 读取时纯计算+写时物化｜D3 快照+事件（两阶段两事务、单角色）｜D4 混合行为决策｜D5 双轨人格｜D6 共享核心+业务适配｜D7 本地规则校验后更新｜D8 普通字符串+分层适配（不改 Engine、不加 typedValues/placement）。
- **路线**：M2-A → M2-B → M2-C → M2-D → M2-E → M2-F（开 V2 前 R1 收敛 + 实机/备份验证）。
- **未决问题**：§17.2（9 项，均标「待确认」）。
- **异常时间前进（R1.1-01，方案 B）**：单次写入物化跨度上限 `MAX_DECAY_STEP=24h`；`last_decay_at` 只推进已物化 span、**remainder 永不丢失**（指数衰减分段等价 → 真实离线数周正确）；离线性时钟误调/前跳损失 ≤24h、纠正后不再错用 remainder；读按全量 elapsed 内存计算；时间回拨 elapsed=0 且 last 不回退；不引入网络时间/后台任务。
- **StateEvent delta 格式（R1.1-02）**：`before_json/after_json` = **facet 局部值对象**（key ∈ emotion/energy/social_battery/tension/temp_emotion，facet 内整体替换；非完整快照）；多 facet 同事件按 kind 白名单（新增 `energy_and_battery_change`）；同 turn/phase/kind 合并一条；排序 `(snapshot_rev, id)`；`init.after_json` = 该 scope 全 facet 起点；新增 `decay_span_ms` 列（该事务物化跨度）→ 回放 `decay(state, decay_span_ms)` → 校验 before 相等 → 应用 after；不匹配 → 停止 + `replay_before_mismatch` 告警（不自动覆盖）；最后 snapshot_rev == 行 revision；`decay(replay, elapsed) ≈ stored`（≤1e-6）。
- **事务边界（R1.1-03）**：单角色 × 单 scope × 单 phase = 一个 `transaction {}`：`INSERT events` + `UPDATE state/session(revision+1, last_decay_at+=span) WHERE revision=?` + `INSERT/UPDATE behavior_decisions(status, applied_event_ids, updated_at)` 同事务；任一失败 ROLLBACK 全不生效；`WHERE revision` 0 行 → 重读重算重试 ≤2（冲突后放弃本轮、decision 独立小事务标 rejected）；pre tx 提交成功即永久保留（模型/解析失败不回滚）；post tx 失败仅回滚 post（pre 不受影响）；dedupe 命中/UNIQUE 冲突 → 幂等成功；群聊按角色独立事务。
- **异常时间累计保护（R1.2-01，方案 D）**：三态 normal / protected / recovered；`elapsed > MAX_PLAUSIBLE_GAP(30d)` → 进入保护（`time_anomaly=1`，`anomaly_anchor_at=last_decay_at`，`anomaly_detected_at=now`）：**冻结时间衰减**（`effective_elapsed=0`，`decay_span_ms=0`，`last_decay_at` 不推进 → **累计物化 0**），非时间 delta 照常提交；`now − anomaly_anchor_at ≤ ANOMALY_GAP(72h)` → 解除（清三态列）按 normal 继续；信任假设与权衡：真实离线 >30 天会被冻结（remainder 不丢、不自动应用，人工入口【待确认】）；保留单次 24h 上限；不引入网络时间/后台任务；日志 `time_anomaly_entered/exit` 不写 state_events。新增两表字段：`time_anomaly` / `anomaly_anchor_at` / `anomaly_detected_at`（未来 migration，本轮不建）。
- **revision 级回放（R1.2-02，替代 R1.1 逐事件 decay）**：`decay_span_ms` 属于 revision（同 `snapshot_rev` 所有事件同值）；回放按 `snapshot_rev` 分组、**每 revision 只 decay 一次**（先 decay 再逐事件按 id 校验 before / 应用 after）；同 rev 校验 `decay_span_ms` 同值、facet 白名单、同 facet 唯一（违例 `replay_duplicate_facet`）；rev 必须连续（`replay_revision_gap`）；`last_rev == 行 revision`；`current = decay(baseline, effective_elapsed)`（`time_anomaly=1` 时 effective_elapsed=0），误差 ≤1e-6；任何失败 → 返回 `ReplayError` 停止 + 告警，**不自动覆盖快照**；同 rev 同 facet 在写入端合并为单事件（before=事务开始值，after=最终值），应用层断言阻止重复。已提供示例 A（同 rev 两 facet）/ B（同 facet 不允许 + 合并写法）/ C（init→pre→post 三 rev 全量回放与对账数值）。
- **保护解除机制（R1.3-01，方案 C：自动 + 用户确认；不采纳 D 分阶段恢复）**：明确声明「无外部可信时间源时无法区分真实长离线/时钟前跳/纠正/保护持续/长期不启动/多次调整，也无法同时保证自动恢复与绝不错误衰减」；`time_anomaly` 两态（0=normal，1=protected/awaiting_confirmation，不引入 recovering）；**路径 1 自动解除**（仅写事务）：`now ≥ anomaly_anchor_at 且 now−anchor ≤ ANOMALY_GAP(72h)` → 清 3 列 + 按 normal 本次物化 `span=min(elapsed,24h)`（不补偿跳跃年份）；**路径 2 用户确认解除**（纯元数据小事务）：清 3 列 + `anomaly_discarded_ms += max(0, now−last_decay_at)` + `last_decay_at=now`（新基准），**不物化、不改 facet、不写 StateEvent、不推进 revision、不改 updated_at**；幂等 `WHERE time_anomaly=1`（重复确认 no-op）、冲突 ROLLBACK 重试；UI 二次确认并展示将丢弃跨度；**旧 R1.2 规则「唯一解除 = now−anchor≤72h」已被 R1.3 替代**；信息损失如实记录（真实离线 40 天经确认后不补扣，`anomaly_discarded_ms=40d`）；新增字段 `anomaly_discarded_ms`（两表）；新增 §13 图 7 状态转换图与 6 个场景示例。
- **确认解除边界与并发（R1.3.1）**：`last_decay_at` 单调不减——**`now < last_decay_at` 时拒绝确认解除**（保持 protected，字段全不变，提示先纠正系统时间；禁止 `max(old,now)` 取大后清保护；`anomaly_discarded_ms` 只累计实际放弃的非负跨度 `now−last_decay_at`，绝不出现负数）；确认解除走 SQLDelight 写事务 `db.transaction {}`（现状无裸 `BEGIN IMMEDIATE`，不引入新 API）：先读后校验（存在 / `revision==expected` / `time_anomaly==1` / `now ≥ last_decay_at`）→ 条件 UPDATE `WHERE character_id=? AND revision=? AND time_anomaly=1 AND last_decay_at=?` → 检查 `changes()`：1 行成功、0 行 ROLLBACK 重读（已 normal → 幂等 no-op；仍 protected 且时间条件成立 → 重试 ≤2；耗尽 → `confirm_failed_conflict`、无部分提交）；不推进 revision/不写 StateEvent/不改 facet/不改 updated_at 但**仍需事务保护**（与状态写共用 CAS 串行点，互不覆盖）；§15 新增 14 条时间/并发边界用例（R1.3.1 增补行）；§13 图 7 增补「now<last 拒绝」与「路径2 CAS」转换标注；§17 新增 2 条风险 + 2 条未决（17 UI 提示、18 驱动隔离级别实现阶段验证）。
- **并发安全论证修正（R1.3.2）**：**撤销「确认解除与状态写共享 revision CAS 串行点即安全」**（确认解除不推进 revision，状态写仅 `WHERE revision` 无法发现 `time_anomaly/last_decay_at` 已变）→ **两层保障**：第一层 SQLite 写事务（项目用 SQLDelight `db.transaction {}`，隔离/锁行为未验证 → M2-C 强制实测门槛，不作为安全性证明）；第二层 **元数据条件 UPDATE**（状态写条件 = `revision` + 本次计算依赖元数据：normal `time_anomaly/last_decay_at`；protected 再加 `anomaly_anchor_at`；进入保护/路径 1/路径 2 各有对应条件；确认解除保持 `revision/time_anomaly=1/last_decay_at`）；冲突（任一条件 0 行）→ **ROLLBACK → 完整重读（revision+元数据+facet）→ 完整重算（span/delta/proposal/进出保护）→ 重试 ≤2**（禁止只重复旧 UPDATE / 复用旧衰减）；确认解除**不推进 revision 是有意选择**（推进将破坏 `revision == snapshot_rev` 回放不变量；独立方案已评估放弃）；新增「操作矩阵」（init / normal 写 / protected 写 / 进入保护 / 路径 1 / 路径 2 / reset / 衰减物化 / 元数据写）；§15 新增 12 条并发用例（R1.3.2 增补行）；§16 M2-C 新增 7 项强制验证门槛；§17 新增中风险行 + 未决 19；图 6 的 UPDATE 条件与注已同步。
- **只读遵守**：本轮（R1.3.2）仅修改本设计文档，未改任何代码/测试/migration/DB/备份/README/M1 文档/Git 历史；未运行构建/测试/迁移；未 commit/push；未开始 M2-A。

---

## 19. M2-B 实施裁决与语义澄清（R1.4；M2-B-Fix-01 同步）

> 本节是 M2-B（Character Runtime & State Persistence 基础设施）实施后对设计文本的裁决与澄清，不推翻 R1~R1.3.2 的任何冻结决策；仅把此前未定义或存在张力的点定案，并与实现（`shared/src/commonMain/kotlin/.../domain/persona/state/*`）对齐。标注：【事实】= 已实现并有测试；【裁决】= 本次定案；【暂定】= 实现取值，后续可配置化。

### 19.1 Decision-01：首次写入自动 Bootstrap【裁决】

- 依据：§5.4「初始化」。快照行不存在时：
  - **读**（`readGlobal` / `readSession`）：返回默认内存状态（global：`emotion=[]`、`energy=0.8`、`social_battery=0.8`；session：`tension=0`、`temp_emotion=[]`；`revision=0`、`last_decay_at=now`、`updated_at=now`、`time_anomaly=0`），**不写数据库**【事实】。
  - **首次写**（pre/post/reset 的 `applyGlobal` / `applySession`）：在**同一事务**内依次：① 条件 INSERT 默认快照行（`revision=1`、`last_decay_at=now`）+ 写 `kind='init'`（`phase='system'`、`source='system'`、`before_json='{}'`、`after_json`=该 scope 全部 facet 默认值、`snapshot_rev=1`、`decay_span_ms=0`、`dedupe_key=NULL`）；② 计算并应用本次请求（`revision=2`，写本次事件，`snapshot_rev=2`）；③ 整体提交，任何失败整体回滚【事实】。
  - **无效首次写**（kind 非法 / delta 超步长 / facet 冲突 / 空请求等）：整个事务回滚，**不留 init 行与 init 事件**，返回 `InvalidRequest`（内部以 `StateBootstrapInvalidException` 触发回滚）【事实】。
  - **首次 reset**：先产生 `rev1 init`，再产生独立的 `rev2 reset`（`phase='system'`、`source='manual'`、`dedupe_key=NULL`）【事实】。
  - 显式 `initialize` / `initializeSession` 保留：主动初始化（rev1 + init 事件），重复调用幂等返回 `AlreadyInitialized`；显式初始化后再写走普通路径（`bootstrapped=false`）【事实】。
- 本裁决取代此前「未初始化写入返回 NotInitialized」的 M2-B-01 临时行为；结果类型中 `NotInitialized` 变体保留但当前不可达。

### 19.2 Decision-02：情绪 Delta 与 max(old,new) 的分层【裁决】

- 设计 §5.1 的「同类事件 → `intensity = max(old, new)` 并刷新 `startedAt`」是 **Behavior Engine（M2-D）的提案合并语义**（行为层给出绝对新值提案，合并时取大者）。
- **StateRepository（M2-B）执行的是经过校验的 delta 请求**：`emotion_change` 的 `EmotionDelta(type, delta)`；`intensity' = clamp(old + delta)`；`|delta| ≤ 0.35`/事件；结果 `< 0.05` 剪除；最多 4 条（按强度降序、tie 按 `type` 升序，确定性）。**delta 与 max(old,new) 不等价，也不得混为一谈**：delta 允许一次事件降低旧强度（负向抵消），max(old,new) 不会；旧值高于提案时 max 保留旧值，delta 会继续叠加。
- 分层约定：**Behavior Engine 层**负责把 LLM/规则提案合并为符合 max(old,new)（或规则表允许的抵消/覆盖）的 after 值，再换算成 Repository 能接受的 delta 请求（或经裁决后扩展「设为绝对值」的请求类型）；M2-B 不实现该合并。
- 补充说明（同层规则【事实】）：同一 type 再次变更会刷新 `startedAt=now`（含负向 delta；`startedAt` 仅元数据，不参与衰减计算）；`cause`/`source`/`confidence` 在 delta 提供时更新、省略时沿用旧值（confidence 可空）；同 kind 多次请求在一个 apply 内合并为一条事件、合并后统一校验 ±0.35（因此两个各 0.2 的同 kind 请求合并为 0.4 会被拒绝）；读取视图与回放 current 的衰减同样剪除 `<0.05` 条目。

#### M2-B 实现参数表（【事实】= 实现常量；【暂定】= 取自设计候选区间，M2-C 可配置化）

| 参数 | 取值 | 状态 |
|---|---|---|
| 单次物化跨度上限 `DECAY_STEP_MS` | 24h | 设计定案【事实】 |
| 保护阈值 `MAX_PLAUSIBLE_GAP_MS` | 30d | 设计定案【事实】 |
| 自动解除窗口 `ANOMALY_GAP_MS` | 72h（`now ≥ anchor` 且 `now−anchor ≤ 72h`，仅写事务） | 设计定案【事实】 |
| 情绪剪除阈值 | 0.05 | 设计定案【事实】 |
| 情绪条数上限 / 淘汰 | 4 条；超限保留强度前 4（tie 按 type 升序） | 上限设计定案【事实】；淘汰规则为 M2-B 实现选择【暂定】 |
| 单事件单 facet 步长上限 | ±0.35 | 设计定案【事实】 |
| energy 回归基准 / 半衰期 | 0.8 / 8h | 设计定案【事实】 |
| social_battery 回归基准 / 半衰期 | 0.85 / 2h | 设计定案【事实】 |
| tension 半衰期 | 30min | 设计定案【事实】 |
| temp_emotion 半衰期 | 30min（设计候选 15–30min） | 【暂定】 |
| 情绪半衰期（逐类型） | joy 4h、sadness 8h、anger 2h、anxiety 6h、curiosity 1h、embarrassment 4h、frustration 4h、calm 6h、loneliness 6h、excitement 4h | 设计候选值【事实】 |
| 未列出情绪默认半衰期 | 6h（设计候选 4–6h） | 【暂定】 |
| 初始值 / reset 默认值 | global：`emotion=[]`、`energy=0.8`、`social_battery=0.8`；session：`tension=0`、`temp_emotion=[]` | 设计定案【事实】 |

### 19.3 Decision-03：Replay 的 baseline 与 current 对账口径【裁决】

- **数据库快照保存的是 `last_decay_at` 时刻的物化 baseline**（写事务：`decay(span)` 后应用 delta 落库，`last_decay_at += span`；remainder 留待后续写，§6.3）。
- **Replay 先重建 baseline**（每 revision 一次 decay，逐事件校验 before/应用 after），**并与数据库快照 facets 逐项对账**（容差 1e-6；不等 → `replay_snapshot_mismatch`）。
- **current** = 对 baseline 应用读取时 `effective_elapsed`（`time_anomaly=1 → 0`，否则 `max(0, now − last_decay_at)`，**全量、无 24h 上限**）得到的内存当前值；`readGlobal` / `readSession` 读视图与 `current` 采用同一口径。
- **不要求 `now > last_decay_at` 时 `current` 等于数据库 stored row values**（§6.4 B 第 3 步中「assert |current − stored| ≤ 1e-6」的旧写法在此澄清为「baseline vs stored」；原写法只在 `now == last_decay_at` 或 remainder==0 时成立，与 §6.3 存储模型存在张力）。
- 读操作不改库、不改 revision、不推进 `last_decay_at`；30d 保护转换与 72h 自动解除只发生在写事务；读视图仅在 `normal && elapsed > 30d` 时返回诊断字段 `wouldEnterProtection=true`，不影响计算结果。

### 19.4 Decision-04：dedupe_key NULL 语义【裁决】

- `init` 与 `reset` 属于 system 事件：`dedupe_key` 恒为 NULL（不参与 turn 去重；`reset` 的 `turn_id`/`decision_id` 写空串、`phase='system'`、`source='manual'`）。
- 普通 `pre`/`post` 事件：设计原则要求有效 `turnId`（`dedupe_key = <scope>|<characterId>|<sessionId>|<turnId>|<phase>|<kind>`）。**实际调用点审计结论（M2-B 结束时）**：StateRepository 目前尚未接入任何生产调用链（仅测试使用），不存在已确认的「合法无 turnId 的 pre/post 调用」；因此**本阶段不增加破坏性限制**（仍允许 `turnId=''` → dedupe_key NULL，不去重），待 M2-D 接入 Behavior Engine/两阶段生命周期时由真实调用方保证传入 turnId；届时若确认无合法无 turnId 场景，再在读入层强制校验。
- 幂等语义（M2-B-Fix-01 修正）：一次 apply 的多个 kind → ① 全部 dedupe_key 命中 → `AlreadyApplied`（幂等 no-op，返回已存在 eventId）；② 全部未命中 → 正常执行；③ **部分命中 → `PartialDuplicate(existingEventIds, missingKinds)`**（不写任何状态/事件、不推进 revision；不静默丢弃未命中事件；本阶段不实现部分补写）。并发下两事务写同 turn/phase/kind：后提交者条件 UPDATE 0 行 → 回滚重读重算 → 若此时命中 dedupe 则走 ①/③。

### 19.5 reset 事件回放规则（Fix-01 同步）

- `reset` 是正式事件，允许出现在 revision ≥ 2；`init` 只允许在 revision 1（且 rev1 必须恰为一个 init）。
- `reset` 必须独占其 revision；`before_json` / `after_json` 必须恰为该 scope 全部 facet（global：emotion/energy/social_battery；session：tension/temp_emotion）；`before` 与当前重建值一致后整体替换为 `after`（默认值）；之后的后续事件在重置后的状态上继续校验与回放。
- 回放错误码不变：reset 与其他事件同 rev / after 缺 facet → `replay_invalid_facets`；before 不符 → `replay_before_mismatch`；快照不符 → `replay_snapshot_mismatch`。

### 19.6 其它同步项（P3 记录）

- 索引：`character_state_events` 实现建了 `(character_id, created_at DESC)`、`(session_id, created_at DESC)`、`(character_id, snapshot_rev, id)`；§6.1 表中的单列 `created_at` 索引未建（写量小、非阻塞；后续按需补）。
- `event_id` 生成：`evt_` + 24 hex（`kotlin.random.Random.nextBytes(12)`），非 RFC 4122 UUID；唯一性由 `UNIQUE` 约束兜底；测试可注入 `eventIdGenerator`。
- CHECK 约束：`kind/scope/phase/time_anomaly` 值域由代码层白名单校验，DB 层未加 CHECK（与既有表一致，本阶段不改已冻结设计）。
- 事务/异常语义沿用 M2-A Final-Semantics：只重试可识别的行数冲突（`StateConflictException`）；不变量违背/取消/Error 原样抛出；其余 Throwable 保留 cause 返回 `DatabaseError`（不严格等于数据库故障）；`MAX_ATTEMPTS=2`（首次 + 最多 1 次重试）。
- 真实驱动隔离级别 / 锁升级 / SQLITE_BUSY-LOCKED / 多连接并发仍为 M2-C 强制验证门槛，未在本阶段宣称已通过。
