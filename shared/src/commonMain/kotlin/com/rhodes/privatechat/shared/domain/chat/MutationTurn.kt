package com.rhodes.privatechat.shared.domain.chat

/**
 * M2-F-04 · regenerate / continue 独立 mutation turn 身份（不新增 Schema）。
 *
 * 复用既有 reply_turns 租约/状态机：
 * - id = `mutation:<sessionId>:<type>:<sourceReplyId>:<operationId>`（操作幂等键；同一 operationId 重复执行命中同一 turn）。
 * - triggerKind = `private_regenerate` / `private_continue`（区别于 manual/group_auto，不影响既有启动补齐查询）。
 * - sourceMessageId = NULL（避免 reply_turns_manual_source_unique 唯一索引限制多次变更同一回复）。
 * - autoPlanToken = 编码后的 mutation 元数据（`mutation:v1|type|sourceReplyId|parentTurnId|sourceHash`）；
 *   既有唯一索引仅约束 triggerKind='group_auto'，因此不冲突。
 * - lease/claim/complete/fail/release/cancel 全部沿用既有 reply_turns 状态机与恢复语义。
 */
object MutationTurnIdentity {
    const val TRIGGER_REGENERATE = "private_regenerate"
    const val TRIGGER_CONTINUE = "private_continue"
    const val TYPE_REGENERATE = "regenerate"
    const val TYPE_CONTINUE = "continue"
    const val METADATA_PREFIX = "mutation:v1"
    private const val META_SEP = "|"

    data class Meta(
        val operationType: String,
        val sourceReplyId: Long,
        val parentTurnId: String,
        val sourceReplyHash: String,
    )

    fun triggerKindFor(operationType: String): String? = when (operationType) {
        TYPE_REGENERATE -> TRIGGER_REGENERATE
        TYPE_CONTINUE -> TRIGGER_CONTINUE
        else -> null
    }

    fun operationTypeForTrigger(triggerKind: String): String? = when (triggerKind) {
        TRIGGER_REGENERATE -> TYPE_REGENERATE
        TRIGGER_CONTINUE -> TYPE_CONTINUE
        else -> null
    }

    fun isMutationTrigger(triggerKind: String): Boolean = triggerKind == TRIGGER_REGENERATE || triggerKind == TRIGGER_CONTINUE

    /** 允许的 operationId：1..64 位字母数字下划线连字符（外部传入非法则拒绝）。 */
    fun isValidOperationId(operationId: String): Boolean =
        operationId.length in 1..64 && operationId.all { it.isLetterOrDigit() || it == '_' || it == '-' }

    fun newOperationId(random: kotlin.random.Random = kotlin.random.Random.Default): String {
        val hex = "0123456789abcdef"
        return buildString(24) { repeat(24) { append(hex[random.nextInt(16)]) } }
    }

    fun turnId(sessionId: String, operationType: String, sourceReplyId: Long, operationId: String): String =
        "mutation:$sessionId:$operationType:$sourceReplyId:$operationId"

    fun encodeMetadata(meta: Meta): String = listOf(
        METADATA_PREFIX,
        meta.operationType,
        meta.sourceReplyId.toString(),
        meta.parentTurnId.ifBlank { "-" },
        meta.sourceReplyHash.ifBlank { "-" },
    ).joinToString(META_SEP)

    fun parseMetadata(raw: String): Meta? {
        val parts = raw.split(META_SEP)
        if (parts.size != 5 || parts[0] != METADATA_PREFIX) return null
        val type = parts[1].takeIf { operationTypeForTrigger(triggerKindFor(it).orEmpty()) != null } ?: return null
        val sourceId = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
        val parent = parts[3].takeIf { it != "-" }.orEmpty()
        val hash = parts[4].takeIf { it != "-" }.orEmpty()
        if (hash.isNotEmpty() && hash.any { it !in "0123456789abcdef" }) return null
        return Meta(type, sourceId, parent, hash)
    }

    /** 16 位 FNV-1a 64 十六进制（用于判断 regenerate 后原回复是否已被替换；不是安全哈希）。 */
    fun contentHash(content: String): String {
        var h = 0xcbf29ce484222325UL
        for (b in content.encodeToByteArray()) {
            h = h xor b.toUByte().toULong()
            h *= 0x100000001b3UL
        }
        return h.toString(16).padStart(16, '0')
    }
}
