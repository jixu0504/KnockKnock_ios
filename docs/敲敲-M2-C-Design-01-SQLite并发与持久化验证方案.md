# 敲敲 M2-C-Design-01：SQLite 并发与持久化验证方案（设计）

- 阶段：M2-C（SQLite 并发安全、持久化验证与完整实施验收）——M2-C 技术设计 + 实验结论
- 基线：`main` HEAD `7087147`（feat(persona): implement M2-B character runtime and state persistence）；schema 38
- 依据：M2 总体设计 R1.3.2 §6.2（事务与并发）/ §16（M2-C 强制验证门槛）/ §17；M2-B 实现（`shared/src/commonMain/kotlin/.../domain/persona/state/*`）
- 证据标识：**【源码确认】**=读实际依赖源码；**【实验确认】**=本机真实驱动实验（可重复测试）；**【原理推断】**=SQLite 文档语义推断未实测；**【待验证】**=尚未验证
- 环境：macOS arm64；Kotlin 2.3.21；SQLDelight 2.2.1；sqliter 1.3.3（内置 SQLite 3.54.0）；本机 `shared/build.gradle.kts` 仅启用 `iosArm64` / `iosSimulatorArm64` / `macosArm64` 三个 Apple target（无 JVM / Android target；上游配置备份为 `shared/build.gradle.kts.upstream`）

---

## 1. 调查结论：SQLDelight 与 sqliter 的事务实现

### 1.1 版本与依赖【源码确认】

| 组件 | 版本 | 证据 |
|---|---|---|
| Kotlin Multiplatform | 2.3.21 | `gradle/libs.versions.toml:6` |
| SQLDelight（runtime / native-driver / gradle plugin） | 2.2.1 | `gradle/libs.versions.toml:7,21-23`；Gradle 缓存 `app.cash.sqldelight:*:2.2.1`，`native-driver-macosarm64-2.2.1.klib` |
| sqliter-driver（NativeSqliteDriver 底层） | 1.3.3 | Gradle 缓存 `co.touchlab:sqliter-driver-macosarm64:1.3.3` |
| SQLite（sqliter 内置） | 3.54.0 | sqliter 源码 `sqliter-driver/src/include/sqlite3.h`；本机 `sqlite3 --version` = 3.54.0 |
| 本地 target | iosArm64 / iosSimulatorArm64 / macosArm64 | `shared/build.gradle.kts:4-26` |

### 1.2 `db.transaction { }` 的实际语义【源码确认】

调用链（逐层证据）：

1. `RhodesDatabase`（SQLDelight 生成）→ `TransacterImpl.transaction(noEnclosing=false, body)` → `transactionWithWrapper`：
   - `val transaction = driver.newTransaction().value`（sqldelight/runtime `Transacter.kt:349-372`）；
   - `try { body(); transaction.successful = true } catch (e) { thrownException = e } finally { transaction.endTransaction(); postTransactionCleanup(...) }`；
   - 即：lambda 正常结束 = COMMIT；lambda 抛任何 Throwable = ROLLBACK 后原样重抛（`endTransaction` 依据 `successful` 决定 COMMIT/ROLLBACK）。
2. `NativeSqliteDriver.newTransaction()`（sqldelight native-driver `NativeSqlDatabase.kt:215-234`）：从 `transactionPool`（`Pool(1)`，**每个 driver 一个写/事务连接**）借出连接，并 `threadConnection.transaction` 绑定到当前线程（`ThreadLocalRef`，事务期间同一线程复用该连接；`NativeSqlDatabase.kt:143-172, 352-408`）。
3. `ThreadConnection.newTransaction()`（`NativeSqlDatabase.kt:374-410`）→ sqliter `DatabaseConnection.withTransaction`（`sqliter .../DatabaseConnection.kt:45-54`）→ `beginTransaction()` → `NativeDatabaseConnection.beginTransaction()`：
   ```kotlin
   override fun beginTransaction() = transLock.withLock {
       withStatement("BEGIN;") { execute() }          // ← 默认 BEGIN DEFERRED（无 IMMEDIATE/EXCLUSIVE 关键字）
       transaction.value = Transaction(false).maybeFreeze()
   }
   ```
   （`sqliter-driver/src/nativeCommonMain/kotlin/co/touchlab/sqliter/native/NativeDatabaseConnection.kt:51-54`）
4. 提交/回滚：`NativeDatabaseConnection.endTransaction()`（同文件 L66-77）：
   ```kotlin
   if (trans.successful) withStatement("COMMIT;") { execute() } else withStatement("ROLLBACK;") { execute() }
   ```
5. 数据库配置默认值（sqliter `DatabaseConfiguration.kt:33-53`）：
   - `journalMode: JournalMode = JournalMode.WAL`（L39，建库/打开时由 `NativeDatabaseManager` 应用：`updateJournalMode`）；
   - `Extended.busyTimeout: Int = 5000`（L47，`SqliteDatabase.kt:114` 调 `sqlite3_busy_timeout(db, busyTimeout)`）；
   - `Extended.foreignKeyConstraints = false`（L46）；
   - 未启用 `PRAGMA synchronous` 覆盖（保持 SQLite 默认）。
   - 项目 `DatabaseLocations.createDriverAt()` 只覆盖 `extendedConfig.basePath`，未改 journalMode / busyTimeout / synchronous（`shared/src/appleMain/.../DatabaseLocations.ios.kt:39-41`）。
6. 读连接：`NativeSqliteDriver` 另建 `readerPool = Pool(maxReaderConnections)`（默认 `maxReaderConnections=1`），连接初始化执行 `PRAGMA query_only = 1`（`NativeSqlDatabase.kt:168-179`）。**不在 `db.transaction {}` 内的查询走 reader 连接，事务内的查询走借出的 writer 连接**（`NativeSqlDatabase.kt:236-260, 315`）。
7. 驱动级错误：写语句（`executeNonQuery`）与 `sqlite3_exec` 路径带 err 抛出 `SQLiteExceptionErrorCode(message, config, errorCode)`（sqliter `ActualSqliteStatement.kt:143-155`、`SqliteDatabase.kt:37-46`）；`errorType` = `errorCode and 0xff` 在 `SqliteErrorType` 枚举查找（`SQLiteException.kt:5-12,26-64`）。**query 路径的 `step()` 自带 50×1ms 的 SQLITE_BUSY/SQLITE_LOCKED 重试循环，耗尽后抛的是不带 errorCode 的普通 `SQLiteException`**（`ActualSqliteStatement.kt:53-70`）。

### 1.3 设计要求的 7 个问题（回答）

1. **`db.transaction{}` 实际事务方式**：`BEGIN;`（SQLite 的 DEFERRED）→ 代码执行 → `COMMIT;` 或 `ROLLBACK;`；由 sqliter `NativeDatabaseConnection` 的 `transLock` 串行化同一连接上的事务。**【源码确认】**
2. **默认是否 BEGIN DEFERRED**：是（`BEGIN;` 无关键字 = DEFERRED）。**【源码确认】**
3. **是否在执行第一条 SQL 时才真正获得锁**：DEFERRED 不在 BEGIN 时取锁：第一条读语句建立读快照（WAL 下为读事务）；第一条写语句尝试 RESERVED/写锁（写锁竞争时由 `busy_timeout=5000` 等待；若是读快照已过期后的写升级，SQLite **不调用** busy handler，立即返回 `SQLITE_BUSY_SNAPSHOT`(517)）。**【实验确认】升级失败分支；**【原理推断】**DEFERRED 锁时机（SQLite 文档）。**
4. **SELECT 后再 UPDATE 会发生什么**：同一事务内先读再写时，若期间没有其它连接提交 → 正常升级为写事务并在 COMMIT 生效；若期间有其它连接提交过（读快照已陈旧）→ UPDATE 抛 `SQLITE_BUSY_SNAPSHOT`（错误码 517，`errorType` 低位映射为 `SQLITE_BUSY`）→ SQLDelight 回滚并原样抛出。**【实验确认】`SqliteDriverExperimentTest.experimentDeferredUpgradeAfterConcurrentCommitFailsWithBusySnapshot`（实测 `SQLiteExceptionErrorCode`，`errorType==SQLITE_BUSY`，B 的提交保留，A 回滚后重试可读最新值并写入）。**
5. **事务升级为写事务是否可能失败**：会，形式为 `SQLITE_BUSY`/`SQLITE_BUSY_SNAPSHOT`（见 4）或写锁等待超过 busy_timeout 后的 `SQLITE_BUSY`。**不会**出现「静默用陈旧快照写入」。**【实验确认】**
6. **两个独立连接同时写同一文件**：写锁串行化：后到者在 `busy_timeout`（5s）内等待先写者提交后继续（**【实验确认】`experimentBusyHandlerWaitsForWriterLockThenSucceeds`：d2 阻塞等待、d1 提交后 d2 成功，实测耗时 ≥100ms，最终 x=11**）；若先写者已提交且后到者的读快照过期 → 立即 `SQLITE_BUSY_SNAPSHOT`（见 4）；WAL 下读写不互相阻塞（reader 连接 `query_only=1` 与 writer 分离）。**【实验确认】**
7. **不同平台驱动行为是否一致**：**未能在本机验证**：本地仅启用 Apple targets（`macosArm64` / `iosArm64` / `iosSimulatorArm64`），无 JVM/Android target；本机无可用 iOS Simulator runtime（`xcrun simctl list devices available` 显示 `iOS-27-2 Unavailable`），因此 iOS Simulator 测试无法执行；Android SDK/AndroidSqliteDriver 不存在于本地构建。已知 AndroidSqliteDriver 的事务/错误类型与 sqliter 不同（Android 抛 `android.database.sqlite.SQLiteException` 子类），本设计的跨平台错误分类通过 commonMain 接口 + 平台 actual 提供，Android 侧适配列为【待验证】（未实现、未声称通过）。

---

## 2. 设计方案

### 2.1 并发与事务总策略（核心结论）

- **保留**设计 R1.3.2 的两层保障：SQLDelight 写事务串行（同连接）+ 条件 UPDATE 的 **revision + 元数据条件**（`revision`、`time_anomaly`、`last_decay_at`、`anomaly_anchor_at`；session 另加 `session_id`）。
- 对**可识别的 SQLite 锁错误**（仅 `SQLITE_BUSY` 类）增加第三种冲突来源：与 `StateConflictException`（CAS 行数冲突）并列，都走「**退出事务 → 全量重读 → 全量重算 → 重试（同一个 MAX_ATTEMPTS=2 预算）**」，**不**在原地重复 UPDATE。
- 不可识别/不可重试的数据库错误（含 `LOCKED`、非锁错误、query 路径无错误码的 BUSY 耗尽）不重试，按 `DatabaseLocked` / `DatabaseError(cause)` 返回，保留根因。

### 2.2 BEGIN IMMEDIATE 评估与裁决

| 维度 | 现状（DEFERRED，`db.transaction{}`） | BEGIN IMMEDIATE | BEGIN EXCLUSIVE |
|---|---|---|---|
| 并发写入行为 | 写锁在首个写语句获取；读快照过期的写升级立即 `BUSY_SNAPSHOT`（安全失败） | BEGIN 即取写锁；无「读后升级」失败；后写者只受 busy_timeout 等待 | 同 IMMEDIATE 且阻塞其他读者（WAL 下影响较小但仍更严） |
| 锁竞争 / SQLITE_BUSY 概率 | 可能出现 BUSY_SNAPSHOT（立即失败）；锁等待受 busyTimeout 控制 | 写事务开始即等待（busy_timeout），多写者串行；BUSY 概率低但等待更长 | 最高 |
| 事务持锁时间 | 从首个写语句开始持写锁（读阶段不持写锁） | 从 BEGIN 到 COMMIT 全程持写锁（含读阶段，持锁更久） | 同 IMMEDIATE |
| 读取影响 | 无（WAL reader 连接 `query_only`） | 无（WAL 读者不受写锁阻塞） | WAL 下读者仍可读，但 checkpoint 受限 |
| NativeSqliteDriver 兼容性 | 原生支持 | sqliter `beginTransaction` 固定执行 `"BEGIN;"`（`NativeDatabaseConnection.kt:51-53`），**SQLDelight API 未暴露**；需自造 SqlDriver 包装走 `rawExecSql("BEGIN IMMEDIATE")` 或改 sqliter（不可行/不必要） | 同左 |
| AndroidSqliteDriver 兼容性 | 原生支持 | AndroidSqliteDriver 是 `beginTransaction`（非写立即）语义，需 `beginTransactionNonExclusive` 等差异 | 同左 |
| SQLDelight 接入成本 | 0 | 需跨平台驱动包装/底层改造 + 额外验证 | 更高 |

**裁决：不引入 BEGIN IMMEDIATE（保留现有 `db.transaction{}` 封装）。依据：**
1. 实验证明 DEFERRED 的「先读后写」冲突是**显式失败**（`SQLITE_BUSY_SNAPSHOT`，可识别为 BUSY），不会静默写入陈旧数据；随后由仓库既有的「回滚 → 重读 → 重算 → 重试」收敛，正确性不依赖 IMMEDIATE。**【实验确认】**
2. 写锁竞争在 `busy_timeout=5000ms` 下自动等待（实验确认等待后成功），大多数并发降级为串行成功，而不是报错。
3. 引入 IMMEDIATE 需要绕过 SQLDelight 事务 API（sqliter 硬编码 `BEGIN`），属于底层驱动改造，收益主要是减少 `BUSY_SNAPSHOT` 频率（本机实验中仅在人为构造的读后写交错出现，正常 Repository 写入每事务只有 1 次读+1 次写、窗口极短），风险/收益不划算。
4. 若未来 M2-D 接入后实测 BUSY 频率过高，可再评估「驱动包装层 BEGIN IMMEDIATE」，列为后续可选优化（【待确认】）。

### 2.3 SQLite 锁错误分类

| 错误 | 驱动暴露方式（Apple / sqliter 1.3.3） | Kotlin 层识别 | 是否重试 | 仓库返回 |
|---|---|---|---|---|
| `SQLITE_BUSY`(5) | `SQLiteExceptionErrorCode.errorType == SQLITE_BUSY`（`sqlite3_step`/`sqlite3_exec` 带 err） | `AppleSqliteErrorClassifier` | **是**（退出事务，全量重读重算，最多 MAX_ATTEMPTS=2 次尝试） | 耗尽 → `DatabaseBusy(cause)` |
| `SQLITE_BUSY_SNAPSHOT`(517) | 同上，`errorType` 取 `code & 0xff = 5 → SQLITE_BUSY`（实验确认） | 同上 | 是 | 同上 |
| `SQLITE_LOCKED`(6) / `SQLITE_LOCKED_SHAREDCACHE`(262) | `errorType == SQLITE_LOCKED`（262 低位 6） | 同上 | **否**（同一连接/共享缓存误用类，本模型下不可恢复） | `DatabaseLocked(cause)` |
| 其它 SQL 错误（约束/缺表/IO/损坏等） | 带码或普通 `SQLiteException` | 非 BUSY/LOCKED | 否 | `DatabaseError(cause)` |
| query 路径 BUSY 耗尽 | sqliter `step()` 重试 50×1ms 后抛 **无错误码** 的 `SQLiteException("sqlite3_step retry count exceeded")` | **无法可靠识别**（且禁止 message 匹配） | 否 | `DatabaseError(cause)`（限制已文档化） |
| revision CAS 冲突 | 我们自己的 `StateConflictException`（条件 UPDATE 0 行） | 显式类型 | 是（同一重试预算） | 耗尽 → `VersionConflict/Conflict` |

- **不得把 SQLITE_BUSY 等同于 StateConflictException**：二者结果类型不同（`DatabaseBusy` vs `VersionConflict/Conflict`），重试预算共用但原因可区分、cause 保留。
- **重试必须退出原事务**：SQLDelight `transaction` 在异常时已 ROLLBACK（`Transacter.kt` finally endTransaction），重试 = 循环下一轮重新 `db.transaction { ... }`，重新读取 snapshot/revision/time_anomaly/last_decay_at/anchor，重新计算 span/delta/事件。
- **退避**：不额外 sleep。理由：写锁等待已由 `busy_timeout=5000ms` 在 `sqlite3_busy_timeout` 内完成（实验确认）；`BUSY_SNAPSHOT` 属于立即失败且重读新快照即可推进，attempts=2 的预算内加固定短退避收益很小；任何 sleep 都需平台适配，列为可选优化（P3）。
- **cause 保留**：`DatabaseBusy(cause)` / `DatabaseLocked(cause)` / `DatabaseError(cause)` 均直接持有原始 `Throwable`（Apple 下为 `SQLiteExceptionErrorCode`，无损）。
- **不可重试错误的边界**：非 BUSY 的 SQL 错误、`StateInvariantException`、`CancellationException`、`Error` 不重试；LOCKED 不重试。

### 2.4 并发测试架构

- **真实多连接**：每个测试用 `TempSqliteDir`（`NSTemporaryDirectory()/m2c-<UUID>`）建一个 SQLite 文件，创建 ≥2 个独立 `NativeSqliteDriver`（每个 driver 自带独立连接池/独立 writer 连接；同文件，非 `:memory:`）。setup 用第三个 driver 顺序初始化后关闭。
- **交错控制（确定性）**：`HookedSqlDriver` 包装 `SqlDriver`，在匹配的写语句（`execute`）真正执行前触发回调；`PauseGate` 用 `CompletableDeferred` 发 reached 信号并阻塞（`runBlocking { release.await() }`），测试主线程在收到信号后让另一连接完成操作再放行 → 精确构造「先读 → 另一连接提交 → 原事务写」的交错（等价于真实并发窗口，不靠 sleep 猜测顺序）。
- **线程/协程模型**：`runBlocking`（测试主线程）+ `Dispatchers.Default` worker（`async`）执行被暂停的连接 A；每连接各自使用自己的 driver；`withTimeout(60s)` 兜底；`finally` 关闭全部 driver 并删除临时目录。
- **日志静默（仅测试）**：sqliter 默认 `WarningLogger` 会为每个预期的 SQLITE_BUSY 打完整堆栈（输出可达数百 KB，曾触发本机 Gradle TeamCity 输出解析/XML 写出失败）。测试驱动创建时传入静默 `Logger`（`loggingConfig.logger`），不改变 SQLite/事务行为；生产驱动保持默认日志。
- **断言**：同时检查返回值 + 数据库实际状态（`getStateRow`/`getSessionStateRow`、`countEvents`/`getEvents`、`revision`、`updated_at`、`last_decay_at`、`anomaly_discarded_ms`、`dedupe_key`、`phase/source`）+ `verifyGlobalConsistency`/`verifySessionConsistency` 回放对账。

### 2.5 并发测试矩阵（全部已实现并通过，见进度记录 §9）

Global：① 两连接并发 initialize（→ 1 Initialized + 1 AlreadyInitialized，单 init 事件）；② 同 facet 并发更新（无丢失：两 delta 叠加，rev+2，BUSY→重试成功）；③ 不同 facet 并发更新（都应用）；④ 同 turn/phase/kind 并发（一次 Applied + 一次 AlreadyApplied，单事件）；⑤ 同 turn/phase 不同 kind 并发（Applied + PartialDuplicate 零写入）；⑥ reset vs 普通更新（两个顺序均可回放）；⑦ BUSY 重试耗尽（连续两次 BUSY_SNAPSHOT → `DatabaseBusy(cause)`，无部分写入）；⑧ 时钟回拨并发（`last_decay_at` 单调、span=0）。
Session：⑨ 同 session 并发 tension / temp_emotion + 不同 session 隔离（`session_id` 隔离、独立 revision、scope 正确、两 session 回放一致）；⑩ 同 session 并发 initialize（单 init 事件）；⑪ session reset vs 更新（可回放）。
Global×Session：⑫ 同角色两类并发（各自 revision/事件 scope 正确、互不污染、双回放一致）。
时间异常：⑬ 确认解除先提交 → 普通写入重试后基于新基准重算（discarded 保留、span=1h）；⑭ 普通写入先提交 → 确认解除重试后重读（delta 保留、discarded 正确、updated_at 不变）；⑮ 两连接同时确认解除（一次 Confirmed + 一次 AlreadyNormal，discarded 只累计一次）；⑯ 确认解除 vs reset 并发（两者效果都保留）；⑰ 跨越 72h 自动解除边界 vs 确认解除（顺序 1：confirm 先 → 写重试后按 normal 物化剩余 elapsed、span=24h、autoExited=false；顺序 2：自动解除先 → discarded 不增加、confirm → AlreadyNormal、span=20h）。
恢复：⑱ 事件插入失败回滚（触发器 ABORT，单事件与「多事件中第二个失败」）、重试成功、关闭重开一致、混合生命周期（init/保护/确认/reset/后续写）重开后回放一致。

### 2.6 持久化 / Migration / 备份副本验证方案

- Migration 不新增（schema 保持 38）；沿用 M2-B 的迁移测试（35→36→37→38、sqlite_master 差集、重开幂等）。
- 备份验证：**只读源 + 复制到隔离临时目录**（`~/.hermes/profiles/coder1/cache/scratch/m2c_backup_copy/`，复制 `rhodes.db`/`-wal`/`-shm`）；源文件只做 SHA256 计算；副本上用 `sqlite3` 执行 `PRAGMA integrity_check`、读取 `user_version`、统计表/操作员行数与 prompt 拼接摘要，然后按序执行 `35.sqm`/`36.sqm`/`37.sqm` DDL、置 `user_version=38`、再 `integrity_check`、复查表/索引/行数/prompt 摘要、重开连接复查；最后再次计算源 SHA256 确认未变。**不把任何个人数据写入报告**（只输出计数与摘要哈希）。

### 2.7 风险与限制（设计阶段）

- R1：sqliter query 路径 BUSY 耗尽不带错误码 → 无法区分；设计以「不重试 + 保留 cause」处理（已文档化，不猜测）。
- R2：Android/JVM 驱动行为未验证（本机无 target/SDK）；iOS Simulator runtime 不可用（无 bootable runtime）→ iOS 侧只验证了 `iosArm64` / `iosSimulatorArm64` / `macosArm64` **编译** + macosArm64 真实运行（同一 sqliter/Foundation 代码路径）；不声称 Android/iOS simulator 运行通过。
- R3：COMMIT 阶段锁失败未能在本机确定性构造（WAL + 单写者 + busy_timeout），未伪造测试；原理上 WAL 写事务提交不再等待读者。
- R4：`BEGIN IMMEDIATE` 未采用；若 BUSY 频率不可接受需后续评估（需驱动层改造）。
- R5：并发测试为「确定交错」而非压力随机并发；压力测试可作为后续补充（P3）。
- R6：共享 reader 连接 (`maxReaderConnections=1`) 下的并发读不在本阶段范围。

### 2.8 验收标准

- 真实多连接实验可重复通过（4 条实验测试）；并发矩阵 17 条 + 恢复 3 条全部通过；全量 `:shared:macosArm64Test` 无新增失败（基线 1130/7 → 期望 1154/7）；编译 macosArm64 / iosArm64 通过；备份副本迁移验证通过且源备份 SHA 不变；无 schema/依赖升级；独立只读审计无 P0/P1/P2。
