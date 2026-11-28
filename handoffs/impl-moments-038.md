# 038 动态双任务：指定角色发动态 + 回复角色评论后续回

> 版本线：0.3.8（改版中）｜任务：A 新增「手动指定角色发送动态」/ B 修复「回复角色评论后角色不再回复」。
> 约束遵守：未改动 `DesignSystem/`、`Features/Chat/`、`Features/GroupChat/`；未改版本号；未改 prompt 模板正文（复用
> `PromptTemplates.get("moment")` / 用户自定义 moment 模板，只追加一条【本轮任务】user 消息注入「指定角色 + 引导语」）。

## 1. 根因（B）

- iOS `MomentsBridge.addComment` 只做「写 `moment_comments` + 回写 commentCount」，**没有任何 reply_turn 生成/入队**；
  唯一的 AI 互动钩子 `momentReplyHook` 只挂在 `publish`（T60）。
- `A7Glue.scheduleMomentReplies` 开头有守卫：`moment.operatorId != "user"` 直接 skip —— 即使把发布钩子复用到评论路径，
  用户在**角色发布的动态**下评论也不会调度回复。
- 因此「用户回复角色评论 → 角色再回复」在 iOS 侧完全不存在调度点（oracle `MainViewModel.commentOnMoment:2750-2807`
  的目标选择 + `momentReplyTurn(...)` + `armMomentReplies` 这一整段从未接线；`handoffs/impl-a7-glue.md §4.3` 曾列为待接，
  实际只落了发布路径）。
- 去重/幂等键**不是**本 bug 的原因：turn id = SHA-256(`momentId:operatorId:parentCommentId:sourceCommentId`)，
  `sourceCommentId` 是本次新评论 id，新评论天然得到新 turn；`getMomentReplyTurns("moment:$momentId")` 只用于「手动重试」，
  不参与去重。自检里连做两轮回复（同一 moment）验证了这一点。

## 2. 改动文件与要点

| 文件 | 改动 |
|---|---|
| `shared/src/iosMain/.../iosbridge/MomentsOperatorSupport.kt`（新） | `MomentsSelfTestLog`（NSLog `[RhodesLink][MomentsSelfTest]` + Application Support 落盘）；`OperatorMomentComposer`（复用 moment 模板 + 记忆/知识库上下文 + 真实 provider，2 次尝试 + 清洗）；`OperatorMomentFallback`（人设摘要 / 引导语兜底）；`MomentCommentReplyScheduler`（oracle commentOnMoment 目标：父评论作者 → replyToName → 动态作者 → 旁观者 `comment_bystander_min..max`；turn 生成 + arm） |
| `shared/src/iosMain/.../iosbridge/MomentsBridge.kt` | 新增 `publishAsOperator(operatorId, guide, imageId, onDone)` / `publishAsOperatorSync`；新增钩子 `commentReplyHook`（`addComment`/自检落库成功后调度续回）与 `operatorMomentHook`（文案生成）；`addComment` 抽出 `addUserCommentSync`；`validatePublishImage` 复用 |
| `shared/src/iosMain/.../iosbridge/A7Glue.kt` | `composeOperatorMoment`（真实 provider）；`onUserCommentAdded`（生产评论续回入口）；`debugRunMoments038SelfTest` / `debugCleanMoments038Fixtures`（038 自检 + 夹具清理） |
| `shared/src/iosMain/.../iosbridge/IosAppGraph.kt` | 注入三个钩子；`--moments-selftest` 在 T50 段之后**串行**追加 038 段；新增 `--moments-operator-selftest` / `--moments-operator-demo` / `--moments-operator-fixture-clean` |
| `ios/KnockKnock/Bridge/MomentsClient.swift` | `publishMomentAsOperator(operatorId:guide:imageId:)` 桥接 |
| `ios/KnockKnock/Features/Moments/MomentsView.swift` | 广场发布入口旁「指定角色发动态」入口（`KnockCapsuleIconButton`）；`OperatorMomentComposerView`（`KnockHeader` + `KnockSearchBar` + `KnockListRow`/`KnockRowAvatar` + 引导语 `KnockPanel` + 可选 `PhotosPicker` + 底部 `KnockPrimaryButtonStyle`）；`MomentImagePipeline`（发布器与角色发布共用的图片入库）；`SelfTestLog` 打点；截图钩子 `--knock-moment-operator` / `--knock-moment-operator-select` |

## 3. 行为语义

- **A（指定角色发动态）**：`isUserPost=false`、`operatorId/operatorName=该角色`；文案走真实 provider（`moment` 模板，
  `MOMENT_TRIGGER_TYPE=manual`），失败/空 → 兜底（有引导语用引导语；否则人设摘要 ≤60 字）；用户本人不可作为「指定角色」。
- **B（评论续回）**：用户评论/回复落库后，目标 = 父评论角色（优先 `operatorId`，比 oracle 的 `replyToName` 名字匹配更可靠）
  → `replyToName` → 动态作者（非用户动态）→ 旁观者 `1..3`（`dyn_<id>` 过滤）；帖主立即回，其余域层 10–30s 拟人延迟；
  `customPrompt` 与 oracle 一致留空（域层模板自带「回复用户最新评论」）。
- 未加 `autoAiEnabled` 门禁：与 oracle `commentOnMoment` 一致（该开关管的是主动内容/群自动轮次）。

## 4. 验证（本机模拟器 F53FCE54-…，iOS 27.2）

- 构建：`:shared:linkDebugFrameworkIosSimulatorArm64` BUILD SUCCESSFUL；`xcodebuild build` BUILD SUCCEEDED。
- `--moments-selftest`（= T50 段 + 038 段，真实 provider ali/qwen-plus）：
  - T50 `RESULT PASS`
  - 038 `RESULT PASS`（55 checks / 0 fail，三次复跑结果一致；`Q.dueInMs` 分别 28.3s / 11.7s / 16.3s，落在域层 10–30s 区间）
  - 关键证据：`A.provider.real | configured=true lastWasDemo=false`；
    `Q.schedule.delayed | dueInMs=16344`（用户在自己动态下回复角色评论 → 延迟到期后角色回复落库）；
    `P.reply.stored`（生产 hook + 真实 DelayedTaskLayer 执行）；连做两轮 `B`/`B2` 证明按「新评论」区分 turn。
  - 报告：`Application Support/moments-038-selftest.log`（另有 `t50-moments-selftest.log`），控制台 `[RhodesLink][MomentsSelfTest]`。
- 截图（最终二进制、深色）：`screenshots/knock-038-moments-square.png`（广场：角色「11号」AI 动态 + 与你互回的评论预览 +
  发布入口旁的角色发布键）、`screenshots/knock-038-moments-operator-panel.png`（角色选择器 + 引导语 + 底部「以「11号」的身份发布」）。
  演示夹具由 `--moments-operator-demo` 生成，`--moments-operator-fixture-clean` 清理；T50 夹具 `--moments-fixture-clean`。
- 自检入口：`--moments-selftest`（T50 段 + 038 段）/ `--moments-operator-selftest`（仅 038）/ `--moments-operator-demo`
  （保留真实模型生成的动态供截图）/ `--moments-operator-fixture-clean`。

## 5. 遗留风险 / 边界

1. **旁观者策略**：评论续回按 oracle 默认再拉 1–3 位旁观者回复（`comment_bystander_min/max`）；若产品只想「被回复角色回」，
   把两个设置改为 0 即可（逻辑已按设置读取）。
2. **兜底文案质量**：真实 provider 失败时，无引导语的角色动态正文 = 人设摘要截断（可读性一般，但保证有内容）。
3. **图片跨端**：角色动态图片沿用 T50 的 `\n[图片] media/...` 内容内嵌约定（Android 端会看到字面标记）。
4. **未接线**：角色动态发布后不触发「其他角色点赞/评论」（oracle `generateLikesAndComments`）；本卡范围外。
5. **设置快照**：`moment_comment` 的评论字数/上下文仍是 App 启动时快照（T56 既有行为）。
6. **自检时长**：038 段含真实 provider 与真实 10–30s 延迟分支，约 90–150s；`--moments-operator-selftest` 可单独跑 038 段。