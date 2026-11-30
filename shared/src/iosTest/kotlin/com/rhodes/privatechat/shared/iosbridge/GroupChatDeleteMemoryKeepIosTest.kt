package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Memory
import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemorySourceItem
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.model.MemoryType
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSUserDefaults
import platform.posix.getpid
import kotlin.coroutines.resume
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.4.2 群聊内容删除 / 清空 —— **记忆保留红线回归**（`:shared:iosSimulatorArm64Test`，真实 SQLite）。
 *
 * 红线：群聊删除消息绝不能让记忆消失。记忆分三层独立存储：
 * - `memories`：按 sessionId 的短期/日摘要；
 * - `memory_items`：sourceKind=GROUP_CHAT（ownerType=group、ownerId=groupId、sessionId=groupId）；
 * - `memory_source_queue`：自带 contentText 副本，**不依赖消息行**。
 *
 * 它们与 `chat_messages` 无外键、无级联，所以 [GroupChatBridge.clearGroupMessages] /
 * [GroupChatBridge.deleteGroupMessageAny] 删消息后，记忆行数必须一条不少、短期摘要仍可读。
 * 若有人把「重启群聊」路径的 `deleteShortTermMemory` / `clearGroupRestartMemory` 混进删除路径，
 * 本测试会立刻红。
 */
class GroupChatDeleteMemoryKeepIosTest {

    private var driver: NativeSqliteDriver? = null
    private val suiteName = "group_delete_memory_test_${getpid()}_${kotlin.random.Random.nextInt(100000)}"
    private val now = 1_800_000_000_000L

    @AfterTest
    fun tearDown() {
        NSUserDefaults(suiteName = suiteName).removePersistentDomainForName(suiteName)
        driver?.close()
        driver = null
    }

    private class Env(
        val repo: ChatRepository,
        val database: RhodesDatabase,
        val wrapper: DatabaseWrapper,
        val settings: SettingsRepository,
    )

    private fun newEnvironment(): Env {
        val dbName = "group_delete_memory_${getpid()}_${kotlin.random.Random.nextInt(100000)}.db"
        val created = NativeSqliteDriver(RhodesDatabase.Schema, dbName)
        driver = created
        RhodesDatabase.Schema.create(created)
        val database = RhodesDatabase(created)
        val wrapper = DatabaseWrapper().also { it.injectForTest(database) }
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suiteName)))
        return Env(ChatRepository(wrapper, settings), database, wrapper, settings)
    }

    /** 3 条群消息 + 1 条短期记忆 + 2 条 GROUP_CHAT memory_items + 1 条待处理记忆源（全部独立于消息行）。 */
    private suspend fun seedGroupWithMemories(env: Env, groupId: String) {
        val repo = env.repo
        val db = env.database
        repo.insertSession(
            ChatSession(
                id = groupId,
                operatorId = groupId,
                operatorName = "删除测试群",
                lastMessage = "初始预览",
                lastTime = now,
                mode = "online",
                members = "zzz058,zzz059",
            ),
        )
        repeat(3) { index ->
            val messageId = MESSAGE_ID_BASE + index
            repo.sendMessage(
                groupId,
                ChatMessage(
                    id = messageId,
                    sessionId = groupId,
                    senderId = "zzz058",
                    senderName = "妮可",
                    content = "群消息$index",
                    type = "text",
                    timestamp = now + index,
                    isMe = index == 0,
                ),
            )
            if (index == 0) {
                repo.addDisplayEventIfAbsent(groupId, messageId, 0, now + index)
                db.replyTurnsQueries.insertReplyTurnIfAbsent(
                    "turn-$groupId-$index", groupId, "group", "manual", messageId, "",
                    "online", now + index, now + index, now + index,
                )
            }
        }
        repo.saveMemory(
            Memory(
                sessionId = groupId,
                operatorId = groupId,
                type = MemoryType.SHORT_TERM,
                content = SHORT_TERM_TOKEN,
                createdAt = now,
            ),
        )
        repeat(2) { index ->
            repo.insertMemoryItem(
                MemoryItem(
                    ownerType = "group",
                    ownerId = groupId,
                    memoryLevel = MemoryLevel.L1,
                    memoryType = "event",
                    sourceKind = MemorySourceKind.GROUP_CHAT,
                    sourceRefId = "$groupId:epoch1:$MESSAGE_ID_BASE-${MESSAGE_ID_BASE + 2}",
                    sessionId = groupId,
                    content = "$MEMORY_ITEM_TOKEN$index：大家在群里聊了兼职的事。",
                    importance = 60,
                    privacy = "public",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        repo.insertMemorySource(
            MemorySourceItem(
                sourceKind = MemorySourceKind.GROUP_CHAT,
                ownerType = "group",
                ownerId = groupId,
                sourceRefId = "$groupId:epoch1:$MESSAGE_ID_BASE-${MESSAGE_ID_BASE + 2}",
                contentText = SOURCE_QUEUE_TOKEN,
                timestamp = now,
                createdAt = now,
            ),
        )
    }

    private fun memoriesBySession(db: RhodesDatabase, sessionId: String): Int =
        db.memoriesQueries.getAllMemoriesForBackup().executeAsList().count { it.sessionId == sessionId }

    private fun memoryItemsByGroup(db: RhodesDatabase, groupId: String): Int =
        db.memoryItemsQueries.getMemoryItemsByOwner("group", groupId).executeAsList().size

    private fun pendingSources(db: RhodesDatabase): Int =
        db.memorySourceQueueQueries.getPendingMemorySources(Long.MAX_VALUE, Long.MAX_VALUE, 1000L)
            .executeAsList().size

    private suspend fun CoroutineScope.awaitClear(bridge: GroupChatBridge, sessionId: String): String? =
        suspendCancellableCoroutine { continuation ->
            bridge.clearGroupMessages(sessionId) { error -> continuation.resume(error) }
        }

    private suspend fun CoroutineScope.awaitDeleteAny(
        bridge: GroupChatBridge,
        sessionId: String,
        messageId: Long,
    ): String? = suspendCancellableCoroutine { continuation ->
        bridge.deleteGroupMessageAny(sessionId, messageId) { error -> continuation.resume(error) }
    }

    @Test
    fun clearGroupMessagesDeletesMessagesButKeepsAllMemories() = runBlocking {
        val env = newEnvironment()
        val groupId = "group_delkeep_${getpid()}"
        seedGroupWithMemories(env, groupId)
        val bridge = GroupChatBridge(
            chatRepo = env.repo,
            dbWrapper = env.wrapper,
            settingsRepo = env.settings,
            workScope = this,
            mainScope = this,
            sessionProvider = SessionListBridge(env.repo, env.settings, this, this),
        )

        val messagesBefore = env.repo.countMessages(groupId)
        val shortTermBefore = env.repo.getShortTermMemory(groupId)
        val memoriesBefore = memoriesBySession(env.database, groupId)
        val itemsBefore = memoryItemsByGroup(env.database, groupId)
        val sourcesBefore = pendingSources(env.database)
        assertEquals(3L, messagesBefore, "初始应有 3 条群消息")
        assertEquals(1, memoriesBefore, "初始应有 1 条短期记忆")
        assertEquals(2, itemsBefore, "初始应有 2 条 GROUP_CHAT memory_items")
        assertEquals(1, sourcesBefore, "初始应有 1 条待处理记忆源")

        val error = awaitClear(bridge, groupId)

        // 1) 消息域清空（消息行 / 展示事件 / 回复轮次 / 会话预览）
        assertNull(error, "清空群聊记录应成功，实际错误：$error")
        assertEquals(0L, env.repo.countMessages(groupId), "清空后消息必须为 0")
        assertEquals(0, env.database.chatDisplayEventsQueries.getDisplayEvents(groupId) { _, _, _ -> }.executeAsList().size)
        assertNull(
            env.database.replyTurnsQueries.getReplyTurnBySource(groupId, MESSAGE_ID_BASE).executeAsOneOrNull(),
            "该消息的回复轮次必须随消息删除",
        )
        val session = requireNotNull(env.repo.getSession(groupId))
        assertEquals("", session.lastMessage, "空会话 lastMessage 必须置空")
        assertEquals(0L, session.lastTime, "空会话 lastTime 必须归零")

        // 2) 记忆域一条不少（红线）
        val memoriesAfter = memoriesBySession(env.database, groupId)
        val itemsAfter = memoryItemsByGroup(env.database, groupId)
        val sourcesAfter = pendingSources(env.database)
        assertEquals(memoriesBefore, memoriesAfter, "memories 行数不得随消息删除变化")
        assertEquals(itemsBefore, itemsAfter, "memory_items 行数不得随消息删除变化")
        assertEquals(sourcesBefore, sourcesAfter, "memory_source_queue 行数不得随消息删除变化")
        assertEquals(1, memoriesAfter)
        assertEquals(2, itemsAfter)
        assertEquals(1, sourcesAfter)

        // 3) 短期摘要仍可读出原文（群聊后续召回依赖它）
        val shortTermAfter = env.repo.getShortTermMemory(groupId)
        assertEquals(SHORT_TERM_TOKEN, shortTermAfter?.content, "清空后短期摘要必须仍可读")
        assertEquals(shortTermBefore?.id, shortTermAfter?.id, "短期摘要行不得被替换/重写")

        // 4) memory_items 正文仍在（L1 群记忆）
        val itemContents = env.database.memoryItemsQueries.getMemoryItemsByOwner("group", groupId)
            .executeAsList().map { it.content }
        assertTrue(itemContents.size == 2 && itemContents.all { it.startsWith(MEMORY_ITEM_TOKEN) }, "群记忆项内容必须保留：$itemContents")

        println(
            "0.4.2 clearGroupMessages group=$groupId " +
                "messages=$messagesBefore->${env.repo.countMessages(groupId)} " +
                "memories=$memoriesBefore->$memoriesAfter " +
                "memoryItems=$itemsBefore->$itemsAfter " +
                "sourceQueue=$sourcesBefore->$sourcesAfter " +
                "shortTermReadable=${shortTermAfter?.content == SHORT_TERM_TOKEN} " +
                "previewEmpty=${session.lastMessage.isEmpty() && session.lastTime == 0L}",
        )
    }

    @Test
    fun deleteGroupMessageAnyRemovesOnlyOneMessageAndKeepsMemories() = runBlocking {
        val env = newEnvironment()
        val groupId = "group_delone_${getpid()}"
        seedGroupWithMemories(env, groupId)
        val bridge = GroupChatBridge(
            chatRepo = env.repo,
            dbWrapper = env.wrapper,
            settingsRepo = env.settings,
            workScope = this,
            mainScope = this,
            sessionProvider = SessionListBridge(env.repo, env.settings, this, this),
        )

        val memoriesBefore = memoriesBySession(env.database, groupId)
        val itemsBefore = memoryItemsByGroup(env.database, groupId)
        assertEquals(3L, env.repo.countMessages(groupId))

        // 删除「我」发的第一条：任意发送者语义（不区分 isMe）
        val error = awaitDeleteAny(bridge, groupId, MESSAGE_ID_BASE)
        assertNull(error, "任意发送者删除应成功，实际错误：$error")

        assertEquals(2L, env.repo.countMessages(groupId), "只应少 1 条消息")
        assertNull(env.repo.getMessageById(MESSAGE_ID_BASE), "目标消息必须已删除")
        assertTrue(env.repo.getMessageById(MESSAGE_ID_BASE + 1) != null, "其他消息必须仍在")

        val memoriesAfter = memoriesBySession(env.database, groupId)
        val itemsAfter = memoryItemsByGroup(env.database, groupId)
        assertEquals(memoriesBefore, memoriesAfter, "单条删除后 memories 行数不得变化")
        assertEquals(itemsBefore, itemsAfter, "单条删除后 memory_items 行数不得变化")
        assertEquals(1, memoriesAfter)
        assertEquals(2, itemsAfter)
        assertEquals(SHORT_TERM_TOKEN, env.repo.getShortTermMemory(groupId)?.content, "单条删除后短期摘要必须仍可读")

        println(
            "0.4.2 deleteGroupMessageAny group=$groupId " +
                "messages=3->${env.repo.countMessages(groupId)} " +
                "memories=$memoriesBefore->$memoriesAfter " +
                "memoryItems=$itemsBefore->$itemsAfter " +
                "shortTermReadable=${env.repo.getShortTermMemory(groupId)?.content == SHORT_TERM_TOKEN}",
        )
    }

    @Test
    fun privateSessionIdIsRejectedAndDeletesNothing() = runBlocking {
        val env = newEnvironment()
        val repo = env.repo
        val privateSessionId = "session_zzz001"
        val privateMessageId = 2000L
        repo.insertSession(
            ChatSession(
                id = privateSessionId,
                operatorId = "zzz001",
                operatorName = "私聊对象",
                lastMessage = "私聊预览",
                lastTime = now,
            ),
        )
        repo.sendMessage(
            privateSessionId,
            ChatMessage(
                id = privateMessageId,
                sessionId = privateSessionId,
                senderId = "zzz001",
                senderName = "私聊对象",
                content = "私聊消息不能丢",
                timestamp = now,
                isMe = false,
            ),
        )
        repo.saveMemory(
            Memory(
                sessionId = privateSessionId,
                operatorId = "zzz001",
                type = MemoryType.SHORT_TERM,
                content = PRIVATE_MEMORY_TOKEN,
                createdAt = now,
            ),
        )
        val bridge = GroupChatBridge(
            chatRepo = repo,
            dbWrapper = env.wrapper,
            settingsRepo = env.settings,
            workScope = this,
            mainScope = this,
            sessionProvider = SessionListBridge(repo, env.settings, this, this),
        )

        val clearError = awaitClear(bridge, privateSessionId)
        assertEquals("仅支持清空群聊记录", clearError, "私聊 id 必须被前缀校验拒绝")
        assertEquals(1L, repo.countMessages(privateSessionId), "私聊消息一条都不能被删")
        assertTrue(repo.getMessageById(privateMessageId) != null, "私聊消息行必须仍在")
        assertEquals(1, memoriesBySession(env.database, privateSessionId), "私聊记忆不得被动")
        assertEquals(PRIVATE_MEMORY_TOKEN, repo.getShortTermMemory(privateSessionId)?.content)

        val deleteError = awaitDeleteAny(bridge, privateSessionId, privateMessageId)
        assertEquals("仅支持删除群聊消息", deleteError, "私聊 id 的任意删除也必须被拒绝")
        assertEquals(1L, repo.countMessages(privateSessionId), "被拒绝的删除必须零副作用")
        assertTrue(repo.getMessageById(privateMessageId) != null, "被拒绝后私聊消息行必须仍在")

        println(
            "0.4.2 privateRejected session=$privateSessionId " +
                "clearError=$clearError deleteAnyError=$deleteError " +
                "messages=1->${repo.countMessages(privateSessionId)} " +
                "memories=1->${memoriesBySession(env.database, privateSessionId)}",
        )
    }

    private companion object {
        const val MESSAGE_ID_BASE = 1000L
        const val SHORT_TERM_TOKEN = "群聊短期摘要：我们一起做过兼职，暗号是 KQMEM-0.4.2。"
        const val MEMORY_ITEM_TOKEN = "群记忆"
        const val SOURCE_QUEUE_TOKEN = "群聊窗口原文副本：我们约好周末去海边。"
        const val PRIVATE_MEMORY_TOKEN = "私聊短期摘要：不能因为群聊删除而消失。"
    }
}