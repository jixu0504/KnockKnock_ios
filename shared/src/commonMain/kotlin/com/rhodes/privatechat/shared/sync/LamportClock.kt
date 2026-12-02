package com.rhodes.privatechat.shared.sync

/**
 * Lamport 逻辑时钟 + LWW 判定（计划书 v1.1 §6.2）。
 *
 * 没有服务端权威时间，跨设备顺序靠逻辑计数：本机每次追加 +1，读到远端取 max。
 * 这样「我读到你的第 5 版，我的下一版一定排在你之后」，与两台设备的系统时钟差无关。
 *
 * 本类只保存一个计数，不做持久化、不加锁：持久化在 SyncMapRepo（`sync_state['lamport']`），
 * 互斥由 SyncEngine 的全局 Mutex 保证。
 */
class LamportClock(initial: Long = 0L) {

    var value: Long = initial
        private set

    /** 读到远端行：`lamport = max(lamport, line.rev)`。 */
    fun observe(remoteRev: Long): Long {
        if (remoteRev > value) value = remoteRev
        return value
    }

    /** 本机变更：`lamport + 1`，返回新的 rev。 */
    fun next(): Long {
        value += 1
        return value
    }
}

/** LWW 比较结果：远端更新 → 用远端覆盖本地。 */
enum class LwwDecision {
    /** 远端 `(rev, dev)` 字典序更大，覆盖本地。 */
    REMOTE_WINS,

    /** 本地更大，丢弃远端行（但仍记 sync_conflict，防止「谁也不知道发生了什么」）。 */
    LOCAL_WINS,

    /** 完全相等，忽略。 */
    EQUAL,
}

object Lww {

    /**
     * 按 `(rev, dev)` 字典序比较：先比 rev，同 rev 时比设备名。
     *
     * 设备名只是 tie-break：两台设备各自维护自己的 Lamport 计数，同 rev 意味着「并发」，
     * 此时必须有一个人先落地，否则两端会各自保留自己的版本、永远不收敛。
     */
    fun compare(localRev: Long, localDev: String, remoteRev: Long, remoteDev: String): Int {
        if (remoteRev != localRev) return remoteRev.compareTo(localRev)
        return remoteDev.compareTo(localDev)
    }

    fun decide(localRev: Long, localDev: String, remoteRev: Long, remoteDev: String): LwwDecision =
        when {
            compare(localRev, localDev, remoteRev, remoteDev) > 0 -> LwwDecision.REMOTE_WINS
            compare(localRev, localDev, remoteRev, remoteDev) < 0 -> LwwDecision.LOCAL_WINS
            else -> LwwDecision.EQUAL
        }

    /**
     * 墓碑优先（§6.2 末段）：任一侧是删除，且删除版本的 rev **不小于**现存版本 → 删除本地行。
     *
     * 与 [decide] 的差别只在「同 rev 同 dev」的边界：一旦是删除，就不再看设备名，
     * 否则两台设备会各自留着一条已删消息（一条 A 删了、B 没删的幽灵消息永远消不掉）。
     */
    fun tombstoneWins(remoteOp: String, remoteRev: Long, localRev: Long): Boolean =
        remoteOp == SyncWire.OP_DELETE && remoteRev >= localRev
}