# 导演模式：括号内角色问话必须落到【台词】

## 问题

用户在导演模式中用括号描述角色的动作与语言趋势，例如：

```
（她一边吻一边问我“你今天去哪了”）
```

模型会把“问我……”当成已经发生的旁白，只在【旁白】里写“她问了一句”，本轮不实际输出问句，导致用户需要多次重试才能碰巧得到正确结果。

## 原因

提示词拼装顺序中，固定输出协议位于用户自定义内容之后，并标注“必须优先遵守”；最终【输出要求】此前只约束字段和旁白/台词格式，没有约束“括号内的角色问话必须实际说出口”。模型因此把括号内问话当作背景事实。

## 修改

1. `PrivatePromptAssembler.buildExistingFinalOutputRequirement(mode)`：
   - 仅 `mode == "director"` 追加规则：
     - 括号内出现“角色说/问/回答/喊/低声说/告诉我……”时，本轮必须在【台词】中实际写出对应的话或问句；
     - 不能只在【旁白】里转述“她问了……”，也不能默认自己已经说过；
     - 本条优先于前面的格式说明。
   - 该要求位于 `【用户本轮消息】` 之后的最后一条 user 消息，优先级最高。

2. `LocalPromptVariants.localFinalOutputRequirement(mode)`：
   - 本地模型（OpenAI 兼容）导演模式同步追加同一规则，避免 provider 路径漏掉。

3. `PromptAssemblyOrderTest` 新增回归用例：
   - `directorFinalOutputRequirementRequiresParentheticalCharacterSpeech`
   - 断言导演模式最后一条 user 消息包含上述规则。

## 验证

- `JAVA_HOME=/Users/jackchen/jdks/jdk-21.0.13.1+2/Contents/Home /Users/jackchen/gradle-8.10.2/bin/gradle :shared:compileKotlinIosSimulatorArm64`：BUILD SUCCESSFUL。
- `... :shared:linkDebugFrameworkIosSimulatorArm64`：BUILD SUCCESSFUL。
- `... :shared:macosArm64Test --tests "com.rhodes.privatechat.shared.domain.chat.PromptAssemblyOrderTest"`：BUILD SUCCESSFUL；12 个用例全部通过，含新增的 `directorFinalOutputRequirementRequiresParentheticalCharacterSpeech`。
- `xcodebuild -project KnockKnock.xcodeproj -scheme KnockKnock -configuration Debug -destination 'generic/platform=iOS Simulator' -derivedDataPath /tmp/knock-build build`：**BUILD SUCCEEDED**。
- `iosSimulatorArm64Test` 未执行：当前机器没有安装 iOS 模拟器 runtime（`xcrun simctl list runtimes` 为空），不是代码失败；改用 macOS 测试目标验证 commonTest。

## 实机安装（2026-12-10）

- 设备：`Chen 的 iphone 17`，硬件 UDID `00008150-001055D23EF3401C`。
- 先强制重建 `:shared:linkReleaseFrameworkIosArm64`：原有 `releaseFramework/Shared.framework` 生成于 15:35，而本次源码改动在 20:59 之后，直接复用会装到旧包。
- `xcodebuild ... -configuration Debug -destination 'generic/platform=iOS' -derivedDataPath .build-device`：**BUILD SUCCEEDED**。
- 安装/启动：`xcrun devicectl device install app --device 00008150-001055D23EF3401C ...` 成功；`xcrun devicectl device process launch ...` 成功，进程在运行。
- `scripts/build-device.sh` 当前逻辑是“framework 目录存在就跳过构建”，容易复用旧 framework；本次已手动重建。后续可考虑改为每次增量执行 `linkReleaseFrameworkIosArm64`。

## 备注

- 仓库根目录当前没有 `gradlew`（只有 `android-oracle/gradlew`），本次使用系统 Gradle 8.10.2 + JDK 21 执行。
- 工作树中原本已有本地模型提示词路径的未提交改动（`LocalPromptVariants.kt`、`SystemPromptProfile.kt`、`LocalPromptVariantsTest.kt`、`impl-local-model-prompt-path.md`），本次只在其上追加导演模式的括号问话规则，未改动其他逻辑。
