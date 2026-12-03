package com.rhodes.privatechat.shared.sync

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.db.Sync_map
import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import com.rhodes.privatechat.shared.domain.chat.PrivateReplyFormat
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.security.toByteArray
import com.rhodes.privatechat.shared.security.toNSData
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.rhodes.privatechat.shared.sync.SyncWire.text
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

/**
 * 同步引擎（计划书 v1.1 §7.2）：`idle → scanning → appending → reading → applying → idle`。
 *
 * 三条结构性原则（§4）在这里落地：
 *  1. 本地 SQLite 是唯一真相：先落库，再把变更追加到自己的日志；远端行按 uid 幂等合并。
 *  2. 一个设备只写一个文件：写入方永不读取再回写，两端不可能互相覆盖。
 *  3. 删除是一条数据：墓碑与更新同格式同行（`op: delete`）。
 *
 * 互斥：全局一把 [Mutex]，同一时刻只跑一个流程；重复触发排队后串行执行。
 * 线程：调用方负责调度（`SyncBridge` 在 workScope 上跑），引擎内部不切线程。
 */
class SyncEngine(
    private val db: RhodesDatabase,
    private val settings: SettingsRepository,
    private val allocator: MessageIdAllocator,
    private val mediaSync: MediaSync,
    private val defaultDeviceName: String,
) {

    private val repo = SyncMapRepo(db)
    private val mapper = SyncRowMapper(db)
    private val mutex = Mutex()

    @Volatile
    private var lastStatus: SyncStatusSnapshot = SyncStatusSnapshot()

    fun status(): SyncStatusSnapshot = lastStatus

    // ---------- 设备名 ----------

    fun deviceId(): String =
        sanitizeDeviceId(settings.getString(SyncMapRepo.KEY_DEVICE_NAME, defaultDeviceName))

    fun setDeviceId(name: String): String {
        val clean = sanitizeDeviceId(name)
        settings.putString(SyncMapRepo.KEY_DEVICE_NAME, clean)
        return clean
    }

    fun enabled(): Boolean = settings.getBoolean(SyncMapRepo.KEY_ENABLED, false)

    fun setEnabled(value: Boolean) = settings.putBoolean(SyncMapRepo.KEY_ENABLED, value)

    fun ownFileName(): String = "dev_${deviceId()}.jsonl"

    fun diagnostics(): List<SyncConflictDto> = repo.recentConflicts(20)

    fun mappedRows(): Long = repo.countAllMapped()

    fun dirtyRows(): Long = repo.countDirty()

    // ---------- 主流程 ----------

    suspend fun run(store: FolderStore?, manual: Boolean = false, fullRescan: Boolean = false): SyncStatusSnapshot = mutex.withLock {
        val dev = deviceId()
        if (!enabled() && !manual) {
            return@withLock publish(
                phase = SyncPhase.IDLE,
                dev = dev,
                enabledFlag = false,
                authorized = store?.ensureAuthorized() == true,
                error = "",
                detail = "同步已关闭",
            )
        }
        if (store == null) return@withLock fail(dev, "未选择同步目录")
        if (!store.ensureAuthorized()) return@withLock fail(dev, "同步目录需要重新选择")

        val stats = SyncRunStats()
        try {
            publish(SyncPhase.SCANNING, dev, enabledFlag = true, authorized = true, stats = stats)
            ensureSeeded(dev)

            publish(SyncPhase.APPENDING, dev, enabledFlag = true, authorized = true, stats = stats)
            val clock = LamportClock(repo.lamport())
            appendDirty(dev, store, stats, clock)
            backfillMediaOnce(dev, store)
            appendSettings(dev, store, stats, clock)
            repo.setLamport(clock.value)

            publish(SyncPhase.READING, dev, enabledFlag = true, authorized = true, stats = stats)
            if (fullRescan) {
                // 强制全量重读：把所有对端游标归 0，按 uid 幂等重放整份日志（补回历史丢行）
                repo.resetAllCursors()
                stats.note("full-rescan")
            }
            readPeers(dev, store, stats, clock)
            // 下载本轮远端消息引用、但本地缺失的图片到 media-synced（渲染即可解析；失败留待下次/渲染重试）。
            mediaSync.flush(store)
            repo.setLamport(clock.value)

            publish(SyncPhase.IDLE, dev, enabledFlag = true, authorized = true, stats = stats)
        } catch (t: Throwable) {
            fail(dev, t.message ?: t::class.simpleName.orEmpty())
        }
    }

    // ---------- 零种子（§5.6） ----------

    /**
     * 首次开启同步（或改名后首次运行）时把历史行补进影子表，随后的 [appendDirty] 会把它们
     * 按时间顺序写进自己的日志——这就是「全量」。不引入第二种文件格式：另一台设备从偏移 0
     * 重放同一个文件，代码路径与日常增量完全一致。
     */
    private fun ensureSeeded(dev: String) {
        if (repo.isSeeded(dev)) return
        repo.backfillAll()
    }

    // ---------- 图片历史上传回填（每设备一次性） ----------

    /**
     * 接通图片同步前，历史消息早已作为「干净行」推送、其图片从未上传。此处一次性扫描全库
     * `media/` 引用并把本地图片补传到同步目录，之后由对端按需下载。每设备只做一次（flag）。
     */
    private fun backfillMediaOnce(dev: String, store: FolderStore) {
        val key = MEDIA_BACKFILL_PREFIX + dev
        if (repo.state(key) == "1") return
        db.syncRowsQueries.allMessageContentsWithMedia().executeAsList().forEach { mediaSync.collectContent(it) }
        mediaSync.flush(store)
        repo.putState(key, "1")
    }

    // ---------- 追加自己的日志 ----------

    private fun appendDirty(dev: String, store: FolderStore, stats: SyncRunStats, clock: LamportClock) {
        val ownFile = ownFileName()
        var rounds = 0
        while (rounds++ < MAX_APPEND_ROUNDS) {
            val batch = repo.dirtyRows(APPEND_BATCH.toLong())
            if (batch.isEmpty()) break

            val lines = StringBuilder()
            val pushed = ArrayList<Triple<String, String, Long>>(batch.size)
            for (mapping in batch) {
                val rev = clock.next()
                val row = if (mapping.deleted == 1L) null else mapper.encode(mapping.tbl, mapping.local_key)
                if (row == null) {
                    lines.append(SyncWire.encodeRow(dev, mapping.tbl, mapping.uid, SyncWire.OP_DELETE, rev, null))
                } else {
                    lines.append(SyncWire.encodeRow(dev, mapping.tbl, mapping.uid, SyncWire.OP_UPSERT, rev, row))
                    mediaSync.collect(row)
                }
                pushed += Triple(mapping.tbl, mapping.local_key, rev)
            }

            writeAppend(store, ownFile, lines.toString().encodeToByteArray())

            db.transaction {
                pushed.forEach { (tbl, key, rev) -> repo.markPushed(tbl, key, rev, dev) }
            }
            stats.pushed(batch.size.toLong())
        }
        if (repo.countDirty() == 0L) repo.markSeeded(dev)
        mediaSync.flush(store)
    }

    private fun writeAppend(store: FolderStore, relativePath: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val data = bytes.toNSData() ?: throw IllegalStateException("同步日志编码失败")
        val error = store.append(relativePath, data)
        if (error != null) throw IllegalStateException("写同步日志失败：$error")
    }

    // ---------- 追加设置键（prompt_* / identity） ----------

    /**
     * 设置键同步：与业务行**同一份文件、同一 Lamport 时钟**，只是换 `t:"kv"` 行。
     *
     * 脏判定用「影子快照 diff」：settings 没有变更时间戳/触发器，因此把「上次同步后的值」
     * 存在 `sync_state["kv.val.<key>"]`、版本存在 `sync_state["kv.rev.<key>"]="<rev>|<dev>"`；
     * 本轮当前值与影子不同即为脏（含删除：键消失 → 发 delete）。
     */
    private fun appendSettings(dev: String, store: FolderStore, stats: SyncRunStats, clock: LamportClock) {
        val keys = LinkedHashSet<String>()
        keys += settings.allSettingKeys().filter { isSyncableSettingKey(it) }
        keys += repo.kvShadowKeys().filter { isSyncableSettingKey(it) }

        val lines = StringBuilder()
        val pushed = ArrayList<Triple<String, String?, Long>>()
        for (key in keys) {
            val current = settings.readSettingAsString(key)
            val shadowHas = repo.kvShadowRev(key) != null
            val changed = if (!shadowHas) current != null else current != repo.kvShadowValue(key)
            if (!changed) continue
            val rev = clock.next()
            val op = if (current == null) SyncWire.OP_DELETE else SyncWire.OP_UPSERT
            lines.append(SyncWire.encodeKv(dev, key, op, rev, current))
            pushed += Triple(key, current, rev)
        }
        if (pushed.isEmpty()) return
        writeAppend(store, ownFileName(), lines.toString().encodeToByteArray())
        db.transaction { pushed.forEach { (key, value, rev) -> repo.setKvShadow(key, value, rev, dev) } }
        stats.pushed(pushed.size.toLong())
    }

    private fun applyKv(line: KvLine, stats: SyncRunStats, clock: LamportClock) {
        clock.observe(line.rev)
        val shadow = repo.kvShadowRev(line.key)
        val localRev = shadow?.first ?: 0L
        val localDev = shadow?.second ?: ""
        if (line.op == SyncWire.OP_DELETE) {
            // 墓碑优先：删除 rev 不小于本地已采纳版本才落地
            if (shadow != null && line.rev < localRev) {
                stats.note("stale-kv-delete:${line.key}")
                return
            }
            settings.writeSettingFromString(line.key, null)
            repo.setKvShadow(line.key, null, line.rev, line.dev)
            stats.applied(1)
            return
        }
        when (Lww.decide(localRev, localDev, line.rev, line.dev)) {
            LwwDecision.REMOTE_WINS -> {
                settings.writeSettingFromString(line.key, line.value)
                repo.setKvShadow(line.key, line.value, line.rev, line.dev)
                stats.applied(1)
            }
            LwwDecision.LOCAL_WINS -> {
                repo.addConflict(line.key, TBL_SETTINGS, localRev, line.rev, "local-won")
                stats.conflict(remoteWon = false)
            }
            LwwDecision.EQUAL -> stats.note("duplicate-kv-ignored:${line.key}")
        }
    }

    // ---------- 会话摘要重算（父会话 lastMessage/lastTime） ----------

    /**
     * 合并远端消息后，按「合并后该会话最新一条消息（timestamp,id）」重算 lastMessage/lastTime。
     * 只更新这两个派生字段，绝不覆盖 isPinned / unreadCount / members 等用户或业务字段。
     */
    private fun refreshSessionSummaries(sessionIds: Set<String>) {
        for (sessionId in sessionIds) {
            val latest = mapper.latestMessage(sessionId)
            if (latest == null) {
                mapper.updateSessionSummary(sessionId, "", 0L)
            } else {
                mapper.updateSessionSummary(sessionId, sessionPreview(latest), latest.timestamp)
            }
        }
    }

    /** 与发送路径同一套预览规则（图片/礼物/ai_json 都按原始格式取摘要）。 */
    private fun sessionPreview(message: LatestMessage): String =
        PrivateReplyFormat.messagePreviewForSession(
            ChatMessage(
                id = message.id,
                sessionId = "",
                senderName = message.senderName,
                content = message.content,
                type = message.type,
                timestamp = message.timestamp,
                isMe = false,
            ),
            DefaultReplyCodec(),
        )

    private fun isSyncableSettingKey(key: String): Boolean =
        key.startsWith("prompt_") || key in IDENTITY_KEYS

    // ---------- 读对端 ----------

    private suspend fun readPeers(dev: String, store: FolderStore, stats: SyncRunStats, clock: LamportClock) {
        val ownFile = ownFileName()
        val files = store.listFiles("").filter { it.startsWith("dev_") && it.endsWith(".jsonl") }
        stats.peerCount(files.count { it != ownFile })

        for (name in files) {
            if (name == ownFile) continue
            val conflictCopy = isConflictCopy(name)
            val size = store.fileSize(name)
            val plan = SyncCursor.resolve(size, repo.cursor(name), conflictCopy)
            if (plan.shrunk) {
                // 文件被替换/缩短（用户手改或 iCloud 冲突还原）：重置游标全量重读（§5.4 第 2 条）
                stats.cursorReset(name)
            }
            if (!plan.read) continue
            val offset = plan.offset
            val data = store.read(name, offset) ?: continue
            val bytes = data.toByteArray()
            val lastNewline = bytes.indexOfLast { it == NEWLINE }
            // 末尾没有换行 = 写一半被杀进程留下的半行：不消费，等下次补齐（§5.4 第 4 条）
            if (lastNewline < 0) continue
            val consumed = lastNewline + 1
            val beforeProblems = stats.skippedLines + stats.rejectedLines
            applyText(bytes.copyOfRange(0, consumed).decodeToString(), stats, clock)
            val hadProblem = (stats.skippedLines + stats.rejectedLines) > beforeProblems

            if (conflictCopy) {
                if (store.remove(name) == null) stats.conflictCopy(name) else stats.note("conflict-copy-kept:$name")
            } else {
                val advanced = if (!hadProblem) true else advancePastCorrupt(name, stats)
                if (advanced) {
                    repo.setCursor(name, offset + consumed)
                    repo.removeState(BAD_RETRY_PREFIX + name)
                }
                // 否则本轮不推进游标：下轮从同一 offset 重读（按 uid 幂等），避免「cursor 前进但行没落地」。
            }
        }
    }

    /**
     * 冲突副本判定（§5.5）：合法设备文件名是 `dev_<短名>.jsonl`，短名只允许字母/数字/`-`/`_`/`.`。
     * iCloud 生成的 `dev_x 2.jsonl`、`dev_x (1).jsonl` 因此会被判为副本。
     */
    fun isConflictCopy(name: String): Boolean {
        if (!name.startsWith("dev_") || !name.endsWith(".jsonl")) return false
        val stem = name.removePrefix("dev_").removeSuffix(".jsonl")
        return stem.isEmpty() || !SAFE_DEVICE_ID.matches(stem)
    }

    /**
     * 本文件出现跳过/拒绝时是否仍推进游标。true = 放弃重试并推进（已重试 [MAX_BAD_RETRIES] 次）；
     * false = 保留游标，下轮从同一 offset 重读（幂等）。
     */
    private fun advancePastCorrupt(fileName: String, stats: SyncRunStats): Boolean {
        val retries = repo.state(BAD_RETRY_PREFIX + fileName)?.toIntOrNull() ?: 0
        if (retries >= MAX_BAD_RETRIES) {
            stats.note("cursor-advance-past-corrupt:$fileName")
            return true
        }
        repo.putState(BAD_RETRY_PREFIX + fileName, (retries + 1).toString())
        stats.note("cursor-hold-corrupt:$fileName")
        return false
    }

    private suspend fun applyText(text: String, stats: SyncRunStats, clock: LamportClock) {
        val outcomes = text.split('\n')
            .filter { it.isNotBlank() }
            .map { SyncWire.decode(it) }
        outcomes.chunked(APPLY_BATCH).forEach { chunk ->
            // 事务块内不能挂起：先把本批可能用到的消息 id 一次性分配好（多分配无副作用，id 允许跳号）
            val needed = chunk.count {
                val line = (it as? DecodeOutcome.Ok)?.line
                line is RowLine && line.tbl == SyncRowMapper.TBL_MESSAGES && line.op == SyncWire.OP_UPSERT
            }
            val pool = ArrayDeque<Long>()
            repeat(needed) { pool.addLast(allocator.allocate()) }
            val nextId: () -> Long? = { pool.removeFirstOrNull() }
            val affectedSessions = LinkedHashSet<String>()

            db.transaction {
                // 读入阶段置 paused：否则应用远端行会再次触发 12 个触发器 → 回推风暴（§6.1 守卫）
                repo.setPaused(true)
                try {
                    chunk.forEach { outcome ->
                        // 单行绝对不能拖垮整批：解析已容错，这里再兜住「应用期」异常并计入 rejected。
                        try {
                            applyLine(outcome, stats, clock, nextId, affectedSessions)
                        } catch (t: Throwable) {
                            stats.rejected("apply-error:" + (t.message ?: t::class.simpleName.orEmpty()).take(80))
                        }
                    }
                    // 合并后按最新消息重算受影响会话的派生摘要（不碰置顶等用户字段）
                    refreshSessionSummaries(affectedSessions)
                } finally {
                    repo.setPaused(false)
                }
            }
        }
    }

    private fun applyLine(
        outcome: DecodeOutcome,
        stats: SyncRunStats,
        clock: LamportClock,
        nextId: () -> Long?,
        affectedSessions: MutableSet<String>,
    ) {
        when (outcome) {
            is DecodeOutcome.Skipped -> stats.skipped(outcome.reason)
            is DecodeOutcome.Ok -> when (val parsed = outcome.line) {
                is HelloLine -> stats.note("hello:${parsed.dev}")
                is KvLine -> applyKv(parsed, stats, clock)
                is RowLine -> {
                    clock.observe(parsed.rev)
                    applyRow(parsed, stats, nextId, affectedSessions)
                }
            }
        }
    }

    private fun applyRow(line: RowLine, stats: SyncRunStats, nextId: () -> Long?, affectedSessions: MutableSet<String>): Unit {
        val existing = repo.mappingByUid(line.uid)
        if (line.op == SyncWire.OP_DELETE) {
            // 删除消息会改变父会话的最新消息：先记住 sessionId 再删
            if (line.tbl == SyncRowMapper.TBL_MESSAGES && existing != null && existing.deleted != 1L) {
                existing.local_key.toLongOrNull()?.let { id -> mapper.messageSessionId(id)?.let { affectedSessions += it } }
            }
            applyRemoteDelete(line, existing, stats)
            return
        }
        val row = line.row ?: return
        if (line.tbl == SyncRowMapper.TBL_MESSAGES) {
            row.text("sessionId")?.takeIf { it.isNotEmpty() }?.let { affectedSessions += it }
        }

        if (existing == null) {
            val freshId = nextId()
            if (freshId == null) {
                stats.skipped("id-pool-exhausted")
                return
            }
            val localKey = mapper.insert(line.tbl, row) { freshId }
            if (localKey == null) {
                stats.rejected("insert-returned-null:${line.tbl}")
                return
            }
            recordApplied(line, localKey)
            stats.applied(1)
            mediaSync.collect(row)
            return
        }

        if (existing.deleted == 1L) {
            // 本地是墓碑：只有远端 rev 更大才允许复活
            if (Lww.compare(existing.applied_rev, existing.applied_dev, line.rev, line.dev) >= 0) {
                stats.note("upsert-after-tombstone-ignored")
                return
            }
            val newKey = resurrect(existing, line, row, nextId)
            if (newKey == null) {
                stats.rejected("resurrect-failed:${line.tbl}")
                return
            }
            if (newKey != existing.local_key) repo.deleteMapping(existing.tbl, existing.local_key)
            recordApplied(line, newKey)
            stats.applied(1)
            return
        }

        when (Lww.decide(existing.applied_rev, existing.applied_dev, line.rev, line.dev)) {
            LwwDecision.REMOTE_WINS -> {
                if (mapper.update(line.tbl, existing.local_key, row)) {
                    recordApplied(line, existing.local_key)
                    stats.applied(1)
                    mediaSync.collect(row)
                } else {
                    // 映射在、但本地行已不在（历史丢行/被删）：按插入补回并按新 id 重挂映射。
                    val recovered = reinsertMissing(line, existing, row, nextId)
                    if (recovered) {
                        stats.applied(1)
                        mediaSync.collect(row)
                    } else {
                        stats.rejected("update-target-missing:${line.tbl}")
                    }
                }
            }
            LwwDecision.LOCAL_WINS -> {
                repo.addConflict(line.uid, line.tbl, existing.applied_rev, line.rev, "local-won")
                stats.conflict(remoteWon = false)
            }
            LwwDecision.EQUAL -> stats.note("duplicate-ignored")
        }
    }

    /** update 目标缺失时的补插：仅消息有稳定自增 id 需要重挂；其它表就地 upsert。 */
    private fun reinsertMissing(line: RowLine, existing: Sync_map, row: JsonObject, nextId: () -> Long?): Boolean {
        if (line.tbl == SyncRowMapper.TBL_MESSAGES) {
            val freshId = nextId() ?: return false
            val newKey = mapper.insert(line.tbl, row) { freshId } ?: return false
            if (newKey != existing.local_key) repo.deleteMapping(existing.tbl, existing.local_key)
            recordApplied(line, newKey)
            return true
        }
        if (mapper.insert(line.tbl, row) { 0L } == null) return false
        recordApplied(line, existing.local_key)
        return true
    }

    private fun applyRemoteDelete(line: RowLine, existing: Sync_map?, stats: SyncRunStats) {
        if (existing == null) {
            // 从没见过这一行就被远端删了：留一条墓碑映射，防止后续 upsert 又把它带回来
            repo.insertMapping(
                tbl = line.tbl,
                localKey = tombstoneKey(line.uid),
                localId = 0L,
                uid = line.uid,
                appliedRev = line.rev,
                appliedDev = line.dev,
                dirty = false,
                deleted = true,
            )
            return
        }
        if (!Lww.tombstoneWins(SyncWire.OP_DELETE, line.rev, existing.applied_rev)) {
            stats.note("stale-tombstone-ignored")
            return
        }
        if (existing.deleted != 1L) {
            mapper.delete(line.tbl, existing.local_key)
            repo.addConflict(line.uid, line.tbl, existing.applied_rev, line.rev, "tombstone")
            stats.applied(1)
        }
        repo.insertMapping(
            tbl = line.tbl,
            localKey = existing.local_key,
            localId = existing.local_id,
            uid = line.uid,
            appliedRev = line.rev,
            appliedDev = line.dev,
            dirty = false,
            deleted = true,
        )
    }

    private fun recordApplied(line: RowLine, localKey: String) {
        repo.insertMapping(
            tbl = line.tbl,
            localKey = localKey,
            localId = localKey.toLongOrNull() ?: 0L,
            uid = line.uid,
            appliedRev = line.rev,
            appliedDev = line.dev,
            dirty = false,
            deleted = false,
        )
    }

    /**
     * 墓碑后复活：消息要重新分配本地 id；会话/角色/关系身份稳定，原地写回。
     * 返回新的 `local_key`。
     */
    private fun resurrect(existing: Sync_map, line: RowLine, row: JsonObject, nextId: () -> Long?): String? {
        val freshId = nextId()
        if (freshId == null) return null
        if (line.tbl == SyncRowMapper.TBL_MESSAGES) {
            return mapper.insert(line.tbl, row) { freshId }
        }
        if (existing.local_key.startsWith(TOMBSTONE_PREFIX)) {
            return mapper.insert(line.tbl, row) { freshId }
        }
        mapper.update(line.tbl, existing.local_key, row)
        return existing.local_key
    }

    // ---------- 状态 ----------

    private fun fail(dev: String, message: String): SyncStatusSnapshot = publish(
        phase = SyncPhase.FAILED,
        dev = dev,
        enabledFlag = enabled(),
        authorized = false,
        error = message,
    )

    private fun publish(
        phase: SyncPhase,
        dev: String,
        enabledFlag: Boolean,
        authorized: Boolean,
        stats: SyncRunStats? = null,
        error: String = "",
        detail: String? = null,
    ): SyncStatusSnapshot {
        val snapshot = SyncStatusSnapshot(
            phase = phase.wire,
            deviceId = dev,
            enabled = enabledFlag,
            authorized = authorized,
            lastRunAt = SyncMapRepo.now(),
            lastError = error,
            pushedRows = stats?.pushedRows ?: 0L,
            appliedRows = stats?.appliedRows ?: 0L,
            skippedLines = stats?.skippedLines ?: 0L,
            rejectedLines = stats?.rejectedLines ?: 0L,
            conflicts = stats?.conflicts ?: repo.countConflicts(),
            cursorResets = stats?.cursorResets ?: 0L,
            conflictCopies = stats?.conflictCopies ?: 0,
            peers = stats?.peers ?: 0,
            mappedRows = repo.countAllMapped(),
            dirtyRows = repo.countDirty(),
            detail = detail ?: stats?.detail().orEmpty(),
        )
        lastStatus = snapshot
        return snapshot
    }

    companion object {
        /** 每批追加行数（§5.3：≤200 行，写完立刻释放句柄）。 */
        const val APPEND_BATCH = 200

        /** 每批应用行数（§5.6：500 行一个事务）。 */
        const val APPLY_BATCH = 500

        /** 单轮最多追加 200×200 = 4 万行，防止超大库首次种子卡住一次运行。 */
        const val MAX_APPEND_ROUNDS = 200

        /** 有跳过/拒绝时保留游标重读的最大次数；超过则放弃并推进，避免永久坏行卡死。 */
        const val MAX_BAD_RETRIES = 2
        const val BAD_RETRY_PREFIX = "badretry."

        /** 图片历史上传回填是否已完成的 per-device 标记前缀。 */
        const val MEDIA_BACKFILL_PREFIX = "media_backfill."

        const val TOMBSTONE_PREFIX = "!"
        val NEWLINE = '\n'.code.toByte()

        /** 设置键冲突留痕时用的「表名」占位。 */
        const val TBL_SETTINGS = "settings"

        /** 用户身份键（与 prompt_* 一起纳入设置键同步白名单）。 */
        val IDENTITY_KEYS = setOf("user_name", "user_gender", "user_signature", "user_avatar_uri")

        val SAFE_DEVICE_ID = Regex("[A-Za-z0-9._-]+")

        fun sanitizeDeviceId(raw: String): String {
            val cleaned = raw.trim().replace(' ', '-')
                .filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }
                .take(48)
            return cleaned.ifEmpty { "device" }
        }

        fun tombstoneKey(uid: String): String = TOMBSTONE_PREFIX + uid
    }
}