#!/bin/bash
# 敲敲 iOS 一键续签（重新签名 + 重装；可选导出新 IPA）
# 免费个人团队描述文件 7 天到期后，双击「续签.command」即可。
set -u
set -o pipefail

BUNDLE="com.xsbcjx.knockknock"
TEAM="7PPJKDAPJZ"
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
IOS="$REPO/ios"
ART="$REPO/artifacts/ipa"
DD="/tmp/knock-renew-dd"
export EXPORT_IPA=0

say(){ printf "\n\033[1m%s\033[0m\n" "$*"; }
err(){ printf "\033[31m%s\033[0m\n" "$*"; }
ok(){ printf "\033[32m%s\033[0m\n" "$*"; }
die(){ err "$*"; echo; echo "（按回车关闭窗口）"; read -r _ 2>/dev/null || true; exit 1; }

for a in "$@"; do case "$a" in
  --export-ipa) EXPORT_IPA=1 ;;
  --check|-n) EXPORT_IPA=0 ;;
esac; done

say "1/6 检查本机工具链"
XCODEBIN="$(command -v xcodebuild || true)"
[ -z "$XCODEBIN" ] && die "找不到 Xcode 命令行工具 xcodebuild"
XCRUN="$(command -v xcrun || true)"
[ -z "$XCRUN" ] && die "找不到 xcrun"
JDK="$(ls -d "$HOME"/jdks/jdk-21*/Contents/Home 2>/dev/null | head -1)"
if [ -z "$JDK" ]; then JDK="$(ls -d /Users/jackchen/Downloads/*workplace/*toolchain/jdk*/Contents/Home 2>/dev/null | head -1)"; fi
[ -z "$JDK" ] && die "找不到 JDK 21（$HOME/jdks/jdk-21…）"
GRADLE="$(ls -d "$HOME"/gradle-8*/bin/gradle 2>/dev/null | head -1)"
if [ -z "$GRADLE" ]; then GRADLE="$(ls -d "$HOME"/gradle-8*/bin/gradle 2>/dev/null | head -1)"; fi
[ -z "$GRADLE" ] && die "找不到 gradle（$HOME/gradle-8.*/bin/gradle）"
ok "JDK=$JDK"
ok "GRADLE=$GRADLE"

say "2/6 查找可用 iPhone"
DEVS="$("$XCRUN" devicectl list devices 2>/dev/null || true)"
UDID="$(printf '%s\n' "$DEVS" | grep -i iphone | grep -i available | grep -oE '[0-9A-Fa-f]{8}-[0-9A-Fa-f]{16}' | head -1)"
[ -z "$UDID" ] && UDID="$(printf '%s\n' "$DEVS" | grep -i iphone | grep -oE '[0-9A-Fa-f]{8}-[0-9A-Fa-f]{16}' | head -1)"
[ -z "$UDID" ] && die "未找到已连接的 iPhone（请插线/解锁，或在 Xcode 设备窗里确认可见）"
ok "设备=$UDID"

say "3/6 检查是否需要重编 Kotlin 框架"
FW="$REPO/shared/build/bin/iosArm64/releaseFramework/Shared.framework/Shared"
NEED=0
if [ ! -f "$FW" ]; then NEED=1; else
  if find "$REPO/shared/src" -type f -newer "$FW" -print -quit 2>/dev/null | grep -q .; then NEED=1; fi
fi
if [ "$NEED" = 1 ]; then
  export JAVA_HOME="$JDK"
  export HTTPS_PROXY=http://127.0.0.1:7897 HTTP_PROXY=http://127.0.0.1:7897 ALL_PROXY=http://127.0.0.1:7897
  "$GRADLE" --no-daemon --console=plain -p "$REPO" :shared:linkReleaseFrameworkIosArm64 || die "Kotlin 框架重编失败"
  ok "框架已更新"
else
  ok "框架仍是最新（跳过重编，省时）"
fi

say "4/6 重新签名并构建（会刷新 7 天描述文件）"
rm -rf "$DD"
cd "$IOS" || die "进不到 ios 目录"
"$XCODEBIN" build -project KnockKnock.xcodeproj -scheme KnockKnock -configuration Debug \
  -destination 'generic/platform=iOS' -derivedDataPath "$DD" \
  -allowProvisioningUpdates -allowProvisioningDeviceRegistration \
  DEVELOPMENT_TEAM="$TEAM" 2>&1 | tail -25 | tee /tmp/knock-renew-build.log
[ ${PIPESTATUS[0]} -eq 0 ] || die "构建失败（日志：/tmp/knock-renew-build.log）"
APP="$DD/Build/Products/Debug-iphoneos/KnockKnock.app"
[ -d "$APP" ] || die "构建产物不存在：$APP"
ok "构建完成：$APP"

say "5/6 安装到 iPhone（续签完成）"
"$XCRUN" devicectl device install app --device "$UDID" "$APP" || die "安装失败"
ok "已安装"

say "6/6 读取新描述文件有效期"
PROF="$APP/embedded.mobileprovision"
EXP=""
if [ -f "$PROF" ]; then
  "$XCRUN" security cms -D -i "$PROF" > /tmp/knock-renew-prof.plist 2>/dev/null || true
  EXP="$(/usr/libexec/PlistBuddy -c 'Print :ExpirationDate' /tmp/knock-renew-prof.plist 2>/dev/null || true)"
  UUIDV="$(/usr/libexec/PlistBuddy -c 'Print :UUID' /tmp/knock-renew-prof.plist 2>/dev/null || true)"
fi
[ -n "$EXP" ] && ok "新描述文件有效期：$EXP" || echo "（未能读取有效期，但安装成功即已续签）"

if [ "$EXPORT_IPA" = 1 ]; then
  say "附：导出新 IPA"
  ARCH="/tmp/knock-renew.xarchive"
  rm -rf "$ARCH" /tmp/knock-renew-ipa
  "$XCODEBIN" archive -project KnockKnock.xcodeproj -scheme KnockKnock -configuration Release \
    -destination 'generic/platform=iOS' -archivePath "$ARCH" \
    -allowProvisioningUpdates -allowProvisioningDeviceRegistration DEVELOPMENT_TEAM="$TEAM" 2>&1 | tail -5 || true
  if [ -d "$ARCH" ]; then
    cat > /tmp/knock-export.plist <<PL
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>method</key><string>development</string>
<key>teamID</key><string>$TEAM</string>
<key>signingStyle</key><string>automatic</string>
<key>stripSwiftSymbols</key><true/>
</dict></plist>
PL
    mkdir -p "$ART"
    "$XCODEBIN" -exportArchive -archivePath "$ARCH" -exportOptionsPlist /tmp/knock-export.plist \
      -exportPath /tmp/knock-renew-ipa -allowProvisioningUpdates 2>&1 | tail -5 || true
    IPA_SRC="/tmp/knock-renew-ipa/KnockKnock.ipa"
    if [ -f "$IPA_SRC" ]; then
      V="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$APP/Info.plist" 2>/dev/null || echo 0.6.0)"
      B="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$APP/Info.plist" 2>/dev/null || echo 0)"
      DST="$ART/knock-v${V}-build${B}-$(date +%Y%m%d-%H%M)-resigned.ipa"
      cp "$IPA_SRC" "$DST"
      ok "已导出：$DST"
    fi
  fi
fi

echo
ok "✅ 续签完成。到期后再双击本脚本即可。"
echo "（按回车关闭窗口）"
read -r _ 2>/dev/null || true
