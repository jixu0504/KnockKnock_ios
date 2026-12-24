package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.ChatSession
import kotlinx.coroutines.*
import kotlin.test.*

class ChatHistoryCancellationTest {
    @Test fun clearDrainsInFlightReplyAndAllowsAFreshConversation() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 1))
        val engine = harness.engine()
        val session = ChatSession("clear", "op", "测试角色")
        harness.aiEngine.suspendBeforeCompleteMillis = 5000
        val old = assertNotNull(engine.sendMessage("OLD", session, "online"))
        withTimeout(5000) { while (harness.aiEngine.requests.isEmpty()) delay(5) }
        engine.clearPrivateHistory(session.id) {
            assertTrue(old.isCompleted)
            harness.store.getMessagesSync(session.id).forEach { harness.store.deleteMessage(it.id) }
        }
        assertTrue(harness.store.getMessagesSync(session.id).isEmpty())
        assertFalse(session.id in engine.loadingSessions.value)
        harness.aiEngine.suspendBeforeCompleteMillis = 0
        val fresh = assertNotNull(engine.sendMessage("NEW", session, "online"))
        withTimeout(5000) { fresh.join() }
        assertFalse(harness.store.getMessagesSync(session.id).any { "OLD" in it.content })
        assertTrue(harness.store.getMessagesSync(session.id).any { it.isMe && it.content == "NEW" })
        harness.scope.cancel()
    }

    @Test fun clearDuringPromptPreparationCannotRestoreOldMessages() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 1), extraAssemblerDelayMillis = 5000)
        val engine = harness.engine()
        val session = ChatSession("prepare-clear", "op", "测试角色")
        val old = assertNotNull(engine.sendMessage("OLD", session, "online"))
        withTimeout(5000) { while (session.id !in engine.loadingSessions.value) delay(5) }
        engine.clearPrivateHistory(session.id) {
            harness.store.getMessagesSync(session.id).forEach { harness.store.deleteMessage(it.id) }
        }
        assertTrue(old.isCompleted)
        assertTrue(harness.store.getMessagesSync(session.id).isEmpty())
        assertTrue(harness.aiEngine.requests.isEmpty())
        harness.scope.cancel()
    }
    @Test fun queuedSendDuringClearCompletesItsCallbackWithoutWriting() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 1))
        val engine = harness.engine()
        val session = ChatSession("clear-rejected", "op", "测试角色")
        val clearing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val clear = launch { engine.clearPrivateHistory(session.id) { clearing.complete(Unit); finish.await() } }
        clearing.await()
        val result = CompletableDeferred<Boolean>()
        assertNotNull(engine.sendMessage("OLD", session, "online", onResponseComplete = { result.complete(it) })).join()
        assertFalse(withTimeout(5000) { result.await() })
        assertTrue(harness.store.getMessagesSync(session.id).isEmpty())
        finish.complete(Unit)
        clear.join()
        harness.scope.cancel()
    }

    @Test fun clearAlsoDrainsThePersistedReplyRecoveryWaiter() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 1))
        val engine = harness.engine()
        val session = ChatSession("clear-recovery", "op", "测试角色")
        harness.store.seedSession(session)
        harness.store.seedMessage(com.rhodes.privatechat.shared.model.ChatMessage(1, session.id,
            senderName = "用户", content = "OLD_RECOVERY", type = "send_failed", isMe = true))
        harness.aiEngine.suspendBeforeCompleteMillis = 5000
        val recovery = harness.scope.async { engine.resumePersistedReply(session.id, 1) }
        withTimeout(5000) { while (harness.aiEngine.requests.isEmpty()) delay(5) }
        engine.clearPrivateHistory(session.id) {
            assertTrue(recovery.isCompleted)
            harness.store.getMessagesSync(session.id).forEach { harness.store.deleteMessage(it.id) }
        }
        assertTrue(recovery.isCancelled)
        assertTrue(harness.store.getMessagesSync(session.id).isEmpty())
        harness.scope.cancel()
    }

}
