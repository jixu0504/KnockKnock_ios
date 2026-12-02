//
//  FolderStoreMac.swift
//  macOS 侧同步目录实现（计划书 v1.1 §4.2 / §8.3 / §9；协议见 `FolderStore.swift`，签名不改）。
//
//  与 iOS 实现的差异（macOS 有 NSOpenPanel，沙盒下用 security-scoped bookmark）：
//  - 目录由 `NSOpenPanel(canChooseDirectories: true)` 让用户手选一次（iCloud Drive →「敲敲同步」）；
//  - security-scoped bookmark 用 `.withSecurityScope` 创建/解析，存 `UserDefaults`
//    `knock.syncFolder.bookmark.mac`（Swift 私有，不写任何 `sync_*` 设置键）；
//  - 每次访问严格 `startAccessingSecurityScopedResource()` / `defer stop`；
//  - 读写一律 `NSFileCoordinator`：写 `.forMerging`、读 `[]`、删 `.forDeleting`、替换 `.forReplacing`；
//  - 选目录时校验路径包含 `Mobile Documents`（iCloud Drive），否则提示重选（参考 P10）。
//
//  约束：只搬 `.jsonl` 与 `media/`，绝不放 `rhodes.db`（C4）；不解析行、不碰 SQLite（C1）。
//

#if os(macOS)
import AppKit
import Foundation
import Shared

/// macOS 同步目录（security-scoped bookmark + 协调读写）。
final class FolderStoreMac: FolderStore, FolderStoreUI {
    static let shared = FolderStoreMac()

    /// bookmark 在 `UserDefaults` 的键（Swift 私有持久化，不进 shared `SettingsBridge`）。
    static let bookmarkKey = "knock.syncFolder.bookmark.mac"

    private let defaults: UserDefaults
    private(set) var folderURL: URL?
    private(set) var lastError: MacFolderStoreError?

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        self.folderURL = Self.resolveBookmark(in: defaults)
    }

    // MARK: - 授权

    func ensureAuthorized() -> Bool {
        (try? withAuthorizedURL { _ in true }) ?? false
    }

    /// 协议要求的同步入口：已授权返回目录，否则 nil。引擎不弹 UI；重选入口见 `requestAccessInteractively()`。
    func requestAccess() -> URL? {
        guard ensureAuthorized() else { return nil }
        return resolvedFolderURL()
    }

    /// 记录用户选中的目录：校验在 iCloud Drive 内，取 security-scoped bookmark 并持久化。
    @discardableResult
    func setFolder(from url: URL) throws -> URL {
        guard url.path.contains("Mobile Documents") else {
            lastError = .notICloudDrive(url.path)
            throw MacFolderStoreError.notICloudDrive(url.path)
        }
        let accessing = url.startAccessingSecurityScopedResource()
        defer { if accessing { url.stopAccessingSecurityScopedResource() } }

        let data: Data
        do {
            data = try url.bookmarkData(
                options: .withSecurityScope,
                includingResourceValuesForKeys: nil,
                relativeTo: nil
            )
        } catch {
            lastError = .bookmarkFailed(error)
            throw MacFolderStoreError.bookmarkFailed(error)
        }
        defaults.set(data, forKey: Self.bookmarkKey)
        folderURL = url
        lastError = nil
        return url
    }

    func forgetFolder() {
        defaults.removeObject(forKey: Self.bookmarkKey)
        folderURL = nil
        lastError = nil
    }

    /// 设置页展示用：当前目录路径（未授权/解析失败时 nil）。
    var displayPath: String? { resolvedFolderURL()?.path }

    /// 用户取消 / 未建目录时设置页应展示的中文提示。
    var firstTimeHint: String {
        "请先在 iCloud 云盘（Mobile Documents）里新建「敲敲同步」文件夹，再回来选择"
    }

    /// 设置页按钮：弹 NSOpenPanel → 校验 iCloud 目录 → 持久化 bookmark。取消返回 nil。
    @MainActor
    func requestAccessInteractively() async -> URL? {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.allowsMultipleSelection = false
        panel.canCreateDirectories = true
        panel.prompt = "选择"
        panel.message = "请选择 iCloud 云盘中的「敲敲同步」文件夹"
        guard panel.runModal() == .OK, let url = panel.url else { return nil }
        return try? setFolder(from: url)
    }

    // MARK: - 文件访问

    func fileSize(of relativePath: String) -> Int64? {
        do {
            return try withAuthorizedURL { root -> Int64? in
                let url = try fileURL(for: relativePath, in: root)
                var size: Int64?
                var coordinationError: NSError?
                NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { target in
                    guard let attributes = try? FileManager.default.attributesOfItem(atPath: target.path),
                          let value = attributes[.size] as? NSNumber else { return }
                    size = value.int64Value
                }
                return coordinationError == nil ? size : nil
            }
        } catch {
            return nil
        }
    }

    func read(from relativePath: String, offset: Int64) -> Data? {
        guard offset >= 0 else { return nil }
        do {
            return try withAuthorizedURL { root -> Data? in
                let url = try fileURL(for: relativePath, in: root)
                var result: Data?
                var coordinationError: NSError?
                NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { target in
                    guard let attributes = try? FileManager.default.attributesOfItem(atPath: target.path),
                          let size = (attributes[.size] as? NSNumber)?.int64Value,
                          offset <= size,
                          let handle = try? FileHandle(forReadingFrom: target) else { return }
                    defer { try? handle.close() }
                    try? handle.seek(toOffset: UInt64(offset))
                    result = (try? handle.readToEnd()) ?? Data()
                }
                return coordinationError == nil ? result : nil
            }
        } catch {
            return nil
        }
    }

    func append(_ data: Data, to relativePath: String) throws {
        try withAuthorizedURL { root in
            let url = try fileURL(for: relativePath, in: root)
            try createParentDirectory(for: url, root: root)

            var coordinationError: NSError?
            var writeError: Error?
            NSFileCoordinator().coordinate(writingItemAt: url, options: .forMerging, error: &coordinationError) { target in
                do {
                    if !FileManager.default.fileExists(atPath: target.path) {
                        guard FileManager.default.createFile(atPath: target.path, contents: nil) else {
                            throw MacFolderStoreError.writeFailed(nil)
                        }
                    }
                    let handle = try FileHandle(forWritingTo: target)
                    defer { try? handle.close() }
                    try handle.seekToEnd()
                    try handle.write(contentsOf: data)
                    try handle.synchronize()
                } catch {
                    writeError = error
                }
            }
            if let coordinationError { throw MacFolderStoreError.coordinationFailed(coordinationError) }
            if let writeError { throw MacFolderStoreError.writeFailed(writeError) }
        }
    }

    func listFiles(prefix: String) -> [String] {
        do {
            return try withAuthorizedURL { root -> [String] in
                let directory = try fileURL(for: prefix, in: root)
                var names: [String] = []
                var coordinationError: NSError?
                NSFileCoordinator().coordinate(readingItemAt: directory, options: [], error: &coordinationError) { target in
                    names = ((try? FileManager.default.contentsOfDirectory(atPath: target.path)) ?? [])
                        .filter { !$0.hasPrefix(".") }
                }
                guard coordinationError == nil else { return [] }
                let base = Self.normalizedPrefix(prefix)
                return names.sorted().map { base + $0 }
            }
        } catch {
            return []
        }
    }

    func copyInto(url source: URL, as relativePath: String) throws {
        let sourceAccessing = source.startAccessingSecurityScopedResource()
        defer { if sourceAccessing { source.stopAccessingSecurityScopedResource() } }

        try withAuthorizedURL { root in
            let destination = try fileURL(for: relativePath, in: root)
            try createParentDirectory(for: destination, root: root)

            var readError: NSError?
            var writeError: NSError?
            var copyError: Error?
            NSFileCoordinator().coordinate(readingItemAt: source, options: [], error: &readError) { readable in
                NSFileCoordinator().coordinate(writingItemAt: destination, options: .forReplacing, error: &writeError) { writable in
                    do {
                        if FileManager.default.fileExists(atPath: writable.path) {
                            try FileManager.default.removeItem(at: writable)
                        }
                        try FileManager.default.copyItem(at: readable, to: writable)
                    } catch {
                        copyError = error
                    }
                }
            }
            if let readError { throw MacFolderStoreError.coordinationFailed(readError) }
            if let writeError { throw MacFolderStoreError.coordinationFailed(writeError) }
            if let copyError { throw MacFolderStoreError.writeFailed(copyError) }
        }
    }

    func remove(relativePath: String) throws {
        try withAuthorizedURL { root in
            let url = try fileURL(for: relativePath, in: root)
            var coordinationError: NSError?
            var removeError: Error?
            NSFileCoordinator().coordinate(writingItemAt: url, options: .forDeleting, error: &coordinationError) { target in
                do {
                    if FileManager.default.fileExists(atPath: target.path) {
                        try FileManager.default.removeItem(at: target)
                    }
                } catch {
                    removeError = error
                }
            }
            if let coordinationError { throw MacFolderStoreError.coordinationFailed(coordinationError) }
            if let removeError { throw MacFolderStoreError.writeFailed(removeError) }
        }
    }

    // MARK: - bookmark / 路径工具

    private func resolvedFolderURL() -> URL? {
        if let data = defaults.data(forKey: Self.bookmarkKey) {
            var stale = false
            if let url = try? URL(
                resolvingBookmarkData: data,
                options: .withSecurityScope,
                relativeTo: nil,
                bookmarkDataIsStale: &stale
            ) {
                if stale,
                   let refreshed = try? url.bookmarkData(
                       options: .withSecurityScope,
                       includingResourceValuesForKeys: nil,
                       relativeTo: nil
                   ) {
                    defaults.set(refreshed, forKey: Self.bookmarkKey)
                }
                return url
            }
            return nil
        }
        return folderURL
    }

    private static func resolveBookmark(in defaults: UserDefaults) -> URL? {
        guard let data = defaults.data(forKey: bookmarkKey) else { return nil }
        var stale = false
        return try? URL(
            resolvingBookmarkData: data,
            options: .withSecurityScope,
            relativeTo: nil,
            bookmarkDataIsStale: &stale
        )
    }

    private func withAuthorizedURL<T>(_ body: (URL) throws -> T) throws -> T {
        guard let url = resolvedFolderURL() else {
            lastError = .notAuthorized
            throw MacFolderStoreError.notAuthorized
        }
        let accessing = url.startAccessingSecurityScopedResource()
        defer { if accessing { url.stopAccessingSecurityScopedResource() } }
        guard accessing else {
            lastError = .notAuthorized
            throw MacFolderStoreError.notAuthorized
        }
        do {
            let value = try body(url)
            lastError = nil
            return value
        } catch let error as MacFolderStoreError {
            lastError = error
            throw error
        } catch {
            lastError = .writeFailed(error)
            throw MacFolderStoreError.writeFailed(error)
        }
    }

    private func fileURL(for relativePath: String, in root: URL) throws -> URL {
        guard !relativePath.hasPrefix("/") else { throw MacFolderStoreError.invalidPath(relativePath) }
        var url = root.standardizedFileURL
        for component in relativePath.split(separator: "/") {
            let part = String(component)
            guard part != "..", part != ".", !part.isEmpty else {
                throw MacFolderStoreError.invalidPath(relativePath)
            }
            url.appendPathComponent(part, isDirectory: false)
        }
        return url
    }

    private static func normalizedPrefix(_ prefix: String) -> String {
        let trimmed = prefix.hasPrefix("/") ? String(prefix.dropFirst()) : prefix
        guard !trimmed.isEmpty else { return "" }
        return trimmed.hasSuffix("/") ? trimmed : trimmed + "/"
    }

    private func createParentDirectory(for url: URL, root: URL) throws {
        let parent = url.deletingLastPathComponent()
        guard parent.standardizedFileURL.path != root.standardizedFileURL.path,
              !FileManager.default.fileExists(atPath: parent.path) else { return }

        var coordinationError: NSError?
        var creationError: Error?
        NSFileCoordinator().coordinate(writingItemAt: parent, options: [], error: &coordinationError) { target in
            do {
                try FileManager.default.createDirectory(at: target, withIntermediateDirectories: true)
            } catch {
                creationError = error
            }
        }
        if let coordinationError { throw MacFolderStoreError.coordinationFailed(coordinationError) }
        if let creationError { throw MacFolderStoreError.writeFailed(creationError) }
    }
}

/// macOS 同步目录错误（中文原因直接可展示；不阻塞聊天，只在设置页报错）。
enum MacFolderStoreError: LocalizedError {
    case notAuthorized
    case invalidPath(String)
    /// 选中的目录不在 iCloud Drive（缺 `Mobile Documents`）——同步只在单机生效，必须提示重选。
    case notICloudDrive(String)
    case bookmarkFailed(Error)
    case coordinationFailed(Error)
    case writeFailed(Error?)

    var errorDescription: String? {
        switch self {
        case .notAuthorized:
            return "同步目录尚未授权，请在设置页重新选择「敲敲同步」文件夹"
        case .invalidPath(let path):
            return "同步目录路径不合法：\(path)"
        case .notICloudDrive:
            return "请选择 iCloud 云盘（Mobile Documents）中的「敲敲同步」文件夹，否则只能单机同步"
        case .bookmarkFailed:
            return "同步目录已失效（可能被删除或 iCloud 云盘被关闭），请重新选择"
        case .coordinationFailed:
            return "同步目录暂时被占用，请稍后重试"
        case .writeFailed(let error):
            return "写入同步目录失败：\(Self.describe(error))"
        }
    }

    private static func describe(_ error: Error?) -> String {
        guard let error = error as NSError? else { return "未知原因" }
        switch error.code {
        case NSFileWriteNoPermissionError, NSFileReadNoPermissionError:
            return "没有写入权限"
        case NSFileWriteOutOfSpaceError:
            return "iCloud 空间不足"
        case NSFileNoSuchFileError, NSFileReadNoSuchFileError:
            return "文件不存在"
        default:
            return error.localizedDescription
        }
    }
}

// MARK: - Kotlin 引擎接口适配

/// 把 `FolderStoreMac` 交给 Kotlin `SyncEngine.run(store:)` 用的薄适配器。
/// 名字带 `Kotlin` 且用 `Mac` 前缀，避免与 iOS 的 `FolderStoreIosKotlinBridge` 符号冲突。
/// `copyInto` 因 ObjC 的 `copy` 前缀规则导出为 `doCopyInto(absolutePath:relativePath:)`。
final class FolderStoreMacKotlinBridge: NSObject, SyncFolderStore {
    static let shared = FolderStoreMacKotlinBridge(store: .shared)

    private let store: FolderStoreMac

    init(store: FolderStoreMac) {
        self.store = store
    }

    func ensureAuthorized() -> Bool { store.ensureAuthorized() }

    func requestAccess() -> String? { store.requestAccess()?.path }

    func fileSize(relativePath: String) -> Int64 { store.fileSize(of: relativePath) ?? -1 }

    func read(relativePath: String, offset: Int64) -> Data? {
        store.read(from: relativePath, offset: offset)
    }

    func append(relativePath: String, data: Data) -> String? {
        do {
            try store.append(data, to: relativePath)
            return nil
        } catch {
            return Self.describe(error)
        }
    }

    func listFiles(prefix: String) -> [String] { store.listFiles(prefix: prefix) }

    func doCopyInto(absolutePath: String, relativePath: String) -> String? {
        do {
            try store.copyInto(url: URL(fileURLWithPath: absolutePath), as: relativePath)
            return nil
        } catch {
            return Self.describe(error)
        }
    }

    func remove(relativePath: String) -> String? {
        do {
            try store.remove(relativePath: relativePath)
            return nil
        } catch {
            return Self.describe(error)
        }
    }

    func readAll(relativePath: String) -> Data? {
        store.read(from: relativePath, offset: 0)
    }

    private static func describe(_ error: Error) -> String {
        (error as? LocalizedError)?.errorDescription ?? error.localizedDescription
    }
}
#endif
