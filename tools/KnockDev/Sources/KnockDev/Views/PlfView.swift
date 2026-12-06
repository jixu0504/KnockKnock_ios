import SwiftUI

struct PlfView: View {
    @EnvironmentObject var devices: DeviceStore
    @EnvironmentObject var logs: LogStore

    @State private var jsonText: String = PlfView.template
    @State private var busy = false
    @State private var busyText = ""
    @State private var result: DevApplyResult?
    @State private var exported: String?
    @State private var exportedBytes = 0
    @State private var exportCount: Int?
    @State private var confirmPush = false
    @State private var parseMessage: String?

    static let template = """
    {
      "version": 1,
      "bundles": [
        {
          "operatorId": "zzz011",
          "source": "official_dialog",
          "scene": "daily",
          "texts": [
            "（把这里换成真实台词，一行一条）",
            "（保留原始标点与空格）"
          ]
        }
      ]
    }
    """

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
            HSplitView {
                editorPane
                    .frame(minWidth: 340)
                resultPane
                    .frame(minWidth: 320)
            }
        }
        .overlay(alignment: .top) {
            if busy {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text(busyText).font(.callout)
                }
                .padding(.horizontal, 16).padding(.vertical, 8)
                .background(.regularMaterial)
                .clipShape(Capsule())
                .padding(.top, 10)
            }
        }
        .confirmationDialog(
            "确认推送语言指纹样本并应用？",
            isPresented: $confirmPush,
            titleVisibility: .visible
        ) {
            Button("推送 plf_samples.json 并执行 --dev-apply", role: .destructive) {
                push(device)
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("将把左侧 JSON 写入设备 inbox/plf_samples.json，并触发敲敲 App 导入内置样本（按现有去重逻辑）。")
        }
    }

    private func toolbar(_ device: DeviceInfo) -> some View {
        HStack(spacing: 8) {
            Button {
                loadFile()
            } label: {
                Label("选择文件", systemImage: "folder")
            }
            .help("读取本地 plf_samples.json 到编辑器")

            Button {
                validate()
            } label: {
                Label("校验 JSON", systemImage: "checkmark.circle")
            }

            Button {
                confirmPush = true
            } label: {
                Label("推送并应用", systemImage: "arrow.up.doc")
            }
            .buttonStyle(.borderedProminent)
            .disabled(busy)
            .help("copy to inbox/plf_samples.json → process launch --dev-apply")

            Divider().frame(height: 20)

            Button {
                exportPlf(device)
            } label: {
                Label("导出画像 (--dev-export-plf)", systemImage: "arrow.down.doc")
            }
            .disabled(busy)
            .help("触发 --dev-export-plf 并拉取 out/plf_export.json")

            Spacer()
            Button {
                jsonText = PlfView.template
                parseMessage = nil
            } label: {
                Image(systemName: "arrow.counterclockwise")
            }
            .buttonStyle(.borderless)
            .help("恢复模板")
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
    }

    private var editorPane: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                SectionCaption(text: "plf_samples.json（v1 格式）")
                Spacer()
                if let parseMessage {
                    Text(parseMessage)
                        .font(.caption)
                        .foregroundStyle(parseMessage.hasPrefix("✓") ? .green : .red)
                }
            }
            TextEditor(text: $jsonText)
                .font(.system(.callout, design: .monospaced))
                .overlay(
                    RoundedRectangle(cornerRadius: 6)
                        .stroke(Color.secondary.opacity(0.3), lineWidth: 1)
                )
        }
        .padding(12)
    }

    private var resultPane: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                if let result {
                    ResultBanner(result: result)
                } else {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("推送结果").font(.headline)
                        Text("推送并应用后，这里显示 inserted / bundles 等统计。")
                            .font(.callout).foregroundStyle(.secondary)
                    }
                }

                Divider()

                HStack {
                    Text("导出画像").font(.headline)
                    Spacer()
                    if exported != nil {
                        Button {
                            if let s = exported, let data = s.data(using: .utf8) {
                                if let url = saveData(data, suggestedName: "plf_export-\(timestampString()).json") {
                                    logs.success("已保存：\(url.path)")
                                }
                            }
                        } label: {
                            Label("保存", systemImage: "square.and.arrow.down")
                        }
                    }
                }
                if let exported {
                    HStack(spacing: 8) {
                        if let exportCount { Text("共 \(exportCount) 个角色").font(.caption) }
                        Text("\(exportedBytes) 字节").font(.caption).foregroundStyle(.secondary)
                    }
                    RawJSONView(text: exported, maxHeight: 360)
                } else {
                    Text("点击顶部「导出画像」拉取所有角色语言指纹画像（out/plf_export.json）。")
                        .font(.callout).foregroundStyle(.secondary)
                }
            }
            .padding(12)
        }
    }

    // MARK: 动作

    private func loadFile() {
        if let url = pickFile(extensions: ["json"]) {
            do {
                jsonText = try String(contentsOf: url, encoding: .utf8)
                validate()
                logs.info("已载入 \(url.lastPathComponent)")
            } catch {
                logs.error("读取文件失败：\(error.localizedDescription)")
            }
        }
    }

    private func validate() {
        guard let data = jsonText.data(using: .utf8) else {
            parseMessage = "✗ 无法编码"
            return
        }
        do {
            let obj = try JSONSerialization.jsonObject(with: data)
            guard let root = obj as? [String: Any] else { parseMessage = "✗ 顶层必须是对象"; return }
            let bundles = root["bundles"] as? [[String: Any]]
            parseMessage = "✓ JSON 合法，bundles=\(bundles?.count ?? 0)"
        } catch {
            parseMessage = "✗ \(error.localizedDescription)"
        }
    }

    private func push(_ device: DeviceInfo) {
        busy = true
        busyText = "推送指纹样本并应用…"
        Task {
            result = await KnockDevService.shared.pushPlfSamples(jsonText: jsonText, device: device, log: logs)
            busy = false
        }
    }

    private func exportPlf(_ device: DeviceInfo) {
        busy = true
        busyText = "导出画像…"
        Task {
            let data = await KnockDevService.shared.exportPlf(device: device, log: logs)
            if let data {
                exportedBytes = data.count
                exported = String(decoding: data, as: UTF8.self)
                if let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
                    exportCount = (root["count"] as? NSNumber)?.intValue
                        ?? (root["operators"] as? [Any])?.count
                } else {
                    exportCount = nil
                }
            }
            busy = false
        }
    }
}
