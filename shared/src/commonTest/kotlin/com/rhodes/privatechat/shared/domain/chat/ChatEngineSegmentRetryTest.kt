package com.rhodes.privatechat.shared.domain.chat

import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Private replies keep the model's natural visible structure; legacy segment settings are ignored. */
class ChatEngineSegmentRetryTest {

    private fun session() = ChatSession(id = "s1", operatorId = "op1", operatorName = "测试干员")

    private fun reply(vararg segments: String): String =
        """{"emotion":"平静","state":"坐着","location":"宿舍","continuity":"继续","segments":[${segments.joinToString(",")}] }"""

    private fun segment(type: String, text: String) = """{"type":"$type","content":"$text"}"""

    private suspend fun send(harness: ChatEngineTestHarness, mode: String = "offline") {
        harness.store.seedSession(session())
        harness.store.seedOperator(Operator(id = "op1", name = "测试干员", privatePrompt = "测试人设"))
        val completed = kotlinx.coroutines.CompletableDeferred<Boolean>()
        harness.engine().sendMessage("继续刚才的话题", session(), mode) { completed.complete(it) }
        assertEquals(true, withTimeoutOrNull(15_000L) { completed.await() })
    }

    @Test
    fun legacyCountSettingsDoNotRetryOrRewriteMixedSegmentOrder() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 10))
        harness.settingsRepository.diaSegMin = 3
        harness.settingsRepository.diaSegMax = 3
        harness.settingsRepository.narSegMin = 1
        harness.settingsRepository.narSegMax = 1
        harness.aiEngine = FakeAiEngine(
            listOf(
                reply(
                    segment("dialogue", "先说这句。"),
                    segment("dialogue", "还有一件小事。"),
                    segment("narration", "她把笔放到桌上。"),
                ),
            ),
        )

        send(harness)

        assertEquals(listOf("model_primary_request"), harness.aiEngine.requests.map { it.stage })
        val stored = harness.store.getMessagesSync("s1").last { !it.isMe && it.type == "ai_json" }
        val parsed = DefaultReplyCodec().normalize(stored.content)
        assertEquals(listOf("dialogue", "dialogue", "narration"), parsed.segments?.map { it.type })
        val diagnostics = assertNotNull(harness.replyStored().single().diagnostics)
        assertEquals(3, diagnostics.visibleCount)
    }

    @Test
    fun offlineNarrationOnlyIsAValidVisibleReply() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 10))
        harness.settingsRepository.diaSegMin = 3
        harness.settingsRepository.diaSegMax = 3
        harness.settingsRepository.narSegMin = 2
        harness.settingsRepository.narSegMax = 2
        harness.aiEngine = FakeAiEngine(listOf(reply(segment("narration", "她把窗户推开，晚风吹进房间。"))))

        send(harness)

        assertEquals(listOf("model_primary_request"), harness.aiEngine.requests.map { it.stage })
        val stored = harness.store.getMessagesSync("s1").last { !it.isMe && it.type == "ai_json" }
        val parsed = DefaultReplyCodec().normalize(stored.content)
        assertEquals(listOf("narration"), parsed.segments?.map { it.type })
        assertTrue(VisibleReplyContract.isCompletePrivateReply(parsed, "offline"))
        assertEquals("她把窗户推开，晚风吹进房间。", VisibleReplyContract.replyPreview(parsed))
        assertEquals(1, harness.settled().single().visibleCount)
    }

    @Test
    fun directorDialogueOnlyReplyDoesNotTriggerStructureRetry() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 10))
        harness.settingsRepository.narSegMin = 2
        harness.settingsRepository.diaSegMin = 4
        harness.aiEngine = FakeAiEngine(listOf(reply(segment("dialogue", "嗯，我在听。"))))

        send(harness, mode = "director")

        assertEquals(listOf("model_primary_request"), harness.aiEngine.requests.map { it.stage })
        val stored = harness.store.getMessagesSync("s1").last { !it.isMe && it.type == "ai_json" }
        assertEquals(listOf("dialogue"), DefaultReplyCodec().normalize(stored.content).segments?.map { it.type })
    }

    @Test
    fun directorPreservesMultipleInterleavedSegmentsInStorageDiagnostics() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 10))
        harness.aiEngine = FakeAiEngine(listOf(reply(
            segment("dialogue", "先听我说。"),
            segment("narration", "她把椅子往后挪了点。"),
            segment("narration", "门外的脚步声停下。"),
            segment("dialogue", "外面有人？"),
            segment("dialogue", "我去看看。"),
        )))

        send(harness, mode = "director")

        assertEquals(listOf("model_primary_request"), harness.aiEngine.requests.map { it.stage })
        val stored = harness.store.getMessagesSync("s1").last { !it.isMe && it.type == "ai_json" }
        val parsed = DefaultReplyCodec().normalize(stored.content)
        assertEquals(listOf("dialogue", "narration", "narration", "dialogue", "dialogue"), parsed.segments?.map { it.type })
        assertEquals(listOf("先听我说。", "她把椅子往后挪了点。", "门外的脚步声停下。", "外面有人？", "我去看看。"), parsed.segments?.map { it.content })
        assertEquals("types=d,n,n,d,d;lengths=s,s,s,s,s;count=5", harness.replyStored().single().diagnostics?.replyShape)
    }

    @Test
    fun onlineModeStillRequiresDialogueButDoesNotEnforceLegacyCount() = runBlocking {
        val harness = ChatEngineTestHarness(config = ChatEngineConfig(debounceBeforeAiMillis = 10))
        harness.settingsRepository.diaSegMin = 4
        harness.settingsRepository.diaSegMax = 4
        harness.aiEngine = FakeAiEngine(listOf(reply(segment("dialogue", "嗯，我记得。"))))

        send(harness, mode = "online")

        assertEquals(listOf("model_primary_request"), harness.aiEngine.requests.map { it.stage })
        val stored = harness.store.getMessagesSync("s1").last { !it.isMe && it.type == "ai_json" }
        assertEquals(listOf("dialogue"), DefaultReplyCodec().normalize(stored.content).segments?.map { it.type })
    }
}
