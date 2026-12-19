# 敲敲 KnockKnock iOS

> **KnockKnock_ios** —— 敲敲的 iOS 原生版：Kotlin Multiplatform 共享领域层 + SwiftUI 原生壳。
> 当前主线 **v0.7.0（build 24）**：正式版默认开启 **Prompt Engine V2**，角色拥有会随聊天变化的情绪 / 精力 / 心情 / 状态动作 / 社交电量，并在角色详情页直接展示。
> 本仓库是 RhodesLink（Android）的非官方 iOS 移植，产品名与标识以「敲敲 / KnockKnock」为准。

<p align="center">
  <img src="docs/assets/memory-clean.png" width="220" alt="记忆管理" />
  <img src="docs/assets/impressions-clean.png" width="220" alt="大家的印象" />
  <img src="docs/assets/settings-clean.png" width="220" alt="设置" />
  <img src="docs/assets/ranking-clean.png" width="220" alt="聊天排行榜" />
</p>

---

## 0.7.0 新特性

### Prompt Engine V2（正式功能，默认开启）

- 设置首页提供「提示词引擎 V2」开关；关闭后下一轮回复回到 Legacy，重新打开立即恢复 V2。
- 点击设置项可进入运行状态页：按角色聊天数排序，默认展示最常聊天的 2 个角色，其余角色作为一个折叠分组展开；每个角色显示情绪、精力、心情、状态 / 动作、社交电量。
- 角色详情页原「好感等级」位置替换为「角色状态」卡，直接展示该角色当前 V2 状态。
- 角色状态是真实持久化数据，不是纯展示：
  - 精力 / 社交电量随每轮聊天变化，按消息长度、时段、休息语义计算消耗与恢复；
  - 本地确定性关键词信号（不联网、不调用模型）触发好感、感谢、道歉、难过、玩笑、辱骂等情绪与行为规则；
  - 低精力会收敛行为与回复；低社交电量会减少主动性、收紧社交边界；
  - 不聊天时按时间衰减恢复（精力约 8h 半衰期，社交电量约 2h 半衰期）；
  - 所有变更写入本地状态表与事件记录，支持回放校验；临时群聊 session-only 不污染全局状态。
- 角色卡显示中文档位（情绪、精力档位、社交电量档位），数据来自本机桥接；只展示状态标签与数值，不展示聊天正文、记忆正文或密钥。

### 其他

- 敲敲β（独立测试版）与正式版完全隔离：独立 Bundle ID、数据容器、Keychain 权限组；Beta 诊断页可查看脱敏 Prompt 装配报告与微秒级性能样本。
- 正式版可通过 `scripts/build-device.sh` 构建并覆盖安装升级（当前 0.7.0(24) 已验证覆盖 0.6.0(22)，数据保留）。
- 正式版 V2 默认值 `prompt_engine_v2_enabled=true`；用户可在设置首页关闭，关闭后下一轮使用 Legacy。
- 全量 shared 测试：1353 例完成 / 7 例历史基线失败（无新增回归）。

---

## 功能概览

| 模块 | 内容 |
|---|---|
| **私聊** | 真实供应商流式对话（OpenAI 兼容 / DeepSeek / 自定义）、图片消息、停止生成、失败重试、长按操作（复制/引用/撤回/重试/重说/继续说/删除）、历史分页、会话置顶/已读/移除 |
| **角色 / 人设** | 角色新建编辑、头像内置 147 张 + 相册裁剪、关系网（24 类型双向互补）、用户身份、内置 63 位干员与 22 个阵营群 |
| **聊天表现** | 线上 / 线下 / 导演三模式；台词与旁白分别限定段数与字数；温度、深度思考、历史轮数、回复长度；提示词编辑器 38 项模板 |
| **群聊** | 多发言人气泡、成员/禁言/自动互动开关、分段撤回、深链、自动群聊、临时群聊（session-only） |
| **Prompt Engine V2** | Persona Runtime 2.0：角色定义/印象/记忆上下文、行为 pre/post 决策、状态持久化与衰减、运行状态页、Prompt 装配报告与性能追踪 |
| **人格档案** | 在角色详情调整性格倾向、价值观与原作设定，也可从单个 JSON 档案导入。预览后确认启用，历史版本可恢复。已有 64 位内置角色附带默认档案，仅在该角色没有任何档案版本时初始化。 |
| **记忆与印象** | 三层记忆 L1/L2/L3、BM25 + 向量双通道召回、拒答、实体通道、事实/关系/冲突、印象一等表 + 证据链 + 回填/分页/拒绝/冻结/编辑 |
| **知识库** | 导入 TXT/MD、切块、索引、召回测试；聊天前后自动注入并按 surface 过滤 |
| **内容生态** | 动态广场（发布/点赞/评论/删除/干员自动互动）、干员日记（按干员开关自动生成）、聊天排行榜 |
| **个人语言指纹 PLF** | 按角色统计七维语言特征、证据可追溯、置信度与衰减、情境隔离；纯本机统计不调用模型 |
| **自动内容** | 每日固定动态 + 主动私聊（概率/日上限/单角色上限/补一句/静默间隔/免打扰顺延）；BGTask 真生成 + 本地通知 |
| **数据与导入导出** | 完整备份恢复 zip、聊天记录 Markdown 导入/导出、角色卡导入导出；正式备份始终只读 |

### 未实现 / 已知限制

- 语音输入/ASR/TTS、麻将/文字游戏未移植；动态/日记 AI 生成部分依赖前台 tick 或手动触发。
- 部分 Android 专有功能（完整 BGTask 后台长跑、通知免打扰策略等）未完全对齐。
- 7 条历史基线测试失败保持原样：`GroupPromptSnapshotTest` ×2、`TempGroupPromptTest` ×2、`MemoryParsePromotionTest` ×3。
- App Store 提审材料（`PrivacyInfo.xcprivacy`、隐私政策文案）尚未准备就绪。
- 数据库 schema 持续向前，不支持降级安装；升级前请使用应用内备份或保留正式备份副本。

---

## Prompt Engine V2 规则说明

### 状态影响

| 状态 | 影响角色回复的方面 |
|---|---|
| **精力** | 低精力触发行为收敛（≤15% 倾向安静陪伴/少主动；15%–35% 降低主动性与表达）；V2 状态段把当前值交给模型，使回复更简短、更收着；休息与时间衰减可恢复 |
| **社交电量** | 低于 45% 时主动性降低、表达收敛、社交边界谨慎；低于 25% 时更明显想独处、保持距离；好感/感谢提升社交电量，辱骂/冲突降低社交电量 |
| **情绪 / 心情** | 由关键词信号与行为规则更新，写入 V2 状态段，影响当前回复语气与行为决策 |
| **状态 / 动作** | 来自最近行为决策与角色资料，展示角色此刻在做什么、是否愿意互动 |

### 消耗与恢复（更贴近现实）

- **消息长度**：短对话每轮精力约 -0.8%、社交电量约 -0.3%；长消息与长回复消耗更高。
- **时段**（北京时间）：深夜 23:00–05:59 消耗 ×1.3；早晨 06:00–08:59 消耗 ×0.9。
- **休息语义**：用户说「晚安 / 睡觉 / 休息 / 先不聊 / 明天见 / 拜拜 / 好困」等，回复完成后精力 +2.5%、社交电量 +1.2%。
- **时间衰减**：精力 8h 半衰期回归 80%；社交电量 2h 半衰期回归 85%。
- **关键词信号**：喜欢/爱/谢谢/感谢 → 开心 + 社交电量 +5%；对不起/抱歉 → 缓和；难过/伤心/压力大 → 安抚；哈哈/开玩笑 → 愉快；辱骂 → 生气、社交电量 -5%、触发边界。
- 上述全部规则在本机运行，不产生额外模型调用；所有变化仍受现有隐私策略与状态校验约束。

---

## 仓库结构

```
ios/               iOS 工程（KnockKnock.xcodeproj + SwiftUI 壳：App / Bridge / DesignSystem / Features）
shared/            Kotlin Multiplatform 共享领域层（域模型、聊天引擎、Prompt Engine V2、记忆、备份…）
android-oracle/    Android 原版源码（行为对照与 parity 参考）
specs/             规格卡（契约、边界、验收标准）
handoffs/          实现报告（清单、验证证据、限制）
golden/            金样数据（提示词/记忆/备份/聊天导入的 Android 基线快照）
docs/              开发计划、验收记录、用户说明与决策文档
screenshots/       关键功能截图
scripts/           构建 / 验收脚本（build-device.sh、build-beta.sh、verify-prod-backup-copy.sh 等）
artifacts/         本地只读正式备份与历史产物（受保护目录，见 RESTORE.md）
```

技术栈：Kotlin 2.3.21 · Kotlin Multiplatform · SQLDelight 2.2.1 · Ktor 3.0.3 · kotlinx.serialization / datetime · SwiftUI · 最低 iOS 18.0

---

## 构建与运行

### 前置条件

- macOS + Xcode 27+（当前在 Xcode 27.3 验证）
- JDK 21（Gradle 8.10.2 需要）
- Android SDK（仅在编译 Android target 时需要；iOS 构建可跳过）
- 首次构建由 Gradle 自动下载 Kotlin/Native 工具链

### 运行 shared 测试

```bash
export JAVA_HOME="$HOME/jdks/jdk-21.0.13.1+2/Contents/Home"
gradle --no-daemon --console=plain :shared:macosArm64Test
```

当前基线：**1353 completed / 7 failed**（7 条为历史基线失败，见上）。

### 编译真机 Shared.framework

```bash
gradle :shared:linkReleaseFrameworkIosArm64
```

### 正式版真机覆盖安装

```bash
DEVELOPMENT_TEAM=7PPJKDAPJZ ./scripts/build-device.sh
```

- 产物 Bundle ID：`com.xsbcjx.knockknock`，显示名「敲敲」，版本由工程配置决定（当前 0.7.0(24)）；
- 脚本会先重新链接最新 Shared.framework，再构建、校验 Bundle ID 并安装启动；
- 覆盖安装保留正式版数据容器；升级前建议在应用内做备份。

### 敲敲β（独立测试版）

```bash
./scripts/build-beta.sh
```

- Bundle ID：`com.xsbcjx.knockknock.beta`，显示名「敲敲β」，版本 0.7.0(23)；
- 独立数据容器、Keychain 权限组与 Beta 专属 V2 开关，不读写正式版数据；
- 用于正式功能上线前验收；重装/回滚不得覆盖或卸载正式版。

### 模拟器

```bash
cd ios
xcodebuild -project KnockKnock.xcodeproj -scheme KnockKnock \
  -configuration Debug \
  -destination 'platform=iOS Simulator,id=<YOUR_SIMULATOR_UDID>' \
  -derivedDataPath /tmp/build build
xcrun simctl install <UDID> /tmp/build/Build/Products/Debug-iphonesimulator/KnockKnock.app
xcrun simctl launch <UDID> com.xsbcjx.knockknock
```

首次真机安装需在 iPhone「设置 → 通用 → VPN与设备管理」信任开发者证书。

### 配置模型供应商

- 在 App 内选择 OpenAI 兼容 / DeepSeek / 自定义端点并填写 API Key；Key 保存于 Keychain。
- 未配置模型时进入演示模式（本地固定示例回复），用于无 Key 条件走通界面与流程。
- 识图模型为可选项，可与聊天模型独立配置。

---

## 隐私与数据边界

- **本机优先**：聊天记录、角色状态、记忆、印象、PLF 统计与 V2 提示词装配报告均保存在本机；只有配置的模型请求会发往对应供应商。
- **密钥**：API Key 仅存 Keychain，不写入数据库、日志或导出文件。
- **正式版 / Beta 隔离**：两者使用独立 Bundle ID、App 容器与 Keychain access group；Beta 不得读取正式版数据。
- **备份**：`artifacts/prod-backup-20261215/` 为只读正式备份，禁止直接迁移或写入原件；验证只能在只读副本上进行。
- **V2 报告脱敏**：诊断 / 性能样本只含统计信息与短哈希标签，不含聊天正文、记忆正文、密钥、完整 session ID 或路径。

---

## 相关文档

- [Prompt Engine V2 用户说明](docs/敲敲-Prompt-Engine-V2-用户说明.md)
- [V2 正式功能与角色状态页记录](docs/敲敲-M2-F-08-R4-V2正式功能与角色状态页.md)
- [M2-F-08-R1 最终验收报告](docs/敲敲-M2-F-08-R1-最终验收报告.md)
- [历史版本与实现记录](docs/)

---

## 许可与致谢

- 本项目是 **RhodesLink（Android）的非官方 iOS 移植**，仅供个人学习与自用；Android 原版及其素材版权归原作者所有。
- 功能行为对齐以 `android-oracle/` 内源码与 `golden/` 基线快照为准。
- 第三方组件：Kotlin / Kotlin Multiplatform、SQLDelight、Ktor、kotlinx.serialization、kotlinx-datetime 均遵循各自开源许可。
- 具体授权条款见仓库根目录 [LICENSE](LICENSE)。

---

## 更新记录（摘要）

| 日期 | 内容 |
|---|---|
| 2026-12-17 | **v0.7.0(24)**：Prompt Engine V2 正式功能并默认开启；角色运行状态页；角色详情页好感等级替换为 V2 状态卡；精力/社交电量真实动态消耗与恢复、低社交边界；正式版覆盖安装验证 |
| 2026-12-17 | **v0.7.0(23) 敲敲β**：独立 Beta target、容器与 Keychain 隔离；V2 开关、诊断报告与微秒性能样本；备份只读副本校验与恢复演练 |
| 2026-12-15 | **M2-F 系列收尾**：Persona Runtime 2.0 行为 pre/post 决策、状态持久化/衰减/回放、Prompt 装配报告、预算与性能追踪、群聊语言模式 |
| 2026-12-05 | **v0.6.0(22)**：自动内容（主动消息 + 计划诊断）、回复断点恢复、个人语言指纹 PLF；移除心跳 |
| 2026-11-27 | **v0.3.5**：长期记忆整合规则修复、手动添加记忆与记忆分层；表情发送；交互修复 |
| 2026-11-25 | **「敲敲」UI 全面改版**：电光黄/黑胶囊视觉 + 深浅双主题 + 自绘设计系统 |
| 2026-11-23 | 基础版本：聊天、提示词编辑器、人设、动态、日记、排行榜、备份与 Markdown 导入 |
