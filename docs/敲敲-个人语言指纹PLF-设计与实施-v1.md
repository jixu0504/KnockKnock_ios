# 敲敲 · 个人语言指纹系统（PLF）设计与实施 v1

> 依据：`/Users/jackchen/Downloads/PLF_个人语言指纹系统_开发任务书.md`
> 版本目标：0.6.x ｜ 2026-12-05
> 口径映射：任务书中的「用户」在本项目对应**角色（operator）**；「作者」= 该角色的语言画像所有者。
> 玩家（绳匠）的私聊发言只作为**上下文事实**，不进入角色画像（严格区分作者，任务书 §9）。

---

## Phase 1 · 现有代码审计（已完成）

| 模块 | 现状 | 与 PLF 的关系 |
|---|---|---|
| 记忆 V2 | `domain/memory/*`（MemoryItems/MemoryFacts/MemoryAnchors/MemoryRelations/MemoryBatches） | **复用检索**：`MemoryRecallEngine`/`UnifiedMemoryContext` 提供角色记忆与上下文；PLF 只读不改 |
| 印象系统 | `Impressions.sq`（layer/factKey/confidence/evidenceCount/status/history） | 置信度与「证据可追溯」已有现成范式，PLF 对齐其字段风格 |
| 提示词装配 | `PrivatePromptAssembler` / `GroupPromptAssembler` / `PromptTemplates.MOMENT`+`MomentsOperatorSupport` / `ProactiveMessageComposer` | PLF 的 4 个注入点 |
| 自动内容文风 | `prompt/AutoContentStyles.kt`（0.6.3 自然表达规则、长度档位、personaVoice 本机规则） | PLF 作为其**上位系统**：文风是「先验」，PLF 是「个人证据」 |
| 反馈入口 | `ChatEngine.regenerateAiMessage` / 撤回 / 消息编辑；设置页导入 | 负向/正向信号来源 |
| DB 迁移 | Sqldelight，`1.sqm … 33.sqm`（33→34）；fresh 走 `.sq` create | 新增表：`plf_*.sq` + `34.sqm`（34→35） |

**结论**：不做全量重构；PLF 作为独立包 `domain/plf/`，以「检索出的小块文本」注入既有 prompt，默认关闭、可在设置页开关与审计。

---

## Phase 2 · 数据结构与存储

### 2.1 表（schema 34 → 35）

```sql
-- 原始样本（仅用户有权提供 / 用户明确确认过的角色输出；AI 未确认输出禁止入库）
CREATE TABLE plf_samples (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  ownerId TEXT NOT NULL,            -- operatorId
  text TEXT NOT NULL,               -- 原始文本，标点/emoji/换行原样保留
  contextTags TEXT NOT NULL DEFAULT '',  -- daily_life,food,...
  provenance TEXT NOT NULL DEFAULT 'user_import', -- user_import|user_confirmed|persona_material
  confirmed INTEGER NOT NULL DEFAULT 1,
  createdAt INTEGER NOT NULL DEFAULT 0,
  deleted INTEGER NOT NULL DEFAULT 0
);

-- 画像特征（一条特征 = 一个可追溯结论）
CREATE TABLE plf_features (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  ownerId TEXT NOT NULL,
  featureKey TEXT NOT NULL,         -- 稳定键，如 lexical.particle.啊 / syntactic.short_ratio
  category TEXT NOT NULL,           -- lexical|syntactic|orthographic|pragmatic|emotional|discourse|negative
  name TEXT NOT NULL,               -- 人类可读名
  valueJson TEXT NOT NULL DEFAULT '{}',
  occurrenceCount INTEGER NOT NULL DEFAULT 0,
  sampleCount INTEGER NOT NULL DEFAULT 0,
  contexts TEXT NOT NULL DEFAULT '', -- CSV，可重叠
  origin TEXT NOT NULL DEFAULT 'observed', -- observed|inferred|explicit_user
  confidence REAL NOT NULL DEFAULT 0,
  status TEXT NOT NULL DEFAULT 'observed', -- observed|trend|stable|rejected
  firstSeenAt INTEGER NOT NULL DEFAULT 0,
  lastObservedAt INTEGER NOT NULL DEFAULT 0,
  updatedAt INTEGER NOT NULL DEFAULT 0,
  UNIQUE(ownerId, featureKey)
);

-- 证据索引：每个结论可回溯到样本与原文片段
CREATE TABLE plf_evidence (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  featureId INTEGER NOT NULL,
  sampleId INTEGER NOT NULL,
  excerpt TEXT NOT NULL DEFAULT '',
  contextTag TEXT NOT NULL DEFAULT '',
  observedAt INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX plf_evidence_feature ON plf_evidence(featureId);

-- 用户反馈（正向/负向/修改 diff）
CREATE TABLE plf_feedback (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  ownerId TEXT NOT NULL,
  featureKey TEXT NOT NULL DEFAULT '',
  kind TEXT NOT NULL,               -- accept|reject|edit|explicit_negative
  surface TEXT NOT NULL DEFAULT '', -- private|group|moment|proactive
  beforeText TEXT NOT NULL DEFAULT '',
  afterText TEXT NOT NULL DEFAULT '',
  payload TEXT NOT NULL DEFAULT '{}',
  createdAt INTEGER NOT NULL DEFAULT 0
);
```

### 2.2 特征记录字段（任务书 §4 对齐）

`feature_id`(=id) / `feature_name` / `feature_category` / `occurrence_count` / `sample_count` /
`context`(contexts) / `evidence_ids`(plf_evidence) / `confidence` / `status` / `last_observed_at`，
另加 `origin` 区分「直接观察 / 推断 / 用户明确要求」。

### 2.3 置信度与学习阈值（可配置）

- `confidence = min(1, occurrence / max(4, sampleCount)) × decay(age)`，其中
  `decay = 0.5 ^ (ageDays / halfLifeDays)`。
- **衰减档位与记忆保留期对齐**：`plf_decay_mode ∈ {30d, 90d, off}`（off = 永久不衰减），默认 `90d`；
  另保留 `plf_decay_half_life_days` 作为自定义覆盖。
- 状态：`sample_count < observeMin(默认2)` → observed；`>= trendMin(默认3)` → trend；
  `>= stableMin(默认5)` 且 **至少 3 个独立样本/情境** → stable。
- `origin = explicit_user`（用户明确说「我说话就这样/不要写这种」）**直接 stable，且不参与衰减**。
- 衰减只降低 confidence，不删除长期稳定特征（任务书 §5）。

---

## Phase 3–4 · 样本分析器 / 特征提取 / 检索

### 3.1 七维提取（纯函数，零模型调用，设备端完成）

| 维度 | 提取内容 | 备注 |
|---|---|---|
| Lexical | 高频词/短语、语气词、口头禅、网络表达、圈层词、中英混排、私人化表达、**不喜欢用词** | 每词记录频率、样本数、情境、句中位置 |
| Syntactic | 字符长度均值/中位数/分位、短中长句分布、完整句 vs 碎片句、主语省略率、重复/并列结构、疑问/陈述/感叹分布 | 不把均值变成强制长度 |
| Orthographic | 标点频率、句尾句号率、空格断句、换行、括号、emoji 类型/频率/位置 | **预处理不规范化**，保留原样 |
| Pragmatic | 日常记录/即时反应/吐槽/自我表达/社交互动/故事叙述/兴趣分享/情绪释放/信息记录 分布 | 规则分类器 |
| Emotional & Humor | 直接情绪、身体感受、自嘲、反讽、夸张、荒诞、平淡、轻描淡写、情绪隐藏 | 同时记录情境 |
| Discourse | 背景交代程度、因果表达、细节选择、`narrative_completion_tendency`、话题跳转、开头/结尾习惯 | 新增专门指标 |
| Negative | 强行笑点、三段式段子、过度修饰/解释、强行正能量、人生感悟结尾、虚构关系/数字、网络语堆积 | 用户明确否定 → 高优先级约束 |

### 3.2 反 AI 味评估器（独立、规则式）

10 个检测器：`forced_punchline`、`forced_humor`、`unsupported_specificity`、`invented_relationship`、
`over_explanation`、`over_stylization`、`generic_ending`、`excessive_slang`、`repeated_sentence_template`、
`emotional_overstatement`。

- **硬规则**：数字/次数/称呼/共同经历若无本轮上下文证据 → `unsupported_specificity` / `invented_relationship` 直接判失败。
- 失败处理：优先**删句**，不替换成另一种修辞；同一请求最多重生成 1 次。
- 任务书反例 `又是蛋包饭 这个月第二十七碗 账记长官头上` 进回归测试集（预期：命中 unsupported_specificity / forced_punchline）。

### 3.3 检索（Context-aware Retrieval）

1. 识别表达动机（已有 `inferMotive`）+ 情境（关键词 → 允许重叠的多标签）。
2. 取：负向约束（全量，强制）→ 该情境特征（最多 N）→ 全局稳定特征（最多 2 个「明显标志」）。
3. `max_signature_features_per_post = 2`（可配置）仅限制**主动调用**的标志特征，不要求用满。
4. `expression_necessity_gate`：动机=纯存在感/无事实且情境无内容时，允许**不生成文字**或只生成极短表达。
5. 输出为 `PlfPromptBlock`（≤ ~200 token 的紧凑段落），**绝不整份画像拼进 system prompt**（任务书 §2）。

---

## Phase 5 · 生成器接入（4 个表面）

| 表面 | 注入位置 | 说明 |
|---|---|---|
| 私聊 | `PrivatePromptAssembler` system 尾（角色人设之后、记忆块之后） | 默认仅注入「交际口径」特征（句长/语气/标点），不含动态专属特征 |
| 群聊 | `GroupPromptAssembler` system 尾 | 与私聊同源，少量 |
| 动态 | `MomentsOperatorSupport` 任务指令（`MOMENT_RULES` 之后） | 情境检索 + 长度档位 + 必要性闸门 |
| 自动消息 | `ProactiveMessageComposer` system 尾 | 只取「随口一句」类特征 |

统一：PLF 与 `AutoContentStyles` 不冲突——文风先验在前，PLF 证据在其后，显式标注「用户/角色本人的习惯证据优先」。

---

## Phase 6 · 反馈闭环

| 信号 | 入口 | 处理 |
|---|---|---|
| 用户接受/保留 | 聊天/动态页确认动作（后续 UI） | 弱正向：对命中特征 +0.5 权重，不改样本 |
| 用户重新生成 / 撤回 | `ChatEngine.regenerateAiMessage`、`recallMessageSegment` | 对上一版被评估器命中的特征记负向；同一特征连续 2 次负向 → confidence ×0.6 |
| 用户编辑（改自己的表达样本） | 设置页样本编辑 | 重新提取该样本特征 |
| 用户明确否定 | 设置页「负面偏好」/否定句检测 | 写 `plf_features(category=negative, origin=explicit_user, status=stable)` |
| 用户导入新样本 | 设置页粘贴导入 / **内置预置样本**（后续用户提供的官方台词/语音文本） | 增量学习（不覆盖）；AI 输出未确认**禁止**入库；内置样本 `provenance=builtin`、直接 confirmed |

---

## Phase 7 · 测试与验收（对齐任务书 §10）

独立测试集：
1. 日常饮食 2. 运动训练 3. 社交互动 4. 情绪表达 5. 幽默/荒诞 6. 极短/纯表情
+ 反例：`又是蛋包饭 这个月第二十七碗 账记长官头上`（必须命中至少 2 项硬规则）
+ 边界：一次偶然表达 → 仍为 observed（不入 stable）；AI 输出未确认 → 不入样本；多作者不合并；情境区分；衰减生效；重建/删除可用。

---

## 设置页（单开一页）

设置 → 高级设置 → **个人语言指纹**
- 总开关 + 四个场景开关（私聊/群聊/动态/自动消息）
- 画像概览：稳定特征数、置信度分布、情境分布
- 样本管理：粘贴导入（一行一条）、**内置样本导入**（`plf_builtin_samples.json`）、列表/删除、重建画像
- 特征浏览：按维度/情境筛选，展开看证据（样本原文片段）
- 负面偏好：内置清单 + 自定义添加
- 高级参数：observe/trend/stable 阈值、**衰减档位（30天 / 90天 / 永久）**、`max_signature_features_per_post`、必要性闸门
- 四个场景开关（私聊/群聊/动态/自动消息）默认全开，供长测后由用户决定组合

---

## 实施拆分

| 阶段 | 内容 | 验收 |
|---|---|---|
| A（Phase 3–4） | `domain/plf/`：表 + 迁移 34、样本入库、七维提取、证据、置信度、检索 | 单测：提取正确、证据可追溯、阈值/衰减、情境重叠、负向优先 |
| B（Phase 5–6） | 4 表面注入 + 评估器 + 反馈闭环 | 单测：四个 prompt 含 PLF 块且开关可关闭；评估器命中反例；反馈更新置信度 |
| C（Phase 7 + UI） | 设置页 + 回归测试集 + 真机验收 | 页面可查看/纠错/删除/重建；回归集全绿 |
