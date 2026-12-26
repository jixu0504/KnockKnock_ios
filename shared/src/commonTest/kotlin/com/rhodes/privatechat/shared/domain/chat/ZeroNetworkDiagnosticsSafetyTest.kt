package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyCorrelation
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReport
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReportStore
import com.rhodes.privatechat.shared.prompt.engine.PromptCategory
import com.rhodes.privatechat.shared.prompt.engine.PromptSegmentReport
import com.rhodes.privatechat.shared.network.ModelErrorMessages
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M3 A2：独立的零网络替身与诊断脱敏门禁。
 *
 * 该替身不依赖 FakeAiEngine、Ktor 或真实 provider；如果聊天引擎绕过替身访问网络，
 * 测试会直接失败。诊断断言同时覆盖完整会话/回合标识、角色名、Prompt 正文、密钥和 URL。
 */
class ZeroNetworkDiagnosticsSafetyTest {

    private class ZeroNetworkStreamingClient : StreamingClient {
        var calls = 0
            private set

        override suspend fun complete(messages: List<AiMessage>, stage: String): String {
            calls++
            // 仅返回协议最小值；没有 HTTP client、socket、DNS 或 provider 配置。
            return FakeAiEngine.FAKE_REPLY_JSON
        }
    }

    @Test
    fun chatEngineCanRunAgainstIndependentZeroNetworkSubstitute() = runBlocking {
        val client = ZeroNetworkStreamingClient()
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 0))
        val completed = CompletableDeferred<Boolean>()
        harness.engine(aiClientOverride = client).sendMessage(
            textOverride = "合成诊断输入：不要访问网络",
            session = ChatSession(id = "synthetic-session", operatorId = "synthetic-character", operatorName = "合成角色"),
            mode = "offline",
            onResponseComplete = { completed.complete(it) },
        )

        assertTrue(withTimeout(15_000L) { completed.await() })
        assertEquals(1, client.calls, "离线替身应只收到一次模型调用")
        assertTrue(harness.replyStored().isNotEmpty())
    }

    @Test
    fun diagnosticsRedactPrivateInputsAndProviderSecrets() {
        val store = PromptAssemblyReportStore()
        val secretSession = "session/private/secret"
        val secretTurn = "turn-with-secret"
        val secretCharacter = "角色私密名"
        val secretPrompt = "聊天正文：这是不应进入诊断的私人内容"
        val secretUrl = "https://provider.example.test/v1/chat"
        val secretKey = "sk-abcdefghijklmnopqrstuvwxyz"
        val report = PromptAssemblyReport(
            type = "private",
            mode = "offline",
            segments = listOf(
                PromptSegmentReport(
                    id = "app.foundation",
                    category = PromptCategory.FOUNDATION,
                    priority = 10,
                    included = true,
                    source = "builtin",
                    required = true,
                    chars = secretPrompt.length,
                    estimatedTokens = 8,
                    trimmedChars = 0,
                    maxChars = null,
                ),
            ),
            totalChars = secretPrompt.length,
            totalEstimatedTokens = 8,
            warnings = listOf("provider=$secretUrl key=$secretKey character=$secretCharacter prompt=$secretPrompt"),
            contentHash = PromptAssemblyReport.fnv1a64Hex(secretPrompt),
            correlation = PromptAssemblyCorrelation.of(
                surface = "private",
                sessionId = secretSession,
                turnId = secretTurn,
                mode = "offline",
                templateMode = "offline",
                isAuto = false,
                isTempGroup = false,
            ),
        )

        val diagnostics = run {
            store.publish(report)
            store.diagnosticsJson()
        }
        for (secret in listOf(secretSession, secretTurn, secretCharacter, secretPrompt, secretUrl, secretKey)) {
            assertFalse(diagnostics.contains(secret), "诊断不得泄漏：$secret")
        }
        assertTrue(diagnostics.contains("sessionTag"))
        assertTrue(diagnostics.contains("contentHash"))

        val error = ModelErrorMessages.redact(
            "Bearer $secretKey failed at $secretUrl with body=$secretPrompt",
            secretKey,
        )
        assertFalse(error.contains(secretKey))
        assertFalse(error.contains("Bearer $secretKey"))
    }
}
