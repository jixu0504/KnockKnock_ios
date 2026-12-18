//
//  PromptEngineV2RuntimeStore.swift
//  R4：提示词引擎 V2 正式设置（默认开启；设置首页开关 + 状态页共用）。
//

import SwiftUI

@MainActor
final class PromptEngineV2RuntimeStore: ObservableObject {
    static let flagKey = "prompt_engine_v2_enabled"

    private let bridge: AppGraphClient
    private let beta: BetaPromptEngineV2Store
    @Published private(set) var isEnabled: Bool

    init(bridge: AppGraphClient, beta: BetaPromptEngineV2Store) {
        self.beta = beta
        self.bridge = bridge
        // 正式功能默认开启：键缺失按 true；用户显式关闭后保持关闭。
        self.isEnabled = beta.isBeta ? beta.effectiveV2Enabled : (bridge.optionalBoolSetting(key: Self.flagKey) ?? true)
        beta.onChange = { [weak self] enabled in self?.isEnabled = enabled }
    }

    /// 重新从本机设置读取（用于回到设置页/状态页刷新）。
    func refresh() {
        isEnabled = beta.isBeta ? beta.effectiveV2Enabled : (bridge.optionalBoolSetting(key: Self.flagKey) ?? true)
    }

    /// 用户显式开关；只写本机 settings 键（与 shared SettingsRepository 同源）。
    func setEnabled(_ enabled: Bool) {
        if beta.isBeta {
            beta.setBetaV2Enabled(enabled)
            return
        }
        bridge.putBoolSetting(key: Self.flagKey, value: enabled)
        refresh()
    }
}
