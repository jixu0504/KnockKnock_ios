//
//  FolderStoreIos.swift
//  iOS 侧同步目录实现（计划书 v1.1 §4.2 / §9；协议见 `FolderStore.swift`，签名不改）。
//
//  与 Mac 实现的**根本差异**（iOS 没有 NSOpenPanel，也没有 iCloud 容器）：
//  - 目录只能由 `UIDocumentPickerViewController(forOpeningContentTypes: [.folder], asCopy: false)`
//    让用户手选一次（iCloud 云盘 →「敲敲同步」），随后靠 **security-scoped bookmark** 长期访问；
//  - bookmark 以 `Data` 存进 `UserDefaults`（iOS 不需要额外 entitlement，也不需要
//    `withSecurityScope` 选项 —— 该选项只在 macOS 存在）；
//  - 每次访问严格 `startAccessingSecurityScopedResource()` / `defer stop`，返回值 false 即视为
//    授权失效（免费签名 7 天重签后可能出现，见 §9.3）；
//  - 文件读写一律包在 `NSFileCoordinator` 里：写用 `.forMerging`（与 iCloud file provider 共存），
//    读用 `[]`，删除用 `.forDeleting`，整体替换用 `.forReplacing`。
//
//  约束：
//  - 只搬 `.jsonl` 与 `media/`，**绝不放 `rhodes.db`**（C4）；本文件不解析行、不碰 SQLite；
//  - 不新增设置键：bookmark 属于 Swift 侧私有持久化，键名 `knock.syncFolder.bookmark.ios`，
//    与核心 agent 定义的 `sync_*` 设置键无关（也不写 `sync_*`）。
//

#if os(iOS)
import Foundation
import Shared

/// iOS 同步目录（security-scoped bookmark + 协调读写）。
final class FolderStoreIos: FolderStore {
    static let shared = FolderStoreIos()

    /// bookmark 在 `UserDefaults` 的键（Swift 私有持久化，不进 shared `SettingsBridge`）。
    static let bookmarkKey = "knock.syncFolder.bookmark.ios"

    private let defaults: UserDefaults

    /// 最近一次解析 / 选中的目录（未持久化时可能为 nil）。
    private(set) var folderURL: URL?

    /// 最近一次失败原因（给设置页展示中文原因，不阻塞聊天路径）。
    private(set) var lastError: IosFolderStoreError?

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        self.folderURL = Self.resolveBookmark(in: defaults)
    }

    // MARK: - 授权

    func ensureAuthorized() -> Bool {
        (try? withAuthorizedURL { _ in true }) ?? false
    }

    /// 协议要求的同步入口：已授权返回目录，否则 nil。
    /// iOS 只能在用户手势中弹 Document Picker，因此**设置页请走 `requestAccessInteractively()`**
    /// （见 `IosFolderPicker.swift`），本方法不主动呈现任何 UI。
    func requestAccess() -> URL? {
        guard ensureAuthorized() else { return nil }
        return resolvedFolderURL()
    }

    /// 记录用户选中的目录：取 bookmark 并持久化。
    @discardableResult
    func setFolder(from url: URL) throws -> URL {
        let accessing = url.startAccessingSecurityScopedResource()
        defer { if accessing { url.stopAccessingSecurityScopedResource() } }

        let data: Data
        do {
            data = try url.bookmarkData(options: [], includingResourceValuesForKeys: nil, relativeTo: nil)
        } catch {
            lastError = .bookmarkFailed(error)
            throw IosFolderStoreError.bookmarkFailed(error)
        }
        defaults.set(data, forKey: Self.bookmarkKey)
        folderURL = url
        lastError = nil
        return url
    }

    /// 忘记当前目录（用户重选或排查授权失效用）。
    func forgetFolder() {
        defaults.removeObject(forKey: Self.bookmarkKey)
        folderURL = nil
        lastError = nil
    }

    /// 设置页展示用：当前目录路径（未授权/解析失败时 nil）。
    var displayPath: String? {
        resolvedFolderURL()?.path
    }

    // MARK: - 文件访问

    func fileSize(of relativePath: String) -> Int64? {
        do {
            return try withAuthorizedURL { root -> Int64? in
                let url = try fileURL(for: relativePath, in: root)
                var size: Int64?
                var coordinationError: NSError?
                NSFileCoordinator().coordinate(
                    readingItemAt: url,
                    options: [],
                    error: &coordinationError
                ) { target in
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

    /// 从字节偏移读取到文件末尾。
    ///
    /// - 文件不存在 / 无权限 → nil；
    /// - `offset == size` → 空 `Data`（无新内容）；
    /// - `offset > size`（文件被替换或缩短）→ nil，由同步引擎把游标归零全量重读（§5.4）。
    func read(from relativePath: String, offset: Int64) -> Data? {
        guard offset >= 0 else { return nil }
        do {
            return try withAuthorizedURL { root -> Data? in
                let url = try fileURL(for: relativePath, in: root)
                var result: Data?
                var coordinationError: NSError?
                NSFileCoordinator().coordinate(
                    readingItemAt: url,
                    options: [],
                    error: &coordinationError
                ) { target in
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

    /// 追加写入（文件不足则新建；自动补 `media/` 等父目录）。
    func append(_ data: Data, to relativePath: String) throws {
        try withAuthorizedURL { root in
            let url = try fileURL(for: relativePath, in: root)
            try createParentDirectory(for: url, root: root)

            var coordinationError: NSError?
            var writeError: Error?
            NSFileCoordinator().coordinate(
                writingItemAt: url,
                options: .forMerging,
                error: &coordinationError
            ) { target in
                do {
                    if !FileManager.default.fileExists(atPath: target.path) {
                        guard FileManager.default.createFile(atPath: target.path, contents: nil) else {
                            throw IosFolderStoreError.writeFailed(nil)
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
            if let coordinationError { throw IosFolderStoreError.coordinationFailed(coordinationError) }
            if let writeError { throw IosFolderStoreError.writeFailed(writeError) }
        }
    }

    /// 列目录（前缀相对路径，如 `""` → 根、`"media/"` → 媒体目录）。
    func listFiles(prefix: String) -> [String] {
        do {
            return try withAuthorizedURL { root -> [String] in
                let directory = try fileURL(for: prefix, in: root)
                var names: [String] = []
                var coordinationError: NSError?
                NSFileCoordinator().coordinate(
                    readingItemAt: directory,
                    options: [],
                    error: &coordinationError
                ) { target in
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

    /// 把外部文件（可能是用户选区，security-scoped）拷入同步目录。
    func copyInto(url source: URL, as relativePath: String) throws {
        let sourceAccessing = source.startAccessingSecurityScopedResource()
        defer { if sourceAccessing { source.stopAccessingSecurityScopedResource() } }

        try withAuthorizedURL { root in
            let destination = try fileURL(for: relativePath, in: root)
            try createParentDirectory(for: destination, root: root)

            var readError: NSError?
            var writeError: NSError?
            var copyError: Error?
            NSFileCoordinator().coordinate(
                readingItemAt: source,
                options: [],
                error: &readError
            ) { readable in
                NSFileCoordinator().coordinate(
                    writingItemAt: destination,
                    options: .forReplacing,
                    error: &writeError
                ) { writable in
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
            if let readError { throw IosFolderStoreError.coordinationFailed(readError) }
            if let writeError { throw IosFolderStoreError.coordinationFailed(writeError) }
            if let copyError { throw IosFolderStoreError.writeFailed(copyError) }
        }
    }

    /// 删除同步目录内的一个文件（不存在视为成功，便于重试幂等）。
    func remove(relativePath: String) throws {
        try withAuthorizedURL { root in
            let url = try fileURL(for: relativePath, in: root)
            var coordinationError: NSError?
            var removeError: Error?
            NSFileCoordinator().coordinate(
                writingItemAt: url,
                options: .forDeleting,
                error: &coordinationError
            ) { target in
                do {
                    if FileManager.default.fileExists(atPath: target.path) {
                        try FileManager.default.removeItem(at: target)
                    }
                } catch {
                    removeError = error
                }
            }
            if let coordinationError { throw IosFolderStoreError.coordinationFailed(coordinationError) }
            if let removeError { throw IosFolderStoreError.writeFailed(removeError) }
        }
    }

    // MARK: - bookmark / 路径工具

    /// 解析 bookmark（过期时静默续期；解析失败 = 未授权）。
    private func resolvedFolderURL() -> URL? {
        if let data = defaults.data(forKey: Self.bookmarkKey) {
            var stale = false
            if let url = try? URL(
                resolvingBookmarkData: data,
                options: [],
                relativeTo: nil,
                bookmarkDataIsStale: &stale
            ) {
                if stale,
                   let refreshed = try? url.bookmarkData(
                       options: [],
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
            options: [],
            relativeTo: nil,
            bookmarkDataIsStale: &stale
        )
    }

    /// 授权访问的统一入口：无 bookmark / `startAccessing` 返回 false 一律 `notAuthorized`。
    private func withAuthorizedURL<T>(_ body: (URL) throws -> T) throws -> T {
        guard let url = resolvedFolderURL() else {
            lastError = .notAuthorized
            throw IosFolderStoreError.notAuthorized
        }
        let accessing = url.startAccessingSecurityScopedResource()
        defer { if accessing { url.stopAccessingSecurityScopedResource() } }
        guard accessing else {
            lastError = .notAuthorized
            throw IosFolderStoreError.notAuthorized
        }
        do {
            let value = try body(url)
            lastError = nil
            return value
        } catch let error as IosFolderStoreError {
            lastError = error
            throw error
        } catch {
            lastError = .writeFailed(error)
            throw IosFolderStoreError.writeFailed(error)
        }
    }

    /// 相对路径 → 绝对 URL；拒绝越出同步目录（`..` / 绝对路径）。
    private func fileURL(for relativePath: String, in root: URL) throws -> URL {
        guard !relativePath.hasPrefix("/") else {
            throw IosFolderStoreError.invalidPath(relativePath)
        }
        var url = root.standardizedFileURL
        for component in relativePath.split(separator: "/") {
            let part = String(component)
            guard part != "..", part != ".", !part.isEmpty else {
                throw IosFolderStoreError.invalidPath(relativePath)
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

    /// 目标文件所在子目录（如 `media/`）不存在时按需建；根目录不建、不写任何额外文件。
    private func createParentDirectory(for url: URL, root: URL) throws {
        let parent = url.deletingLastPathComponent()
        guard parent.standardizedFileURL.path != root.standardizedFileURL.path,
              !FileManager.default.fileExists(atPath: parent.path) else { return }

        var coordinationError: NSError?
        var creationError: Error?
        NSFileCoordinator().coordinate(
            writingItemAt: parent,
            options: [],
            error: &coordinationError
        ) { target in
            do {
                try FileManager.default.createDirectory(at: target, withIntermediateDirectories: true)
            } catch {
                creationError = error
            }
        }
        if let coordinationError { throw IosFolderStoreError.coordinationFailed(coordinationError) }
        if let creationError { throw IosFolderStoreError.writeFailed(creationError) }
    }
}

/// iOS 侧的目录错误（中文原因直接可展示；不阻塞聊天路径，只在设置页报错）。
enum IosFolderStoreError: LocalizedError {
    /// 未选目录 / bookmark 解析失败 / `startAccessingSecurityScopedResource` 返回 false。
    case notAuthorized
    /// 相对路径非法（越出同步目录）。
    case invalidPath(String)
    /// bookmark 取不到（目录被删、iCloud 关闭等）。
    case bookmarkFailed(Error)
    /// `NSFileCoordinator` 报错（与 iCloud file provider 抢文件等）。
    case coordinationFailed(Error)
    /// 写 / 拷 / 删失败（`NSFileWriteNoPermission`、`NSFileWriteOutOfSpace` 等）。
    case writeFailed(Error?)

    var errorDescription: String? {
        switch self {
        case .notAuthorized:
            return "同步目录尚未授权，请在设置页重新选择「敲敲同步」文件夹"
        case .invalidPath(let path):
            return "同步目录路径不合法：\(path)"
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

/// 把 `FolderStoreIos` 交给 Kotlin `SyncEngine.run(store:)` 用的薄适配器。
///
/// 两个接口签名不同、不能由同一个类型同时满足：
/// - Swift 的 `FolderStore`（本目录 `FolderStore.swift`）是 UI 侧视图契约：`requestAccess() -> URL?`；
/// - Kotlin 的 `SyncFolderStore`（`sync/FolderStore.kt`）是引擎契约：错误以 `String?` 返回、
///   文件不存在用 `-1`、`requestAccess()` 返回 `String?`。
///
/// 名字里带 `Kotlin` 以免与 Mac 侧适配器混淆；`copyInto` 因 ObjC 的 `copy` 前缀规则导出为
/// `doCopyInto(absolutePath:relativePath:)`。
final class FolderStoreIosKotlinBridge: NSObject, SyncFolderStore {
    static let shared = FolderStoreIosKotlinBridge(store: .shared)

    private let store: FolderStoreIos

    init(store: FolderStoreIos) {
        self.store = store
    }

    func ensureAuthorized() -> Bool { store.ensureAuthorized() }

    /// 引擎不会弹 UI：已授权时返回目录路径，否则 nil（重选入口在设置页）。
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