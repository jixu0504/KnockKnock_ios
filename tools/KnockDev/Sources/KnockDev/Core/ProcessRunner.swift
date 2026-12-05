import Foundation

/// 一条子进程命令的执行结果。
struct CommandResult {
    let exitCode: Int32
    let stdout: String
    let stderr: String
    let timedOut: Bool

    var isSuccess: Bool { exitCode == 0 && !timedOut }

    /// 面向日志/UI 的简短摘要：成功给 stdout（若空给「完成」），失败给 stderr 末几行。
    var summary: String {
        if timedOut { return "命令超时（0s 内未返回）" }
        let out = stdout.trimmingCharacters(in: .whitespacesAndNewlines)
        if isSuccess {
            return out.isEmpty ? "完成" : out
        }
        let err = stderr.trimmingCharacters(in: .whitespacesAndNewlines)
        if err.isEmpty { return "退出码 \(exitCode)" }
        // stderr 摘要：最多取最后 8 行，避免刷屏
        let lines = err.split(separator: "\n", omittingEmptySubsequences: true)
        let tail = lines.suffix(8).joined(separator: "\n")
        return "退出码 \(exitCode)：\(tail)"
    }
}

/// 线程安全的输出缓冲（子进程 stdout/stderr 并发读取时使用）。
final class OutputBuffer {
    private let lock = NSLock()
    private var data = Data()

    func append(_ chunk: Data) {
        lock.lock(); defer { lock.unlock() }
        data.append(chunk)
    }

    var string: String {
        lock.lock(); defer { lock.unlock() }
        return String(decoding: data, as: UTF8.self)
    }
}

/// 可变标记（避免在并发闭包中直接捕获 var 触发并发检查告警）。
final class MutableFlag {
    private let lock = NSLock()
    private var _value = false
    var value: Bool {
        get { lock.lock(); defer { lock.unlock() }; return _value }
        set { lock.lock(); _value = newValue; lock.unlock() }
    }
}

enum ProcessRunner {
    /// 异步执行命令，带超时；stdout/stderr 分别并发读取以免管道写满阻塞。
    static func run(executable: String, arguments: [String], timeout: TimeInterval) async -> CommandResult {
        await withCheckedContinuation { (continuation: CheckedContinuation<CommandResult, Never>) in
            DispatchQueue.global(qos: .userInitiated).async {
                let process = Process()
                process.executableURL = URL(fileURLWithPath: executable)
                process.arguments = arguments

                let outPipe = Pipe()
                let errPipe = Pipe()
                process.standardOutput = outPipe
                process.standardError = errPipe

                let outBuf = OutputBuffer()
                let errBuf = OutputBuffer()
                let group = DispatchGroup()

                group.enter()
                DispatchQueue.global().async {
                    let d = outPipe.fileHandleForReading.readDataToEndOfFile()
                    outBuf.append(d)
                    group.leave()
                }
                group.enter()
                DispatchQueue.global().async {
                    let d = errPipe.fileHandleForReading.readDataToEndOfFile()
                    errBuf.append(d)
                    group.leave()
                }

                do {
                    try process.run()
                } catch {
                    group.wait()
                    continuation.resume(returning: CommandResult(
                        exitCode: -1,
                        stdout: "",
                        stderr: "无法启动进程 \(executable)：\(error.localizedDescription)",
                        timedOut: false
                    ))
                    return
                }

                let timedOut = MutableFlag()
                let timeoutItem = DispatchWorkItem {
                    if process.isRunning {
                        timedOut.value = true
                        process.terminate()
                    }
                }
                DispatchQueue.global().asyncAfter(deadline: .now() + timeout, execute: timeoutItem)

                process.waitUntilExit()
                timeoutItem.cancel()
                group.wait()

                continuation.resume(returning: CommandResult(
                    exitCode: process.terminationStatus,
                    stdout: outBuf.string,
                    stderr: errBuf.string,
                    timedOut: timedOut.value
                ))
            }
        }
    }
}
