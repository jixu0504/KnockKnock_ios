#!/bin/bash
# M2-F-08-R1-04 自动化隔离测试：Beta V2 策略 + 深链 scheme 隔离（纯 Swift 逻辑，不构建 App、不安装）
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
POLICY="$ROOT/ios/KnockKnock/Features/Settings/BetaV2Policy.swift"
[ -f "$POLICY" ] || { echo "FAIL: missing $POLICY" >&2; exit 1; }
TMP="$(mktemp -d "${TMPDIR:-/tmp}/knock-beta-v2-policy.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
cp "$POLICY" "$TMP/BetaV2Policy.swift"
cat > "$TMP/main.swift" <<'SWIFT'
import Foundation

func expect(_ cond: Bool, _ msg: String) {
    if !cond { fputs("FAIL: \(msg)\n", stderr); exit(1) }
}
let prod = "com.xsbcjx.knockknock"
let beta = "com.xsbcjx.knockknock.beta"

// 正式版：永不开启，残留 true 强制回退 false，不写 Beta 键
let prodDefault = BetaV2Policy.resolveStartup(bundleId: prod, betaOptIn: false, sharedFlag: false)
expect(prodDefault.isBeta == false && prodDefault.v2CanBeEnabled == false && prodDefault.effectiveV2Enabled == false, "prod default off")
expect(prodDefault.shouldWriteBetaOptIn == false && prodDefault.shouldWriteSharedFlag == false, "prod default no writes")
let prodResidual = BetaV2Policy.resolveStartup(bundleId: prod, betaOptIn: true, sharedFlag: true)
expect(prodResidual.effectiveV2Enabled == false && prodResidual.sharedFlagDesired == false, "prod residual forced off")
expect(prodResidual.shouldWriteSharedFlag == true && prodResidual.shouldWriteBetaOptIn == false, "prod residual only fixes shared key")
let prodToggle = BetaV2Policy.resolve(bundleId: prod, betaOptIn: false, sharedFlag: false, requestedOptIn: true)
expect(prodToggle.effectiveV2Enabled == false && prodToggle.shouldWriteBetaOptIn == false && prodToggle.shouldWriteSharedFlag == false, "prod toggle blocked")
expect(prodToggle.v2CanBeEnabled == false, "prod cannot enable")
expect(BetaV2Policy.canEnableV2(bundleId: "com.xsbcjx.knockknock.mac") == false, "mac blocked")
expect(BetaV2Policy.canEnableV2(bundleId: nil) == false, "nil blocked")
expect(BetaV2Policy.shouldPersistEnabled(bundleId: prod, requested: true) == false, "prod persist blocked")

// Beta：默认关闭；显式开启/关闭/回滚/重启恢复
let betaDefault = BetaV2Policy.resolveStartup(bundleId: beta, betaOptIn: false, sharedFlag: false)
expect(betaDefault.isBeta && betaDefault.v2CanBeEnabled && betaDefault.effectiveV2Enabled == false, "beta default off")
expect(betaDefault.shouldWriteBetaOptIn == false && betaDefault.shouldWriteSharedFlag == false, "beta default no write")
let betaOn = BetaV2Policy.resolve(bundleId: beta, betaOptIn: false, sharedFlag: false, requestedOptIn: true)
expect(betaOn.effectiveV2Enabled && betaOn.betaOptInDesired && betaOn.shouldWriteBetaOptIn && betaOn.shouldWriteSharedFlag, "beta explicit on writes both keys")
let betaOff = BetaV2Policy.resolve(bundleId: beta, betaOptIn: true, sharedFlag: true, requestedOptIn: false)
expect(!betaOff.effectiveV2Enabled && !betaOff.betaOptInDesired && betaOff.shouldWriteBetaOptIn && betaOff.shouldWriteSharedFlag, "beta explicit off / rollback")
let betaRestartOn = BetaV2Policy.resolveStartup(bundleId: beta, betaOptIn: true, sharedFlag: false)
expect(betaRestartOn.effectiveV2Enabled && !betaRestartOn.shouldWriteBetaOptIn && betaRestartOn.shouldWriteSharedFlag, "beta restart restores opt-in")
let betaRestartOff = BetaV2Policy.resolveStartup(bundleId: beta, betaOptIn: false, sharedFlag: true)
expect(!betaRestartOff.effectiveV2Enabled && betaRestartOff.shouldWriteSharedFlag && betaRestartOff.sharedFlagDesired == false, "beta residual true reverts legacy")
let betaKeepOff = BetaV2Policy.resolveStartup(bundleId: beta, betaOptIn: false, sharedFlag: false)
expect(!betaKeepOff.shouldWriteBetaOptIn && !betaKeepOff.shouldWriteSharedFlag, "beta off no writes")

// 深链：正式版只接受 knock/rhodes；Beta 额外接受 knockbeta/knockknockbeta
func parse(_ s: String, _ bid: String?) -> DeepLinkTarget? { DeepLinkPolicy.parse(urlString: s, bundleId: bid) }
expect(parse("knock://chat/s1", prod)?.host == "chat", "prod knock")
expect(parse("rhodes://chat?sessionId=abc", prod)?.segments == ["abc"], "prod rhodes query")
expect(parse("knockbeta://chat/s1", prod) == nil, "prod rejects knockbeta")
expect(parse("knockknockbeta://chat/s1", prod) == nil, "prod rejects knockknockbeta")
expect(parse("knock://chat/s1", beta)?.host == "chat", "beta accepts knock")
expect(parse("rhodes://chat/s1", beta)?.host == "chat", "beta accepts rhodes")
expect(parse("knockbeta://chat/s1", beta)?.host == "chat", "beta accepts knockbeta")
let betaSettings = parse("knockknockbeta:///settings/beta-v2", beta)
expect(betaSettings?.host == "settings" && betaSettings?.segments == ["beta-v2"] && betaSettings?.isBetaScheme == true, "beta settings path")
expect(parse("knockbeta://settings/beta-v2", beta)?.segments == ["beta-v2"], "beta settings host")
expect(parse("knockbeta://settings/beta-v2", prod) == nil, "prod blocks beta-v2 link")
expect(parse("evil://chat/s1", beta) == nil, "beta rejects unknown scheme")

print("POLICY_ISOLATION_PASS: production=false(default/residual/toggle) beta_default=false beta_explicit_on=true beta_rollback=false deeplink_isolated=true cases=26")
SWIFT
swiftc "$TMP/BetaV2Policy.swift" "$TMP/main.swift" -o "$TMP/policy-test"
"$TMP/policy-test"
