## 当前最新（2026-12-06）：`knock-v0.6.0-build22-20261206.ipa`
- 软链：`knock-latest.ipa` → 本文件；续签脚本默认读取它
- SHA256：7dfd9a86fd5f9458af819ff44ed0bfb7ef8ac786ce3e43cc836c759b682945d4
- 续签方式：双击 `tools/knock-renew/续签.command`（仅重新签名，不重编译）

# iOS 重签说明（免费个人团队，7 天有效期）

## 当前保留：`knock-v0.6.0-build22-20261205.ipa`
- 应用版本：0.6.0 (build 22)
- 内嵌描述文件 UUID：196dc98b-57c3-4b1b-8ab9-64c30bf0752d
- 有效期至：2026-12-11 14:08 UTC（北京时间 12-11 22:08）
- SHA256：36b767fdce1e681f62940edd88ba2c7ef0ea2935b78049d9b1ed7c122834864c
- 含自动内容/计划诊断、回复断点恢复、个人语言指纹（内置 5250 条语料已打包）

## 历史保留：`knock-v0.5.0-build21-20261203.ipa`
- 应用版本：0.5.0 (build 21)
- 内嵌描述文件 UUID：5c717c75-37ec-4bb2-9f24-15962f49f732
- 有效期至：2026-12-10 01:51 UTC（北京时间 12-10 09:51）
- SHA256：8e8774bf0daf482943f47c64eb7d37aa0d86cf7e9b5e181058cb7ff846572e15

## 到期后怎么续

最省事：用 Xcode 重新构建安装（签名与描述文件会自动刷新）：

```bash
cd rhodeslink_ios
# 1) 重编 Kotlin 真机框架（只有改过 shared/ 才需要）
export JAVA_HOME=$PWD/toolchain/jdk21/Contents/Home
export GRADLE_USER_HOME=$PWD/toolchain/gradle-home
export KONAN_DATA_DIR=$PWD/toolchain/konan
export PATH=$PWD/toolchain/gradle-8.14/bin:$PATH
gradle :shared:linkReleaseFrameworkIosArm64

# 2) 构建并安装（-allowProvisioningUpdates 会自动生成新描述文件）
xcodebuild -project ios/KnockKnock.xcodeproj -scheme KnockKnock \
  -configuration Debug -destination 'generic/platform=iOS' \
  -allowProvisioningUpdates build
xcrun devicectl device install app --device <UDID> \
  <DerivedData>/Build/Products/Debug-iphoneos/KnockKnock.app
```

若只想给现有 IPA 换描述文件（不重新编译），需准备一份新的 `.mobileprovision` 与对应 p12 证书，然后：

```bash
unzip knock-v0.5.0-build21-20261203.ipa -d tmp
cp NewProfile.mobileprovision tmp/Payload/KnockKnock.app/embedded.mobileprovision
codesign -f -s "Apple Development: <你的证书>" --entitlements entitlements.plist \
  tmp/Payload/KnockKnock.app
zip -qry resign.ipa tmp/Payload
```

注意：免费团队每次重签后描述文件仍只有 7 天；设备上的证书信任（设置 → 通用 → VPN 与设备管理）一般无需重做，除非证书本身换了。
