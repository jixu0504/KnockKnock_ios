# 敲敲 M2-F-03：临时群生命周期与 session-only 状态进度记录

- 基线：`main` @ `a21479d`（M2-F-02 封存；Schema 39）
- 依据：`docs/敲敲-M2-F-01-PersonaRuntime技术债与限制审计.md` P3-03（受保护只读，未修改/未提交）
- 状态：设计、实现、测试、回归、审查完成；本地封存

## 1. 源码审计与设计结论

- 现状：`tmpgroup_*` 在 `GroupChatEngine` 的 pre/post 被跳过（`temp_group_session_only_deferred`）；没有临时群生命周期对象；Coordinator 无 session-only 模式；没有临时群 Persona 数据清理接口；`deleteTempGroup` 仅删消息/会话/失效 engine，不处理 session-only Persona 行。
- 设计选择：先按 M2-F-01 建议做应用层生命周期与策略（不新增 Schema/Migration）；以 `chat_sessions` 存在性 + `lastTime`（TTL 默认 24h）定义 ENDED/EXPIRED/ACTIVE；`runTurn` 在用户消息落库前固化本轮状态，避免过期场景被新消息刷新后写入状态；Coordinator 新增 `sessionOnly` 只走 session scope；清理服务事务化/dry-run/幂等且只操作 tmpgroup session 数据。

## 2. 本阶段实现

### 2.1 新增
- `shared/src/commonMain/kotlin/.../domain/chat/group/TempGroupLifecycle.kt`
  - `TempGroupLifecycle`：识别、状态（ACTIVE/EXPIRED/ENDED/NOT_TEMP_GROUP）、TTL（默认 24h）、Policy(sessionOnly=true, writesGlobalState=false, allowPrivateOptionalSources=false)、`allowsPersonaHooks`。
  - `TempGroupCleanupReport` / `TempGroupSweepReport`（安全审计字段 + auditLine，不含私人内容/异常 message）。
  - `TempGroupLifecycleService`：`sessionStatus`、`purgeSessionOnlyData`（dryRun/forceActive/事务/幂等/boundary 拒绝）、`sweepExpired`（只清 ended/expired，跳过 active；逐 session 事务）。
- `shared/src/commonMain/sqldelight/.../db/TempGroupCleanup.sq`：新增查询（getTempGroupSessionMeta、count/delete session state/events(scope=session)/decisions(scope=session)、select tmpgroup candidate sessions）；不新增表/不新增 Migration，Schema 仍 39。
- `shared/src/commonTest/kotlin/.../domain/chat/group/TempGroupLifecycleTest.kt`（3 条）。
- `shared/src/appleTest/kotlin/.../domain/persona/context/TempGroupSessionOnlySqlTest.kt`（5 条，真实 SQLite + 群聊引擎）。

### 2.2 修改
- `BehaviorDecisionCoordinator.kt`：
  - `Request.sessionOnly: Boolean = false`；`sessionOnly=true` 必须非空 sessionId（否则 InvalidRequest SESSION_REQUIRED_FOR_SESSION_ONLY）。
  - sessionOnly 时提案先过滤为 session scope（tension/temp_emotion），global 提案不评估/不记录/不应用；`validation.notes` 加 `session_only`；忽略 existingGlobal；无状态分支写 SESSION 决策；只调用 applySession；重算/幂等/终态/CAS/BUSY 沿用。
- `PersonaChatIntegration.kt`：`DefaultPersonaBehaviorHooks` 对 `surface=temporary_group` 传 `sessionOnly=true`。
- `GroupChatEngine.kt`：
  - `runTurn` 在用户消息落库前固化 `tempGroupStateAtTurnStart`（session 读取失败回退 prepare plan.session 状态）。
  - `invokeGroupPersonaHook` 移除临时群跳过；事件 surface 按 `TempGroupLifecycle.isTempGroup(groupId)` 输出 `temporary_group` / `group`。
  - `executeGroupTurn`/`persistGroupReply`：仅 ACTIVE 临时群执行 pre/post；EXPIRED/ENDED 跳过并诊断 `temp_group_<state>`（聊天照常完成）；`persistGroupReply` 接收本轮状态，避免 reply 更新 lastTime 后把已过期场景变活跃。
- `GroupChatBridge.kt`：`deleteTempGroup` 删除会话行确认不存在后调用 `TempGroupLifecycleService.purgeSessionOnlyData(ended)`；清理异常返回可重试错误，不静默吞掉审计结果。
- `GroupPersonaContextIntegrationTest.kt`：原 M2-E `tempGroupSkipsBehaviorHooksWithDiagnosticButStillReplies` 更新为 F-03 新行为（临时群执行 session-only pre/post、surface=temporary_group、聊天照常回复），未删除断言要求。

## 3. 测试与实测结果

- 新增测试 8 条全部通过：
  - `TempGroupLifecycleTest` 3/3（状态/边界/TTL/策略；活跃临时群 pre/post temporary surface；过期跳过 pre/post 仍回复）。
  - `TempGroupSessionOnlySqlTest` 5/5（sessionOnly insult 只写 session state/事件/决策且 global state 为 null；仅 global 提案时写无事件 session 决策且幂等 AlreadyDecided；缺 sessionId 拒绝、与 private/global 数据隔离；清理 ended/expired/active/dry-run/幂等/sweep/非临时群拒绝、global/private 数据完好；真实群聊引擎活跃临时群 session-only pre/post 与过期跳过）。
- 定向回归（本次实际运行）：`TempGroupLifecycleTest` + `TempGroupSessionOnlySqlTest` + `GroupPersonaContextIntegrationTest`(15) + `GroupPersonaRuntimeSqlTest`(7) 全通过。
- 全量 `:shared:macosArm64Test`（本次实际运行）：**1305 tests completed, 7 failed**（M2-F-02 基线 1297/7 + 本阶段新增 8；7 条失败与既有基线完全一致：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败、未删除/跳过/放宽既有断言）。
- 编译：`:shared:compileKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` 通过（BUILD SUCCESSFUL）；`:shared:compileTestKotlinIosArm64` 通过（仅编译，未运行 iOS 测试）。

## 4. 隐私与安全审计

- 临时群 Persona pre/post：只写 `character_session_state` 与 session scope 决策/事件；sessionOnly Coordinator 不调用 applyGlobal；真实引擎测试断言 `getStateRow` 为 null、global 事件为空、决策仅 SESSION scope。
- 过期/结束：`runTurn` 在消息写入前固化状态；过期/结束跳过 pre/post 且不写任何 Persona 表；聊天仍完成；诊断仅安全状态码。
- 清理：只按精确 tmpgroup sessionId 清理 session state / session events(scope=session) / session decisions(scope=session)；拒绝非临时群与 ACTIVE；dry-run 不删；单 session 事务失败回滚；重复清理幂等；sweep 跳过 active；测试证明 global 状态/事件/决策、private session 状态/决策在清理前后逐字段一致。
- 数据安全：测试仅临时隔离 SQLite/内存假源；未读取/修改正式备份；未连接实机/App；受保护 `.commandcode/`、M1 审计、M2-F-01 审计、正式备份均未修改/未暂存。

## 5. P3/限制（保留）

1. 无持久 createdAt/endedAt/owner/visibility/cleanup audit 表；当前生命周期基于 `chat_sessions` 存在性 + lastTime TTL；如需跨设备/可靠审计恢复，另立 Migration 评审。
2. 清理报告不持久化（仅返回给调用方/测试）；桥接删除流程在清理异常时返回可重试错误，但 UI 无历史审计列表。
3. 既有 Legacy `TempGroupPrivateContextBuilder` 保持不变（Legacy Prompt 兼容）；其私聊背景块的临时群可见性收敛归后续 Beta 隐私评审/产品决策。
4. 群聊/临时群 Memory/PLF/Knowledge 实际接入、regenerate/continue/rejected retry（F-04）、pre 超时/LLM 信号（F-05）、报告/预算（F-06）、敲敲β/数据恢复（F-07）、V2 启用（F-08）未开始。
5. 平台：macOS arm64 真实运行；iOS 仅编译；Simulator/真机/Android/JVM 未运行；未验证数据恢复。

## 6. 封存

- 白名单：本阶段 11 个文件（5 M + 4 新增代码/测试 + 2 新增文档），不包含受保护 untracked；`git diff --check` 通过；本地 Commit（不 Push/Tag）。
