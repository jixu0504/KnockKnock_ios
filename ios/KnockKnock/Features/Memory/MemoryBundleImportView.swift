//
//  MemoryBundleImportView.swift
//  Reviewed JSON memory bundle importer.
//
//  The importer is deliberately local and narrow: it accepts the reviewed
//  knockknock-memory-import-bundle format, resolves the declared operator, and
//  writes each item through MemoryBridge's idempotent bundle entry point.
//

import SwiftUI
import UniformTypeIdentifiers

private struct MemoryBundleTarget: Codable {
    let ownerType: String?
    let ownerId: String?
    let operatorName: String?
    let privacy: String?

    func needsManualSelection(id: String, name: String) -> Bool {
        let declaredID = ownerId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let declaredName = operatorName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return declaredID != id || (!declaredName.isEmpty && declaredName != name)
    }
}

private struct MemoryBundleItem: Codable, Identifiable {
    let sourceId: String
    let level: String
    let memoryType: String
    let importance: Int
    let confidence: Double
    let recommendedExpiryDays: Int?
    let content: String
    let evidenceMessageIds: [Int]?

    var id: String { sourceId }
}

private struct MemoryBundleImpression: Codable, Identifiable {
    let sourceId: String
    let layer: String
    let subject: String
    let predicate: String
    let value: String
    let polarity: String
    let confidence: Double
    let evidenceMessageIds: [Int]?
    let memorySourceIds: [String]?

    var id: String { sourceId }
}

private struct MemoryBundleDocument: Codable {
    let format: String
    let formatVersion: Int
    let bundleId: String
    let target: MemoryBundleTarget
    let memories: [MemoryBundleItem]
    let impressions: [MemoryBundleImpression]

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        format = try container.decode(String.self, forKey: .format)
        formatVersion = try container.decode(Int.self, forKey: .formatVersion)
        bundleId = try container.decode(String.self, forKey: .bundleId)
        target = try container.decode(MemoryBundleTarget.self, forKey: .target)
        memories = try container.decodeIfPresent([MemoryBundleItem].self, forKey: .memories) ?? []
        impressions = try container.decodeIfPresent([MemoryBundleImpression].self, forKey: .impressions) ?? []
    }
}

struct MemoryBundleImportView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    @State private var showFileImporter = false
    @State private var isImporting = false
    @State private var pendingBundle: MemoryBundleDocument?
    @State private var targets: [SessionItem] = []
    @State private var selectedSessionId = ""
    @State private var pendingOwnerId = ""
    @State private var pendingOwnerName = ""
    @State private var status = "选择审核过的 JSON 记忆包"
    @State private var detail = ""
    @State private var errorText: String?
    @State private var importedCount = 0
    @State private var importedImpressionCount = 0
    @State private var skippedCount = 0
    @State private var failedCount = 0

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)
            VStack(spacing: 0) {
                HStack(spacing: KnockTokens.spacingS) {
                    Button("取消") { dismiss() }
                        .disabled(isImporting)
                        .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: 38))
                    KnockText("导入记忆包", role: .pageTitle, lineLimit: 1)
                    Spacer(minLength: 0)
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .frame(minHeight: KnockTokens.headerHeight)
                .background(KnockTokens.canvas)

                ScrollView {
                    VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                        KnockPanel {
                            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                                KnockText("本地 JSON 记忆包", role: .rowTitle)
                                KnockText("导入前会校验格式、角色和条目内容。重复导入会自动跳过，不会覆盖现有记忆。", role: .caption, color: KnockTokens.textSecondary, lineSpacing: 2)
                                Button(isImporting ? "正在导入…" : "选择 JSON 文件") {
                                    showFileImporter = true
                                }
                                .buttonStyle(KnockPrimaryButtonStyle(fullWidth: true))
                                .disabled(isImporting)
                            }
                        }

                        if let bundle = pendingBundle {
                            KnockPanel {
                                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                                    KnockText("导入预览", role: .rowTitle)
                                    KnockText("目标：\(pendingOwnerName)", role: .body)
                                    if bundle.target.needsManualSelection(id: pendingOwnerId, name: pendingOwnerName) {
                                        KnockText("记忆包的角色编号缺失，或角色信息与本机不完全一致。请核对目标角色并手动选择私聊。", role: .captionStrong, color: KnockTokens.electric)
                                        KnockText("本机角色编号 " + pendingOwnerId, role: .caption, color: KnockTokens.textSecondary)
                                    }
                                    targetPicker
                                    KnockText("记忆 \(bundle.memories.count) 条 · 印象 \(bundle.impressions.count) 条 · 短期 \(bundle.memories.filter { $0.level.uppercased() == "L1" }.count) · 日常 \(bundle.memories.filter { $0.level.uppercased() == "L2" }.count) · 长期 \(bundle.memories.filter { $0.level.uppercased() == "L3" }.count)", role: .captionStrong, color: KnockTokens.electric)
                                    ForEach(Array(bundle.memories.prefix(3))) { item in
                                        VStack(alignment: .leading, spacing: 2) {
                                            KnockText("\(item.level.uppercased()) · \(item.memoryType)", role: .captionStrong, color: KnockTokens.textSecondary)
                                            KnockText(item.content, role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
                                        }
                                    }
                                    HStack(spacing: KnockTokens.spacingS) {
                                        Button("取消") { pendingBundle = nil }
                                            .disabled(isImporting)
                                            .buttonStyle(KnockSecondaryButtonStyle(fullWidth: true))
                                        Button(isImporting ? "导入中…" : "确认导入") {
                                            Task { await performImport() }
                                        }
                                        .buttonStyle(KnockPrimaryButtonStyle(fullWidth: true))
                                        .disabled(isImporting || selectedSessionId.isEmpty)
                                    }
                                }
                            }
                        }

                        KnockPanel {
                            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                                KnockText(status, role: .rowTitle, lineLimit: 2)
                                if !detail.isEmpty {
                                    KnockText(detail, role: .caption, color: KnockTokens.textSecondary, lineSpacing: 2)
                                }
                                if importedCount + importedImpressionCount + skippedCount + failedCount > 0 {
                                    KnockText("新增记忆 \(importedCount) · 新增印象 \(importedImpressionCount) · 跳过 \(skippedCount) · 失败 \(failedCount)", role: .captionStrong, color: KnockTokens.electric)
                                }
                                if let errorText {
                                    KnockText(errorText, role: .caption, color: KnockTokens.dangerBright, lineSpacing: 2)
                                }
                            }
                        }

                        KnockPanel {
                            VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                                KnockText("层级说明", role: .captionStrong)
                                KnockText("L1 短期 · L2 日常 · L3 长期。L1/L2 按记忆包的建议天数过期，L3 保持长期有效。", role: .caption, color: KnockTokens.textSecondary, lineSpacing: 2)
                                KnockText("词法索引会随导入更新。需要语义索引时，可在“记忆维护”中手动修复。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
                                KnockText("印象的 memorySourceIds 会关联到本机导入的记忆；原始聊天消息 ID 不会映射为本机记录。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
                            }
                        }
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.vertical, KnockTokens.spacingM)
                }
            }
        }
        .interactiveDismissDisabled(isImporting)
        .knockHideSystemChrome()
        .fileImporter(isPresented: $showFileImporter, allowedContentTypes: [.json]) { result in
            switch result {
            case .success(let url):
                Task { await importFile(url) }
            case .failure(let error):
                errorText = "选择文件失败：\(error.localizedDescription)"
            }
        }
    }

    private var targetPicker: some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            KnockText(targets.count == 1 ? "目标私聊" : "选择要导入的私聊", role: .captionStrong)
            ForEach(targets) { target in
                Button {
                    selectedSessionId = target.id
                    errorText = nil
                    status = "记忆包校验通过"
                    detail = "确认后仅导入所选私聊。"
                } label: {
                    HStack(spacing: KnockTokens.spacingS) {
                        Image(systemName: selectedSessionId == target.id ? "checkmark.circle.fill" : "circle")
                            .foregroundStyle(selectedSessionId == target.id ? KnockTokens.electric : KnockTokens.textTertiary)
                        VStack(alignment: .leading, spacing: 2) {
                            KnockText("\(target.title) · \(target.modeText) · \(target.lastTimeText)", role: .captionStrong)
                            KnockText(target.lastMessage.isEmpty ? "尚无消息" : target.lastMessage,
                                      role: .caption, color: KnockTokens.textSecondary, lineLimit: 2)
                            if targets.count > 1 {
                                KnockText("会话尾号 \(target.id.suffix(8))", role: .caption, color: KnockTokens.textTertiary)
                            }
                        }
                        Spacer(minLength: 0)
                    }
                    .frame(minHeight: 44)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(selectedSessionId == target.id ? .isSelected : [])
                .disabled(isImporting)
            }
        }
    }

    private func importFile(_ url: URL) async {
        guard !isImporting else { return }
        isImporting = true
        defer { isImporting = false }
        pendingBundle = nil
        selectedSessionId = ""
        targets = []
        detail = ""
        errorText = nil
        importedCount = 0
        importedImpressionCount = 0
        skippedCount = 0
        failedCount = 0

        do {
            let data = try readScopedData(from: url)
            guard data.count <= 2 * 1024 * 1024 else { throw ImportError("记忆包文件不能超过 2 MB") }
            let bundle = try JSONDecoder().decode(MemoryBundleDocument.self, from: data)
            try validate(bundle)

            guard case .success(let roles) = await environment.bridge.loadRoles() else {
                throw ImportError("无法读取角色列表")
            }
            let targetId = resolveTargetId(bundle.target, roles: roles)
            guard !targetId.isEmpty else {
                throw ImportError("找不到记忆包指定的角色「\(bundle.target.operatorName ?? bundle.target.ownerId ?? "未知")」，已停止导入")
            }
            targets = try await environment.bridge.memoryBundleTargets(ownerId: targetId)
            guard !targets.isEmpty else { throw ImportError("请先为该角色创建一段私聊，再重新选择记忆包。") }
            pendingBundle = bundle
            pendingOwnerId = targetId
            pendingOwnerName = roles.first(where: { $0.id == targetId })?.name ?? targetId
            let manual = bundle.target.needsManualSelection(id: pendingOwnerId, name: pendingOwnerName)
            selectedSessionId = targets.count == 1 && !manual ? targets[0].id : ""
            status = "记忆包校验通过"
            detail = selectedSessionId.isEmpty ? "请先选择目标私聊，再确认导入。" : "确认后仅导入所选私聊。"
        } catch {
            status = "记忆包无法导入"
            errorText = error.localizedDescription
        }
    }

    private func performImport() async {
        guard !isImporting, let bundle = pendingBundle,
              targets.contains(where: { $0.id == selectedSessionId }) else { return }
        isImporting = true
        errorText = nil
        defer { isImporting = false }

        status = "正在导入「\(pendingOwnerName)」"
        detail = "共 \(bundle.memories.count) 条记忆、\(bundle.impressions.count) 条印象，重复导入会自动跳过。"
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let normalizedBundleId = bundle.bundleId.trimmingCharacters(in: .whitespacesAndNewlines)
        let batch: PreparedMemoryBundle
        do {
            batch = try await environment.bridge.prepareMemoryBundleImport(
                ownerId: pendingOwnerId, sessionId: selectedSessionId, bundleId: normalizedBundleId
            )
        } catch {
            status = "未导入记忆包"
            detail = "尚未写入任何条目。请检查所选私聊。"
            errorText = error.localizedDescription
            return
        }
        for item in bundle.memories {
            let result = await environment.bridge.importMemoryBundleItem(
                batch: batch,
                sourceId: item.sourceId.trimmingCharacters(in: .whitespacesAndNewlines),
                content: item.content,
                level: item.level,
                importance: item.importance,
                confidence: item.confidence,
                memoryType: item.memoryType,
                expiresAt: expiry(for: item, now: now)
            )
            switch result {
            case .success(let value):
                if value.inserted { importedCount += 1 } else { skippedCount += 1 }
            case .failure(let error):
                failedCount += 1
                errorText = error.message
            }
        }

        for item in bundle.impressions {
            let result = await environment.bridge.importMemoryBundleImpression(
                batch: batch,
                sourceId: item.sourceId.trimmingCharacters(in: .whitespacesAndNewlines),
                layer: item.layer,
                subject: item.subject.trimmingCharacters(in: .whitespacesAndNewlines),
                predicate: item.predicate.trimmingCharacters(in: .whitespacesAndNewlines),
                value: item.value,
                polarity: item.polarity,
                confidence: item.confidence,
                memorySourceIds: (item.memorySourceIds ?? []).map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            )
            switch result {
            case .success(let value):
                if value.inserted { importedImpressionCount += 1 } else { skippedCount += 1 }
            case .failure(let error):
                failedCount += 1
                errorText = error.message
            }
        }

        let added = importedCount + importedImpressionCount
        if failedCount > 0 {
            status = added == 0 ? "未新增条目，导入遇到错误" : "部分条目未导入"
        } else {
            status = added == 0 ? "没有新增条目" : "记忆包导入完成"
        }
        detail = failedCount == 0
            ? "仅为所选私聊处理记忆和印象，已存在的条目不会覆盖。"
            : "已成功写入的条目会在重试时自动跳过。请先检查错误，再重新选择同一记忆包。"
        pendingBundle = nil
        NotificationCenter.default.post(name: .memoryStoreDidChange, object: nil)
    }

    private func readScopedData(from url: URL) throws -> Data {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let fileSize = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard fileSize <= 2 * 1024 * 1024 else { throw ImportError("记忆包文件不能超过 2 MB") }
        return try Data(contentsOf: url)
    }

    private func validate(_ bundle: MemoryBundleDocument) throws {
        guard bundle.format == "knockknock-memory-import-bundle" || bundle.format == "knockknock-memory-impression-bundle" else {
            throw ImportError("不是敲敲记忆包格式")
        }
        guard (1...2).contains(bundle.formatVersion) else {
            throw ImportError("记忆包版本不受支持：v\(bundle.formatVersion)")
        }
        let normalizedBundleId = bundle.bundleId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidStableId(normalizedBundleId) else {
            throw ImportError("记忆包 bundleId 为空或过长")
        }
        guard !containsControlCharacters(normalizedBundleId) else { throw ImportError("记忆包 bundleId 含有控制字符") }
        guard bundle.target.ownerType?.lowercased() == "operator" else {
            throw ImportError("记忆包必须属于单个角色（ownerType=operator）")
        }
        guard !bundle.memories.isEmpty || !bundle.impressions.isEmpty else { throw ImportError("记忆包没有可导入的条目") }
        guard bundle.memories.count <= 500, bundle.impressions.count <= 200 else { throw ImportError("单个记忆包最多 500 条记忆、200 条印象") }
        var seen = Set<String>()
        for item in bundle.memories {
            let normalizedSourceId = item.sourceId.trimmingCharacters(in: .whitespacesAndNewlines)
            guard isValidStableId(normalizedSourceId), !containsControlCharacters(normalizedSourceId) else {
                throw ImportError("记忆条目 sourceId 为空、过长或含控制字符")
            }
            guard seen.insert(normalizedSourceId).inserted else { throw ImportError("记忆包内有重复 sourceId：\(normalizedSourceId)") }
            guard ["L1", "L2", "L3"].contains(item.level.uppercased()) else { throw ImportError("无效记忆层级：\(item.level)") }
            guard (0...100).contains(item.importance), (0.0...1.0).contains(item.confidence) else {
                throw ImportError("记忆重要度或置信度超出范围")
            }
            if let expiryDays = item.recommendedExpiryDays,
               expiryDays != -1 && !(1...3650).contains(expiryDays) {
                throw ImportError("记忆有效期超出允许范围")
            }
            if item.recommendedExpiryDays == -1 && item.level.uppercased() != "L3" {
                throw ImportError("只有长期记忆可以设置为永久有效")
            }
            guard !item.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, item.content.utf16.count <= 500 else {
                throw ImportError("记忆内容不能为空且不得超过 500 字")
            }
        }
        var seenImpressions = Set<String>()
        let memorySourceIds = Set(bundle.memories.map { $0.sourceId.trimmingCharacters(in: .whitespacesAndNewlines) })
        for item in bundle.impressions {
            let sourceId = item.sourceId.trimmingCharacters(in: .whitespacesAndNewlines)
            guard isValidStableId(sourceId), !containsControlCharacters(sourceId), seenImpressions.insert(sourceId).inserted else {
                throw ImportError("印象条目 sourceId 为空、过长、含控制字符或重复")
            }
            guard ["long_term", "ongoing", "interaction"].contains(item.layer.lowercased()) else {
                throw ImportError("无效印象层级：\(item.layer)")
            }
            guard !item.value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, item.value.utf16.count <= 500 else {
                throw ImportError("印象内容不能为空且不得超过 500 字")
            }
            guard isValidLabel(item.subject), isValidLabel(item.predicate) else {
                throw ImportError("印象 subject 和 predicate 必须非空、不得超过 160 字且不能含控制字符")
            }
            guard (0.0...1.0).contains(item.confidence) else {
                throw ImportError("印象置信度超出范围")
            }
            let references = (item.memorySourceIds ?? []).map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            guard !references.isEmpty, references.count <= 500,
                  references.allSatisfy({ isValidStableId($0) && !containsControlCharacters($0) }),
                  Set(references).count == references.count,
                  references.allSatisfy({ memorySourceIds.contains($0) }) else {
                throw ImportError("印象必须引用本记忆包内唯一、有效的记忆 sourceId，才能绑定到所选私聊")
            }
            if let messageIds = item.evidenceMessageIds {
                guard messageIds.count <= 2_000, messageIds.allSatisfy({ $0 > 0 }), Set(messageIds).count == messageIds.count else {
                    throw ImportError("印象 evidenceMessageIds 必须为唯一的正整数")
                }
            }
        }
    }

    private func isValidStableId(_ value: String) -> Bool {
        !value.isEmpty && value.utf16.count <= 160
    }

    private func isValidLabel(_ value: String) -> Bool {
        let normalized = value.trimmingCharacters(in: .whitespacesAndNewlines)
        return !normalized.isEmpty && normalized.utf16.count <= 160 && !containsControlCharacters(normalized)
    }

    private func containsControlCharacters(_ value: String) -> Bool {
        value.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) }
    }

    private func resolveTargetId(_ target: MemoryBundleTarget, roles: [RoleItem]) -> String {
        if let ownerId = target.ownerId?.trimmingCharacters(in: .whitespacesAndNewlines),
           let exact = roles.first(where: { $0.id == ownerId }) { return exact.id }
        if let name = target.operatorName?.trimmingCharacters(in: .whitespacesAndNewlines),
           !name.isEmpty {
            let matches = roles.filter { $0.name == name }
            if matches.count == 1 { return matches[0].id }
        }
        return ""
    }

    private func expiry(for item: MemoryBundleItem, now: Int64) -> Int64 {
        if item.level.uppercased() == "L3" { return Int64.max }
        let days = max(1, item.recommendedExpiryDays ?? (item.level.uppercased() == "L1" ? 14 : 90))
        return now + Int64(days) * 86_400_000
    }

    private struct ImportError: LocalizedError {
        let message: String
        init(_ message: String) { self.message = message }
        var errorDescription: String? { message }
    }
}
