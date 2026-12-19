package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.knowledge.PrivateGlossary
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class PrivateGlossaryTest {
    private val text = "id\tname\taliases\tdescription\nK12\t蝴蝶吻\t睫毛吻、butterfly kiss\tSYNTHETIC_REFERENCE"
    private val glossary = PrivateGlossary.parse(text)

    @Test fun malformedOrDuplicateTermsAreRejected() {
        assertFails { PrivateGlossary.parse(text + "\nK13\t测试名称\t睫毛吻\t重复") }
        assertFails { PrivateGlossary.parse("no header") }
        assertTrue(glossary.reference("今天看到了蝴蝶", "睫毛吻").isEmpty())
        assertTrue(glossary.reference("我不想聊蝴蝶吻", "").isEmpty())
        assertTrue(glossary.reference("这个词是什么意思？", "睫毛吻").isNotEmpty())
    }

    @Test fun privateRequestUsesOnlyOptedInRoleAndCurrentTurn() = runBlocking {
        val h = ChatEngineTestHarness()
        val s = h.settingsRepository
        val a = ChatSession(id = "s1", operatorId = "op1", operatorName = "A")
        val b = ChatSession(id = "s2", operatorId = "op2", operatorName = "B")
        for (session in listOf(a, b)) {
            h.store.seedSession(session)
            h.store.seedOperator(Operator(id = session.operatorId, name = session.operatorName))
        }
        h.store.seedMessage(ChatMessage(id = 1, sessionId = a.id, senderName = "test",
            content = "睫毛吻", type = "text", timestamp = 10L, isMe = true))
        val assembler = PrivatePromptAssembler(
            store = h.store, settings = s, codec = DefaultReplyCodec(), clock = h.clock,
            providers = PrivateContextProviders(privateGlossary = glossary::reference)
        )
        suspend fun count(session: ChatSession, query: String, mode: String = "online"): Int {
            val messages = assembler.build(PromptBuildRequest(session = session, userContent = query, mode = mode, glossaryUserText = query))
            assertFalse(messages.any { it.role == "system" && "SYNTHETIC_REFERENCE" in it.content })
            return messages.sumOf { it.content.split("SYNTHETIC_REFERENCE").size - 1 }
        }
        val q = "睫毛吻是什么意思？"
        assertEquals(0, count(a, q))
        s.setPartnerGlossaryEnabled(a.operatorId, true)
        val generated = assembler.build(PromptBuildRequest(a, q, mode = "online"))
        assertFalse(generated.any { "SYNTHETIC_REFERENCE" in it.content })
        for (v2 in listOf(false, true)) {
            s.promptEngineV2Enabled = v2
            for (mode in listOf("online","offline","director")) assertEquals(1, count(a, q, mode))
            assertEquals(0, count(b, q))
            assertEquals(0, count(a, "晚饭吃什么？"))
            assertEquals(1, count(a, "这个词是什么意思？"))
            s.setKnowledgeBaseEnabled("private_chat", false)
            assertEquals(0, count(a, q))
            s.setKnowledgeBaseEnabled("private_chat", true)
        }
        s.setPartnerGlossaryEnabled(a.operatorId, false)
        assertEquals(0, count(a, q))
    }

    @Test fun sendThroughEngineReachesOnlyRelevantModelRequest() = runBlocking {
        val h = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 10))
        val session = ChatSession("s3", "op3", "C")
        h.store.seedSession(session)
        h.store.seedOperator(Operator("op3", "C"))
        h.settingsRepository.setPartnerGlossaryEnabled("op3", true)
        val assembler = PrivatePromptAssembler(
            store = h.store, settings = h.settingsRepository, codec = DefaultReplyCodec(), clock = h.clock,
            providers = PrivateContextProviders(privateGlossary = glossary::reference)
        )
        val engine = ChatEngine(
            scope = h.scope, store = h.store,
            allocator = com.rhodes.privatechat.shared.domain.data.MessageIdAllocator(
                com.rhodes.privatechat.shared.domain.data.MessageMaxIdSource { h.store.blockingMaxId() }, h.settingsRepository
            ),
            settings = h.settingsRepository, assembler = assembler, aiClient = h.aiEngine,
            clock = h.clock, timeSource = h.timeSource, config = h.config,
            events = EngineEventSink { h.events += it },
            promptBuildDispatcher = kotlinx.coroutines.Dispatchers.Default,
        )
        for ((query, expected) in listOf("昨天去散步了" to false, "睫毛吻是什么意思？" to true, "周末看电影吗" to false)) {
            val before = h.aiEngine.requests.size
            kotlinx.coroutines.withTimeout(15_000L) {
                assertNotNull(engine.sendMessage(query, session, "online")).join()
            }
            assertEquals(before + 1, h.aiEngine.requests.size)
            val messages = h.aiEngine.requests.last().messages
            assertEquals(expected, messages.any { "SYNTHETIC_REFERENCE" in it.content })
        }
    }
}
