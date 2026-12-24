package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.state.Facets

/**
 * M2-D · 内置确定性行为规则（首版）。
 *
 * 设计依据：M2 总体设计 §7.4 / §7.5 + M2-D 设计 §8。
 * 规则按优先级分层（数值越大越优先）：
 *   100 insult_boundary           辱骂 → 设定边界（规则层安全边界兜底）
 *    95 stay_silent_when_exhausted 精力极低 → stay_silent + initiative=none
 *    90 apology_deescalate        真诚道歉 → 降级冲突 / 缓和情绪
 *    80 affection_warmth          好感 / 感谢 → 温暖 + 提升 joy
 *    70 distress_comfort          用户痛苦 → 安抚 + 提升 calm
 *    60 playful_teasing            playful → 轻松风格
 *    55 high_tension_guarded       会话 tension ≥ 0.6 → 收敛/受控
 *    50 low_energy_restraint       精力 < 0.35 → 收敛表达
 *    10 definition_baseline        结构化 Definition 特征映射（人格差异来自 Definition 输入）
 *     0 neutral_baseline           永远命中的中性兜底
 *
 * 规则不直接决定数据库最终状态：只产出 partial content + StateProposal（由 StateUpdater 校验后交 Repository）。
 */
object BuiltInBehaviorRules {

    fun all(): List<BehaviorRule> = listOf(
        InsultBoundaryRule,
        StaySilentWhenExhaustedRule,
        ApologyDeescalateRule,
        AffectionWarmthRule,
        DistressComfortRule,
        PlayfulTeasingRule,
        HighTensionGuardedRule,
        LowEnergyRestraintRule,
        LowSocialBatteryBoundaryRule,
        DefinitionBaselineRule,
        NeutralBaselineRule,
    )

    private fun proposal(
        facet: String,
        mode: String,
        delta: Double? = null,
        absolute: Double? = null,
        emotionType: String = "",
        phase: String,
        confidence: Double,
        reason: String,
        ruleId: String,
    ): StateProposal = StateProposal(
        facet = facet, mode = mode, delta = delta, absolute = absolute, emotionType = emotionType,
        phase = phase, confidence = confidence, reason = reason, ruleId = ruleId,
    )

    /** 100 · 明确辱骂信号 → 边界决策 + 负面情绪/社交电量/张力变化。 */
    object InsultBoundaryRule : BehaviorRule {
        override val id = "insult_boundary"
        override val version = 1
        override val priority = 100
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            if (!input.hasSignal(SignalTypes.USER_INSULT)) return RuleEvaluation.NotMatched
            val conf = input.signalConfidence(SignalTypes.USER_INSULT)
            val intensity = input.acceptedSignals.filter { it.type == SignalTypes.USER_INSULT }.mapNotNull { it.params["intensity"] }.maxOrNull() ?: 0.5
            val proposals = ArrayList<StateProposal>()
            proposals.add(
                proposal(Facets.EMOTION, ProposalModes.DELTA, delta = 0.15 * (0.5 + 0.5 * intensity), emotionType = "anger", phase = input.phase, confidence = conf, reason = "user_insult", ruleId = id),
            )
            proposals.add(
                proposal(Facets.SOCIAL_BATTERY, ProposalModes.DELTA, delta = -0.05, phase = input.phase, confidence = conf, reason = "user_insult", ruleId = id),
            )
            if (input.sessionAvailable) {
                proposals.add(
                    proposal(Facets.TENSION, ProposalModes.DELTA, delta = 0.10, phase = input.phase, confidence = conf, reason = "user_insult", ruleId = id),
                )
            }
            return RuleEvaluation.Matched(
                content = PartialDecisionContent(
                    intent = "respond",
                    interactionStyle = "guarded",
                    initiative = "low",
                    emotionalExpression = "restrained",
                    conflictStrategy = "set_boundary",
                    socialBoundary = "closed",
                ),
                proposals = proposals,
                confidence = conf,
                reason = "signal:${SignalTypes.USER_INSULT}",
            )
        }
    }

    /** 95 · 精力极低（≤0.15）→ 保持沉默、无主动性（一致性约束 stay_silent ⇒ initiative=none 由规则自行满足）。 */
    object StaySilentWhenExhaustedRule : BehaviorRule {
        override val id = "stay_silent_when_exhausted"
        override val version = 2
        override val priority = 95
        override val allowedFacets: Set<String> = emptySet()
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            val threshold = 0.15 * ResourceExpressionPolicy.energyImpact(input.definition)
            if (input.globalState.energy > threshold) return RuleEvaluation.NotMatched
            return RuleEvaluation.Matched(
                content = PartialDecisionContent(
                    intent = "stay_silent",
                    interactionStyle = "guarded",
                    initiative = "none",
                    emotionalExpression = "flat",
                    conflictStrategy = "none",
                    socialBoundary = "closed",
                ),
                proposals = emptyList(),
                confidence = 1.0,
                reason = "energy=${input.globalState.energy} <= $threshold",
            )
        }
    }

    /** 90 · 真诚道歉 → 缓和冲突 / 降低 anger 与 tension。 */
    object ApologyDeescalateRule : BehaviorRule {
        override val id = "apology_deescalate"
        override val version = 1
        override val priority = 90
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            if (!input.hasSignal(SignalTypes.USER_APOLOGY)) return RuleEvaluation.NotMatched
            val conf = input.signalConfidence(SignalTypes.USER_APOLOGY)
            val proposals = ArrayList<StateProposal>()
            proposals.add(
                proposal(Facets.EMOTION, ProposalModes.DELTA, delta = -0.15, emotionType = "anger", phase = input.phase, confidence = conf, reason = "user_apology", ruleId = id),
            )
            if (input.sessionAvailable) {
                proposals.add(
                    proposal(Facets.TENSION, ProposalModes.DELTA, delta = -0.10, phase = input.phase, confidence = conf, reason = "user_apology", ruleId = id),
                )
            }
            return RuleEvaluation.Matched(
                content = PartialDecisionContent(
                    intent = "respond",
                    interactionStyle = "warm",
                    initiative = "low",
                    emotionalExpression = "restrained",
                    conflictStrategy = "deescalate",
                    socialBoundary = "cautious",
                ),
                proposals = proposals,
                confidence = conf,
                reason = "signal:${SignalTypes.USER_APOLOGY}",
            )
        }
    }

    /** 80 · 好感 / 感谢 → 温暖回应；joy 使用 ABSOLUTE(max(old,0.4)) 情绪语义。 */
    object AffectionWarmthRule : BehaviorRule {
        override val id = "affection_warmth"
        override val version = 1
        override val priority = 80
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            val types = listOf(SignalTypes.USER_AFFECTION, SignalTypes.USER_GRATITUDE).filter { input.hasSignal(it) }
            if (types.isEmpty()) return RuleEvaluation.NotMatched
            val conf = types.maxOf { input.signalConfidence(it) }
            val proposals = ArrayList<StateProposal>()
            proposals.add(
                proposal(Facets.EMOTION, ProposalModes.ABSOLUTE, absolute = 0.4, emotionType = "joy", phase = input.phase, confidence = conf, reason = "affection", ruleId = id),
            )
            proposals.add(
                proposal(Facets.SOCIAL_BATTERY, ProposalModes.DELTA, delta = 0.05, phase = input.phase, confidence = conf, reason = "affection", ruleId = id),
            )
            if (input.sessionAvailable) {
                proposals.add(
                    proposal(Facets.TENSION, ProposalModes.DELTA, delta = -0.05, phase = input.phase, confidence = conf, reason = "affection", ruleId = id),
                )
            }
            return RuleEvaluation.Matched(
                content = PartialDecisionContent(
                    intent = "respond",
                    interactionStyle = "warm",
                    initiative = "low",
                    emotionalExpression = "expressive",
                    conflictStrategy = "none",
                    socialBoundary = "open",
                ),
                proposals = proposals,
                confidence = conf,
                reason = "signal:" + types.joinToString(","),
            )
        }
    }

    /** 70 · 用户痛苦 → 安抚；calm ABSOLUTE(max(old,0.25))。 */
    object DistressComfortRule : BehaviorRule {
        override val id = "distress_comfort"
        override val version = 1
        override val priority = 70
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            if (!input.hasSignal(SignalTypes.USER_DISTRESS)) return RuleEvaluation.NotMatched
            val conf = input.signalConfidence(SignalTypes.USER_DISTRESS)
            return RuleEvaluation.Matched(
                content = PartialDecisionContent(
                    intent = "respond",
                    interactionStyle = "warm",
                    initiative = "low",
                    emotionalExpression = "restrained",
                    conflictStrategy = "deescalate",
                    socialBoundary = "open",
                ),
                proposals = listOf(
                    proposal(Facets.EMOTION, ProposalModes.ABSOLUTE, absolute = 0.25, emotionType = "calm", phase = input.phase, confidence = conf, reason = "user_distress", ruleId = id),
                ),
                confidence = conf,
                reason = "signal:${SignalTypes.USER_DISTRESS}",
            )
        }
    }

    /** 60 · 用户 playful → 轻松调侃风格 + joy +0.10。 */
    object PlayfulTeasingRule : BehaviorRule {
        override val id = "playful_teasing"
        override val version = 1
        override val priority = 60
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            if (!input.hasSignal(SignalTypes.USER_PLAYFUL)) return RuleEvaluation.NotMatched
            val conf = input.signalConfidence(SignalTypes.USER_PLAYFUL)
            return RuleEvaluation.Matched(
                content = PartialDecisionContent(
                    intent = "respond",
                    interactionStyle = "playful_defensive",
                    initiative = "low",
                    emotionalExpression = "expressive",
                    conflictStrategy = "none",
                    socialBoundary = "open",
                ),
                proposals = listOf(
                    proposal(Facets.EMOTION, ProposalModes.DELTA, delta = 0.10, emotionType = "joy", phase = input.phase, confidence = conf, reason = "user_playful", ruleId = id),
                ),
                confidence = conf,
                reason = "signal:${SignalTypes.USER_PLAYFUL}",
            )
        }
    }

    /** 55 · 会话 tension ≥ 0.6 → 收敛 / 降级。 */
    object HighTensionGuardedRule : BehaviorRule {
        override val id = "high_tension_guarded"
        override val version = 1
        override val priority = 55
        override val allowedFacets: Set<String> = setOf(Facets.TENSION)
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            val session = input.sessionState ?: return RuleEvaluation.NotMatched
            if (session.tension < 0.6) return RuleEvaluation.NotMatched
            val proposals = if (input.sessionAvailable) {
                listOf(
                    proposal(Facets.TENSION, ProposalModes.DELTA, delta = -0.05, phase = input.phase, confidence = 1.0, reason = "high_tension", ruleId = id),
                )
            } else {
                emptyList()
            }
            return RuleEvaluation.Matched(
                content = PartialDecisionContent(
                    interactionStyle = "guarded",
                    initiative = "low",
                    emotionalExpression = "restrained",
                    conflictStrategy = "deescalate",
                    socialBoundary = "cautious",
                ),
                proposals = proposals,
                confidence = 1.0,
                reason = "session tension=${session.tension} >= 0.6",
            )
        }
    }

    /** 50 · 精力偏低（0.15 < energy < 0.35）→ 收敛表达与主动性（不改变状态）。 */
    object LowEnergyRestraintRule : BehaviorRule {
        override val id = "low_energy_restraint"
        override val version = 2
        override val priority = 50
        override val allowedFacets: Set<String> = emptySet()
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            val e = input.globalState.energy
            val impact = ResourceExpressionPolicy.energyImpact(input.definition)
            if (e <= 0.15 * impact || e >= 0.35 * impact) return RuleEvaluation.NotMatched
            return RuleEvaluation.Matched(
                content = PartialDecisionContent(
                    initiative = "low",
                    emotionalExpression = "restrained",
                ),
                proposals = emptyList(),
                confidence = 1.0,
                reason = "energy=$e in (${0.15 * impact},${0.35 * impact})",
            )
        }
    }

    /**
     * 45 · 社交电量偏低：低于 0.45 → 收敛主动性与表达、社交边界收紧；低于 0.25 → 明显想独处/少社交。
     * 只调整行为字段，不额外改数值（数值由规则消耗/恢复与时间衰减驱动）。
     */
    object LowSocialBatteryBoundaryRule : BehaviorRule {
        override val id = "low_social_battery_boundary"
        override val version = 2
        override val priority = 45
        override val allowedFacets: Set<String> = emptySet()
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            val s = input.globalState.socialBattery
            val impact = ResourceExpressionPolicy.socialImpact(input.definition)
            if (s >= 0.45 * impact) return RuleEvaluation.NotMatched
            val content = if (s < 0.25 * impact) {
                PartialDecisionContent(
                    interactionStyle = "guarded",
                    initiative = "low",
                    emotionalExpression = "restrained",
                    socialBoundary = "closed",
                )
            } else {
                PartialDecisionContent(
                    initiative = "low",
                    emotionalExpression = "restrained",
                    socialBoundary = "cautious",
                )
            }
            return RuleEvaluation.Matched(
                content = content,
                proposals = emptyList(),
                confidence = 1.0,
                reason = "social_battery=$s low",
            )
        }
    }

    /**
     * 10 · 结构化 Definition 基线（人格差异来自 Definition 结构化输入；不使用 privatePrompt 文本）。
     *
     * 稳定 trait id 约定（【裁决】M2-D 首版映射表；未识别的 id 忽略）：
     *   warmth ≥ 0.7 → interactionStyle=warm；reserve ≥ 0.7 → interactionStyle=guarded
     *   expressiveness ≥ 0.7 → emotionalExpression=expressive；≤ 0.3 → restrained
     *   initiative ≥ 0.7 → initiative=high；≤ 0.3 → low
     *   assertiveness ≥ 0.7 → conflictStrategy=defend_position
     *   sociability ≥ 0.7 → socialBoundary=open；≤ 0.3 → closed
     * 结构化 canon 标记：forbid_<field>=<value>（与 BehaviorDecisionRules 一致）用于在基线阶段规避。
     * LegacyFallback / Definition 缺失时 → NotMatched（不读取原始 privatePrompt，行为走信号/状态规则 + neutral）。
     */
    object DefinitionBaselineRule : BehaviorRule {
        override val id = "definition_baseline"
        override val version = 2
        override val priority = 10
        override val allowedFacets: Set<String> = emptySet()

        private fun levelOf(profile: com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile, id: String): Double? =
            profile.coreTraits.firstOrNull { it.id == id }?.level
                ?: profile.socialTraits.firstOrNull { it.id == id }?.level

        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation {
            val profile = input.definition ?: return RuleEvaluation.NotMatched
            val forbids = BehaviorDecisionRules.canonForbids(profile.canonConstraints)
            fun pick(field: String, vararg candidates: String): String? =
                candidates.firstOrNull { it !in forbids[field].orEmpty() }

            var partial = PartialDecisionContent()
            // Explicit dimensions override inferred ones. Reserved and warm can coexist.
            val reserve = levelOf(profile, "reserve") ?: levelOf(profile, "coldness")
            val expression = levelOf(profile, "expressiveness")
                ?: levelOf(profile, "reticence")?.let { 1.0 - it }
                ?: levelOf(profile, "liveliness")
            val position = levelOf(profile, "assertiveness") ?: levelOf(profile, "independence")
            val style = pick(
                "interaction_style",
                *(listOfNotNull(
                    levelOf(profile, "warmth")?.takeIf { it >= 0.7 }?.let { "warm" },
                    reserve?.takeIf { it >= 0.7 }?.let { "guarded" },
                ).toTypedArray()),
            )
            partial = partial.withField("interaction_style", style)
            partial = partial.withField(
                "emotional_expression",
                pick(
                    "emotional_expression",
                    *(listOfNotNull(
                        expression?.takeIf { it >= 0.7 }?.let { "expressive" },
                        expression?.takeIf { it <= 0.3 }?.let { "restrained" },
                    ).toTypedArray()),
                ),
            )
            partial = partial.withField(
                "initiative",
                pick(
                    "initiative",
                    *(listOfNotNull(
                        levelOf(profile, "initiative")?.takeIf { it >= 0.7 }?.let { "high" },
                        levelOf(profile, "initiative")?.takeIf { it <= 0.3 }?.let { "low" },
                    ).toTypedArray()),
                ),
            )
            partial = partial.withField(
                "conflict_strategy",
                pick(
                    "conflict_strategy",
                    *(listOfNotNull(
                        position?.takeIf { it >= 0.7 }?.let { "defend_position" },
                    ).toTypedArray()),
                ),
            )
            partial = partial.withField(
                "social_boundary",
                pick(
                    "social_boundary",
                    *(listOfNotNull(
                        levelOf(profile, "sociability")?.takeIf { it >= 0.7 }?.let { "open" },
                        levelOf(profile, "sociability")?.takeIf { it <= 0.3 }?.let { "closed" },
                    ).toTypedArray()),
                ),
            )
            if (partial.isEmpty) return RuleEvaluation.NotMatched
            return RuleEvaluation.Matched(
                content = partial,
                proposals = emptyList(),
                confidence = 0.6,
                reason = "definition_traits",
            )
        }

        private fun PartialDecisionContent.withField(field: String, value: String?): PartialDecisionContent = when (field) {
            "intent" -> copy(intent = value)
            "interaction_style" -> copy(interactionStyle = value)
            "initiative" -> copy(initiative = value)
            "emotional_expression" -> copy(emotionalExpression = value)
            "conflict_strategy" -> copy(conflictStrategy = value)
            "social_boundary" -> copy(socialBoundary = value)
            else -> this
        }
    }

    /** 0 · 永远命中的中性兜底（respond / warm / low / restrained / none / open；无提案）。 */
    object NeutralBaselineRule : BehaviorRule {
        override val id = "neutral_baseline"
        override val version = 1
        override val priority = 0
        override val allowedFacets: Set<String> = emptySet()
        override fun evaluate(input: BehaviorRuleInput): RuleEvaluation = RuleEvaluation.Matched(
            content = PartialDecisionContent(
                intent = BehaviorWhitelist.NEUTRAL.intent,
                interactionStyle = BehaviorWhitelist.NEUTRAL.interactionStyle,
                initiative = BehaviorWhitelist.NEUTRAL.initiative,
                emotionalExpression = BehaviorWhitelist.NEUTRAL.emotionalExpression,
                conflictStrategy = BehaviorWhitelist.NEUTRAL.conflictStrategy,
                socialBoundary = BehaviorWhitelist.NEUTRAL.socialBoundary,
            ),
            proposals = emptyList(),
            confidence = 0.0,
            reason = "neutral_baseline",
        )
    }
}
