package com.rhodes.privatechat.shared.sync

/**
 * 对端日志游标的纯判定（计划书 v1.1 §5.4）。
 *
 * 抽成无副作用对象，让「文件被缩短 → 重置 0 全量重读」这条最容易回归的规则能在 commonTest
 * 里被直接断言（引擎 [SyncEngine.readPeers] 消费本对象，不再自己内联这段判断）。
 */
object SyncCursor {

    /**
     * 一轮读取计划。
     *
     * @property read   是否需要调用 `store.read`（false = 快路径跳过/文件不存在）。
     * @property offset 实际读取起点（shrunk 时已重置为 0）。
     * @property shrunk true = 文件比游标还短（被替换/缩短），调用方应记一次游标重置诊断。
     */
    data class Plan(val read: Boolean, val offset: Long, val shrunk: Boolean)

    /**
     * @param size         文件字节数（`< 0` = 不存在/不可读）。
     * @param cursor       该设备已消费的字节偏移。
     * @param conflictCopy true = iCloud 冲突副本，永远从 0 全量重读，且不记游标。
     */
    fun resolve(size: Long, cursor: Long, conflictCopy: Boolean): Plan {
        if (size < 0L) return Plan(read = false, offset = cursor, shrunk = false)
        if (conflictCopy) return Plan(read = true, offset = 0L, shrunk = false)
        if (size < cursor) return Plan(read = true, offset = 0L, shrunk = true)
        if (size == cursor) return Plan(read = false, offset = cursor, shrunk = false)
        return Plan(read = true, offset = cursor, shrunk = false)
    }
}
