# 敲敲门 · iCloud 实时备份（实现说明 v1.0）

> 日期：2026-12-13｜基线：`v0.6.0 (build 22)`｜影响目标：iOS（`KnockKnock`）
> 前置文档：`docs/敲敲-多设备消息同步-开发计划书-v1.1-iCloud版.md`（传输层设计不变）

## 1. 为什么改

v1.1 的「多设备同步」按设备只追加 `dev_<设备>.jsonl`，范围是 **4 张表 + `media/`**：

```
chat_messages · chat_sessions · operators · relationships
```

Mac 端已放弃后，这个功能不再承担「双端合并」，而用户真正需要的是**数据不丢**。于是把它改作
**备份通道**，并补齐两处缺口：

| 缺口 | 后果 | 本次修法 |
|---|---|---|
| 只有增量日志，无整库快照 | 恢复要顺序重放全部历史；且记忆 / 印象 / 日记 / 知识库 / 设置 / 自定义系统提示词都不在范围内 | 新增每日整库快照（`backup-*.db`） |
| 没有恢复入口 | 有备份也救不回来 | 设置页「从最新快照恢复」，接既有两阶段恢复 |

## 2. 结构

```
iCloud Drive/（用户手选的目录）
├── dev_<设备名>.jsonl        ← 实时增量（同步引擎，发送后 3 秒）
├── media/<uuid>.<ext>        ← 消息里出现的图片
└── backup-<yyyyMMdd-HHmmss>.db  ← 每日整库快照，保留最近 7 份
```

- **快照与增量互不干扰**：`backup-` 与 `dev_` 前缀隔离，`listFiles(prefix:)` 各看各的。
- **快照是整库**：`exportFullBackup` 先做 WAL checkpoint 再复制 `rhodes.db`，因此覆盖全部表。
- **恢复是两阶段**：快照 → `stageFullRestore` 暂存 `rhodes.db.restore-pending` → **下次冷启动**整体换入。

## 3. 触发与参数

| 场景 | 行为 |
|---|---|
| App 启动 / 回前台 / 发送消息后 3 秒 / 手动同步 | 跑一轮增量同步，结束后检查快照 |
| 距上次快照 ≥ 24 小时 | 自动生成一份 |
| 设置页「立即备份」 | 忽略 24 小时间隔，强制生成 |
| 设置页「从最新快照恢复」 | 暂存最新快照，提示用户重启生效 |

参数集中在 `BackupSnapshot`：`keepCount = 7`、`interval = 24h`、前缀 `backup-`。

## 4. 代码位置

| 文件 | 职责 |
|---|---|
| `ios/KnockKnock/Sync/BackupSnapshot.swift`（新增） | 快照生成 / 修剪 / 列举 / 恢复 |
| `ios/KnockKnock/Sync/SyncTrigger.swift`（改） | 同步结束后 `runSnapshotIfDue()`；新增 `onManualSnapshot()` |
| `ios/KnockKnock/Sync/SyncSettingsSection.swift`（改） | 分组更名「iCloud 备份」；新增 完整快照 区块（状态 + 立即备份 + 恢复） |

无 Kotlin 改动：`Shared.framework` 无需重编，快照复用既有 `AppGraphClient.exportFullBackup`
与 `stageFullRestore`。

## 5. 边界

- 备份的是**本机**数据；恢复会**整体替换**本机库，不做合并。
- iCloud 目录仍需用户手选一次（免费签名拿不到 iCloud 容器能力，见 v1.1 §9）。
- 重签（7 天）后 security-scoped bookmark 可能失效，需在设置页重选目录——表现为快照区块显示「暂无快照」。
