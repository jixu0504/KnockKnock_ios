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
    fun realisticCostsScaleWithLengthTimeOfDayAndRestRecovery() {
        // 2026-12-17 12:00 Asia/Shanghai = 04:00 UTC -> epoch ms
        val noon = kotlinx.datetime.Instant.parse("2026-12-17T04:00:00Z").toEpochMilliseconds()
        val night = kotlinx.datetime.Instant.parse("2026-12-17T16:30:00Z").toEpochMilliseconds() // 00:30 Beijing
        val morning = kotlinx.datetime.Instant.parse("2026-12-16T23:30:00Z").toEpochMilliseconds() // 07:30 Beijing
        val shortPre = ChatStateDynamics.preCost("你好", noon)
        val longPre = ChatStateDynamics.preCost("这是一段比较长的输入。".repeat(20), noon)
        assertTrue(longPre.energyDelta < shortPre.energyDelta, "长消息应消耗更多精力")
        assertTrue(longPre.socialDelta < shortPre.socialDelta, "长消息应消耗更多社交电量")
        val nightPre = ChatStateDynamics.preCost("你好", night)
        assertTrue(nightPre.energyDelta < shortPre.energyDelta, "深夜聊天应更耗精力")
        val morningPre = ChatStateDynamics.preCost("你好", morning)
        assertTrue(morningPre.energyDelta > shortPre.energyDelta, "早晨聊天消耗应更低")
        val shortPost = ChatStateDynamics.postCost("你好", "你好呀。", noon)
        assertTrue(shortPost.energyDelta < 0)
        val restPost = ChatStateDynamics.postCost("晚安，我要睡觉了", "晚安，好好休息。", night)
        assertTrue(restPost.restRecovery)
        assertTrue(restPost.energyDelta > 0, "道晚安/休息应回复精力")
        assertTrue(restPost.socialDelta > 0)
        assertEquals("rest_recovery", restPost.reason)
    }

    @Test
    fun lowSocialBatteryRuleTightensBoundaryButDoesNotChangeNumbers() {
        val engine = BehaviorEngine()
        fun input(social: Double): BehaviorEngineInput = BehaviorEngineInput(
            characterId = "c1", turnId = "t1", phase = DecisionPhase.PRE, nowMs = 1000L,
            globalState = com.rhodes.privatechat.shared.domain.persona.state.CharacterState(
                characterId = "c1", socialBattery = social,
            ),
            globalRevision = 0L,
            semanticLayerStatus = SemanticLayerStatus.OK,
        )
        val low = engine.decide(input(0.2))
        assertTrue(low.draft.ruleHits.any { it.ruleId == "low_social_battery_boundary" })
        assertEquals("closed", low.draft.content.socialBoundary)
        assertEquals("low", low.draft.content.initiative)
        val medium = engine.decide(input(0.4))
        assertTrue(medium.draft.ruleHits.any { it.ruleId == "low_social_battery_boundary" })
        assertEquals("cautious", medium.draft.content.socialBoundary)
        val normal = engine.decide(input(0.8))
        assertTrue(normal.draft.ruleHits.none { it.ruleId == "low_social_battery_boundary" })
        assertTrue(normal.draft.proposals.isEmpty())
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
