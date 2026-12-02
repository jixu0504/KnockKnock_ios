package com.rhodes.privatechat.shared.sync

/**
 * 同步状态机与诊断快照（计划书 v1.1 §7.2 / §7.3）。
 *
 * 状态流转：`idle → scanning → appending → reading → applying → idle`，
 * 任一步出错 → `failed`（可重试），**不影响聊天**（§7.3 末行）。
 */
enum class SyncPhase(val wire: String) {
    IDLE("idle"),
    SCANNING("scanning"),
    APPENDING("appending"),
    READING("reading"),
    APPLYING("applying"),
    FAILED("failed"),
}

/**
 * 给 Swift 的只读快照。字段刻意全是原始/字符串类型：
 * Kotlin data class → ObjC 时数字会变成 Int64，字符串原样，Swift 侧无需理解 Kotlin 类型。
 */
data class SyncStatusSnapshot(
    val phase: String = SyncPhase.IDLE.wire,
    val deviceId: String = "",
    val enabled: Boolean = false,
    val authorized: Boolean = false,
    val lastRunAt: Long = 0L,
    val lastError: String = "",
    val pushedRows: Long = 0L,
    val appliedRows: Long = 0L,
    val skippedLines: Long = 0L,
    /** 解析失败/无法应用而被拒绝的行（不是 LWW 冲突）：用于暴露「静默丢行」。 */
    val rejectedLines: Long = 0L,
    val conflicts: Long = 0L,
    val cursorResets: Long = 0L,
    val conflictCopies: Int = 0,
    val peers: Int = 0,
    val mappedRows: Long = 0L,
    val dirtyRows: Long = 0L,
    val detail: String = "",
)

/** 冲突留痕的一行（设置页诊断展示用）。 */
data class SyncConflictDto(
    val uid: String,
    val tbl: String,
    val localRev: Long,
    val remoteRev: Long,
    val resolution: String,
    val at: Long,
)

/** 一轮同步内的累加计数（不持久化，只供状态与诊断展示）。 */
class SyncRunStats {
    var pushedRows: Long = 0
        private set
    var appliedRows: Long = 0
        private set
    var skippedLines: Long = 0
        private set
    var rejectedLines: Long = 0
        private set
    var conflicts: Long = 0
        private set
    var cursorResets: Long = 0
        private set
    var conflictCopies: Int = 0
        private set
    var peers: Int = 0
        private set
    val notes: MutableList<String> = mutableListOf()

    fun pushed(count: Long) {
        pushedRows += count
    }

    fun applied(count: Long) {
        appliedRows += count
    }

    fun skipped(reason: String) {
        skippedLines += 1
        addNote("skip:$reason")
    }

    /** 单行本可解析但应用失败（异常/约束/无法落地）——不拖垮整批，进拒绝计数。 */
    fun rejected(reason: String) {
        rejectedLines += 1
        addNote("reject:$reason")
    }

    fun conflict(remoteWon: Boolean) {
        conflicts += 1
        addNote(if (remoteWon) "conflict:remote-won" else "conflict:local-won")
    }

    fun cursorReset(fileName: String) {
        cursorResets += 1
        addNote("cursor-reset:$fileName")
    }

    fun conflictCopy(fileName: String) {
        conflictCopies += 1
        addNote("conflict-copy:$fileName")
    }

    fun peerCount(count: Int) {
        peers = count
    }

    /** 追加一条诊断（引擎记录跳过原因、墓碑忽略、冲突副本等）。 */
    fun note(note: String) = addNote(note)

    /** 诊断只保留最后 12 条，避免状态串无限增长（足够看清 skip/reject 原因样本）。 */
    private fun addNote(note: String) {
        if (notes.size < 12) notes += note
    }

    fun detail(): String = notes.joinToString("; ")
}