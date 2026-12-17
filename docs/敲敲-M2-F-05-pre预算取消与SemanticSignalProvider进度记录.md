# 敲敲 M2-F-05：pre 预算、取消与 SemanticSignalProvider 进度记录

- 基线：`main` @ `eb6a218`（M2-F-04 封存；Schema 39）
- 依据：`docs/敲敲-M2-F-01-PersonaRuntime技术债与限制审计.md` P3-03/P3-07（受保护只读）
- 状态：实现、定点/全量测试完成；文档完成；本地封存

## 1. 实现清单

### 新增
- `shared/src/commonMain/kotlin/.../domain/persona/context/PersonaPreBudget.kt`：`PersonaPreBudgetPolicy`、`PersonaPreBudget`（默认 1500/600/100/25、effectiveBudget/effectiveSignalBudget）。
- `shared/src/commonMain/kotlin/.../domain/persona/context/SemanticSignalProvider.kt`：`SemanticSignalRequest`、`SemanticSignalClient`、`SemanticSignalPolicy`、`SemanticSignalPrompt`、`SemanticSignalProvider`（严格 schema/白名单/置信度/时间戳/gate 纵深校验、超时/异常回退、稳定诊断）。
- `shared/src/commonTest/kotlin/.../domain/persona/context/SemanticSignalProviderTest.kt`（6 条）。
- `shared/src/appleTest/kotlin/.../domain/persona/context/PersonaPreBudgetSqlTest.kt`（6 条，真实 SQLite Coordinator）。

### 修改
- `PersonaChatIntegration.kt`：`PersonaTurnEvent.preBudgetMs`；`PersonaSignalProvider.signals` 改 suspend；`DefaultPersonaBehaviorHooks` 增加 `preBudgetPolicy`（默认）、启动阈值跳过、signal 预算/超时/异常回退规则、信号后总预算跳过、`remainingBudgetMs` 传入 Coordinator、稳定诊断；外部 CancellationException 原样传播。
- `BehaviorDecisionCoordinator.kt`：`Request.remainingBudgetMs` 默认无限；状态事务前预算耗尽返回 `Skipped("pre_budget_exhausted")`（零写入）；重算条件增加预算 >0（预算耗尽不启动新一轮重算，走既有 rejected 定稿）。
- `ChatEngineProtocols.kt`：`ChatEngineConfig.personaPreBudgetMs` 默认 1500。
- `GroupChatProtocols.kt`：`GroupChatEngineConfig.personaPreBudgetMs` 默认 1500。
- `ChatEngine.kt`：`invokePersonaHook` 增加 `preBudgetMs` 写入事件；`runSendPipeline` 整轮 `turnStartedAt` 前移到 pre 之前（pre 计入整轮预算）；私聊/图片 pre 调用传 `min(config.personaPreBudgetMs, 剩余整轮预算)`。
- `GroupChatEngine.kt`：`invokeGroupPersonaHook` 增加 `preBudgetMs`；群聊逐成员 pre 调用传 `min(config.personaPreBudgetMs, remaining())`。

未改：Schema/Migration（仍 39）、Legacy/V2 开关（V2 仍 false）、既有行为断言/基线测试。

## 2. 实测结果（本次实际运行）

- 定向 `SemanticSignalProviderTest`：6/6 通过（严格合法信号/缺省时间戳；未知字段 proposal/delta/params/sql/characterId/sessionId/status/revision/decisionId 拒绝；非法 JSON/schema/超条数/未知 type/置信度字符串/越界/低置信/时间戳非法/未来/过期/窗口非法；混合批次保留有效拒绝无效；Provider 请求/prompt 最小化与 userText 截断且不含 assistantText；post/未知 surface/空身份/空文本跳过与超时/异常安全回退且诊断不含异常 message）。
- 定向 `PersonaPreBudgetSqlTest`：6/6 通过（预算低于阈值跳过且 Provider 0 调用/零写入；慢信号 80ms 超时回退规则 `FALLBACK`/rule origin、不使用迟到信号；快信号在预算内生效 `APPLIED`/`hybrid`/playful_teasing 且写状态；恶意模型输出被拒 `unknown_field`、无 Proposal/状态/SQL 写入；Coordinator `remainingBudgetMs={0}` 在事务前 Skipped 且零行、同 turn 预算充足可完整执行；信号阶段外部取消传播 CancellationException 且无决策/状态写入）。
- 全量 `:shared:macosArm64Test`（本次实际运行）：**1329 tests completed, 7 failed**（F-04 基线 1317/7 + 本阶段新增 12；7 条失败与既有基线完全一致：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败）。
- 编译：`:shared:compileKotlinMacosArm64` / `compileTestKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` 通过（日志 BUILD SUCCESSFUL in 48s）；`:shared:compileTestKotlinIosArm64` 结果见封存核验（仅编译，未运行 iOS 测试）。

## 3. 隐私/安全自查

- 语义请求只含当前事件用户文本（截断）+ 角色/场景标识；不发送 assistantText/状态/记忆/其他角色会话；prompt 不含系统状态。
- 模型输出严格字段白名单，任何 proposal/delta/sql/角色/会话/状态字段被拒绝，不进入 Engine/Updater/DB。
- 诊断只输出稳定码；不记录原始模型文本、用户文本、异常 message、SQL、路径；超时/异常/低置信/过期均回退规则或空信号，不阻断聊天。
- 预算耗尽只在事务开始前/重算前返回 Skipped，不写任何表；已开始事务完整提交/回滚；取消传播且不写。
- 未触碰正式备份/正式库/受保护文件。

## 4. P3/限制

1. 默认未接真实 LLM 网络 Client（`SemanticSignalClient.NONE`）；Provider 端口/校验/回退/测试已就绪，但不自动开启真实模型调用。
2. 双层超时（Provider timeout 与 hooks signalBudget）；迟到结果因协程取消不会使用。
3. 预算无法抢占已开始的同步 SQLite 事务/Engine 计算；仅安全边界检查，单事务可能略超预算但无半写。
4. 语义上下文仅用户文本；多轮上下文/记忆检索不在本阶段（隐私最小化）；M2-F-06+（Assembler 契约/报告/预算、β 隔离/恢复、V2 验收）未开始。

## 5. 封存

- 白名单 10 个文件（6 M + 4 新增：2 生产 + 2 测试）+ 2 文档；不含受保护 untracked；`git diff --check` 通过；本地提交（不 Push/Tag）。
