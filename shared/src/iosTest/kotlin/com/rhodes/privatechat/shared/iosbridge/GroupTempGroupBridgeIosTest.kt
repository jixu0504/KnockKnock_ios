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
import com.rhodes.privatechat.shared.model.Operator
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.4.3 群管理 / 临时群聊 —— 真实 SQLite 回归（`:shared:iosSimulatorArm64Test`）。
 *
 * 覆盖：
 * - **R1 群成员移除**：正常移除、成员不存在、仅剩 1 人拒绝、私聊 id 拒绝、按名字存储的历史群可移除；
 *   并且 `memories` / `memory_items` / `memory_source_queue` **行数一条不少**（0.4.2 起的红线）。
 * - **R4 临时群聊**：`tmpgroup_<uuid>` 前缀与 uuid 形态、锚点（同行角色）在 members 首位、
 *   `rules` 落场景、`mode=director` **且模式切换被拒**、`listTempGroups` 与既有 `group_` 列表隔离、
 *   清空/删除消息放行但记忆行不删、删除临时群不碰记忆表。
 */
class GroupTempGroupBridgeIosTest {

    private var driver: NativeSqliteDriver? = null
    private val suiteName = "tempgroup_bridge_test_${getpid()}_${kotlin.random.Random.nextInt(100000)}"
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
        val dbName = "tempgroup_bridge_${getpid()}_${kotlin.random.Random.nextInt(100000)}.db"
        val created = NativeSqliteDriver(RhodesDatabase.Schema, dbName)
        driver = created
        RhodesDatabase.Schema.create(created)
        val database = RhodesDatabase(created)
        val wrapper = DatabaseWrapper().also { it.injectForTest(database) }
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suiteName)))
        return Env(ChatRepository(wrapper, settings), database, wrapper, settings)
    }

    /** 3 名角色：amiya（同行/锚点）、blaze（偶遇）、nicole（偶遇）。 */
    private suspend fun seedOperators(env: Env) {
        env.repo.insertOperator(Operator(id = "op_amiya", name = "阿米娅", intimacy = 60, userRelation = "搭档"))
        env.repo.insertOperator(Operator(id = "op_blaze", name = "煌", intimacy = 0))
        env.repo.insertOperator(Operator(id = "op_nicole", name = "妮可", intimacy = 20))
    }

    private fun bridge(env: Env, scope: CoroutineScope): GroupChatBridge = GroupChatBridge(
        chatRepo = env.repo,
        dbWrapper = env.wrapper,
        settingsRepo = env.settings,
        workScope = scope,
        mainScope = scope,
        sessionProvider = SessionListBridge(env.repo, env.settings, scope, scope),
    )

    private suspend fun CoroutineScope.awaitCreate(
        bridge: GroupChatBridge,
        memberIds: List<String>,
        anchorId: String,
        scene: String,
    ): Pair<String?, String?> = suspendCancellableCoroutine { continuation ->
        bridge.createTempGroup(memberIds, anchorId, scene) { sessionId, error -> continuation.resume(sessionId to error) }
    }

    private suspend fun CoroutineScope.awaitRemoveMember(
        bridge: GroupChatBridge,
        sessionId: String,
        memberId: String,
    ): String? = suspendCancellableCoroutine { continuation ->
        bridge.removeGroupMember(sessionId, memberId) { error -> continuation.resume(error) }
    }

    private suspend fun CoroutineScope.awaitSetMode(
        bridge: GroupChatBridge,
        sessionId: String,
        mode: String,
    ): String? = suspendCancellableCoroutine { continuation ->
        bridge.setGroupMode(sessionId, mode) { error -> continuation.resume(error) }
    }

    private suspend fun CoroutineScope.awaitTempGroups(
        bridge: GroupChatBridge,
    ): Pair<List<TempGroupSummaryDto>, String?> = suspendCancellableCoroutine { continuation ->
        bridge.listTempGroups { list, error -> continuation.resume(list to error) }
    }

    private suspend fun CoroutineScope.awaitDeleteTempGroup(
        bridge: GroupChatBridge,
        sessionId: String,
    ): String? = suspendCancellableCoroutine { continuation ->
        bridge.deleteTempGroup(sessionId) { error -> continuation.resume(error) }
    }

    // ==================================================================
    // R4 临时群聊：创建 / 列表 / 模式锁定
    // ==================================================================

    @Test
    fun ordinaryProductionRequestsKeepGroupGrantsAndMemorySeparate() = runBlocking {
        val env = newEnvironment()
        env.settings.promptEngineV2Enabled = true
        env.settings.setMemoryInjectionAllowed("group_chat", "MEMBER_PRIVATE_CHAT", true)
        seedOperators(env)
        val bridge = bridge(env, this)
        val members = listOf("op_amiya", "op_blaze")
        suspend fun create(name: String): String = suspendCancellableCoroutine { continuation ->
            bridge.createGroup(name, members) { id, _ -> continuation.resume(requireNotNull(id)) }
        }
        val a = create("合成群甲")
        val b = create("合成群乙")
        val query = "紫晶航路档案密码"
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val wiring = PrivatePromptWiring(env.repo, env.wrapper, env.settings)
        suspend fun book(id: String, marker: String) {
            val text = "$query $marker"
            env.repo.knowledgeBases.save(
                com.rhodes.privatechat.shared.model.KnowledgeBase(id, id, text, createdAt = now, updatedAt = now),
                listOf(com.rhodes.privatechat.shared.model.KnowledgeBaseChunk(
                    "${id}_chunk", id, 0, content = text, createdAt = now, updatedAt = now,
                )),
            )
            assertEquals(1, wiring.knowledgeBase.indexBook(id).succeeded)
        }
        suspend fun grant(id: String, ids: List<String>): String? = suspendCancellableCoroutine { continuation ->
            bridge.saveGroupKnowledge(id, ids) { continuation.resume(it) }
        }
        book("group_a_book", "甲群知识标记")
        book("group_b_book", "乙群知识标记")
        book("member_book", "角色知识标记")
        env.repo.knowledgeBases.replaceAssignments(members.first(), listOf(
            com.rhodes.privatechat.shared.model.OperatorKnowledgeBaseAssignment(members.first(), "member_book"),
        ))
        assertNull(grant(a, listOf("group_a_book")))
        assertNull(grant(b, listOf("group_b_book")))
        env.repo.knowledgeBases.replaceAssignmentsForKnowledgeBase("group_a_book", emptyList())
        suspend fun memory(ownerType: String, owner: String, session: String, kind: MemorySourceKind, marker: String) {
            env.repo.memoryV2.insertMemoryItem(MemoryItem(
                ownerType = ownerType, ownerId = owner, sessionId = session, memoryLevel = MemoryLevel.L1,
                memoryType = "event", sourceKind = kind, sourceRefId = session, content = "$query $marker",
                importance = 90, privacy = "private", createdAt = now, updatedAt = now,
            ))
        }
        memory("group", a, a, MemorySourceKind.GROUP_CHAT, "甲群记忆标记")
        memory("group", b, b, MemorySourceKind.GROUP_CHAT, "乙群记忆标记")
        memory("group", a, b, MemorySourceKind.GROUP_CHAT, "错配会话标记")
        val privateSession = env.repo.getOrCreateSession(members.first(), "阿米娅")
        memory("operator", members.first(), privateSession.id, MemorySourceKind.PRIVATE_CHAT, "成员私聊记忆标记")
        env.repo.replaceShortTermMemory(Memory(sessionId = privateSession.id, operatorId = members.first(),
            type = MemoryType.SHORT_TERM, content = "成员私聊摘要标记"))
        assertTrue(wiring.memoryV2.repairMemoryIndex().repaired >= 4)
        suspend fun request(id: String): String = bridge.promptAssembler.assemble(
            com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildRequest(
                id, id, "online", false, false,
                "阿米娅，$query", query, query, emptySet(), null, null, false, { 0L },
            )
        ).apiMessages.joinToString("\n") { it.content }
        val exclusions = listOf("错配会话标记", "成员私聊记忆标记", "成员私聊摘要标记", "角色知识标记")
        for ((id, own, other) in listOf(Triple(a, "甲", "乙"), Triple(b, "乙", "甲"))) {
            val text = request(id)
            assertTrue("${own}群记忆标记" in text)
            assertTrue("${own}群知识标记" in text)
            for (marker in exclusions + listOf("${other}群记忆标记", "${other}群知识标记")) {
                assertFalse(marker in text)
            }
        }
        assertNull(grant(a, emptyList()))
        assertFalse("甲群知识标记" in request(a))
        assertTrue("乙群知识标记" in request(b))
    }

    @Test
    fun createTempGroupStoresDirectorSessionWithAnchorFirstAndSceneRules() = runBlocking {
        val env = newEnvironment()
        seedOperators(env)
        val bridge = bridge(env, this)

        val (sessionId, error) = awaitCreate(
            bridge,
            memberIds = listOf("op_blaze", "op_nicole"),
            anchorId = "op_amiya",
            scene = "雨夜便利店门口，阿米娅和用户同行，煌从巷子里出来。",
        )
        assertNull(error, "创建临时群应成功，实际错误：$error")
        requireNotNull(sessionId)
        assertTrue(sessionId.startsWith("tmpgroup_"), "临时群 id 前缀必须是 tmpgroup_：$sessionId")
        val uuid = sessionId.removePrefix("tmpgroup_")
        assertTrue(
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(uuid),
            "临时群 id 必须是 tmpgroup_<uuid>：$sessionId",
        )

        val session = requireNotNull(env.repo.getSession(sessionId))
        assertEquals("director", session.mode, "临时群必须固定导演模式（修正 1）")
        assertEquals(sessionId, session.operatorId, "临时群 operatorId 与 id 同源")
        assertEquals("偶遇 · 阿米娅", session.operatorName, "群名取同行角色名")
        assertEquals("op_amiya,op_blaze,op_nicole", session.members, "锚点（同行角色）必须在 members 首位")
        assertEquals("雨夜便利店门口，阿米娅和用户同行，煌从巷子里出来。", session.rules, "场景必须写入 rules")
        assertEquals("", session.lastMessage, "新临时群没有消息预览")
        assertTrue(session.lastTime > 0L, "lastTime 必须刷新为创建时间")

        // 列表：临时群只出现在临时群列表，不进既有 group_ 列表
        val (tempGroups, listError) = awaitTempGroups(bridge)
        assertNull(listError, listError)
        val row = tempGroups.singleOrNull { it.sessionId == sessionId }
        requireNotNull(row)
        assertEquals("op_amiya", row.anchorOperatorId)
        assertEquals("阿米娅", row.anchorName)
        assertEquals(3, row.memberCount)
        assertEquals(listOf("阿米娅", "煌", "妮可"), row.memberNames)
        assertEquals("雨夜便利店门口，阿米娅和用户同行，煌从巷子里出来。", row.sceneText)
        assertEquals("director", row.mode)
        val regularGroups = env.repo.getAllSessionsSync().filter { it.operatorId.startsWith("group_") }
        assertFalse(regularGroups.any { it.id == sessionId }, "临时群不得进入既有 group_ 群列表")

        println(
            "0.4.3 createTempGroup id=$sessionId mode=${session.mode} members=${session.members} " +
                "rules=${session.rules} anchor=${row.anchorName}",
        )
    }

    @Test
    fun createTempGroupRejectsInvalidInputsWithoutWritingRows() = runBlocking {
        val env = newEnvironment()
        seedOperators(env)
        val bridge = bridge(env, this)
        val sessionsBefore = env.repo.getAllSessionsSync().size

        val (id1, err1) = awaitCreate(bridge, memberIds = emptyList(), anchorId = "op_amiya", scene = "只有同行者")
        assertNull(id1)
        assertEquals("至少选择 2 位成员（含同行角色）", err1)

        val (id2, err2) = awaitCreate(bridge, memberIds = listOf("op_blaze"), anchorId = "谁啊", scene = "错锚点")
        assertNull(id2)
        assertEquals("同行角色不存在：谁啊", err2)

        val (id3, err3) = awaitCreate(bridge, memberIds = listOf("op_blaze"), anchorId = "  ", scene = "空锚点")
        assertNull(id3)
        assertEquals("请选择同行角色", err3)

        val (id4, err4) = awaitCreate(bridge, memberIds = listOf("ghost"), anchorId = "op_amiya", scene = "幽灵成员")
        assertNull(id4, "只剩锚点一个有效成员时必须拒绝")
        assertEquals("至少选择 2 位成员（含同行角色）", err4)

        assertEquals(sessionsBefore, env.repo.getAllSessionsSync().size, "失败创建不得落任何会话行")
    }

    @Test
    fun tempGroupModeSwitchIsRejectedButRegularGroupModeSwitchStillWorks() = runBlocking {
        val env = newEnvironment()
        seedOperators(env)
        val bridge = bridge(env, this)
        val (tempId, _) = awaitCreate(bridge, listOf("op_blaze"), "op_amiya", "雨夜")
        requireNotNull(tempId)

        val locked = awaitSetMode(bridge, tempId, "online")
        assertEquals("临时群聊固定为导演模式", locked, "临时群模式切换必须被拒（修正 1）")
        assertEquals("director", env.repo.getSession(tempId)?.mode, "被拒后 mode 必须仍为 director")

        // 对照：既有 group_ 群聊模式切换行为不变
        val groupId = "group_regression"
        env.repo.insertSession(
            ChatSession(
                id = groupId, operatorId = groupId, operatorName = "既有群",
                members = "op_amiya,op_blaze", mode = "online",
            ),
        )
        val switched = awaitSetMode(bridge, groupId, "director")
        assertNull(switched, "既有群聊仍可切换模式：$switched")
        assertEquals("director", env.repo.getSession(groupId)?.mode)
        // ... 再切回来，确认既有路径完全可用
        assertNull(awaitSetMode(bridge, groupId, "online"))
        assertEquals("online", env.repo.getSession(groupId)?.mode)
    }

    // ==================================================================
    // R1 群成员移除
    // ==================================================================

    /** 群会话 + 3 条消息 + 记忆三层行（独立于消息行，删除/移除都不得动）。 */
    private suspend fun seedGroupWithMemories(env: Env, groupId: String, members: String) {
        val repo = env.repo
        val db = env.database
        // 已存在的会话（如刚创建的临时群）不覆盖其 mode/rules，只补消息与记忆行。
        if (repo.getSession(groupId) == null) {
            repo.insertSession(
                ChatSession(
                    id = groupId, operatorId = groupId, operatorName = "群管理测试群",
                    lastMessage = "初始预览", lastTime = now, mode = "online",
                    members = members, mutedMembers = "op_blaze",
                ),
            )
        } else {
            val existing = requireNotNull(repo.getSession(groupId))
            repo.insertSession(existing.copy(members = members, mutedMembers = "op_blaze"))
        }
        repeat(3) { index ->
            repo.sendMessage(
                groupId,
                ChatMessage(
                    id = MESSAGE_ID_BASE + index, sessionId = groupId, senderId = "op_blaze",
                    senderName = "煌", content = "群消息$index", type = "text",
                    timestamp = now + index, isMe = false,
                ),
            )
        }
        repo.saveMemory(
            Memory(
                sessionId = groupId, operatorId = groupId, type = MemoryType.SHORT_TERM,
                content = SHORT_TERM_TOKEN, createdAt = now,
            ),
        )
        repeat(2) { index ->
            repo.insertMemoryItem(
                MemoryItem(
                    ownerType = "group", ownerId = groupId, memoryLevel = MemoryLevel.L1,
                    memoryType = "event", sourceKind = MemorySourceKind.GROUP_CHAT,
                    sourceRefId = "$groupId:epoch1:$MESSAGE_ID_BASE-${MESSAGE_ID_BASE + 2}",
                    sessionId = groupId,
                    content = "$MEMORY_ITEM_TOKEN$index：大家在群里聊了兼职的事。",
                    importance = 60, privacy = "public", createdAt = now, updatedAt = now,
                ),
            )
        }
        repo.insertMemorySource(
            MemorySourceItem(
                sourceKind = MemorySourceKind.GROUP_CHAT, ownerType = "group", ownerId = groupId,
                sourceRefId = "$groupId:epoch1:$MESSAGE_ID_BASE-${MESSAGE_ID_BASE + 2}",
                contentText = SOURCE_QUEUE_TOKEN, timestamp = now, createdAt = now,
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

    @Test
    fun removeGroupMemberUpdatesMembersKeepsHistoryAndMemories() = runBlocking {
        val env = newEnvironment()
        seedOperators(env)
        val groupId = "group_remove_${getpid()}"
        seedGroupWithMemories(env, groupId, members = "op_amiya,op_blaze,op_nicole")
        val bridge = bridge(env, this)

        val messagesBefore = env.repo.countMessages(groupId)
        val memoriesBefore = memoriesBySession(env.database, groupId)
        val itemsBefore = memoryItemsByGroup(env.database, groupId)
        val sourcesBefore = pendingSources(env.database)
        val shortTermBefore = env.repo.getShortTermMemory(groupId)
        assertEquals(3L, messagesBefore)
        assertEquals(1, memoriesBefore)
        assertEquals(2, itemsBefore)
        assertEquals(1, sourcesBefore)

        val error = awaitRemoveMember(bridge, groupId, "op_blaze")
        assertNull(error, "移除成员应成功，实际错误：$error")

        val session = requireNotNull(env.repo.getSession(groupId))
        assertEquals("op_amiya,op_nicole", session.members, "members 必须去掉被移除成员")
        assertEquals("", session.mutedMembers, "被移除成员的禁言残留必须一并清掉")
        // 历史消息保留（微信同款：移出后历史仍可见）
        assertEquals(messagesBefore, env.repo.countMessages(groupId), "移除成员不得删除任何历史消息")
        assertTrue(env.repo.getMessageById(MESSAGE_ID_BASE) != null, "被移除成员发过的消息必须保留")
        // 记忆/关系一张表都不许动
        assertEquals(memoriesBefore, memoriesBySession(env.database, groupId), "memories 行数不得变化")
        assertEquals(itemsBefore, memoryItemsByGroup(env.database, groupId), "memory_items 行数不得变化")
        assertEquals(sourcesBefore, pendingSources(env.database), "memory_source_queue 行数不得变化")
        assertEquals(SHORT_TERM_TOKEN, env.repo.getShortTermMemory(groupId)?.content, "短期摘要必须仍可读")
        assertEquals(shortTermBefore?.id, env.repo.getShortTermMemory(groupId)?.id, "短期摘要行不得被替换")

        println(
            "0.4.3 removeGroupMember group=$groupId members=${session.members} " +
                "messages=$messagesBefore->${env.repo.countMessages(groupId)} " +
                "memories=$memoriesBefore->${memoriesBySession(env.database, groupId)} " +
                "items=$itemsBefore->${memoryItemsByGroup(env.database, groupId)} " +
                "sources=$sourcesBefore->${pendingSources(env.database)}",
        )
    }

    @Test
    fun removeGroupMemberRejectsUnknownMemberLastMemberAndPrivateSession() = runBlocking {
        val env = newEnvironment()
        seedOperators(env)
        val bridge = bridge(env, this)

        val groupId = "group_remove_guard_${getpid()}"
        seedGroupWithMemories(env, groupId, members = "op_amiya,op_blaze")
        // 成员不存在
        assertEquals("该成员不在群里：op_nicole", awaitRemoveMember(bridge, groupId, "op_nicole"))
        assertEquals("op_amiya,op_blaze", env.repo.getSession(groupId)?.members, "拒绝路径零副作用")
        // 只剩 1 人时拒绝
        assertNull(awaitRemoveMember(bridge, groupId, "op_blaze"))
        assertEquals("op_amiya", env.repo.getSession(groupId)?.members)
        assertEquals("至少要保留一位成员", awaitRemoveMember(bridge, groupId, "op_amiya"), "最后一位成员不得移除")
        assertEquals("op_amiya", env.repo.getSession(groupId)?.members, "被拒后 members 不变")
        // 私聊 id 拒绝
        val privateId = "session_op_amiya"
        env.repo.insertSession(
            ChatSession(
                id = privateId, operatorId = "op_amiya", operatorName = "阿米娅",
                members = "op_amiya,op_blaze", lastMessage = "", lastTime = now,
            ),
        )
        assertEquals("仅支持移除群聊成员", awaitRemoveMember(bridge, privateId, "op_blaze"))
        assertEquals("op_amiya,op_blaze", env.repo.getSession(privateId)?.members, "私聊 id 拒绝且零副作用")
    }

    @Test
    fun removeGroupMemberSupportsLegacyNameStorageAndTempGroups() = runBlocking {
        val env = newEnvironment()
        seedOperators(env)
        val bridge = bridge(env, this)

        // 历史群 members 可能存名字（引擎按 id/name 双解析），移除必须同样可用
        val legacyGroupId = "group_legacy_${getpid()}"
        env.repo.insertSession(
            ChatSession(
                id = legacyGroupId, operatorId = legacyGroupId, operatorName = "历史群",
                members = "阿米娅,煌", lastMessage = "", lastTime = now, mode = "online",
            ),
        )
        assertNull(awaitRemoveMember(bridge, legacyGroupId, "阿米娅"))
        assertEquals("煌", env.repo.getSession(legacyGroupId)?.members, "按名字存储的成员也必须能移除")

        // 临时群成员移除同样可用（成员列表只影响后续发言）
        val (tempId, _) = awaitCreate(bridge, listOf("op_blaze", "op_nicole"), "op_amiya", "雨夜")
        requireNotNull(tempId)
        assertNull(awaitRemoveMember(bridge, tempId, "op_nicole"))
        assertEquals("op_amiya,op_blaze", env.repo.getSession(tempId)?.members)
        assertEquals("op_amiya", com.rhodes.privatechat.shared.domain.chat.group.TempGroupIds
            .anchorOperatorId(env.repo.getSession(tempId)?.members.orEmpty()), "锚点必须仍是首位")
    }

    // ==================================================================
    // R4 临时群聊：清空/删除消息放行 + 删除临时群 + 记忆表零删除
    // ==================================================================

    @Test
    fun tempGroupClearAndDeleteAreAllowedWithoutTouchingMemories() = runBlocking {
        val env = newEnvironment()
        seedOperators(env)
        val bridge = bridge(env, this)
        val (tempId, _) = awaitCreate(bridge, listOf("op_blaze"), "op_amiya", "雨夜便利店门口")
        requireNotNull(tempId)
        // 把记忆行挂到临时群会话上（模拟引擎/维护路径可能写入的摘要），并播 2 条消息
        seedGroupWithMemories(env, tempId, members = "op_amiya,op_blaze")
        val memoriesBefore = memoriesBySession(env.database, tempId)
        val itemsBefore = memoryItemsByGroup(env.database, tempId)
        val sourcesBefore = pendingSources(env.database)

        // 0.4.2 的清空逻辑对 tmpgroup_ 放行
        val clearError = suspendCancellableCoroutine<String?> { continuation ->
            bridge.clearGroupMessages(tempId) { error -> continuation.resume(error) }
        }
        assertNull(clearError, "临时群清空必须放行：$clearError")
        assertEquals(0L, env.repo.countMessages(tempId))
        assertEquals(memoriesBefore, memoriesBySession(env.database, tempId), "清空临时群消息不得删 memories")
        assertEquals(itemsBefore, memoryItemsByGroup(env.database, tempId), "清空临时群消息不得删 memory_items")
        assertEquals(sourcesBefore, pendingSources(env.database), "清空临时群消息不得删 memory_source_queue")

        // 删除整场：会话行 + 消息行消失，记忆表仍然一条不少
        val deleteError = awaitDeleteTempGroup(bridge, tempId)
        assertNull(deleteError, "删除临时群应成功：$deleteError")
        assertNull(env.repo.getSession(tempId), "会话行必须被删除")
        assertEquals(0L, env.repo.countMessages(tempId))
        assertEquals(memoriesBefore, memoriesBySession(env.database, tempId), "删除临时群不得删 memories（红线）")
        assertEquals(itemsBefore, memoryItemsByGroup(env.database, tempId), "删除临时群不得删 memory_items（红线）")
        assertEquals(sourcesBefore, pendingSources(env.database), "删除临时群不得删 memory_source_queue（红线）")

        // 删除对非临时群/私聊必须拒绝
        assertEquals("仅支持删除临时群聊", awaitDeleteTempGroup(bridge, "group_f01"))
        assertEquals("仅支持删除临时群聊", awaitDeleteTempGroup(bridge, "session_op_amiya"))
        assertEquals(
            "临时群聊不存在：$tempId",
            awaitDeleteTempGroup(bridge, tempId),
            "重复删除同一临时群必须明确报不存在",
        )
    }

    private companion object {
        const val MESSAGE_ID_BASE = 1000L
        const val SHORT_TERM_TOKEN = "群聊短期摘要：我们一起做过兼职，暗号是 KQMEM-0.4.3。"
        const val MEMORY_ITEM_TOKEN = "群记忆"
        const val SOURCE_QUEUE_TOKEN = "群聊窗口原文副本：我们约好周末去海边。"
    }
}