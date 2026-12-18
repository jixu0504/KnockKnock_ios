// Standalone macOS harness. Uses only in-memory settings.
import Foundation

@MainActor final class AppGraphClient {
    var values: [String: Bool] = [:]
    func optionalBoolSetting(key: String) -> Bool? { values[key] }
    func putBoolSetting(key: String, value: Bool) { values[key] = value }
}

enum SelfTestLog { static func add(_ message: String) {} }

@main struct BetaRuntimeCheck {
    @MainActor static func main() {
        let bridge = AppGraphClient()
        let shared = BetaV2Policy.sharedFlagKey
        let optIn = BetaV2Policy.betaOptInKey
        let beta = BetaPromptEngineV2Store(bridge: bridge, bundleId: BetaV2Policy.betaBundleID)
        let ui = PromptEngineV2RuntimeStore(bridge: bridge, beta: beta)
        precondition(bridge.values[shared] == false && !ui.isEnabled)
        ui.setEnabled(true)
        precondition(bridge.values[optIn] == true && bridge.values[shared] == true && ui.isEnabled)
        bridge.values[shared] = false
        let restarted = BetaPromptEngineV2Store(bridge: bridge, bundleId: BetaV2Policy.betaBundleID)
        precondition(restarted.effectiveV2Enabled && bridge.values[shared] == true)
        beta.rollbackToLegacy()
        precondition(!ui.isEnabled && bridge.values[shared] == false && bridge.values[optIn] == false)
        let prod = AppGraphClient()
        prod.values[shared] = true
        let inactive = BetaPromptEngineV2Store(bridge: prod, bundleId: BetaV2Policy.productionBundleID)
        inactive.rollbackToLegacy()
        inactive.setBetaV2Enabled(true)
        precondition(prod.values == [shared: true])
        print("Beta runtime settings PASS")
    }
}
