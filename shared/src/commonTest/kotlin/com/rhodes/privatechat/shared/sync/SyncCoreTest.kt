package com.rhodes.privatechat.shared.sync

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * 同步核心纯逻辑单测（commonTest）：Lamport 定序 / 墓碑优先 / JSONL 往返与容错 / 游标回退 /
 * 幂等重放判定。不碰文件、不碰数据库，能在任何 target 直接跑。
 *
 * 引擎级（真 DB + 伪目录）的游标全量重读与同 uid 幂等见 appleTest `SyncEngineIntegrationTest`。
 */
class SyncCoreTest {

    // ---------- Lamport ----------

    @Test
    fun lamport_incrementsLocally_andFollowsRemoteMax() {
        val clock = LamportClock()
        assertEquals(0L, clock.value)
        assertEquals(1L, clock.next())
        assertEquals(2L, clock.next())
        // 读到远端第 9 版：本机计数追平
        assertEquals(9L, clock.observe(9L))
        assertEquals(10L, clock.next())
        // 更小的远端 rev 不回退本机计数
        assertEquals(10L, clock.observe(3L))
        assertEquals(10L, clock.value)
    }

    @Test
    fun lamport_honoursInitialValue() {
        val clock = LamportClock(initial = 41L)
        assertEquals(42L, clock.next())
    }

    // ---------- LWW 冲突定序 ----------

    @Test
    fun lww_remoteWins_whenRemoteRevHigher() {
        assertEquals(LwwDecision.REMOTE_WINS, Lww.decide(localRev = 5, localDev = "a", remoteRev = 6, remoteDev = "b"))
    }

    @Test
    fun lww_localWins_whenLocalRevHigher() {
        assertEquals(LwwDecision.LOCAL_WINS, Lww.decide(localRev = 7, localDev = "a", remoteRev = 6, remoteDev = "b"))
    }

    @Test
    fun lww_breaksTieByDeviceName() {
        // 同 rev：设备名字典序更大者胜（远端 "b" > 本地 "a"）
        assertEquals(LwwDecision.REMOTE_WINS, Lww.decide(5, "a", 5, "b"))
        assertEquals(LwwDecision.LOCAL_WINS, Lww.decide(5, "b", 5, "a"))
        assertEquals(LwwDecision.EQUAL, Lww.decide(5, "a", 5, "a"))
    }

    // ---------- 墓碑优先 ----------

    @Test
    fun tombstone_wins_whenDeleteRevNotOlder() {
        assertTrue(Lww.tombstoneWins(SyncWire.OP_DELETE, remoteRev = 8, localRev = 8))
        assertTrue(Lww.tombstoneWins(SyncWire.OP_DELETE, remoteRev = 9, localRev = 8))
    }

    @Test
    fun tombstone_ignored_whenStaleOrUpsert() {
        assertFalse(Lww.tombstoneWins(SyncWire.OP_DELETE, remoteRev = 7, localRev = 8))
        assertFalse(Lww.tombstoneWins(SyncWire.OP_UPSERT, remoteRev = 9, localRev = 8))
    }

    // ---------- JSONL 往返 ----------

    @Test
    fun helloLine_roundTrips() {
        val encoded = SyncWire.encodeHello(dev = "mac-jack", name = "杰克的 Mac", platform = "macos", at = 1767000000000L)
        assertTrue(encoded.endsWith("\n"), "必须以换行结尾")
        val outcome = SyncWire.decode(encoded.trimEnd('\n'))
        val line = (outcome as DecodeOutcome.Ok).line as HelloLine
        assertEquals("mac-jack", line.dev)
        assertEquals("杰克的 Mac", line.name)
        assertEquals("macos", line.platform)
        assertEquals(1767000000000L, line.at)
    }

    @Test
    fun rowUpsert_roundTrips_withBody() {
        val body = buildJsonObject {
            put("sessionId", "session_sev")
            put("senderName", "赛维里安")
            put("content", "你好")
            put("type", "text")
            put("mode", "online")
            put("timestamp", 1767000000000L)
            put("isMe", 0)
        }
        val encoded = SyncWire.encodeRow(
            dev = "iphone-jack", tbl = "chat_messages", uid = "a91f", op = SyncWire.OP_UPSERT, rev = 1234L, row = body,
        )
        assertTrue(encoded.endsWith("\n"))
        val line = ((SyncWire.decode(encoded.trimEnd('\n')) as DecodeOutcome.Ok).line) as RowLine
        assertEquals("chat_messages", line.tbl)
        assertEquals("a91f", line.uid)
        assertEquals(SyncWire.OP_UPSERT, line.op)
        assertEquals(1234L, line.rev)
        assertEquals(body, line.row)
    }

    @Test
    fun rowDelete_roundTrips_withoutBody() {
        val encoded = SyncWire.encodeRow("iphone-jack", "chat_messages", "b02e", SyncWire.OP_DELETE, 1235L, null)
        val line = ((SyncWire.decode(encoded.trimEnd('\n')) as DecodeOutcome.Ok).line) as RowLine
        assertEquals(SyncWire.OP_DELETE, line.op)
        assertEquals(null, line.row)
    }

    // ---------- 解码容错（单行问题不阻断整批） ----------

    @Test
    fun decode_skipsFutureVersion_badJson_unknownFields_upsertWithoutRow() {
        assertTrue(SyncWire.decode("""{"v":2,"t":"row","dev":"x"}""") is DecodeOutcome.Skipped)
        assertTrue(SyncWire.decode("not-json") is DecodeOutcome.Skipped)
        assertTrue(
            SyncWire.decode("""{"v":1,"t":"row","dev":"x","uid":"u","tbl":"unknown","op":"upsert","rev":1,"row":{}}""")
                is DecodeOutcome.Skipped,
        )
        assertTrue(
            SyncWire.decode("""{"v":1,"t":"row","dev":"x","uid":"u","tbl":"chat_messages","op":"upsert","rev":1}""")
                is DecodeOutcome.Skipped,
            "upsert 缺 row 必须跳过",
        )
        assertTrue(SyncWire.decode("   ") is DecodeOutcome.Skipped)
    }

    // ---------- 游标回退（文件变短 → 重置 0 全量重读） ----------

    @Test
    fun cursor_resetsToZero_whenFileShrinks() {
        val plan = SyncCursor.resolve(size = 100L, cursor = 500L, conflictCopy = false)
        assertTrue(plan.read)
        assertEquals(0L, plan.offset)
        assertTrue(plan.shrunk, "文件比游标短必须触发重置诊断")
    }

    @Test
    fun cursor_fastPath_whenNoNewBytes() {
        val plan = SyncCursor.resolve(size = 500L, cursor = 500L, conflictCopy = false)
        assertFalse(plan.read)
        assertFalse(plan.shrunk)
    }

    @Test
    fun cursor_readsFromCursor_whenFileGrows() {
        val plan = SyncCursor.resolve(size = 800L, cursor = 500L, conflictCopy = false)
        assertTrue(plan.read)
        assertEquals(500L, plan.offset)
        assertFalse(plan.shrunk)
    }

    @Test
    fun cursor_signalMissingFile_and_conflictCopyAlwaysFromZero() {
        assertFalse(SyncCursor.resolve(size = -1L, cursor = 10L, conflictCopy = false).read)
        val copy = SyncCursor.resolve(size = 300L, cursor = 999L, conflictCopy = true)
        assertTrue(copy.read)
        assertEquals(0L, copy.offset)
        assertFalse(copy.shrunk, "冲突副本从 0 重读但不算游标重置")
    }

    // ---------- 幂等重放（同 uid 重复行） ----------

    @Test
    fun duplicateRow_decodesIdentically_andLwwTreatsAsEqual() {
        val raw = SyncWire.encodeRow(
            "iphone-jack", "chat_sessions", "uid-1", SyncWire.OP_UPSERT, 42L,
            buildJsonObject { put("id", "session_sev") },
        ).trimEnd('\n')
        val first = ((SyncWire.decode(raw) as DecodeOutcome.Ok).line) as RowLine
        val second = ((SyncWire.decode(raw) as DecodeOutcome.Ok).line) as RowLine
        assertEquals(first, second, "同 uid 重复行解析结果必须一致（重放不产生分叉）")
        // 同一 (rev, dev) 的重放：判为 EQUAL → 引擎走 duplicate-ignored，不重复落库
        assertEquals(LwwDecision.EQUAL, Lww.decide(first.rev, first.dev, second.rev, second.dev))
    }

    // ---------- 设置键（kv）行往返 ----------

    @Test
    fun kvLine_roundTrips_upsertAndDelete() {
        val upsert = SyncWire.encodeKv("mac-jack", "prompt_x", SyncWire.OP_UPSERT, 7L, "值")
        assertTrue(upsert.endsWith("\n"))
        val up = ((SyncWire.decode(upsert.trimEnd('\n')) as DecodeOutcome.Ok).line) as KvLine
        assertEquals("prompt_x", up.key)
        assertEquals(SyncWire.OP_UPSERT, up.op)
        assertEquals(7L, up.rev)
        assertEquals("值", up.value)

        val del = ((SyncWire.decode(SyncWire.encodeKv("mac-jack", "prompt_x", SyncWire.OP_DELETE, 8L, null).trimEnd('\n')) as DecodeOutcome.Ok).line) as KvLine
        assertEquals(SyncWire.OP_DELETE, del.op)
        assertEquals(null, del.value)
    }

    @Test
    fun kvLine_upsertWithoutValue_isSkipped() {
        assertTrue(
            SyncWire.decode("""{"v":1,"t":"kv","dev":"d","key":"k","op":"upsert","rev":1}""") is DecodeOutcome.Skipped,
        )
    }
}
