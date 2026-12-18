//
//  BetaPromptEngineV2Store.swift
//  M2-F-08-R1-04：Beta 专用 Prompt Engine V2 显式开关 / 回滚控制器（运行时）。
//
//  所有写入决策来自纯函数 `BetaV2Policy`（见 BetaV2Policy.swift）：
//  - 非 Beta 构建不读取或更改此控制器管理的偏好。
//  - 敲敲β（com.xsbcjx.knockknock.beta）：独立键 `beta_prompt_engine_v2_enabled`（默认 false），
//    仅显式开启时同步 `prompt_engine_v2_enabled=true`；关闭 / 回滚 / 启动时按显式开关值回退
//    Legacy（false）。不自动开启。
//  - 存储通过 `AppGraphClient` → shared `SettingsBridge` → `SettingsRepository` →
//    NSUserDefaults（各 app 自己的沙盒容器；Beta 不写正式版容器/偏好）。
//

import SwiftUI

@MainActor
final class BetaPromptEngineV2Store: ObservableObject {
    let bundleId: String?
    private let bridge: AppGraphClient
    var onChange: ((Bool) -> Void)?

    /// Beta 显式开关当前值（正式版恒 false）。
    @Published private(set) var betaOptIn: Bool = false
    /// 当前实际生效的 V2 状态（= shared 读取键的值）。
    @Published private(set) var effectiveV2Enabled: Bool = false
    /// 回读 shared 读取键 `prompt_engine_v2_enabled` 的结果（诊断/自检证据）。
    @Published private(set) var sharedFlagReadBack: Bool = false
    /// 最近一次策略动作（诊断展示）。
    @Published private(set) var lastAction: String = ""

    init(bridge: AppGraphClient, bundleId: String? = Bundle.main.bundleIdentifier) {
        self.bridge = bridge
        self.bundleId = bundleId
        if isBeta { enforcePolicy(reason: "startup") }
    }

    /// 仅敲敲β 为 true（正式版不展示任何 V2 开关）。
    var isBeta: Bool {
        BetaV2Policy.isBeta(bundleId: bundleId)
    }

    var variantLabel: String {
        switch BetaV2Policy.variant(bundleId: bundleId) {
        case .production: return "正式版"
        case .beta: return "敲敲β"
        case .other: return "其他构建"
        }
    }

    private var storedBetaOptIn: Bool {
        bridge.optionalBoolSetting(key: BetaV2Policy.betaOptInKey) ?? false
    }

    private var storedSharedFlag: Bool {
        bridge.optionalBoolSetting(key: BetaV2Policy.sharedFlagKey) ?? true
    }

    /// 启动 / 回滚：不留请求入口，完全按已存状态与 bundle 隔离策略对齐。
    func enforcePolicy(reason: String) {
        guard isBeta else { return }
        let decision = BetaV2Policy.resolveStartup(
            bundleId: bundleId,
            betaOptIn: storedBetaOptIn,
            sharedFlag: storedSharedFlag
        )
        apply(decision, reason: reason)
    }

    /// 用户显式切换（仅 Beta UI 可触发；正式版即使被调用也只会得到 false 且不写 Beta 键）。
    func setBetaV2Enabled(_ requested: Bool) {
        guard isBeta else { return }
        let decision = BetaV2Policy.resolve(
            bundleId: bundleId,
            betaOptIn: storedBetaOptIn,
            sharedFlag: storedSharedFlag,
            requestedOptIn: requested
        )
        apply(decision, reason: "toggle")
    }

    /// 回滚：显式关闭 Beta 开关并立即回退 Legacy（同步 `prompt_engine_v2_enabled=false`）。
    func rollbackToLegacy() {
        guard isBeta else { return }
        let decision = BetaV2Policy.resolve(
            bundleId: bundleId,
            betaOptIn: storedBetaOptIn,
            sharedFlag: storedSharedFlag,
            requestedOptIn: false
        )
        apply(decision, reason: "rollback")
    }

    /// 诊断行（设置页 / 自检日志）。
    var diagnosticsLine: String {
        "betaV2 bundle=\(bundleId ?? "nil") variant=\(variantLabel) optIn=\(betaOptIn) "
            + "effective=\(effectiveV2Enabled) sharedReadBack=\(sharedFlagReadBack) last=\(lastAction)"
    }

    private func apply(_ decision: BetaV2Decision, reason: String) {
        // 双保险：即使决策结构被误用，也绝不在非 Beta 写 Beta 专用键。
        if decision.isBeta && decision.shouldWriteBetaOptIn {
            bridge.putBoolSetting(key: BetaV2Policy.betaOptInKey, value: decision.betaOptInDesired)
        }
        let writeShared = decision.shouldWriteSharedFlag || bridge.optionalBoolSetting(key: BetaV2Policy.sharedFlagKey) == nil
        if writeShared {
            bridge.putBoolSetting(key: BetaV2Policy.sharedFlagKey, value: decision.sharedFlagDesired)
        }
        betaOptIn = decision.betaOptInDesired
        sharedFlagReadBack = storedSharedFlag
        // 生效状态以「策略允许 + 回读到的 shared 值」为准（正式版永远 false）。
        effectiveV2Enabled = decision.v2CanBeEnabled && sharedFlagReadBack
        onChange?(effectiveV2Enabled)
        lastAction = "\(reason): betaKeyWritten=\(decision.isBeta && decision.shouldWriteBetaOptIn) "
            + "sharedWritten=\(writeShared) target=\(decision.sharedFlagDesired)"
        SelfTestLog.add("betaV2 \(diagnosticsLine)")
    }
}
