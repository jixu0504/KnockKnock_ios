#if DEBUG && targetEnvironment(simulator)
import SwiftUI

struct GroupGrantSimulatorCheck: View {
    @State private var groups: [String] = []
    @State private var selection: GroupSelection?
    @State private var status = "准备合成资料"

    private struct GroupSelection: Identifiable { let id: String }

    var body: some View {
        VStack(spacing: 16) {
            Text(status)
            ForEach(groups.indices, id: \.self) { index in
                Button("合成群 \(index + 1)") { selection = GroupSelection(id: groups[index]) }
            }
        }
        .sheet(item: $selection) { GroupKnowledgeGrantView(sessionId: $0.id) }
        .task {
            guard groups.isEmpty else { return }
            let bridge = AppGraphClient.shared
            let suffix = UUID().uuidString.prefix(8)
            var roles: [String] = []
            for index in 1...2 {
                var draft = OperatorDraft()
                draft.name = "合成成员 \(index) \(suffix)"
                guard case .success(let role) = await bridge.createOperator(draft) else {
                    status = "合成成员准备失败"
                    return
                }
                roles.append(role.id)
            }
            for index in 1...2 {
                guard case .success(let id) = await bridge.createGroup(name: "合成群 \(index) \(suffix)", memberIds: roles) else {
                    status = "合成群准备失败"
                    return
                }
                groups.append(id)
            }
            guard case .success = await bridge.createKnowledgeText(name: "合成群档案 \(suffix)", content: "用于模拟器授权检查的合成档案。") else {
                status = "合成档案准备失败"
                return
            }
            status = "合成群准备完成"
        }
    }
}
#endif
