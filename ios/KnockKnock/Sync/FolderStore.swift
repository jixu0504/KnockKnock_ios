//
//  FolderStore.swift
//  同步目录的文件访问协议（计划书 v1.1 §4.2 / §7.4；参考文档 §5.4）。
//
//  **签名先定好，本阶段不接任何调用**：将来 macOS 侧实现（security-scoped bookmark +
//  `NSOpenPanel(canChooseDirectories: true)`），Swift conformance 后传给 Kotlin 侧同名接口。
//
//  约束：
//  - 文件系统访问一律收敛到本组件（C8），其它地方不得直接拼同步目录路径；
//  - 只搬 `.jsonl` 与 `media/`，**绝不放 `rhodes.db`**（C4）；
//  - 本阶段不建目录、不写任何同步相关设置键。
//

import Foundation

/// 同步目录：相对路径（`threads/xxx.jsonl`、`media/<uuid>.png`）为唯一寻址方式。
protocol FolderStore {
    /// 校验 bookmark 是否仍有效（无授权 = false；空实现恒 false）。
    func ensureAuthorized() -> Bool

    /// 触发目录选择（macOS `NSOpenPanel`）；用户取消或无实现时返回 nil。
    func requestAccess() -> URL?

    /// 文件字节数；nil = 不存在。
    func fileSize(of relativePath: String) -> Int64?

    /// 从偏移读取（增量同步用）；nil = 不存在或不可读。
    func read(from relativePath: String, offset: Int64) -> Data?

    /// 追加写入（不足则新建）。
    func append(_ data: Data, to relativePath: String) throws

    /// 列目录（前缀相对路径，如 `"threads/"`）。
    func listFiles(prefix: String) -> [String]

    /// 把外部文件（含用户选区 security-scoped）拷入同步目录。
    func copyInto(url: URL, as relativePath: String) throws

    /// 删除一个同步目录内的文件。
    func remove(relativePath: String) throws
}