# 敲敲 M2-F-06：Assembler 契约、Prompt 报告与预算进度记录

- 基线：`main` @ `274721b`（M2-F-05 封存；Schema 39）
- 依据：`docs/敲敲-M2-F-01-PersonaRuntime技术债与限制审计.md`（受保护只读）
- 状态：实现、测试、全量回归、iOS 编译完成；本地封存

## 1. 实现清单

### 新增
- `shared/src/commonMain/kotlin/.../prompt/engine/PromptAssemblyCorrelation.kt`：`PromptAssemblyCorrelation`、`PromptAssemblySink`、`publishPromptAssemblyReport`、`GroupMemberBudgetReport`、`GroupMemberReport`。
- `shared/src/commonMain/kotlin/.../domain/persona/context/GroupMemberContextBudget.kt`：成员边界预算 builder（固定块优先级/最低保留/均分硬下限/块边界截断/报告）。
- `shared/src/commonTest/kotlin/.../domain/persona/context/GroupMemberContextBudgetTest.kt`（4 条）。

### 修改
- `PromptSegment.kt`：`PromptAssemblyContext.correlation` 默认 null。
- `PromptAssemblyReport.kt`：新增默认字段 `correlation`、`memberReport`；`toText()` 不输出。
- `PromptAssembler.kt`：report 带入 `context.correlation`。
- `PrivatePromptAssembler.kt`：新增 `assemblySink`（默认 NONE）；V2 上下文带私聊 correlation；报告发布 sink（异常隔离）；Legacy 不产生报告。
- `GroupPromptAssembler.kt`：
  - 新增 `GroupPromptAssemblerContractException`；接口两阶段入口默认 fail-fast 抛异常；
  - Default 拆 `resolveTurnPlanInternal` / `assembleInternal`，旧入口与新入口不再经可覆写公开方法互调（防递归）；
  - 新增 `assemblySink`；V2 上下文带群聊 correlation；成员段改用 `GroupMemberContextBudget`（不再二次截断）；报告 copy(memberReport) 后同时通知旧回调和 sink；Legacy 不产生报告。
- `PersonaContextRenderer.kt`：`groupMemberSegmentValue` 委托 `GroupMemberContextBudget.build(..., maxChars)`（未超预算输出不变）。
- `GroupPersonaContextIntegrationTest.kt`：新增 2 条（old-only 旧实现兼容 + no_turn_plan 诊断 + 两阶段 fail-fast 无递归；V2 报告 correlation/memberReport/无二次截断/报告无正文）。
- `GroupPromptEngineDualTest.kt`：fixture 增加可选 `assemblySink`；新增 2 条（3 模式 × auto 完整 apiMessages 白名单对照 + known_language_mode_missing + correlation/结构不变式；sink 按 turn 接收报告 + sink 异常不阻断 + 隐私扫描）。
- `PrivatePromptEngineDualTest.kt`：fixture 增加可选 `assemblySink`（顺序放在 configure 之前保持 trailing lambda 兼容）；新增 1 条（3 模式完整 apiMessages 白名单 + tail/contract 类别命中 + correlation + 切回 Legacy + sink 异常隔离 + 隐私扫描）；保留原有 `v2ContractTextReflectsSegmentCountSettings` 测试。

未改：Schema/Migration（39）、Legacy Prompt 原文、V2 默认开关、成员选择算法、既有断言/基线失败测试。

## 2. 实测结果（本次实际运行）

- 定向（4 个测试类）：**全部通过**（`GroupMemberContextBudgetTest` 4、`GroupPersonaContextIntegrationTest` 17、`GroupPromptEngineDualTest` 现有+新增 2、`PrivatePromptEngineDualTest` 现有+新增 1）。
- 全量 `:shared:macosArm64Test`（本次实际运行）：**1338 tests completed, 7 failed**（F-05 基线 1329/7 + 本阶段新增 9；7 条失败与历史基线完全一致：GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3；无新增失败）。
- 编译：`:shared:compileKotlinMacosArm64` / `compileTestKotlinMacosArm64` 通过；`:shared:compileKotlinIosArm64` BUILD SUCCESSFUL in 47s；`:shared:compileTestKotlinIosArm64` BUILD SUCCESSFUL in 33s（仅编译，未运行 iOS 测试）。

## 3. 隐私/安全自查

- correlation 仅规整标识（ASCII 安全字符集+长度限制），不进入 Prompt 正文/报告 toText；不记录 SQL/路径/正文。
- report/memberReport 仅段 id/类别/优先级/长度/hash/固定原因/固定块名；测试扫描用户文本、人设、记忆、印象、知识库、PLF 标记均不出现。
- sink 异常被隔离（不阻断组装/聊天、不输出异常 message）。
- 未触碰正式备份/正式库/实机/受保护文件。

## 4. P3/限制

1. 群聊 V2 缺 `language.mode` 为已知显式差异（测试已锁定：Legacy 有、V2 无）；V2 启用前需补段或产品裁决（影响 M1 群聊段数冻结测试，建议单独小卡）。
2. `lastAssemblyReport` 仍保留（兼容旧测试，非线程安全）；生产消费者应使用 `assemblySink + correlation`。
3. 群成员预算仅影响 V2 Persona 接线路径；未超预算逐字节不变，超预算时按成员/块预算分配（与旧单次截断行为不同）。
4. 完整白名单矩阵覆盖私聊/群聊 3 模式 + 群聊 auto；自定义模板/协议、临时群、Persona 多来源组合的扩展矩阵在既有 dual 测试覆盖，未在本次新增测试中穷举所有笛卡尔积。
5. 生产 `PrivatePromptWiring`/`GroupChatBridge` 仍使用默认 `assemblySink=NONE`（零行为变化）；宿主后续可显式注入 sink。
6. 未启用 V2、未实机/Simulator 运行；M2-F-07/08 进行中。

## 5. 封存

- 白名单：本阶段 5 个修改源码 + 3 个新增测试/源码 + 9 个测试修改源码 + 2 文档（按实际路径逐一暂存），不含受保护 untracked、不含 M2-F-07 并行改动；`git diff --check` 通过；本地 Commit（不 Push/Tag）。
