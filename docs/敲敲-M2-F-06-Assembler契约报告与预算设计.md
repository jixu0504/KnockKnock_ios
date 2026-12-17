# 敲敲 M2-F-06：Assembler 契约、Prompt 报告与预算设计

- 基线：`main` @ `274721b`（M2-F-05 封存；Schema 39）
- 依据：`docs/敲敲-M2-F-01-PersonaRuntime技术债与限制审计.md`（受保护只读）
- 范围：群聊两阶段 Assembler 契约加固、PromptAssemblyReport 稳定消费者/按 turn 关联/无正文、Legacy/V2 完整 apiMessages 白名单对照、群聊成员边界感知预算
- Schema：**不变（39，无 Migration）**；Legacy Prompt 不改变；`prompt_engine_v2_enabled` 仍默认 false。

## 1. 群聊两阶段 Assembler 契约

- 新增 `GroupPromptAssemblerContractException`。
- `GroupPromptAssembler.assemble(request, plan)` 默认由「回退旧入口」改为 **fail-fast 抛契约异常**，杜绝旧/新入口互相委托导致无限递归。
- `DefaultGroupPromptAssembler` 内部拆为不可覆写的 `resolveTurnPlanInternal` / `assembleInternal`：
  - `resolveTurnPlan(request)` 委托 internal；
  - 旧入口 `assemble(request)` → `assembleInternal(request, resolveTurnPlanInternal(request))`；
  - 两阶段入口 `assemble(request, plan)` → `assembleInternal(request, plan)`。
- 兼容性：仅实现旧入口且 resolveTurnPlan 默认 null 的自定义实现仍由引擎走旧入口（记录诊断 `group_persona_pre_skipped:no_turn_plan`，不执行 pre，post 仍执行）；默认实现旧/新入口 apiMessages 逐字节一致；成员选择算法/顺序/禁言/缺失守卫不变。

## 2. PromptAssemblyReport 稳定消费者与关联元数据

新增 `prompt/engine/PromptAssemblyCorrelation.kt`：
- `PromptAssemblyCorrelation(surface, sessionId, turnId, mode, templateMode, isAuto, isTempGroup)`：仅元数据，经字符集/长度规整（仅 `a-zA-Z0-9_.:-`，单字段 ≤128/32），不进入 Prompt 正文与 `report.toText()`。
- `PromptAssemblySink`（fun interface，默认 NONE）+ `publishPromptAssemblyReport`：同步、异常隔离（吞 Exception 不阻断组装/聊天、不记录 exception message）。
- `GroupMemberBudgetReport` / `GroupMemberReport`：只含固定块名/长度/状态/固定原因，不含正文、人设、印象、姓名、SQL、路径。
- `PromptAssemblyContext` 增加 `correlation`；`PromptAssemblyReport` 增加 `correlation` 与 `memberReport` 默认字段；`PromptAssembler` 将 context.correlation 带入报告，`toText()` 保持原格式（不输出关联/成员明细）。
- `PrivatePromptAssembler` / `DefaultGroupPromptAssembler` 新增可选 `assemblySink`（默认 NONE）：
  - 私聊关联：surface=private、sessionId=session.id、turnId=request.turnId（空则保持空串不虚构）、mode/templateMode、isAuto=false、isTempGroup=false。
  - 群聊关联：surface=group、sessionId=plan.groupId、turnId=request.turnId 或 plan.turnId、mode、templateMode=if(isAuto)"auto" else mode、isAuto、isTempGroup=plan.isTempGroup。
  - V2 装配生成报告后：更新兼容字段 `lastAssemblyReport`（仅旧测试兼容）、调用旧 `onAssemblyReport`、发布到 `assemblySink`；Legacy 分支保持不产生报告/不投递。
  - 消费按 `(surface, sessionId, turnId)` 关联，不依赖并发覆盖的 `lastAssemblyReport`。

## 3. Legacy/V2 完整 apiMessages 白名单对照

新增/扩展测试（`GroupPromptEngineDualTest`、`PrivatePromptEngineDualTest`）：
- 覆盖私聊 online/offline/director；群聊 online/offline/director × auto。
- 断言：
  1. 消息条数与 role 序列完全一致；
  2. 非白名单消息（历史、上下文、用户本轮输入）**逐字节一致**（下标 1 .. size-2）；
  3. 允许差异仅：
     - system：协议来源/unified contract、群聊段 priority 重排、Persona 新段（白名单类别 contract_or_persona_or_order）；
     - 私聊尾部：`【输出要求】` → TAIL_POINTER（类别 tail_output_pointer，白名单命中）；
     - 群聊尾部：Legacy 检查清单 → V2 去重 checklist（类别 group_checklist）；
     - 群聊已知显式差异 `known_language_mode_missing`：Legacy system 含 `LanguageModeRule.TEXT`，V2 当前无 `language.mode` 段/值——测试显式锁定，列为 V2 启用前裁决项，不在 F-06 默默修改 M1 已封存段预期。
  4. 白名单类别必须在矩阵中实际命中（反向检查，防「永不生效的白名单」）。
  5. 结构不变式：required 段（app.foundation / persona.identity / output.contract）始终 included、无未渲染 `{{`、contentHash==fnv1a64(system)、totalChars==system.length、Legacy 切回逐字节恢复、Legacy 不产生报告。
- 报告隐私扫描：输声明/正文/记忆/PLF/知识库标记不得出现在 report/toText/correlation/memberReport。

## 4. 群聊成员边界感知预算

新增 `domain/persona/context/GroupMemberContextBudget.kt`：
- `build(members, maxChars, minPerMemberChars=120, transform)`：
  1. 成员筛选/排序/去重与原 Renderer 一致（characterId 稳定排序；不改变 `GroupTurnPlan.activeMembers`）。
  2. 未超预算：返回与旧格式逐字节一致的 `transform(header + blocks)`。
  3. 超预算：
     - 固定 header；总预算先扣除 header/换行/成员间 `\n\n`；
     - 每个非空成员最低预算 `min(fullLen, minPerMemberChars)`；若总和超过可用预算 → 降为均分硬下限 `available / n`，`reason=total_budget_below_minimum`，不整成员丢弃；
     - 成员内按固定块顺序（traits → canon → decision → emotion → energy → impression）在块边界截断/保留，记录 kept/dropped 块名；
     - 剩余预算按固定块优先级轮转分配整块；最终长度严格 ≤ maxChars；
     - 报告 `rawChars/finalChars/trimmedChars/memberCount/headerChars/members[status,keptBlocks,droppedBlocks,reason]`，只含固定枚举。
- `PersonaContextRenderer.groupMemberSegmentValue` 保留签名并委托新 builder（未超预算输出不变）。
- 群聊 V2 接线：使用 `GroupMemberContextBudget.build(personaContexts, spec.maxChars ?: 1100, transform = v2Sanitize)`，移除 Renderer + 调用方二次截断；报告附 `memberReport`，集成测试断言 `group.member.context` segment `trimmedChars == 0`（无 PromptAssembler 二次截断）。

## 5. 测试与结果

见进度记录；新增 9 条测试（真实运行全绿），全量 1338 completed / 7 failed = 7 条历史基线失败，无新增失败；macOS/iOS 主代码及 iOS 测试源码编译通过。iOS 未运行测试。

## 6. 兼容性/P3/不做事项

- 不改 Legacy Prompt 原文/哈希、不改 V2 默认 false、不改 Schema/Migration、不写数据库报告、不改变成员选择/禁言守卫。
- `lastAssemblyReport` 保留兼容（并发会覆盖），生产消费者应使用 `assemblySink + correlation`；F-08 可考虑移除或迁移。
- 群聊 V2 缺少 `language.mode` 是真实 Legacy/V2 差异，已显式登记；V2 正式启用前必须补段或产品裁决（可能触及 M1 群聊段数测试）。
- 成员预算只影响 V2 接线路径；超预算输出与旧单次截断不同（预期变更），未超预算逐字节不变。
- 报告关联 ID 只含规整标识，不进入正文/toText；未落库/未写普通日志。
