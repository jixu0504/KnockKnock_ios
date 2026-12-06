import Foundation
import AppKit

/// 无头自检（`--selftest`）：设备枚举 → 导出角色 → 原样推回 → 打印结果后退出。
/// 用途：CI / 无人工点击时验证 devicectl 通路（不改变任何角色数据）。
@MainActor
func runKnockDevSelfTest(devices: DeviceStore) async {
    guard ProcessInfo.processInfo.arguments.contains("--selftest") else { return }
    func emit(_ line: String) {
        FileHandle.standardOutput.write(Data((line + "\n").utf8))
    }
    emit("SELFTEST start")
    guard let device = devices.selectedDevice ?? devices.devices.first else {
        emit("SELFTEST FAIL no-device")
        NSApp.terminate(nil)
        return
    }
    emit("SELFTEST device=\(device.name) udid=\(device.udid)")
    let log = LogStore()
    let service = KnockDevService.shared
    guard let data = await service.exportOperators(device: device, log: log) else {
        emit("SELFTEST FAIL export")
        emit(log.plainText)
        NSApp.terminate(nil)
        return
    }
    guard let parsed = try? OperatorRecord.parseExport(data) else {
        emit("SELFTEST FAIL parse")
        emit(log.plainText)
        NSApp.terminate(nil)
        return
    }
    emit("SELFTEST export ok operators=\(parsed.count)")
    if let result = await service.pushOperators(parsed, device: device, log: log) {
        emit("SELFTEST apply ok=\(result.isOK) operatorsUpdated=\(result.operatorsUpdated ?? -1)")
    } else {
        emit("SELFTEST apply FAIL")
    }
    emit(log.plainText)
    emit("SELFTEST done")
    NSApp.terminate(nil)
}
