<div align="center">

# 敲敲 · KnockKnock

### 把新艾利都，装进口袋。

为 iPhone 打造的同人聊天应用<br />
和代理人聊天，了解他们的性格、记忆与日常生活。

**[⬇ 下载 iPhone 安装包 · 0.7.1（46）](https://github.com/jixu0504/KnockKnock_ios/releases/latest/download/KnockKnock.ipa)**

[第一次安装](docs/START-HERE.md)　·　[旧版升级](docs/START-HERE.md#旧版升级)　·　[更新记录](https://github.com/jixu0504/KnockKnock_ios/releases/latest)　·　[反馈问题](https://github.com/jixu0504/KnockKnock_ios/issues/new/choose)

iOS 18 及以上 · 无需编程 · 需要电脑和自签工具<br />
可先用演示模式体验，真实聊天需自备模型服务。

</div>

---

<table>
<tr><th align="center">与代理人聊天</th><th align="center">留下长期记忆</th><th align="center">了解角色的印象</th></tr>
<tr>
<td align="center"><img src="docs/assets/emoji-chat.png" width="230" alt="私聊界面" /></td>
<td align="center"><img src="docs/assets/memory-clean.png" width="230" alt="记忆管理界面" /></td>
<td align="center"><img src="docs/assets/impressions-clean.png" width="230" alt="印象管理界面" /></td>
</tr>
</table>

<p align="center"><sub>界面示意来自历史构建，入口和样式以安装版本为准。</sub></p>

## 聊天之外，也有生活

**有性格，也有边界。** 人格档案把角色的性格倾向、价值观和原作设定接入对话，可编辑、预览并恢复历史版本。

**有记忆，也会形成印象。** 长期记忆、知识库与印象提供延续对话的上下文，资料可以查看、纠正和管理。

**有约定，也有自己的安排。** 在绳网看动态，在日记里了解心事，在今日日程查看个人活动。对话确认的共同活动可调整冲突安排。

> **升级前先导出备份。** 这次加入了三种剧情衔接方式、按角色授权的长期偏好和记忆包导入。想接着昨天的场景聊，直接打开原会话即可。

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

1. 下载上方的 **KnockKnock.ipa**。GitHub 的绿色 Code 按钮和 Source code 压缩包只提供源码。
2. 用 Mac 或 Windows 电脑按[安装指南](docs/START-HERE.md)完成自签。直接在 iPhone 点开 IPA 无法安装。
3. 在 App 设置中配置自用模型服务，例如 OpenAI 兼容 API。未配置时可先用演示模式浏览界面；真实模型由所选服务商计费。
4. 若要试角色日程，在自动内容设置开启「维护角色日程」，然后在「今日日程」查看当天安排。iOS 后台执行由系统调度，自动生成内容和通知不保证准点。

聊天、人格、记忆与印象等资料以本机数据库为主。使用联网模型时，本轮聊天和必要的已启用上下文可能发给你配置的服务商；请在配置前确认服务商的隐私政策。Apple 签名信息、API Key 和用户备份请勿贴入公开 Issue。

## 为开发者

- `ios/`：SwiftUI 界面、原生桥接、签名与入口。
- `shared/`：Kotlin Multiplatform 领域层，包括 Persona Runtime、记忆召回、日程、SQLite 与 SQLDelight。
- `docs/`、`specs/`：设计、开发计划与验收记录；`golden/` 提供可复现的合成夹具。

应用目标为 iOS 18.0 或以上。开发需要 macOS、可用的 Xcode、JDK 21 和 Gradle 8.10.2；0.7.1 在 Xcode 27.3 构建。请先切换到 [v0.7.1 源码](https://github.com/jixu0504/KnockKnock_ios/tree/v0.7.1)，再运行：

```sh
gradle :shared:linkReleaseFrameworkIosArm64
gradle :shared:macosArm64Test
```

在 `ios/KnockKnock.xcodeproj` 中使用 `KnockKnockBeta` scheme 做隔离测试。独立测试版显示为「敲敲β」，Bundle ID 为 `com.xsbcjx.knockknock.beta`。真机测试前请确认签名和数据容器都与既有安装隔离。

开发协作与目录导航见 [协作手册](https://github.com/jixu0504/KnockKnock_ios/blob/v0.7.1/docs/AGENT_COLLABORATION.md)，Build 46 共享层离线回归 1,642 项通过，导入检查见 [测试说明](https://github.com/jixu0504/KnockKnock_ios/blob/v0.7.1/tools/m3_dialogue/README.md)。真实模型表现、耗电和长期运行仍待验收。反馈时请附版本与构建号、复现步骤和脱敏截图。

## 致谢与许可

iOS 版沿用 RhodesLink（罗德岛通讯端）作者的原始工作；本移植的维护和版本记录见 [项目仓库](https://github.com/jixu0504/KnockKnock_ios)。绝区零及相关角色与美术版权归各权利人所有；本项目与游戏官方无关。源代码使用与分发条件见 [LICENSE](LICENSE)。
