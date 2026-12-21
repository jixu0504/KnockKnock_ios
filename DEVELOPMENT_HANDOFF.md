# 敲敲 iOS 开发交接（2026-12-21 接管更新）

本文件由接管 agent 写入，覆盖上一版交接（Codex，2026-12-21 19:57）。所有结论均经代码与命令验证，不采信历史计划文本。

## 当前状态

- 活跃分支：`codex/interknot-ui`（远端同名）。**不是 `main`**：`main` 落后 52 个提交且无独有提交，仅作 0.7.0 发布基线。
- 开发工作区：`~/.codex/worktrees/persona-editor-access/rhodeslink_ios`（worktree → `codex/interknot-ui`）。其 `.git` 曾指向已删除的 `~/Hermes/...`，导致目录内 git 全部失效，**已修复**指向 `~/Codex/...`。
- 主工作区：`~/Codex/敲敲开发 workplace/rhodeslink_ios`（`main`）。含受保护未跟踪项：`artifacts/prod-backup-20261215/`（正式库 `rhodes.db`）、`docs/` 两份审计、`exports/`、`.commandcode/`。**禁止清理**。
- 远端 refspec 曾被限制为只抓 `main`，已改为 `+refs/heads/*:refs/remotes/origin/*`（此前 `git branch -r` 看不到开发分支，极易误判）。
- 环境：JDK 21 在 `~/jdks/jdk-21.0.13.1+2/Contents/Home`；系统默认 `java` 是 JDK 25，Gradle 8.10.2 无法运行，**必须显式设置 `JAVA_HOME`**。仓库无 `gradlew`，用 `~/gradle-8.10.2/bin/gradle`。

## 本次完成

1. **修复 0.7.1(32) 实机问题「私聊标题不显示地点与活动」**
   - 根因一：`AutomationBridge.chatActivity` 用 `prompt_engine_v2_enabled` 短路。标题栏是纯只读查询（不落库、不生成提示词、不调模型），不该受 V2 约束；旧库或关闭 V2 时整行消失。**已移除该门禁**。
   - 根因二：`ActivityReader.header` 任一数据源异常即整体返回 null。**已改为分段降级**：私聊会话恒返回状态行（无依据时「状态未知」），仅群聊与不存在的会话返回 null。
   - 根因三（防御）：Swift 侧桥接回调若永不返回，会让 `.task` 永久挂起、标题栏永远空白。**已加 4s 超时 + 最多 2 次重试**，不引入常驻轮询。
   - 新增回归测试 `headerNeverDisappearsForPrivateChat`、`headerIsReadOnly`。
2. **版本元数据对齐（防降级）**：仓库原为正式版 0.7.0(24) / β 0.7.0(23)，而手机上的正式版已是 0.7.1(32)，直接构建会造成**降级安装**（schema 只向前）。已将 iOS 正式版与 β 统一提升为 **0.7.1(33)**，`scripts/build-beta.sh` 断言同步更新；macOS 目标保持 0.7.0(24) 未动。
3. **环境修复**：worktree `.git` 断链、remote refspec、JDK 路径确认。

## 追加完成（0.7.1 待办推进）

1. **活动识别补强**（`ConversationActivity`）
   - 新增「有效语句」判定 `focus()`：先截到最后一个转折词之后，再逐句剔除被否定分句。解决「不是A，而是B」「本来打算…结果…」取到被否定/未发生一方的问题。
   - `ended` 覆盖扩到洗完/逛完/喝完/玩完/忙完/收工/下课等，原先只有 8 种写法。
   - 隐含转场：动作已结束、只交代新地点时记为**停留**（ARRIVED），不再丢弃场景。
   - 主体歧义：他人主语（含句中出现，如「我听他说他正在训练」）不再误记为角色活动；共同在场主语（「我和你在客厅」）不会被误判。
   - 性能：全部正则仍是对象级 `val`，仅编译一次；`focus()` 为单次分句过滤，窗口上限 32 条，无额外 IO。
2. **主动消息一致性**：`AutomationBridge.agendaVersion` 中「已发生对话活动」判定不再受 V2 开关约束，避免角色正与用户共处时仍被安排主动消息。
3. **一致性审计结论**
   - 绳网公开动态：记忆注入按 `visibilities = public/shared` 过滤，且模板明令不得复述私聊隐私 —— 结构与提示词双重防护成立，无需改动。
   - **缺口（未擅自改动）**：观察到的对话活动**不结算精力/情绪**，仅独立活动通过 `cause=solo_activity` 结算。是否补结算属产品口径，需确认后再做。

## 验证

- 原生全量：`shared/build/bin/macosArm64/debugTest/test.kexe` → **1419 例，1412 通过，7 失败**。失败项与历史完全一致（GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3），**无新增回归**。其中 6 项为本轮新增回归测试（标题栏 2 项 + 活动识别 4 项）。
- iOS β 构建：`./scripts/build-beta.sh`（不带 `--install`，仅构建）→ BUILD SUCCEEDED，身份校验 `com.xsbcjx.knockknock.beta · 敲敲β · 0.7.1(33)`。**未安装到任何设备**。
- Gradle 的 `:shared:macosArm64Test` 仍会在写 XML 报告阶段失败（既有缺陷，非本次引入），需直接跑 `test.kexe` 核对结果。

## 手机与正式版现状（已核实）

- iPhone 17（UDID `00008150-001055D23EF3401C`）已安装 `com.xsbcjx.knockknock` **0.7.1(32)**，未安装 β。
- 该 IPA 位于 `~/Downloads/通讯终端相关/敲敲-0.7.1-32.ipa`。上一版交接写的 `~/Downloads/敲敲-0.7.1-{32,31}.ipa` 路径不符，且**不存在 31 版**；现存另一份为 `敲敲-0.7.0-30.ipa`。
- 0.7.1(32) 是正式版包且包含 D5/D6 代码；修复前仓库内没有任何 0.7.1(32) 记录。

## 待办（按 0.7.1 清单，主清单见 `docs/0.7.1.md`）

1. 补合成对话测试：隐含转场、复杂否定、主体歧义、改约取消、跨日、中断后重排。
2. 一致性核对：精力/情绪结算、旧计划失效、重启去重；记忆、日记、绳网、主动消息是否与角色实际活动一致；防止私聊与亲密信息外泄。
3. 性能与耗电：禁止轮询与额外模型请求；标题栏只允许事件驱动 + 到期单次刷新。
4. 实机验证（**仅在用户授权后**）：长名字、状态跨行、过期刷新；D5 的冷启动/锁屏/系统终止/勿扰/低电量等边界。
5. 发布：`docs/0.7.1.md` 的「发布」项仍未完成（全量复测、风险与证据记录）。

## 约束（用户 2026-12-21 口径）

- 真机测试默认使用 β（`com.xsbcjx.knockknock.beta`，独立数据容器）；**覆盖安装正式版需用户逐次许可**。
- 测试副本不得访问或修改正式版数据库；无法确保隔离时禁止真机安装。
- 暂不调用付费模型；不用模拟器替代真机结论。
- 保留 7 项历史失败；禁止 reset / clean / stash / rebase / 强推；不擅自切分支。
- 不动 `artifacts/prod-backup-20261215/`、`.commandcode/`、`exports/` 与两份未提交审计文档。

## 关键文件

- `ios/KnockKnock/Features/Chat/ChatView.swift`（`ConversationTitle`、`StatusOnce`、`fetchStatus`）
- `ios/KnockKnock/Bridge/DataBackupClient.swift`（`AppGraphClient.chatActivity` 扩展）
- `shared/src/appleMain/kotlin/com/rhodes/privatechat/shared/iosbridge/AutomationBridge.kt`（`chatActivity`）
- `shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/domain/automation/ConversationActivity.kt`（`ActivityReader.header`）
- `shared/src/macosTest/kotlin/ConversationActivity071Test.kt`
- `scripts/build-beta.sh`（β 构建 + 身份硬断言）；`scripts/build-device.sh`（**会安装正式版**，仅在用户许可后使用）
- `ios/KnockKnock.xcodeproj/project.pbxproj`（版本元数据）

## 已知失效引用

- 旧交接引用的 `~/Hermes/敲敲开发 workplace/DESIGN.md` 已不存在；工作区已整体由 `~/Hermes` 迁到 `~/Codex`。
- `AGENTS.md` 中「schema 35 / 迁移到 34.sqm」已过时，当前为 38 个 `.sqm`。
