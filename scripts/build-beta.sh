#!/usr/bin/env bash
#
# build-beta.sh — 构建 / 可选安装 KnockKnockBeta（敲敲β）独立 Beta 应用
#
# 与正式版 build-device.sh 完全隔离：
#   - scheme / target / 产物：KnockKnockBeta（KnockKnockBeta.app）
#   - Bundle ID：com.xsbcjx.knockknock.beta（硬拒绝正式 ID：com.xsbcjx.knockknock）
#   - DerivedData：<repo>/.build-beta（不碰 .build-device）
#   - 默认只构建、不安装；仅显式传入 --install 才安装并启动 Beta ID
#
# 用法：
#   ./scripts/build-beta.sh                          # 仅构建，不安装
#   ./scripts/build-beta.sh --install                # 构建 + 安装 + 启动（强制校验 Beta ID）
#   CONFIGURATION=Release ./scripts/build-beta.sh    # 指定配置（默认 Debug）
#   DEVELOPMENT_TEAM=XXXXXXXXXX ./scripts/build-beta.sh
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROJECT="$ROOT/ios/KnockKnock.xcodeproj"
SCHEME="KnockKnockBeta"
TARGET="KnockKnockBeta"
PRODUCT_NAME="KnockKnockBeta"
APP_NAME="KnockKnockBeta.app"

# 身份常量：Beta 必须是正式 ID 的独立子域，绝不相等。
PROD_BUNDLE_ID="com.xsbcjx.knockknock"
BETA_BUNDLE_ID="com.xsbcjx.knockknock.beta"
EXPECTED_VERSION="0.7.0"
EXPECTED_BUILD="23"

INFO_BETA="$ROOT/ios/Config/Info-Beta.plist"
ENTITLEMENTS_BETA="$ROOT/ios/Config/KnockKnockBeta.entitlements"
SCHEME_FILE="$PROJECT/xcshareddata/xcschemes/KnockKnockBeta.xcscheme"

FRAMEWORK_DIR="$ROOT/shared/build/bin/iosArm64/releaseFramework"
DERIVED="$ROOT/.build-beta"
JDK_HOME="${JDK_HOME:-$HOME/jdks/jdk-21.0.13.1+2/Contents/Home}"
DEFAULT_GRADLE="$HOME/gradle-8.10.2/bin/gradle"
[[ -x "$DEFAULT_GRADLE" ]] || DEFAULT_GRADLE="$HOME/.gradle/wrapper/dists/gradle-8.10.2-all/ezxzryhqdbf6stsda8vkgso9x/gradle-8.10.2/bin/gradle"
GRADLE_BIN="${GRADLE_BIN:-$DEFAULT_GRADLE}"

CONFIGURATION="${CONFIGURATION:-Debug}"
DO_INSTALL=0

die() { echo "❌ $*" >&2; exit 1; }
assert_eq() {
  local label="$1" actual="$2" expected="$3"
  [[ "$actual" == "$expected" ]] || die "$label 断言失败：期望 '$expected'，实际 '$actual'"
}

for arg in "$@"; do
  case "$arg" in
    --install) DO_INSTALL=1 ;;
    -h|--help)
      sed -n '2,18p' "${BASH_SOURCE[0]}"
      exit 0
      ;;
    *) die "未知参数：${arg}（仅支持 --install / --help）" ;;
  esac
done

echo "== 1/5 硬断言：Beta 身份与正式版隔离 =="
[[ "$SCHEME" == "KnockKnockBeta" ]] || die "scheme 必须为 KnockKnockBeta"
[[ "$TARGET" == "KnockKnockBeta" ]] || die "target 必须为 KnockKnockBeta"
[[ "$PRODUCT_NAME" == "KnockKnockBeta" && "$APP_NAME" == "KnockKnockBeta.app" ]] || die "产物名必须为 KnockKnockBeta.app"
[[ "$BETA_BUNDLE_ID" != "$PROD_BUNDLE_ID" ]] || die "Beta Bundle ID 不得等于正式版 Bundle ID"
[[ "$BETA_BUNDLE_ID" == "$PROD_BUNDLE_ID".* ]] || die "Beta Bundle ID 必须是正式 ID 的独立子域"
[[ -d "$PROJECT" ]] || die "未找到工程：$PROJECT"
[[ -f "$SCHEME_FILE" ]] || die "未找到共享 Beta scheme：$SCHEME_FILE"
grep -Fq 'BlueprintName = "KnockKnockBeta"' "$SCHEME_FILE" || die "Beta scheme 未指向 KnockKnockBeta target"
grep -Fq 'BuildableName = "KnockKnockBeta.app"' "$SCHEME_FILE" || die "Beta scheme 产物名不是 KnockKnockBeta.app"
grep -Fq "BlueprintIdentifier = \"7B0000000000000000000020\"" "$SCHEME_FILE" || die "Beta scheme BlueprintIdentifier 不匹配"
[[ "$DERIVED" != "$ROOT/.build-device" ]] || die "Beta 不得复用正式版 DerivedData"

plutil -lint "$INFO_BETA" >/dev/null || die "Info-Beta.plist 非法"
plutil -lint "$ENTITLEMENTS_BETA" >/dev/null || die "KnockKnockBeta.entitlements 非法"

# Entitlements 不得出现正式版 Keychain group / App Group
if grep -Eq '<string>[^<]*com\.xsbcjx\.knockknock</string>' "$ENTITLEMENTS_BETA"; then
  die "Beta entitlements 包含正式版 Keychain access group"
fi
if grep -Fq "com.apple.security.application-groups" "$ENTITLEMENTS_BETA"; then
  die "Beta entitlements 不得声明 App Group"
fi

# Info-Beta 必须使用 Beta 专有 URL scheme 与 BGTask 标识符，且不含正式版 BGTask ID
grep -Fq "<string>knockbeta</string>" "$INFO_BETA" || die "Info-Beta 缺少 URL scheme knockbeta"
grep -Fq "<string>knockknockbeta</string>" "$INFO_BETA" || die "Info-Beta 缺少 URL scheme knockknockbeta"
for id in \
  "com.xsbcjx.knockknock.beta.a7.refresh" \
  "com.xsbcjx.knockknock.beta.automation.plan" \
  "com.xsbcjx.knockknock.beta.automation.deliver"; do
  grep -Fq "<string>$id</string>" "$INFO_BETA" || die "Info-Beta 缺少 BGTask 标识符：$id"
done
for id in \
  "com.xsbcjx.knockknock.a7.refresh" \
  "com.xsbcjx.knockknock.automation.plan" \
  "com.xsbcjx.knockknock.automation.deliver"; do
  grep -Fq "<string>$id</string>" "$INFO_BETA" && die "Info-Beta 不得包含正式版 BGTask 标识符：$id"
done

# 从 Xcode 解析实际生效的 build settings（只读查询，使用独立 DerivedData）
SETTINGS="$(xcodebuild -project "$PROJECT" -scheme "$SCHEME" -configuration "$CONFIGURATION" \
  -derivedDataPath "$DERIVED" -showBuildSettings 2>/dev/null)" || die "无法读取 $SCHEME 的 build settings"
setting() {
  printf '%s\n' "$SETTINGS" | awk -F' = ' -v key="$1" '
    $1 ~ "^[[:space:]]*" key "$" { sub(/^[[:space:]]*/, "", $1); print $2; exit }
  '
}
RESOLVED_BUNDLE_ID="$(setting PRODUCT_BUNDLE_IDENTIFIER)"
RESOLVED_PRODUCT_NAME="$(setting PRODUCT_NAME)"
RESOLVED_INFOPLIST="$(setting INFOPLIST_FILE)"
RESOLVED_ENTITLEMENTS="$(setting CODE_SIGN_ENTITLEMENTS)"
RESOLVED_VERSION="$(setting MARKETING_VERSION)"
RESOLVED_BUILD="$(setting CURRENT_PROJECT_VERSION)"

[[ "$RESOLVED_BUNDLE_ID" == "$PROD_BUNDLE_ID" ]] && die "拒绝构建：$SCHEME 解析到正式版 Bundle ID $PROD_BUNDLE_ID"
assert_eq "PRODUCT_BUNDLE_IDENTIFIER" "$RESOLVED_BUNDLE_ID" "$BETA_BUNDLE_ID"
assert_eq "PRODUCT_NAME" "$RESOLVED_PRODUCT_NAME" "$PRODUCT_NAME"
assert_eq "INFOPLIST_FILE" "$RESOLVED_INFOPLIST" "Config/Info-Beta.plist"
assert_eq "CODE_SIGN_ENTITLEMENTS" "$RESOLVED_ENTITLEMENTS" "Config/KnockKnockBeta.entitlements"
assert_eq "MARKETING_VERSION" "$RESOLVED_VERSION" "$EXPECTED_VERSION"
assert_eq "CURRENT_PROJECT_VERSION" "$RESOLVED_BUILD" "$EXPECTED_BUILD"
echo "✅ bundle=$RESOLVED_BUNDLE_ID product=$RESOLVED_PRODUCT_NAME version=$RESOLVED_VERSION($RESOLVED_BUILD)"

echo "== 2/5 检查签名 =="
if ! security find-identity -v -p codesigning 2>/dev/null | grep -q "valid identities found"; then
  die "没有代码签名证书。请在 Xcode 登录 Apple ID 并 Run 一次以生成证书。"
fi
if [[ -z "${DEVELOPMENT_TEAM:-}" ]]; then
  TEAM="$(grep -m1 'DEVELOPMENT_TEAM = ' "$PROJECT/project.pbxproj" 2>/dev/null | sed 's/.*DEVELOPMENT_TEAM = \(.*\);.*/\1/' || true)"
  [[ -n "$TEAM" ]] && export DEVELOPMENT_TEAM="$TEAM"
fi
echo "✅ team: ${DEVELOPMENT_TEAM:-<工程内配置>}"

echo "== 3/5 构建/校验 Shared.framework（iosArm64 release） =="
if [[ ! -x "$GRADLE_BIN" ]]; then
  die "未找到 Gradle：$GRADLE_BIN（可用 GRADLE_BIN=... 指定）"
fi
# 始终调用 Gradle link 任务（增量；若已最新会快速 UP-TO-DATE），避免复用过期 framework 导致 Schema/逻辑落后于源码。
( cd "$ROOT" && JAVA_HOME="$JDK_HOME" "$GRADLE_BIN" --no-daemon --console=plain :shared:linkReleaseFrameworkIosArm64 )
[[ -d "$FRAMEWORK_DIR/Shared.framework" ]] || die "缺少 framework：$FRAMEWORK_DIR/Shared.framework"
echo "✅ framework: $FRAMEWORK_DIR/Shared.framework"

echo "== 4/5 xcodebuild（独立 DerivedData: ${DERIVED}） =="
XCODE_ARGS=(
  build
  -project "$PROJECT"
  -scheme "$SCHEME"
  -configuration "$CONFIGURATION"
  -destination 'generic/platform=iOS'
  -derivedDataPath "$DERIVED"
  -allowProvisioningUpdates
)
if [[ -n "${DEVELOPMENT_TEAM:-}" ]]; then
  XCODE_ARGS+=(DEVELOPMENT_TEAM="$DEVELOPMENT_TEAM")
fi
( cd "$ROOT/ios" && xcodebuild "${XCODE_ARGS[@]}" ) | tail -20

APP_PATH="$DERIVED/Build/Products/${CONFIGURATION}-iphoneos/$APP_NAME"
[[ -d "$APP_PATH" ]] || die "Beta 构建产物未找到：$APP_PATH"
[[ "$(basename "$APP_PATH")" == "$APP_NAME" ]] || die "构建产物名不是 ${APP_NAME}：${APP_PATH}"
[[ "$APP_PATH" != *"/KnockKnock.app" ]] || die "误命中正式版产物 KnockKnock.app"

PLIST="$APP_PATH/Info.plist"
[[ -f "$PLIST" ]] || die "产物缺少 Info.plist：$PLIST"
BUILT_BUNDLE_ID="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$PLIST")"
BUILT_DISPLAY_NAME="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleDisplayName' "$PLIST")"
BUILT_VERSION="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$PLIST")"
BUILT_BUILD="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$PLIST")"

[[ "$BUILT_BUNDLE_ID" == "$PROD_BUNDLE_ID" ]] && die "拒绝：产物 Bundle ID 为正式版 $PROD_BUNDLE_ID"
assert_eq "产物 CFBundleIdentifier" "$BUILT_BUNDLE_ID" "$BETA_BUNDLE_ID"
assert_eq "产物 CFBundleDisplayName" "$BUILT_DISPLAY_NAME" "敲敲β"
assert_eq "产物 CFBundleShortVersionString" "$BUILT_VERSION" "$EXPECTED_VERSION"
assert_eq "产物 CFBundleVersion" "$BUILT_BUILD" "$EXPECTED_BUILD"

for id in \
  "com.xsbcjx.knockknock.beta.a7.refresh" \
  "com.xsbcjx.knockknock.beta.automation.plan" \
  "com.xsbcjx.knockknock.beta.automation.deliver"; do
  /usr/libexec/PlistBuddy -c "Print :BGTaskSchedulerPermittedIdentifiers" "$PLIST" | grep -Fq "$id" \
    || die "产物 Info.plist 缺少 BGTask 标识符：$id"
done
/usr/libexec/PlistBuddy -c "Print :BGTaskSchedulerPermittedIdentifiers" "$PLIST" \
  | grep -Fq "com.xsbcjx.knockknock.a7.refresh" && die "产物 Info.plist 含正式版 BGTask 标识符"
/usr/libexec/PlistBuddy -c "Print :BGTaskSchedulerPermittedIdentifiers" "$PLIST" \
  | grep -Fq "com.xsbcjx.knockknock.automation.plan" && die "产物 Info.plist 含正式版 BGTask 标识符"
/usr/libexec/PlistBuddy -c "Print :BGTaskSchedulerPermittedIdentifiers" "$PLIST" \
  | grep -Fq "com.xsbcjx.knockknock.automation.deliver" && die "产物 Info.plist 含正式版 BGTask 标识符"

EMBEDDED_ENT="$(codesign -d --entitlements :- "$APP_PATH" 2>/dev/null || true)"
if printf '%s' "$EMBEDDED_ENT" | grep -Eq '<string>[^<]*com\.xsbcjx\.knockknock</string>'; then
  die "产物嵌入 entitlements 含正式版 Keychain access group"
fi
if printf '%s' "$EMBEDDED_ENT" | grep -Fq "com.apple.security.application-groups"; then
  die "产物嵌入 entitlements 含 App Group"
fi

echo "✅ 产物: $APP_PATH"
echo "✅ 身份: $BUILT_BUNDLE_ID · $BUILT_DISPLAY_NAME · $BUILT_VERSION($BUILT_BUILD)"

echo "== 5/5 安装 / 启动（默认跳过） =="
if [[ "$DO_INSTALL" -ne 1 ]]; then
  echo "ℹ️ 未传 --install：仅构建，不安装、不启动。"
  exit 0
fi

# 安装前再次硬断言：只能是 Beta ID
assert_eq "安装前 Bundle ID" "$BUILT_BUNDLE_ID" "$BETA_BUNDLE_ID"
[[ "$BUILT_BUNDLE_ID" != "$PROD_BUNDLE_ID" ]] || die "拒绝安装正式版 Bundle ID"

DEVICE_JSON="$(xcrun devicectl list devices --json-output - 2>/dev/null || true)"
if ! printf '%s' "$DEVICE_JSON" | grep -q '"hardwareProperties"'; then
  die "没有检测到物理 iPhone（模拟器不属于真机）。"
fi
DEVICE_UDID="${DEVICE_UDID:-$(printf '%s' "$DEVICE_JSON" | python3 -c '
import json,sys
try:
    d=json.load(sys.stdin)
    for dev in d.get("result",{}).get("devices",[]):
        if str(dev.get("hardwareProperties",{}).get("platform","")).lower()!="simulator":
            print(dev.get("identifier")); break
except Exception:
    pass
')}"
[[ -n "$DEVICE_UDID" ]] || die "无法解析物理设备 UDID"

xcrun devicectl device install app --device "$DEVICE_UDID" "$APP_PATH"
xcrun devicectl device process launch --device "$DEVICE_UDID" "$BETA_BUNDLE_ID"
echo "✅ 已安装并启动 Beta：$BETA_BUNDLE_ID"
