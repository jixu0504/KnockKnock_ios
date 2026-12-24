package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionProfile

/** Temperament scales speech thresholds only. Stored resources, costs and recovery stay real. */
internal object ResourceExpressionPolicy {
    const val ENERGY_TRAIT = "energy_resilience"
    const val SOCIAL_TRAIT = "social_resilience"

    fun impact(profile: CharacterDefinitionProfile?, trait: String): Double {
        val level = profile?.coreTraits?.firstOrNull { it.id == trait }?.level ?: 0.0
        val resilience = if (level.isFinite()) level.coerceIn(0.0, 1.0) else 0.0
        // At full resilience, 40% of the usual resource threshold remains, including exhaustion.
        return 1.0 - 0.6 * resilience
    }

    fun energyImpact(profile: CharacterDefinitionProfile?): Double = impact(profile, ENERGY_TRAIT)
    fun socialImpact(profile: CharacterDefinitionProfile?): Double = impact(profile, SOCIAL_TRAIT)
}
