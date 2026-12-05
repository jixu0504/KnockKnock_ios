import SwiftUI
import AppKit

struct QuickActionsView: View {
    @EnvironmentObject var devices: DeviceStore
    @EnvironmentObject var logs: LogStore

    @State private var busy = false
    @State private var busyText = ""
    @State private var operatorID = "zzz008"
    @State private var screenshot: NSImage?
    @State private var screenshotURL: URL?
    @State private var result: DevApplyResult?

    var body: some View {
        if let device = devices.selectedDevice {
            content(device)
        } else {
            NoDevicePlaceholder()
        }
    }

    private func content(_ device: DeviceInfo) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                launchSection(device)
                screenshotSection(device)
                resultSection(device)
            }
            .padding(16)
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
    }

    // MARK: 快捷启动

    private func launchSection(_ device: DeviceInfo) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("快捷启动").font(.headline)
            Text("直接以指定启动参数拉起敲敲 App（DEBUG 构建生效）。")
                .font(.caption).foregroundStyle(.secondary)

            LazyVGrid(columns: [GridItem(.adaptive(minimum: 230), spacing: 10)], spacing: 10) {
                actionCard("个人语言指纹页", "waveform", "--plf-settings") {
                    launch(["--plf-settings"], device)
                }
                actionCard("自动内容设置", "clock.badge.checkmark", "--automation-settings") {
                    launch(["--automation-settings"], device)
                }
                actionCard("计划诊断", "stethoscope", "--automation-diagnostics") {
                    launch(["--automation-diagnostics"], device)
                }
                actionCard("聊天首页", "bubble.left.and.bubble.right", "--tab chat") {
                    launch(["--tab", "chat"], device)
                }
            }

            HStack(spacing: 8) {
                Text("指定角色会话").font(.callout.weight(.medium))
                Text("--plf-open-operator").font(.system(.caption, design: .monospaced)).foregroundStyle(.secondary)
                TextField("角色 id，如 zzz008", text: $operatorID)
                    .textFieldStyle(.roundedBorder)
                    .frame(width: 160)
                Button {
                    launch(["--plf-open-operator", operatorID], device)
                } label: {
                    Label("打开", systemImage: "arrow.right.circle")
                }
                .disabled(operatorID.trimmingCharacters(in: .whitespaces).isEmpty)
            }
            .padding(.top, 4)
        }
    }

    private func actionCard(_ title: String, _ icon: String, _ arg: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 10) {
                Image(systemName: icon).font(.title3).frame(width: 26)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(.callout.weight(.medium))
                    Text(arg).font(.system(.caption2, design: .monospaced)).foregroundStyle(.secondary)
                }
                Spacer()
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color(nsColor: .controlBackgroundColor))
            .clipShape(RoundedRectangle(cornerRadius: 10))
            .overlay(RoundedRectangle(cornerRadius: 10).stroke(Color.secondary.opacity(0.2)))
        }
        .buttonStyle(.plain)
        .disabled(busy)
    }

    // MARK: 截图

    private func screenshotSection(_ device: DeviceInfo) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("截图").font(.headline)
                Spacer()
                Button {
                    takeScreenshot(device)
                } label: {
                    Label("截取屏幕", systemImage: "camera")
                }
                .disabled(busy)
                if let screenshotURL {
                    Button {
                        NSSavePanelHelper.savePanel(defaultName: "knockdev-\(timestampString()).png") { dest in
                            try? FileManager.default.copyItem(at: screenshotURL, to: dest)
                        }
                    } label: {
                        Label("保存截图", systemImage: "square.and.arrow.down")
                    }
                }
            }
            if let screenshot {
                Image(nsImage: screenshot)
                    .resizable()
                    .aspectRatio(contentMode: .fit)
                    .frame(maxHeight: 360)
                    .frame(maxWidth: .infinity)
                    .background(Color(nsColor: .textBackgroundColor))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .overlay(RoundedRectangle(cornerRadius: 8).stroke(Color.secondary.opacity(0.2)))
            } else {
                Text("点击「截取屏幕」通过 devicectl device capture screenshot 获取实时截图并在此预览。")
                    .font(.callout).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, minHeight: 120)
                    .background(Color(nsColor: .textBackgroundColor))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
            }
        }
    }

    // MARK: 最近结果

    private func resultSection(_ device: DeviceInfo) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("最近应用结果").font(.headline)
                Spacer()
                Button {
                    pullResult(device)
                } label: {
                    Label("拉取 out/dev_apply_result.json", systemImage: "arrow.down.doc")
                }
                .disabled(busy)
            }
            if let result {
                ResultBanner(result: result)
            } else {
                Text("拉取设备 out/dev_apply_result.json，查看最近一次 --dev-apply 的应用结果与错误。")
                    .font(.callout).foregroundStyle(.secondary)
            }
        }
    }

    // MARK: 动作

    private func launch(_ args: [String], _ device: DeviceInfo) {
        busy = true
        busyText = "启动…"
        Task {
            await KnockDevService.shared.launchWithArguments(args, device: device, log: logs)
            busy = false
        }
    }

    private func takeScreenshot(_ device: DeviceInfo) {
        busy = true
        busyText = "截图…"
        Task {
            if let url = await KnockDevService.shared.screenshot(device: device, log: logs) {
                screenshotURL = url
                screenshot = NSImage(contentsOf: url)
            }
            busy = false
        }
    }

    private func pullResult(_ device: DeviceInfo) {
        busy = true
        busyText = "拉取结果…"
        Task {
            result = await KnockDevService.shared.pullApplyResult(device: device, log: logs, maxAttempts: 3)
            busy = false
        }
    }
}

// MARK: - 简易保存面板

enum NSSavePanelHelper {
    @MainActor
    static func savePanel(defaultName: String, completion: @escaping (URL) -> Void) {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = defaultName
        panel.canCreateDirectories = true
        if panel.runModal() == .OK, let url = panel.url {
            completion(url)
        }
    }
}
