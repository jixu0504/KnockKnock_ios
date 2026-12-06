# iOS 续签说明（免费个人团队 · 7 天有效期）

## 当前保留（唯一）：`knock-v0.6.0-build22-20261206.ipa`
- 软链：`knock-latest.ipa` → 本文件（续签脚本默认读取它）
- 版本：0.6.0 (build 22)
- SHA256：`7dfd9a86fd5f9458af819ff44ed0bfb7ef8ac786ce3e43cc836c759b682945d4`
- 内容：自动内容/计划诊断、回复断点恢复、个人语言指纹（内置语料）、
  艾尔妲/林德薇恩/德蕾琪娜-挽昼 + 卡芙卡/知更鸟、新头像库、日记页 UI、动态广场未读修复

## 怎么续签（推荐）

**双击 `tools/knock-renew/续签.command`**

脚本会：
1. 取 `artifacts/ipa/knock-latest.ipa`
2. 还原为临时 `.xcarchive` → `xcodebuild -exportArchive -allowProvisioningUpdates`
   **只刷新描述文件并重新签名，不重编译**（约 1–2 分钟）
3. 解出续签后的 `.app` 并安装到手机
4. 打印新描述文件有效期

> 前提：iPhone 解锁亮屏、已连接（插线或同网）；Mac 已登录开发者账号。
> 可选参数：`--save-ipa`（另存续签后的 IPA）、`--from-source`（改为从源码重建）、`--check`（只检查）。

## 更新「最新 IPA」

```bash
cp 新版本.ipa artifacts/ipa/knock-v<版本>-build<构建号>-<日期>.ipa
ln -sf "knock-v<版本>-build<构建号>-<日期>.ipa" artifacts/ipa/knock-latest.ipa
```

## 备注
- 免费团队每次重签后描述文件仍只有 7 天；设备信任（设置 → 通用 → VPN 与设备管理）一般无需重做，除非证书本身更换。
- 旧版本 IPA 已清理，仓库只保留最新这一份。
