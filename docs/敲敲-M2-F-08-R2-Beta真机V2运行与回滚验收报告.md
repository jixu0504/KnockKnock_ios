# 敲敲 M2-F-08-R2：Beta 真机 V2 运行与回滚验收报告

- 日期：2026-12-17
- 最新 Git 基线：分支 main，HEAD `9060198`（`fix(beta): add explicit v2 toggle button fallback`）；本阶段提交 `e436295`（报告诊断 UI）、`9060198`（备用开关按钮）。
- 设备：真实 iPhone 17，UDID `00008150-001055D23EF3401C`；按用户授权跳过 Simulator。
- **最终判定：NOT READY（Beta V2 不标记 READY）**；正式版 `prompt_engine_v2_enabled` 保持 false，不自动开启。真机已实际完成 V2 开启状态下的私聊/群聊报告、报告导出消费、Beta 关闭回滚与重启持久化验证；但性能/Token 对照不足以建立可靠阈值，且自动群聊、临时群、成员截断、Memory/Knowledge 非空过滤、超时/异常降级未在真机触发（仅自动化测试覆盖）；开关自绘 Toggle 在真机无法点按的问题已有代码修复但未安装到设备。
- 严格区分：真机运行=实际在 iPhone 安装/启动/发消息/导出；自动化测试=Gradle 单测；代码实现/本地签名构建=未安装到设备的内容单独标注。

## 1. 最新 Git 基线与封存

- 起始基线 `6a1b7da`（R1 封存，含真机 Beta 恢复记录）。
- R2 提交：
  - `e436295 feat(beta): add sanitized prompt assembly report diagnostics for beta`（报告耗时字段、脱敏诊断 JSON、私聊/群聊桥接口、Beta 诊断页报告区、测试与准备文档）
  - `9060198 fix(beta): add explicit v2 toggle button fallback`（普通按钮备用，替代自绘 Toggle 命中区不响应；本地构建通过，未安装）
- 工作区仅 4 个受保护 untracked 项（`.commandcode/`、`artifacts/prod-backup-20261215/`、两份 M1/M2-F-01 审计文档），未修改/未提交。未 Push/Tag/Amend/Rebase/Reset/Clean/Stash。

## 2. Beta 构建和安装身份

- 设备实际安装：`敲敲β com.xsbcjx.knockknock.beta 0.7.0(23)`（与正式版 `敲敲 com.xsbcjx.knockknock 0.6.0(22)` 并存）；正式版未被覆盖/卸载。
- 安装的 R2 Beta 构建：`e436295` 的签名构建（含报告诊断页）；`9060198` 备用按钮构建仅本地 BUILD SUCCEEDED，**未安装**。
- Entitlements 复核：`application-identifier=7PPJKDAPJZ.com.xsbcjx.knockknock.beta`，`keychain-access-groups=[7PPJKDAPJZ.com.xsbcjx.knockknock.beta]`，无正式版 Keychain group/App Group；`get-task-allow=true`。
- Beta 数据容器独立：`Library/Application Support/rhodes.db` 26.3MB（恢复后数据）；偏好文件为 Beta 自己的 `Library/Preferences/com.xsbcjx.knockknock.beta.plist`。

## 3. 数据隔离证据

- 正式版与 Beta 各自 Bundle ID、容器、偏好、Keychain group 独立；Beta 数据库为 Beta App 容器内路径，正式版容器未访问修改。
- 正式版保护：始终 `敲敲 0.6.0(22)`；正式版 `rhodes.db` 大小 28.7MB、mtime `2026/12/17 12:26` 全程未变；正式备份原件 sha256 未变（rhodes.db `cad10fbc...d26105`、wal `b0e0338c...153887`）。
- 本轮未读取正式版数据库/消息内容，未修改正式版 Feature Flag/Bundle ID/App Group/Keychain，未将 Beta 数据写回正式版，未自动开启正式版 V2。

## 4. Beta V2 实际开启证据

- 真机 Beta 偏好实读：`beta_prompt_engine_v2_enabled=true`、`prompt_engine_v2_enabled=true`（开启状态）；首轮/第二轮真机导出报告全部 `engine=prompt-engine-v2`，证明实际走 V2 生产组装。
- 开启动作由用户手动完成（非本代理代点/非命令/非数据库写入）。说明：新版诊断页自绘 Toggle 在真机上用户反馈无法点按；已增加普通备用按钮并本地构建通过（`9060198`），但未覆盖安装；开启证据来自用户此前手动开启后保留下来的 Beta 偏好与真机 V2 报告。
- 关闭回滚通过页面「立即回退 Legacy」普通按钮完成（同策略写两键 false），随后读回均为 false（见 §8）。

## 5. 私聊和群聊测试结果（真实设备，合成测试内容）

共导出 5 条生产报告（prompt-assembly-reports-5.json；前 2 条第一轮，后 3 条第二轮）：

| # | surface/type | mode/templateMode | auto/temp | turnTag | durationMs | totalChars | estTokens | 段统计 | 关键内容/跳过 |
|---|---|---|---|---|---|---|---|---|---|
| 1 | private | online | false/false | t_a40b7cae | 0 | 6900 | 15534 | 9 included / 5 skipped / 0 trimmed | persona.traits/values/canon、impression.context、output.narration 为空 |
| 2 | private | director | false/false | t_0214b664 | 0 | 8076 | 18146 | 11 included / 3 skipped / 0 trimmed | **impression.context 已包含**、output.narration 已包含；traits/values/canon 为空 |
| 3 | group | online | false/false | t_201cecdd | 0 | 6503 | 14718 | 8 included / 5 skipped / 0 trimmed | 5 成员预算 1100：raw=final=967、trimmed=0、全 full；memory/knowledge/relationship/user.profile、scene.temp_group 跳过 |
| 4 | group | online | false/false | t_fa702fbc | 0 | 5960 | 13512 | 8 included / 5 skipped / 0 trimmed | 2 成员 raw=final=424、trimmed=0、全 full；同上可选源为空 |
| 5 | group | online | false/false | t_39c013ba | 0 | 5931 | 13455 | 8 included / 5 skipped / 0 trimmed | 2 成员 raw=final=424、trimmed=0、全 full；同上可选源为空 |

- 私聊普通文本 V2：正常，报告关联 surface/type/mode/turn/hash 完整。
- 私聊带非空 PersonaContext：director 轮 `impression.context` included=true，证明长期印象进入 V2 提示词；`persona.traits/values/canon` 仍为空（Beta 库 character_definitions=0、memories=0，聚合计数核实，未读正文）。
- 普通群聊多成员发言：3 场，成员上下文均正常生成；成员预算全部 within_budget、无截断。
- 自动群聊：**真机未触发**（5 条报告 isAuto 均为 false）。
- 临时群：**真机未触发**（5 条报告 isTempGroup 均为 false，scene.temp_group=condition_false）。
- 成员上下文预算和截断：**未触发截断**（最高 967/1100，trimmed=0；不能算截断场景真机覆盖，自动化测试已覆盖截断）。
- Memory / PLF / Knowledge 安全过滤：PLF 段 `voice.plf` 在私聊/群聊中均 included；memory.context、knowledge.context 均为 empty（无真机非空数据与过滤触发）；恶意 proposal/delta/SQL 拒绝由自动化测试覆盖，非真机。
- Behavior pre/post：报告中 behavior.base/behavior.decision、state.emotion/state.energy 等已包含；群聊成员 keptBlocks=[decision,emotion,energy]；pre 超时/取消/失败降级的真机触发未做。
- 超时、异常、报告 sink 失败降级：仅自动化测试覆盖，真机未触发。
- 跨角色/跨成员泄漏：报告脱敏审计未见正文/私人记忆/完整标识；数据库只有单 owner/Beta 容器；未观察到跨成员串数据。自动化隔离测试通过。

## 6. PromptAssemblyReport 真机消费结果

- 生产链路已在真机生效：私聊/群聊 V2 组装 → PromptAssemblyReportStore（内存 64 条）→ AppGraphClient 诊断接口 → Beta 诊断页展示 + 导出 Documents JSON。
- 用户真机导出两轮：`prompt-assembly-reports-2.json`（2 条）与 `prompt-assembly-reports-5.json`（5 条）；文件从 Beta 容器 Documents 拉取分析（只读）。
- 脱敏审计：JSON 仅含统计元数据（surface/mode/templateMode/turn 短标签/字符/估算 token/耗时/hash/段 included-skip-trim/成员预算固定块名/短哈希 characterTag）；无超过 120 字符的文本值；无 Prompt 正文、聊天正文、私人记忆、密钥、路径、完整 sessionId 或成员姓名。
- 报告能关联具体测试回合：每条有唯一 turnTag（短哈希）、surface、mode、contentHash；导出文件按轮次增长（2→5）。
- 报告包含耗时（新增 assemblyDurationMs）、段 skip/trim 原因、warnings、成员预算/截断（trimmedChars/reason）、估算 token；sink 失败不阻断聊天由自动化测试覆盖。

## 7. 性能和 Token 对照结果

- 真机 V2 样本（5 条）：assembly durationMs 全部为 0（报告整毫秒分辨率；即单次组装 <1ms，无法区分 0.1ms 与 0.9ms）；totalChars 5931–8076；totalEstimatedTokens 13455–18146；成员保留比例 100%（raw=final，trimmed=0）；无超时/降级。
- Legacy 真机对照：**未采集**（Legacy 不产生 V2 诊断报告，当前无真机 Legacy 计时/Token 对照入口）；模型请求耗时、整轮回复耗时真机未测量（无相关埋点）；无同一设备同数据 Legacy/V2 配对样本。
- 现有 R1 macOS 测试宿主合成数据对照（非真机）仅作参考：私聊 p50 Legacy 4.367ms vs V2 5.129ms，群聊 Token -1.3%~-1.4% 等；不能冒充真机结果。
- **性能与 Token 阈值无法由当前真机证据建立**：样本仅 5 条且耗时整毫秒全 0，缺 Legacy 配对、模型请求/整轮耗时、成员截断样本；按任务要求明确记录样本不足，**不声称性能验收通过**，也不删除必要上下文换 Token。

## 8. 回滚测试结果（真实设备）

- 回滚前：Beta 偏好两键 true/true；当前 5 条 V2 报告；无进行中回复（按步骤等待完成）。
- 用户手动点击 Beta 诊断页「立即回退 Legacy」按钮（自绘 Toggle 无法点按的备用入口；同策略写两键 false）。
- 回滚后真机验证：
  1. Beta 偏好实读：`beta_prompt_engine_v2_enabled=false`、`prompt_engine_v2_enabled=false`。
  2. 关闭后发送两轮合成消息（重启前+重启后）：Beta 数据库消息聚合从 3855→3859（+4）、reply_turns 1716→1718（+2）；导出报告仍为 5 条、turnTag 与第二轮完全一致（无新增 V2 报告），说明后续走 Legacy（Legacy 不产生 V2 报告）。
  3. 完全退出并重启 Beta 后：两键仍为 false/false，重启持久化正确。
  4. 未观察到关闭后 V2 报告继续写入；按步骤在无在途请求时关闭，旧 V2 请求继续写入风险未出现。
  5. 正式版未受影响（见 §3、§10）。
- 代码路径 + 自动化测试：Legacy 走 Legacy Prompt 组装，不读取 V2 Persona Prompt Segment；V2 关闭后从 shared `prompt_engine_v2_enabled` 读取 false；双引擎对照/策略隔离测试通过。
- 回滚判定：**通过（真机 + 数据库 + 报告三重证据）**。

## 9. 数据库完整性

- Beta 容器 `rhodes.db`：`user_version=39`、`integrity_check=ok`、53 张表（含 character_definitions/character_state/character_state_events/character_session_state/behavior_decisions）。
- 聚合行数：messages 3859、sessions 53、reply_turns 1718；character_state 表存在。回滚后完整性仍 ok。
- 自动化全量 `:shared:macosArm64Test`（R2 改动后实测）：1346 completed / 7 failed，7 条均为历史基线失败（GroupPromptSnapshotTest×2、TempGroupPromptTest×2、MemoryParsePromotionTest×3），无新增失败。

## 10. 正式版保护状态

- 正式版 App 仍为 `敲敲 com.xsbcjx.knockknock 0.6.0(22)`，未覆盖/卸载/修改。
- 正式版 `rhodes.db` mtime 仍 `2026/12/17 12:26`、大小 28.7MB；正式备份原件 sha256 未变。
- 正式版 V2 保持 false；未修改正式版偏好、Bundle ID、App Group、Keychain；未读取正式版数据库/消息内容。

## 11. 未通过与未覆盖的测试

1. 性能与 Token 真机对照：**未通过/证据不足**（V2 耗时整毫秒全 0；无 Legacy 真机对照；无模型请求/整轮耗时；样本 5 条；无真机截断样本）。
2. 自动群聊真机场景：未覆盖（isAuto 全部 false）。
3. 临时群真机场景：未覆盖（isTempGroup 全部 false）。
4. 成员上下文截断真机场景：未覆盖（trimmed 全 0；仅自动化）。
5. Memory/Knowledge 非空数据的安全过滤真机场景：未覆盖（memory.context/knowledge.context 全 empty；仅自动化）。
6. 超时、异常、sink 失败降级真机场景：未覆盖（仅自动化）。
7. 自绘开关 Toggle 在真机无法点按：代码已加普通备用按钮（`9060198`）并本地签名构建通过，但**未安装到设备**，未做该按钮真机点击验证；本轮回滚使用原有「立即回退 Legacy」按钮完成。
8. Persona traits/values/canon 非空真机场景：未覆盖（Beta 库无 character_definitions/memories 数据；仅 impression.context 非空已验证）。

## 12. 剩余风险

1. 真机性能阈值未建立，无法判断真实设备/真实模型下 V2 是否满足时延与 Token 约束；不要基于当前 5 条样本宣称性能通过。
2. 自动群聊、临时群、成员截断、Memory/Knowledge 过滤、超时降级尚未在真机跑通；自动化测试不能替代真实 UI 验收。
3. 自绘 Toggle 命中问题未在设备上复测修复版本；后续需安装 `9060198` 后验证开关与备用按钮均可操作。
4. 免费个人团队签名 7 天到期需续签；Beta 数据库已含恢复的正式备份副本数据（仅存于 Beta 容器），继续测试需注意合成内容与隐私边界。
5. 尚未覆盖真机 BGTask/Keychain 运行时行为专项验证。

## 13. 结论

Beta V2 真机基础链路（生产报告可观察/导出、私聊普通与 director 长期印象、普通群聊多成员、关闭回退 Legacy、重启持久化、数据库完整性、正式版隔离）已获得实际设备证据并通过；但按任务第十条全部条件要求，**性能/Token 阈值、自动群聊、临时群、成员截断、Memory/Knowledge 非空过滤、超时降级仍缺真机实际证据**，因此**最终判定保持 NOT READY，Beta V2 不标记 READY**，正式版 V2 继续 false。下一步应先安装修复版验证开关按钮，再补自动群聊/截断/过滤场景或明确接受当前范围。
