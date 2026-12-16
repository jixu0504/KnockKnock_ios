# 敲敲 M2-A · Character Definition 进度记录（已封存）

- 阶段：M2-A Character Definition（Persona Runtime 2.0 的第一个开发阶段）
- 基线：`main` 起点 `7a28452`（docs: seal M1 prompt infrastructure baseline；代码 = tag `m1-prompt-infra` → `cc4b3ea`）
- 封存提交：`feat(persona): implement M2-A character definition foundation`（独立 commit；未 push、未 tag）
- 日期：2026-12-16
- 设计依据：`docs/敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md`（R1 → R1.3.2）§4（数据模型）、§4.4–4.5（回退）、§6.5（migration 35.sqm → schema 36）

## 一、目标与范围

目标：建立角色静态人格的结构化定义体系，使其可读取、可版本管理、可校验、可回退；原始 `privatePrompt` / `groupPrompt` 完整保留。

本阶段只做**静态人格定义**与只读回退/草稿工具；**不包含**（属 M2-B..M2-F）：
character_state、character_state_events、character_session_state、behavior_decisions、Character Runtime 衰减、Behavior Engine、PersonaContextBuilder、新 Prompt Segment、impressions 注入、StateUpdater；未启用 `prompt_engine_v2_enabled`（仍默认 false）；Legacy 生产路径与 Prompt 文本/拼装顺序未改。

## 二、数据模型与 schema 变化（35 → 36）

- 新表 `character_definitions`（`CharacterDefinitions.sq` 建表用于 fresh，`35.sqm` 用于升级，两份 DDL 一致）：
  - `character_id TEXT NOT NULL`（= operators.id，逻辑外键）、`version INTEGER NOT NULL`（每角色 1,2,3…）、
  - `schema_version INTEGER NOT NULL DEFAULT 1`（profile_json 结构版本）、`profile_json TEXT NOT NULL DEFAULT '{}'`（原文原样存储）、
  - `source TEXT NOT NULL DEFAULT 'manual'`（manual/extracted/imported/migrated）、
  - `private_prompt_hash TEXT NOT NULL DEFAULT ''`、`group_prompt_hash TEXT NOT NULL DEFAULT ''`、
  - `is_active INTEGER NOT NULL DEFAULT 0`、`created_at INTEGER NOT NULL DEFAULT 0`、`updated_at INTEGER NOT NULL DEFAULT 0`
  - 主键 `(character_id, version)`；索引 `character_definitions_one_active`（部分唯一索引 `WHERE is_active = 1`，每角色最多一个 active）与 `character_definitions_character(character_id, version DESC)`。
- Migration：`35.sqm` 仅 `CREATE TABLE` + 2 个索引（`IF NOT EXISTS`），不碰任何旧表；SQLDelight `Schema.version` 35 → 36（35 个迁移文件 + 1）。
- 未创建：character_state / character_state_events / character_session_state / behavior_decisions（已核对）。

## 三、Character Definition JSON 结构与版本管理

- 三套版本分开：数据库 schema（36）、Definition 的 `schema_version`（当前仅支持 1，`SUPPORTED_SCHEMA_VERSIONS = {1}`）、业务 `version`（每角色自增）。
- `profile_json`（schema_version=1，设计文档 §4.1）：`identity{role, background[], affiliation[]}`、`core_traits[{id, level 0..1, note}]`、`values[{value, priority≥1, note}]`、`social_traits[{id, level 0..1, behavior}]`、`behavioral_patterns[{situation, tendency}]`、`canon_constraints[]`、`speech_profile_ref`、`unstructured_notes[]`、`extra_dimensions[{id, note}]`。
- 解析规则：未知字段忽略（向前兼容）；可选字段/子字段缺失取默认值（不丢弃其他人格数据）；未知/缺失/非整数 schema_version → `UNSUPPORTED_SCHEMA_VERSION`；已知字段类型错误 → `JSON_SYNTAX`；空白 → `BLANK_JSON`；非对象 → `NOT_OBJECT`；> 64K 字符 → `TOO_LARGE`；level 越界/重复 id/重复 value/priority<1/必填文本为空（`TRAIT_LEVEL_OUT_OF_RANGE` / `DUPLICATE_TRAIT_ID` / `DUPLICATE_VALUE` / `VALUE_PRIORITY_INVALID` / `EMPTY_REQUIRED_TEXT`）。
- 版本管理：`version = max(version)+1`（事务内）；旧版本只读保留不覆盖；`activate` 原子切换（见下）；无 active Definition → 回退原文。
- 原始 profileJson 原文存库，不做重编码；getActive 时校验（不修改记录）。

## 四、四个组件职责

- `CharacterDefinitionModels.kt`：`CharacterDefinitionProfile` 及各 section、`CharacterDefinitionRecord`、`CharacterDefinitionSource`、`DefinitionErrorCode`、`DefinitionValidation`（Valid/Invalid）、`ActiveDefinitionLookup`（Valid/Invalid/None）、`ResolvedPersonaSource`（Structured / LegacyFallback(privatePrompt, reason)）。
- `CharacterDefinitionCodec.kt`：JSON 编解码（kotlinx.serialization；encodeDefaults；ignoreUnknownKeys）+ 校验（大小/语法/对象/schema_version/结构/语义）；纯函数，不读库、不调模型；`Current_SCHEMA_VERSION = 1`。
- `CharacterDefinitionRepository.kt`：读写（getActiveRecord/getActive/getVersion/listVersions/currentActiveVersion/hasValidActiveDefinition/validate/activeCount；createVersion/activate；hashPrompt）；事务、版本、active、并发与异常处理。
- `CharacterDefinitionResolver.kt`：只读裁决（readLegacyPrivatePrompt、resolve）。
- `CharacterDefinitionDraftExtractor.kt`：规则型草稿（extractDraft、encodeDraft）；确定性；不调 LLM；只产草稿，不发布、不覆盖原文、不在角色加载时被调用。

## 五、Legacy 保留与回退

- `operators.privatePrompt` / `groupPrompt` 列与数据全程不动（不删/不清空/不重写/不迁移）；Resolver 只读。
- 裁决：无 active → `LegacyFallback(reason="no_active_definition")` 用原文；active 且 JSON 有效且列/JSON schema_version 一致 → `Structured`（同时返回 legacyPrivatePrompt）；active 记录 JSON 无效 → `LegacyFallback("invalid_active_definition:JSON_SYNTAX")`；未知 schema → `...:UNSUPPORTED_SCHEMA_VERSION`；列与 JSON schema_version 不一致 → `...:SCHEMA_VERSION_COLUMN_MISMATCH`；数据库读取异常不吞、不伪造默认人格。
- 不自动生成 Definition（无 active 也不会自动建空人格）；不自动覆盖/改写原 active 或数据库记录。

## 六、Hash 自动计算与原始 UTF-8 字节规则

- 算法：`PromptAssemblyReport.fnv1a64Hex`（M1 既有；FNV-1a 64，输出 16 位小写 hex），`CharacterDefinitionRepository.hashPrompt` 转调；**编码为 Kotlin `encodeToByteArray()`（UTF-8 原始字节）**；**不 trim、不格式化、不做任何规范化**（有测试对比 trim 后 hash 不同）。
- `createVersion` 在事务内读 operators 的 `privatePrompt` / `groupPrompt` 原文，**分别**计算两枚 hash（不共用）；参数 `privatePromptHash` / `groupPromptHash: String? = null` 语义为**显式覆盖值**：`null` 或空白 → 自动计算（不会因未传而写空字符串）；非空 → 采用传入值（导入/迁移场景）。
- 角色存在性检查（`getLegacyPrivatePrompt == null → CharacterNotFound`）与原文读取均在创建事务内，与插入原子。

## 七、Active 唯一性与事务保护

- 每角色最多 1 个 active：DB 层部分唯一索引 `character_definitions_one_active` 兜底；`activate` 流程（单事务）：目标不存在 → NotFound；已 active → AlreadyActive（no-op）；清旧 active（条件 UPDATE `WHERE character_id=? AND version=? AND is_active=1`，行数必须 1）；置新 active（条件 UPDATE `WHERE ... AND is_active=0`，行数必须 1）；断言 active 计数 == 1；任一不符 → 抛 `DefinitionConflictException`/`DefinitionInvariantException` → 事务回滚 → 重读重算重试 ≤ `MAX_ATTEMPTS`(2)。
- `createVersion` 版本分配用**条件 INSERT**（`insertDefinitionIfVersionFree`: `INSERT … SELECT … WHERE NOT EXISTS(同版本)`）+ 行数==1 校验；0 行 → 冲突可重试；PK 约束仍兜底。重试耗尽 → `VersionConflict` / `Conflict`；失败时旧 active 保持不变（有测试）。
- 冲突重试每次重新进入事务、重新读 max(version)/active/目标行并重算（不复用旧计算）。

## 八、异常处理语义（M2-A-Final-Semantics 澄清后）

- 只重试 `DefinitionConflictException`（internal；仅由条件 INSERT/条件 UPDATE 行数不符时显式抛出；不由驱动异常转换）。
- `DefinitionInvariantException`（internal，extends IllegalStateException）、`kotlin.coroutines.cancellation.CancellationException`、`Error`：显式 catch 后原样 rethrow（不吞、不重试）。
- 其余 Throwable → 返回 `CreateResult.DatabaseError(cause)` / `ActivateResult.DatabaseError(cause)`：**不严格等于「数据库故障」**——语义为「**事务执行期间发生的、无法可靠归类为内部冲突的异常**」，可能是 SQLite 驱动（约束/BUSY/LOCKED/损坏/缺表等），也可能是意外的运行时异常；原始异常通过 `cause` 原样保留；不重试、不伪装成 VersionConflict/Conflict。事务外的前置校验错误（UnknownSource / InvalidProfile）不包装，原样返回。
- 跨平台限制：commonMain 无公共 SQLite 异常类型（iOS `co.touchlab.sqliter` vs Android `SQLiteConstraintException`）；**不使用 message 字符串匹配**、未引入跨平台异常适配框架；SQLite BUSY/LOCKED 归入 DatabaseError(保留 cause)，由调用方决定是否整体重试（如需精准重试留待平台侧适配评估）。

## 九、Migration 测试覆盖

- `CharacterDefinitionSqlTest.freshSchemaIsVersion36WithCharacterDefinitionsTableAndIndexes`：Schema.version=36、user_version=36、新表 + 两索引存在、M2-B+ 四表未出现。
- `migrate35To36CreatesTableAndKeepsExistingOperatorData`：构造 v35 态（fresh v36 → `DROP TABLE character_definitions` → `PRAGMA user_version=35`）→ 重开驱动触发 SQLDelight `migrate(35,36)`（执行 35.sqm）→ user_version=36、表/索引、operators 存在、privatePrompt 精确字节（含首尾空格/换行）、groupPrompt、operators 计数、迁移后可正常写入且原文不变。
- `migrationPreservesOtherSqliteMasterObjects`：迁移前后 sqlite_master(type|name) 快照对比 → 新增恰为 table|character_definitions + 两个索引，其余对象完全不变。
- `reopenAfterMigrationIsIdempotent`：迁移 → 建 operator+definition → 关闭重开 → user_version 仍 36、表/索引存在、operator 与 definition 数据不变。
- 既有断言更新：`PlfSqlStoreTest.kt`（35 → 36）、`iosTest DatabaseMigrationTest.kt`（35 → 36 四处 + 表集合加 character_definitions）——仅版本断言随迁移更新，未删除/跳过任何测试。
- 限制：v35 旧库为等价构造（非独立历史快照，只在本迁移纯新增时成立）；跨大版本（如 18→36）迁移仅 iosTest 覆盖（本机 macos 套件不含 iosTest，未运行）；未对正式备份做写入/迁移测试。

## 十、测试基线

- M1 封存基线（M2-A 起点重跑确认）：`:shared:macosArm64Test` = **1045 tests completed, 7 failed**（既有 7 条：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3）。
- M2-A 完成时：**1076 tests completed, 7 failed**（+31 = 原 24 条专项 + Review-02 新增 7 条）；7 条失败与基线逐一相同；无新增失败；未删除/跳过测试；未改 Golden。
- 专项分布（当前）：CharacterDefinitionCodecTest 11、CharacterDefinitionDraftExtractorTest 5、CharacterDefinitionSqlTest 15（8 原始 + 7 Review-02 增补）；共 31 条全部通过。
- Review-02 新增 7 条名称：createVersionAutoFillsSourceHashesFromOriginalPrompts、schemaVersionColumnMismatchIsInvalidAndFallsBackToLegacy、versionConflictIsIdentifiableRetryBoundedAndRecoversAfterCauseRemoved、activateConflictReturnsConflictAndPreservesOldActive、nonConflictDatabaseErrorsBecomeDatabaseErrorNotConflict、migrationPreservesOtherSqliteMasterObjects、reopenAfterMigrationIsIdempotent。

## 十一、审计与修复历史

- M2-A 实现 → M2-A-Review-01（只读审计）发现 P2-1（hash 无自动填充）、P2-2（catch(Throwable) 全部映射为冲突）、P3-1（双重 schema_version 未校验列/JSON 一致性）、迁移测试补强建议 → M2-A-Review-02（最小修复 + 7 测试）→ M2-A-Final-Check（只读核查异常语义，发现 DatabaseError 语义过宽）→ M2-A-Final-Semantics（注释/文档澄清；零行为改动）→ M2-A-Seal-01（本记录 + 独立 commit）。

## 十二、未完成事项 / 已知限制 / 未验证

- 未做：实机覆盖安装验证、正式备份恢复验证（静态检查/测试夹具不等于实机验证）；真实多连接并发 / SQLite BUSY-LOCKED 实测（属 M2-C 强制验证门槛，§16 设计）；iosTest/android 套件未在本机运行；Android 无对应 SqlTest 子类（appleTest 覆盖 macos）。
- 未接入任何生产调用链（Resolver/Repo 仅在测试使用；M2-F 才接 Prompt Segment）；`prompt_engine_v2_enabled` 仍默认 false。
- 草稿抽取为启发式有损规则（无 LLM）；VersionConflict 的 PK 驱动异常路径未注入测试（条件 INSERT 冲突路径有测试）；非冲突驱动异常用 DROP TABLE / 触发器模拟（非真实 BUSY）；程序断言/取消异常由 rethrow 分支保证但未注入测试；Conflict 结果不含尝试次数/last message（诊断略弱）；角色删除不级联删 character_definitions（留待后续确认）；`characterExists` 查询保留在 .sq 但已被事务内 getLegacyPrivatePrompt 取代（未删查询）。
- M2-B 及之后（character_state / events / session_state / behavior_decisions / BehaviorEngine / PersonaContextBuilder / Segment 接入）**未开始**。
