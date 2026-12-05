import SwiftUI

struct OperatorsView: View {
    @EnvironmentObject var devices: DeviceStore
    @EnvironmentObject var logs: LogStore
    @StateObject private var store = OperatorStore()

    @State private var busy = false
    @State private var busyText = ""
    @State private var result: DevApplyResult?
    @State private var confirmPush = false

    var body: some View {
        if let device = devices.selectedDevice {
            content(device)
        } else {
            NoDevicePlaceholder()
        }
    }

    @ViewBuilder
    private func content(_ device: DeviceInfo) -> some View {
        VStack(spacing: 0) {
            toolbar(device)
            Divider()
            if !store.loaded {
                emptyState
            } else {
                HSplitView {
                    listPane
                        .frame(minWidth: 260, idealWidth: 300)
                    detailPane
                        .frame(minWidth: 380)
                }
            }
            if let result {
                Divider()
                ResultBanner(result: result)
                    .padding(10)
            }
        }
        .overlay(alignment: .top) {
            if busy { busyOverlay }
        }
        .confirmationDialog(
            "确认推送角色人设并应用？",
            isPresented: $confirmPush,
            titleVisibility: .visible
        ) {
            Button("推送 \(store.operators.count) 个角色并执行 --dev-apply", role: .destructive) {
                push(device)
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("这会把当前表格里的角色字段写入设备 Documents/KnockDev/inbox/operators.json，并触发敲敲 App 应用。不会修改亲密度 / 记忆注入字段。建议先「导出角色备份」。")
        }
    }

    // MARK: 工具栏

    private func toolbar(_ device: DeviceInfo) -> some View {
        HStack(spacing: 8) {
            Button {
                load(device)
            } label: {
                Label("拉取全量", systemImage: "arrow.down.doc")
            }
            .help("launch --dev-export-operators 并拉取 out/operators_export.json")

            Button {
                confirmPush = true
            } label: {
                Label("推送并应用", systemImage: "arrow.up.doc")
            }
            .buttonStyle(.borderedProminent)
            .disabled(store.operators.isEmpty || busy)
            .help("写 operators.json → copy to inbox → process launch --dev-apply")

            Button {
                exportBackup(device)
            } label: {
                Label("导出角色备份", systemImage: "square.and.arrow.up")
            }
            .help("导出当前设备全部角色为 JSON 备份文件")

            Spacer()

            if store.loaded {
                Text("\(store.operators.count) 个角色")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Button {
                    store.replace(with: [])
                    store.loaded = false
                    result = nil
                } label: {
                    Image(systemName: "xmark.circle")
                }
                .buttonStyle(.borderless)
                .help("清空列表")
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
    }

    private var emptyState: some View {
        VStack(spacing: 12) {
            Image(systemName: "person.2.badge.gearshape")
                .font(.system(size: 44))
                .foregroundStyle(.secondary)
            Text("尚未加载角色").font(.title3.bold())
            Text("点击「拉取全量」从设备读取当前全部角色，编辑后再「推送并应用」。")
                .font(.callout)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            if let device = devices.selectedDevice {
                Button {
                    load(device)
                } label: {
                    Label("拉取全量角色", systemImage: "arrow.down.doc")
                }
                .controlSize(.large)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    // MARK: 左：角色列表

    private var listPane: some View {
        VStack(spacing: 0) {
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                TextField("搜索 id / 名称", text: $store.search)
                    .textFieldStyle(.plain)
                if !store.search.isEmpty {
                    Button { store.search = "" } label: {
                        Image(systemName: "xmark.circle.fill")
                    }
                    .buttonStyle(.borderless)
                }
            }
            .padding(8)
            Divider()
            List(selection: $store.selectedID) {
                ForEach(store.filtered) { op in
                    OperatorRow(op: op).tag(op.id)
                }
            }
            .listStyle(.inset)
        }
    }

    // MARK: 右：编辑

    @ViewBuilder
    private var detailPane: some View {
        if let sel = store.selectedID, let binding = store.binding(for: sel) {
            OperatorEditor(op: binding)
        } else {
            VStack(spacing: 8) {
                Image(systemName: "square.and.pencil").font(.system(size: 34)).foregroundStyle(.secondary)
                Text("选择左侧角色进行编辑").foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private var busyOverlay: some View {
        HStack(spacing: 8) {
            ProgressView().controlSize(.small)
            Text(busyText).font(.callout)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .background(.regularMaterial)
        .clipShape(Capsule())
        .padding(.top, 10)
    }

    // MARK: 动作

    private func load(_ device: DeviceInfo) {
        busy = true
        busyText = "拉取角色…"
        result = nil
        Task {
            if let data = await KnockDevService.shared.exportOperators(device: device, log: logs) {
                do {
                    let ops = try OperatorRecord.parseExport(data)
                    store.replace(with: ops)
                    logs.success("解析到 \(ops.count) 个角色")
                } catch {
                    logs.error("解析 operators_export.json 失败：\(error.localizedDescription)")
                }
            }
            busy = false
        }
    }

    private func push(_ device: DeviceInfo) {
        busy = true
        busyText = "推送并应用…"
        Task {
            result = await KnockDevService.shared.pushOperators(store.operators, device: device, log: logs)
            busy = false
        }
    }

    private func exportBackup(_ device: DeviceInfo) {
        busy = true
        busyText = "导出角色备份…"
        Task {
            if let data = await KnockDevService.shared.exportOperators(device: device, log: logs) {
                let name = "operators_export-\(timestampString()).json"
                if let url = saveData(data, suggestedName: name) {
                    logs.success("角色备份已保存：\(url.path)")
                }
            }
            busy = false
        }
    }
}

// MARK: 列表行

struct OperatorRow: View {
    let op: OperatorRecord

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            HStack(spacing: 6) {
                Text(op.name.isEmpty ? "（未命名）" : op.name)
                    .font(.callout.weight(.medium))
                    .lineLimit(1)
                Spacer()
                Text(op.id)
                    .font(.system(.caption2, design: .monospaced))
                    .foregroundStyle(.secondary)
            }
            if !op.description.isEmpty {
                Text(op.description)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
        }
        .padding(.vertical, 2)
    }
}

// MARK: 编辑面板

struct OperatorEditor: View {
    @Binding var op: OperatorRecord

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Text(op.name.isEmpty ? "角色" : op.name)
                        .font(.title3.bold())
                    Spacer()
                    Text(op.id)
                        .font(.system(.caption, design: .monospaced))
                        .foregroundStyle(.secondary)
                        .textSelection(.enabled)
                }

                fieldGroup("名称") {
                    TextField("名称", text: $op.name)
                        .textFieldStyle(.roundedBorder)
                }
                fieldGroup("描述") {
                    TextEditor(text: $op.description)
                        .font(.body)
                        .frame(height: 70)
                        .overlay(boxBorder)
                }
                fieldGroup("私聊人设 privatePrompt") {
                    TextEditor(text: $op.privatePrompt)
                        .font(.system(.callout, design: .monospaced))
                        .frame(height: 130)
                        .overlay(boxBorder)
                }
                fieldGroup("群聊人设 groupPrompt") {
                    TextEditor(text: $op.groupPrompt)
                        .font(.system(.callout, design: .monospaced))
                        .frame(height: 130)
                        .overlay(boxBorder)
                }

                Divider()

                Text("其它字段（可留空，留空则按原值不动）")
                    .font(.caption)
                    .foregroundStyle(.secondary)

                HStack(spacing: 10) {
                    fieldGroup("头衔 title") {
                        TextField("title", text: $op.title).textFieldStyle(.roundedBorder)
                    }
                    fieldGroup("关系 userRelation") {
                        TextField("userRelation", text: $op.userRelation).textFieldStyle(.roundedBorder)
                    }
                }
                HStack(spacing: 10) {
                    fieldGroup("性别 gender") {
                        TextField("gender", text: $op.gender).textFieldStyle(.roundedBorder)
                    }
                    fieldGroup("活动 activity") {
                        TextField("activity", text: $op.activity).textFieldStyle(.roundedBorder)
                    }
                    fieldGroup("地点 location") {
                        TextField("location", text: $op.location).textFieldStyle(.roundedBorder)
                    }
                    fieldGroup("情绪 emotion") {
                        TextField("emotion", text: $op.emotion).textFieldStyle(.roundedBorder)
                    }
                }
            }
            .padding(16)
        }
    }

    private var boxBorder: some View {
        RoundedRectangle(cornerRadius: 6)
            .stroke(Color.secondary.opacity(0.3), lineWidth: 1)
    }

    @ViewBuilder
    private func fieldGroup<Content: View>(_ title: String, @ViewBuilder _ content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            SectionCaption(text: title)
            content()
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
