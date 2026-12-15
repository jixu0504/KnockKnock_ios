#!/usr/bin/env bash
#
# build-beta.sh — 构建「敲敲β」（测试版）到已连接的物理 iPhone，与正式版 `敲敲` 并存。
#
# 与 build-device.sh 的唯一区别：构建时覆盖三个 build setting，
# 让产物是另一个 App（另一个 bundle id → 独立数据容器，不覆盖正式版）：
#   PRODUCT_BUNDLE_IDENTIFIER = com.xsbcjx.knockknock.beta
#   APP_DISPLAY_NAME          = 敲敲β
#   APP_URL_SCHEME            = knockbeta / knockknockbeta
#
# 用法：
#   ./scripts/build-beta.sh                 # 构建 + 安装 + 启动
#   ./scripts/build-beta.sh --no-launch     # 只构建 + 安装
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROJECT="$ROOT/ios/KnockKnock.xcodeproj"
FRAMEWORK_DIR="$ROOT/shared/build/bin/iosArm64/releaseFramework"
DERIVED="$ROOT/.build-beta"
JDK_HOME="${JDK_HOME:-$HOME/jdks/jdk-21.0.13.1+2/Contents/Home}"
GRADLE_BIN="${GRADLE_BIN:-$HOME/.gradle/wrapper/dists/gradle-8.10.2-all/ezxzryhqdbf6stsda8vkgso9x/gradle-8.10.2/bin/gradle}"

BETA_BUNDLE_ID="com.xsbcjx.knockknock.beta"
BETA_DISPLAY_NAME="敲敲β"
BETA_SCHEME="knockbeta"
BETA_SCHEME_LEGACY="knockknockbeta"

LAUNCH=1
INSTALL=1
EXPORT_IPA=0
for arg in "$@"; do
  case "$arg" in
    --no-launch) LAUNCH=0 ;;
    --no-install) INSTALL=0; LAUNCH=0 ;;
    --export-ipa) EXPORT_IPA=1 ;;
  esac
done

echo "== 1/5 检查物理设备 =="
DEVICE_JSON="$(xcrun devicectl list devices --json-output - 2>/dev/null || true)"
if ! echo "$DEVICE_JSON" | grep -q '"hardwareProperties"'; then
  echo "❌ 没有检测到物理 iPhone（模拟器不属于真机）。"
  exit 1
fi
DEVICE_UDID="$(echo "$DEVICE_JSON" | python3 -c '
import json,sys
try:
    d=json.load(sys.stdin)
    for dev in d.get("result",{}).get("devices",[]):
        if str(dev.get("hardwareProperties",{}).get("platform","")).lower()!="simulator":
            print(dev.get("identifier")); break
except Exception:
    pass
')"
echo "✅ 设备: ${DEVICE_UDID:-unknown}"

echo "== 2/5 检查签名 =="
if ! security find-identity -v -p codesigning 2>/dev/null | grep -q "valid identities found"; then
  echo "❌ 没有代码签名证书。请在 Xcode 登录 Apple ID 并 Run 一次以生成证书。"
  exit 1
fi
if [[ -z "${DEVELOPMENT_TEAM:-}" ]]; then
  TEAM="$(grep -m1 'DEVELOPMENT_TEAM = ' "$PROJECT/project.pbxproj" 2>/dev/null | sed 's/.*DEVELOPMENT_TEAM = \(.*\);.*/\1/' || true)"
  [[ -n "$TEAM" ]] && export DEVELOPMENT_TEAM="$TEAM"
fi
echo "✅ team: ${DEVELOPMENT_TEAM:-<工程内配置>}"

echo "== 3/5 检查 Shared.framework（iosArm64 release） =="
if [[ ! -d "$FRAMEWORK_DIR/Shared.framework" ]]; then
  echo "… 缺少 framework，使用 Gradle 构建（约 1–3 分钟）"
  ( cd "$ROOT" && JAVA_HOME="$JDK_HOME" "$GRADLE_BIN" --no-daemon --console=plain :shared:linkReleaseFrameworkIosArm64 )
fi
echo "✅ framework: $FRAMEWORK_DIR/Shared.framework"

echo "== 4/5 xcodebuild（β：覆盖 bundle id / 显示名 / URL scheme） =="
cd "$ROOT/ios"
xcodebuild build \
  -project "$PROJECT" \
  -scheme KnockKnock \
  -configuration Debug \
  -destination 'generic/platform=iOS' \
  -derivedDataPath "$DERIVED" \
  -allowProvisioningUpdates \
  PRODUCT_BUNDLE_IDENTIFIER="$BETA_BUNDLE_ID" \
  APP_DISPLAY_NAME="$BETA_DISPLAY_NAME" \
  APP_URL_SCHEME="$BETA_SCHEME" \
  APP_URL_SCHEME_LEGACY="$BETA_SCHEME_LEGACY" \
  ${DEVELOPMENT_TEAM:+DEVELOPMENT_TEAM="$DEVELOPMENT_TEAM"} \
  | tail -20

APP_PATH="$DERIVED/Build/Products/Debug-iphoneos/KnockKnock.app"
[[ -d "$APP_PATH" ]] || { echo "❌ 构建产物未找到: $APP_PATH"; exit 1; }

# 校验产物的身份确实换成了 β
BUILT_ID="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$APP_PATH/Info.plist")"
BUILT_NAME="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleDisplayName' "$APP_PATH/Info.plist")"
echo "== 产物身份：$BUILT_ID / $BUILT_NAME =="
if [[ "$BUILT_ID" != "$BETA_BUNDLE_ID" ]]; then
  echo "❌ 产物 bundle id 不是 β（$BUILT_ID）——拒绝安装，避免覆盖正式版！"
  exit 1
fi

if [[ "$EXPORT_IPA" == "1" ]]; then
  echo "== 4b/5 导出 β IPA（供 knock-renew --beta 续签用） =="
  BETA_V="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$APP_PATH/Info.plist")"
  BETA_B="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$APP_PATH/Info.plist")"
  mkdir -p "$ROOT/artifacts/ipa-beta"
  OUT="$ROOT/artifacts/ipa-beta/knockbeta-v${BETA_V}-build${BETA_B}-$(date +%Y%m%d-%H%M).ipa"
  WORK_IPA="$(mktemp -d)"
  mkdir -p "$WORK_IPA/Payload"
  cp -R "$APP_PATH" "$WORK_IPA/Payload/KnockKnock.app"
  ( cd "$WORK_IPA" && zip -qry "$OUT" Payload )
  rm -rf "$WORK_IPA"
  ln -sf "$(basename "$OUT")" "$ROOT/artifacts/ipa-beta/knockbeta-latest.ipa"
  echo "💾 β IPA: $OUT"
  echo "   续签：tools/knock-renew/renew.sh --beta"
fi

echo "== 5/5 安装（与正式版并存） =="
if [[ "$INSTALL" == "0" ]]; then
  echo "（--no-install：跳过安装；产物在 ${APP_PATH}）"
elif [[ -n "${DEVICE_UDID:-}" ]]; then
  xcrun devicectl device install app --device "$DEVICE_UDID" "$APP_PATH"
  if [[ "$LAUNCH" == "1" ]]; then
    xcrun devicectl device process launch --device "$DEVICE_UDID" "$BETA_BUNDLE_ID" || true
  fi
else
  echo "⚠️ 无法解析设备 UDID，请手动安装："
  echo "   xcrun devicectl device install app --device <UDID> \"$APP_PATH\""
fi
echo "✅ 完成（β 已装；正式版二进制未受影响）"
echo "⚠️ 国行 iPhone 提示：装完 β 后正式版「敲敲」的 无线数据 权限可能被 iOS 重置为关闭 → 表现为断网。"
echo "   修法：设置 → 敲敲 → 无线数据 → 无线局域网与蜂窝网络，然后划掉敲敲重开。"
