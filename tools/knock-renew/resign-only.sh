#!/bin/bash
# 只重签，不安装 —— 用于把仓库里的旧 IPA 换成最新描述文件后再发布
set -u
set -o pipefail
TEAM="7PPJKDAPJZ"
BUNDLE="com.xsbcjx.knockknock"
REPO="/Users/jackchen/Hermes/敲敲开发 workplace/rhodeslink_ios"
IPA="$REPO/artifacts/ipa/knock-v0.6.0-build22-20261209e.ipa"
OUT_DIR="$REPO/artifacts/ipa"

WORK="/tmp/knock-resign"; rm -rf "$WORK"
mkdir -p "$WORK/archive/Products/Applications" "$WORK/export"
unzip -q "$IPA" -d "$WORK/payload" || { echo "解压失败"; exit 1; }
cp -R "$WORK/payload/Payload/KnockKnock.app" "$WORK/archive/Products/Applications/" || exit 1

APPINFO="$WORK/archive/Products/Applications/KnockKnock.app/Info.plist"
V=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$APPINFO")
B=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$APPINFO")
echo "源 IPA: 版本 $V build $B"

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

xcodebuild -exportArchive -archivePath "$WORK/archive" -exportOptionsPlist "$WORK/export.plist" \
  -exportPath "$WORK/export" -allowProvisioningUpdates -allowProvisioningDeviceRegistration \
  >"$WORK/export.log" 2>&1 || { echo "重签失败，日志尾部："; tail -15 "$WORK/export.log"; exit 1; }

NEWIPA="$WORK/export/KnockKnock.ipa"
[ -f "$NEWIPA" ] || { echo "未生成新 IPA"; exit 1; }

# 校验新包
rm -rf "$WORK/newpayload"; unzip -q "$NEWIPA" -d "$WORK/newpayload"
APP="$WORK/newpayload/Payload/KnockKnock.app"
NV=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$APP/Info.plist")
NB=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$APP/Info.plist")
security cms -D -i "$APP/embedded.mobileprovision" > "$WORK/prof.plist" 2>/dev/null
EXP=$(/usr/libexec/PlistBuddy -c 'Print :ExpirationDate' "$WORK/prof.plist" 2>/dev/null)
NAME=$(/usr/libexec/PlistBuddy -c 'Print :Name' "$WORK/prof.plist" 2>/dev/null)
echo "新 IPA: 版本 $NV build $NB"
echo "描述文件: $NAME"
echo "到期时间: $EXP"

OUT="$OUT_DIR/KnockKnock-${NV}.ipa"
cp "$NEWIPA" "$OUT"
echo "已输出: $OUT ($(du -h "$OUT" | cut -f1))"
