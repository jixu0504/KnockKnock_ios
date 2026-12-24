package com.rhodes.privatechat.shared.domain.automation

import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 投递策略校验（cross_day / min_gap / quiet_after_user / 额度）+ 落库 + 失败分类。 */
class ProactiveDeliveryServiceTest {

    private val now = 1_765_000_000_000L
    private val minute = 60_000L
    private val hour = 60 * minute
    private val cycle = DailyContentPlanner.cycleId(now)

    private fun newSettings(): SettingsRepository = SettingsRepository(PromptTestSettings()).apply {
        autoAiEnabled = true
        idleProactiveChatEnabled = true
        dailyProactiveMax = 8
        proactivePerOperatorDailyMax = 2
        proactiveMinGapMinutes = 45
        proactiveQuietAfterUserMinutes = 15
        quietHoursEnabled = false
    }

    private fun privateEntry(kind: String = DailyContentPlanner.KIND_PRIVATE): DailyContentPlanner.DailyPlanEntry =
        DailyContentPlanner.DailyPlanEntry(
            id = "private:op1:0",
            operatorId = "op1",
            operatorName = "阿米娅",
            kind = kind,
            at = now - 1_000L,
        )

    private fun service(
        store: FakeStore,
        settings: SettingsRepository,
        result: ProactiveGenerationResult = ProactiveGenerationResult.Success(
            json = """{"segments":[{"type":"dialogue","content":"刚路过便利店，给你带了咖啡"}]}""",
            preview = "刚路过便利店，给你带了咖啡",
            emotion = "轻松",
            state = "散步",
            location = "便利店",
        ),
    ): ProactiveDeliveryService = ProactiveDeliveryService(store, settings, FakeGenerator(result))

    @Test
    fun successfulDeliveryPersistsMessageAndCounters() {
        val store = FakeStore()
        store.session = store.session!!.copy(mode = "offline") // 主动消息落库固定 online
        val settings = newSettings()
        val outcome = runDeliver(service(store, settings), privateEntry())

        assertTrue(outcome is DeliveryOutcome.Delivered, "应投递成功，实际 $outcome")
        assertEquals(1, store.sent.size)
        val sent = store.sent.first()
        assertEquals("ai_json", sent.type)
        assertEquals(false, sent.isMe)
        assertEquals("online", sent.mode)
        assertEquals("轻松", sent.emotion)
        assertTrue(sent.json.contains("dialogue"))
        assertEquals(1, store.unread)
        assertTrue(store.completed.contains("$cycle:private:op1:0"))
        assertEquals(1, DailyContentPlanner.sentToday(settings, cycle))
        assertEquals(1, DailyContentPlanner.perOperatorSentToday(settings, cycle, "op1"))
    }

    @Test
    fun soloGroundingDoesNotRepeatAfterDatabaseCommitBeforeSettingsWrite() {
        fun grounding(committed: String?): String? {
            val store = FakeStore().apply { committed?.let(this.committed::add) }
            val settings = newSettings()
            var soloActivity: String? = null
            val service = ProactiveDeliveryService(
                store, settings, ProactiveReplyGenerator {
                    soloActivity = it.soloActivity
                    ProactiveGenerationResult.Success("{}", "synthetic")
                },
                recentSoloActivity = { _, _ -> "independent activity" },
            )
            val next = privateEntry(DailyContentPlanner.KIND_PRIVATE_SECOND).copy(id = "private:op1:1")
            assertEquals(0, DailyContentPlanner.perOperatorSentToday(settings, cycle, "op1"))
            assertTrue(runDeliver(service, next) is DeliveryOutcome.Delivered)
            return soloActivity
        }
        assertEquals(null, grounding("$cycle:private:op1:0"))
        assertEquals("independent activity", grounding("$cycle:private:other:0"))
        assertEquals("independent activity", grounding("2000-01-01:private:op1:0"))
    }

    @Test
    fun committedQuotaSurvivesMissingLegacyCounters() {
        for ((counts, expected) in listOf((1 to 0) to "daily_quota", (1 to 1) to "per_operator_quota")) {
            val store = FakeStore().apply { quotaCounts = counts }
            val settings = newSettings().apply {
                dailyProactiveMax = 1
                proactivePerOperatorDailyMax = 1
            }
            var generated = false
            val service = ProactiveDeliveryService(store, settings, ProactiveReplyGenerator {
                generated = true
                ProactiveGenerationResult.Success("{}", "synthetic")
            })
            val result = assertIs<DeliveryOutcome.Skipped>(runDeliver(service, privateEntry()))
            assertEquals(expected, result.code)
            assertFalse(generated)
        }
    }

    @Test
    fun crossDayEntryIsSkipped() {
        val store = FakeStore()
        val settings = newSettings()
        val outcome = runDeliver(service(store, settings), privateEntry(), cycle = "2000-01-01")
        assertTrue(outcome is DeliveryOutcome.Skipped && outcome.code == "cross_day", "实际 $outcome")
        assertTrue(store.sent.isEmpty())
    }

    @Test
    fun minGapIsRespected() {
        val store = FakeStore()
        store.messages = mutableListOf(aiMessage(id = 2, text = "晚安", at = now - 10 * minute))
        val outcome = runDeliver(service(store, newSettings()), privateEntry())
        assertTrue(outcome is DeliveryOutcome.Skipped && outcome.code == "min_gap", "实际 $outcome")
        assertTrue(store.sent.isEmpty())
    }

    @Test
    fun quietAfterUserIsRespected() {
        val store = FakeStore()
        store.messages = mutableListOf(aiMessage(id = 2, text = "晚安", at = now - 3 * hour))
        store.lastUserAt = now - 5 * minute
        val outcome = runDeliver(service(store, newSettings()), privateEntry())
        assertTrue(outcome is DeliveryOutcome.Skipped && outcome.code == "quiet_after_user", "实际 $outcome")
    }

    @Test
    fun dailyQuotaIsEnforced() {
        val settings = newSettings()
        settings.dailyProactiveMax = 8
        settings.putInt(DailyContentPlanner.sentCountKey(cycle), 8)
        val outcome = runDeliver(service(FakeStore(), settings), privateEntry())
        assertTrue(outcome is DeliveryOutcome.Skipped && outcome.code == "daily_quota", "实际 $outcome")
    }

    @Test
    fun perOperatorQuotaIsEnforced() {
        val settings = newSettings()
        settings.putInt(DailyContentPlanner.perOperatorSentKey(cycle, "op1"), 2)
        val outcome = runDeliver(service(FakeStore(), settings), privateEntry())
        assertTrue(outcome is DeliveryOutcome.Skipped && outcome.code == "per_operator_quota", "实际 $outcome")
    }

    @Test
    fun followUpCancelledWhenUserReplied() {
        val store = FakeStore()
        store.messages = mutableListOf(
            aiMessage(id = 2, text = "我在楼下便利店", at = now - 5 * minute),
            ChatMessage(
                id = 3, sessionId = "s1", senderName = "绳匠", content = "好，我马上下来",
                type = "text", timestamp = now - 2 * minute, isMe = true,
            ),
        )
        val outcome = runDeliver(service(store, newSettings()), privateEntry(DailyContentPlanner.KIND_FOLLOW_UP))
        assertTrue(outcome is DeliveryOutcome.Skipped && outcome.code == "user_replied", "实际 $outcome")
        assertTrue(store.sent.isEmpty())
    }

    @Test
    fun retryableGeneratorKeepsPendingAndReleasesDelivery() {
        val store = FakeStore()
        val outcome = runDeliver(
            service(store, newSettings(), ProactiveGenerationResult.Retryable("网络超时")),
            privateEntry(),
        )
        assertTrue(outcome is DeliveryOutcome.Retryable, "实际 $outcome")
        assertTrue(store.sent.isEmpty())
        assertTrue(store.released.contains("$cycle:private:op1:0"), "可重试失败应释放 delivery 以便重投")
        assertEquals(0, DailyContentPlanner.sentToday(newSettings(), cycle))
    }

    @Test
    fun fatalGeneratorMarksDeliveryCompletedWithoutMessage() {
        val store = FakeStore()
        val outcome = runDeliver(
            service(store, newSettings(), ProactiveGenerationResult.Fatal("模型未配置")),
            privateEntry(),
        )
        assertTrue(outcome is DeliveryOutcome.Fatal, "实际 $outcome")
        assertTrue(store.sent.isEmpty())
        assertTrue(store.completed.contains("$cycle:private:op1:0"))
    }

    @Test fun expiredOrFutureDoesNotGenerate() {
        val store = FakeStore()
        val gen = FakeGenerator(ProactiveGenerationResult.Success("{}", "test"))
        val service = ProactiveDeliveryService(store,newSettings(),gen)
        for (at in listOf(now+1,now-hour,now-5*hour)) {
            assertTrue(runDeliver(service,privateEntry().copy(at=at)) is DeliveryOutcome.Skipped)
        }
        assertEquals(0,gen.calls)
        assertTrue(store.claimed.isEmpty())
    }

    @Test fun changedWhileGeneratingCannotPublish() {
        for (reason in listOf("reply","appointment","disabled","late","dispatch","permission","cleared")) {
            val store = FakeStore()
            val prefs = newSettings()
            var agenda = "original"
            var finished = now
            val service = ProactiveDeliveryService(store,prefs,ProactiveReplyGenerator {
                when (reason) {
                    "reply" -> store.messages.add(aiMessage(8,"test",now).copy(isMe=true))
                    "appointment" -> agenda = "moved"
                    "disabled" -> prefs.autoAiEnabled = false
                    "late" -> finished += hour
                    "dispatch" -> store.dispatched = setOf("op1")
                    "permission" -> prefs.idleProactiveChatEnabled = false
                    "cleared" -> prefs.advanceMemoryTimelineEpoch(store.session!!.id)
                }
                ProactiveGenerationResult.Success("{}","test")
            },deliveryClock={finished},agendaVersion={_,_->agenda})
            val outcome = runDeliver(service,privateEntry())
            assertTrue(outcome is DeliveryOutcome.Skipped && outcome.code == "changed",reason)
            assertTrue(store.sent.isEmpty() && store.unread == 0)
            assertEquals(0,DailyContentPlanner.sentToday(prefs,cycle))
        }
    }

    @Test fun appointmentPreventsGeneration() {
        val store = FakeStore()
        val gen = FakeGenerator(ProactiveGenerationResult.Success("{}", "test"))
        val service = ProactiveDeliveryService(store,newSettings(),gen,agendaVersion={_,_->"busy"})
        assertTrue(runDeliver(service,privateEntry()) is DeliveryOutcome.Skipped)
        assertEquals(0,gen.calls)
    }

    @Test fun optionalPreparationRevalidatesAtDelivery() = kotlinx.coroutines.runBlocking {
        for (mode in listOf("same","changed","off","late","busy","cleared")) {
            val prefs = newSettings()
            prefs.putBoolean("proactive_prepare_early",mode!="off")
            val store = FakeStore()
            var version = "original"
            var count = 0
            val service = ProactiveDeliveryService(store,prefs,ProactiveReplyGenerator {
                count++
                ProactiveGenerationResult.Success("draft$count","test")
            },agendaVersion={_,_->version})
            val entry = privateEntry().copy(at=now)
            repeat(2) { service.prepare(entry,cycle,now-2*minute) }
            assertTrue(store.sent.isEmpty() && store.claimed.isEmpty() && store.unread==0)
            assertEquals(if(mode=="off") 0 else 1,count)
            assertEquals(0,DailyContentPlanner.sentToday(prefs,cycle))
            if (mode=="changed") version="replanned"
            if (mode=="cleared") prefs.advanceMemoryTimelineEpoch(store.session!!.id)
            if (mode=="busy") version="busy"
            service.deliver(entry,cycle,if(mode=="late") now+6*minute else now)
            if (mode=="busy") assertTrue(store.sent.isEmpty())
            else assertEquals(if(mode=="same" || mode=="off") "draft1" else "draft2",store.sent.single().json)
        }
    }

    // ---- helpers ----

    private fun runDeliver(
        service: ProactiveDeliveryService,
        entry: DailyContentPlanner.DailyPlanEntry,
        cycle: String = this.cycle,
    ): DeliveryOutcome = kotlinx.coroutines.runBlocking { service.deliver(entry, cycle, now) }

    private fun aiMessage(id: Long, text: String, at: Long): ChatMessage = ChatMessage(
        id = id,
        sessionId = "s1",
        senderName = "阿米娅",
        content = """{"segments":[{"type":"dialogue","content":"$text"}]}""",
        type = "ai_json",
        timestamp = at,
        isMe = false,
    )

    private class FakeGenerator(private val result: ProactiveGenerationResult) : ProactiveReplyGenerator {
        var calls = 0
        override suspend fun generate(input: ProactiveGenerationInput): ProactiveGenerationResult {
            calls++
            return result
        }
    }

    private class SentRecord(
        val json: String,
        val type: String,
        val isMe: Boolean,
        val mode: String,
        val emotion: String,
        val state: String,
        val location: String,
    )

    private class FakeStore : ProactiveDeliveryStore {
        var operator: Operator? = Operator(
            id = "op1", name = "阿米娅", title = "近卫", privatePrompt = "温和", intimacy = 40,
        )
        var session: ChatSession? = ChatSession(
            id = "s1", operatorId = "op1", operatorName = "阿米娅", mode = "online",
        )
        var messages: MutableList<ChatMessage> = mutableListOf()
        var lastUserAt: Long? = null
        var shortTerm: String? = "用户喜欢咖啡"
        var impression: String? = null
        var dispatched: Set<String> = emptySet()
        val sent = mutableListOf<SentRecord>()
        var unread = 0
        val claimed = mutableSetOf<String>()
        val completed = mutableSetOf<String>()
        val released = mutableSetOf<String>()
        private var nextId = 100L

        override suspend fun getOperator(operatorId: String): Operator? = operator
        override suspend fun getSession(operatorId: String): ChatSession? = session
        override suspend fun getMessages(sessionId: String): List<ChatMessage> = messages.toList()
        override suspend fun getLastUserMessageAt(sessionId: String): Long? = lastUserAt
        override suspend fun getShortTermSummary(sessionId: String): String? = shortTerm
        override suspend fun getLongTermImpression(operatorId: String): String? = impression
        override suspend fun getActiveDispatchOperatorIds(): Set<String> = dispatched

        val committed = mutableSetOf<String>()

        override suspend fun hasCommittedPrivateDelivery(cycle: String, operatorId: String): Boolean =
            listOf("$cycle:private:$operatorId:0", "$cycle:private:$operatorId:1", "$cycle:followUp:$operatorId")
                .any { it in committed }

        var quotaCounts = 0 to 0

        override suspend fun committedPrivateCounts(cycle: String, operatorId: String): Pair<Int, Int> =
            quotaCounts

        override suspend fun commitAiJsonDelivery(
            deliveryId: String,
            claimedAt: Long,
            sessionId: String,
            senderName: String,
            mode: String,
            json: String,
            emotion: String,
            state: String,
            location: String,
            timestamp: Long,
        ): Long {
            sent += SentRecord(json, "ai_json", false, mode, emotion, state, location)
            unread++
            committed += deliveryId
            completeDelivery(deliveryId, timestamp)
            return nextId++
        }

        override suspend fun claimDelivery(deliveryId: String, now: Long): Boolean {
            if (deliveryId in claimed) return false
            claimed += deliveryId
            return true
        }

        override suspend fun completeDelivery(deliveryId: String, now: Long) {
            completed += deliveryId
        }

        override suspend fun releaseDelivery(deliveryId: String, now: Long) {
            released += deliveryId
        }
    }

    @Test
    fun momentEntryPublishesMomentWithoutPrivateMessage() {
        // 动态不需要私聊会话：连 session 都没有时也必须能发布。
        val store = FakeStore().apply { session = null }
        val settings = newSettings().apply {
            dailyAutoMomentEnabled = true
            idleProactiveChatEnabled = false // 主动私聊关闭也不影响每日固定动态
        }
        var publishedOperator: String? = null
        val service = ProactiveDeliveryService(
            store, settings, FakeGenerator(
                ProactiveGenerationResult.Success("{}", "不应被调用"),
            ),
            momentPublisher = { operatorId, _ -> publishedOperator = operatorId; 777L },
        )
        val outcome = kotlinx.coroutines.runBlocking { service.deliver(privateEntry(kind = DailyContentPlanner.KIND_MOMENT), cycle, now) }
        assertTrue(outcome is DeliveryOutcome.Delivered, "实际=$outcome")
        assertEquals("op1", publishedOperator)
        assertTrue(store.sent.isEmpty(), "动态不应写成私聊消息")
        assertEquals(0, store.unread)
        assertTrue(store.completed.isNotEmpty())
    }

    @Test
    fun momentEntrySkippedWhenDailyMomentDisabled() {
        val store = FakeStore()
        val settings = newSettings().apply { dailyAutoMomentEnabled = false }
        var called = false
        val service = ProactiveDeliveryService(
            store, settings, FakeGenerator(ProactiveGenerationResult.Success("{}", "x")),
            momentPublisher = { _, _ -> called = true; 1L },
        )
        val outcome = kotlinx.coroutines.runBlocking { service.deliver(privateEntry(kind = DailyContentPlanner.KIND_MOMENT), cycle, now) }
        assertTrue(outcome is DeliveryOutcome.Skipped, "实际=$outcome")
        assertEquals(false, called)
    }
}
