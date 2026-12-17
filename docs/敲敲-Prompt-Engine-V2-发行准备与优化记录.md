# 敲敲 Prompt Engine V2 发行准备与优化记录

- 日期：2026-12-17
- 基线：main，R3 封存 `c97eee9`；本阶段提交：`c0be240`（运行状态总览/设置副标题）+ 本次优化提交（开关命中区改普通 Button、Beta 页白话说明、用户说明文档）。
- 目标：面向可发行版本做低风险优化与用户侧说明。**R4 起按用户要求 V2 已成为正式功能并默认开启**（`prompt_engine_v2_enabled` 默认 true），设置首页可随时关闭回到 Legacy；R4 记录见 `docs/敲敲-M2-F-08-R4-V2正式功能与角色状态页.md`。

## 本次优化内容

1. **修复自绘开关点按命中问题（Beta 页）**
   - 将 `SettingsKnockToggleRow` 自绘 Toggle 替换为整行可点的普通 `Button` + 自绘胶囊开关（视觉保持敲敲风格），避免部分 iOS 版本上 ToggleStyle 命中区不响应。
   - 仍复用同一 `BetaPromptEngineV2Store.setBetaV2Enabled(_:)` → `BetaV2Policy.resolve` 策略，不绕过隔离；正式版不可达、不写 Beta 键。
2. **运行状态总览（c0be240 已加，本次保留）**
   - 设置 → Beta 实验入口副标题直接显示当前生效引擎（V2 或 Legacy）。
   - 提示词引擎 V2 页顶部显示：当前生效引擎、最近一轮实际引擎、内存样本统计、最近 V2 回合、最近一次构建样本。
3. **白话说明（应用内 + 文档）**
   - Beta 实验页新增「V2 会做什么（白话说明）」区。
   - 新增 `docs/敲敲-Prompt-Engine-V2-用户说明.md`，面向无技术基础用户解释用途、不会做什么、开关与状态查看位置。
4. **发布安全与默认值**
   - 正式版默认 `prompt_engine_v2_enabled=false` 未改；正式版不展示 Beta 诊断入口；正式版与 Beta 容器/Keychain/偏好保持隔离。
   - Beta 诊断仅内存、脱敏、不联网；正式版不写入任何 Beta 键。
5. **性能与诊断**
   - 保留 R3 微秒精度 `durationUs` 与 `PromptPerfTrace`（Legacy/V2 双侧、promptBuildUs/segmentAssemblyUs/personaPreUs/字符/估算 token）；不改变 Prompt 内容与预算。
   - 本轮未继续做算法层裁剪/合并优化：现有真机数据 V2 构建 p50 比 Legacy 高约 10–13%（私聊 25.9ms vs 23.6ms，群聊 8.9ms vs 7.9ms，样本少），主要来自 Persona pre 与额外上下文；在没有更多真机样本和不降低上下文前提下不贸然删段，避免以功能正确性换指标。

## 验证

- `./scripts/build-beta.sh` 本地签名构建 BUILD SUCCEEDED（安装前只更新独立 Beta；Bundle ID `com.xsbcjx.knockknock.beta`、显示名「敲敲β」、0.7.0(23)、codesign 校验通过、entitlements 仅 Beta Keychain group）。
- 安装后设备同时存在正式版 `敲敲 0.6.0(22)` 与敲敲β `0.7.0(23)`；正式版 rhodes.db mtime 12:26 未变；Beta V2 偏好（用户手动开启状态）保持 true/true。
- 既有自动化测试：全量 `:shared:macosArm64Test` 1348 completed / 7 failed（历史基线失败 7 条）；本次仅 Swift UI 改动未改 shared，无新增测试失败。

## 发行前仍待明确/补齐的事项

1. 正式版是否开启 V2 以及开启时机需用户明确决定；当前正式版默认 false，不自动开启。
2. 按用户说明「临时群聊和自动群聊不测了，一般不用」，这两项真机场景未覆盖；正式开启前需接受该范围或补测。
3. 真机成员截断、Memory/Knowledge 非空过滤、Persona Definition traits/values/canon 非空、异常/降级场景仍缺真机证据（自动化覆盖）。
4. 性能配对样本仍少（私聊各 3、群聊 Legacy 3/V2 2），模型请求与整轮耗时未埋点；正式开启前建议再补样本与阈值确认。
5. 免费个人团队 7 天签名需续签；BGTask/Keychain 真机运行时专项未做。
6. 安装后的新按钮命中真机点按与重启持久化需用户实际点一次确认（本轮无法代点）。
