import SwiftUI
import AppKit
import UniformTypeIdentifiers

// MARK: - 无设备空态

struct NoDevicePlaceholder: View {
    @EnvironmentObject var devices: DeviceStore

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "cable.connector.slash")
                .font(.system(size: 52))
                .foregroundStyle(.secondary)
            Text("未连接设备")
                .font(.title2.bold())
            Text("请用数据线连接 iPhone / iPad，在设备上「信任此电脑」，\n并确认设备已开启「开发者模式」。也可使用已配对的网络连接设备。")
                .font(.callout)
                .multilineTextAlignment(.center)
                .foregroundStyle(.secondary)
            if let err = devices.lastError {
                Text(err)
                    .font(.caption)
                    .foregroundStyle(.red)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: 420)
            }
            Button {
                Task { await devices.refresh() }
            } label: {
                Label("重新检测设备", systemImage: "arrow.clockwise")
            }
            .controlSize(.large)
            .padding(.top, 4)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .padding(40)
    }
}

// MARK: - 应用结果条

struct ResultBanner: View {
    let result: DevApplyResult
    @State private var showRaw = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Image(systemName: result.isOK ? "checkmark.seal.fill" : "exclamationmark.triangle.fill")
                    .foregroundStyle(result.isOK ? .green : .red)
                Text(result.isOK ? "应用结果：成功" : "应用结果：失败 / 有错误")
                    .font(.headline)
                Spacer()
                Button(showRaw ? "收起原始 JSON" : "查看原始 JSON") { showRaw.toggle() }
                    .buttonStyle(.link)
                    .font(.caption)
            }
            ForEach(result.summaryLines.filter { $0 != "应用成功 ✅" && $0 != "应用失败 ❌" }, id: \.self) { line in
                Text(line)
                    .font(.callout)
                    .textSelection(.enabled)
            }
            if showRaw {
                ScrollView {
                    Text(result.raw)
                        .font(.system(.caption, design: .monospaced))
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(maxHeight: 180)
                .background(Color(nsColor: .textBackgroundColor))
                .clipShape(RoundedRectangle(cornerRadius: 6))
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background((result.isOK ? Color.green : Color.red).opacity(0.08))
        .overlay(
            RoundedRectangle(cornerRadius: 8)
                .stroke((result.isOK ? Color.green : Color.red).opacity(0.35), lineWidth: 1)
        )
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }
}

// MARK: - 通用小标题

struct SectionCaption: View {
    let text: String
    var body: some View {
        Text(text)
            .font(.caption)
            .foregroundStyle(.secondary)
    }
}

// MARK: - NSOpenPanel / NSSavePanel

@MainActor
func pickFile(extensions: [String], allowDirectories: Bool = false) -> URL? {
    let panel = NSOpenPanel()
    panel.canChooseFiles = true
    panel.canChooseDirectories = allowDirectories
    panel.allowsMultipleSelection = false
    panel.allowsOtherFileTypes = true
    panel.treatsFilePackagesAsDirectories = false
    if !extensions.isEmpty {
        panel.allowedContentTypes = extensions.compactMap { UTType(filenameExtension: $0) }
    }
    return panel.runModal() == .OK ? panel.url : nil
}

@MainActor
func pickAppBundle() -> URL? {
    let panel = NSOpenPanel()
    panel.canChooseFiles = true
    panel.canChooseDirectories = false
    panel.allowsMultipleSelection = false
    panel.treatsFilePackagesAsDirectories = false
    panel.allowedContentTypes = [UTType.application]
    panel.message = "选择一个 .app 安装包"
    return panel.runModal() == .OK ? panel.url : nil
}

@MainActor
@discardableResult
func saveData(_ data: Data, suggestedName: String) -> URL? {
    let panel = NSSavePanel()
    panel.nameFieldStringValue = suggestedName
    panel.canCreateDirectories = true
    guard panel.runModal() == .OK, let url = panel.url else { return nil }
    do {
        try data.write(to: url)
        return url
    } catch {
        return nil
    }
}

func timestampString() -> String {
    let f = DateFormatter()
    f.dateFormat = "yyyyMMdd-HHmmss"
    return f.string(from: Date())
}

// MARK: - 可复制文本块

struct RawJSONView: View {
    let text: String
    var maxHeight: CGFloat = 260

    var body: some View {
        ScrollView([.horizontal, .vertical]) {
            Text(text)
                .font(.system(.caption, design: .monospaced))
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(8)
        }
        .frame(maxHeight: maxHeight)
        .background(Color(nsColor: .textBackgroundColor))
        .clipShape(RoundedRectangle(cornerRadius: 6))
    }
}
