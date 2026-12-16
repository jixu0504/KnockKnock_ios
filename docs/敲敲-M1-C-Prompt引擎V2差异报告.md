# M1-C 私聊 Prompt 引擎 V2 —— Legacy 对照差异报告

基准：`main` 0.6.0（3a53930）上的 Legacy 私聊路径。V2 仅在 `prompt_engine_v2_enabled=true` 时启用，默认 false。
对照测试：`shared/src/commonTest/.../domain/chat/PrivatePromptEngineDualTest.kt`（同一份输入上下文，分别用 Legacy / V2 组装后比较）。

## 一、Legacy 块 → V2 Segment 映射

| Legacy system block | V2 Segment id | category | priority | required | 内容来源 |
|---|---|---|---|---|---|
| `applicationSafetyBoundary()`【应用保护规则】 | `app.foundation` | FOUNDATION | 10 | ✅ | 同 Legacy 原文 |
| `behavior` 模块（自定义 `prompt_behavior_private_<mode>` 或 `PromptModuleDefaults.behavior`） | `behavior.base` | BEHAVIOR | 15 | | 同 Legacy 原文 |
| `protocol` = 模板 system 层（`prompt_private_<mode>` 渲染，含角色身份/场景/连续性/现场边界） | `persona.identity` | PERSONA | 20 | ✅ | 同 Legacy 原文（含自定义模板） |
| `tagProtocol`：默认 4 字段协议 / 自定义模板固定 10 字段协议 | `output.contract` | OUTPUT | 90 | ✅ | **改为单一统一 OutputContract（10 字段）文本**，见 §二 |
| `PromptModuleDefaults.narrationProtocol(mode)` | `output.narration` | OUTPUT | 92 | | 同 Legacy 原文（online 为空 → 跳过 reason=empty） |
| `LanguageModeRule.TEXT` | `language.mode` | VOICE | 93 | | 同 Legacy 原文 |
| `plfSuffix` | `voice.plf` | VOICE | 95 | | 同 Legacy（是否出现取决于 PLF 端口返回） |

拼接：7 个段按 priority 升序、`"\n\n"` 连接 → 与 Legacy `listOf(foundation, protocol, tagProtocol, narrationProtocol, languageMode, plfSuffix).filter{notBlank}.joinToString("\n\n")` 的顺序与分隔符一致。

其余所有内容**未迁移、逐字节相同**：历史消息读取与格式化、`【参考资料】` 边界块（archive 备注 / 自然运行时上下文 / 自定义 runtime / 上一轮形态 / 上一轮要点 / 模板 runtime）、`【用户本轮消息】`、手动上下文上限裁剪、所有可选上下文（Memory V2 / 印象 / 关系 / 知识库 / 群背景 / 摘要）、用户提示词槽位、PLF、提示词模板/custom 设置，全部保持 Legacy 逻辑原样。

## 二、V2 与 Legacy 的逐项差异（默认模板路径）

| # | 位置 | Legacy（0.6.0） | V2（flag=true） | 原因 / 测试 |
|---|---|---|---|---|
| 1 | system 里的输出协议标题 | `【回复格式】` | `【私聊回复格式】`（取 `OutputContract.PRIVATE.title`） | 统一契约标题；`allThreeModesProduceValidLayoutInBothEngines` |
| 2 | system 里的字段列表 | 4 字段：`必须先依次输出【状态】【心情】【位置】【本轮简述】` | 10 字段：`必须先依次输出【状态】【心情】【位置】【私聊回合状态】【当前主线】【用户本轮作用】【本轮承接】【本轮新增推进】【主线状态】【未收束事项】`（由 `OutputContractRenderer.renderFields` 生成） | M1-C 要求统一 10 字段、只注入一份协议；`v2InjectsExactlyOneUnifiedContractAndLegacyStillHasTwo` |
| 3 | 字段说明 | Legacy 默认协议只写 4 个字段的字数上限 | 统一契约逐字段给出说明 / 字数上限 / ENUM 允许值：`用户本轮作用` 12 个取值、`主线状态` 5 个取值（此前只存在于固定 10 字段长协议里，默认路径从未告诉模型） | 契约驱动；同上测试 |
| 4 | 「即使本轮没有明显变化…」句 | “必须填写这四项：状态…；心情…；位置…；本轮简述…” | “必须填写全部字段：状态…；心情…；位置…；其余字段按实际填写，不得省略；没有未收束事项时写‘无’。” | 改为 10 字段口径 |
| 5 | 示例 | 4 字段示例（含【本轮简述】） | 10 字段示例（含【私聊回合状态】6 子字段示例值） | 与 10 字段协议一致 |
| 6 | online 段数规则首行 | “线上模式仍然必须先输出【状态】【心情】【位置】【本轮简述】，但禁止输出【旁白】” | “线上模式仍然必须先输出上述字段，但禁止输出【旁白】” | 去重（不再重复字段列表） |
| 7 | 尾部 `【输出要求】`（最后一条 user 消息） | 完整 10 字段协议（首行必须是【状态】+ 10 字段链 + 完成后输出旁白/台词） | `PrivatePromptContractText.TAIL_POINTER`：`【输出要求】\n严格按 system 消息里【私聊回复格式】规定的字段顺序输出全部字段，再输出可见内容；字段只写短词组，不要写成句子。` | 协议只注入一份（定义在 system）；消息条数与角色顺序不变 |
| 8 | 协议去重后模型输出 | 模型会同时看到 4 字段（system）与 10 字段（尾部），通常跟尾部 → 实际输出 10 字段 | 模型只看到一份 10 字段定义 → 输出 10 字段；旧模型若仍只输出 4 字段，`OutputContractParser` 仍可解析并用安全默认（不明/继续/空） | M1-A 兼容 |
| 9 | system 全文 | 基线 | 除 tagProtocol（#1–#6）外其余段逐字节相同（foundation/behavior/protocol/narration/languageMode/PLF） | `legacyAndV2KeepTheSameLayerMarkersInSystem`、`bothEnginesShareIdenticalHistoryReferenceContextAndMessageLayout` |
| 10 | messages 条数 / 角色顺序 | 基线 | **完全一致**（system + 历史 + 参考资料? + 用户本轮消息 + 输出要求）；仅最后一条内容不同（#7） | 同上测试 |

## 三、V2 与 Legacy 的差异（自定义模板路径）

| # | 场景 | Legacy | V2 | 说明 |
|---|---|---|---|---|
| 11 | 自定义模板 + 未自定义 protocol 模块 | `【用户自定义表达补充】\n<固定10字段长协议渲染>\n\n【应用固定输出协议，必须优先遵守】\n<同一份固定10字段长协议再渲染>`——同一协议出现两次 | 只注入一份统一 10 字段协议（`PrivatePromptContractText.unified`），不再出现「用户自定义表达补充 / 应用固定输出协议」两段 | 去重；`customTemplateIsPreservedUntouchedAndUsedByBothEngines` |
| 12 | 自定义模板 + 自定义 protocol 模块（`_custom=true`） | `【用户自定义表达补充】\n<自定义协议>\n\n【应用固定输出协议，必须优先遵守】\n<旧 10 字段长协议>` | `【用户自定义表达补充】\n<自定义协议>\n\n【应用固定输出协议，必须优先遵守】\n<统一 10 字段协议>` | 固定协议换成统一契约（字段定义唯一来源） |
| 13 | 写作规则长文本（`PromptModuleDefaults.privateOutputProtocol` 里的【本轮写作规则】【话题优先级与终止】等） | 在自定义模板路径的固定协议里出现 | **不再注入**（默认路径 Legacy 本来也没有） | 已登记的待评估事项（见 §三·附）；本次不重新引入旧协议、不扩大迁移范围 |
| 14 | 自定义模板本身 | 原样渲染（`_custom`、`_version` 不变） | 同左（测试断言 `isPromptTemplateCustom` 仍为 true、模板原文未被覆盖） | 保留用户自定义 |

### 附：自定义模板差异——待评估事项（登记）

- `PromptModuleDefaults.privateOutputProtocol` 中的**写作规则长文本**（如【本轮写作规则】【话题优先级与终止】等章节），在 **V2 自定义模板路径下不再注入**（V2 统一协议只保留字段契约 + 排版/段数规则 + 示例）。
- 该差异明确登记为**后续待评估事项**（后续里程碑决定是否把这些写作规则拆到 persona/behavior 段或独立段再评估恢复）。
- 本次提交**不重新引入旧协议**（不把旧 10 字段长协议再塞回 V2），也**不扩大迁移范围**。

## 四、开关与回退

- `prompt_engine_v2_enabled` 默认 **false** → 走 Legacy 代码，输出与 0.6.0 逐字节一致（`legacyIsDefaultAndNoReportIsProduced`、`switchingFlagBackToLegacyRestoresByteIdenticalLegacyOutput`）。
- 开关打开 → `systemContent` 来自 V2 组装（7 段），同时生成 `PromptAssemblyReport`（`lastAssemblyReport` + `onAssemblyReport` 回调，默认 no-op；只含段 id/分类/优先级/字符数/估算 token/跳过原因/hash，不含任何正文与用户内容——`assemblyReportIsGeneratedInRealPrivatePathAndLeaksNoContent`）。
- 回退：把开关设回 false 即恢复 Legacy；代码上 Legacy 路径保留完整（同一 build() 内的 else 分支），无需改代码。

## 五、静态兼容性检查（M1-C 本轮）

- **数据库**：未修改任何 `.sq` / `.sqm`，未新增 migration（schema 仍为 35，34 个迁移文件）；未改任何 backup/snapshot/导出相关代码。
- **设置**：只新增 `prompt_engine_v2_enabled`（默认 false）一个键；其余设置键读写不变；模板 `_custom`/`_version` 语义不变。
- **旧引擎**：`buildDefaultTagProtocol`、`PromptModuleDefaults`、`PromptTemplates`（VERSION 仍 41）、`PromptRender`、`PromptPlaceholderRegistry` 未动。
- **群聊**：`GroupPromptAssembler` 未动。
- **Memory V2 / 人设 / 关系 / PLF / 知识库**：未动各自业务逻辑；组装器的可选上下文读取代码未动。
- **行为开关**：V2 只在私聊 `PrivatePromptAssembler.build` 中按 flag 选择；默认关闭，正式用户无感。
- **备份兼容性（静态检查结论，非实机验证）**：
  - Schema 未改变，仍为 35（未新增或修改 `.sqm`/`.sq`）。
  - 备份格式、导入导出逻辑未改变（本提交未触碰任何备份/恢复/快照代码）。
  - 静态检查未发现明确的不兼容因素。
  - **实机覆盖安装和备份恢复尚未验证**（本轮未执行实机克隆/覆盖安装/恢复测试；仅取了正式版数据的只读快照用于留档）。
  - 不得将上述静态兼容性检查表述为「实机恢复测试通过」；实机覆盖安装与备份恢复验证仍待后续单独执行。
