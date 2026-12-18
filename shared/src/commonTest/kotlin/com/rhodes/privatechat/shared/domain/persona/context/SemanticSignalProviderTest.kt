package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.persona.behavior.SignalSources
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** M2-F-05 · SemanticSignalProvider 严格 schema/白名单/置信度/时间戳/越权拒绝与回退。 */
class SemanticSignalProviderTest {

    private val now = 1_765_929_600_000L

    private fun event(
        userText: String = "今天有点开心",
        surface: String = PersonaContextRequest.SURFACE_PRIVATE,
        phase: String = "pre",
        characterId: String = "amiya",
        turnId: String = "private:s1:1",
        assistantText: String = "",
    ) = PersonaTurnEvent(
        characterId = characterId,
        sessionId = "s1",
        turnId = turnId,
        phase = phase,
        nowMs = now,
        persistedMessageId = "1",
        userText = userText,
        assistantText = assistantText,
        surface = surface,
    )

    private fun provider(
        raw: String?,
        diag: MutableList<String> = mutableListOf(),
        policy: SemanticSignalPolicy = SemanticSignalPolicy(),
    ) = SemanticSignalProvider(
        client = SemanticSignalClient { _, _ -> raw },
        onDiagnostic = { diag += it },
        policy = policy,
    )

    private fun parse(raw: String, policy: SemanticSignalPolicy = SemanticSignalPolicy()) =
        SemanticSignalProvider(SemanticSignalClient.NONE, {}, policy).parse(raw, now)

    @Test
    fun ambiguityDoesNotRewardSarcasmOrPunishReportedSpeech() = runBlocking {
        val provider = ConversationSignalProvider()
        for (text in listOf("我从来没有讨厌你", "他刚才让我闭嘴", "你这个小笨蛋，怎么又忘了吃饭",
            "谢谢你啊，真是帮了倒忙", "对不起，我可没觉得自己做错了", "滚动页面", "not sorry", "lollipop")) {
            assertTrue(provider.signals(event(text)).isEmpty())
        }
        assertEquals(listOf(SignalTypes.USER_INSULT), provider.signals(event("哈哈，你真是个废物")).map { it.type })
        assertEquals(listOf(SignalTypes.USER_APOLOGY), provider.signals(event("我错了，以后会提前告诉你")).map { it.type })
        assertTrue(provider.signals(event("你是个废物", surface = "group")).isEmpty())
    }

    @Test
    fun auxiliaryClassificationIsOptInAndCannotEscapeItsScope() = runBlocking {
        var calls = 0
        var enabled = false
        var answer = """{"signals":[{"type":"user_playful","confidence":0.92}]}"""
        var sent = ""
        val p = ConversationSignalProvider({ enabled }, SemanticSignalClient { _, prompt ->
            calls++
            sent = prompt
            answer
        })
        val e = event("小笨蛋", assistantText = "secret_fixture").copy(cause = "private_send")
        assertTrue(p.signals(e).isEmpty())
        enabled = true
        for (blocked in listOf(e.copy(isAuto = true), e.copy(surface = "group"), e.copy(surface = "temporary_group"),
            e.copy(phase = "post"), e.copy(cause = "regenerate"), e.copy(userText = "他让我闭嘴"))) {
            assertTrue(p.signals(blocked).isEmpty())
        }
        assertEquals(0, calls)
        assertEquals(SignalTypes.USER_PLAYFUL, p.signals(e).single().type)
        assertFalse("secret_fixture" in sent || e.characterId in sent || e.turnId in sent)
        answer = """{"signals":[{"type":"user_insult","confidence":0.99}]}"""
        assertTrue(p.signals(e).isEmpty())
        answer = """{"signals":[{"type":"user_playful","confidence":0.70}]}"""
        assertTrue(p.signals(e).isEmpty())
        answer = """{"signals":[],"delta":1}"""
        assertTrue(p.signals(e).isEmpty())
        assertEquals(4, calls)
    }

    @Test
    fun acceptsStrictValidSignalsOnlyWithConstrainedFields() = runBlocking {
        val raw = """{"signals":[{"type":"user_playful","confidence":0.82,"issuedAtMs":${now - 1000},"validUntilMs":${now + 60_000}}]}"""
        val p = parse(raw)
        assertEquals(1, p.accepted.size)
        val sig = p.accepted.single()
        assertEquals(SignalTypes.USER_PLAYFUL, sig.type)
        assertEquals(0.82, sig.confidence)
        assertEquals(SignalSources.LLM, sig.source)
        assertTrue(sig.params.isEmpty())
        assertEquals(now - 1000, sig.issuedAtMs)
        assertTrue(p.rejectedCodes.isEmpty())

        // 缺省时间戳由 provider 观测时刻补齐（非未来），可过 gate
        val minimal = parse("""{"signals":[{"type":"user_affection","confidence":0.65}]}""")
        assertEquals(1, minimal.accepted.size)
        assertEquals(now, minimal.accepted.single().issuedAtMs)
        assertTrue(minimal.rejectedCodes.isEmpty())
    }

    @Test
    fun rejectsUnknownFieldsProposalsDeltaStateAndCrossTargetIdentifiers() {
        val cases = listOf(
            """{"signals":[],"proposal":{"facet":"energy","delta":1.0}}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"delta":0.5}]}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"params":{"intensity":1.0}}]}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"proposal":{"facet":"emotion"}}]}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"characterId":"blaze"}]}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"sessionId":"other"}]}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"sql":"UPDATE character_state SET energy=1"}]}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"status":"applied"}]}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"revision":99}]}""",
            """{"signals":[{"type":"user_playful","confidence":0.9,"decisionId":"x"}]}""",
        )
        for (raw in cases) {
            val p = parse(raw)
            assertTrue(p.accepted.isEmpty(), "不得接受：$raw")
            assertTrue(p.rejectedCodes.isNotEmpty(), "应记录拒绝码：$raw")
            assertTrue(p.rejectedCodes.all { it == "unknown_field" }, "${p.rejectedCodes}")
        }
    }

    @Test
    fun rejectsMalformedSchemaTooManyUnknownTypeConfidenceAndTimestamps() {
        assertTrue(parse("not json").rejectedCodes.contains("invalid_json"))
        assertTrue(parse("[1,2]").rejectedCodes.contains("invalid_schema"))
        assertTrue(parse("""{"signals":{}}""").rejectedCodes.contains("invalid_schema"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.9},{"type":"user_playful","confidence":0.9},{"type":"user_playful","confidence":0.9},{"type":"user_playful","confidence":0.9},{"type":"user_playful","confidence":0.9}]}""").rejectedCodes.contains("too_many_signals"))
        assertTrue(parse("""{"signals":[{"type":"user_evil","confidence":0.9}]}""").rejectedCodes.contains("unknown_type"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.9}]}""", SemanticSignalPolicy(allowedTypes = setOf(SignalTypes.USER_INSULT))).rejectedCodes.contains("unknown_type"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":"0.9"}]}""").rejectedCodes.contains("invalid_confidence"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":1.2}]}""").rejectedCodes.contains("confidence_out_of_range"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":-0.1}]}""").rejectedCodes.contains("confidence_out_of_range"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.64}]}""").rejectedCodes.contains("low_confidence"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.9,"issuedAtMs":"${now}"}]}""").rejectedCodes.contains("invalid_timestamp"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.9,"issuedAtMs":${now + 1}}]}""").rejectedCodes.contains("issued_in_future"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.9,"issuedAtMs":${now - 400_000}}]}""").rejectedCodes.contains("expired"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.9,"issuedAtMs":${now - 100},"validUntilMs":${now - 1}}]}""").rejectedCodes.contains("expired"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.9,"issuedAtMs":${now - 100},"validUntilMs":${now - 200}}]}""").rejectedCodes.contains("invalid_time_window"))
        assertTrue(parse("""{"signals":[{"type":"user_playful","confidence":0.9,"issuedAtMs":${now},"validUntilMs":${now + 600_000}}]}""").rejectedCodes.contains("invalid_time_window"))
    }

    @Test
    fun mixedBatchKeepsValidSignalsAndRejectsInvalidOnes() {
        val raw = """{"signals":[{"type":"user_playful","confidence":0.9},{"type":"user_insult","confidence":0.1},{"type":"user_playful","confidence":0.8,"delta":1}]}"""
        val p = parse(raw)
        assertEquals(1, p.accepted.size)
        assertEquals(SignalTypes.USER_PLAYFUL, p.accepted.single().type)
        assertTrue(p.rejectedCodes.contains("low_confidence"))
        assertTrue(p.rejectedCodes.contains("unknown_field"))
    }

    @Test
    fun providerSendsOnlyMinimalRequestWithoutAssistantTextOrOtherContextAndTruncatesInput() = runBlocking {
        var seenPrompt = ""
        var seenRequest: SemanticSignalRequest? = null
        val diag = mutableListOf<String>()
        val secretAssistant = "SECRET_ASSISTANT_MEMORY_DO_NOT_SEND"
        val longText = "甲".repeat(120)
        val provider = SemanticSignalProvider(
            client = SemanticSignalClient { req, prompt ->
                seenRequest = req
                seenPrompt = prompt
                """{"signals":[{"type":"user_playful","confidence":0.9}]}"""
            },
            onDiagnostic = { diag += it },
            policy = SemanticSignalPolicy(maxInputChars = 50),
        )
        val out = provider.signals(event(userText = longText, assistantText = secretAssistant))
        assertEquals(1, out.size)
        val req = seenRequest!!
        assertEquals("amiya", req.characterId)
        assertEquals("s1", req.sessionId)
        assertEquals("private", req.surface)
        assertEquals(50, req.userText.length)
        assertFalse(seenPrompt.contains(secretAssistant), "prompt 不得包含 assistantText/记忆")
        assertTrue(seenPrompt.contains("user_playful"))
        assertFalse(seenPrompt.contains("你是个AI"), "prompt 不含系统提示/状态")
    }

    @Test
    fun skipsPostUnknownSurfaceBlankIdentityAndFallsBackOnTimeoutOrError() = runBlocking {
        val diag1 = mutableListOf<String>()
        val p = provider("""{"signals":[]}""", diag1)
        assertTrue(p.signals(event(phase = "post")).isEmpty())
        assertTrue(diag1.isEmpty(), "post 不调用语义信号")
        assertTrue(p.signals(event(surface = "unknown")).isEmpty())
        assertTrue(diag1.contains("semantic_signal_skipped:surface"))
        assertTrue(p.signals(event(characterId = "")).isEmpty())
        assertTrue(diag1.contains("semantic_signal_skipped:missing_identity"))
        assertTrue(p.signals(event(userText = "   ")).isEmpty())

        val diagTimeout = mutableListOf<String>()
        val slow = SemanticSignalProvider(
            client = SemanticSignalClient { _, _ -> delay(500); """{"signals":[{"type":"user_playful","confidence":0.9}]}""" },
            onDiagnostic = { diagTimeout += it },
            policy = SemanticSignalPolicy(timeoutMs = 30),
        )
        assertTrue(slow.signals(event()).isEmpty())
        assertTrue(diagTimeout.contains("semantic_signal_fallback:timeout"), "$diagTimeout")

        val diagError = mutableListOf<String>()
        val bad = SemanticSignalProvider(
            client = SemanticSignalClient { _, _ -> throw IllegalStateException("boom secret") },
            onDiagnostic = { diagError += it },
        )
        assertTrue(bad.signals(event()).isEmpty())
        assertTrue(diagError.any { it.startsWith("semantic_signal_failed:") })
        assertTrue(diagError.none { it.contains("boom") || it.contains("secret") }, "诊断不得含异常 message：$diagError")
    }
}
