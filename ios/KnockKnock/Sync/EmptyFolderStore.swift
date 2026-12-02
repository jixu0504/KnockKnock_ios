//
//  EmptyFolderStore.swift
//  两端共用的空实现（计划书 v1.1 §4.2 / P6）。
//
//  本阶段没有同步目录：`ensureAuthorized` 恒 false、`requestAccess` 恒 nil，
//  其余方法一律「不存在 / 不可写」，**不建目录、不写盘**。
//  将来 macOS 实现（`MacFolderStore`）替换本类型即可，调用方不改。
//

import Foundation

/// 未接入同步时的占位实现：任何访问都视为「没有授权」。
struct EmptyFolderStore: FolderStore {
    func ensureAuthorized() -> Bool { false }

    func requestAccess() -> URL? { nil }

    func fileSize(of relativePath: String) -> Int64? { nil }

    func read(from relativePath: String, offset: Int64) -> Data? { nil }

    func append(_ data: Data, to relativePath: String) throws {
        throw FolderStoreError.notAuthorized
    }

    func listFiles(prefix: String) -> [String] { [] }

    func copyInto(url: URL, as relativePath: String) throws {
        throw FolderStoreError.notAuthorized
    }

    func remove(relativePath: String) throws {
        throw FolderStoreError.notAuthorized
    }
}

/// 空实现对外暴露的错误（将来真实实现可复用同一枚举）。
enum FolderStoreError: LocalizedError {
    /// 没有同步目录授权（本阶段恒为此态）。
    case notAuthorized

    var errorDescription: String? {
        switch self {
        case .notAuthorized: return "同步目录尚未接入（开发中）"
        }
    }
}