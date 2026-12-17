package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.state.Facets
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * 正式版 V2：对话带来的状态变化（更贴近现实：按消息长度、时段、休息语义计算消耗与恢复）。
 *
 * 规则（Asia/Shanghai 时区）：
 * - 精力消耗与消息长度正相关：pre 阶段基础 -0.004、随用户输入长度最多再 -0.006；post 阶段
 *   基础 -0.003、随用户+回复总长度最多再 -0.005；深夜（23:00–05:59）消耗 ×1.3，早晨（06:00–08:59）×0.9；
 * - 社交电量消耗同样与对话长度相关但更轻：pre -0.002 ~ -0.006；post -0.001 ~ -0.004；
 * - 休息语义（用户说「晚安 / 睡觉 / 休息 / 先不聊 / 明天见 / 拜拜」等）：回复完成后 post 转为恢复
 *   精力 +0.025、社交电量 +0.012，不扣 post 消耗；
 * - 关键词行为信号（好感/感谢/道歉/难过/玩笑/辱骂）由既有规则处理且优先级高于这里的消耗；
 * - 时间衰减恢复沿用既有 CharacterStateDecay：精力半衰期 8h 回归 0.8，社交电量半衰期 2h 回归 0.85。
 *
 * 历史/单测兼容：Coordinator 默认 applyChatStateDynamics=false；baselineProposals 作为未提供具体
 * 消耗覆盖时的旧固定值回退。
 */
object ChatStateDynamics {
    const val RULE_ID = "chat_state_dynamics"
    const val PRE_ENERGY_DELTA = -0.012
    const val POST_ENERGY_DELTA = -0.004
    const val PRE_SOCIAL_DELTA = -0.006
    const val POST_SOCIAL_DELTA = -0.002

    private val BEIJING = TimeZone.of("Asia/Shanghai")
    private val REST_KEYWORDS = listOf("晚安", "睡觉", "去睡", "休息", "先不聊", "明天见", "拜拜", "好困", "困了")

    data class TurnCost(
        val energyDelta: Double,
        val socialDelta: Double,
        val reason: String,
        val restRecovery: Boolean = false,
    )

    private fun nightFactor(hour: Int): Double = when {
        hour >= 23 || hour < 6 -> 1.3
        hour in 6..8 -> 0.9
        else -> 1.0
    }

    private fun hourOf(nowMs: Long): Int =
        Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(BEIJING).hour

    /** 用户消息阶段（pre）的消耗：只依赖用户输入长度与时段。 */
    fun preCost(userText: String, nowMs: Long): TurnCost {
        val factor = nightFactor(hourOf(nowMs))
        val userLen = userText.trim().length
        val energy = -(0.004 + 0.006 * (userLen / 240.0).coerceIn(0.0, 1.0)) * factor
        val social = -(0.002 + 0.004 * (userLen / 300.0).coerceIn(0.0, 1.0)) * factor
        return TurnCost(energyDelta = energy, socialDelta = social, reason = "chat_turn_cost")
    }

    /** 回复完成阶段（post）的消耗；若用户表达休息/道别，则改为恢复精力与社交电量。 */
    fun postCost(userText: String, assistantText: String, nowMs: Long): TurnCost {
        if (REST_KEYWORDS.any { userText.contains(it) }) {
            return TurnCost(
                energyDelta = 0.025,
                socialDelta = 0.012,
                reason = "rest_recovery",
                restRecovery = true,
            )
        }
        val factor = nightFactor(hourOf(nowMs))
        val totalLen = userText.trim().length + assistantText.trim().length
        val energy = -(0.003 + 0.005 * (totalLen / 600.0).coerceIn(0.0, 1.0)) * factor
        val social = -(0.001 + 0.003 * (totalLen / 700.0).coerceIn(0.0, 1.0)) * factor
        return TurnCost(energyDelta = energy, socialDelta = social, reason = "chat_turn_cost")
    }

    fun baselineProposals(phase: String): List<StateProposal> = when (phase) {
        DecisionPhase.PRE -> proposals(phase, PRE_ENERGY_DELTA, PRE_SOCIAL_DELTA, "chat_turn_cost")
        DecisionPhase.POST -> proposals(phase, POST_ENERGY_DELTA, POST_SOCIAL_DELTA, "chat_turn_cost")
        else -> emptyList()
    }

    /** 由 hooks 按实际消息长度/时段/休息语义传入的具体消耗覆盖。 */
    fun proposals(phase: String, energyDelta: Double?, socialDelta: Double?, reason: String): List<StateProposal> {
        if (phase != DecisionPhase.PRE && phase != DecisionPhase.POST) return emptyList()
        val out = ArrayList<StateProposal>(2)
        if (energyDelta != null && energyDelta != 0.0) {
            out.add(
                StateProposal(
                    facet = Facets.ENERGY, mode = ProposalModes.DELTA, delta = energyDelta,
                    phase = phase, confidence = 1.0, reason = reason.take(80), ruleId = RULE_ID, ruleVersion = 2, priority = 1,
                )
            )
        }
        if (socialDelta != null && socialDelta != 0.0) {
            out.add(
                StateProposal(
                    facet = Facets.SOCIAL_BATTERY, mode = ProposalModes.DELTA, delta = socialDelta,
                    phase = phase, confidence = 1.0, reason = reason.take(80), ruleId = RULE_ID, ruleVersion = 2, priority = 1,
                )
            )
        }
        return out
    }
}
