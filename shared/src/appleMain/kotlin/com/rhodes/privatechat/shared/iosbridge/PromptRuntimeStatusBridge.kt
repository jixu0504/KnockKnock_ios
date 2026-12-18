package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.chat.SystemChatClock
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRepository
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateDefaults
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * R4：正式版「提示词引擎 V2」状态页的数据桥（本地只读，无网络）。
 *
 * 为每个角色汇总：
 * - 情绪（character_state 衰减后主要情绪；无状态时回退 operator.emotion）
 * - 精力（energy 百分比/中文档位）、社交电量（social_battery）
 * - 心情（按主要情绪/精力/社交电量归并的简短标签）
 * - 状态或动作（最近一次 BehaviorDecision 的 intent/interactionStyle；无决策时回退 operator.activity/location）
 * 只输出展示用短标签与数值，不含聊天正文、记忆正文、Prompt 正文或密钥。
 */
class PromptRuntimeStatusBridge(
    private val chatRepo: ChatRepository,
    db: RhodesDatabase,
) {
    private val editor = com.rhodes.privatechat.shared.domain.persona.definition.PersonaEditor(db)

    // Local editing only. Never route the contents to status diagnostics.
    fun editPersona(id: String, action: String, revision: String, target: Long, input: String): String =
        editor.run(id, action, revision, target, input, clock.nowMillis())

    private val stateRepository = CharacterStateRepository(db)
    private val decisionRepository = BehaviorDecisionRepository(db)
    private val clock = SystemChatClock()

    fun characterStatesJson(): String {
        val now = clock.nowMillis()
        val sessions = runCatching { kotlinx.coroutines.runBlocking { chatRepo.getAllSessionsSync() } }.getOrDefault(emptyList())
        val chatCountByOperator = HashMap<String, Int>()
        val lastChatByOperator = HashMap<String, Long>()
        for (session in sessions) {
            val opId = session.operatorId
            if (opId.isBlank() || opId == "user" || opId.startsWith("group_")) continue
            val count = runCatching { kotlinx.coroutines.runBlocking { chatRepo.getMessagesSync(session.id).size } }.getOrDefault(0)
            chatCountByOperator[opId] = (chatCountByOperator[opId] ?: 0) + count
            lastChatByOperator[opId] = maxOf(lastChatByOperator[opId] ?: 0L, session.lastTime)
        }
        val operators = runCatching { kotlinx.coroutines.runBlocking { chatRepo.getAllOperatorsSync() } }.getOrDefault(emptyList())
            .filter { it.id != "user" && !it.id.startsWith("group_") }
            .sortedWith(
                compareByDescending<com.rhodes.privatechat.shared.model.Operator> { chatCountByOperator[it.id] ?: 0 }
                    .thenByDescending { lastChatByOperator[it.id] ?: 0L }
                    .thenBy { it.name }
            )
        val arr = buildJsonArray {
            for (op in operators) {
                val global = runCatching { stateRepository.readGlobal(op.id, now) }.getOrNull()
                val state = global?.decayed
                val snapshotExists = runCatching { stateRepository.getStateRow(op.id) != null }.getOrDefault(false)
                val emotions = state?.emotion?.filter { it.intensity > 0.05 }?.sortedByDescending { it.intensity }.orEmpty()
                val emotionLabel = if (emotions.isNotEmpty()) {
                    emotions.take(2).joinToString("、") { "${emotionTypeLabel(it.type)} ${(it.intensity * 100).toInt()}%" }
                } else op.emotion.ifBlank { "平静" }
                val energy = state?.energy ?: CharacterStateDefaults.ENERGY_BASELINE
                val social = state?.socialBattery ?: CharacterStateDefaults.SOCIAL_BATTERY_BASELINE
                val latestDecision = runCatching { decisionRepository.listByCharacter(op.id).maxByOrNull { it.createdAt } }.getOrNull()
                val action = if (latestDecision != null) {
                    "${intentLabel(latestDecision.content.intent)} · ${styleLabel(latestDecision.content.interactionStyle)}"
                } else {
                    listOf(op.activity, op.location).map { it.trim() }.filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "待机中" }
                }
                add(buildJsonObject {
                    put("characterId", op.id)
                    put("name", op.name)
                    put("avatarId", op.avatarUri)
                    put("emotion", emotionLabel)
                    put("energyPercent", (energy.coerceIn(0.0, 1.0) * 100).toInt())
                    put("energyLabel", energyLabel(energy))
                    put("socialBatteryPercent", (social.coerceIn(0.0, 1.0) * 100).toInt())
                    put("socialBatteryLabel", socialLabel(social))
                    put("mood", moodLabel(emotions.map { it.type }, energy, social, op.emotion))
                    put("action", action)
                    put("hasState", snapshotExists)
                    put("updatedAt", state?.updatedAt ?: 0L)
                    put("chatCount", chatCountByOperator[op.id] ?: 0)
                    put("lastChatAt", lastChatByOperator[op.id] ?: 0L)
                })
            }
        }
        return arr.toString()
    }

    private fun emotionTypeLabel(type: String): String = when (type.lowercase()) {
        "joy", "happy", "happiness" -> "开心"
        "sad", "sadness" -> "难过"
        "anger", "angry" -> "生气"
        "fear", "anxiety", "anxious" -> "紧张"
        "surprise", "surprised" -> "惊讶"
        "affection", "love", "warmth" -> "亲近"
        "trust" -> "信任"
        "shame", "guilt" -> "愧疚"
        "calm", "neutral" -> "平静"
        else -> type.ifBlank { "平静" }
    }

    private fun energyLabel(value: Double): String = when {
        value >= 0.75 -> "充沛"
        value >= 0.5 -> "正常"
        value >= 0.25 -> "有点累"
        else -> "很疲惫"
    }

    private fun socialLabel(value: Double): String = when {
        value >= 0.75 -> "想交流"
        value >= 0.5 -> "正常"
        value >= 0.25 -> "想安静一会儿"
        else -> "需要独处"
    }

    private fun moodLabel(types: List<String>, energy: Double, social: Double, fallback: String): String {
        val t = types.map { it.lowercase() }.toSet()
        return when {
            t.any { it in setOf("anger", "angry", "fear", "anxiety", "anxious") } -> "有些紧绷"
            t.any { it in setOf("sad", "sadness", "guilt", "shame") } -> "偏低落"
            t.any { it in setOf("joy", "happy", "happiness", "affection", "love", "warmth") } -> "心情不错"
            energy < 0.35 || social < 0.35 -> "有些累"
            else -> fallback.ifBlank { "平静" }
        }
    }

    private fun intentLabel(intent: String): String = when (intent) {
        "respond" -> "准备回应"
        "refuse" -> "保持距离"
        "boundary" -> "划清界限"
        "share_initiative" -> "主动分享"
        "stay_silent" -> "安静陪伴"
        else -> "准备回应"
    }

    private fun styleLabel(style: String): String = when (style) {
        "warm" -> "温和"
        "playful_defensive" -> "俏皮防备"
        "guarded" -> "谨慎"
        "cold" -> "冷淡"
        "formal" -> "正式"
        else -> "自然"
    }
}
