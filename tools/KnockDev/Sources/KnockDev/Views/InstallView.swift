import SwiftUI

struct InstallView: View {
    @EnvironmentObject var devices: DeviceStore
    @EnvironmentObject var logs: LogStore

    @State private var appPath: String = ""
    @State private var busy = false
    @State private var confirmInstall = false
    @State private var lastSucceeded: Bool?

    var body: some View {
        if let device = devices.selectedDevice {
            content(device)
        } else {
            NoDevicePlaceholder()
        }
    }

    private func content(_ device: DeviceInfo) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text("安装 App").font(.title2.bold())
                Text("通过 devicectl device install app 把本地 .app 安装到所选设备（不会自动运行）。")
                    .font(.callout).foregroundStyle(.secondary)

                HStack(spacing: 10) {
                    TextField("未选择 .app", text: $appPath)
                        .textFieldStyle(.roundedBorder)
                        .disabled(true)
                    Button {
                        if let url = pickAppBundle() {
                            appPath = url.path
                            lastSucceeded = nil
                        }
                    } label: {
                        Label("选择 .app", systemImage: "folder")
                    }
                }

                HStack(spacing: 10) {
                    Button {
                        confirmInstall = true
                    } label: {
                        Label("安装到设备", systemImage: "square.and.arrow.down.on.square")
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(appPath.isEmpty || busy)

                    if busy {
                        ProgressView().controlSize(.small)
                        Text("正在安装…").font(.callout).foregroundStyle(.secondary)
                    }
                }

                if let ok = lastSucceeded {
                    if ok {
                        Label("安装成功", systemImage: "checkmark.seal.fill")
                            .foregroundStyle(.green)
                    } else {
                        Label("安装失败，请查看日志 / stderr 摘要", systemImage: "xmark.octagon.fill")
                            .foregroundStyle(.red)
                    }
                }

                Divider()

                VStack(alignment: .leading, spacing: 4) {
                    Text("说明").font(.headline)
                    Text("• 安装命令：xcrun devicectl device install app --device <UDID> <path>")
                    Text("• 设备需已信任本机、开启开发者模式，且 .app 已签名（可与本 App 一样使用 ad-hoc）。")
                    Text("• 本工具不修改 ios/ 工程、不提交、不自动安装到实机之外的操作。")
                }
                .font(.caption)
                .foregroundStyle(.secondary)
            }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .confirmationDialog(
            "确认安装到设备？",
            isPresented: $confirmInstall,
            titleVisibility: .visible
        ) {
            Button("安装 \(URL(fileURLWithPath: appPath).lastPathComponent)", role: .destructive) {
                install(device)
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("目标设备：\(device.name) (\(device.deviceArgument))")
        }
    }

    private func install(_ device: DeviceInfo) {
        busy = true
        Task {
            lastSucceeded = await KnockDevService.shared.install(appPath: appPath, device: device, log: logs)
            busy = false
        }
    }
}
