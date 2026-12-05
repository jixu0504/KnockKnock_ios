import Foundation

enum DevicectlError: LocalizedError {
    case commandFailed(String)
    case emptyOutput
    case invalidJSON(String)

    var errorDescription: String? {
        switch self {
        case .commandFailed(let s): return s
        case .emptyOutput: return "命令无输出"
        case .invalidJSON(let s): return "JSON 解析失败：\(s)"
        }
    }
}

/// 封装 `xcrun devicectl`：
/// - 启动时用 `xcrun -f devicectl` 解析绝对路径；失败回退 `/usr/bin/xcrun devicectl`
/// - 所有命令异步执行、默认 60s 超时
/// - 统一返回 CommandResult（含 stderr 摘要）
final class DevicectlService {
    static let shared = DevicectlService()
    private init() {}

    /// 契约固定的目标 App。
    let bundleID = "com.xsbcjx.knockknock"
    let appDataDomain = "appDataContainer"
    let inboxDir = "Documents/KnockDev/inbox"
    let outDir = "Documents/KnockDev/out"

    /// 同步的路径缓存（把锁封装在非 async 方法里，避免异步上下文直接加锁）。
    private final class PathCache {
        private let lock = NSLock()
        private var value: String?
        func get() -> String? { lock.lock(); defer { lock.unlock() }; return value }
        func set(_ v: String) { lock.lock(); value = v; lock.unlock() }
    }
    private let pathCache = PathCache()

    // MARK: 路径解析

    /// 解析 devicectl 可执行文件绝对路径。返回 true 表示是 devicectl 本体（否则返回的是 xcrun）。
    private func resolveExecutable() async -> (path: String, isDevicectlBinary: Bool) {
        if let p = pathCache.get() {
            return (p, p.hasSuffix("/devicectl"))
        }

        let r = await ProcessRunner.run(executable: "/usr/bin/xcrun", arguments: ["-f", "devicectl"], timeout: 20)
        let out = r.stdout.trimmingCharacters(in: .whitespacesAndNewlines)
        if r.isSuccess, !out.isEmpty, FileManager.default.isExecutableFile(atPath: out) {
            pathCache.set(out)
            return (out, true)
        }
        // 回退：直接调用 xcrun，并补上 devicectl 子命令
        return ("/usr/bin/xcrun", false)
    }

    /// 实际执行 devicectl 子命令（args 不含 "devicectl"）。
    private func run(_ args: [String], timeout: TimeInterval = 60) async -> CommandResult {
        let (path, isBinary) = await resolveExecutable()
        if isBinary {
            return await ProcessRunner.run(executable: path, arguments: args, timeout: timeout)
        } else {
            return await ProcessRunner.run(executable: path, arguments: ["devicectl"] + args, timeout: timeout)
        }
    }

    // MARK: 设备

    func listDevices() async -> Result<[DeviceInfo], Error> {
        let tmp = FileManager.default.temporaryDirectory
            .appendingPathComponent("knockdev-devices-\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: tmp) }

        let r = await run(["list", "devices", "--json-output", tmp.path], timeout: 60)
        guard r.isSuccess else { return .failure(DevicectlError.commandFailed(r.summary)) }
        do {
            let data = try Data(contentsOf: tmp)
            let devices = try DeviceInfo.parseList(data)
            return .success(devices)
        } catch {
            return .failure(DevicectlError.invalidJSON(error.localizedDescription))
        }
    }

    // MARK: 文件传输

    func copyTo(device: DeviceInfo, localURL: URL, remotePath: String) async -> CommandResult {
        await run([
            "device", "copy", "to",
            "--device", device.deviceArgument,
            "--domain-type", appDataDomain,
            "--domain-identifier", bundleID,
            "--source", localURL.path,
            "--destination", remotePath
        ], timeout: 60)
    }

    func copyFrom(device: DeviceInfo, remotePath: String, localURL: URL) async -> CommandResult {
        try? FileManager.default.removeItem(at: localURL)
        return await run([
            "device", "copy", "from",
            "--device", device.deviceArgument,
            "--domain-type", appDataDomain,
            "--domain-identifier", bundleID,
            "--source", remotePath,
            "--destination", localURL.path
        ], timeout: 60)
    }

    // MARK: 启动

    /// 启动目标 App 并附带命令行参数（如 --dev-apply）。
    /// 使用 `--` 分隔，避免 `--dev-apply` 被 devicectl 自身解析。
    func launch(device: DeviceInfo, arguments: [String], console: Bool = false) async -> CommandResult {
        var args = ["device", "process", "launch", "--device", device.deviceArgument]
        if console { args.append("--console") }
        args.append(bundleID)
        if !arguments.isEmpty {
            // 实测 devicectl 对 bundle 之后的参数原样透传，无需 `--`（加 `--` 反而可能被当作参数）。
            args.append(contentsOf: arguments)
        }
        return await run(args, timeout: console ? 25 : 60)
    }

    /// 结束目标 App（`--dev-apply` 等启动参数只在冷启动生效；不先结束则新参数到不了进程）。
    func terminate(device: DeviceInfo) async -> CommandResult {
        await run(["device", "process", "terminate", "--device", device.deviceArgument, bundleID], timeout: 25)
    }

    // MARK: 截图

    func screenshot(device: DeviceInfo, destination: URL) async -> CommandResult {
        try? FileManager.default.removeItem(at: destination)
        return await run([
            "device", "capture", "screenshot",
            "--device", device.deviceArgument,
            "--destination", destination.path
        ], timeout: 60)
    }

    // MARK: 安装

    func installApp(device: DeviceInfo, appPath: String) async -> CommandResult {
        await run([
            "device", "install", "app",
            "--device", device.deviceArgument,
            appPath
        ], timeout: 60)
    }
}
