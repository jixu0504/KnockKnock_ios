import Foundation
import SwiftUI

// MARK: - 日志

enum LogLevel: String {
    case info = "INFO"
    case success = "OK"
    case warn = "WARN"
    case error = "ERR"
    case command = "CMD"

    var color: Color {
        switch self {
        case .info: return .secondary
        case .success: return .green
        case .warn: return .orange
        case .error: return .red
        case .command: return .blue
        }
    }
}

struct LogEntry: Identifiable {
    let id = UUID()
    let date: Date
    let level: LogLevel
    let message: String

    var timeText: String { knockLogTimeFormatter.string(from: date) }
}

/// 日志时间格式化（非隔离，供 LogEntry 非主线程访问）。
let knockLogTimeFormatter: DateFormatter = {
    let f = DateFormatter()
    f.dateFormat = "HH:mm:ss"
    return f
}()

@MainActor
final class LogStore: ObservableObject {
    @Published private(set) var entries: [LogEntry] = []
    @Published var isExpanded: Bool = true

    private let maxEntries = 800

    func log(_ message: String, level: LogLevel = .info) {
        entries.append(LogEntry(date: Date(), level: level, message: message))
        if entries.count > maxEntries {
            entries.removeFirst(entries.count - maxEntries)
        }
    }

    func info(_ s: String) { log(s, level: .info) }
    func success(_ s: String) { log(s, level: .success) }
    func warn(_ s: String) { log(s, level: .warn) }
    func error(_ s: String) { log(s, level: .error) }
    func command(_ s: String) { log(s, level: .command) }

    func clear() { entries.removeAll() }

    var plainText: String {
        entries.map { "[\($0.timeText)] \($0.level.rawValue) \($0.message)" }.joined(separator: "\n")
    }
}

// MARK: - 设备状态

@MainActor
final class DeviceStore: ObservableObject {
    @Published private(set) var devices: [DeviceInfo] = []
    @Published var selectedID: String?
    @Published private(set) var isLoading = false
    @Published private(set) var lastError: String?
    @Published private(set) var hasLoaded = false
    /// 用于「无实机演示」：设置 KNOCKDEV_FORCE_NO_DEVICES=1 时强制空态。
    @Published private(set) var forcedNoDevice = false

    private let log: LogStore
    private let defaultsKey = "KnockDev.lastDeviceUDID"

    init(log: LogStore) {
        self.log = log
        self.selectedID = UserDefaults.standard.string(forKey: defaultsKey)
        self.forcedNoDevice = ProcessInfo.processInfo.environment["KNOCKDEV_FORCE_NO_DEVICES"] == "1"
    }

    var selectedDevice: DeviceInfo? {
        guard let id = selectedID else { return nil }
        return devices.first { $0.id == id || $0.udid == id }
    }

    var isConnected: Bool { selectedDevice != nil }

    func refresh() async {
        if forcedNoDevice {
            devices = []
            selectedID = nil
            hasLoaded = true
            lastError = nil
            log.warn("演示模式：强制空态（KNOCKDEV_FORCE_NO_DEVICES=1）")
            return
        }
        isLoading = true
        defer { isLoading = false }
        log.info("枚举设备：xcrun devicectl list devices")
        let result = await DevicectlService.shared.listDevices()
        switch result {
        case .success(let list):
            devices = list
            hasLoaded = true
            lastError = nil
            if list.isEmpty {
                selectedID = nil
                log.warn("未发现任何设备")
            } else {
                if let id = selectedID,
                   !list.contains(where: { $0.id == id || $0.udid == id }) {
                    selectedID = list.first?.id
                }
                if selectedID == nil { selectedID = list.first?.id }
                log.success("发现 \(list.count) 台设备")
            }
            persist()
        case .failure(let error):
            devices = []
            hasLoaded = true
            lastError = error.localizedDescription
            log.error("设备枚举失败：\(error.localizedDescription)")
        }
    }

    func select(_ id: String) {
        selectedID = id
        persist()
    }

    private func persist() {
        if let id = selectedID {
            UserDefaults.standard.set(id, forKey: defaultsKey)
        }
    }
}

// MARK: - 角色编辑状态

@MainActor
final class OperatorStore: ObservableObject {
    @Published var operators: [OperatorRecord] = []
    @Published var selectedID: String?
    @Published var search: String = ""
    @Published var loaded = false

    var filtered: [OperatorRecord] {
        let q = search.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty else { return operators }
        return operators.filter {
            $0.id.lowercased().contains(q) || $0.name.lowercased().contains(q)
        }
    }

    func binding(for id: String) -> Binding<OperatorRecord>? {
        guard operators.contains(where: { $0.id == id }) else { return nil }
        return Binding(
            get: { self.operators.first(where: { $0.id == id }) ?? OperatorRecord(id: id, name: "") },
            set: { newValue in
                if let idx = self.operators.firstIndex(where: { $0.id == id }) {
                    self.operators[idx] = newValue
                }
            }
        )
    }

    func replace(with newOperators: [OperatorRecord]) {
        operators = newOperators
        loaded = true
        if selectedID == nil || !newOperators.contains(where: { $0.id == selectedID }) {
            selectedID = newOperators.first?.id
        }
    }
}
