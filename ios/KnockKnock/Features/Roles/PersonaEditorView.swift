import SwiftUI
import UniformTypeIdentifiers

private struct PersonaFields: Codable, Equatable {
    struct Trait: Codable, Equatable {
        var id: String
        var level: Double
        var note: String
    }
    struct Principle: Codable, Equatable {
        var value: String
        var priority: Int
        var note: String
    }
    var traits: [Trait] = []
    var principles: [Principle] = []
    var canon: [String] = []
}

private struct PersonaSheet: Decodable {
    struct Edition: Decodable {
        let number: Int64
        let created: Int64
    }
    let revision: String
    let active: Int64
    let versions: [Edition]
    let fields: PersonaFields
    let preview: String
    let clipped: Bool
    let builtin: PersonaFields?
    let activeBuiltin: Bool
}

struct PersonaEditorView: View {
    let characterID: String
    let name: String
    @Environment(\.dismiss) private var dismiss
    @State private var original: PersonaSheet?
    @State private var fields = PersonaFields()
    @State private var review: PersonaSheet?
    @State private var restore: Int64?
    @State private var message = ""
    @State private var discard = false
    @State private var confirm = false
    @State private var stale = false
    @State private var choosingFile = false
    @State private var importedProfile: String?
    @State private var showHistory = false
    private let strengths = ["很少表现", "偶尔表现", "视情况而定", "经常表现", "非常明显"]

    private let labels = [
        "perceptiveness": "敏锐", "warmth": "温柔", "reserve": "戒备", "initiative": "主动性",
        "assertiveness": "坚持立场", "sociability": "社交意愿", "expressiveness": "情绪外露",
        "independence": "独立", "coldness": "冷淡", "tsundere": "傲娇", "liveliness": "活泼",
        "reticence": "寡言", "rationality": "理性", "impulsiveness": "冲动", "clinginess": "黏人",
        "timidity": "胆小", "conscientiousness": "认真", "cheerfulness": "开朗",
        "pessimism": "悲观", "cunning": "狡黠", "frankness": "直率", "curiosity": "好奇心",
        "energy_resilience": "精力耐受", "social_resilience": "社交耐受"
    ]
    private func principleImportance(_ priority: Int) -> String {
        switch priority {
        case 1: "最重要"
        case 2: "重要"
        default: "一般"
        }
    }

    private func status(_ sheet: PersonaSheet) -> String {
        if sheet.active == 0 {
            return sheet.builtin == nil ? "使用原人设 · 以下为待确认草稿" : "使用原人设 · 下方内置档案尚未启用"
        }
        let source = sheet.activeBuiltin ? "内置档案" : "自定义档案"
        return "\(source) · 当前版本 \(sheet.active)"
    }

    private var dirty: Bool { original.map { $0.fields != fields } ?? false }
    private var actionTitle: String {
        if importedProfile != nil { return "导入并启用" }
        guard let restore else { return "保存为新版本并启用" }
        return restore == 0 ? "恢复原人设" : "启用版本 \(restore)"
    }

    var body: some View {
        NavigationStack {
            Form {
                if let original {
                    Section {
                        KnockGroupTitle(title: name, systemImage: "person.text.rectangle")
                        Text(status(original))
                            .font(.subheadline).foregroundStyle(.secondary)
                        if review == nil {
                            Text("\(fields.traits.count) 项性格 · \(fields.principles.count) 项原则 · \(fields.canon.count) 项设定")
                                .font(.caption).foregroundStyle(.secondary)
                            if let builtin = original.builtin, builtin != original.fields {
                                if dirty {
                                    Button("撤销本次调整", systemImage: "arrow.uturn.backward") { fields = original.fields }
                                } else {
                                    Button("载入内置参数到草稿", systemImage: "person.text.rectangle") { fields = builtin }
                                }
                            }
                            Button("从文件导入人格档案", systemImage: "square.and.arrow.down") { choosingFile = true }
                                .disabled(dirty)
                        }
                    }.listRowBackground(KnockTokens.panel)
                    if let review {
                        comparison(original, review)
                    } else {
                        editor
                        Section {
                            history(original)
                        } footer: {
                            Text(dirty ? "预览并保存当前修改后，即可导入文件或切换版本。" : "选择旧版本可以先预览，再决定是否启用。")
                        }
                    }
                } else {
                    Button("重新读取") { load() }
                }
            }
            .scrollContentBackground(.hidden)
            .background(KnockTokens.canvas)
            .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.json], onCompletion: importProfile)
            .scrollDismissesKeyboard(.interactively)
            .tint(KnockTokens.textPrimary)
            .navigationTitle(review == nil ? "人格档案" : "确认变更")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(review == nil ? "关闭" : "返回") {
                        if review != nil { review = nil; restore = nil; importedProfile = nil }
                        else if dirty { discard = true }
                        else { dismiss() }
                    }
                }
            }
            .safeAreaInset(edge: .bottom) {
                if original != nil {
                    Button(review == nil ? "预览变更" : actionTitle) {
                        if review == nil { preview() } else { confirm = true }
                    }
                    .font(.headline).frame(maxWidth: .infinity).padding()
                    .background(KnockTokens.electric, in: Capsule())
                    .foregroundStyle(KnockTokens.onElectric).padding(.horizontal)
                }
            }
            .confirmationDialog(actionTitle, isPresented: $confirm, titleVisibility: .visible) {
                Button(actionTitle) { apply() }
            } message: {
                Text("只切换这位角色的人格档案。历史版本、原人设、聊天和当前情绪都会保留。")
            }
            .confirmationDialog("放弃未保存的修改？", isPresented: $discard, titleVisibility: .visible) {
                Button("放弃修改", role: .destructive) { dismiss() }
            }
            .alert("人格档案", isPresented: Binding(get: { !message.isEmpty }, set: { if !$0 { message = "" } })) {
                if stale { Button("放弃草稿并重新读取", role: .destructive) { load() } }
                Button("知道了", role: .cancel) {}
            } message: { Text(message) }
        }
        .interactiveDismissDisabled(dirty)
        .onAppear { if original == nil { load() } }
    }

    @ViewBuilder private var editor: some View {
        Section {
            ForEach($fields.traits, id: \.id) { $trait in
                VStack(alignment: .leading) {
                    HStack {
                        Text(labels[trait.id] ?? trait.id)
                        Spacer()
                        Menu(strengths[Int((trait.level * 4).rounded())]) {
                            ForEach(strengths.indices, id: \.self) { index in
                                Button(strengths[index]) { trait.level = Double(index) / 4 }
                            }
                        }.accessibilityLabel("\(labels[trait.id] ?? trait.id)强度")
                    }
                    TextField("例如，意见不同时会怎么做？", text: $trait.note, axis: .vertical)
                }
            }.onDelete { fields.traits.remove(atOffsets: $0) }
            Menu("添加性格倾向", systemImage: "plus") {
                ForEach(labels.keys.sorted(), id: \.self) { key in
                    if !fields.traits.contains(where: { $0.id == key }) {
                        Button(labels[key] ?? key) { fields.traits.append(.init(id: key, level: 0.5, note: "")) }
                    }
                }
            }
        } header: { KnockGroupTitle(title: "性格倾向", systemImage: "person.text.rectangle") } footer: {
            if original?.active == 0 && original?.builtin == nil {
                Text("此角色暂无内置档案。草稿从原人设提取，请核对后再启用。")
            } else {
                Text("点击强度可调整倾向，点文字可修改表现。左滑可移除条目。保存后会生成新版本。")
            }
        }.listRowBackground(KnockTokens.panel)
        Section {
            ForEach(fields.principles.indices, id: \.self) { i in
                VStack {
                    TextField("重视什么？", text: $fields.principles[i].value, axis: .vertical)
                    TextField("补充说明", text: $fields.principles[i].note, axis: .vertical)
                    Menu(principleImportance(fields.principles[i].priority)) {
                        Button("最重要") { fields.principles[i].priority = 1 }
                        Button("重要") { fields.principles[i].priority = 2 }
                        Button("一般") { fields.principles[i].priority = 3 }
                    }
                    .frame(maxWidth: .infinity, alignment: .trailing)
                }
            }.onDelete { fields.principles.remove(atOffsets: $0) }
            Button("添加原则", systemImage: "plus") {
                fields.principles.append(.init(value: "", priority: 2, note: ""))
            }
        } header: { KnockGroupTitle(title: "价值观与原则", systemImage: "heart.text.square") }.listRowBackground(KnockTokens.panel)
        Section {
            ForEach(fields.canon.indices, id: \.self) { i in
                TextField("需要始终遵守的设定", text: $fields.canon[i], axis: .vertical)
            }.onDelete { fields.canon.remove(atOffsets: $0) }
            Button("添加设定", systemImage: "plus") { fields.canon.append("") }
        } header: { KnockGroupTitle(title: "原作事实与底线", systemImage: "book.closed") }.listRowBackground(KnockTokens.panel)
    }

    @ViewBuilder private func history(_ sheet: PersonaSheet) -> some View {
        DisclosureGroup("历史版本", isExpanded: $showHistory) {
            ForEach(sheet.versions, id: \.number) { item in
                Button {
                    restore = item.number
                    review = read("history", target: item.number)
                } label: {
                    HStack {
                        Text("版本 \(item.number)")
                        Spacer()
                        Text(Date(timeIntervalSince1970: Double(item.created) / 1000), format: .dateTime.year().month().day().hour().minute())
                            .font(.caption)
                        if item.number == sheet.active { Image(systemName: "checkmark") }
                    }
                }.disabled(dirty || item.number == sheet.active)
            }
            if sheet.active != 0 {
                Button("恢复原人设") { restore = 0; review = sheet }.disabled(dirty)
            }
            if sheet.versions.isEmpty { Text("还没有保存的版本").foregroundStyle(.secondary) }
        }
    }

    @ViewBuilder private func comparison(_ current: PersonaSheet, _ next: PersonaSheet) -> some View {
        if importedProfile != nil {
            Section("将导入至 \(name)") {
                Text("\(next.fields.traits.count) 项性格 · \(next.fields.principles.count) 项原则 · \(next.fields.canon.count) 项设定")
                Text("确认后会创建并启用新版本。请核对文件与角色是否对应。")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }
        Section("当前 · 私聊人格片段") {
            Text(current.active == 0 ? "仅使用原人设" : current.preview)
        }
        Section("变更后") {
            Text(restore == 0 ? "停用结构化人格，继续使用原人设。" : next.preview)
            if restore != 0 && next.clipped { Text("部分内容超过片段预算，预览已截短。").foregroundStyle(.orange) }
            Text("这里展示 V2 私聊的人格片段。实际回复还会受到情绪、上下文与总长度限制的影响。")
                .font(.footnote).foregroundStyle(.secondary)
        }
    }

    private func request(_ action: String, target: Int64 = 0, input: String = "") -> String {
        AppGraphClient.shared.editPersona(characterID, action: action, revision: original?.revision ?? "", target: target, input: input)
    }

    private func report(_ code: String) {
        stale = code == "stale"
        message = switch code {
        case "stale": "角色资料已有更新。请重新读取后编辑。"
        case "empty": "请至少添加一项性格、原则或设定。"
        case "unchanged": "与当前版本相同，无需重复保存。"
        case "invalidImport": "请选择格式正确的人格档案 JSON。草案目录和普通人设文档无法导入。"
        case "invalid": "请检查空白条目、重复原则或过长的内容。"
        case "missing": "找不到角色或版本。"
        default: "操作未完成，请稍后重试。"
        }
    }

    private func read(_ action: String, target: Int64 = 0, input: String = "") -> PersonaSheet? {
        let result = request(action, target: target, input: input)
        guard let sheet = try? JSONDecoder().decode(PersonaSheet.self, from: Data(result.utf8)) else {
            report(result)
            return nil
        }
        return sheet
    }

    private func load() {
        guard let sheet = read("load") else { return }
        original = sheet
        fields = sheet.fields
        review = nil
        restore = nil
        importedProfile = nil
        stale = false
    }

    private func encoded() -> String {
        guard let data = try? JSONEncoder().encode(fields) else { return "" }
        return String(decoding: data, as: UTF8.self)
    }

    private func preview() {
        restore = nil
        review = read("preview", input: encoded())
    }

    private func importProfile(_ result: Result<URL, Error>) {
        do {
            let url = try result.get()
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let handle = try FileHandle(forReadingFrom: url)
            defer { try? handle.close() }
            let limit = 4 * 64 * 1024
            let data = try handle.read(upToCount: limit + 1) ?? Data()
            guard data.count <= limit, let input = String(data: data, encoding: .utf8) else {
                report("invalidImport")
                return
            }
            guard let next = read("previewImport", input: input) else { return }
            restore = nil
            importedProfile = input
            review = next
        } catch {
            report("invalidImport")
        }
    }

    private func apply() {
        let action = importedProfile != nil ? "saveImport" : (restore == nil ? "save" : "activate")
        let result = request(action, target: restore ?? 0, input: importedProfile ?? encoded())
        guard result == "ok" else { report(result); return }
        load()
    }
}
