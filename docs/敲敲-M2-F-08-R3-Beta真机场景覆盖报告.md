# 敲敲 M2-F-08-R3：Beta 真机场景覆盖报告

- 日期：2026-12-17
- 基线：分支 main；R3 起始 HEAD `85b7a23`；当前最新功能提交 `7818f94`（本报告随文档提交封存）
- 设备：真实 iPhone 17，UDID `00008150-001055D23EF3401C`
- 范围：修复 durationMs 精度、安装 9060198 修复版并复测开关、真机 Legacy/V2 配对性能采样、R2 已通过的回滚/恢复证据继续有效。按用户说明「临时群聊和自动群聊不测了，一般不用」，本轮不补测临时群/自动群；其它难以在现有 UI 安全构造的场景如实记为未验证。
- **最终判定：NOT READY（Beta V2 不标记 READY）**；正式版 `prompt_engine_v2_enabled=false` 不用改也不会自动开启。Beta V2 当前由用户手动开启用于测试（Beta prefs true/true），测试后可由用户手动关闭/回退。

## 1. 执行前核验与 R3 改动

- 起始只读核验：分支 main、HEAD `85b7a23`（父 `9060198`）、工作区仅 4 个受保护 untracked；`git diff`/staged 为空；设备为 `敲敲 0.6.0(22)` + `敲敲β 0.7.0(23)`。
- 9060198 修复确认：备用按钮与原开关调用同一 `BetaPromptEngineV2Store.setBetaV2Enabled(_:)` → `BetaV2Policy.resolve`；正式版恒 `isBeta=false`、`effectiveV2Enabled=false`、不写 Beta 键（策略隔离 26 断言测试已通过）；最新代码仍包含该修复。
- R3 新增/修改：
  - `PromptAssemblyReport` 新增 `assemblyDurationUs: Long?`（单调时钟微秒；`PromptAssembler` 同时写 ms/us）；
  - 新增 `prompt/engine/PromptPerfTrace.kt`：`PromptPerfSample` + `PromptPerfTraceStore`（内存有界 128 条、脱敏短哈希）；记录 `promptBuildUs`（完整 Prompt 构建，微秒）、`segmentAssemblyUs`（V2 段组装）、`personaPreUs`（Persona pre）、`systemChars/totalChars/estimatedTokens`、engine/surface/mode/isAuto/isTempGroup；
  - `PrivatePromptAssembler` / `GroupPromptAssembler` 成功构建后记录性能样本（Legacy 与 V2 均记录；不改变 Prompt 内容、不参与预算；只对成功构建记录）；
  - 桥接与 Beta 诊断页新增「构建性能样本（Legacy / V2）」区：刷新/清空/导出 `prompt-perf-samples-<n>.json`；报告展示 `durationUs`；
  - 测试：`PromptPerfTraceTest`、更新 `PromptAssemblyReportStoreTest` 断言 durationUs=17000；全量 `:shared:macosArm64Test` 实测 **1348 completed / 7 failed**，7 条均为历史基线失败（GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3），无新增失败；iOS 主代码/测试源码编译通过；本地 `build-beta.sh` 签名构建 BUILD SUCCEEDED。

## 2. 修复版安装身份与隔离核验

- 安装前核验产物：CFBundleIdentifier `com.xsbcjx.knockknock.beta`；CFBundleDisplayName `敲敲β`；版本 `0.7.0(23)`；`codesign --verify --deep --strict` 通过；entitlements：`application-identifier=7PPJKDAPJZ.com.xsbcjx.knockknock.beta`、`keychain-access-groups=[7PPJKDAPJZ.com.xsbcjx.knockknock.beta]`，无正式版 Keychain group / App Group。
- 安装前设备：`敲敲 com.xsbcjx.knockknock 0.6.0(22)` + `敲敲β com.xsbcjx.knockknock.beta 0.7.0(23)`；仅安装 Beta 后仍为两者并存。
- 安装后 Beta 初始偏好读回 false/false（V2 默认关闭）；启动成功。正式版 rhodes.db mtime 仍 2026/12/17 12:26、大小 28.7MB；正式备份原件 sha256 未变（cad10fbc...d26105）。

## 3. 开关与备用按钮复测

- 安装后由用户手动操作开启 V2：随后真机读回 Beta 偏好 `beta_prompt_engine_v2_enabled=true`、`prompt_engine_v2_enabled=true`，且本轮真机报告/性能样本全部 `engine=prompt-engine-v2`，证明备用按钮（或开关）开启路径实际生效，未触碰正式版。
- 强制退出重启后的 UI 状态未在本轮独立确认（用户未明确回复重启后页面状态）；R2 已验证关闭后重启持久化 false/false；R3 新构建的开启状态重启持久化记为「待用户确认」，不虚报通过。
- 关闭/回滚真机验证沿用 R2 证据：关闭后两键 false/false、重启仍 false/false、关闭后两轮消息不产生新 V2 报告、数据库完整；本轮未重新做关闭（Beta 当前仍为开启状态）。

## 4. 真机场景覆盖矩阵

| 编号 | 场景 | 数据 | 设备/方式 | 结果 | 关联报告/指标 | 隔离验证 |
|---|---|---|---|---|---|---|
| R3-01 | 私聊 Legacy 普通文本（合成） | 合成消息 | 真机 | 通过 | perf: legacy private n=3；build p50 23587us / p95 31194us；estTokens p50 16066 | 报告无 V2；正式版未动 |
| R3-02 | 群聊 Legacy 普通（合成） | 合成消息 | 真机 | 通过 | perf: legacy group n=3；build p50 7885us / p95 9294us；estTokens p50 15424 | 同上 |
| R3-03 | 私聊 V2 普通文本（合成） | 合成消息 | 真机 | 通过 | report engine=v2 private ×3；perf build p50 25959us / p95 36561us；pre p50 8548us；estTokens p50 18306 | 无正文/完整标识泄漏 |
| R3-04 | 群聊 V2 普通（合成） | 合成消息 | 真机 | 部分通过 | report v2 group ×2；perf group n=2（build p50 8932.5us，pre 1180/1220us） | 同上；第 3 条 V2 群样本未出现在导出，原因未确认 |
| R3-05 | 私聊带非空 PersonaContext | 真实长期印象数据 | 真机（R2） | 通过 | R2 director 轮 impression.context included=true | 无跨角色泄漏（单 owner） |
| R3-06 | 普通群聊多成员（5 人/2 人） | 合成消息 | 真机（R2） | 通过 | memberReport within_budget，raw=final 967/1100、424/1100，trimmed=0 | 成员上下文按成员分块生成，无串写证据 |
| R3-07 | 自动群聊 | 无 | 未测试 | 未验证（用户说明一般不使用） | — | — |
| R3-08 | 临时群 | 无 | 未测试 | 未验证（用户说明一般不使用） | — | — |
| R3-09 | 群聊成员上下文截断 | 无 | 真机未触发（仅自动化） | 未验证（真机）；自动化覆盖 GroupMemberContextBudgetTest | 真机最高 967/1100，trimmed=0 | 自动化断言边界/隔离 |
| R3-10 | Memory / Knowledge 非空过滤 | Beta 库无对应数据（character_definitions=0、memories=0，仅计数核实） | 真机未触发（仅自动化） | 未验证（真机） | 报告 memory.context/knowledge.context 均 empty | 自动化 tests 覆盖 privacy/surface 过滤；未见泄漏 |
| R3-11 | Persona Definition（traits/values/canon 非空） | 无（Beta 库 character_definitions=0） | 真机未触发（仅自动化） | 未验证（真机） | 真机 persona.traits/values/canon 均 skip=empty | 自动化 CharacterDefinition/Prompt 测试覆盖 |
| R3-12 | pre 超时 / 模型异常 / sink 失败 / 取消 / 超预算降级 | 无 | 真机未触发（仅自动化） | 未验证（真机） | 自动化：PersonaPreBudgetSqlTest、SemanticSignalProviderTest、GroupPersonaContextIntegrationTest、GroupPromptEngineDualTest 等 | 自动化通过；不能算真机覆盖 |
| R3-13 | PromptAssemblyReport 真机消费/导出/脱敏 | 合成测试 | 真机 | 通过 | R2 2→5 条报告、R3 5 条 V2 报告；导出 JSON 字段审计无正文/完整标识/长字符串 | 通过 |
| R3-14 | 关闭回滚 + 重启持久化 + 数据库完整性 | 合成测试 | 真机（R2） | 通过 | R2 关闭后 prefs false/false、重启仍 false、报告不新增、DB integrity ok | 正式版未受影响 |
| R3-15 | 正式备份副本校验与 Beta 恢复（schema35→39） | 正式备份副本 | 真机（R1） | 通过 | 见 R1 记录；原件 sha 未变 | 仅 Beta 容器 |

## 5. 性能与 Token 配对数据（真机，单调微秒）

说明：Token 为生产 `TokenBudgetEstimator` 的估算值，不是模型服务端 tokenizer 精确 token 数；模型请求耗时与整轮回复耗时未埋点，本报告不给出这两项实测；样本数小（私聊各 3、群聊 Legacy 3 / V2 2），两轮合成消息文本不完全相同，不能据此建立最终阈值或声称性能验收通过。

| 场景 | 引擎 | n | promptBuildUs p50 | promptBuildUs p95 | segmentAssemblyUs p50 | personaPreUs p50 | systemChars | totalChars 范围 | estTokens p50 |
|---|---|---|---|---|---|---|---|---|---|
| 私聊 online | legacy | 3 | 23587 | 31194 | — | — | 6186 | 6787–7273 | 16066 |
| 私聊 online | prompt-engine-v2 | 3 | 25959 | 36561 | 236 | 8548 | 6956 | 7885–8229 | 18306 |
| 群聊 online | legacy | 3 | 7885 | 9294 | — | — | 5436 | 6463–6886 | 15424 |
| 群聊 online | prompt-engine-v2 | 2 | 8932.5 | 9831 | 243（229/257） | 1200（1180/1220） | 5961 | 7501–7626 | 17123（2 样本均值） |

差异摘要：
- 私聊 V2 vs Legacy：构建 p50 +10.1%、p95 +17.2%；估算 Token p50 +13.9%（+2240）；system +770 字符；未见截断。
- 群聊 V2 vs Legacy：构建 p50 +13.3%（n=2 样本不足）；估算 Token 约 +11%；system +525 字符；未见截断。
- V2 段组装本身 87–341us（私聊）/229–257us（群聊）；Persona pre 8548us p50（私聊）/1200us（群聊）；Prompt 构建耗时主要来自上下文读取与 pre，而非段组装本身。
- R3 修复后报告 durationUs 已能区分亚毫秒段组装（原 durationMs 全为 0）。未为压低 Token 删除任何必要上下文；Token 增加来自新增 Persona/统一契约/语言模式段。

## 6. 数据库完整性与正式版保护

- Beta 容器 rhodes.db：`user_version=39`、`integrity_check=ok`、53 张表；R3 配对测试后聚合行数 messages 3883、sessions 54、reply_turns 1730；character_state 表存在。
- 正式版：`敲敲 com.xsbcjx.knockknock 0.6.0(22)` 未被覆盖/卸载/修改；正式版 rhodes.db 28.7MB、mtime 2026/12/17 12:26；正式版 WAL/shm 由正式版自身使用保持（未读取内容）；正式备份原件 sha256 未变。
- 未修改正式版 Feature Flag/Bundle ID/App Group/Keychain；未将 Beta 数据写回正式版；未自动开启正式版 V2。

## 7. 未验证 / 未通过项

1. 自动群聊真机未测试（用户说明一般不使用；isAuto 真机样本仍为 0）。
2. 临时群真机未测试（用户说明一般不使用；isTempGroup 真机样本仍为 0）。
3. 群聊成员上下文截断真机未触发（真实预算内未超限，仅自动化测试覆盖）。
4. Memory/Knowledge 非空安全过滤真机未触发（Beta 库无对应非空数据，仅自动化覆盖）。
5. Persona Definition（traits/values/canon）非空真机未触发（Beta 库无角色定义数据，仅自动化覆盖；真机仅 impression.context 非空已验证）。
6. 异常/降级（pre 超时、模型请求异常、sink 失败、取消、超预算降级）真机未触发，仅自动化测试覆盖。
7. 模型请求耗时、整轮回复耗时真机未测量（未埋点）；性能/Token 仅配对基线、样本不足，不构成性能验收通过。
8. 群聊 V2 仅采集到 2 条样本（数据库显示本轮 12 轮成功回合，导出中少 1 条 V2 群样本，原因未确认）。
9. 9060198 开关修复版的重启后 UI 状态未由用户确认；R2 关闭回滚重启持久化已通过。
10. R1/R2 已记录的免费个人团队 7 天签名到期需续签、BGTask/Keychain 运行时专项未做。

## 8. 最终判定与状态

- **NOT READY**：Beta V2 真机基础链路（报告可观察/导出、私聊/群聊普通场景、Persona 长期印象、关闭回滚、恢复、数据库与正式版隔离）已获实际证据；但自动群聊/临时群按用户要求不测，成员截断、Memory/Knowledge 非空过滤、Persona Definition 非空、异常降级缺真机证据，性能/Token 配对样本不足且缺模型/整轮耗时与精确 tokenizer，因此不满足 READY 全部条件，不虚报通过。
- 正式版 V2：`prompt_engine_v2_enabled=false` 保持，不改不自动开启。
- Beta V2：当前用户手动开启状态下为 true/true（用于测试）；测试结束后可在 Beta 设置页点「立即回退 Legacy」手动关闭，不会影响正式版。
- 最新提交：`7818f94 feat(diag): add microsecond prompt perf trace for legacy and v2`；本报告文档随后本地提交；无 Push/Tag/Amend/Rebase/Reset/Clean/Stash。
