//
//  PersonaClient.swift
//  0.7.1 人格状态（P4，Swift 侧包装）：
//  - Kotlin `PersonaBridge` 只在本文件出现，SwiftUI 只接触本文件的 struct / async 方法；
//  - overview 返回 JSON 数组字符串（operatorId / name / mood / cause / tab / relation），此处解码为模型；
//  - 总开关读写 `settings.personaSystemEnabled`（persona_system_enabled）；写后回读。
//

import Foundation
import Shared

// MARK: - Swift 侧数据模型（对应 PersonaBridge.overview 的 JSON 条目）

struct PersonaStateItem: Identifiable, Hashable, Decodable {
    let operatorId: String
    let name: String
    /// 情绪中文名（平静/不悦/争执/冷战/崩溃/缓和）。
    let mood: String
    let cause: String
    /// true = 有未解决的起因（挂账）。
    let tab: Bool
    /// 身份关系（operators.userRelation）。
    let relation: String
    /// 关系张力（由情绪强度导出：无/低/中/高）。
    let tension: String?

    var id: String { operatorId }

    /// 起因文案：有挂账时追加「（未解决）」。
    var causeText: String {
        let trimmed = cause.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            return tab ? "（未解决）" : ""
        }
        return tab ? "\(trimmed)（未解决）" : trimmed
    }
}

// MARK: - AppGraphClient 扩展（人格状态）

@MainActor
extension AppGraphClient {
    /// 人格状态概览（只包含有情绪或挂账的角色；空数组 = 现在没有谁带着情绪）。
    func loadPersonaOverview() async -> Result<[PersonaStateItem], BridgeError> {
        await withCheckedContinuation { continuation in
            personaBridge.overview { json, error in
                assertMainQueue("persona.overview")
                if let error {
                    continuation.resume(returning: .failure(BridgeError(message: error)))
                } else {
                    let text = json ?? "[]"
                    do {
                        let items = try JSONDecoder().decode([PersonaStateItem].self, from: Data(text.utf8))
                        continuation.resume(returning: .success(items))
                    } catch {
                        continuation.resume(returning: .failure(BridgeError(message: "人格状态解析失败")))
                    }
                }
            }
        }
    }

    /// 人格系统总开关当前值（settings.persona_system_enabled）。
    func loadPersonaSystemEnabled() async -> Bool {
        await withCheckedContinuation { continuation in
            personaBridge.isEnabled { enabled, _ in
                assertMainQueue("persona.isEnabled")
                continuation.resume(returning: enabled.boolValue)
            }
        }
    }

    /// 写总开关并回读：返回写入后真实生效的值。
    func setPersonaSystemEnabled(_ enabled: Bool) async -> Result<Bool, BridgeError> {
        let writeResult: String? = await withCheckedContinuation { continuation in
            personaBridge.setEnabled(enabled: enabled) { error in
                assertMainQueue("persona.setEnabled")
                continuation.resume(returning: error)
            }
        }
        if let writeResult {
            return .failure(BridgeError(message: writeResult))
        }
        let readBack = await loadPersonaSystemEnabled()
        return .success(readBack)
    }
}
