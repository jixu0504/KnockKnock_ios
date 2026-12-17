package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.state.Facets

/**
 * 正式版 V2：对话带来的基础状态变化（每轮聊天消耗少量精力/社交电量，随已有衰减机制恢复）。
 *
 * - 由 Coordinator 在开启 applyChatStateDynamics 时附加到 StateUpdater 输入（不改变 BehaviorEngine
 *   规则命中记录，也不改变 Legacy 路径）；
 * - 优先级 1：低于现有情绪/边界/好感等规则，因此同一 facet 若被高优先级规则（如好感 +0.05、
 *   辱骂 -0.05）覆盖时以规则为准，否则使用这里的对话消耗；
 * - 精力每轮 pre -0.012 / post -0.004；社交电量每轮 pre -0.006 / post -0.002；随时间按既有半衰期
 *   （精力 8h、社交电量 2h）回归基准，保证不会只降不回。
 */
object ChatStateDynamics {
    const val RULE_ID = "chat_state_dynamics"
    const val PRE_ENERGY_DELTA = -0.012
    const val POST_ENERGY_DELTA = -0.004
    const val PRE_SOCIAL_DELTA = -0.006
    const val POST_SOCIAL_DELTA = -0.002

    fun baselineProposals(phase: String): List<StateProposal> = when (phase) {
        DecisionPhase.PRE -> listOf(
            StateProposal(
                facet = Facets.ENERGY, mode = ProposalModes.DELTA, delta = PRE_ENERGY_DELTA,
                phase = phase, confidence = 1.0, reason = "chat_turn_cost", ruleId = RULE_ID, ruleVersion = 1, priority = 1,
            ),
            StateProposal(
                facet = Facets.SOCIAL_BATTERY, mode = ProposalModes.DELTA, delta = PRE_SOCIAL_DELTA,
                phase = phase, confidence = 1.0, reason = "chat_turn_cost", ruleId = RULE_ID, ruleVersion = 1, priority = 1,
            ),
        )
        DecisionPhase.POST -> listOf(
            StateProposal(
                facet = Facets.ENERGY, mode = ProposalModes.DELTA, delta = POST_ENERGY_DELTA,
                phase = phase, confidence = 1.0, reason = "chat_turn_cost", ruleId = RULE_ID, ruleVersion = 1, priority = 1,
            ),
            StateProposal(
                facet = Facets.SOCIAL_BATTERY, mode = ProposalModes.DELTA, delta = POST_SOCIAL_DELTA,
                phase = phase, confidence = 1.0, reason = "chat_turn_cost", ruleId = RULE_ID, ruleVersion = 1, priority = 1,
            ),
        )
        else -> emptyList()
    }
}
