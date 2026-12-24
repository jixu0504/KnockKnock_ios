package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorSignal
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes

/** Local candidates followed by optional, bounded same-session disambiguation. */
internal class ConversationSignalProvider(
    private val enabled: () -> Boolean = { false },
    client: SemanticSignalClient = SemanticSignalClient.NONE,
    recentContext: suspend (PersonaTurnEvent) -> List<SemanticContextLine> = { emptyList() },
) : PersonaSignalProvider {
    private val local = DeterministicSignalProvider()
    private val semantic = SemanticSignalProvider(client, recentContext = recentContext, policy = SemanticSignalPolicy(
        minConfidence = 0.85, maxSignals = 1, timeoutMs = 525,
        allowedSurfaces = setOf(PersonaContextRequest.SURFACE_PRIVATE),
    ))
    private val reported = Regex("[“”「」『』\"‘’]|(?:他|她|对方|有人|别人|同事|朋友|老师)(?:刚才|刚刚|总是|又)?(?:说|骂|叫|让我|让你|嫌|喊)|我(?:是|真是|就是)(?:个)?(?:废物|笨蛋)")
    private val ironic = Regex("帮了?倒忙|可真行|真有你的|呵呵|阴阳怪气|讽刺|反话|真棒啊|我没错|没觉得.{0,6}错|都是你的错|怪你")
    private val direct = Regex("你(?:可|还|就|真|简直|根本|他妈)*是(?:一)?个?废物|你(?:给我)?去死|^(?:闭嘴|滚开|滚蛋|滚|去死|傻逼)(?:[，。！! ,]|$)")
    private val contrast = Regex("但是|可是|不过|才怪|才不|并不是|开玩笑|小笨蛋")

    override suspend fun signals(event: PersonaTurnEvent): List<BehaviorSignal> {
        if (event.phase != DecisionPhase.PRE || event.isAuto) return emptyList()
        val text = event.userText.trim()
        if (text.isEmpty() || reported.containsMatchIn(text)) return emptyList()
        val candidates = local.signals(event)
        val insult = candidates.firstOrNull { it.type == SignalTypes.USER_INSULT }
        val privateChat = event.surface == PersonaContextRequest.SURFACE_PRIVATE
        // A group trigger has no reliable addressee. Never penalize every member.
        if (!privateChat && (insult != null || candidates.any { it.type == SignalTypes.USER_APOLOGY })) return emptyList()
        val irony = ironic.containsMatchIn(text)
        if (insult != null && direct.containsMatchIn(text) && !irony &&
            !text.contains("不是") && !text.contains("不要") && !text.contains("没说")) return listOf(insult)
        if (insult == null && !irony && !contrast.containsMatchIn(text)) return candidates
        if (!privateChat || !enabled() || text.length > 2000 || event.cause != "private_send") return emptyList()
        val result = semantic.signals(event).singleOrNull() ?: return emptyList()
        if (irony && result.type in setOf(SignalTypes.USER_GRATITUDE, SignalTypes.USER_APOLOGY)) return emptyList()
        if (result.type == SignalTypes.USER_INSULT && (insult == null || "小笨蛋" in text)) return emptyList()
        if (result.type == SignalTypes.USER_APOLOGY && candidates.none { it.type == result.type }) return emptyList()
        return listOf(result)
    }
}
