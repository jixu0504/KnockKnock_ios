# 敲敲 iOS 一键续签（基于最新 IPA）

免费个人团队描述文件 **7 天到期**。到期后（或 App 打不开时）：

## 用法（一键）

1. 双击 `tools/knock-renew/续签.command`
2. 它会自动取 `artifacts/ipa` 下**最新的** `knock-v*.ipa`（也可用 `--ipa` 指定），**只重新签名、不重编译**
   （把 IPA 还原成临时 .xcarchive → `xcodebuild -exportArchive -allowProvisioningUpdates` 刷新描述文件）
3. 重新签名后直接安装到手机，并打印新的描述文件有效期
4. 看到 `✅ 续签完成` 即可

> 双击前：**iPhone 解锁亮屏 + 数据线/同网连接**。

## 可选参数

| 参数 | 作用 |
|---|---|
| `--from-source` | 不用 IPA，回到「从源码重新构建」的老流程（改了 Kotlin/Swift 后想顺带出包时用） |
| `--save-ipa` | 把本次续签后的 IPA 另存为 `artifacts/ipa/knock-v<版本>-build<构建号>-<时间>-resigned.ipa` |
| `--check` | 只检查工具链/设备/将用哪个 IPA，不做签名安装 |
| `--ipa <文件>` | 指定要续签的 IPA（默认自动选 `artifacts/ipa` 下最新的 `knock-v*.ipa`） |
| `--beta` | 续签**测试版**「敲敲β」（bundle `com.xsbcjx.knockknock.beta`；IPA 取 `artifacts/ipa-beta` 下最新的 `knockbeta-v*.ipa`，由 `scripts/build-beta.sh --export-ipa` 生成） |

## 更新「最新 IPA」

发新版本后：
1. 把新 IPA 放进 `artifacts/ipa/`
2. 更新软链：
   ```bash
   ln -sf "knock-v0.6.0-build22-20261206.ipa" artifacts/ipa/knock-latest.ipa
   ```
   或跑一次 `./renew.sh --from-source --save-ipa` 生成并保存
3. 之后双击续签就会自动用这个最新 IPA

## 常见问题

| 现象 | 处理 |
|---|---|
| `usage assertion requirements` / `Locked` | iPhone 锁屏或休眠：解锁亮屏后重试 |
| 提示未找到 iPhone | 重新插线；Xcode → Window → Devices 确认设备可见 |
| 重新签名失败 | 看 `/tmp/knock-renew-work/export.log`；多为 Xcode 未登录开发者账号 |
| 找不到 JDK/gradle（仅在 `--from-source` 时） | 装到 `~/jdks/jdk-21…`、`~/gradle-8.*` |
