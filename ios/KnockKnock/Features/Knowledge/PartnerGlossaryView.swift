import SwiftUI

enum KnowledgeSection: String, CaseIterable {
    case index = "词条索引", recall = "召回测试", roles = "关联角色"
}

struct KnowledgeSectionPicker: View {
    @Binding var selection: KnowledgeSection
    var body: some View {
        Picker("知识库详情", selection: $selection) {
            ForEach(KnowledgeSection.allCases, id: \.self) { tab in Text(tab.rawValue).tag(tab) }
        }
        .pickerStyle(.segmented)
        .knockListRow()
    }
}

struct PartnerGlossaryView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss
    @State private var operators: [KnowledgeOperatorItem] = []
    @State private var enabled = Set<String>()
    @State private var pending: KnowledgeOperatorItem?
    @State private var errorText: String?
    @State private var loaded = false
    @State private var filter = ""

    private enum Category: String, CaseIterable {
        case all = "全部", kiss = "接吻方式", position = "体位与姿势", interaction = "角色互动", touch = "亲密接触"
        var prefix: String {
            switch self {
            case .all: ""
            case .kiss: "K"
            case .position: "P"
            case .interaction: "B"
            case .touch: "A"
            }
        }
    }
    @State private var terms: [PartnerTerm] = []
    @State private var tab = KnowledgeSection.index
    @State private var category = Category.all
    @State private var search = ""
    @State private var question = ""
    @State private var hits: [String]?

    private var matches: [PartnerTerm] {
        let term = search.trimmingCharacters(in: .whitespacesAndNewlines)
        return terms.filter { $0.id.hasPrefix(category.prefix) && $0.matches(term) }
    }

    private var overview: some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                HStack {
                    KnockGroupTitle(title: "成年伴侣亲密活动", systemImage: "books.vertical.fill")
                    Spacer()
                    KnockBadge(text: "内置", variant: .neutral)
                }
                KnockText("\(terms.count) 项已索引 · \(terms.reduce(0) { $0 + $1.aliases.count }) 个别名 · 已关联 \(enabled.count) 位",
                          role: .caption, color: KnockTokens.textSecondary)
                KnockText("仅用于成年角色私聊。索引随应用更新，无需手动重建。",
                          role: .caption, color: KnockTokens.textSecondary)
            }
        }
    }

    @ViewBuilder private var indexRows: some View {
        let rows = matches
        HStack {
            TextField("搜索名称、别名或正文", text: $search)
                .textFieldStyle(.plain)
                .autocorrectionDisabled()
            if !search.isEmpty {
                Button { search = "" } label: { Image(systemName: "xmark.circle.fill") }
                    .accessibilityLabel("清空搜索")
                    .buttonStyle(.plain)
            }
            Menu {
                Picker("分类", selection: $category) {
                    ForEach(Category.allCases, id: \.self) { value in
                        Text(value.rawValue).tag(value)
                    }
                }
            } label: {
                Label(category.rawValue, systemImage: "line.3.horizontal.decrease")
                    .font(.subheadline)
            }
        }
        .foregroundStyle(KnockTokens.textPrimary)
        .frame(minHeight: 44)
        .knockListRow()
        KnockGroupTitle(title: "\(category.rawValue) · \(rows.count) 项").knockListRow()
        if rows.isEmpty {
            KnockText("没有匹配词条，试试其他名称或分类。", role: .caption, color: KnockTokens.textSecondary)
                .knockListRow()
        }
        ForEach(rows) { item in
            KnockCapsuleCard(padding: KnockTokens.spacingS) {
                DisclosureGroup {
                    detail(item)
                } label: {
                    HStack {
                        Text(item.id).font(.caption.monospacedDigit()).foregroundStyle(KnockTokens.textSecondary)
                        KnockText(item.name, role: .captionStrong)
                    }.frame(minHeight: 36)
                }
                .tint(KnockTokens.textPrimary)
            }.knockListRow()
        }
    }

    private func detail(_ item: PartnerTerm) -> some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            KnockText("别名 · " + item.aliases.joined(separator: "、"), role: .caption, color: KnockTokens.textSecondary)
            KnockText(item.explanation, role: .body, lineSpacing: 3)
        }.frame(maxWidth: .infinity, alignment: .leading)
    }

    @ViewBuilder private var recallRows: some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                KnockGroupTitle(title: "本地召回测试", systemImage: "magnifyingglass")
                KnockText("按私聊单轮规则匹配，最多显示三项。不会发送给模型，也不会写入聊天记录。", role: .caption, color: KnockTokens.textSecondary)
                TextField("输入一句话或一个别名", text: $question, axis: .vertical)
                    .foregroundStyle(KnockTokens.textPrimary)
                    .lineLimit(1...4)
                    .onChange(of: question) { _, _ in hits = nil }
                Button("测试召回") { hits = environment.bridge.previewPartnerRecall(question) }
                    .buttonStyle(KnockPrimaryButtonStyle(fullWidth: false, height: 36))
                    .disabled(question.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }.knockListRow()
        if let hits {
            if hits.isEmpty {
                KnockText("未召回词条。部分多义词需要补充具体语境。", role: .caption, color: KnockTokens.textSecondary)
                    .knockListRow()
            }
            ForEach(hits, id: \.self) { id in
                if let item = terms.first(where: { $0.id == id }) {
                    KnockPanel {
                        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                            KnockGroupTitle(title: "\(id) · \(item.name)")
                            detail(item)
                        }
                    }.knockListRow()
                }
            }
        }
    }

    @ViewBuilder private var roleRows: some View {
        if let errorText {
            KnockErrorPanel(title: "无法加载角色", message: errorText, retryTitle: nil).knockListRow()
        } else if !loaded {
            KnockLoadingPanel("读取角色…").knockListRow()
        } else {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                KnockText("默认关闭。仅在已选成年角色的私聊中匹配，命中的释义会随消息发送给聊天模型。再次点选可关闭。", role: .caption, color: KnockTokens.textSecondary)
                TextField("查找角色", text: $filter)
                    .textFieldStyle(.plain)
                    .foregroundStyle(KnockTokens.textPrimary)
                    .padding(.vertical, KnockTokens.spacingS)
            }.knockListRow()
            ForEach(operators.filter { filter.isEmpty || $0.name.localizedCaseInsensitiveContains(filter) }) { item in
                choice(item).knockListRow()
            }
        }
    }

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)
            VStack(spacing: 0) {
                KnockHeader(title: "成年伴侣亲密活动", showsBack: true, onBack: { dismiss() })
                List {
                    if terms.isEmpty {
                        if let errorText {
                            KnockErrorPanel(title: "读取失败", message: errorText, retryTitle: nil).knockListRow()
                        } else {
                            KnockLoadingPanel("读取内置词条…").knockListRow()
                        }
                    } else {
                        overview.knockListRow()
                        KnowledgeSectionPicker(selection: $tab)
                        switch tab {
                        case .index: indexRows
                        case .recall: recallRows
                        case .roles: roleRows
                        }
                    }
                }
                .scrollDismissesKeyboard(.interactively)
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
            }
        }
        .knockHiddenNavigationBar()
        .task {
            terms = environment.bridge.partnerTerms()
            guard !terms.isEmpty else { errorText = "未能读取内置词条。"; return }
            switch await environment.bridge.loadKnowledgeOperators() {
            case .success(let items):
                operators = items
                enabled = Set(items.filter { environment.bridge.partnerEnabled($0.id) }.map(\.id))
                loaded = true
            case .failure(let error):
                errorText = error.message
            }
        }
        .knockConfirmDialog(
            isPresented: Binding(get: { pending != nil }, set: { if !$0 { pending = nil } }),
            title: "仅限成年人的私聊",
            message: "请确认你与「\(pending?.name ?? "")」均已年满 18 岁，且仅在成年情境中使用。",
            confirmTitle: "确认并开启"
        ) {
            if let item = pending {
                environment.bridge.setPartnerEnabled(item.id, enabled: true)
                enabled.insert(item.id)
            }
        }
    }

    private func choice(_ item: KnowledgeOperatorItem) -> some View {
        let selected = enabled.contains(item.id)
        return Button {
            if selected {
                environment.bridge.setPartnerEnabled(item.id, enabled: false)
                enabled.remove(item.id)
            } else {
                pending = item
            }
        } label: {
            HStack {
                KnockText(item.name, role: .body)
                Spacer()
                Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                    .foregroundStyle(selected ? KnockTokens.electric : KnockTokens.textSecondary)
            }
            .frame(minHeight: 46)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityValue(selected ? "已开启" : "已关闭")
    }
}
