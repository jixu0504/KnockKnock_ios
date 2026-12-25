# 敲敲 iOS 开发交接

更新日期：2026-12-21
交接对象：后续由 Codex 统一接管开发
本文件以当前开发 worktree、已提交代码和现有计划文档为依据。无法由当前代码或记录确认的事项标记为“待验证”。

## 1. 当前项目与版本

- 项目：敲敲 iOS，Kotlin Multiplatform + SwiftUI，仓库 `jixu0504/KnockKnock_ios`。
- 当前开发 worktree：`/Users/jackchen/.codex/worktrees/persona-editor-access/rhodeslink_ios`。
- 当前分支：`codex/interknot-ui`。
- 当前 HEAD：`7614610`（`feat(agenda): support confirmed cross-day rescheduling`）。
- iOS 项目版本：0.7.1，开发构建号 33。当前手机正式版此前核实为 0.7.1(32)，β 未安装；该核实是前序记录，交接时未重新连接设备验证。
- 主工作区路径：`/Users/jackchen/Codex/敲敲开发 workplace/rhodeslink_ios`，前序核实为 `main` 分支、HEAD `8f8a15f`。当前 worktree 列表及两处目录关系以 Codex 后续现场核查为准。

## 2. 接管时初始状态

接管开始时，主工作区在 `main` / `8f8a15f`，开发 worktree 位于上述 `.codex/worktrees/persona-editor-access` 路径、分支 `codex/interknot-ui`。当时发现 worktree `.git` 指针指向已失效的 Hermes 路径，且 `origin` fetch refspec 只包含 main，导致开发分支引用不可见。之后按用户授权修正了 worktree 指针并扩展 fetch refspec，拉取远端引用；未清理、回滚或覆盖原有开发修改。

接管期间核实手机正式版为 0.7.1(32)，测试副本未安装。初始开发记录指出 0.7.1 的私聊地点/活动标题栏功能代码存在，但受到 V2 设置门控影响而未展示。

## 3. 接管期间完成的工作

### 分支与构建环境

- 修复开发 worktree 的 `.git` 指针，重新指向主仓库对应的 worktree 元数据。
- 将 `remote.origin.fetch` 改为跟踪全部远端分支并执行 fetch，使 Codex 能发现开发分支。
- 记录构建环境要求：Gradle 8.10.2、JDK 21；系统 JDK 25 与该 Gradle 版本不兼容。仓库无 `gradlew`。
- 既有 Kotlin/Native 测试 XML 报告写出异常，历史验证采用直接运行 `shared/build/bin/macosArm64/debugTest/test.kexe`。此问题尚未解决。

### 私聊活动展示与活动识别

- 移除只读私聊活动标题查询对 `prompt_engine_v2_enabled` 的依赖；查询失败时按数据源分段降级，保证私聊有状态行，群聊和不存在会话仍不显示该状态。
- Swift 桥接侧增加回调单次恢复保护、超时和有限重试。
- 自然语言活动识别增加有效分句处理：转折后优先、剔除否定分句、扩充活动结束表达；动作结束后仅交代地点时可记录停留/到达；避免把第三人称活动归到角色本人。
- 主动消息忙碌判定不再受 V2 开关短路影响。

### 私聊约定跨日改约

- 支持当前私聊里唯一一条未过期约定从今天移到明天、从明天移到后天。
- 源日期写入可追溯取消事件，目标日期已有未过期约定时拒绝覆盖；两条事件在同一数据库事务中写入。
- 私聊提示及本机提醒扫描范围扩展到今天、明天、后天。
- 未实现多场安排、歧义追问、完整邀约状态机或新的通知队列；现有提醒仍依赖应用本机通知与系统调度能力。

### 其他审计结论

- 绳网公开动态的记忆注入按 `public/shared` 可见性过滤；模板要求不得复述私聊隐私。此前结构审计认为已有双层防护。
- 已发现观察到的聊天活动不结算精力/情绪；当前独立活动通过 `cause=solo_activity` 结算。是否将聊天活动纳入结算需要产品口径，接管期间未擅自修改。
- 版本对齐至 0.7.1(33)，用于避免低于手机正式版 0.7.1(32) 的构建版本。β 配置独立 Bundle Identifier `com.xsbcjx.knockknock.beta`、独立数据容器和名称“敲敲β”；此前只验证构建，未安装。

## 4. 当前实际进度

- 0.7.1 私聊活动标题栏缺失问题已在代码中修复并有回归测试。
- 活动识别和隐含转场已补强，但仍是本地中文规则，复杂表达可能漏判或误判。
- D4 日程处理完成了有限的跨日改约能力；该项不代表 0.7.1 的邀约识别待办整体完成。
- D5 本机提醒和主动消息已有一部分实现；锁屏、系统终止、账号/权限变化、低电量等真机验收仍待做。
- D6 标题栏与对话活动支持已经实现；长名字、跨行、过期刷新及真实模型生成日记/记忆一致性尚未实机验证。
- 0.8 路线图仍是规划，不得视为已实现。精力/情绪结算、角色编辑、语义行为等仍需按计划逐项设计和验收。

## 5. 关键文件

- `shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/domain/automation/ConversationActivity.kt`：私聊活动识别、标题状态读取及活动判定。
- `shared/src/appleMain/kotlin/com/rhodes/privatechat/shared/iosbridge/AutomationBridge.kt`：Swift/Kotlin 活动状态桥接及主动消息日程状态。
- `ios/KnockKnock/Features/Chat/ChatView.swift`：私聊标题状态加载、超时和有限重试。
- `shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/domain/automation/NewEriduAgenda.kt`：本地中文邀约识别、确认、改约、取消、跨日移动和私聊提示。
- `shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/domain/automation/AutomationTiming.kt`：约定提醒时间计算。
- `shared/src/commonMain/sqldelight/com/rhodes/privatechat/shared/db/CharacterStateEvents.sq`：约定提醒查询范围。
- `shared/src/commonMain/kotlin/com/rhodes/privatechat/shared/domain/automation/IndependentLife.kt`：独立活动、冲突避让及中断后重排。
- `shared/src/macosTest/kotlin/ConversationActivity071Test.kt`：活动标题与识别回归测试。
- `shared/src/macosTest/kotlin/Agenda071Test.kt`：约定、冲突与跨日改约测试。
- `ios/KnockKnock.xcodeproj/project.pbxproj`、`scripts/build-beta.sh`：版本和 β 构建配置。
- `docs/0.7.1.md`：0.7.1 计划和验收记录，仍有未完成项。
- `docs/KnockKnock-0.8-roadmap.md`：0.8 路线图。
- `AGENTS.md`：仓库开发规则（路径在工作区根目录与仓库内可能不同，Codex 接管时请检查实际文件）。
- `docs/agent-handoff/task-backlog.md`：前序曾读取到该工作区待办；当前开发 worktree 未找到该文件，具体所在路径待验证。

## 6. 重要技术决策

- 活动标题是只读界面状态，不能受提示词引擎开关影响；查询局部失败应降级，不应使私聊状态整行消失。
- 活动和约定识别不调用额外模型、不轮询、不新增后台定时器；保持本地规则和已有数据库结构，减少耗电与数据迁移风险。
- 对歧义、否定、多地点、多时间和冲突优先不写入，避免把推测变成持久化事实。
- 跨日移动保留源日取消事件以停止旧提醒并保留历史；目标冲突时拒绝覆盖。
- 活动、记忆、日记、绳网和主动消息的一致性不能靠单一文本字段推断；需要分别核对上下文权限、可见性、时间窗口与去重。

## 7. 架构与安全约束

- 保留 KMP 共享业务逻辑、SQLDelight 本地数据库和现有 SwiftUI 结构；未经明确设计与验收，不新增表或重做架构。
- β 必须使用独立 Bundle Identifier、签名/容器和应用名，不得访问或修改正式版数据库；无法确认隔离时禁止真机安装。
- 正式版覆盖安装须逐次取得用户许可；不得卸载或覆盖正式版，也不得访问正式版数据库或备份。
- 不擅自切分支、提交、推送或执行破坏性 Git 操作。接管阶段结束后，由 Codex 按其后续授权处理。
- 不把计划文档中的勾选或历史记录当作当前事实；结合代码、测试和设备状态复核。
- 不把 API Key、凭据或私人数据库信息写入文档、日志或提交。
- 不使用付费模型，除非用户另行明确授权。

## 8. 测试记录

- 最近一次活动/约定工作验证记录：`Agenda071Test` 专项 5 项通过；完整 Kotlin/Native 测试共 1420 项，1413 通过、7 失败。前序记录称这 7 项与既有历史失败一致。本交接轮未重新运行测试；应由 Codex按项目要求复核失败名称及基线。
- 既有记录的更早测试总数曾为 1419 项、1412 通过、7 失败；这是新增测试前的历史数字，不应与当前 1420 项结果混为一谈。
- β 版本曾成功构建为 0.7.1(33)，只构建未安装。此构建验证早于最新跨日改约提交；最新提交之后是否重新生成 β 包待验证。
- 未做本轮真机测试、发布包验证、付费模型测试或正式版安装。
- `Gradle` XML 报告写出异常是已知工具问题；以直接运行生成的 `test.kexe` 输出作测试证据，并保留实际失败输出。

## 9. 未完成任务

### 0.7.1

- D3：完整识别提议、确认、改约、拒绝和真实离场；跨日、多段、交通时间、历史时段保留及冲突后重排。本轮只增加有限跨日移动。
- D3：地区知识包、职业/场所相容性、移动耗时、互动中途切换、群聊参与证据，以及私聊、日记、主动消息、绳网一致性验证。
- D4：时间/地点歧义确认、同日多场、单独控制、变更通知和撤销，地区扩充与全角色身份映射。
- D4/D5：提醒注册、改约/取消撤销同步、过期消息不补发等完整通知队列工作；真机验证冷启动、锁屏、系统终止、网络中断、勿扰、低电量和账号/权限变化。
- D6：实机检查长名字、状态换行、到期刷新；验证真实模型生成的日记和记忆是否准确反映活动。
- 性能至少 30 对样本的门槛验收、全量复测与发布准备；召回率/真机耗时、印象、独立活动、人设卡等清单项见 `docs/0.7.1.md`。
- 产品确认观察到的对话活动是否以及如何结算精力/情绪。

### 0.8 及技术债

- 按 `docs/KnockKnock-0.8-roadmap.md` 依赖顺序推进：聊天边界、开关与诊断、角色编辑、语义行为、记忆、角色生活、相处习惯和贯穿验收。
- `docs/agent-handoff/task-backlog.md` 中列出的 UI 术语清扫、golden 金样、PrivacyInfo、实机长跑、自动内容观测和 Android 对齐事项需重新定位与核验；该文件当前 worktree 路径未找到。
- 观察活动对情绪/精力的影响、模型生成结果质量、角色删除后的关联数据清理、完整地区/身份映射、iOS 通知在系统终止后的恢复仍有风险。

## 10. 建议 Codex 的执行顺序

1. 先核对主工作区、全部 worktree、远端分支和当前 HEAD；确认本文件及任何用户修改均保留。不要自动清理或覆盖。
2. 读取根目录及仓库内 `AGENTS.md`、`docs/0.7.1.md`、0.8 路线图，并核对本交接文件中路径和测试基线。
3. 直接运行 Kotlin/Native `test.kexe`，列出 7 项失败名称，与历史基线逐项对照；处理最新改动相关的失败，不把历史失败直接归为无关。
4. 审查跨日改约实现和提醒查询的日期边界、事务、冲突、取消/重放及同一会话多约定场景；补测试前先明确范围，不调用付费模型。
5. 继续完成 0.7.1 日程歧义与多场设计、通知队列和测试；逐项审计私聊、记忆、日记、绳网、主动消息的一致性。
6. 取得产品对聊天活动的精力/情绪结算口径后再实现，避免无依据地改写角色状态。
7. 真机工作前先核实 β 的 Bundle ID、签名、数据容器与手机安装版本；正式版覆盖安装必须另行逐次授权。

## 11. 当前 Git 与文件状态

交接检查开始时，开发 worktree 在 `codex/interknot-ui`、HEAD `7614610`，Git 工作区干净：无已暂存、未暂存或未跟踪文件；未发现仍在运行的 Gradle、`test.kexe` 或 `xcodebuild` 进程。未发现正在进行的构建或测试任务。

本交接轮只新增本文件，没有修改业务代码。写入后，`DEVELOPMENT_HANDOFF.md` 是当前开发 worktree 唯一预期的未跟踪文件，其用途是交给 Codex 的项目现状说明。没有提交、推送、切换分支、删除或清理任何内容。该 Git 状态记录对应文档创建前的现场；文档创建后的状态应显示本文件未跟踪，后续状态由 Codex现场复核。

## 12. 2026-12-24 长对话结构优化补充

- 本次现场复核：开发 worktree 为 `/Users/jackchen/.codex/worktrees/persona-editor-access/rhodeslink_ios`，分支 `codex/interknot-ui`，HEAD `f06845c`。工作区已有大量并行历史修改，本轮保留，没有提交、推送或清理。
- 已完成：审计默认提示词、旧自定义协议覆盖、段数重试、JSON/标签解析、`ai_json` 落库、Apple 桥接及 Swift UI 展示。私聊和群聊线下/导演模式不再要求固定旁白/台词配对；解析、落库和渲染保留段顺序。结构诊断只传片段类型和长度档位，不含正文。
- 最新 `:shared:macosArm64Test` 尝试为 107 项、4 项失败；4 项断言仍要求旧旁白/交叉规则或误判“不是完整回复模板”的标签说明。相关断言已更新，但当前 worktree 无根目录 `gradlew`、`android-oracle/gradlew` 缺 wrapper jar，且系统无 `gradle`，所以未能重跑。最终测试状态是待验证，不是通过。
- 三轮实机回复的原始模型文本未在本地可读；没有调用 GPT-6.2 Sol 或 DeepSeek V4.1 Flash，也没有 iOS UI/真机验证。不可声称已经证实三轮形状来自模型、提示词或 UI，也不可声称长对话体验已由真实模型改善。
- 后续：恢复/提供受信任 Gradle 分发后跑完整共享层回归；若通过，检查 V1/V2、线下/导演及自定义模板协议覆盖；随后在隔离合成会话、固定上下文下对两个模型做原始响应与最终 UI 对照，再决定是否需继续调整历史格式或风格锚点。任何付费调用按用户授权要求执行。
- 专题证据见 `docs/长对话人格漂移与回复结构根因审计.md`、`docs/人格风格稳定机制设计.md`、`docs/长对话对照实验报告.md`、`docs/长对话人格稳定性专项开发实施报告.md`、`docs/回归测试与实机验收报告.md`、`docs/剩余技术债及模型能力限制.md`。

## 13. 2026-12-24 最新长对话结构验收

- 使用 `/Users/jackchen/gradle-8.10.2/bin/gradle` + JDK 21 重新链接并运行共享层；Gradle 统计 `1518 tests completed, 4 failed`。直接运行 `shared/build/bin/macosArm64/debugTest/test.kexe --ktest_logger=SIMPLE` 得到相同的 4 项失败集合，避免 XML 报告写入 NPE 造成误判。
- 4 项失败为既有 `TempGroupPromptTest` 两项与 `MemoryParsePromotionTest` 两项（临时群关系映射、记忆限定词、L3 稳定性 Oracle 口径），与本专项回复结构修改无关；自由片段、旧 JSON 顺序、内容重试、长对话 500 轮装配、Apple 桥接和 Golden 测试通过。
- 新增 `PromptCacheLayerTest.shippedRuntimeTemplatesDoNotReintroduceRetiredPrivateShapeRules`，确认生产默认入口不含首段/末段/交叉/强制旁白规则；旧固定结构文本仅在 Archived/Golden 历史材料中保留。
- 真正的 GPT-6.2 Sol / DeepSeek V4.1 Flash 原始响应、同上下文对照、iOS UI 自动化和真机长测仍未完成。不要将本次离线结果写成真实模型人格已改善。
- 已用 `xcodebuild` 对 `generic/platform=iOS` 做未签名 ARM64 构建，`BUILD SUCCEEDED`；仅证明编译链路通过，不代表已签名、安装或完成真机验收。

## 14. 2026-12-24 正式版覆盖安装验收

- 正式 target build number 从 41 升至 43；Beta target 保持原值，未构建或安装 Beta。
- 使用 JDK 21 + Gradle 8.10.2 重新链接 `Shared.framework`，成功。
- 使用正式 scheme `KnockKnock`、Release 配置归档并导出 IPA：
  `/Users/jackchen/Downloads/通讯终端相关/敲敲-0.7.1-43.ipa`。
- IPA 已核验：Bundle ID `com.xsbcjx.knockknock`，版本 `0.7.1 (43)`，开发签名团队 `7PPJKDAPJZ`。
- 覆盖前正式版备份：`/Users/jackchen/Downloads/敲敲-覆盖前备份-20261224`，SHA256 为 `98412207236bb180b60c0ce85c676ee9c32af9b553d3da1f2306c6ce4d6b2b73`，SQLite `integrity_check=ok`。
- 已覆盖安装到 UDID `00008150-001055D23EF3401C` 的 iPhone 17；安装后设备报告为正式版 `0.7.1 (43)`。
- 安装后只读导出 appDataContainer 并与备份比较：`user_version=39`、`integrity_check=ok`；核心表数量一致（chat_sessions 54、chat_messages 5105、character_definitions 67、operators 70、character_state 70、character_state_events 4152、diaries 55、impressions 30、knowledge_bases 1、knowledge_base_chunks 34）。
- 当前分支仍为 `codex/interknot-ui`；本文件及工作区历史修改尚未提交，提交前需排除构建产物、备份和私密数据。

## 15. 提交状态

- 已创建本地提交 `b1a8b8c`（`Ship 0.7.1 prompt stability and production build`），包含源码、测试、设计/审计文档及本次正式构建号调整；未包含 IPA、备份或 UI 演示构建产物。
- 当前工作区只剩未跟踪的 `artifacts/KnockKnock-UI-Demo-20261222/` 构建产物目录，未纳入提交。
- `git push origin codex/interknot-ui` 因当前环境无法读取 GitHub 凭据而失败（`could not read Username ... Device not configured`）；代码已安全保留在本地提交，待 GitHub 凭据/连接恢复后重试。
- 2026-12-24 重试已定位为双重环境阻塞：`~/.config/gh/hosts.yml` 存在 GitHub 登录配置，但 macOS Keychain 没有可返回给 Git 的 github.com 凭据；随后 `git ls-remote` 又返回 `Could not resolve host: github.com`。因此当前无法安全推送，不能把失败伪装成成功。恢复 GitHub 网络/DNS 与凭据后，执行 `git push origin codex/interknot-ui` 即可推送本地提交 `4683597`。

## 16. 2026-12-25 剧情时间解耦与工作区访问修复

- `PrivateTurnState` 的 `sceneTime` / `sceneTimeBasis` 使用默认值兼容旧存档；现实消息时间仍由 `ChatClock` 记录，导演/线下 Prompt 只将其作为元数据注入。
- `SceneTimePolicy` 已收紧为保守本地规则：计划、假设、提问、转述、否定、退出/重启/跨日和长时间间隔都不推进剧情；明确“进入/跳过/时间来到/天亮”等证据才更新，并只保存时间短语而不是整句用户文本。
- 专项 `SceneTimePolicyTest` 已通过；覆盖明确进入第二天、跳过时间、线上模式门控、否定/计划/提问/转述、旧状态反序列化、10 分钟/1 小时/跨午夜/24 小时/7 天间隔及重启恢复。
- 完整共享层重新链接并执行：1531 项，4 个已知历史提示词金样/导演规则断言失败；Gradle XML 汇总器仍有既有 SQLite 输出导致的 NPE，直接运行 `shared/build/bin/macosArm64/debugTest/test.kexe --ktest_logger=SIMPLE` 可绕过写出器。没有证据表明本次剧情时间改动引入新的失败。
- 工作区根因：Codex 配置保留了已废止的 `/Users/jackchen/Hermes/敲敲开发 workplace/rhodeslink_ios` 项目登记，而实际仓库已经迁至 `/Users/jackchen/Codex/敲敲开发 workplace/rhodeslink_ios`，活动 worktree 为 `/Users/jackchen/.codex/worktrees/persona-editor-access/rhodeslink_ios`。已移除失效项目登记，并为两个有效路径加入 trusted 配置。
- 新增仓库级 `AGENTS.md` 固化 canonical path、共享 worktree 写入规则、`.git` 指针检查及禁止用 `chmod/chown/reset/删除锁文件` 绕过权限问题。当前目录和 `.git` 元数据均由 `jackchen:staff` 拥有且可写。

## 17. 2026-12-25 模式切换衔接

- 新增 `ModeTransitionPolicy`：私聊和普通群聊切换模式时生成一次性内部衔接资料。它明确“模式只改变表达表面，不推进剧情时间、不重置地点/活动/话题/关系/情绪”，并带入已持久化的剧情状态与未完成事项。
- `SessionListBridge.updateMode` 与 `GroupChatBridge.setGroupMode` 现在都会写入 pending transition；下一轮 Prompt 通过 `TRANSITION_NOTICE` 或应用拥有的参考资料块注入。自定义模板即使省略占位符，也会收到一次回退注入；不会重复注入默认模板已有的占位符。
- 私聊失败/取消时保留“模式切换衔接”以供重试；成功落库后清除。继续/重说等其他一次性指令仍按原逻辑清除。普通群成功回复后清除 pending transition。
- 新增 `ModeTransitionPolicyTest` 及 `PrivatePromptEngineDualTest.modeTransitionIsInjectedOnceAndCustomTemplatesGetFallbackBridge`。专项命令（JDK 21 + Gradle 8.10.2，临时 `GRADLE_USER_HOME=/private/tmp/knock-gradle`）`BUILD SUCCESSFUL`，10 项通过；`PrivatePromptEngineDualTest` 与 `SceneTimePolicyTest` 联合专项同样 `BUILD SUCCESSFUL`。
- 全量共享层回归：`1536 tests completed, 4 failed`；失败仍是既有 `GroupPromptSnapshotTest`、`HistoricalPromptAuditTest`、`GoldenPromptTest`、`PromptCacheLayerTest` 金样/导演规则断言，新增模式切换测试通过，较本轮第一次全量尝试的 5 项失败少 1 项。Gradle XML 写出器仍有已知 NPE/写出异常，因此以测试执行计数和专项结果为准。
- 尚未运行全量回归、未构建 IPA、未安装真机、未推送 GitHub。本轮不涉及正式数据或付费模型。

## 18. 2026-12-25 取消发送时恢复输入

- 私聊和普通群聊在用户取消、角色尚无可见回复且输入框为空时恢复本轮文本；用户已输入的新草稿优先保留；已有可见回复时不重复回填。重说等带 `overrideText` 的内部发送不会回填。
- 增加发送代次校验，取消/完成后忽略已排队的旧回调，避免群聊旧流式文本或迟到完成回调污染新一轮发送；私聊同时保留时间线修订校验。
- 5 项 Swift 策略检查通过；Kotlin/Native `:shared:linkReleaseFrameworkIosArm64` 成功（当前共享层任务为 UP-TO-DATE）；正式 iOS target 的 `generic/platform=iOS` Release 编译成功。尚未执行真机 UI 取消/重发测试。
- iPhone 17 当前已配对，正式版为 `com.xsbcjx.knockknock`、0.7.1 (43)，数据容器可访问；尚未备份或改写设备数据。
- 当前有效 Apple Development 身份仅对应 Team ID `GL3H4V49VR`；现有正式 IPA/归档及项目配置对应 `7PPJKDAPJZ`。禁止用不同团队签名尝试覆盖，以免破坏同 Bundle ID 的安装/数据连续性。匹配证书/配置文件未恢复前，无法安全签名、导出可安装 IPA 或覆盖安装。
- GitHub API 已确认远端 `codex/interknot-ui` 仍指向 `f3e3c92717befc7c658e0630592df6fb2a53e5ba`。本轮更改尚未提交或推送；推送时应只纳入源代码、测试和文档，排除 `artifacts/KnockKnock-UI-Demo-20261222/`、IPA、设备备份和任何私密数据。
