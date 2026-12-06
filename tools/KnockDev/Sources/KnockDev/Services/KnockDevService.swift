import Foundation

/// 高层业务流：把「写本地临时 JSON → copy to inbox → process launch --dev-apply
/// → copy from out/xxx.json → 解析」串起来，并全程写日志。
@MainActor
final class KnockDevService {
    static let shared = KnockDevService()
    private init() {}

    private let devicectl = DevicectlService.shared

    private var inboxPath: String { devicectl.inboxDir }
    private var outPath: String { devicectl.outDir }

    func remoteInbox(_ name: String) -> String { "\(inboxPath)/\(name)" }
    func remoteOut(_ name: String) -> String { "\(outPath)/\(name)" }


    /// 把 devicectl 的原始错误翻译成人话（锁屏/未安装/连接中断是最常见的三类）。
    func friendlyHint(_ summary: String) -> String {
        let lowered = summary.lowercased()
        if lowered.contains("locked") || summary.contains("解锁") {
            return "iPhone 已锁屏或休眠：请唤醒并解锁手机后重试（建议把「设置 → 显示与亮度 → 自动锁定」调长，或插电保持亮屏）。"
        }
        if lowered.contains("not found") || lowered.contains("no such") || lowered.contains("未找到") {
            return "未找到敲敲 App：请先在手机上安装 Debug 构建（含 DevInboxBridge 的 0.6.0+）。"
        }
        if lowered.contains("connection") && lowered.contains("lost") {
            return "与设备的连接中断：请重新插拔数据线，或在 Xcode「设备」里重新配对。"
        }
        return summary
    }

    // MARK: 临时目录

    private func makeTempFile(name: String, data: Data) throws -> URL {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("KnockDev", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent(name)
        try data.write(to: url)
        return url
    }

    // MARK: 通用：推送一个文件到 inbox

    @discardableResult
    func pushFile(data: Data, fileName: String, device: DeviceInfo, log: LogStore) async -> Bool {
        guard data.count <= 8 * 1024 * 1024 else {
            log.error("\(fileName) 超过 8MB 上限（\(data.count) 字节）")
            return false
        }
        let local: URL
        do { local = try makeTempFile(name: fileName, data: data) }
        catch {
            log.error("写临时文件失败：\(error.localizedDescription)")
            return false
        }
        let remote = remoteInbox(fileName)
        log.command("devicectl device copy to --device \(device.deviceArgument) … --source \(fileName) --destination \(remote)")
        let r = await devicectl.copyTo(device: device, localURL: local, remotePath: remote)
        try? FileManager.default.removeItem(at: local)
        if r.isSuccess {
            log.success("已推送到 inbox/\(fileName)（\(data.count) 字节）")
            return true
        } else {
            log.error("推送 \(fileName) 失败：\(r.summary)")
            return false
        }
    }

    // MARK: 通用：触发 --dev-apply 并拉结果

    func applyChanges(device: DeviceInfo, log: LogStore) async -> DevApplyResult? {
        log.command("devicectl device process launch --terminate-existing --device \(device.deviceArgument) \(devicectl.bundleID) --dev-apply")
        let launchedAtMs = Int64(Date().timeIntervalSince1970 * 1000)
        let launchResult = await devicectl.launch(device: device, arguments: ["--dev-apply"])
        if !launchResult.isSuccess {
            log.error("启动 --dev-apply 失败：\(friendlyHint(launchResult.summary))")
            return nil
        }
        log.info("已触发 --dev-apply，等待 iOS 处理并回写结果…")
        return await pullApplyResult(device: device, log: log, minAppliedAtMs: launchedAtMs)
    }

    /// 轮询拉取 out/dev_apply_result.json（最多约 20s）。
    func pullApplyResult(device: DeviceInfo, log: LogStore, maxAttempts: Int = 20, minAppliedAtMs: Int64 = 0) async -> DevApplyResult? {
        let name = "dev_apply_result.json"
        // 先给 App 一点时间写文件
        try? await Task.sleep(nanoseconds: 1_500_000_000)
        for attempt in 1...maxAttempts {
            let local = FileManager.default.temporaryDirectory
                .appendingPathComponent("knockdev-\(name)")
            let r = await devicectl.copyFrom(
                device: device,
                remotePath: remoteOut(name),
                localURL: local
            )
            if r.isSuccess,
               let data = try? Data(contentsOf: local),
               !data.isEmpty,
               let result = try? DevApplyResult.parse(data),
               (result.appliedAt ?? 0) >= minAppliedAtMs {
                try? FileManager.default.removeItem(at: local)
                log.success("已拉取 out/\(name)（第 \(attempt) 次尝试）")
                for line in result.summaryLines {
                    log.log(line, level: result.isOK ? .success : .error)
                }
                return result
            }
            try? await Task.sleep(nanoseconds: 1_000_000_000)
        }
        log.error("多次尝试仍无法拉取 out/dev_apply_result.json（请确认 iOS 端已实现 DevInboxBridge 且为 DEBUG 构建）")
        return nil
    }

    // MARK: 人设

    /// 推送 operators.json 并应用。
    func pushOperators(_ operators: [OperatorRecord], device: DeviceInfo, log: LogStore) async -> DevApplyResult? {
        guard !operators.isEmpty else {
            log.warn("没有可推送的角色")
            return nil
        }
        let root: [String: Any] = ["version": 1, "operators": operators.map { $0.jsonObject }]
        let data: Data
        do {
            data = try JSONSerialization.data(withJSONObject: root, options: [.prettyPrinted, .sortedKeys])
        } catch {
            log.error("序列化 operators.json 失败：\(error.localizedDescription)")
            return nil
        }
        guard await pushFile(data: data, fileName: "operators.json", device: device, log: log) else {
            return nil
        }
        return await applyChanges(device: device, log: log)
    }

    /// 导出角色全量：launch --dev-export-operators → 拉 out/operators_export.json。
    func exportOperators(device: DeviceInfo, log: LogStore) async -> Data? {
        log.command("devicectl device process launch --device \(device.deviceArgument) \(devicectl.bundleID) --dev-export-operators")
        let launchedAtMs = Int64(Date().timeIntervalSince1970 * 1000)
        let launchResult = await devicectl.launch(device: device, arguments: ["--dev-export-operators"])
        if !launchResult.isSuccess {
            log.error("启动 --dev-export-operators 失败：\(friendlyHint(launchResult.summary))")
            return nil
        }
        log.info("已触发导出，等待 out/operators_export.json…")
        return await pullFile(
            device: device, log: log,
            remoteName: "operators_export.json", initialDelay: 1.5, maxAttempts: 20
        )
    }

    // MARK: 语言指纹

    /// 推送 plf_samples.json 并应用。
    func pushPlfSamples(jsonText: String, device: DeviceInfo, log: LogStore) async -> DevApplyResult? {
        guard let data = jsonText.data(using: .utf8), !data.isEmpty else {
            log.error("指纹 JSON 为空")
            return nil
        }
        // 基本校验
        if (try? JSONSerialization.jsonObject(with: data)) == nil {
            log.error("指纹 JSON 不是合法 JSON")
            return nil
        }
        guard await pushFile(data: data, fileName: "plf_samples.json", device: device, log: log) else {
            return nil
        }
        return await applyChanges(device: device, log: log)
    }

    /// 导出画像：launch --dev-export-plf → 拉 out/plf_export.json（原样返回）。
    func exportPlf(device: DeviceInfo, log: LogStore) async -> Data? {
        log.command("devicectl device process launch --device \(device.deviceArgument) \(devicectl.bundleID) --dev-export-plf")
        let launchedAtMs = Int64(Date().timeIntervalSince1970 * 1000)
        let launchResult = await devicectl.launch(device: device, arguments: ["--dev-export-plf"])
        if !launchResult.isSuccess {
            log.error("启动 --dev-export-plf 失败：\(friendlyHint(launchResult.summary))")
            return nil
        }
        log.info("已触发导出，等待 out/plf_export.json…")
        return await pullFile(
            device: device, log: log,
            remoteName: "plf_export.json", initialDelay: 1.5, maxAttempts: 25
        )
    }

    // MARK: 通用拉取（轮询）

    func pullFile(
        device: DeviceInfo,
        log: LogStore,
        remoteName: String,
        initialDelay: TimeInterval = 1.5,
        maxAttempts: Int = 20
    ) async -> Data? {
        if initialDelay > 0 {
            try? await Task.sleep(nanoseconds: UInt64(initialDelay * 1_000_000_000))
        }
        let local = FileManager.default.temporaryDirectory
            .appendingPathComponent("knockdev-pull-\(remoteName)")
        for attempt in 1...maxAttempts {
            let r = await devicectl.copyFrom(
                device: device,
                remotePath: remoteOut(remoteName),
                localURL: local
            )
            if r.isSuccess, let data = try? Data(contentsOf: local), !data.isEmpty {
                // 若是 JSON，确保可解析
                if remoteName.hasSuffix(".json"),
                   (try? JSONSerialization.jsonObject(with: data)) == nil {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    continue
                }
                try? FileManager.default.removeItem(at: local)
                log.success("已拉取 out/\(remoteName)（\(data.count) 字节，第 \(attempt) 次）")
                return data
            }
            try? await Task.sleep(nanoseconds: 1_000_000_000)
        }
        log.error("无法拉取 out/\(remoteName)（请确认 iOS 端接口已就绪）")
        return nil
    }

    // MARK: 快捷启动

    @discardableResult
    func launchWithArguments(_ arguments: [String], device: DeviceInfo, log: LogStore) async -> Bool {
        let argText = arguments.isEmpty ? "（无参数）" : arguments.joined(separator: " ")
        log.command("devicectl device process launch --device \(device.deviceArgument) \(devicectl.bundleID) -- \(argText)")
        let r = await devicectl.launch(device: device, arguments: arguments)
        if r.isSuccess {
            log.success("已启动：\(argText)")
            return true
        } else {
            log.error("启动失败：\(r.summary)")
            return false
        }
    }

    // MARK: 截图

    func screenshot(device: DeviceInfo, log: LogStore) async -> URL? {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("KnockDev", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let dest = dir.appendingPathComponent("screenshot-\(Int(Date().timeIntervalSince1970)).png")
        log.command("devicectl device capture screenshot --device \(device.deviceArgument) --destination \(dest.lastPathComponent)")
        let r = await devicectl.screenshot(device: device, destination: dest)
        if r.isSuccess && FileManager.default.fileExists(atPath: dest.path) {
            log.success("截图完成：\(dest.path)")
            return dest
        }
        log.error("截图失败：\(r.summary)")
        return nil
    }

    // MARK: 安装

    func install(appPath: String, device: DeviceInfo, log: LogStore) async -> Bool {
        log.command("devicectl device install app --device \(device.deviceArgument) \(appPath)")
        let r = await devicectl.installApp(device: device, appPath: appPath)
        if r.isSuccess {
            log.success("安装成功：\(URL(fileURLWithPath: appPath).lastPathComponent)")
            return true
        }
        log.error("安装失败：\(r.summary)")
        return false
    }
}
