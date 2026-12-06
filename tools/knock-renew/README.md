# 敲敲 iOS 一键续签

免费个人团队的描述文件 **7 天到期**。到期后（或 App 打不开时）：

## 用法（一键）

1. 双击 `tools/knock-renew/续签.command`
2. 等它跑完（约 1–3 分钟；首次/改过 shared 才需要重编 Kotlin 框架，会久一点）
3. 看到 `✅ 续签完成` 即可，手机会自动装上新签名的 App

> 双击前请：**iPhone 解锁亮屏 + 数据线连接（或与 Mac 同网）**。脚本会自动找第一台可用 iPhone。
> 想同时导出新的 IPA：终端执行 `./renew.sh --export-ipa`（会多花几分钟做 Release Archive）。

## 它做了什么

1. 检查 JDK / gradle / Xcode 工具链
2. 自动发现已连接的 iPhone
3. 判断 Kotlin 框架是否过期（`shared/src` 有新文件才重编 `linkReleaseFrameworkIosArm64`）
4. `xcodebuild -allowProvisioningUpdates` 重新签名（自动刷新描述文件）
5. `devicectl device install app` 安装到手机
6. 读取并打印新描述文件有效期

## 保留的 0.6.0

`artifacts/ipa/knock-v0.6.0-build22-20261205.ipa` 为 0.6.0（build 22）留档，不会被续签覆盖；
需要新的续签版 IPA 时用 `--export-ipa`，会另存为 `knock-v0.6.0-build22-<时间>-resigned.ipa`。

## 常见问题

| 现象 | 处理 |
|---|---|
| 提示「未找到已连接的 iPhone」 | 解锁亮屏、重新插线；或先在 Xcode → Window → Devices 里确认设备可见 |
| 安装失败 `Locked` | 解锁手机重试 |
| 构建失败 | 看 `/tmp/knock-renew-build.log`；多为 Xcode 未登录开发者账号或网络问题 |
| 找不到 JDK/gradle | 装到 `~/jdks/jdk-21…`、`~/gradle-8.*`（脚本会自动搜索） |
