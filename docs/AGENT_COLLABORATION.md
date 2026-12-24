# 敲敲 iOS：Codex × Claude Code 协作手册

## 从哪开始

- 当前集成分支：`codex/interknot-ui`。编写本手册时，功能基线为 `73efd4d`；接手时以实际分支、HEAD 和完整工作区状态为准。发布分支 `main` 是另一份检出，不要把它当成本轮开发基线。
- 0.7.1 (40) 已覆盖安装到用户设备，用户自行长测。发布页与设备构建是两回事。没有长测反馈前，不把真实模型、功耗、后台稳定性或发行准备标记为通过。
- [0.7.1 待办和验收记录](0.7.1.md) 是当前工作清单；[0.8 路线图](KnockKnock-0.8-roadmap.md) 只用于长线规划。`DEVELOPMENT_HANDOFF.md` 有本地未提交修改，保留原样，不作为日常协作记录。

## 文件地图

| 目录 | 放什么、去哪找 |
| --- | --- |
| `ios/KnockKnock/Features/`、`ios/Config/` | SwiftUI 页面和交互、iOS 构建配置。UI 先读 [UI 计划](敲敲UI改版计划书-v1.1.md)。 |
| `shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/` | `domain/automation/` 管活动日程，`domain/persona/` 管人格，`domain/memory/` 和 `data/` 管记忆及印象，`knowledge/` 管知识召回。 |
| `shared/src/appleMain/` | Apple 平台桥接与完整模型请求组装接线；核对核心逻辑是否实际进入 iOS 链路时，从这里追。 |
| `shared/src/commonMain/sqldelight/` | SQLite schema、查询和迁移。任何表结构变化单独评审，验证升级、回滚和旧备份。 |
| `shared/src/commonTest/`、`shared/src/macosTest/`、`golden/` | 领域测试、原生 SQLite 和请求装配验收、固定夹具。 |
| `docs/`、`specs/`、`handoffs/` | 当前计划、架构与历史记录。先读 [Persona Runtime 总体架构](敲敲-M2-Design-01-Persona-Runtime-2.0总体架构设计.md)，有需要再查历史交付记录。 |
| `scripts/`、`tools/`、`artifacts/` | 构建、评测、开发工具和产物；`artifacts/` 有已跟踪内容，不能整个当成缓存。 |
| `.build-beta/`、`.build-device/`、`.gradle/`、`shared/build/` | 本地构建产物与缓存，已忽略。构建时不要在两个 Agent 间共享 DerivedData 或产物目录。 |

本机另一个 `main` 工作树还有未跟踪的工具配置、导出和备份目录，以及两份历史审计草稿。本轮未移动、未读取私有产物、未纳入 Git；不要使用 `git add -A` 把它们一起暂存。

## 建议分工

| 负责人 | 首轮任务 | 负责路径 | 验收 |
| --- | --- | --- | --- |
| Claude Code | **本地知识召回**：用独立合成题定位陌生问法漏召原因，提出一项可量化改进。优先比较现有方法，先不引入新模型权重。 | `shared/…/knowledge/`、语义召回测试及评测脚本 | 冻结盲测与新增独立样本分别报告；不得以更多误召回换取命中率，不得扩展授权范围或提示词预算。报告 Mac 耗时及真机未测项。 |
| Codex | **日程和顶栏连续性**：跟踪用户对 (40) 的长测反馈，用合成复现核对 UI、实际活动和日程更新。 | `ios/KnockKnock/Features/Chat/`、`shared/…/domain/automation/` 及日程测试 | 用户和角色说法不一致、含蓄转场、离场、线上与线下切换；确认后顶栏刷新，未发生的活动不能进入共同经历。 |
| 交叉审阅 | 在对方分支上只读复核变更与测试，指出证据不足和集成冲突。 | 共同接口、装配入口和集成用例由发起人提前协调 | Codex 汇总到集成分支；如需 Git 发布或真机操作，按当前授权。 |

历史派生私聊 L2/L3 已补证据链过滤，先保留回归测试，无需重复实现。若后续发现其他召回入口的隐私问题，先用合成数据确认受影响路径，再单独立项。两个 Agent 不会自动互通会话；交接以任务分支、评审记录和下方交付模板为准。

## 并行开发流程

1. **认领**：记录任务名、基线 SHA、分支、负责路径和验收标准。另开 worktree；例如在核对本地集成分支已同步且目标目录不存在后，Claude Code 可执行：
   ```sh
   git worktree add -b claude/071-recall ../knockknock-claude codex/interknot-ui
   ```
2. **隔离**：不共用同一工作树。若要改共同桥接、提示词契约、数据库迁移、工程配置和版本号，先指定一个写入方；另一方只审阅或提供补丁建议。
3. **验证**：先跑专项，再核对全量失败清单；保留未提交文件，不删除、搬动或覆盖他人的文件。禁止 `git reset`、`git clean`、`git stash`、`git rebase` 和强推。单独指定暂存路径，推开发分支、合并和发版按各自授权。
4. **交付**：写明完成与未完成项，由负责集成的一方统一更新 `docs/0.7.1.md`。如需请另一方继续，给出分支或补丁及复现步骤。

## 离线验证与数据界线

- 使用项目所需的 JDK 21、Gradle 8.10.2。先执行 `gradle --offline :shared:macosArm64Test --tests '<测试类或匹配模式>'`。全量执行 `gradle --offline :shared:macosArm64Test`；语义评测执行 `python3 scripts/check-071-semantic.py`。构建共享 iOS 框架用 `gradle --offline :shared:linkReleaseFrameworkIosArm64`。
- (40) 的 Mac 测试执行为 **1,467/1,473 通过**；六项历史失败分别是两条普通群旧快照、两条退役临时群断言、两条记忆规则断言。另有 Gradle XML 报告写出失败，不能说构建全绿。冻结语义盲测群聊与私聊均为 **6/12**，各误召回 **1/8**，不能把长段落修复当成准确率全面提高。
- 使用脱敏日志和合成夹具，检查完整模型请求是否只含当前会话和明确授权的知识。不要访问真实数据库、备份、聊天正文、Keychain 或 API Key。不开付费模型，不为了通过测试降低隔离或改掉历史断言。
- 真机测试需独立「敲敲β」和 `com.xsbcjx.knockknock.beta`、独立数据容器。仅在本轮用户明确授权且已验证隔离时安装或操作；若用户明确要求覆盖正式版，按该轮授权先备份并验证，再核对 Bundle ID 和签名。不要把 (40) 的覆盖授权当成常驻权限。

交付格式：**任务 / 基线 / 分支（或补丁）/ 修改范围 / 验证与结果 / 剩余风险 / 请另一方接手的具体步骤**。
