# 敲敲 · KnockKnock iOS

受《绝区零》启发的非官方同人聊天应用。你可以和代理人私聊、组织群聊，翻看他们的日记和绳网动态，也可以带着自己的角色卡和知识库开始新的故事。

[下载与版本说明](https://github.com/jixu0504/KnockKnock_ios/releases) · [报告问题](https://github.com/jixu0504/KnockKnock_ios/issues) · [0.7.1 开发与验收记录](https://github.com/jixu0504/KnockKnock_ios/blob/codex/interknot-ui/docs/0.7.1.md)

<p align="center">
  <img src="docs/assets/emoji-chat.png" width="210" alt="代理人私聊" />
  <img src="docs/assets/memory-clean.png" width="210" alt="记忆管理" />
  <img src="docs/assets/impressions-clean.png" width="210" alt="大家的印象" />
</p>

<p align="center"><sub>界面示意来自历史构建，实际入口和样式以所装版本为准。</sub></p>

## 0.7.1 有什么

| 想做什么 | 从哪里开始 |
| --- | --- |
| 和角色聊天 | 发起私聊或普通群聊。私聊支持线上、线下与导演模式，可查看角色当前活动和地点。 |
| 调整角色设定 | 在角色详情打开「人格档案」，编辑性格倾向、价值观与原作设定，或预览并导入 JSON；可以恢复历史版本。 |
| 看角色自己的生活 | 「功能 → 互动」里可以打开「绳网」「代理人日记」和「今日日程」。今日日程显示个人安排；与你的约定仍留在原会话。 |
| 管理长期记忆和印象 | 在「功能」中查看记忆和「大家的印象」，核对、编辑或拒绝不准确的印象。 |
| 导入资料 | 导入 Markdown 或 TXT 知识库；私聊按相关性召回，普通群的知识范围可单独授权。 |
| 搬迁和分享 | 「设置 → 数据与备份」提供完整备份和恢复；角色卡可单独分享，不需要导出聊天数据库。 |

对话明确确认的共同活动可调整冲突的个人安排。是否能够识别灵活的口语、隐含转场和复杂改约，仍取决于对话证据；请以实际聊天结果为准。临时群聊已退出产品功能。

## 从这里开始

1. 到 [GitHub Releases](https://github.com/jixu0504/KnockKnock_ios/releases) 查看版本说明。标为 **Pre-release** 的构建是测试候选，请保留应用内备份后再尝试升级。
2. 按该版本的说明安装。标有 `unsigned` 的 IPA 需要用自己的签名和描述文件重签，不能直接点击安装。GitHub 发布包不是 App Store 安装包。
3. 在 App 设置中配置自用模型服务，例如 OpenAI 兼容 API。未配置时可先用演示模式浏览界面；真实模型由所选服务商计费。
4. 若要试角色日程，在自动内容设置开启「维护角色日程」，然后在「今日日程」查看当天安排。iOS 后台执行由系统调度，自动生成内容和通知不保证准点。

聊天、人格、记忆与印象等资料以本机数据库为主。使用联网模型时，本轮聊天和必要的已启用上下文可能发给你配置的服务商；请在配置前确认服务商的隐私政策。Apple 签名信息、API Key 和用户备份请勿贴入公开 Issue。

## 为开发者

- `ios/`：SwiftUI 界面、原生桥接、签名与入口。
- `shared/`：Kotlin Multiplatform 领域层，包括 Persona Runtime、记忆召回、日程、SQLite 与 SQLDelight。
- `docs/`、`specs/`：设计、开发计划与验收记录；`golden/` 提供可复现的合成夹具。

应用目标为 iOS 18.0 或以上。开发需要 macOS、可用的 Xcode、JDK 21 和 Gradle 8.10.2；0.7.1 候选在 Xcode 27.3 构建。开发分支运行：

```sh
gradle :shared:linkReleaseFrameworkIosArm64
gradle :shared:macosArm64Test
```

在 `ios/KnockKnock.xcodeproj` 中使用 `KnockKnockBeta` scheme 做隔离测试。独立测试版显示为「敲敲β」，Bundle ID 为 `com.xsbcjx.knockknock.beta`。真机测试前请确认签名和数据容器都与既有安装隔离。

0.7.1 候选的最后一轮离线专项为 **46/46 通过**；全量 **1,442/1,449 通过**，剩余 7 项是已知历史失败。真实模型表现、耗电和长期运行仍待验收。反馈时请附版本与构建号、复现步骤和脱敏截图。

## 致谢与许可

iOS 版沿用 RhodesLink（罗德岛通讯端）作者的原始工作；本移植的维护和版本记录见 [项目仓库](https://github.com/jixu0504/KnockKnock_ios)。绝区零及相关角色与美术版权归各权利人所有；本项目与游戏官方无关。源代码使用与分发条件见 [LICENSE](LICENSE)。
