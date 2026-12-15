package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.MoodLabel
import com.rhodes.privatechat.shared.domain.persona.MoodPresentation
import com.rhodes.privatechat.shared.domain.persona.MoodStateStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 0.7.0 · 情绪状态查看（设置页「查看当前状态」用，纯文字：情绪 / 起因 / 挂账 / 关系两轴）。
 *
 * 原则：**只显示文字状态，不显示数值/倒计时**（用户要求：让玩家靠读人猜，不给进度条）。
 * 所有方法同步读 DB，Swift 侧应在后台队列调用。
 */
class MoodBridge internal constructor(
    database: RhodesDatabase,
    private val runtime: MoodRuntime,
) {
    private val store = MoodStateStore(database)
    private val db = database

    /**
     * 「人格总览」：所有有情绪 或 有性格观察的角色 → JSON 数组：
     * `[{operatorId, name, mood, cause, unresolved, identity, traits:[{situation, behavior, seenCount}]}]`
     *
     * 0.7.0 · 统一人格：把情绪状态 + 关系两轴 + 性格观察（traits）放在同一张卡片里。
     * 只有「有内容」的角色才出现（情绪非平静/挂账 或 有 traits）。
     */
    fun activeStatesJson(): String {
        val names: Map<String, Pair<String, String>> = runCatching {
            db.operatorsQueries.getAllOperators().executeAsList().associate { op ->
                op.id to (op.name to op.userRelation)
            }
        }.getOrDefault(emptyMap())
        val traitsByOp: Map<String, List<Pair<String, String>>> = runCatching {
            db.operatorTraitsQueries.selectAllTraits().executeAsList()
                .filter { it.kind == "trait" }
                .groupBy { it.operatorId }
                .mapValues { (_, rows) ->
                    rows.sortedWith(compareByDescending<com.rhodes.privatechat.shared.db.Operator_traits> { it.seenCount }.thenByDescending { it.lastSeenAt })
                        .take(4)
                        .map { it.situation to it.behavior }
            }
        }.getOrDefault(emptyMap())
        val states = runCatching { store.loadAll() }.getOrDefault(emptyList())
            .associateBy { it.operatorId }
        val ids = (states.keys + traitsByOp.keys).distinct()
        val out = buildJsonArray {
            ids.forEach { operatorId ->
                val state = states[operatorId]?.let { runCatching { runtime.currentState(operatorId) }.getOrNull() ?: it }
                val moodActive = state != null && (state.label != MoodLabel.CALM || state.tab || state.intensity > 0)
                val traits = traitsByOp[operatorId].orEmpty()
                if (!moodActive && traits.isEmpty()) return@forEach
                val meta = names[operatorId]
                add(
                    buildJsonObject {
                        put("operatorId", operatorId)
                        put("name", meta?.first ?: operatorId)
                        put("mood", if (moodActive) MoodPresentation.moodText(state!!.label) else "")
                        put("cause", state?.cause.orEmpty())
                        put("unresolved", state?.tab == true)
                        put("identity", meta?.second.orEmpty())
                        put("traits", buildJsonArray {
                            traits.forEach { (situation, behavior) ->
                                add(buildJsonObject { put("situation", situation); put("behavior", behavior) })
                            }
                        })
                    }
                )
            }
        }
        return out.toString()
    }

    /** 最近状态迁移流水（审计用；只含状态与原因，不含聊天正文）。 */
    fun recentEventsJson(operatorId: String, limit: Int = 20): String {
        val out = buildJsonArray {
            store.recentEvents(operatorId, limit).forEach { e ->
                add(
                    buildJsonObject {
                        put("at", e.at)
                        put("kind", e.kind)
                        put("from", e.fromLabel)
                        put("to", e.toLabel)
                        put("intensity", e.intensity)
                        put("cause", e.cause)
                        put("source", e.source)
                    }
                )
            }
        }
        return out.toString()
    }


    /**
     * 0.7.0 T31 · 性格观察 / 关系事件（operator_traits，**只采不注入**）。
     * 返回该角色的观察项 JSON 数组（按最近出现排序），供自查质量用。
     */
    fun traitsJson(operatorId: String, limit: Int = 50): String {
        val out = buildJsonArray {
            runCatching { db.operatorTraitsQueries.selectTraitsByOwner(operatorId).executeAsList() }
                .getOrDefault(emptyList()).take(limit).forEach { row ->
                    add(
                        buildJsonObject {
                            put("kind", row.kind)
                            put("situation", row.situation)
                            put("behavior", row.behavior)
                            put("evidence", row.evidence)
                            put("seenCount", row.seenCount)
                            put("lastSeenAt", row.lastSeenAt)
                        }
                    )
                }
        }
        return out.toString()
    }

    /** 调试/自检：清空某角色情绪（不动其他数据）。 */
    fun resetState(operatorId: String): Boolean = runCatching {
        runtime.repair(operatorId, reduceTo = 0)
        true
    }.getOrDefault(false)
}
