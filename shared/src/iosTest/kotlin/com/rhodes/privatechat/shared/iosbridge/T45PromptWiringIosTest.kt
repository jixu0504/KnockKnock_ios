package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSUserDefaults
import platform.posix.getpid
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildRequest
import kotlinx.serialization.json.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNull
import com.rhodes.privatechat.shared.data.ZzzPersonaProfiles
import com.rhodes.privatechat.shared.data.ZzzPresets
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionCodec
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionRepository
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionSource
import com.rhodes.privatechat.shared.domain.persona.definition.PersonaEditor
import com.rhodes.privatechat.shared.domain.persona.definition.PersonaSheet
import com.rhodes.privatechat.shared.domain.persona.definition.profileOrNull
import com.rhodes.privatechat.shared.model.*

/**
 * T45 iOS 路径测试（`:shared:iosSimulatorArm64Test`，模拟器真实运行）：
 * 验证 `PrivatePromptWiring` 的真实依赖装配 —— 预置 L3 记忆 + 自定义模板引用
 * `{{LONG_TERM_IMPRESSION}}` 后，`PrivatePromptAssembler.build` 输出必须包含：
 * - 预置记忆原文（证明 MemoryV2 稳定印象 provider 已接线）；
 * - 角色名 / 用户名（证明人设与用户档案 provider 已接线）；
 * - `【本轮参考资料】`/`【用户本轮消息】` 四层提示词结构。
 *
 * 不依赖网络/模型供应商（只是 build，不调用模型）。
 */
class T45PromptWiringIosTest {

    private var driver: NativeSqliteDriver? = null
    private val suiteName = "t45_wiring_test_${getpid()}_${kotlin.random.Random.nextInt(100000)}"

    @AfterTest
    fun tearDown() {
        NSUserDefaults(suiteName = suiteName).removePersistentDomainForName(suiteName)
        driver?.close()
        driver = null
    }

    private fun newEnvironment(): Triple<ChatRepository, DatabaseWrapper, SettingsRepository> {
        val dbName = "t45_wiring_${getpid()}_${kotlin.random.Random.nextInt(100000)}.db"
        val created = NativeSqliteDriver(RhodesDatabase.Schema, dbName)
        driver = created
        RhodesDatabase.Schema.create(created)
        val database = RhodesDatabase(created)
        val wrapper = DatabaseWrapper().also { it.injectForTest(database) }
        val settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suiteName)))
        val repo = ChatRepository(wrapper, settings)
        return Triple(repo, wrapper, settings)
    }

    @Test
    fun freshPresetStateAndPrivateMessagesMatchActiveProfiles() = runBlocking {
        val (repo, wrapper, settings) = newEnvironment()
        settings.promptEngineV2Enabled = true
        repo.operators.ensurePresetOperators()
        val wiring = PrivatePromptWiring(repo, wrapper, settings)
        val status = PromptRuntimeStatusBridge(repo, wrapper.database)
        val states = Json.parseToJsonElement(status.characterStatesJson()).jsonArray
            .associate { it.jsonObject.getValue("characterId").jsonPrimitive.content to it.jsonObject }
        for ((id, raw) in ZzzPersonaProfiles.byOperatorId) {
            val state = states.getValue(id)
            assertFalse(state.getValue("hasState").jsonPrimitive.boolean, id)
            assertEquals("平静", state.getValue("emotion").jsonPrimitive.content, id)
            assertEquals(80, state.getValue("energyPercent").jsonPrimitive.int, id)
            assertEquals(80, state.getValue("socialBatteryPercent").jsonPrimitive.int, id)
            val profile = requireNotNull(CharacterDefinitionCodec.parse(raw).profileOrNull)
            val op = requireNotNull(repo.operators.getOperator(id))
            val session = repo.getOrCreateSession(id, op.name, op.avatarUri)
            val system = wiring.debugBuildPrompt(session, "今天过得怎么样？")
                .filter { it.role == "system" }.joinToString("\n") { it.content }
            val expected = profile.coreTraits.map { it.note } + profile.socialTraits.map { it.behavior } +
                profile.values.map { it.value } + profile.canonConstraints + profile.identity.background +
                profile.behavioralPatterns.map { it.tendency } + profile.identity.role
            assertTrue(expected.all { it.trim() in system }, "Missing definition content for $id")
        }
    }

    @Test
    fun editedTraitsAndPrinciplesFollowTheirOwnMemberAcrossRequests() = runBlocking {
        val (repo, wrapper, settings) = newEnvironment()
        settings.promptEngineV2Enabled = true
        val bridge = PromptRuntimeStatusBridge(repo, wrapper.database)
        val privateChat = PrivatePromptWiring(repo, wrapper, settings)
        val groups = GroupChatBridge(repo, wrapper, settings, this, this, SessionListBridge(repo, settings, this, this))
        val group = ChatSession("group_check", "group_check", "测试组", members = "qa1,qa2")
        repo.sessions.insertSession(group)
        for (i in 1..2) repo.operators.insertOperator(Operator(id = "qa$i", name = "成员$i"))
        val session = repo.getOrCreateSession("qa1", "成员1", "")
        for (round in 1..3) {
            val high = round != 2
            for (i in 1..2) {
                val id = "qa$i"
                val sheet = Json.decodeFromString<PersonaSheet>(bridge.editPersona(id, "load", "", 0, ""))
                val strong = (i == 1) == high
                val raw = """{"schema_version":1,"identity":{"background":["私聊背景$i"]},
                    "core_traits":[{"id":"warmth","level":${if (strong) 0.9 else 0.1},"note":"倾向$i"}],
                    "values":[{"value":"原则$i","priority":${if (strong) 1 else 3}}],
                    "canon_constraints":["事实$i"]}"""
                assertEquals("ok", bridge.editPersona(id, "saveImport", sheet.revision, 0, raw))
            }
            val query = "第${round}轮，今天有什么计划？"
            val privateText = privateChat.debugBuildPrompt(session, query).joinToString("\n") { it.content }
            val groupText = groups.promptAssembler.assemble(GroupPromptBuildRequest(
                group.id, group.operatorName, "online", false, false, query, query, query,
                emptySet(), null, null, false, { 0L }, "round-$round",
            )).apiMessages.joinToString("\n") { it.content }
            assertTrue("私聊背景1" in privateText && "原则2" !in privateText)
            assertFalse("私聊背景" in groupText)
            for (i in 1..2) {
                val strong = (i == 1) == high
                val strength = if (strong) "很高" else "很低"
                val priority = if (strong) "最重要" else "一般"
                val block = groupText.substringAfter("成员 qa$i：成员$i", "").substringBefore("成员 qa")
                for (text in if (i == 1) listOf(block, privateText) else listOf(block)) {
                    assertTrue("warmth：$strength" in text, "strength round $round member $i")
                    assertTrue("原则$i（$priority）" in text, "priority round $round member $i")
                    assertTrue("事实$i" in text && "事实${3-i}" !in text)
                }
            }
        }
    }

    @Test
    fun presetProfilesInitializeOnlyMissingHistoryAndAppearInV2Chat() = runBlocking {
        val (repo, wrapper, settings) = newEnvironment()
        val db = wrapper.database
        val definitions = CharacterDefinitionRepository(db)
        val editor = PersonaEditor(db)
        val custom = """{"schema_version":1,"canon_constraints":["自定义设定保留"]}"""
        val presets = ZzzPresets.operators.associateBy { it.id }
        val profiles = ZzzPersonaProfiles.byOperatorId
        val target = presets.getValue("zzz035")
        assertEquals("雅", target.name)
        assertEquals(64, profiles.size)
        assertEquals(setOf("zzz063", "zzz066", "zzz067", "zzz068", "zzz069"), presets.keys - profiles.keys)
        assertEquals(presets.size - 5, profiles.keys.intersect(presets.keys).size)

        repo.operators.insertOperator(target.copy(privatePrompt = "原始私聊底稿", groupPrompt = "原始群聊底稿"))
        repo.operators.insertOperator(presets.getValue("zzz001"))
        repo.operators.insertOperator(presets.getValue("zzz002"))
        repo.operators.insertOperator(Operator(id = "custom-lookalike", name = target.name))
        assertTrue(definitions.createVersion("zzz001", custom, nowMs = 1, activate = true)
            is CharacterDefinitionRepository.CreateResult.Created)
        assertTrue(definitions.createVersion("zzz002", custom, nowMs = 1)
            is CharacterDefinitionRepository.CreateResult.Created)
        val existing = definitions.listVersions("zzz001")
        val inactive = definitions.listVersions("zzz002")

        repo.operators.ensurePresetOperators(excludedIds = setOf("zzz003"))
        assertNull(repo.operators.getOperator("zzz003"))
        assertNull(definitions.getActiveRecord("zzz003"))
        repeat(2) { repo.operators.ensurePresetOperators() }
        for ((id, profile) in profiles) {
            if (id == "zzz001" || id == "zzz002") continue
            val record = requireNotNull(definitions.getActiveRecord(id))
            assertEquals(CharacterDefinitionSource.BUILTIN, record.source)
            assertTrue(record.profileJson == profile, "Incorrect profile assigned: $id")
            assertEquals(1, definitions.listVersions(id).size, "Duplicate seed: $id")
        }
        assertEquals(existing, definitions.listVersions("zzz001"))
        assertEquals(inactive, definitions.listVersions("zzz002"))
        assertNull(definitions.getActiveRecord("zzz002"))
        assertNull(definitions.getActiveRecord("custom-lookalike"))
        assertEquals("原始私聊底稿", repo.operators.getOperator(target.id)?.privatePrompt)
        assertEquals("原始群聊底稿", repo.operators.getOperator(target.id)?.groupPrompt)

        val profile = requireNotNull(CharacterDefinitionCodec.parse(profiles.getValue(target.id)).profileOrNull)
        val canon = profile.canonConstraints.sorted().first()
        val session = requireNotNull(repo.getOrCreateSession(target.id, target.name, target.avatarUri))
        val wiring = PrivatePromptWiring(repo, wrapper, settings)
        suspend fun prompt() = wiring.debugBuildPrompt(session, "晚安。").joinToString("\n") { it.content }
        settings.promptEngineV2Enabled = true
        assertTrue(canon in prompt(), "Built-in persona canon missing from the V2 request")
        settings.promptEngineV2Enabled = false
        assertFalse(canon in prompt(), "The legacy engine rendered a V2 persona segment")
        val snapshot = Json.decodeFromString<PersonaSheet>(editor.run(target.id, "load", "", 0, "", 5))
        assertEquals("ok", editor.run(target.id, "activate", snapshot.revision, 0, "", 6))
        repo.operators.ensurePresetOperators()
        assertNull(definitions.getActiveRecord(target.id))
        assertEquals(1, definitions.listVersions(target.id).size)
    }

    @Test
    fun belleUpgradeEditsRollbackAndDisabledDraft() = runBlocking {
        val (repo, wrapper, settings) = newEnvironment()
        val id = "zzz063"
        val original = ZzzPresets.operators.single { it.id == id }.copy(privatePrompt = "测试原稿")
        repo.operators.insertOperator(original)
        val editor = PersonaEditor(wrapper.database)
        val definitions = CharacterDefinitionRepository(wrapper.database)
        fun load() = Json.decodeFromString<PersonaSheet>(editor.run(id, "load", "", 0, "", 111))
        // Opening the editor before seeding must never write or activate a draft.
        val draft = load()
        assertEquals(0L, draft.active)
        assertEquals(5, draft.fields.traits.size)
        assertTrue(definitions.listVersions(id).isEmpty())
        repeat(2) { repo.operators.ensurePresetOperators() }
        val first = load()
        assertEquals(1L, first.active)
        assertTrue(first.activeBuiltin)
        assertEquals(first.fields, first.builtin)
        assertEquals(3, first.fields.principles.size)
        assertEquals(3, first.fields.canon.size)
        assertEquals(1, first.versions.size)
        val session = repo.getOrCreateSession(id, original.name)
        settings.promptEngineV2Enabled = true
        val wiring = PrivatePromptWiring(repo, wrapper, settings)
        suspend fun prompt() = wiring.debugBuildPrompt(session, "测试问候").joinToString { it.content }
        val before = prompt()
        assertTrue(first.fields.traits.all { it.note in before })
        assertTrue(first.fields.principles.all { it.value in before })
        assertTrue(first.fields.canon.all { it in before })
        val edited = first.fields.copy(canon = listOf("仅测试的编辑标记"))
        val json = Json.encodeToString(com.rhodes.privatechat.shared.domain.persona.definition.PersonaFields.serializer(), edited)
        assertEquals("stale", editor.run(id, "save", draft.revision, 0, json, 115))
        assertEquals("ok", editor.run(id, "save", first.revision, 0, json, 116))
        repo.operators.ensurePresetOperators()
        val custom = load()
        assertFalse(custom.activeBuiltin)
        assertEquals(edited, custom.fields)
        assertEquals(first.fields, custom.builtin)
        assertTrue("仅测试的编辑标记" in prompt())
        assertEquals("ok", editor.run(id, "activate", custom.revision, 1, "", 119))
        assertEquals(first.fields, load().fields)
        assertEquals("ok", editor.run(id, "activate", load().revision, 0, "", 120))
        repo.operators.ensurePresetOperators()
        val disabled = load()
        assertEquals(0L, disabled.active)
        assertEquals(first.fields, disabled.fields)
        assertEquals(2, disabled.versions.size)
        assertNull(definitions.getActiveRecord(id))
        assertFalse(first.fields.canon.first() in prompt())
        assertEquals("测试原稿", repo.operators.getOperator(id)?.privatePrompt)
    }

    @Test
    fun belleDoesNotMatchLookalikesOrOldIdCollisions() = runBlocking {
        val (repo, wrapper, _) = newEnvironment()
        repo.operators.insertOperator(Operator("zzz063", "18号邦布"))
        repo.operators.insertOperator(Operator("other", "铃"))
        repo.operators.ensurePresetOperators()
        for (id in listOf("zzz063", "other")) {
            val sheet = Json.decodeFromString<PersonaSheet>(PersonaEditor(wrapper.database).run(id, "load", "", 0, "", 1))
            assertNull(sheet.builtin)
            assertEquals(0L, sheet.active)
        }
    }

    @Test
    fun promptContainsSeededL3MemoryAndProfile() = runBlocking {
        val (repo, wrapper, settings) = newEnvironment()
        repo.operators.ensurePresetOperators()
        val operator = requireNotNull(repo.operators.getAllOperatorsSync().firstOrNull()) { "预设干员缺失" }
        val session = requireNotNull(repo.getOrCreateSession(operator.id, operator.name, operator.avatarUri)) {
            "创建会话失败"
        }
        settings.userName = "T45测试用户"
        val wiring = PrivatePromptWiring(repo, wrapper, settings)

        val token = "T45-IOSTEST-L3-${getpid()}"
        val seedId = wiring.debugSeedL3Memory(session, "用户与${operator.name} 的约定：暗号是 $token。")
        assertTrue(seedId > 0L, "L3 记忆写入失败 id=$seedId")

        // 默认模板（online）不内联 LONG_TERM_IMPRESSION（oracle 同款），用自定义模板验证装配管线。
        settings.saveCustomPromptTemplate(
            "private", session.mode,
            "你是{{OPERATOR_NAME}}，正在以第一人称回应{{USER_NAME}}。\n" +
                "【你记得的相关经历】\n长期印象：{{LONG_TERM_IMPRESSION}}\n{{MEMORY_V2_CONTEXT}}\n",
            0,
        )
        val prompt = wiring.debugBuildPrompt(session, "T45 提示词接线自检：你还记得我们的约定吗？")
        val text = prompt.joinToString("\n") { it.content }
        assertTrue(text.length > 1_000, "提示词过短：${text.length}")
        assertTrue(text.contains(token), "提示词缺少预置 L3 记忆 token")
        assertTrue(text.contains(operator.name), "提示词缺少角色名")
        assertTrue(text.contains("T45测试用户"), "提示词缺少用户档案昵称")
        assertTrue(text.contains("【本轮参考资料】") || text.contains("【资料开始】"), "提示词缺少参考资料边界块")
        assertTrue(text.contains("【用户本轮消息】"), "提示词缺少用户本轮消息块")

    }

    @Test
    fun privateRequestKeepsCurrentSessionMemoryAndAssignedKnowledgeOnly() = runBlocking {
        val (repo, wrapper, settings) = newEnvironment()
        settings.promptEngineV2Enabled = true
        val wiring = PrivatePromptWiring(repo, wrapper, settings)
        suspend fun session(id: String, role: String): ChatSession =
            ChatSession(id, role, role).also { repo.sessions.insertSession(it) }
        repo.operators.insertOperator(Operator(id = "scope_a", name = "档案员甲"))
        repo.operators.insertOperator(Operator(id = "scope_b", name = "档案员乙"))
        val here = session("scope_here", "scope_a")
        val otherSession = session("scope_other", "scope_a")
        val otherRole = session("scope_foreign", "scope_b")
        for ((scope, tag) in listOf(here to "本会话", otherSession to "其他会话", otherRole to "其他角色")) {
            repo.replaceShortTermMemory(Memory(sessionId = scope.id, operatorId = scope.operatorId,
                type = MemoryType.SHORT_TERM, content = "${tag}短记标记"))
            wiring.debugSeedL3Memory(scope, "${tag}长记标记")
        }
        val group = ChatSession("group_scope_sibling", "group_scope_sibling", "档案组", members = here.operatorId)
        repo.sessions.insertSession(group)
        repo.replaceShortTermMemory(Memory(sessionId = group.id, operatorId = group.operatorId,
            type = MemoryType.SHORT_TERM, content = "其他群摘要标记"))
        val query = "查询紫晶航路档案密码及路线"
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        for ((scope, marker) in listOf(here to "本会话向量标记", otherSession to "其他会话向量标记", otherRole to "其他角色向量标记")) {
            repo.memoryV2.insertMemoryItem(MemoryItem(
                ownerType = "operator", ownerId = scope.operatorId, memoryLevel = MemoryLevel.L1,
                memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT,
                sourceRefId = scope.id, sessionId = scope.id, content = "$query $marker",
                importance = 85, privacy = "private", createdAt = now, updatedAt = now,
            ))
        }
        assertTrue(wiring.memoryV2.repairMemoryIndex().repaired >= 3)
        suspend fun book(id: String, role: String, marker: String) {
            val content = "$query，$marker"
            repo.knowledgeBases.save(KnowledgeBase(id, id, content, createdAt = 1, updatedAt = 1),
                listOf(KnowledgeBaseChunk("${id}_chunk", id, 0, content = content, createdAt = 1, updatedAt = 1)))
            repo.knowledgeBases.replaceAssignments(role, listOf(OperatorKnowledgeBaseAssignment(role, id)))
            assertTrue(wiring.knowledgeBase.indexBook(id).succeeded == 1)
        }
        book("scope_book_a", here.operatorId, "本角色书签标记")
        book("scope_book_b", otherRole.operatorId, "其他角色书签标记")
        settings.saveCustomPromptTemplate("private", here.mode,
            "当前摘要：{{SHORT_TERM_SUMMARY}}\n长期印象：{{LONG_TERM_IMPRESSION}}\n{{MEMORY_V2_CONTEXT}}", 0)
        suspend fun prompt() = wiring.debugBuildPrompt(here, query).joinToString("\n") { it.content }
        val request = prompt()
        assertTrue("本会话短记标记" in request)
        assertTrue("本会话长记标记" in request)
        assertTrue("本角色书签标记" in request)
        assertTrue("本会话向量标记" in request)
        for (tag in listOf("其他会话短记标记", "其他会话长记标记", "其他角色短记标记", "其他角色长记标记", "其他角色书签标记", "其他群摘要标记", "其他会话向量标记", "其他角色向量标记")) {
            assertFalse(tag in request)
        }
        settings.setKnowledgeBaseEnabled("private_chat", false)
        assertFalse("本角色书签标记" in prompt())
    }

    @Test
    fun wiringConstructsRealMemoryAndKnowledgeServices() = runBlocking {
        val (repo, wrapper, settings) = newEnvironment()
        val wiring = PrivatePromptWiring(repo, wrapper, settings)
        assertTrue(wiring.statusLine.contains("assembler=PrivatePromptAssembler"), wiring.statusLine)
        assertTrue(wiring.statusLine.contains("memoryV2=MemoryV2Pipeline"), wiring.statusLine)
        assertTrue(wiring.statusLine.contains("knowledge=KnowledgeBaseService"), wiring.statusLine)
        // 无会话/无消息时提取应安全返回 false（不抛异常、不产生副作用）
        assertTrue(!wiring.ingestPrivateChatAfterReply("not-a-session"), "未知会话应安全返回 false")
    }
}
