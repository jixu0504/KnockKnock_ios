#!/bin/bash
# 敲敲 iOS 一键续签（0.6.1+）：默认用「最新 IPA」重新签名并安装，不再重编译。
# 免费个人团队描述文件 7 天到期后，双击「续签.command」即可。
set -u
set -o pipefail

BUNDLE="com.xsbcjx.knockknock"
TEAM="7PPJKDAPJZ"
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
ART="$REPO/artifacts/ipa"
PREFIX="knock"
IS_BETA=0
MODE="ipa"          # ipa | source
SAVE_IPA=0
IPA_OVERRIDE=""
while [ $# -gt 0 ]; do
  case "$1" in
    --beta) IS_BETA=1; BUNDLE="com.xsbcjx.knockknock.beta"; ART="$REPO/artifacts/ipa-beta"; PREFIX="knockbeta" ;;
    --from-source) MODE="source" ;;
    --save-ipa|--update-latest) SAVE_IPA=1 ;;
    --check|-n) MODE="check" ;;
    --ipa) IPA_OVERRIDE="${2:-}"; shift ;;
    --ipa=*) IPA_OVERRIDE="${1#--ipa=}" ;;
  esac
  shift
done

say(){ printf "\n\033[1m%s\033[0m\n" "$*"; }
err(){ printf "\033[31m%s\033[0m\n" "$*"; }
ok(){ printf "\033[32m%s\033[0m\n" "$*"; }
die(){ err "$*"; echo; echo "（按回车关闭窗口）"; read -r _ 2>/dev/null || true; exit 1; }
need(){ command -v "$1" >/dev/null 2>&1 || die "找不到 $1（请安装 Xcode 命令行工具）"; }

say "1/5 检查工具链"
need xcrun; need xcodebuild; need unzip
XCRUN="$(command -v xcrun)"; XCB="$(command -v xcodebuild)"
OK_DEV=1

say "2/5 查找可用 iPhone"
DEVS="$("$XCRUN" devicectl list devices 2>/dev/null || true)"
UDID="$(printf '%s\n' "$DEVS" | grep -i iphone | grep -i available | grep -oE '[0-9A-Fa-f]{8}-[0-9A-Fa-f]{16}' | head -1)"
[ -z "$UDID" ] && UDID="$(printf '%s\n' "$DEVS" | grep -i iphone | grep -oE '[0-9A-Fa-f]{8}-[0-9A-Fa-f]{16}' | head -1)"
[ -z "$UDID" ] && die "未找到已连接的 iPhone（请解锁亮屏、插线或同网）"
ok "设备=$UDID"

if [ "$MODE" = "source" ]; then
  say "3/5 从源码重新构建（--from-source）"
  JDK="$(ls -d "$HOME"/jdks/jdk-21*/Contents/Home 2>/dev/null | head -1)"
  GRADLE="$(ls -d "$HOME"/gradle-8*/bin/gradle 2>/dev/null | head -1)"
  [ -z "$JDK" ] && die "找不到 JDK 21（~/jdks/jdk-21…）"
  [ -z "$GRADLE" ] && die "找不到 gradle（~/gradle-8.*/bin/gradle）"
  FW="$REPO/shared/build/bin/iosArm64/releaseFramework/Shared.framework/Shared" 2>/dev/null || true
  if [ ! -f "$REPO/shared/build/bin/iosArm64/releaseFramework/Shared.framework/Shared" ] || \
     find "$REPO/shared/src" -type f -newer "$REPO/shared/build/bin/iosArm64/releaseFramework/Shared.framework/Shared" -print -quit 2>/dev/null | grep -q .; then
    export JAVA_HOME="$JDK" HTTPS_PROXY=http://127.0.0.1:7897 HTTP_PROXY=http://127.0.0.1:7897
    "$GRADLE" --no-daemon --console=plain -p "$REPO" :shared:linkReleaseFrameworkIosArm64 || die "Kotlin 框架重编失败"
  fi
  APP="$REPO/ios/build-renew/KnockKnock.app"
  rm -rf "$REPO/ios/build-renew"
  ( cd "$REPO/ios" && "$XCB" build -project KnockKnock.xcodeproj -scheme KnockKnock -configuration Debug \
      -destination 'generic/platform=iOS' -derivedDataPath "$REPO/ios/build-renew" \
      -allowProvisioningUpdates -allowProvisioningDeviceRegistration DEVELOPMENT_TEAM="$TEAM" >/tmp/knock-renew-build.log 2>&1 ) || die "构建失败（/tmp/knock-renew-build.log）"
  APP="$REPO/ios/build-renew/Build/Products/Debug-iphoneos/KnockKnock.app"
  [ -d "$APP" ] || die "构建产物不存在：$APP"
  INSTALL_APP="$APP"
else
  say "3/5 选取最新 IPA"
  if [ -n "$IPA_OVERRIDE" ]; then
    IPA="$IPA_OVERRIDE"
  else
    # 按修改时间取最新的正式 IPA（排除 *-resigned.ipa / 旧归档），不再依赖 symlink 是否被正确更新
    IPA="$(ls -t "$ART"/"$PREFIX"-v*.ipa 2>/dev/null | grep -v -- '-resigned\.ipa$' | head -1)"
    # symlink 指向的如果更新，则用它
    if [ -f "$ART/$PREFIX-latest.ipa" ]; then
      LINK_TARGET="$ART/$PREFIX-latest.ipa"
      if [ ! -f "$IPA" ] || [ "$LINK_TARGET" -nt "$IPA" ]; then IPA="$LINK_TARGET"; fi
    fi
  fi
  [ -n "${IPA:-}" ] && [ -f "$IPA" ] || die "artifacts/ipa 下没有可用 IPA（可用 --ipa <文件> 指定，或先 --from-source 生成一次）"
  TMPINFO="$(mktemp)"
  unzip -p "$IPA" Payload/KnockKnock.app/Info.plist > "$TMPINFO" 2>/dev/null || true
  IPA_VER="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$TMPINFO" 2>/dev/null || echo '?')"
  IPA_BUILD="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$TMPINFO" 2>/dev/null || echo '?')"
  rm -f "$TMPINFO"
  ok "使用：$(basename "$IPA")（版本 ${IPA_VER} build ${IPA_BUILD}）"
  if [ "$MODE" = "check" ]; then ok "check 模式结束"; echo; exit 0; fi

  say "4/5 重新签名（不重编译，仅刷新描述文件）"
  WORK="/tmp/knock-renew-work"; rm -rf "$WORK"; mkdir -p "$WORK/archive/Products/Applications" "$WORK/export"
  unzip -q "$IPA" -d "$WORK/payload" || die "解压 IPA 失败"
  cp -R "$WORK/payload/Payload/KnockKnock.app" "$WORK/archive/Products/Applications/" || die "复制 .app 失败"
  APPINFO="$WORK/archive/Products/Applications/KnockKnock.app/Info.plist"
  V="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$APPINFO" 2>/dev/null || echo unknown)"
  B="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$APPINFO" 2>/dev/null || echo 0)"
  cat > "$WORK/archive/Info.plist" <<PL
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>ArchiveVersion</key><integer>2</integer>
<key>CreationDate</key><date>$(date -u '+%Y-%m-%dT%H:%M:%SZ')</date>
<key>Name</key><string>KnockKnock</string>
<key>SchemeName</key><string>KnockKnock</string>
<key>ApplicationProperties</key><dict>
<key>ApplicationPath</key><string>Applications/KnockKnock.app</string>
<key>CFBundleIdentifier</key><string>$BUNDLE</string>
<key>CFBundleShortVersionString</key><string>$V</string>
<key>CFBundleVersion</key><string>$B</string>
<key>Team</key><string>$TEAM</string>
</dict></dict></plist>
PL
  cat > "$WORK/export.plist" <<PL
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>method</key><string>debugging</string>
<key>teamID</key><string>$TEAM</string>
<key>signingStyle</key><string>automatic</string>
<key>stripSwiftSymbols</key><true/>
</dict></plist>
PL
  "$XCB" -exportArchive -archivePath "$WORK/archive" -exportOptionsPlist "$WORK/export.plist" \
    -exportPath "$WORK/export" -allowProvisioningUpdates -allowProvisioningDeviceRegistration >"$WORK/export.log" 2>&1 || die "重新签名失败（$WORK/export.log）"
  NEWIPA="$WORK/export/KnockKnock.ipa"
  [ -f "$NEWIPA" ] || die "未生成新 IPA（$WORK/export.log）"
  unzip -q "$NEWIPA" -d "$WORK/newpayload"
  INSTALL_APP="$WORK/newpayload/Payload/KnockKnock.app"
  [ -d "$INSTALL_APP" ] || die "续签后的 .app 不存在"
  if [ "$SAVE_IPA" = 1 ]; then
    OUT="$ART/${PREFIX}-v${V}-build${B}-$(date +%Y%m%d-%H%M)-resigned.ipa"
    cp "$NEWIPA" "$OUT"; ok "已保存：$OUT"
    ln -sf "$(basename "$OUT")" "$ART/$PREFIX-latest.ipa"
    ok "已更新软链 knock-latest.ipa → $(basename "$OUT")"
  fi
fi

say "5/5 安装到 iPhone"
"$XCRUN" devicectl device install app --device "$UDID" "$INSTALL_APP" || die "安装失败"
ok "已安装"

PROF="$INSTALL_APP/embedded.mobileprovision"
if [ -f "$PROF" ]; then
  "$XCRUN" security cms -D -i "$PROF" > /tmp/knock-renew-prof.plist 2>/dev/null || true
  EXP="$(/usr/libexec/PlistBuddy -c 'Print :ExpirationDate' /tmp/knock-renew-prof.plist 2>/dev/null || true)"
  [ -n "${EXP:-}" ] && ok "新描述文件有效期：$EXP" || echo "（未能读取有效期，但安装成功即已续签）"
fi

echo
ok "✅ 续签完成。到期后再双击本脚本即可。"
echo "（按回车关闭窗口）"
read -r _ 2>/dev/null || true
