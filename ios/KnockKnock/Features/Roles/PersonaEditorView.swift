import SwiftUI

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

    private let labels = [
        "warmth": "温柔", "reserve": "戒备", "initiative": "主动性",
        "assertiveness": "坚持立场", "sociability": "社交意愿", "expressiveness": "情绪外露",
        "independence": "独立", "coldness": "冷淡", "tsundere": "傲娇", "liveliness": "活泼",
        "reticence": "寡言", "rationality": "理性", "impulsiveness": "冲动", "clinginess": "黏人",
        "timidity": "胆小", "conscientiousness": "认真", "cheerfulness": "开朗",
        "pessimism": "悲观", "cunning": "狡黠", "frankness": "直率"
    ]
    private var dirty: Bool { original.map { $0.fields != fields } ?? false }
    private var actionTitle: String {
        guard let restore else { return "保存为新版本并启用" }
        return restore == 0 ? "恢复原人设" : "启用版本 \(restore)"
    }

    var body: some View {
        NavigationStack {
            Form {
                if let original {
                    Section {
                        Label(name, systemImage: "person.text.rectangle").font(.headline)
                        Text(original.active == 0 ? "使用原人设 · 以下为待确认草稿" : "当前使用版本 \(original.active)")
                            .font(.subheadline).foregroundStyle(.secondary)
                    }
                    if let review {
                        comparison(original, review)
                    } else {
                        editor
                        history(original)
                    }
                } else {
                    Button("重新读取") { load() }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .tint(KnockTokens.textPrimary)
            .navigationTitle(review == nil ? "人格档案" : "确认变更")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(review == nil ? "关闭" : "返回") {
                        if review != nil { review = nil; restore = nil }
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
                        Text(trait.level, format: .percent.precision(.fractionLength(0))).monospacedDigit()
                    }
                    Slider(value: $trait.level, in: 0...1, step: 0.05)
                        .accessibilityLabel(labels[trait.id] ?? trait.id)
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
        } header: { Text("性格倾向") } footer: {
            Text("首次草稿在本机从私聊人设提取，可能理解有误。请核对后再启用。左滑可移除条目。")
        }
        Section("价值观与原则") {
            ForEach(fields.principles.indices, id: \.self) { i in
                VStack {
                    TextField("重视什么？", text: $fields.principles[i].value, axis: .vertical)
                    TextField("补充说明", text: $fields.principles[i].note, axis: .vertical)
                    Stepper("优先级 \(fields.principles[i].priority) · 1 最高", value: $fields.principles[i].priority, in: 1...100)
                }
            }.onDelete { fields.principles.remove(atOffsets: $0) }
            Button("添加原则", systemImage: "plus") {
                fields.principles.append(.init(value: "", priority: 1, note: ""))
            }
        }
        Section("原作事实与底线") {
            ForEach(fields.canon.indices, id: \.self) { i in
                TextField("需要始终遵守的设定", text: $fields.canon[i], axis: .vertical)
            }.onDelete { fields.canon.remove(atOffsets: $0) }
            Button("添加设定", systemImage: "plus") { fields.canon.append("") }
        }
    }

    @ViewBuilder private func history(_ sheet: PersonaSheet) -> some View {
        Section {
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
        } header: { Text("历史版本") } footer: {
            Text(dirty ? "请先保存或放弃草稿，再切换版本。" : "启用过的版本保存在本机。切换版本不重置角色状态。")
        }
    }

    @ViewBuilder private func comparison(_ current: PersonaSheet, _ next: PersonaSheet) -> some View {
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

    private func apply() {
        let result = request(restore == nil ? "save" : "activate", target: restore ?? 0, input: encoded())
        guard result == "ok" else { report(result); return }
        load()
    }
}
