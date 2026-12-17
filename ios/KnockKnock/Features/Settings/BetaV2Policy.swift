//
//  BetaV2Policy.swift
//  敲敲 M2-F-08-R1-04：Beta 专用 Prompt Engine V2 显式开关 + 深链 scheme 隔离策略。
//
//  本文件是**纯逻辑（仅 Foundation，无 SwiftUI / 无 Shared / 无 I/O 副作用）**：
//  可被 `swiftc -typecheck` 静态检查，也可被 scratch harness 直接编译执行验证。
//  运行时写入统一由 `BetaPromptEngineV2Store` 按这里返回的 Decision 执行。
//
//  隔离契约：
//  - 正式版 `com.xsbcjx.knockknock`（以及任何非 Beta bundle id）：永远不可开启 V2；
//    启动 / 回滚时若 shared 读取键 `prompt_engine_v2_enabled` 已为 true，强制写回 false。
//  - 敲敲β `com.xsbcjx.knockknock.beta`：独立键 `beta_prompt_engine_v2_enabled`（默认 false /
//    缺失即 false）；仅在用户于 Beta 诊断页显式开启时，把 shared 读取键
//    `prompt_engine_v2_enabled` 同步为 true；关闭 / 启动回退时同步为 false（Legacy）。
//  - Beta 与正式版各自使用自己的 app 容器 NSUserDefaults（iOS 沙盒按 bundle id 隔离），
//    Swift 侧不跨容器、不写正式版偏好。
//

import Foundation

// MARK: - V2 开关策略

public enum BetaV2Variant: String, Equatable {
    case production
    case beta
    /// 其他 bundle id（如 macOS `com.xsbcjx.knockknock.mac`、测试宿主、nil）：按不可开启处理。
    case other
}

/// 一次启动 / 回滚 / 切换所需的写入决策（纯数据，便于断言）。
public struct BetaV2Decision: Equatable {
    /// 当前 bundle 是否是敲敲β。
    public let isBeta: Bool
    /// 是否允许提供 V2 开关 / 允许开启（仅 Beta 为 true）。
    public let v2CanBeEnabled: Bool
    /// Beta 显式开关的目标值（正式版恒 false）。
    public let betaOptInDesired: Bool
    /// 是否应写 `beta_prompt_engine_v2_enabled`（仅 Beta，且仅当值需要变化）。
    public let shouldWriteBetaOptIn: Bool
    /// 是否应写 shared 读取键 `prompt_engine_v2_enabled`。
    public let shouldWriteSharedFlag: Bool
    /// shared 读取键应写入的值（正式版恒 false）。
    public let sharedFlagDesired: Bool
    /// 最终生效的 V2 状态（= sharedFlagDesired）。
    public let effectiveV2Enabled: Bool
}

public enum BetaV2Policy {
    public static let productionBundleID = "com.xsbcjx.knockknock"
    public static let betaBundleID = "com.xsbcjx.knockknock.beta"

    /// shared `SettingsRepository.promptEngineV2Enabled` 读取的键（默认 false）。
    public static let sharedFlagKey = "prompt_engine_v2_enabled"
    /// Beta 自有显式开关键（默认 false；正式版永不写入）。
    public static let betaOptInKey = "beta_prompt_engine_v2_enabled"

    /// 深链 scheme 白名单。
    public static let productionSchemes: Set<String> = ["knock", "rhodes"]
    public static let betaOnlySchemes: Set<String> = ["knockbeta", "knockknockbeta"]

    public static func variant(bundleId: String?) -> BetaV2Variant {
        switch bundleId {
        case .some(productionBundleID): return .production
        case .some(betaBundleID): return .beta
        default: return .other
        }
    }

    public static func isBeta(bundleId: String?) -> Bool {
        variant(bundleId: bundleId) == .beta
    }

    /// 正式版永远返回 false；只有敲敲β 允许开启 V2。
    public static func canEnableV2(bundleId: String?) -> Bool {
        isBeta(bundleId: bundleId)
    }

    /// 用户请求切换后真正允许持久化的开关值（正式版强制 false）。
    public static func shouldPersistEnabled(bundleId: String?, requested: Bool) -> Bool {
        canEnableV2(bundleId: bundleId) && requested
    }

    /// 启动 / 回滚 / 切换统一决策。
    /// - Parameters:
    ///   - bundleId: `Bundle.main.bundleIdentifier`
    ///   - betaOptIn: 已存的 `beta_prompt_engine_v2_enabled`（缺失按 false）
    ///   - sharedFlag: 已存的 `prompt_engine_v2_enabled`（缺失按 false）
    ///   - requestedOptIn: 非 nil 表示用户在 UI 上的显式切换请求；nil 表示启动/回滚对齐。
    public static func resolve(
        bundleId: String?,
        betaOptIn: Bool,
        sharedFlag: Bool,
        requestedOptIn: Bool? = nil
    ) -> BetaV2Decision {
        let isBeta = canEnableV2(bundleId: bundleId)
        // 正式版 / 非 Beta：永远不允许 V2；忽略任何请求/缓存。
        guard isBeta else {
            let sharedDesired = false
            return BetaV2Decision(
                isBeta: false,
                v2CanBeEnabled: false,
                betaOptInDesired: false,
                // 永不写 beta key（不污染正式容器里哪怕一个 Beta 专用键）
                shouldWriteBetaOptIn: false,
                shouldWriteSharedFlag: sharedFlag != sharedDesired,
                sharedFlagDesired: sharedDesired,
                effectiveV2Enabled: false
            )
        }
        // Beta：以显式请求（若提供）或已存 beta 开关为准；默认（缺失=false）不开启。
        let desiredOptIn = shouldPersistEnabled(bundleId: bundleId, requested: requestedOptIn ?? betaOptIn)
        return BetaV2Decision(
            isBeta: true,
            v2CanBeEnabled: true,
            betaOptInDesired: desiredOptIn,
            shouldWriteBetaOptIn: betaOptIn != desiredOptIn,
            shouldWriteSharedFlag: sharedFlag != desiredOptIn,
            sharedFlagDesired: desiredOptIn,
            effectiveV2Enabled: desiredOptIn
        )
    }

    /// 启动 / 回滚用：不留任何请求入口，完全由已存 Beta 开关决定（正式版恒回退 Legacy）。
    public static func resolveStartup(bundleId: String?, betaOptIn: Bool, sharedFlag: Bool) -> BetaV2Decision {
        resolve(bundleId: bundleId, betaOptIn: betaOptIn, sharedFlag: sharedFlag, requestedOptIn: nil)
    }
}

// MARK: - 深链 scheme / host / path 解析策略（纯逻辑）

public struct DeepLinkTarget: Equatable {
    public let scheme: String
    public let host: String
    public let segments: [String]
    public let isBetaScheme: Bool
}

public enum DeepLinkPolicy {
    /// 正式版只接受 knock / rhodes；敲敲β 额外接受 knockbeta / knockknockbeta。
    public static func acceptedSchemes(bundleId: String?) -> Set<String> {
        if BetaV2Policy.isBeta(bundleId: bundleId) {
            return BetaV2Policy.productionSchemes.union(BetaV2Policy.betaOnlySchemes)
        }
        return BetaV2Policy.productionSchemes
    }

    public static func isAcceptedScheme(_ rawScheme: String?, bundleId: String?) -> Bool {
        guard let scheme = rawScheme?.lowercased() else { return false }
        return acceptedSchemes(bundleId: bundleId).contains(scheme)
    }

    public static func parseScheme(_ rawScheme: String?, bundleId: String?) -> String? {
        guard let scheme = rawScheme?.lowercased(), isAcceptedScheme(scheme, bundleId: bundleId) else {
            return nil
        }
        return scheme
    }

    /// 统一的 host/path 解析（正式版与 Beta 使用同一套规则，仅 scheme 白名单不同）：
    /// - `scheme://chat/session-1` → host=chat, segments=[session-1]
    /// - `scheme:///settings/appearance`（host 为空）→ 取 path 首段作为 host：settings, [appearance]
    /// - `scheme://chat?sessionId=abc`（无 path 段）→ host=chat, segments=[abc]
    /// 不接受的 scheme / 非法 URL 返回 nil（调用方维持原有「未命中」行为）。
    public static func parse(url: URL, bundleId: String?) -> DeepLinkTarget? {
        guard let scheme = parseScheme(url.scheme, bundleId: bundleId) else { return nil }
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        var host = (components?.host ?? "").lowercased()
        var segments = url.pathComponents.filter { $0 != "/" }
        if host.isEmpty, let first = segments.first {
            // path 形式：把首段当作 host，保证 host/path 两种写法解析一致。
            host = first.lowercased()
            segments.removeFirst()
        }
        if segments.isEmpty,
           let queryValue = components?.queryItems?.first(where: { $0.name == "sessionId" || $0.name == "id" })?.value {
            segments = [queryValue]
        }
        return DeepLinkTarget(
            scheme: scheme,
            host: host,
            segments: segments,
            isBetaScheme: BetaV2Policy.betaOnlySchemes.contains(scheme)
        )
    }

    public static func parse(urlString: String, bundleId: String?) -> DeepLinkTarget? {
        guard let url = URL(string: urlString) else { return nil }
        return parse(url: url, bundleId: bundleId)
    }
}
