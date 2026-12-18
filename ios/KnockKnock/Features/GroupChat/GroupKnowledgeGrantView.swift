import SwiftUI

struct GroupKnowledgeGrantView: View {
    let sessionId: String
    @Environment(\.dismiss) private var dismiss
    @State private var books: [KnowledgeBookItem] = []
    @State private var selected: Set<String> = []
    @State private var loaded = false
    @State private var saving = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            List {
                if let error { Text(error).foregroundStyle(.red) }
                if !loaded {
                    Button("读取知识库") { Task { await load() } }
                } else if books.isEmpty {
                    Text("请先在知识库中添加并索引资料。")
                } else {
                    Section {
                        ForEach(books) { book in
                            Toggle(book.name, isOn: Binding(
                                get: { selected.contains(book.id) },
                                set: { enabled in
                                    if enabled { selected.insert(book.id) } else { selected.remove(book.id) }
                                }
                            ))
                            .disabled(saving || (!selected.contains(book.id) && selected.count >= 12))
                        }
                    } footer: {
                        Text("最多授权 12 本。选中的资料可在本群相关对话中发给聊天模型。")
                    }
                }
            }
            .navigationTitle("群知识库授权")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("保存") { Task { await save() } }.disabled(!loaded || saving)
                }
            }
            .task { await load() }
        }
    }

    @MainActor private func load() async {
        let bridge = AppGraphClient.shared
        let library = await bridge.loadKnowledgeBases()
        let grants = await bridge.loadGroupKnowledge(sessionId: sessionId)
        switch (library, grants) {
        case (.success(let books), .success(let ids)):
            self.books = books
            selected = Set(ids).intersection(books.map(\.id))
            loaded = true
            error = nil
        case (.failure(let failure), _), (_, .failure(let failure)):
            error = failure.message
        }
    }

    @MainActor private func save() async {
        saving = true
        defer { saving = false }
        error = await AppGraphClient.shared.saveGroupKnowledge(sessionId: sessionId, bookIds: selected.sorted())
        if error == nil { dismiss() }
    }
}
