package com.rhodes.privatechat.shared.domain.chat.group

import com.rhodes.privatechat.shared.domain.chat.StreamingClient
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.domain.data.MessageMaxIdSource
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.context.PersonaBehaviorHooks
import com.rhodes.privatechat.shared.domain.persona.context.PersonaContextRequest
import com.rhodes.privatechat.shared.domain.persona.context.PersonaTurnEvent
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.ChatSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** M2-F-03 · 临时群生命周期状态、策略与群聊 pre/post 集成（内存 store + 记录型 hooks）。 */
class TempGroupLifecycleTest {

    private class Fixture(
        val h: GroupEngineHarness,
        val engine: GroupChatEngine,
        val records: MutableList<PersonaTurnEvent>,
        val diagnostics: MutableList<String>,
    )

    private suspend fun seedTempSession(h: GroupEngineHarness, groupId: String, lastTime: Long) {
        val members = GroupEngineHarness.defaultOperators()
        h.context.operators = members
        h.extras.operators = members
        val session = ChatSession(
            id = groupId,
            operatorId = groupId,
            operatorName = "偶遇 · 阿米娅",
            members = "amiya,blaze",
            rules = "相遇场景",
            mutedMembers = "",
            mode = "director",
            lastTime = lastTime,
        )
        h.store.seedSession(session)
        h.extras.sessions = listOf(session)
    }

    private fun fixture(groupId: String, lastTime: Long): Fixture = runBlocking {
        val h = GroupEngineHarness()
        seedTempSession(h, groupId, lastTime)
        val records = mutableListOf<PersonaTurnEvent>()
        val diagnostics = mutableListOf<String>()
        val hooks = object : PersonaBehaviorHooks {
            override suspend fun pre(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                records += event
                return null
            }
            override suspend fun post(event: PersonaTurnEvent): BehaviorDecisionCoordinator.Outcome? {
                records += event
                return null
            }
        }
        val client = object : StreamingClient {
            override suspend fun complete(messages: List<AiMessage>, stage: String): String = GroupEngineHarness.taggedReply()
        }
        val engine = GroupChatEngine(
            scope = h.scope,
            store = h.store,
            extras = h.extras,
            allocator = MessageIdAllocator(MessageMaxIdSource { h.store.blockingMaxId() }, h.settings),
            settings = h.settings,
            assembler = h.assembler,
            aiClient = client,
            contextSource = h.context,
            promptSource = h.promptSource,
            clock = h.clock,
            timeSource = h.timeSource,
            config = h.config,
            semantics = h.semantics,
            events = { e -> h.events += e },
            visionConfigured = { true },
            visionAnalyze = { """{"visibleSummary":"桌上有一只猫","sceneQuality":"clear"}""" },
            imageForModelResolver = { it },
            chatConfigError = { null },
            personaHooks = hooks,
            onPersonaDiagnostic = { diagnostics += it },
        )
        Fixture(h, engine, records, diagnostics)
    }

    private suspend fun send(f: Fixture, groupId: String): Boolean {
        val done = CompletableDeferred<Boolean>()
        val job = f.engine.sendGroupMessage(
            groupId = groupId, groupName = "偶遇 · 阿米娅", text = "你们好", mode = "director",
            onResponseComplete = { done.complete(it) },
        ) ?: return false
        withTimeoutOrNull(20_000L) { job.join() }
        return withTimeoutOrNull(20_000L) { done.await() } == true
    }

    @Test
    fun lifecycleStatesAndPolicyAreSessionOnly() {
        val now = 1_765_929_600_000L
        val active = TempGroupLifecycle.status(
            "tmpgroup_abc", sessionExists = true, lastActivityAt = now - 1_000, nowMs = now,
        )
        assertEquals(TempGroupLifecycle.STATE_ACTIVE, active.state)
        assertTrue(TempGroupLifecycle.allowsPersonaHooks(active))
        assertTrue(active.policy.sessionOnly)
        assertFalse(active.policy.writesGlobalState)
        assertFalse(active.policy.allowPrivateOptionalSources)

        val expired = TempGroupLifecycle.status(
            "tmpgroup_abc", sessionExists = true,
            lastActivityAt = now - TempGroupLifecycle.DEFAULT_TTL_MS - 1, nowMs = now,
        )
        assertEquals(TempGroupLifecycle.STATE_EXPIRED, expired.state)
        assertFalse(TempGroupLifecycle.allowsPersonaHooks(expired))

        val boundary = TempGroupLifecycle.status(
            "tmpgroup_abc", sessionExists = true,
            lastActivityAt = now - TempGroupLifecycle.DEFAULT_TTL_MS, nowMs = now,
        )
        assertEquals(TempGroupLifecycle.STATE_ACTIVE, boundary.state, "恰好等于 TTL 仍视为活跃")

        val ended = TempGroupLifecycle.status("tmpgroup_abc", sessionExists = false, lastActivityAt = now, nowMs = now)
        assertEquals(TempGroupLifecycle.STATE_ENDED, ended.state)
        assertFalse(TempGroupLifecycle.allowsPersonaHooks(ended))

        val legacyNoTime = TempGroupLifecycle.status("tmpgroup_abc", sessionExists = true, lastActivityAt = 0, nowMs = now)
        assertEquals(TempGroupLifecycle.STATE_ACTIVE, legacyNoTime.state, "旧数据无 lastTime 时按活跃处理")

        val notTemp = TempGroupLifecycle.status("group_abc", session = null, nowMs = now)
        assertEquals(TempGroupLifecycle.STATE_NOT_TEMP_GROUP, notTemp.state)
        assertFalse(notTemp.isTempGroup)
        assertFalse(TempGroupLifecycle.isTempGroup("session_amiya"))
        assertTrue(TempGroupLifecycle.isTempGroup("tmpgroup_abc"))

        val session = ChatSession(id = "tmpgroup_abc", operatorId = "tmpgroup_abc", operatorName = "偶遇", lastTime = now - 10)
        assertEquals(TempGroupLifecycle.STATE_ACTIVE, TempGroupLifecycle.status("tmpgroup_abc", session, now).state)
        // 自定义 TTL 生效
        val shortTtl = TempGroupLifecycle.status("tmpgroup_abc", session, now, ttlMs = 5)
        assertEquals(TempGroupLifecycle.STATE_EXPIRED, shortTtl.state)
    }

    @Test
    fun activeTempGroupRunsPrePostWithTemporarySurfaceAndSessionOnlyFlag() = runBlocking {
        val groupId = "tmpgroup_live_1"
        val f = fixture(groupId, lastTime = 0L)
        assertTrue(send(f, groupId), "临时群聊天应正常完成")
        val pre = f.records.filter { it.phase == "pre" }
        val post = f.records.filter { it.phase == "post" }
        assertEquals(listOf("amiya", "blaze"), pre.map { it.characterId })
        assertEquals(setOf("amiya", "blaze"), post.map { it.characterId }.toSet())
        for (e in f.records) {
            assertEquals(groupId, e.sessionId)
            assertEquals(PersonaContextRequest.SURFACE_TEMPORARY_GROUP, e.surface, "临时群必须使用 temporary_group surface")
            assertTrue(e.turnId.startsWith("group:$groupId:"), "真实群 turnId：${e.turnId}")
        }
        assertTrue(f.diagnostics.none { it.contains("temp_group_session_only_deferred") }, "不应再跳过临时群 pre/post：${f.diagnostics}")
        assertTrue(f.h.store.getMessagesSync(groupId).any { it.type == "ai_json" }, "回复照常落库")
    }

    @Test
    fun expiredTempGroupSkipsPreAndPostButChatStillCompletes() = runBlocking {
        val groupId = "tmpgroup_old_1"
        val now = 1_750_000_000_000L
        val old = now - TempGroupLifecycle.DEFAULT_TTL_MS - 10_000L
        val f = fixture(groupId, lastTime = old)
        assertEquals(now, f.h.clock.nowMillis())
        assertTrue(send(f, groupId), "过期临时群聊天仍应可完成（Persona 跳过，不影响聊天）")
        assertTrue(f.records.isEmpty(), "过期临时群不得执行 pre/post：${f.records}")
        assertTrue(f.diagnostics.contains("group_persona_pre_skipped:temp_group_expired"), "诊断应记录 pre 跳过：${f.diagnostics}")
        assertTrue(f.diagnostics.contains("group_persona_post_skipped:temp_group_expired"), "诊断应记录 post 跳过：${f.diagnostics}")
        assertTrue(f.h.store.getMessagesSync(groupId).any { it.type == "ai_json" })
    }
}
