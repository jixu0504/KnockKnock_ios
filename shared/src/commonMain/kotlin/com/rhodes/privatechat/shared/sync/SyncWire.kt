package com.rhodes.privatechat.shared.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 同步日志的行编解码（计划书 v1.1 §5.2）。
 *
 * 一行一条变更，UTF-8 + `\n` 结尾；格式：
 * ```json
 * {"v":1,"t":"hello","dev":"iphone-jack","name":"…","platform":"ios","at":1767000000000}
 * {"v":1,"t":"row","dev":"iphone-jack","uid":"a91f…","tbl":"chat_messages","op":"upsert","rev":1234,"row":{…}}
 * {"v":1,"t":"row","dev":"iphone-jack","uid":"b02e…","tbl":"chat_messages","op":"delete","rev":1235}
 * ```
 *
 * 本文件是纯逻辑：不碰文件、不碰数据库，因此可在 commonTest 里直接断言往返与容错。
 */
object SyncWire {

    /** 当前可解析的格式版本；`v` 更大的行一律跳过并记诊断（§5.2 向前兼容）。 */
    const val VERSION: Int = 1

    const val LINE_KIND_HELLO = "hello"
    const val LINE_KIND_ROW = "row"
    const val LINE_KIND_KV = "kv"

    const val OP_UPSERT = "upsert"
    const val OP_DELETE = "delete"

    val TABLES: Set<String> = setOf("chat_messages", "chat_sessions", "operators", "relationships")

    /** 行尾分隔符。写方必须补齐；读方按它切分并把末尾半行退回游标（§5.4）。 */
    const val LINE_SEPARATOR = '\n'

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ---------- 编码 ----------

    fun encodeHello(dev: String, name: String, platform: String, at: Long): String =
        buildJsonObject {
            put("v", VERSION)
            put("t", LINE_KIND_HELLO)
            put("dev", dev)
            put("name", name)
            put("platform", platform)
            put("at", at)
        }.let { it.toString() } + LINE_SEPARATOR

    fun encodeRow(
        dev: String,
        tbl: String,
        uid: String,
        op: String,
        rev: Long,
        row: JsonObject?,
    ): String {
        require(tbl in TABLES) { "unknown table: $tbl" }
        require(op == OP_UPSERT || op == OP_DELETE) { "unknown op: $op" }
        val obj = buildJsonObject {
            put("v", VERSION)
            put("t", LINE_KIND_ROW)
            put("dev", dev)
            put("uid", uid)
            put("tbl", tbl)
            put("op", op)
            put("rev", rev)
            if (row != null) put("row", row)
        }
        return obj.toString() + LINE_SEPARATOR
    }

    /**
     * 设置键同步行（`t:"kv"`）：`prompt_*` / identity 等白名单键，一条一键。
     * `value` 在 `op:"delete"` 时缺省；`op:"upsert"` 时必须出现（可为空串）。
     */
    fun encodeKv(dev: String, key: String, op: String, rev: Long, value: String?): String {
        require(op == OP_UPSERT || op == OP_DELETE) { "unknown op: $op" }
        val obj = buildJsonObject {
            put("v", VERSION)
            put("t", LINE_KIND_KV)
            put("dev", dev)
            put("key", key)
            put("op", op)
            put("rev", rev)
            if (value != null) put("value", value)
        }
        return obj.toString() + LINE_SEPARATOR
    }

    /**
     * 解析一行（不含 `\n`）。任何问题都收敛成 [DecodeOutcome.Skipped]：
     * 单行问题不得阻断整批（§5.4 第 5 条）。
     */
    fun decode(line: String): DecodeOutcome {
        val trimmed = line.trim().removeSuffix("\r")
        if (trimmed.isEmpty()) return DecodeOutcome.Skipped("empty-line")
        val element = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
            ?: return DecodeOutcome.Skipped("bad-json")
        val obj = element as? JsonObject ?: return DecodeOutcome.Skipped("not-an-object")

        val version = obj.long("v") ?: return DecodeOutcome.Skipped("missing-v")
        if (version > VERSION) return DecodeOutcome.Skipped("future-version:$version")

        val kind = obj.str("t") ?: return DecodeOutcome.Skipped("missing-t")
        return when (kind) {
            LINE_KIND_HELLO -> {
                val dev = obj.str("dev") ?: return DecodeOutcome.Skipped("hello-missing-dev")
                DecodeOutcome.Ok(
                    HelloLine(
                        dev = dev,
                        name = obj.str("name").orEmpty(),
                        platform = obj.str("platform").orEmpty(),
                        at = obj.long("at") ?: 0L,
                    ),
                )
            }
            LINE_KIND_ROW -> {
                val dev = obj.str("dev") ?: return DecodeOutcome.Skipped("row-missing-dev")
                val uid = obj.str("uid") ?: return DecodeOutcome.Skipped("row-missing-uid")
                val tbl = obj.str("tbl") ?: return DecodeOutcome.Skipped("row-missing-tbl")
                if (tbl !in TABLES) return DecodeOutcome.Skipped("unknown-tbl:$tbl")
                val op = obj.str("op") ?: return DecodeOutcome.Skipped("row-missing-op")
                if (op != OP_UPSERT && op != OP_DELETE) return DecodeOutcome.Skipped("unknown-op:$op")
                val rev = obj.long("rev") ?: return DecodeOutcome.Skipped("row-missing-rev")
                val row = obj["row"] as? JsonObject
                if (op == OP_UPSERT && row == null) return DecodeOutcome.Skipped("upsert-without-row")
                DecodeOutcome.Ok(
                    RowLine(dev = dev, tbl = tbl, uid = uid, op = op, rev = rev, row = row),
                )
            }
            LINE_KIND_KV -> {
                val dev = obj.str("dev") ?: return DecodeOutcome.Skipped("kv-missing-dev")
                val key = obj.str("key") ?: return DecodeOutcome.Skipped("kv-missing-key")
                val op = obj.str("op") ?: return DecodeOutcome.Skipped("kv-missing-op")
                if (op != OP_UPSERT && op != OP_DELETE) return DecodeOutcome.Skipped("kv-unknown-op:$op")
                val rev = obj.long("rev") ?: return DecodeOutcome.Skipped("kv-missing-rev")
                val value = obj.str("value")
                if (op == OP_UPSERT && value == null) return DecodeOutcome.Skipped("kv-upsert-without-value")
                DecodeOutcome.Ok(KvLine(dev = dev, key = key, op = op, rev = rev, value = value))
            }
            else -> DecodeOutcome.Skipped("unknown-t:$kind")
        }
    }

    // ---------- 行字段读取（引擎与 UI 共用） ----------

    fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

    /** 宽松取字符串：数字/布尔也转文本（对端可能把 INTEGER 写成数字）。 */
    fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    fun JsonObject.int(key: String, default: Long = 0L): Long = long(key) ?: default
}

sealed interface SyncLine {
    val dev: String
}

data class HelloLine(
    override val dev: String,
    val name: String,
    val platform: String,
    val at: Long,
) : SyncLine

data class RowLine(
    override val dev: String,
    val tbl: String,
    val uid: String,
    val op: String,
    val rev: Long,
    val row: JsonObject?,
) : SyncLine

/** 设置键同步行：一条键值变更（`prompt_*` / identity 白名单）。 */
data class KvLine(
    override val dev: String,
    val key: String,
    val op: String,
    val rev: Long,
    val value: String?,
) : SyncLine

sealed interface DecodeOutcome {
    data class Ok(val line: SyncLine) : DecodeOutcome
    data class Skipped(val reason: String) : DecodeOutcome
}