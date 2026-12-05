#!/usr/bin/env bash
#
# 构建 KnockDev.app
#   1) swift build -c release
#   2) 组装 .app（Info.plist + Contents/MacOS/KnockDev）
#   3) ad-hoc 签名（codesign -s - --deep）
#
# 产物：tools/KnockDev/dist/KnockDev.app
set -euo pipefail

cd "$(dirname "$0")"

CONFIG="release"
APP_NAME="KnockDev"
DIST_DIR="dist"
APP_DIR="${DIST_DIR}/${APP_NAME}.app"

echo "==> swift build -c ${CONFIG}"
swift build -c "${CONFIG}"

BIN_PATH="$(swift build -c "${CONFIG}" --show-bin-path)/${APP_NAME}"
if [[ ! -x "${BIN_PATH}" ]]; then
  echo "构建产物不存在: ${BIN_PATH}" >&2
  exit 1
fi

echo "==> 组装 ${APP_DIR}"
rm -rf "${APP_DIR}"
mkdir -p "${APP_DIR}/Contents/MacOS" "${APP_DIR}/Contents/Resources"

cp "${BIN_PATH}" "${APP_DIR}/Contents/MacOS/${APP_NAME}"
chmod +x "${APP_DIR}/Contents/MacOS/${APP_NAME}"
cp "Resources/Info.plist" "${APP_DIR}/Contents/Info.plist"

# 可选：图标（存在才拷贝）
if [[ -f "Resources/AppIcon.icns" ]]; then
  cp "Resources/AppIcon.icns" "${APP_DIR}/Contents/Resources/AppIcon.icns"
fi

echo "==> ad-hoc 签名"
codesign -s - --deep --force "${APP_DIR}" 2>/dev/null || {
  echo "警告: codesign 失败（App 仍可本地运行）" >&2
}

echo "==> 校验签名"
codesign -dv "${APP_DIR}" 2>&1 | sed -n '1,6p' || true

echo ""
echo "构建完成：$(pwd)/${APP_DIR}"
echo "启动： open \"$(pwd)/${APP_DIR}\""
