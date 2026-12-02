package com.rhodes.privatechat.shared.sync

import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import platform.Foundation.NSData

/**
 * 同步目录的文件访问接口（计划书 v1.1 §7.1 / §5.3 / §5.4）。
 *
 * **Swift 侧实现它**（iOS/macOS 各一份：`NSOpenPanel` 选目录 + security-scoped bookmark +
 * `NSFileCoordinator` 协调读写），因此 Kotlin 里一行平台文件 API 都没有，Mac 端复用同一份引擎。
 *
 * 对 Swift 友好的签名约束（Kotlin/Native → ObjC 协议）：
 *  - 不用 `ByteArray`（导出为 KotlinByteArray，Swift 侧难用），改用 `NSData` ↔ `Data`；
 *  - 不抛异常（`@Throws` 会污染 ObjC 选择器），错误以 `String?` 返回（null = 成功）；
 *  - 文件不存在用 `-1` / `null` 表达，不引入 Optionals 之外的语义。
 *
 * 所有相对路径都以用户选定的同步目录为根（`dev_<device>.jsonl`、`media/<uuid>.<ext>`）。
 *
 * ObjC 名：Swift 工程里已有一份独立的 `FolderStore` 视图协议（io/KnockKnock/Sync/FolderStore.swift），
 * 为避免同名冲突，Kotlin 接口导出为 `SyncFolderStore`；Swift 的 `MacFolderStore` 实现它。
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "SyncFolderStore")
interface FolderStore {

    /** 校验 bookmark 是否仍有效（免费签名 7 天重签后可能失效，§9.3）。false 时应引导重选。 */
    fun ensureAuthorized(): Boolean

    /** 触发目录选择（macOS `NSOpenPanel` / iOS `UIDocumentPicker`）。返回路径文本，取消返回 null。 */
    fun requestAccess(): String?

    /** 文件字节数；不存在返回 -1。 */
    fun fileSize(relativePath: String): Long

    /** 从 [offset] 读到文件末尾；缺失/不可读返回 null。 */
    fun read(relativePath: String, offset: Long): NSData?

    /** 追加写入（文件不存在则新建）。返回 null 表示成功，否则是错误描述。 */
    fun append(relativePath: String, data: NSData): String?

    /** 列出目录下文件名（非递归，不含子目录），按 [prefix] 前缀过滤；返回相对路径。 */
    fun listFiles(prefix: String): List<String>

    /** 把绝对路径 [absolutePath] 的文件拷入同步目录的 [relativePath]（协调写）。null = 成功。 */
    fun copyInto(absolutePath: String, relativePath: String): String?

    /** 删除同步目录内文件（冲突副本合并后清理）。null = 成功。 */
    fun remove(relativePath: String): String?

    /** 把文件读成 NSData（媒体懒加载用：读远端 `media/x.png` 的字节）。缺失返回 null。 */
    fun readAll(relativePath: String): NSData?
}

/** 没有同步目录时的占位：任何访问都视为「没有授权」，不建目录、不写盘。 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "SyncEmptyFolderStore")
object EmptyFolderStore : FolderStore {
    override fun ensureAuthorized(): Boolean = false
    override fun requestAccess(): String? = null
    override fun fileSize(relativePath: String): Long = -1L
    override fun read(relativePath: String, offset: Long): NSData? = null
    override fun append(relativePath: String, data: NSData): String? = "同步目录未接入"
    override fun listFiles(prefix: String): List<String> = emptyList()
    override fun copyInto(absolutePath: String, relativePath: String): String? = "同步目录未接入"
    override fun remove(relativePath: String): String? = "同步目录未接入"
    override fun readAll(relativePath: String): NSData? = null
}