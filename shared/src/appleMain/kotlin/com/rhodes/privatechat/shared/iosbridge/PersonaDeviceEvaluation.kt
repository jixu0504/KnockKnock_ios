package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.domain.chat.ChatStore
import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import com.rhodes.privatechat.shared.domain.chat.PrivatePromptAssembler
import com.rhodes.privatechat.shared.domain.chat.PromptBuildRequest
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes
import com.rhodes.privatechat.shared.domain.persona.context.ConversationSignalProvider
import com.rhodes.privatechat.shared.domain.persona.context.PersonaTurnEvent
import com.rhodes.privatechat.shared.domain.persona.context.SemanticSignalClient
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.network.ProviderConfigResolver
import com.rhodes.privatechat.shared.network.RealProviderStreamingClient
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import platform.Foundation.NSUserDefaults

internal object PersonaDeviceEvaluation {
    suspend fun verifyTone(): String {
        val event = PersonaTurnEvent(
            characterId = "qa-character", sessionId = "qa-session", turnId = "qa-turn",
            phase = DecisionPhase.PRE, nowMs = 10_000, persistedMessageId = "1",
            cause = "private_send",
        )
        val local = ConversationSignalProvider()
        suspend fun localTypes(text: String) = local.signals(event.copy(userText = text)).map { it.type }

        if (localTypes("你真是个废物") != listOf(SignalTypes.USER_INSULT)) return "FAIL direct"
        if (localTypes("我错了，以后会提前告诉你") != listOf(SignalTypes.USER_APOLOGY)) return "FAIL apology"
        for (text in listOf("他说我是废物", "谢谢你啊，真是帮了倒忙", "你这个小笨蛋")) {
            if (localTypes(text).isNotEmpty()) return "FAIL ambiguous"
        }

        val playful = event.copy(userText = "小笨蛋")
        val auxiliary = ConversationSignalProvider({ true }, SemanticSignalClient { _, _ ->
            """{"signals":[{"type":"user_playful","confidence":0.96}]}"""
        })
        if (auxiliary.signals(playful).singleOrNull()?.type != SignalTypes.USER_PLAYFUL) return "FAIL auxiliary"
        val timeout = ConversationSignalProvider({ true }, SemanticSignalClient { _, _ ->
            delay(1_000)
            error("classifier must time out before returning")
        })
        if (timeout.signals(playful).isNotEmpty()) return "FAIL timeout"
        return "PASS tone"
    }

    suspend fun comparePrivate(underlyingStore: ChatStore, resolver: ProviderConfigResolver): String {
        val provider = resolver.resolve()
        if (!provider.isConfigured) return "NO_CONFIGURED_MODEL"

        val role = Operator(id = "qa-character", name = "合成档案员", privatePrompt = "你是一位礼貌的虚构档案管理员。")
        val session = ChatSession(id = "qa-session", operatorId = role.id, operatorName = role.name)
        // All reads used by this assembler are supplied by the fixture.
        val store = object : ChatStore by underlyingStore {
            override suspend fun getOperator(id: String) = role
            override suspend fun getRecentMessagesSync(sessionId: String, limit: Long) = emptyList<ChatMessage>()
            override suspend fun getMessagesBefore(sessionId: String, beforeTimestamp: Long, beforeId: Long, limit: Long) =
                emptyList<ChatMessage>()
        }
        val defaults = NSUserDefaults(suiteName = "com.xsbcjx.knockknock.beta.qa-comparison")
            ?: return "QA_DEFAULTS_ERROR"
        val settings = SettingsRepository(NSUserDefaultsSettings(defaults))
        val assembler = PrivatePromptAssembler(store, settings, DefaultReplyCodec())
        val client = RealProviderStreamingClient(resolver, fixedConfig = provider)
        val request = PromptBuildRequest(session, "虚构测试：请用一句话说明档案馆今天有何安排。", mode = "offline")
        val samples = mutableListOf<String>()
        for (version in listOf(false, true, true, false)) {
            settings.promptEngineV2Enabled = version
            val metrics = try {
                client.measure(assembler.build(request), "persona_qa")
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                return "MODEL_REQUEST_FAILED"
            }
            samples += listOf(
                if (version) "V2" else "Legacy",
                metrics.firstContentMs?.toString() ?: "n/a",
                metrics.usage?.input?.toString() ?: "n/a",
                metrics.usage?.output?.toString() ?: "n/a",
            ).joinToString(" ")
        }
        return samples.joinToString("\n")
    }
}
