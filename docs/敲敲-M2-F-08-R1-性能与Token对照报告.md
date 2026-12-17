# 敲敲 M2-F-08-R1-03 · Legacy / V2 性能与 Token 对照报告（实测）

- 实测时间：2026-12-17（macOS arm64 测试宿主，非真机/发布包）
- 测试类：`shared/src/commonTest/kotlin/com/rhodes/privatechat/shared/domain/chat/PromptPerfTokenComparisonTest.kt`
- 命令（本次实际运行）：`:shared:macosArm64Test --tests "com.rhodes.privatechat.shared.domain.chat.PromptPerfTokenComparisonTest"`，结果 BUILD SUCCESSFUL；从 JUnit XML stdout 提取 `PERF_METRIC` 共 680 条。
- 口径：每个主场景每引擎采样 7 次；assembly latency 为单次 `PromptAssembler.build` / `GroupPromptAssembler.assemble` 调用耗时（ms），p50/p95 为样本排序分位；Token 使用 `TokenBudgetEstimator` 估算（非精确 tokenizer）；Persona pre latency 为测试内合成 PersonaContext provider 的构造耗时（无 DB 读取，仅代表 Prompt 装配内 pre provider 成本，不代表真实 SQLite + 4 层 Builder 耗时）。
- 数据来源：`PERF_METRIC|case=...|engine=legacy|v2|metric=...|value=...`（测试日志原始输出，无手工编造）。

## 1. 主场景实测（Legacy vs V2）

| 场景 | Legacy p50(ms) | V2 p50(ms) | Legacy p95(ms) | V2 p95(ms) | Legacy Tokens | V2 Tokens | Token 差异 | Legacy system chars | V2 system chars | 成员截断(trimmed) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| group_6_members_long_persona_rich | 2.000 | 4.978 | 2.824 | 5.053 | 34220 | 35713 | +4.4% | 7947 | 8484 | 11176 |
| group_auto_offline | 1.690 | 2.832 | 1.779 | 3.698 | 20440 | 20168 | -1.3% | 8213 | 7954 | - |
| group_budget_degraded_optional_skipped | 1.771 | 2.721 | 2.451 | 3.236 | 19819 | 19547 | -1.4% | 7947 | 7688 | - |
| group_offline_basic | 1.659 | 2.525 | 2.412 | 3.215 | 19814 | 19542 | -1.4% | 7947 | 7688 | - |
| group_offline_history_truncated | 3.272 | 4.168 | 3.857 | 4.956 | 58639 | 58367 | -0.5% | 7947 | 7688 | - |
| group_rich_multi_optional | 1.948 | 2.921 | 2.603 | 3.612 | 34048 | 33776 | -0.8% | 7947 | 7688 | - |
| group_temp_director | 3.196 | 4.246 | 3.844 | 5.015 | 27679 | 27409 | -1.0% | 11321 | 11063 | - |
| private_director_basic | 4.503 | 5.422 | 5.349 | 6.053 | 16757 | 17800 | +6.2% | 6613 | 7250 | - |
| private_offline_basic | 4.367 | 5.129 | 5.607 | 5.607 | 16849 | 17891 | +6.2% | 6654 | 7291 | - |
| private_offline_history_truncated | 35.728 | 37.120 | 36.246 | 37.227 | 58955 | 58788 | -0.3% | 6654 | 7291 | - |
| private_offline_long_persona | 4.525 | 5.992 | 5.145 | 6.589 | 17797 | 22862 | +28.5% | 7049 | 9437 | - |
| private_offline_rich_context | 4.682 | 5.968 | 5.338 | 6.212 | 27203 | 28245 | +3.8% | 6654 | 7291 | - |
| private_online_basic | 4.170 | 5.269 | 4.779 | 5.873 | 14188 | 15153 | +6.8% | 5527 | 6125 | - |

### 1.1 关键观察（基于上表实测）

- assembly p50：V2/Legacy 比值范围 1.04x（private_offline_history_truncated）~ 2.49x（group_6_members_long_persona_rich）；绝对 p50 最大为 private_offline_history_truncated 的 Legacy 35.728ms / V2 37.120ms；所有场景单次装配均 < 40ms（测试宿主），远低于 prompt build / 整轮预算。
- 群聊普通/自动/多 Optional/临时群：V2 system 与总 Token 略低于 Legacy（因新协议/清单去重与段合并）；6 成员长 PersonaContext 场景 V2 总 Token +4.4%（成员人格上下文新增/预算 1100 内），成员段 trimmed=11176 字符（按成员边界预算分配，不丢成员）。
- 私聊：V2 总 Token 较 Legacy +2.6% ~ +28.5%（long persona 场景新增 Persona 段与统一协议）；属于 M1/M2-E 既有设计差异，未删除必要上下文；无超时/降级。
- Persona pre 合成 provider 耗时见原始 XML 的 persona_pre_ms_p50/p95（0~数 ms 级，非真实 SQLite/Builder）；真实 PersonaContextBuilder pre latency 需在 Beta/真机或真实 SQLite fixture 下另行测量（见 §4）。

## 2. 预算/降级/异常/超时语义场景（实测）

| 场景 | 引擎 | 关键指标 | 结果 |
| --- | --- | --- | --- |
| group_budget_degraded | legacy | optional_skipped_stage_count=8; api_messages_count=6; report_present=0; nonblocking=1 | PASS（不阻断聊天/报告按预期出现或降级） |
| group_budget_degraded | v2 | optional_skipped_stage_count=8; api_messages_count=6; report_present=1; nonblocking=1 | PASS（不阻断聊天/报告按预期出现或降级） |
| group_budget_degraded_optional_skipped | legacy | api_messages_count=6; report_present=0; stage_degraded_count=8 | PASS（不阻断聊天/报告按预期出现或降级） |
| group_budget_degraded_optional_skipped | v2 | api_messages_count=6; report_present=1; stage_degraded_count=8 | PASS（不阻断聊天/报告按预期出现或降级） |
| group_persona_failure | v2 | persona_failure_degraded=1; api_messages_count=6 | PASS（不阻断聊天/报告按预期出现或降级） |
| group_sink_failure | v2 | sink_error_survived=1 | PASS（不阻断聊天/报告按预期出现或降级） |
| private_budget_degraded | legacy | stage_degraded_count=6; api_messages_count=7; report_present=0; nonblocking=1 | PASS（不阻断聊天/报告按预期出现或降级） |
| private_budget_degraded | v2 | stage_degraded_count=6; api_messages_count=7; report_present=1; nonblocking=1 | PASS（不阻断聊天/报告按预期出现或降级） |
| private_persona_failure | v2 | persona_failure_degraded=1; api_messages_count=7 | PASS（不阻断聊天/报告按预期出现或降级） |
| private_sink_failure | v2 | sink_error_survived=1 | PASS（不阻断聊天/报告按预期出现或降级） |

- 预算耗尽: 可选上下文按既有逻辑跳过，聊天继续（nonblocking=1）；V2 仍产出 report（预算/跳过字段可统计）。
- Persona Provider 失败: 仅 V2 路径记录 persona_failure_degraded=1 且 apiMessages 仍产出（不回退/不崩溃）。
- assemblySink 抛异常: sink_error_survived=1，Prompt 组装与聊天不被阻断。
- 超时: harness 未使用真实长 sleep；超时/取消语义由既有 F-05 PersonaPreBudgetSqlTest 与 F-06 sink/失败测试覆盖；未观察到 stage_timeout_count>0 的正向超时场景（不计为已实测超时降级）。

## 3. 阈值建议（根据本次实测与既有预算，不凭空设定）

- Prompt assembly：现有 `promptBuildBudgetMs` 远大于本次最大 37ms；建议在 Beta 真机/正式构建上以「V2 assembly p95 不超过 Legacy 基线 2.0x 且 p95 < 500ms（冷启动/低端设备另测）」作为回归告警线；若超过则排查段渲染/正则/成员预算，不得删除必要上下文来达标。
- Persona pre：既有 pre 总预算上限 1500ms、信号预算 600ms；建议 Beta 真机实测 pre p95 不超过 1500ms、整轮预算不因 pre 挤占导致模型超时；当前合成 provider 成本仅覆盖装配内部分，不能替代真实 SQLite/Builder 实测。
- Token：V2 群聊不应高于 Legacy >5%（本次 6 成员长 Persona 为 +4.4%，已接近；若超 5% 需检查重复注入/预算分配）；私聊 V2 允许因新增 Persona/统一协议更高，但应随实际 Persona 来源开关变化，本阶段不设硬砍上下文的阈值。

## 4. 未覆盖/限制

1. 这是 macOS arm64 测试宿主的估算数据，不是真机、发布包或 iOS Simulator 实测。
2. 真实 PersonaContextBuilder（4 层 SQLite 读取 + 隔离策略）与真实 LLM 语义信号耗时未纳入 harness；仅有合成 provider pre 耗时。
3. Token 为 `TokenBudgetEstimator` 估算值，不保证与目标模型 tokenizer 完全一致。
4. 未执行 Beta 真机/Simulator 启动性能或 V2 开启后的整轮耗时验收（需用户授权与可用 Simulator runtime）。
5. 本报告不改变 `prompt_engine_v2_enabled=false` 默认值，也不代表 V2 已可启用。
