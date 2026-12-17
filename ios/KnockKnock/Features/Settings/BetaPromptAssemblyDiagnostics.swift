//
//  BetaPromptAssemblyDiagnostics.swift
//  敲敲 M2-F-08-R2：敲敲β 专用 PromptAssemblyReport 观察/本地导出模型。
//
//  数据来自 shared 生产 PromptAssemblyReportStore.diagnosticsJson()：
//  - 只含脱敏统计（surface/mode/turn 短哈希/耗时/字符/估算 token/段 skip/trim/warning/成员预算块名）；
//  - 不含 Prompt 正文、聊天正文、私人记忆、密钥、路径、完整 sessionId 或成员姓名；
//  - 仅由 Beta 诊断页调用；正式版不展示入口、不可达。
//

import Foundation

struct BetaPromptSegmentDiagnostic: Codable, Identifiable, Hashable {
    let id: String
    let category: String
    let required: Bool
    let included: Bool
    let chars: Int
    let estimatedTokens: Int
    let trimmedChars: Int
    let maxChars: Int
    let skipReason: String

    var stableKey: String { "\(id)-\(category)" }
}

struct BetaPromptMemberDiagnostic: Codable, Hashable {
    let characterTag: String
    let status: String
    let rawChars: Int
    let finalChars: Int
    let keptBlocks: [String]
    let droppedBlocks: [String]
    let reason: String
}

struct BetaPromptMemberReportDiagnostic: Codable, Hashable {
    let budgetChars: Int
    let memberCount: Int
    let rawChars: Int
    let finalChars: Int
    let trimmedChars: Int
    let reason: String
    let members: [BetaPromptMemberDiagnostic]
}

struct BetaPromptReportDiagnostic: Codable, Identifiable, Hashable {
    let engine: String
    let type: String
    let mode: String
    let surface: String
    let sessionTag: String
    let turnTag: String
    let templateMode: String
    let isAuto: Bool
    let isTempGroup: Bool
    let durationMs: Int64
    let durationUs: Int64?
    let totalChars: Int
    let totalEstimatedTokens: Int
    let contentHash: String
    let includedCount: Int
    let skippedCount: Int
    let trimmedCount: Int
    let warnings: [String]
    let segments: [BetaPromptSegmentDiagnostic]
    let memberReport: BetaPromptMemberReportDiagnostic?

    var id: String { "\(surface)-\(turnTag)-\(contentHash)-\(durationMs)" }

    var skippedSegments: [BetaPromptSegmentDiagnostic] {
        segments.filter { !$0.included || $0.trimmedChars > 0 }
    }
}

struct BetaPromptPerfSample: Codable, Identifiable, Hashable {
    let engine: String
    let surface: String
    let mode: String
    let isAuto: Bool
    let isTempGroup: Bool
    let sessionTag: String
    let turnTag: String
    let promptBuildUs: Int64
    let segmentAssemblyUs: Int64
    let personaPreUs: Int64
    let systemChars: Int
    let totalChars: Int
    let estimatedTokens: Int

    var id: String { "\(engine)-\(surface)-\(turnTag)-\(promptBuildUs)" }
}

@MainActor
enum BetaPromptAssemblyDiagnosticsClient {
    /// 读取私聊 + 群聊/自动群聊生产 sink 的脱敏报告，合并返回（最近优先展示由调用方决定）。
    static func load() -> [BetaPromptReportDiagnostic] {
        let privateReports = decode(AppGraphClient.shared.privatePromptAssemblyDiagnosticsJson())
        let groupReports = decode(AppGraphClient.shared.groupPromptAssemblyDiagnosticsJson())
        return privateReports + groupReports
    }

    static func clear() {
        AppGraphClient.shared.clearPromptAssemblyReports()
    }

    /// 导出最近报告到 Beta 自己的 Documents（不联网、不写正式容器）；返回文件名。
    static func exportToDocuments() -> String? {
        let reports = load()
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        guard let data = try? encoder.encode(reports) else { return nil }
        guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else { return nil }
        let name = "prompt-assembly-reports-\(reports.count).json"
        let url = docs.appendingPathComponent(name)
        do {
            try data.write(to: url, options: .atomic)
            return name
        } catch {
            return nil
        }
    }

    static func loadPerf() -> [BetaPromptPerfSample] {
        guard let data = AppGraphClient.shared.promptPerfDiagnosticsJson().data(using: .utf8) else { return [] }
        return (try? JSONDecoder().decode([BetaPromptPerfSample].self, from: data)) ?? []
    }

    static func clearPerf() {
        AppGraphClient.shared.clearPromptPerfTrace()
    }

    /// 导出 Legacy/V2 双侧性能样本（微秒原始值）到 Beta Documents；返回文件名。
    static func exportPerfToDocuments() -> String? {
        let samples = loadPerf()
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        guard let data = try? encoder.encode(samples) else { return nil }
        guard let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first else { return nil }
        let name = "prompt-perf-samples-\(samples.count).json"
        do {
            try data.write(to: docs.appendingPathComponent(name), options: .atomic)
            return name
        } catch {
            return nil
        }
    }

    private static func decode(_ json: String) -> [BetaPromptReportDiagnostic] {
        guard let data = json.data(using: .utf8) else { return [] }
        return (try? JSONDecoder().decode([BetaPromptReportDiagnostic].self, from: data)) ?? []
    }
}
