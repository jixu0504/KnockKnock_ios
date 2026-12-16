# M1-D-A 群聊 OutputContract 统一与协议去重 —— 差异报告

- 阶段：M1-D-A（仅协议文本 + 测试；**未迁移生产 Assembler、未启用 V2、未改 Parser**）。
- 基线：M1-A `4cc8301` / M1-B `cbe5501` / M1-C `bb9dfca`（当前 HEAD）。
- 新增文本：`shared/src/commonMain/.../prompt/contract/GroupPromptContractText.kt`
  - `unified(mode, settings)` —— 群聊回合状态字段定义唯一权威文本（`OutputContract.GROUP` 经 `OutputContractRenderer.renderFields` 渲染 + 全部群聊专属规则）。
  - `checklist(mode, settings)` —— 去重后的尾部 `【本轮输出检查清单】`（不再复述字段定义，只指向 system【群聊回复格式】）。
  - `DIRECTOR_NARRATION_CONSTRAINT` —— 原在 `GroupPromptAssembler` 里的【导演群聊旁白约束】，供 V2 协议统一携带。

## 一、与 Legacy 群聊协议的逐项差异（V2 文本 vs Legacy `groupOutputProtocol` + `outputChecklist`）

| # | 项目 | Legacy（0.6.0） | 新统一文本（GroupPromptContractText） | 说明 |
|---|---|---|---|---|
| 1 | 字段定义出处 | `groupOutputProtocol` 手写 7 标签说明；`outputChecklist` 再写一遍字段顺序（**两处重复**） | `unified` 中由 `OutputContract.GROUP` → Renderer 生成（**仅一处**）；`checklist` 只写「回合状态字段一律按 system 中【群聊回复格式】规定的顺序与取值输出（本清单不再重复字段定义）」 | 消除双份字段定义 |
| 2 | 字段顺序/字数/枚举 | 手写；`当前主线/本轮承接/本轮新增推进` ≤20 字、`下轮焦点` ≤60 字、`用户本轮作用` 13 值、`主线状态` 4 值 | 同一份内容改由契约生成：每字段附 `description`、`maxChars`、ENUM 允许值 | 值本身一致（见 §二核对） |
| 3 | 标题 | `【群聊回复格式】` | `【群聊回复格式】`（= `OutputContract.GROUP.title`） | 不变 |
| 4 | 首行要求 | 「必须先输出【群聊回合状态】，随后依次输出【当前主线】…【下轮焦点】」 | `- 第一行必须是【群聊回合状态】。` + Renderer 的「必须先依次输出【群聊回合状态】【当前主线】…【下轮焦点】，每个标签恰好一次…」 | 等价、更明确 |
| 5 | 群聊专属规则 | 成员发言体（`【发言人: 发言标识】`+`【心情】2~6字`+台词）、`【成员心情】` 聚合格式、心情归属/差异/不计段数、发言标识照抄规则、每人必须发言段数、长度按作用分配、成员表达功能差异化、旁白规则（online/offline）、正确/错误示例、禁止成员名人/昵称代替标识 | **全部保留**（措辞与 Legacy 一致；段数/字数仍来自 settings） | 见 §四 |
| 6 | 导演群聊约束 | 不在 `groupOutputProtocol` 内，而是在 `GroupPromptAssembler` 的 `narrationProtocol` 追加块【导演群聊旁白约束】 | 新增 `DIRECTOR_NARRATION_CONSTRAINT` 常量（原文照搬），并在 `unified("director", …)` 末尾追加 | 为 M1-D-C 做准备：V2 时导演约束随协议段带入，系统不再在 narration 段重复追加 |
| 7 | 尾部清单 | `GroupPromptTexts.outputChecklist`：手写字段要求 + 成员体 + 台词纯净 + 段数/字数 + 旁白要求 | `checklist`：去掉字段要求（改指针），其余（成员体/台词纯净/段数/字数/旁白）**原样保留**；平台标题仍为 `【本轮输出检查清单】` | 字段定义只剩一处 |
| 8 | 模板占位符 | Legacy 协议经 `PromptRender.applyTemplate(grpReplacements)` 渲染 `{{...}}` | 新文本直接用 `settings` 数值拼装，**不含任何 `{{...}}` 占位符**（测试断言无残留） | M1-D-C 接入时不需要再走 `applyTemplate`（或可透传无害） |
| 9 | 4 模式 | online / offline / director / auto（auto 用 `TAG_GROUP_AUTO`，协议本身按 `mode` 走 online/offline 分支） | `unified(mode, …)` 按 `mode`：online 禁止旁白；offline/director 允许旁白；director 追加导演约束 | auto 轮次 M1-D-C 传入的 mode 为实际 mode（online/offline/director），与 Legacy 一致 |
| 10 | Legacy 状态 | Legacy 文本（`PromptModuleDefaults.groupOutputProtocol` / `GroupPromptTexts.outputChecklist`）**未改动**（仅在函数 KDoc 注明权威来源已迁到 GroupPromptContractText，不改任何字符串） | — | Legacy 在 V2 未启用时仍是生产文本；Golden 锚点（`SourceFragments.groupOutputProtocol*`）与 `GroupPromptSnapshotTest` 金样未动 |

## 二、OutputContract.GROUP 字段核对结果（未修改契约）

| 字段 | label | 类型 | 上限 | 默认 | 允许值 | 与 Legacy 群聊协议对照 |
|---|---|---|---|---|---|---|
| groupTurnHeader | 群聊回合状态 | MARKER | — | — | — | ✅ 一致（首行小节头） |
| threadTopic | 当前主线 | TEXT | 20 | "" | — | ✅ 一致（≤20 字） |
| userTurnType | 用户本轮作用 | ENUM | 6 | 不明 | 提问/情绪表达/邀请/亲密邀约/亲密接触/成人互动请求/确认/拒绝/选择/补充/转题/**无用户发言**/不明（13 值） | ✅ 一致（含群聊独有 `无用户发言`） |
| turnAnchor | 本轮承接 | TEXT | 20 | "" | — | ✅ 一致 |
| turnAdvance | 本轮新增推进 | TEXT | 20 | "" | — | ✅ 一致 |
| threadStatus | 主线状态 | ENUM | 6 | 继续 | 继续/等待用户/已收束/已转题（4 值，**不含 `不确定`**） | ✅ 一致 |
| nextFocus | 下轮焦点 | TEXT | 60 | 无 | — | ✅ 一致（≤60 字；已收束/已转题时写「无」） |

结论：**未发现需修改 `OutputContract.GROUP` 的明确错误** → 本阶段未改 `OutputContract.kt`。

## 三、被去重的重复文本清单

| 重复项 | 原位置 | 处理 |
|---|---|---|
| 回合状态 7 字段的顺序与含义 | `PromptModuleDefaults.groupOutputProtocol` 的「必须先输出【群聊回合状态】，随后依次输出【当前主线】…【下轮焦点】」+ 各字段说明 | 新 `unified` 中由 Renderer 从契约渲染（唯一一份）；Legacy 文本保留不动 |
| 回合状态 7 字段的再次要求 | `GroupPromptTexts.outputChecklist` 第 2 句「第一行必须是【群聊回合状态】。必须依次输出【当前主线】…【下轮焦点】。」 | 新 `checklist` 改为指针句（不再枚举字段）；Legacy 文本保留不动 |
| 回合状态字段说明中的「当前主线/本轮承接/本轮新增推进 ≤20 字」 | Legacy 的 `groupOutputProtocol` 与 `outputChecklist` 两处都写 | 新 `unified` 由 Renderer 从契约 `maxChars` 生成（每字段只出现一次说明）；`checklist` 无 |
| 导演旁白约束（【导演群聊旁白约束】） | `GroupPromptAssembler.assemble` 的 `narrationProtocol` 追加块（与协议分离） | 抽为 `GroupPromptContractText.DIRECTOR_NARRATION_CONSTRAINT` 常量并在 `unified("director")` 内自带（M1-D-C V2 用；Legacy 路径不动） |

保留下来的重复（有意保留、非字段定义）：`unified` 的【正确格式示例】/【不要使用的格式】里的标签示例、checklist 的成员体与台词纯净规则（与协议中的群聊专属规则属不同层级：协议=规则，checklist=生成前自检，Legacy 亦如此）。

## 四、保留的群聊专属规则清单（新 `unified` 中逐条存在）

1. 稳定成员 ID：`发言标识必须完全照抄当前成员资料中的标识，不得用成员名字、昵称、群名或编号代替。`
2. `【发言人: 发言标识】` 格式、每条台词前单独一行、每次发言重复标签。
3. `【心情】2~6 字`、每条成员发言先【心情】再台词、心情不是性格标签、心情变化要有理由、成员心情有差异、心情不计入段数和字数。
4. `【成员心情】` 聚合行格式 `标识=心情`，分号分隔 ≤60 字。
5. 每位当前成员必须发言、各自 `{speechMin}~{speechMax}` 段、每段 `{msgMin}~{msgMax}` 字、不得遗漏成员/用旁白代替。
6. 长度按作用分配、每位成员分配不同表达功能。
7. 旁白规则：online 禁止旁白；offline/director 旁白 `{narSegMin}~{narSegMax}` 段、每段 `{narMin}~{narMax}` 字、至少一段、单独一行【旁白】、旁白服务于紧邻台词、禁止占位旁白；成员台词只能写说出口的话。
8. 正确格式示例 / 不要使用的格式（`anby：台词`、`安比：台词`、`【成员1anby】台词`、`【发言人：安比】台词`）。
9. 历史示例说明（历史中的「成员名：台词」仅供理解）。
10. 导演群聊旁白约束（director 模式）：见 `DIRECTOR_NARRATION_CONSTRAINT`。

## 五、Parser 边界（未改动）

`GroupReplyParser`、`OutputContractParser`、`DefaultReplyCodec`、`AIService.parseScriptResponse` 均未修改。群聊回合状态字段后续继续由既有 GROUP 契约 + `OutputContractParser.parseGroup` 路径处理，成员发言体继续由 `GroupReplyParser` 处理（两职责不合并）。

## 六、测试

新增 `shared/src/commonTest/.../prompt/contract/GroupPromptContractTextTest.kt`（10 条）：
- `fieldsComeFromOutputContractNotAHandWrittenCopy`（字段来自 Renderer、契约标题、ENUM 允许值来自契约）
- `fieldOrderMatchesContractOrder`
- `groupOnlyEnumValuesAreComplete`（含 `无用户发言`；不含 `不确定`；`下轮焦点` 默认 `无` 及 60 字规则）
- `fieldDefinitionAppearsExactlyOnceAcrossProtocolAndChecklist`（unified 中「必须先依次输出」唯一；checklist 无字段顺序与字段标签；checklist 标题与指针句）
- `memberSpeechFormatRulesAreStillPresent`（发言人标签、心情 2~6 字、先心情后台词、成员体/台词纯净/示例）
- `stableMemberIdRulesAreKept`
- `directorGroupConstraintsAreKept`（director 含、online/offline 不含）
- `modeVariantsDifferOnNarrationRules`
- `segmentCountSettingsRenderIntoProtocolAndChecklist`（settings 段数/字数渲染进协议与清单）
- `noUnresolvedTemplatePlaceholdersInProtocolOrChecklist`

既有测试保持未改动：`GroupPromptSnapshotTest`（既有 2 失败不变）、`TempGroupPromptTest`（既有 2 失败不变）、`GroupPromptAssemblyTest`、`GroupTaggedReplyParserTest`、`GroupRuntimeContextTest`、`GoldenPromptTest`（`PromptModuleDefaults.SourceFragments` 未动，仍通过）。

## 七、影响与回滚

- 生产代码路径**未接入**新文本：`prompt_engine_v2_enabled` 仍默认 false，`DefaultGroupPromptAssembler` 未改（只增 KDoc 注释）；`PromptModuleDefaults.groupOutputProtocol` / `GroupPromptTexts.outputChecklist` 字符串未变。
- 回滚：删除 `GroupPromptContractText.kt` 与其测试文件即可（无其它文件受影响）。
- 数据库/迁移/备份：零改动（schema 仍 35）。静态兼容性结论同 M1-C（未做/未声称实机验证）。
