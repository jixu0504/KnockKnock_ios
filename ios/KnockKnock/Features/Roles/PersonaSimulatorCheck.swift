#if DEBUG
import SwiftUI

struct PersonaOfflineRestoreCheckView: View {
    @State private var summary = "pending"

    var body: some View {
        Text(summary)
            .accessibilityIdentifier("persona-offline-restore-summary")
            .task { summary = await AppGraphClient.shared.runOfflineRecallDeviceCheck() }
    }
}

struct PersonaDeviceEvaluationView: View {
    @State private var tone = "running"
    @State private var network = "pending"

    var body: some View {
        VStack(spacing: 12) {
            Text(tone).accessibilityIdentifier("persona-qa-tone")
            Text(network).accessibilityIdentifier("persona-qa-network")
        }
        .task {
            tone = await AppGraphClient.shared.evaluateSyntheticPersona(network: false)
            if tone == "PASS tone" {
                network = await AppGraphClient.shared.evaluateSyntheticPersona(network: true)
            }
        }
    }
}

/// Exercises a newly created synthetic role in the debug Beta container.
struct PersonaSimulatorCheck: View {
    @State private var character: OperatorEditItem?
    @State private var result = "running"

    var body: some View {
        Group {
            if let character {
                PersonaEditorView(characterID: character.id, name: character.name)
            } else {
                Text(result)
            }
        }
        .task {
            let status = await check()
            result = status
            let target = URL.documentsDirectory.appending(path: "persona-simulator-result.txt")
            try? status.write(to: target, atomically: true, encoding: .utf8)
        }
    }

    @MainActor private func check() async -> String {
        let bridge = AppGraphClient.shared
        var draft = OperatorDraft()
        draft.name = "测试合成角色 " + UUID().uuidString
        draft.persona = "档案员\n性格温柔"
        draft.privateSlots[0] = draft.persona
        guard case .success(let role) = await bridge.createOperator(draft) else { return "FAIL create" }

        struct Snapshot: Decodable {
            let active: Int64
            let revision: String
            let preview: String
        }
        func run(_ action: String, _ revision: String = "", target: Int64 = 0, input: String = "") -> String {
            bridge.editPersona(role.id, action: action, revision: revision, target: target, input: input)
        }
        func decode(_ response: String) -> Snapshot? {
            try? JSONDecoder().decode(Snapshot.self, from: Data(response.utf8))
        }
        func fields(_ principle: String) -> String {
            """
            {"traits":[{"id":"warmth","level":0.8,"note":""}],"principles":[{"value":"\(principle)","priority":1,"note":""}],"canon":["守住档案馆"]}
            """
        }

        guard let original = decode(run("load")), original.active == 0 else { return "FAIL draft" }
        guard let preview = decode(run("preview", original.revision, input: fields("守信"))),
              preview.preview.contains("守信"), decode(run("load"))?.active == 0 else { return "FAIL preview" }
        guard run("save", original.revision, input: fields("守信")) == "ok",
              let first = decode(run("load")), first.active == 1 else { return "FAIL save" }
        guard run("save", first.revision, input: fields("公正")) == "ok",
              let second = decode(run("load")), second.active == 2 else { return "FAIL edit" }
        guard run("activate", second.revision, target: first.active) == "ok",
              let restored = decode(run("load")), restored.active == 1,
              restored.preview.contains("守信"), !restored.preview.contains("公正") else { return "FAIL rollback" }
        guard case .success(let saved) = await bridge.loadOperatorEdit(id: role.id),
              saved.persona == draft.persona else { return "FAIL legacy preservation" }
        character = role
        return "PASS draft preview save edit rollback legacy"
    }
}
#endif
