package com.rhodes.privatechat.shared.domain.persona.behavior

import com.rhodes.privatechat.shared.domain.persona.context.DeterministicSignalProvider
import com.rhodes.privatechat.shared.domain.persona.context.PersonaTurnEvent
import com.rhodes.privatechat.shared.domain.persona.state.Facets
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatStateDynamicsTest {
    @Test
    fun baselineProposalsApplyEnergyAndSocialCostsPerPhase() {
        val pre = ChatStateDynamics.baselineProposals(DecisionPhase.PRE)
        val post = ChatStateDynamics.baselineProposals(DecisionPhase.POST)
        assertEquals(2, pre.size)
        assertEquals(2, post.size)
        assertEquals(setOf(Facets.ENERGY, Facets.SOCIAL_BATTERY), pre.map { it.facet }.toSet())
        assertEquals(setOf(Facets.ENERGY, Facets.SOCIAL_BATTERY), post.map { it.facet }.toSet())
        assertEquals(ChatStateDynamics.PRE_ENERGY_DELTA, pre.first { it.facet == Facets.ENERGY }.delta)
        assertEquals(ChatStateDynamics.PRE_SOCIAL_DELTA, pre.first { it.facet == Facets.SOCIAL_BATTERY }.delta)
        assertEquals(ChatStateDynamics.POST_ENERGY_DELTA, post.first { it.facet == Facets.ENERGY }.delta)
        assertEquals(ChatStateDynamics.POST_SOCIAL_DELTA, post.first { it.facet == Facets.SOCIAL_BATTERY }.delta)
        assertTrue(pre.all { it.priority == 1 && it.ruleId == ChatStateDynamics.RULE_ID && it.phase == DecisionPhase.PRE })
        assertTrue(post.all { it.priority == 1 && it.ruleId == ChatStateDynamics.RULE_ID && it.phase == DecisionPhase.POST })
        assertTrue(ChatStateDynamics.baselineProposals("other").isEmpty())
    }

    @Test
    fun deterministicSignalProviderMatchesKeywordsLocally() = runBlocking {
        val provider = DeterministicSignalProvider()
        fun event(text: String) = PersonaTurnEvent(
            characterId = "op1", sessionId = "s1", turnId = "t1", phase = DecisionPhase.PRE,
            nowMs = 1000L, persistedMessageId = "m1", userText = text,
        )
        assertTrue(provider.signals(event("")).isEmpty())
        assertTrue(provider.signals(event("今天天气不错")).isEmpty())
        val thanks = provider.signals(event("谢谢你一直陪我"))
        assertEquals(listOf(SignalTypes.USER_GRATITUDE), thanks.map { it.type })
        assertEquals(1, thanks.size)
        assertEquals(SignalSources.RULE, thanks[0].source)
        assertTrue(thanks[0].confidence >= 0.5)
        val multiple = provider.signals(event("对不起，哈哈，我喜欢你"))
        assertEquals(setOf(SignalTypes.USER_APOLOGY, SignalTypes.USER_PLAYFUL, SignalTypes.USER_AFFECTION), multiple.map { it.type }.toSet())
        val insult = provider.signals(event("闭嘴，烦死了"))
        assertTrue(insult.any { it.type == SignalTypes.USER_INSULT })
        // post phase 不产生信号（语义信号只在 pre 注入）
        assertTrue(provider.signals(event("谢谢").copy(phase = DecisionPhase.POST)).isEmpty())
    }
}
