# 敲敲 M2-F-08-R1：真机敲敲β验证与正式备份只读副本恢复记录

- 日期：2026-12-17
- 设备：真实 iPhone 17，UDID `00008150-001055D23EF3401C`（`devicectl` 状态 available/paired；未使用 Simulator）
- 授权依据：用户明确「全部授权，如果可跳过 simulator，就直接在真实 iPhone 上进行β测试，注意不要修改原敲敲，可以进行备份复制」。
- 边界：仅安装/启动/恢复敲敲β（`com.xsbcjx.knockknock.beta`）；未卸载、未重装、未覆盖、未改动正式版 `com.xsbcjx.knockknock`（0.6.0 / 22）；未读取正式备份正文；未 Push/Tag。

## 1. 构建与签名

- 首次 `scripts/build-beta.sh` 暴露脚本 bug：中文全角括号紧邻变量（`$DERIVED）`/`$APP_NAME：`）被 bash 当作变量名 → 已改为 `${DERIVED}`/`${APP_NAME}`/`${arg}`。
- 首次构建发现复用旧 `shared/build/bin/iosArm64/releaseFramework/Shared.framework`（旧 schema 37 逻辑）导致迁移缺表；已显式执行 `:shared:linkReleaseFrameworkIosArm64` 重新构建当前 HEAD（R1）framework；并修改 `build-beta.sh` 始终调用 Gradle link 任务（增量），避免再次复用过期 framework。
- 最终 `./scripts/build-beta.sh` 实际运行：**BUILD SUCCEEDED**，产物 `.build-beta/Build/Products/Debug-iphoneos/KnockKnockBeta.app`，身份 `com.xsbcjx.knockknock.beta · 敲敲β · 0.7.0(23)`。
- `codesign --verify --deep --strict`：valid on disk / satisfies its Designated Requirement。
- 嵌入 entitlements：`application-identifier=7PPJKDAPJZ.com.xsbcjx.knockknock.beta`、`keychain-access-groups=[7PPJKDAPJZ.com.xsbcjx.knockknock.beta]`、`get-task-allow=true`；无正式版 group、无 App Group。
- 正式版 target 未重新构建/未修改；正式版 App 仍为 0.6.0(22)。

## 2. 真机安装与运行

- `devicectl device info apps` 安装前：仅 `敲敲 com.xsbcjx.knockknock 0.6.0(22)`。
- `devicectl device install app` 安装 Beta 成功（安装路径 `.../KnockKnockBeta.app/`）；安装后 apps 列表同时存在 `敲敲 0.6.0(22)` 与 `敲敲β 0.7.0(23)`，正式版未被覆盖。
- `devicectl device process launch --bundle-id com.xsbcjx.knockknock.beta`：Launched application；进程列表可见 `KnockKnockBeta.app/KnockKnockBeta`；正式版进程另在独立路径运行（未由本操作启动/终止/修改）。
- Beta 容器独立：`devicectl device info files --domain-type appDataContainer --domain-identifier com.xsbcjx.knockknock.beta` 列出独立 `Library/Application Support/rhodes.db`（首次启动 4KB，后经恢复 26.3MB）；正式版容器需用 `com.xsbcjx.knockknock` 访问，路径/容器独立。
- Beta 偏好文件 `Library/Preferences/com.xsbcjx.knockknock.beta.plist` 复制后只查两个键：`prompt_engine_v2_enabled=false`、`beta_prompt_engine_v2_enabled=false`（默认关闭，未自动开启 V2）；未打印其他键值。
- 正式版容器元数据对比：正式版 `Library/Application Support/rhodes.db` 大小 28.7MB、mtime `2026/12/17 12:26`，`rhodes.db-wal` 7.3MB 12:26，日志/媒体目录仍为 12/15 旧时间；Beta 安装/启动/恢复发生在 13:07–13:16，正式版 DB mtime 未被本次操作改变。
- 正式备份原件 sha256 全程未变：rhodes.db `cad10fbc...d26105`，rhodes.db-wal `b0e0338c...153887`。

## 3. 正式备份只读副本与验证

- 按授权把原件三件套复制到仓库外私有目录（700；文件 600），未读取/打开原件；原件 sha256 与之前一致。
- 首次验证发现：正式备份实际 `PRAGMA user_version=35`（48 张表、integrity ok、WAL 非空）；`verify-prod-backup-copy.sh` 默认期望 39 且强制要求 M2-B 新表（character_state 等）导致失败。已更新脚本：M2 三表在 `expected_user_version < 36` 时允许缺失（不伪造、不跳过旧表校验）；schema>=36 仍强制存在。
- 另发现：直接对副本执行 `sqlite3` 会因 WAL 模式自动 checkpoint 修改副本（WAL 变 0）；已改回重新复制原件并用脚本内部临时工作副本校验（脚本只读输入副本并校验前后 hash）。
- 最终 `verify-prod-backup-copy.sh --expected-user-version 35` 实测 **PASS**：
  - `journal_mode=wal`、`user_version=35`、`table_count=48`、`integrity_check=ok`；
  - WAL 非空 1,866,392 字节；checkpoint busy=0、checkpoint 后 WAL=0、前后 user_version/table_count/关键表计数一致；
  - 聚合行数（仅计数）：chat_messages=3845、chat_sessions=52、memory_items=1451、reply_turns=1711、impressions=14、moments=81、knowledge_bases=1、plf_samples=5250（memories/gift_records=0）；
  - 单文件快照生成（`VACUUM INTO`）27,570,176 字节，`user_version=35`、`table_count=48`、`integrity_check=ok`、聚合计数一致；snapshot sha256 `afef57a5...f89ef57`；
  - 输入副本哈希前后不变；证据日志仅标签/大小/hash/聚合计数，不含正文/路径/密钥。
- 中间一次旧 framework 误用（见 §4）生成的副本/临时目录证据未用于最终结论；最终恢复使用当前 HEAD framework。

## 4. 真机 Beta 两阶段恢复与 Schema 迁移

- 问题发现：首次安装的 Beta 使用了旧 release Shared.framework（schema 37 逻辑），用该构建恢复 schema35 备份时 `user_version` 只到 37 且缺 character_state/character_state_events（旧 framework 迁移定义与当前源码不一致）。因此终止/卸载 Beta、重新 `:shared:linkReleaseFrameworkIosArm64` 重建当前 framework、重新构建并安装 Beta（正式版未动）。
- 重新安装后的全新 Beta 启动后：`PRAGMA user_version=39`、53 张表、`integrity_check=ok`，包含 character_definitions / character_state / character_state_events / character_session_state / behavior_decisions。
- 真机恢复演练：
  1. 终止 Beta 进程；
  2. `devicectl device copy to --domain-type appDataContainer --domain-identifier com.xsbcjx.knockknock.beta --destination "Library/Application Support/rhodes.db.restore-pending"` 写入只读副本生成的单文件快照；
  3. 重新启动 Beta → 冷启动 `BackupBridge.applyPendingRestoreIfAny` 换入 pending（pending 消失），SQLDelight 从 schema35 迁移到 schema39；
  4. 从 Beta 容器复制 db/wal/shm 到本机只读聚合检查：`user_version=39`、`integrity_check=ok`、53 张表且包含全部 5 张 M2 新表；聚合计数与备份一致：messages=3845、sessions=52、operators=70、reply_turns=1711、impressions=14、moments=81、plf_samples=5250；
  5. Beta 容器 `Application Support` 显示 `rhodes.db 26.3MB`、shm/wal、pending 已不存在；Beta 进程运行中。
- 正式版检查：`devicectl device info apps` 仍为 `敲敲 0.6.0(22)`；正式版数据 mtime 仍 12:26；正式备份原件 sha 未变。
- 未做：未在真机 UI 中手动切换 Beta V2 开关/观察 V2 实际生成（策略隔离由 `scripts/test-beta-v2-policy.sh` 26 项断言覆盖；Beta prefs 已确认 V2 两键 false）；未对恢复后的 Beta 做 V2 开启回滚 UI 操作；未做 Beta 数据回退到恢复前空状态（保留恢复后数据供测试）；Simulator 按用户授权跳过。

## 5. 清理

- 已删除本机临时恢复检查副本（`/tmp/kk_beta_prefs*`、`/tmp/kk_beta_restore_*`、`/tmp/kk_beta_fresh` 等）；保留仓库外证据日志（仅脱敏聚合数据），未提交任何正式备份数据；仓库内未产生备份/快照文件。
