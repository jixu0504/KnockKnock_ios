package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.data.JiayinPersona
import com.rhodes.privatechat.shared.domain.persona.context.*
import com.rhodes.privatechat.shared.domain.persona.definition.*
import com.rhodes.privatechat.shared.domain.persona.state.CharacterState
import kotlin.test.*

class ResourceExpressionPolicyTest {
    private fun decide(energy: Double, social: Double, profile: CharacterDefinitionProfile?) =
        BehaviorEngine().decide(BehaviorEngineInput(
            characterId = "c", turnId = "t", phase = "pre", nowMs = 100,
            definition = profile, globalState = CharacterState(characterId = "c", energy = energy, socialBattery = social),
            globalRevision = 0,
        ))

    @Test fun normalProfilesKeepResourceThresholds() {
        assertEquals(1.0, ResourceExpressionPolicy.energyImpact(null))
        assertEquals("stay_silent", decide(0.15, 0.8, null).draft.content.intent)
        assertEquals("restrained", decide(0.2, 0.8, null).draft.content.emotionalExpression)
        assertEquals("closed", decide(0.8, 0.2, null).draft.content.socialBoundary)
    }

    @Test fun highEnergyRetainsVoiceWithoutChangingResources() {
        val p = JiayinPersona.profile
        assertEquals(0.46, ResourceExpressionPolicy.energyImpact(p), 1e-9)
        assertEquals(0.46, ResourceExpressionPolicy.socialImpact(p), 1e-9)
        val out = decide(0.2, 0.3, p)
        assertEquals("respond", out.draft.content.intent)
        assertEquals("expressive", out.draft.content.emotionalExpression)
        assertEquals("high", out.draft.content.initiative)
        assertTrue(out.draft.proposals.isEmpty())
        assertFalse(out.matches.any { it.ruleId.startsWith("low_") })
    }

    @Test fun extremeExhaustionAndSocialWithdrawalStillApply() {
        for (value in listOf(0.0, 0.03, 0.06)) {
            assertEquals("stay_silent", decide(value, 0.8, JiayinPersona.profile).draft.content.intent)
            assertEquals("none", decide(value, 0.8, JiayinPersona.profile).draft.content.initiative)
        }
        assertEquals("restrained", decide(0.1, 0.8, JiayinPersona.profile).draft.content.emotionalExpression)
        assertEquals("closed", decide(0.8, 0.0, JiayinPersona.profile).draft.content.socialBoundary)
        assertEquals("cautious", decide(0.8, 0.15, JiayinPersona.profile).draft.content.socialBoundary)
    }

    @Test fun resilienceIsBoundedAndCannotCreateResources() {
        for (level in listOf(-1.0, 0.0, 0.5, 1.0, 2.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            val p = CharacterDefinitionProfile(coreTraits = listOf(TraitSpec("energy_resilience", level)))
            val impact = ResourceExpressionPolicy.energyImpact(p)
            assertTrue(impact in 0.4..1.0)
        }
        // Personality never weakens a boundary or bypasses a canon constraint.
        val signal = BehaviorSignal(SignalTypes.USER_INSULT, 0.99, SignalSources.LLM, issuedAtMs = 100)
        val out = BehaviorEngine().decide(BehaviorEngineInput(
            characterId = "c", turnId = "t", phase = "pre", nowMs = 100, definition = JiayinPersona.profile,
            globalState = CharacterState(characterId = "c", energy = 0.2), globalRevision = 0, rawSignals = listOf(signal),
        ))
        assertEquals("set_boundary", out.draft.content.conflictStrategy)
        assertEquals("closed", out.draft.content.socialBoundary)
    }

    @Test fun renderedProfileAndEnergyFitProductionSegmentBudgets() {
        val ctx = PersonaContext("c", "s", "t", "pre", "private", "online", 100,
            definition = PersonaDefinitionContext("c", 2, JiayinPersona.profile),
            runtimeGlobal = PersonaRuntimeSnapshot(emptyList(), 0.2, 0.3, 1, false))
        val segments = PersonaContextRenderer.privateSegmentValues(ctx)
        for (spec in PersonaContextPromptSegments.PRIVATE_SPECS) {
            assertTrue(segments[spec.id].orEmpty().length <= (spec.maxChars ?: Int.MAX_VALUE))
        }
        val traits = segments.getValue("persona.traits")
        for (trait in JiayinPersona.profile.coreTraits) assertTrue(trait.note in traits, trait.id)
        for (pattern in JiayinPersona.profile.behavioralPatterns) assertTrue(pattern.tendency in traits, pattern.situation)
        assertTrue("句长随话题自然变化" in traits)
        assertTrue("害羞可以慢半拍出现" in traits)
        assertTrue("主动不等于每轮追问" in traits)
        assertTrue("46%" in segments.getValue("state.energy"))
        assertTrue("精力：0.2" in segments.getValue("state.energy"))
        assertTrue("休息" in segments.getValue("state.energy"))
        assertTrue("46%" in PersonaContextRenderer.renderRuntimeState(ctx))
    }
}
