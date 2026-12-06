import SwiftUI

enum SidebarItem: String, CaseIterable, Identifiable, Hashable {
    case operators
    case plf
    case quick
    case install
    case logs

    var id: String { rawValue }

    var title: String {
        switch self {
        case .operators: return "角色人设"
        case .plf: return "语言指纹"
        case .quick: return "快捷动作"
        case .install: return "安装 App"
        case .logs: return "运行日志"
        }
    }

    var icon: String {
        switch self {
        case .operators: return "person.2.fill"
        case .plf: return "waveform"
        case .quick: return "bolt.fill"
        case .install: return "square.and.arrow.down"
        case .logs: return "text.alignleft"
        }
    }
}

struct ContentView: View {
    @EnvironmentObject var devices: DeviceStore
    @EnvironmentObject var logs: LogStore
    @State private var selection: SidebarItem? = .operators

    init() {
        // 快照/自检用：KNOCKDEV_INITIAL_TAB=operators|plf|quick|install|logs
        if let raw = ProcessInfo.processInfo.environment["KNOCKDEV_INITIAL_TAB"],
           let item = SidebarItem(rawValue: raw) {
            _selection = State(initialValue: item)
        }
    }

    var body: some View {
        NavigationSplitView {
            SidebarView(selection: $selection)
                .navigationSplitViewColumnWidth(min: 240, ideal: 260, max: 320)
        } detail: {
            VStack(spacing: 0) {
                DetailHeader()
                Divider()
                Group {
                    switch selection ?? .operators {
                    case .operators: OperatorsView()
                    case .plf: PlfView()
                    case .quick: QuickActionsView()
                    case .install: InstallView()
                    case .logs: LogsFullView()
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)

                if selection != .logs && logs.isExpanded {
                    Divider()
                    LogPanelView()
                        .frame(height: 150)
                }
            }
            .background(Color(nsColor: .windowBackgroundColor))
        }
        .toolbar {
            ToolbarItem(placement: .automatic) {
                Button {
                    logs.isExpanded.toggle()
                } label: {
                    Label(logs.isExpanded ? "隐藏日志" : "显示日志",
                          systemImage: logs.isExpanded ? "rectangle.bottomthird.inset.filled" : "rectangle.bottomthird.inset")
                }
                .help("切换底部日志面板")
            }
            ToolbarItem(placement: .automatic) {
                Button {
                    Task { await devices.refresh() }
                } label: {
                    Label("刷新设备", systemImage: "arrow.clockwise")
                }
                .disabled(devices.isLoading)
                .help("重新枚举已连接设备")
            }
        }
        .task {
            if !devices.hasLoaded {
                await devices.refresh()
            }
            await runKnockDevSelfTest(devices: devices)
        }
    }
}

// MARK: - 侧栏

struct SidebarView: View {
    @EnvironmentObject var devices: DeviceStore
    @Binding var selection: SidebarItem?

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            DevicePanel()
            Divider()
            List(SidebarItem.allCases, selection: $selection) { item in
                Label(item.title, systemImage: item.icon)
                    .tag(item)
            }
            .listStyle(.sidebar)
        }
    }
}

struct DevicePanel: View {
    @EnvironmentObject var devices: DeviceStore

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("设备")
                    .font(.headline)
                Spacer()
                if devices.isLoading {
                    ProgressView().controlSize(.small)
                }
                Button {
                    Task { await devices.refresh() }
                } label: {
                    Image(systemName: "arrow.clockwise")
                }
                .buttonStyle(.borderless)
                .help("刷新设备列表")
            }

            if devices.devices.isEmpty {
                HStack(spacing: 6) {
                    Image(systemName: "bolt.horizontal.circle").foregroundStyle(.red)
                    Text(devices.isLoading ? "正在枚举…" : "未连接设备")
                        .font(.callout.weight(.medium))
                }
                if let err = devices.lastError {
                    Text(err)
                        .font(.caption2)
                        .foregroundStyle(.red)
                        .lineLimit(3)
                }
                Text("数据线连接并「信任此电脑」，或使用网络配对设备。")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            } else {
                Picker("", selection: Binding(
                    get: { devices.selectedID ?? devices.devices.first?.id ?? "" },
                    set: { devices.select($0) }
                )) {
                    ForEach(devices.devices) { d in
                        Text(d.name).tag(d.id)
                    }
                }
                .labelsHidden()

                if let d = devices.selectedDevice {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(d.displayNameDetail)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        Text(d.deviceArgument)
                            .font(.system(.caption2, design: .monospaced))
                            .textSelection(.enabled)
                            .lineLimit(1)
                        HStack(spacing: 4) {
                            Circle()
                                .fill(d.available ? Color.green : Color.orange)
                                .frame(width: 7, height: 7)
                            Text(d.statusText)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
        .padding(12)
    }
}

// MARK: - 详情页顶栏

struct DetailHeader: View {
    @EnvironmentObject var devices: DeviceStore

    var body: some View {
        HStack(spacing: 10) {
            if let d = devices.selectedDevice {
                Image(systemName: "iphone.gen3")
                    .foregroundStyle(.secondary)
                VStack(alignment: .leading, spacing: 1) {
                    Text(d.name).font(.headline)
                    Text("\(d.model) · iOS \(d.osVersion) · \(d.deviceArgument)")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Text(d.statusText)
                    .font(.caption)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background((d.available ? Color.green : Color.orange).opacity(0.15))
                    .clipShape(Capsule())
            } else {
                Image(systemName: "cable.connector.slash").foregroundStyle(.secondary)
                Text("未连接设备").font(.headline)
                Spacer()
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(Color(nsColor: .windowBackgroundColor))
    }

}
