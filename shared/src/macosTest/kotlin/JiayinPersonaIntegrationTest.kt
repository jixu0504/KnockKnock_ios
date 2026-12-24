package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.*
import com.rhodes.privatechat.shared.db.*
import com.rhodes.privatechat.shared.domain.persona.definition.*
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.prompt.PromptModuleDefaults
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.*

class JiayinPersonaIntegrationTest {
    private val preset get() = ZzzPresets.operators.single { it.id == JiayinPersona.ID }
    private val oldJson get() = ZzzPersonaProfiles.byOperatorId.getValue(JiayinPersona.ID)

    private fun environment(body: suspend (RhodesDatabase, ChatRepository, SettingsRepository) -> Unit) = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "jiayin-synthetic", onConfiguration = { it.copy(inMemory = true) })
        try {
            val db = RhodesDatabase(driver)
            val wrapper = DatabaseWrapper().also { it.injectForTest(db) }
            body(db, ChatRepository(wrapper), SettingsRepository(PromptTestSettings()))
        } finally { driver.close() }
    }

    @Test fun freshPresetUsesReconstructedPersonalityAndOriginalPromptsStayIntact() = environment { db, repo, _ ->
        repo.ensurePresetOperators()
        val definitions = CharacterDefinitionRepository(db)
        val record = assertNotNull(definitions.getActiveRecord(preset.id))
        assertEquals(JiayinPersona.json, record.profileJson)
        assertEquals(CharacterDefinitionSource.BUILTIN, record.source)
        repeat(3) { repo.ensurePresetOperators() }
        assertEquals(1, definitions.listVersions(preset.id).size)
        assertEquals(preset, repo.getOperator(preset.id))
        assertTrue(CharacterDefinitionCodec.parse(record.profileJson) is DefinitionValidation.Valid)
    }

    @Test fun untouchedOldBuiltinGetsOneReversibleVersionAndRollbackIsRespected() = environment { db, repo, _ ->
        repo.insertOperator(preset)
        val definitions = CharacterDefinitionRepository(db)
        assertTrue(definitions.createVersion(preset.id, oldJson, CharacterDefinitionSource.BUILTIN, nowMs = 1, activate = true)
            is CharacterDefinitionRepository.CreateResult.Created)
        val old = assertNotNull(definitions.getVersion(preset.id, 1))
        repo.ensurePresetOperators()
        val active = assertNotNull(definitions.getActiveRecord(preset.id))
        assertEquals(2, definitions.listVersions(preset.id).size)
        assertEquals(JiayinPersona.json, active.profileJson)
        assertEquals(CharacterDefinitionSource.MIGRATED, active.source)
        assertEquals(old.profileJson, definitions.getVersion(preset.id, 1)?.profileJson)
        val editor = PersonaEditor(db)
        fun load() = Json.decodeFromString<PersonaSheet>(editor.run(preset.id, "load", "", 0, "", 100))
        assertTrue(load().activeBuiltin)
        assertEquals(7, load().fields.traits.size)
        assertEquals("ok", editor.run(preset.id, "activate", load().revision, 1, "", 101))
        repeat(3) { repo.ensurePresetOperators() }
        assertEquals(1L, definitions.currentActiveVersion(preset.id))
        assertEquals(2, definitions.listVersions(preset.id).size)
        assertEquals("ok", editor.run(preset.id, "activate", load().revision, 0, "", 102))
        repo.ensurePresetOperators()
        assertNull(definitions.getActiveRecord(preset.id))
    }

    @Test fun customizedDisabledAndImportedProfilesAreNeverReplaced() = environment { db, repo, _ ->
        repo.insertOperator(preset)
        val definitions = CharacterDefinitionRepository(db)
        val custom = CharacterDefinitionCodec.encode(JiayinPersona.profile.copy(coreTraits = listOf(TraitSpec("warmth", 0.2, "人工保留"))))
        definitions.createVersion(preset.id, custom, CharacterDefinitionSource.IMPORTED, nowMs = 1, activate = true)
        val before = definitions.listVersions(preset.id)
        repeat(2) { repo.ensurePresetOperators() }
        assertEquals(before, definitions.listVersions(preset.id))
        db.characterDefinitionsQueries.clearActiveVersion(3, preset.id, 1)
        val disabled = definitions.listVersions(preset.id)
        repo.ensurePresetOperators()
        assertEquals(disabled, definitions.listVersions(preset.id))
        assertNull(definitions.getActiveRecord(preset.id))
    }

    @Test fun modifiedLegacyPromptsAndVersionHistoryPreventAutomaticUpgrade() = environment { db, repo, _ ->
        repo.insertOperator(preset.copy(privatePrompt = "USER_AUTHORED_PERSONA"))
        val definitions = CharacterDefinitionRepository(db)
        definitions.createVersion(preset.id, oldJson, CharacterDefinitionSource.BUILTIN, nowMs = 1, activate = true)
        val before = definitions.listVersions(preset.id)
        repo.ensurePresetOperators()
        assertEquals(before, definitions.listVersions(preset.id))
        assertEquals("USER_AUTHORED_PERSONA", repo.getOperator(preset.id)?.privatePrompt)
        // Even if the current version is a rolled-back original, additional history blocks reseeding.
        repo.updateOperator(preset)
        definitions.createVersion(preset.id, oldJson, nowMs = 2)
        val withHistory = definitions.listVersions(preset.id)
        repo.ensurePresetOperators()
        assertEquals(withHistory, definitions.listVersions(preset.id))
    }

    @Test fun stableIdAndNameGuardExcludeLookalikesAndRenamedRoles() = environment { db, repo, _ ->
        repo.insertOperator(preset.copy(name = "同 ID 自建角色"))
        repo.insertOperator(Operator("lookalike", "耀嘉音"))
        repo.ensurePresetOperators()
        assertNull(BuiltinPersona.profile(db, preset.id))
        assertNull(CharacterDefinitionRepository(db).getActiveRecord(preset.id))
        assertNull(CharacterDefinitionRepository(db).getActiveRecord("lookalike"))
    }

    @Test fun editorSaveKeepsResilienceAndFullRequestReceivesProfileWithoutResearchTranscript() = environment { db, repo, settings ->
        repo.ensurePresetOperators()
        val editor = PersonaEditor(db)
        fun load() = Json.decodeFromString<PersonaSheet>(editor.run(preset.id, "load", "", 0, "", 100))
        val first = load()
        val edited = first.fields.copy(traits = first.fields.traits.map {
            if (it.id == "energy_resilience") it.copy(level = 0.75) else it
        })
        assertEquals("ok", editor.run(preset.id, "save", first.revision, 0,
            Json.encodeToString(PersonaFields.serializer(), edited), 101))
        val active = CharacterDefinitionRepository(db).getActive(preset.id) as ActiveDefinitionLookup.Valid
        assertEquals(JiayinPersona.profile.behavioralPatterns, active.profile.behavioralPatterns)
        assertEquals(0.75, active.profile.coreTraits.single { it.id == "energy_resilience" }.level)
        val session = repo.getOrCreateSession(preset.id, preset.name)
        val wrapper = DatabaseWrapper().also { it.injectForTest(db) }
        val wiring = PrivatePromptWiring(repo, wrapper, settings)
        val request = wiring.debugBuildPrompt(session, "我们把刚才那个玩笑继续讲完吧")
        val system = request.first { it.role == "system" }.content
        for (trait in active.profile.coreTraits) assertTrue(trait.note in system, trait.id)
        for (pattern in active.profile.behavioralPatterns) assertTrue(pattern.tendency in system, pattern.situation)
        assertTrue("55%" in system)
        assertTrue("46%" in system)
        assertTrue("边界可温柔或俏皮地说清" in system)
        assertTrue("性格与表达发生冲突时，以当前启用档案" in system)
        assertFalse("M0682" in system || "原始对话" in system || "高质量对话Few-shot" in system)
        assertEquals(1, Regex(Regex.escape(preset.privatePrompt)).findAll(system).count())
        assertEquals(1, Regex("【自然交流与独立人格】").findAll(system).count())
        settings.promptEngineV2Enabled = false
        val legacy = wiring.debugBuildPrompt(session, "晚安").first { it.role == "system" }.content
        assertFalse("energy_resilience" in legacy)
        assertFalse("【自然交流与独立人格】" in legacy)
        assertTrue(preset.privatePrompt in legacy)
    }

    @Test fun generalizedFrameworkRespectsModesAndReducesDefaultPromptSize() {
        for (type in listOf("private", "group")) for (mode in listOf("online", "offline", "director")) {
            val updated = PromptModuleDefaults.behavior(type, mode, v2 = true)
            val old = PromptModuleDefaults.behavior(type, mode)
            assertTrue(updated.length < old.length, "$type/$mode ${updated.length} >= ${old.length}")
            assertTrue("玩笑" in updated && "人格" in updated && "当前意愿" in updated)
            assertFalse("每轮至少" in updated || "必须先直接关心" in updated || "不把人放走" in updated)
            if (mode == "online") assertTrue("仅发送台词" in updated)
            if (mode == "director") assertTrue("用户不在场" in updated)
            if (mode == "offline") assertTrue("不代写用户心理" in updated)
        }
    }
}
