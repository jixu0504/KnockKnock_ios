package com.rhodes.privatechat.shared.prompt.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PromptPerfTraceTest {
    @Test
    fun diagnosticsJsonIsSanitizedAndKeepsMicrosecondMetrics() {
        val store = PromptPerfTraceStore(maxSamples = 3)
        val legacy = PromptPerfSample(
            engine = "legacy", surface = "private", mode = "online", isAuto = false, isTempGroup = false,
            sessionId = "secret_session_legacy", turnId = "secret_turn_legacy",
            promptBuildUs = 1234, segmentAssemblyUs = null, personaPreUs = null,
            systemChars = 5000, totalChars = 7000, estimatedTokens = 15000,
        )
        val v2 = PromptPerfSample(
            engine = "prompt-engine-v2", surface = "group", mode = "offline", isAuto = true, isTempGroup = true,
            sessionId = "secret_session_v2", turnId = "secret_turn_v2",
            promptBuildUs = 2345, segmentAssemblyUs = 345, personaPreUs = 456,
            systemChars = 5100, totalChars = 7100, estimatedTokens = 15100,
        )
        store.record(legacy)
        store.record(v2)
        val json = store.diagnosticsJson()
        for (expected in listOf(
            "\"engine\":\"legacy\"", "\"engine\":\"prompt-engine-v2\"", "\"surface\":\"private\"",
            "\"surface\":\"group\"", "\"isAuto\":true", "\"isTempGroup\":true",
            "\"promptBuildUs\":1234", "\"segmentAssemblyUs\":-1", "\"personaPreUs\":-1",
            "\"promptBuildUs\":2345", "\"segmentAssemblyUs\":345", "\"personaPreUs\":456",
            "\"systemChars\":5000", "\"totalChars\":7000", "\"estimatedTokens\":15000",
            "\"turnTag\":\"t_", "\"sessionTag\":\"s_",
        )) assertTrue(json.contains(expected), "性能 JSON 缺少/格式异常：$expected")
        for (secret in listOf("secret_session_legacy", "secret_session_v2", "secret_turn_legacy", "secret_turn_v2", "api_key", "/Users/")) {
            assertFalse(json.contains(secret), "性能 JSON 泄漏敏感/完整标识：$secret")
        }
        // 有界：最多保留 3 条
        repeat(3) { store.record(v2) }
        assertEquals(3, store.snapshot().size)
        val limited = store.diagnosticsJson(limit = 2)
        assertEquals(2, Regex("\"promptBuildUs\"").findAll(limited).count())
    }

    @Test
    fun globalTraceClearWorksAndIsBounded() {
        PromptPerfTrace.clear()
        PromptPerfTrace.record(
            PromptPerfSample(
                engine = "legacy", surface = "group", mode = "online", isAuto = false, isTempGroup = false,
                sessionId = "s", turnId = "t", promptBuildUs = 10, segmentAssemblyUs = null,
                personaPreUs = null, systemChars = 1, totalChars = 2, estimatedTokens = 3,
            )
        )
        assertTrue(PromptPerfTrace.diagnosticsJson().contains("legacy"))
        PromptPerfTrace.clear()
        assertEquals("[]", PromptPerfTrace.diagnosticsJson())
    }
}
