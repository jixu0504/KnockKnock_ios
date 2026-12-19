import SwiftUI

struct PartnerGlossaryView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss
    @State private var operators: [KnowledgeOperatorItem] = []
    @State private var enabled = Set<String>()
    @State private var pending: KnowledgeOperatorItem?
    @State private var errorText: String?
    @State private var count = 0
    @State private var loaded = false
    @State private var filter = ""

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)
            VStack(spacing: 0) {
                KnockHeader(title: "成年伴侣亲密活动", showsBack: true, onBack: { dismiss() })
                List {
                    if let errorText {
                        KnockErrorPanel(title: "暂时无法使用", message: errorText, retryTitle: nil)
                            .knockListRow()
                    } else if !loaded {
                        KnockLoadingPanel("读取内置词条…").knockListRow()
                    } else {
                        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                            KnockGroupTitle(title: "本地词条 \(count) · 已启用 \(enabled.count) 位")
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
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
            }
        }
        .knockHiddenNavigationBar()
        .task {
            count = environment.bridge.partnerTermCount
            guard count > 0 else { errorText = "未能读取内置词条。"; return }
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
