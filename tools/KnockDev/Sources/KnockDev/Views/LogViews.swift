import SwiftUI
import AppKit

// MARK: - 底部日志面板（常驻，可折叠）

struct LogPanelView: View {
    @EnvironmentObject var logs: LogStore
    @State private var autoScroll = true

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 8) {
                Image(systemName: "text.alignleft").font(.caption)
                Text("运行日志").font(.caption.bold())
                Text("(\(logs.entries.count))")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                Spacer()
                Toggle("自动滚动", isOn: $autoScroll)
                    .toggleStyle(.checkbox)
                    .font(.caption2)
                Button {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(logs.plainText, forType: .string)
                } label: {
                    Image(systemName: "doc.on.doc")
                }
                .buttonStyle(.borderless)
                .help("复制全部日志")
                Button {
                    logs.clear()
                } label: {
                    Image(systemName: "trash")
                }
                .buttonStyle(.borderless)
                .help("清空日志")
                Button {
                    logs.isExpanded = false
                } label: {
                    Image(systemName: "chevron.down")
                }
                .buttonStyle(.borderless)
                .help("收起")
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 5)

            Divider()

            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 2) {
                        ForEach(logs.entries) { entry in
                            LogRow(entry: entry).id(entry.id)
                        }
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                }
                .background(Color(nsColor: .textBackgroundColor))
                .onChange(of: logs.entries.count) { _, _ in
                    if autoScroll, let last = logs.entries.last {
                        withAnimation(.linear(duration: 0.1)) {
                            proxy.scrollTo(last.id, anchor: .bottom)
                        }
                    }
                }
            }
        }
        .background(Color(nsColor: .windowBackgroundColor))
    }
}

struct LogRow: View {
    let entry: LogEntry

    var body: some View {
        HStack(alignment: .top, spacing: 6) {
            Text(entry.timeText)
                .font(.system(.caption2, design: .monospaced))
                .foregroundStyle(.secondary)
                .frame(width: 56, alignment: .leading)
            Text(entry.level.rawValue)
                .font(.system(.caption2, design: .monospaced).bold())
                .foregroundStyle(entry.level.color)
                .frame(width: 38, alignment: .leading)
            Text(entry.message)
                .font(.system(.caption2, design: .monospaced))
                .foregroundStyle(entry.level == .error ? .red : .primary)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

// MARK: - 完整日志页

struct LogsFullView: View {
    @EnvironmentObject var logs: LogStore

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text("运行日志").font(.headline)
                Text("共 \(logs.entries.count) 条").font(.caption).foregroundStyle(.secondary)
                Spacer()
                Button {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(logs.plainText, forType: .string)
                } label: {
                    Label("复制全部", systemImage: "doc.on.doc")
                }
                Button {
                    logs.clear()
                } label: {
                    Label("清空", systemImage: "trash")
                }
            }
            .padding()
            Divider()

            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 3) {
                        ForEach(logs.entries) { entry in
                            LogRow(entry: entry).id(entry.id)
                        }
                    }
                    .padding()
                }
                .background(Color(nsColor: .textBackgroundColor))
                .onChange(of: logs.entries.count) { _, _ in
                    if let last = logs.entries.last {
                        proxy.scrollTo(last.id, anchor: .bottom)
                    }
                }
            }
        }
    }
}
