# 敲敲 M2-C 进度记录：SQLite 并发与持久化验证（未提交）

- 阶段：M2-C（SQLite 并发安全、持久化验证与完整实施验收）
- 基线：`main` HEAD `7087147`（M2-B 封存）；schema 38（M2-C **未改 schema、未改依赖版本**）
- 状态：**本地未提交**（等待用户审查与封存授权）；未 push / 未 tag；未进入 M2-D
- 设计文档：`docs/敲敲-M2-C-Design-01-SQLite并发与持久化验证方案.md`

## 1. 目标与范围

验证并加固 Character Runtime 状态持久化的并发/事务/恢复语义：调查 SQLDelight/sqliter 真实事务实现 → 真实多连接实验 → 依据实验结果决定是否引入 `BEGIN IMMEDIATE` → 实现 SQLite 锁错误分类与有限重试 → 真实多连接并发测试（Global / Session / 时间异常 / reset / dedupe / bootstrap）→ 失败回滚与重开恢复测试 → Migration/备份副本验证 → 独立审计与复验。不包含 M2-D（BehaviorEngine/BehaviorDecision/PersonaContextBuilder/Prompt 接入）。

## 2. M2-C-Design-01 最终方案（摘要）

见设计文档；核心结论：**保留 SQLDelight `db.transaction{}`（sqliter `BEGIN;` DEFERRED）；不引入 BEGIN IMMEDIATE**（实验证明写升级冲突显式抛 SQLITE_BUSY_SNAPSHOT，经既有「回滚→重读→重算→重试」收敛；busy_timeout=5000 负责写锁等待；IMMEDIATE 需绕过 SQLDelight/sqliter 事务 API，收益不抵风险）。在 Repository 增加 SQLite 锁错误分类（BUSY 重试、LOCKED 不重试、其余 DatabaseError），结果类型区分 `DatabaseBusy` / `DatabaseLocked` / `DatabaseError`。

## 3. SQLDelight 与驱动版本（源码/实验确认）

Kotlin 2.3.21；SQLDelight 2.2.1（runtime/native-driver/gradle plugin）；sqliter-driver 1.3.3（内置 SQLite 3.54.0）；本机 target 仅 `iosArm64` / `iosSimulatorArm64` / `macosArm64`（无 JVM/Android target）。默认配置：`journalMode=WAL`、`busyTimeout=5000`、`foreignKeyConstraints=false`（sqliter `DatabaseConfiguration.kt:39,46-47`）。

## 4. 事务行为实验结果（真实驱动）

测试类 `SqliteDriverExperimentTest`（macosArm64，NativeSqliteDriver）：
- `experimentDriverDefaultsAndIndependentConnections`：WAL + busy_timeout=5000；两个 driver 实例 = 两个独立连接（互相可见提交；关掉一个另一个仍可读写）。
- `experimentDeferredUpgradeAfterConcurrentCommitFailsWithBusySnapshot`：连接 A 在 `db.transaction{}` 内 SELECT 建立读快照 → 连接 B 提交 UPDATE → A 的 UPDATE 抛 `SQLiteExceptionErrorCode`，`errorType == SQLITE_BUSY`（BUSY_SNAPSHOT 517 低位 5）；分类器判 BUSY；A 回滚、B 的提交保留；A 新事务读到最新值并成功写入。
- `experimentBusyHandlerWaitsForWriterLockThenSucceeds`：d1 `BEGIN IMMEDIATE` 持写锁；d2 写语句阻塞 ≥100ms（实测等待）直到 d1 提交后成功（x=11）。
- `experimentTransactionLambdaThrowRollsBackAndClassifierDefaults`：`db.transaction` lambda 抛异常 → ROLLBACK（无部分写入）；非 SQLite 异常 → 分类 NONE；真实 `SQLITE_CONSTRAINT`（UNIQUE）→ `errorType SQLITE_CONSTRAINT`、分类 NONE（不会被当成 BUSY/LOCKED）。

## 5. SQLite 锁错误实验结果

- 写语句/`sqlite3_exec`（BEGIN/COMMIT/ROLLBACK）：带错误码抛 `SQLiteExceptionErrorCode`（errorType = code & 0xff）→ BUSY/BUSY_SNAPSHOT 可识别为 BUSY、LOCKED 可识别为 LOCKED。
- **限制**：sqliter query 路径 `ActualSqliteStatement.step()` 自带 50×1ms BUSY/LOCKED 重试，耗尽后抛**无错误码**的普通 `SQLiteException` → 分类为 NONE（不重试、按 DatabaseError 返回、保留 cause）；不使用 message 匹配。
- LOCKED 运行时未能在测试中触发（单连接事务模型下不可达），分类分支仅源码审阅，未实测——列为限制。

## 6. BEGIN IMMEDIATE 最终裁决

不引入（详见设计文档 §2.2 比较表与理由）；`db.transaction{}` 封装保持不变。

## 7. 生产代码改动

| 文件 | 改动 | 原因 |
|---|---|---|
| `shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/db/SqliteErrorClassifier.kt`（新增） | `SqliteLockKind{NONE,BUSY,LOCKED}`、`SqliteErrorClassifier` 接口、`NoopSqliteErrorClassifier`、`expect fun platformSqliteErrorClassifier()` | 平台无关的锁错误分类接口（commonMain 不能引用 sqliter 类型） |
| `shared/src/appleMain/kotlin/com/rhodes/privatechat/shared/db/SqliteErrorClassifier.apple.kt`（新增） | Apple actual：`AppleSqliteErrorClassifier` 用 `SQLiteExceptionErrorCode.errorType` → BUSY/LOCKED/NONE（未知码捕获异常→NONE） | 可靠识别（非 message 匹配） |
| `shared/src/commonMain/kotlin/.../persona/state/CharacterStateRepository.kt`（修改） | 构造函数新增 `sqliteErrorClassifier`（默认平台分类器，位于 eventIdGenerator 之前以保持旧 trailing-lambda 调用兼容）；5 个结果接口新增 `DatabaseBusy(cause)` / `DatabaseLocked(cause)`；`initialize`/`initializeSession` 增加有限尝试循环；`applyGlobal`/`applySession`/`confirmTimeAnomalyExit` 的 `catch(Throwable)` 改为：BUSY → 同一 `MAX_ATTEMPTS`(2) 预算内重试（退出事务重新进入循环 → 重新读取/重新计算）、耗尽 → `DatabaseBusy(cause)`；LOCKED → `DatabaseLocked(cause)` 不重试；NONE → `DatabaseError(cause)`；类 KDoc 增补 M2-C 结论 | 区分 CAS 冲突 / SQLite 锁 / 其它数据库错误；保留根因；不在原事务内重复 UPDATE |

未改：SQL / 36.sqm / 37.sqm / schema 38、CharacterStateModels/Decay/EventCodec/Rules/Replay、M1 代码、M2-A 业务代码、M2-B 既有测试（除新增测试外未修改旧断言）；未升级任何依赖。

## 8. 并发测试基础设施（仅 appleTest，隔离于生产代码）

`SqliteConcurrencyHarness.kt`：`TempSqliteDir`（NSTemporaryDirectory + UUID，结束时删除）；`createFileDriver`（NativeSqliteDriver + `extendedConfig.basePath` + 静默 sqliter Logger 避免预期的 BUSY 堆栈日志淹没测试输出/触发 Gradle XML 写出问题）；`HookedSqlDriver`（SqlDriver 包装：在匹配的写语句 `execute` 前触发回调）；`runConcurrentTest`（`runBlocking` + `withTimeout(60s)`）；`onWorker`（`Dispatchers.Default` async）；`RecordingSqliteErrorClassifier`（记录分类结果用于断言真实 BUSY）；raw SQL 辅助。交错控制使用 `CompletableDeferred` 信号 + 阻塞（不靠 sleep 猜测顺序）。

## 9. 并发测试结果（`CharacterStateConcurrencySqlTest`，17/17 通过；真实两连接同文件 + 确定交错）

- 初始化/Bootstrap：并发 initialize（1 Initialized + 1 AlreadyInitialized；单 init 事件）；并发 initializeSession（同上）。
- Global：同 facet 并发更新（A 首次尝试实测 BUSY → 重试 → rev3、两次 delta 都生效、无丢失更新、回放一致）；不同 facet 并发（energy+social 都应用）；同 turn/phase/kind 并发（一次 Applied、一次 AlreadyApplied，单事件）；同 turn/phase 不同 kind 并发（Applied + PartialDuplicate 零写入、revision 不推进）；reset vs 更新两个顺序均可回放（reset 事件 system/manual/dedupe NULL）；**BUSY 重试耗尽**（两次均 BUSY → `DatabaseBusy(SQLiteExceptionErrorCode)`、无部分写入、B 的更新保留）；时钟回拨并发写（span=0、`last_decay_at` 单调不减）。
- Session：同 session 并发 tension/temp_emotion + 不同 session 隔离（revision/scope/session_id 正确、互不覆盖、两 session 回放一致）；session reset vs 更新。
- Global×Session：同角色两类并发（各自 revision/事件 scope 正确、互不污染、双回放一致）。
- 时间异常：确认解除先提交→普通写重试重算（discarded 保留、span=1h、基于新基准衰减后应用 delta）；普通写先提交→确认解除重试重读（delta 保留、discarded 正确、updated_at 不变）；两连接同时确认（一次 Confirmed、一次 AlreadyNormal、discarded 只累计一次）；确认解除 vs reset（两者效果都保留）；跨越 72h 自动解除边界 vs 确认解除（两种顺序：confirm 先→写按 normal 物化 span=24h；自动解除先→discarded 不增加、后续 confirm=AlreadyNormal、span=20h）。

## 10. 时间异常竞争测试结果

同上「时间异常」6 条，全部通过；并验证 `last_decay_at` 单调、`anomaly_discarded_ms` 不重复累计、确认解除不改 facet/revision/updated_at/不写事件、无部分写入、最终 Replay 一致。

## 11. 锁错误分类及恢复策略（最终）

BUSY（含 BUSY_SNAPSHOT）→ 退出事务重读重算重试（同一 2 次尝试预算，无额外 sleep；busy_timeout 提供锁等待）→ 耗尽 `DatabaseBusy(cause)`；LOCKED → 不重试 `DatabaseLocked(cause)`；NONE → `DatabaseError(cause)`；StateConflictException（CAS 0 行）→ 原有重试 → `VersionConflict/Conflict`（与 BUSY 结果类型分离）。cause 全部保留。

## 12. 跨平台验证矩阵

| 平台 | 编译 | 运行测试 | 说明 |
|---|---|---|---|
| macOS arm64 / NativeSqliteDriver | 通过 | **通过**（全套 1154/7；state 78/78） | 主要真实验证平台（Apple 驱动） |
| iOS arm64（真机 target） | **通过**（`:shared:compileKotlinIosArm64`） | 未执行（无真机安装） | 只做编译验证；不声称运行通过 |
| iOS Simulator arm64 | 未单独编译（与 iosArm64 同 appleMain；macos 编译覆盖同一源码集） | **未执行**：`xcrun simctl list devices available` 显示 iOS-27-2 runtime Unavailable（无可用模拟器） | 环境阻塞，不冒充通过 |
| JVM / JVM 测试驱动 | 不存在该 target | 未执行 | 本地 `shared/build.gradle.kts` 仅 Apple targets |
| Android / AndroidSqliteDriver | 不存在该 target（无 Android SDK） | 未执行（无 Android 编译/测试） | 不声称通过；Android 异常类型适配列为未实现/待验证 |

## 13. Migration 与备份副本验证结果

- Migration：M2-C 未新增 migration；既有迁移测试保持通过（schema 38；35→36→37→38；sqlite_master 差集；重开幂等；旧数据/旧 Prompt 字节保留）。
- 备份副本验证（**只操作副本**，源 `artifacts/prod-backup-20261215/AppSupport/` 只读计算 SHA）：
  - 源 SHA256（前后两次完全一致）：`rhodes.db` = `cad10fbc4ebc65e1af1756d45389a8791add756e57bc3476352ce187d2d26105`；`rhodes.db-wal` = `b0e0338c79876efdb15a670a65d1423b943d642e2fb58dd9d0eb373be3153887`。（`rhodes.db-shm` 为 SQLite 共享内存索引瞬态文件，本次未作为内容校验对象。）
  - 副本（复制 db+wal+shm 到 scratch `m2c_backup_copy/`）：`PRAGMA integrity_check`=ok；`user_version`=35；49 张表；operators=70；尚无 character_* 表。
  - 在副本上按序执行 `35.sqm` / `36.sqm` / `37.sqm`（与 SQLDelight 迁移相同的 DDL 语句）并置 `user_version=38`：`integrity_check`=ok；53 张表；`character_definitions`、`character_state`、`character_state_events`、`character_session_state` 均存在；`character_definitions`=0 行；operators=70；`character_%` 索引 6 个；重开连接复查 `user_version=38`、`integrity_check`=ok、operators=70、`character_definitions`=0、6 个索引。
  - 旧 Prompt 完整性：迁移前后 operators 的 (id, privatePrompt, groupPrompt) 拼接 SHA256 摘要一致（`adeb33f1…edd8`，仅摘要，不含原文）。
  - 说明：副本迁移用 `sqlite3` CLI 执行与 `*.sqm` 完全相同的语句（未通过 NativeSqliteDriver 打开备份副本；native 迁移路径由既有 SQL 测试覆盖）。

## 14. 测试结果和回归情况

- 新增测试 24 条：`SqliteDriverExperimentTest` 4、`CharacterStateConcurrencySqlTest` 17、`CharacterStateRecoverySqlTest` 3（失败回滚/多事件回滚/混合生命周期关闭重开+回放）。
- state 专项：78/78 通过（Logic 21、Sql 33、Experiment 4、Concurrency 17、Recovery 3）；macosArm64 全量：**1154 tests completed, 7 failed**（M2-B 基线 1130/7 → +24 新增；7 条失败与基线逐一相同：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败、无删除/跳过/放宽断言）。
- 编译：`:shared:compileKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` 通过。

## 15. P0–P3 遗留风险

无 P0/P1/P2。P3 / 限制：
1. LOCKED 分类分支未在运行时触发验证（单连接模型下不可达）。
2. COMMIT 阶段锁失败未构造（WAL + 单写者 + busy_timeout 下未观测到；未伪造测试）。
3. sqliter query 路径 BUSY 耗尽不带错误码 → 归 NONE 不重试（已文档化；仅影响 SELECT 路径极端锁耗尽，写路径带码可识别）。
4. Android/JVM 驱动与 iOS Simulator 运行未验证（见 §12）。
5. 并发测试为确定性交错（2 连接、钩子精确调度），非随机压力/多线程压测；多连接并发压力测试可作为后续补充。
6. 未引入 BEGIN IMMEDIATE；若 M2-D 接入后 BUSY 频率实际过高再评估驱动层改造。
7. 未加额外退避（依赖 busy_timeout；attempts=2）。
8. M2-B 遗留 P3-A~F 未在本阶段处理（dedupe 前结构校验顺序、created_at 索引、pre/post NULL、合并后步长、不可达 NotInitialized、暂定衰减参数）。
9. 环境观察：本机 Gradle 偶发「Could not write XML test results」（与 sqliter 大量错误堆栈输出/测试进程输出解析有关；测试驱动静默日志后不再出现；最终全量运行 1154/7 且无该错误）。

## 16. 尚未验证的平台和限制

- iOS Simulator / iOS 真机运行、Android（编译+测试）、JVM 测试驱动。
- LOCKED 运行时行为、COMMIT 失败路径、共享 reader 连接并发读、跨进程并发。

## 17. M2-C 最终验收结论

**CONDITIONAL PASS**：核心并发与持久化验证在 Apple 驱动（macosArm64 / NativeSqliteDriver，sqliter 1.3.3）上真实完成，无代码层 P0/P1/P2；条件为 §15/§16 的平台与边界未验证项（Android/JVM/iOS Simulator 未执行、LOCKED/COMMIT 路径未实测）。**不得声称跨平台完全通过。**

## 18. 下一阶段 M2-D 的前置条件

- 接受 M2-C 的 CONDITIONAL PASS 并授权封存（本地 commit + 进度记录）。
- M2-D（BehaviorEngine / BehaviorDecision / PersonaContextBuilder / Prompt 接入）需：
  1. 沿用 Repository 的 delta 语义并实现 Behavior Engine 层 max(old,new) 情绪合并（设计 §19.2 裁决）；
  2. 两阶段生命周期每次 apply 提供 turnId（pre/post dedupe 需要）；
  3. 若接入 Android/JVM，先补该平台 SqliteErrorClassifier actual 与驱动验证；
  4. 处理或接受 §15 的 P3 项（尤其 P3-A 与暂定衰减参数）。
