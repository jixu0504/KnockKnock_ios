package com.rhodes.privatechat.shared.domain.persona.definition

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.BuiltinPersona
import com.rhodes.privatechat.shared.data.JiayinPersona
import com.rhodes.privatechat.shared.data.ZzzPresets
import com.rhodes.privatechat.shared.data.ZzzPersonaProfiles
import com.rhodes.privatechat.shared.db.RhodesDatabase
import platform.Foundation.NSUUID
import platform.Foundation.NSTemporaryDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * M2-A · character_definitions 真实 SQLite 路径（appleTest → macosArm64Test / iosTest 都能跑）。
 *
 * 覆盖：fresh schema（39；M2-A 时期为 36，版本断言随迁移推进：M2-B 38 → M2-D 39）/ 迁移 35→…→38 数据保留 / 版本管理 / active 切换原子性 / 部分唯一索引 /
 * Legacy 回退（无 active / JSON 无效 / 未知 schema）/ 原文 privatePrompt 字节不变 / 草稿需显式激活。
 */
class CharacterDefinitionSqlTest {

    private fun newName(): String = "cd_test_${NSUUID().UUIDString}.db"

    /** Keep file-backed tests independent of the process working directory. */
    private fun openDriver(name: String = newName()): NativeSqliteDriver =
        NativeSqliteDriver(
            RhodesDatabase.Schema,
            name,
            onConfiguration = { config ->
                config.copy(extendedConfig = config.extendedConfig.copy(basePath = NSTemporaryDirectory().trimEnd('/')))
            },
        )

    private val profileJson = """
        {"schema_version":1,
         "identity":{"role":"档案员","background":["在旧档案馆工作"],"affiliation":["档案馆"]},
         "core_traits":[{"id":"independence","level":0.85,"note":"坚持判断"}],
         "values":[{"value":"真相优先","priority":1}],
         "canon_constraints":["不能离开档案馆编制"]}
    """.trimIndent()

    private val profileJsonV2 = """
        {"schema_version":1,
         "identity":{"role":"资深档案员","background":["在旧档案馆工作十年"]},
         "core_traits":[{"id":"independence","level":0.9,"note":"坚持判断"}]}
    """.trimIndent()

    // ---------- SQL helpers ----------

    private fun queryStrings(driver: SqlDriver, sql: String, column: Int = 0): List<String> {
        val out = mutableListOf<String>()
        driver.executeQuery(null, sql, { cursor ->
            while (cursor.next().value) cursor.getString(column)?.let { out += it }
            QueryResult.Value(Unit)
        }, 0)
        return out
    }

    private fun queryLong(driver: SqlDriver, sql: String): Long =
        driver.executeQuery(null, sql, { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0) ?: 0L)
        }, 0).value

    private fun exec(driver: SqlDriver, sql: String, params: List<Any?> = emptyList()) {
        driver.execute(null, sql, params.size) {
            params.forEachIndexed { i, v ->
                when (v) {
                    is String -> bindString(i, v)
                    is Long -> bindLong(i, v)
                    is Int -> bindLong(i, v.toLong())
                    else -> error("unsupported bind: ${v?.let { it::class.simpleName }}")
                }
            }
        }
    }

    private fun seedOperator(
        driver: SqlDriver,
        id: String,
        privatePrompt: String,
        groupPrompt: String = "群聊原文",
        name: String = "测试角色",
    ) {
        exec(
            driver,
            "INSERT INTO operators(id, name, title, privatePrompt, groupPrompt) VALUES (?, ?, ?, ?, ?)",
            listOf(id, name, "", privatePrompt, groupPrompt),
        )
    }

    private fun operatorPrivatePrompt(driver: SqlDriver, id: String): String =
        queryStrings(driver, "SELECT privatePrompt FROM operators WHERE id = '$id'").first()

    // ---------- tests ----------

    @Test
    fun jiayinVoiceRefinementAddsReversibleVersionOnlyForUntouchedShippedProfile() {
        val driver = openDriver()
        try {
            val db = RhodesDatabase(driver)
            val preset = ZzzPresets.operators.single { it.id == JiayinPersona.ID }
            seedOperator(driver, preset.id, preset.privatePrompt, preset.groupPrompt, preset.name)
            val repo = CharacterDefinitionRepository(db)
            val old = repo.createVersion(
                preset.id,
                JiayinPersona.previousShippedJson,
                source = CharacterDefinitionSource.BUILTIN,
                nowMs = 100L,
                activate = true,
            )
            assertTrue(old is CharacterDefinitionRepository.CreateResult.Created)

            BuiltinPersona.upgradeRevisions(db, emptySet(), 200L)

            assertEquals(listOf(2L, 1L), repo.listVersions(preset.id).map { it.version })
            assertEquals(CharacterDefinitionSource.MIGRATED, repo.getVersion(preset.id, 2L)?.source)
            assertTrue(repo.getVersion(preset.id, 2L)?.isActive == true)
            assertTrue("句长随话题自然变化" in repo.getVersion(preset.id, 2L)!!.profileJson)
            assertEquals(JiayinPersona.previousShippedJson, repo.getVersion(preset.id, 1L)?.profileJson)

            // Startup may run this again; the new version and the user's rollback choice remain untouched.
            BuiltinPersona.upgradeRevisions(db, emptySet(), 300L)
            assertEquals(listOf(2L, 1L), repo.listVersions(preset.id).map { it.version })
        } finally {
            driver.close()
        }
    }

    @Test
    fun jiayinVoiceRefinementDoesNotReplaceUserEditedOrRolledBackProfile() {
        val preset = ZzzPresets.operators.single { it.id == JiayinPersona.ID }

        // A profile saved as manual remains manual, even if it began from the old shipped content.
        val editedDriver = openDriver()
        try {
            val db = RhodesDatabase(editedDriver)
            seedOperator(editedDriver, preset.id, preset.privatePrompt, preset.groupPrompt, preset.name)
            val repo = CharacterDefinitionRepository(db)
            val manual = repo.createVersion(
                preset.id,
                JiayinPersona.previousShippedJson,
                source = CharacterDefinitionSource.MANUAL,
                nowMs = 100L,
                activate = true,
            )
            assertTrue(manual is CharacterDefinitionRepository.CreateResult.Created)
            BuiltinPersona.upgradeRevisions(db, emptySet(), 200L)
            assertEquals(listOf(1L), repo.listVersions(preset.id).map { it.version })
            assertEquals(CharacterDefinitionSource.MANUAL, repo.getVersion(preset.id, 1L)?.source)
        } finally {
            editedDriver.close()
        }

        // A rollback to the original shipped profile remains selected after launch-time upgrade checks.
        val rollbackDriver = openDriver()
        try {
            val db = RhodesDatabase(rollbackDriver)
            seedOperator(rollbackDriver, preset.id, preset.privatePrompt, preset.groupPrompt, preset.name)
            val repo = CharacterDefinitionRepository(db)
            assertTrue(repo.createVersion(
                preset.id,
                ZzzPersonaProfiles.byOperatorId.getValue(preset.id),
                source = CharacterDefinitionSource.BUILTIN,
                nowMs = 100L,
                activate = true,
            ) is CharacterDefinitionRepository.CreateResult.Created)
            assertTrue(repo.createVersion(
                preset.id,
                JiayinPersona.previousShippedJson,
                source = CharacterDefinitionSource.MIGRATED,
                nowMs = 150L,
                activate = true,
            ) is CharacterDefinitionRepository.CreateResult.Created)
            assertTrue(repo.activate(preset.id, 1L, nowMs = 175L) is CharacterDefinitionRepository.ActivateResult.Activated)

            BuiltinPersona.upgradeRevisions(db, emptySet(), 200L)

            assertEquals(1L, repo.currentActiveVersion(preset.id))
            assertEquals(listOf(2L, 1L), repo.listVersions(preset.id).map { it.version })
        } finally {
            rollbackDriver.close()
        }
    }

    @Test
    fun editorPreviewIsolationConflictsAndRestore() {
        val driver = openDriver()
        try {
            val db = RhodesDatabase(driver)
            val repo = CharacterDefinitionRepository(db)
            val editor = PersonaEditor(db)
            val json = kotlinx.serialization.json.Json
            repeat(5) { index ->
                val id = "editor_$index"
                seedOperator(driver, id, "档案员\n性格温柔")
                fun run(action: String, token: String = "", target: Long = 0, input: String = "") =
                    editor.run(id, action, token, target, input, 100L + target)
                fun load() = json.decodeFromString<PersonaSheet>(run("load"))
                val draft = load()
                assertEquals(0L, draft.active)
                val fields = PersonaFields(listOf(TraitSpec("warmth", index / 4.0)), listOf(ValueSpec("原则$index")), listOf("约束$index"))
                val input = json.encodeToString(PersonaFields.serializer(), fields)
                val view = json.decodeFromString<PersonaSheet>(run("preview", draft.revision, input = input))
                assertTrue("原则$index" in view.preview && "约束$index" in view.preview && "warmth" in view.preview)
                assertTrue(repo.listVersions(id).isEmpty())
                assertEquals("ok", run("save", draft.revision, input = input))
                assertEquals("stale", run("save", draft.revision, input = input))
                val first = load()
                assertEquals(view.preview, first.preview)
                assertEquals("invalid", run("save", first.revision, input = "{}"))
                assertEquals("ok", run("save", first.revision, input = input.replace("原则", "修订")))
                assertEquals("stale", run("activate", first.revision, 1))
                assertEquals("missing", run("activate", load().revision, 99))
                assertEquals(2L, load().active)
                assertEquals("ok", run("activate", load().revision, 1))
                assertEquals(fields, load().fields)
                assertEquals(1L, repo.activeCount(id))
                assertTrue(CharacterDefinitionResolver(db).resolve(id) is ResolvedPersonaSource.Structured)
                assertEquals("ok", run("activate", load().revision, 0))
                assertTrue(CharacterDefinitionResolver(db).resolve(id) is ResolvedPersonaSource.LegacyFallback)
                assertEquals(2, load().versions.size)
                assertEquals("档案员\n性格温柔", operatorPrivatePrompt(driver, id))
                assertEquals("ok", run("activate", load().revision, 2))
            }
            repeat(5) { assertEquals("修订$it", (repo.getActive("editor_$it") as ActiveDefinitionLookup.Valid).profile.values.single().value) }
        } finally { driver.close() }
    }

    @Test
    fun profileImportPreviewsWithoutWritingAndPreservesTheOriginalJson() {
        val driver = openDriver()
        try {
            val db = RhodesDatabase(driver)
            val editor = PersonaEditor(db)
            val repo = CharacterDefinitionRepository(db)
            val json = kotlinx.serialization.json.Json
            val id = "import_target"
            seedOperator(driver, id, "原始人设")
            seedOperator(driver, "other", "另一位角色")
            fun run(action: String, revision: String = "", input: String = "") =
                editor.run(id, action, revision, 0, input, 100L)

            val original = json.decodeFromString<PersonaSheet>(run("load"))
            val input = profileJson.trimEnd().dropLast(1) + ",\"future_extension\":true}"
            assertEquals("invalidImport", run("previewImport", original.revision, "# 目录"))
            val preview = json.decodeFromString<PersonaSheet>(run("previewImport", original.revision, input))
            assertEquals("independence", preview.fields.traits.single().id)
            assertTrue(repo.listVersions(id).isEmpty())
            assertEquals("ok", run("saveImport", original.revision, input))
            assertEquals("stale", run("saveImport", original.revision, input))
            assertEquals(input, repo.getActiveRecord(id)?.profileJson)
            assertTrue(repo.listVersions("other").isEmpty())
            assertEquals("原始人设", operatorPrivatePrompt(driver, id))
            val imported = json.decodeFromString<PersonaSheet>(run("load"))
            assertEquals("ok", run("activate", imported.revision))
            assertNull(repo.getActiveRecord(id))
            assertEquals(input, repo.getVersion(id, 1)?.profileJson)
        } finally { driver.close() }
    }

    @Test
    fun freshSchemaIsVersion36WithCharacterDefinitionsTableAndIndexes() {
        val driver = openDriver()
        try {
            assertEquals(39L, RhodesDatabase.Schema.version, "38 个迁移文件 + 1 = schema 39（M2-A 35.sqm；M2-B 36/37.sqm；M2-D 38.sqm）")
            assertEquals(39L, queryLong(driver, "PRAGMA user_version"))
            val tables = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            assertTrue("character_definitions" in tables, "fresh schema 缺少 character_definitions")
            val indexes = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='index'").toSet()
            assertTrue("character_definitions_one_active" in indexes, "缺少部分唯一索引 one_active")
            assertTrue("character_definitions_character" in indexes, "缺少索引 character_definitions_character")
            // M2-A 建立 character_definitions；M2-B 追加 3 张运行时表（见 CharacterStateSqlTest）；
            // M2-D 追加 behavior_decisions（38.sqm）
            for (t in listOf("character_state", "character_state_events", "character_session_state", "behavior_decisions")) {
                assertTrue(t in tables, "M2-D 后 fresh schema 应含 $t")
            }
        } finally {
            driver.close()
        }
    }

    @Test
    fun invalidInputsAreRejectedWithoutWritingAnything() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_a", "原文")
            val repo = CharacterDefinitionRepository(RhodesDatabase(driver))
            val now = 1_000L

            val badJson: CharacterDefinitionRepository.CreateResult = repo.createVersion("op_a", "{oops", nowMs = now)
            assertEquals(DefinitionErrorCode.JSON_SYNTAX, (badJson as CharacterDefinitionRepository.CreateResult.InvalidProfile).error.code)
            val badSchema: CharacterDefinitionRepository.CreateResult = repo.createVersion("op_a", """{"schema_version":7}""", nowMs = now)
            assertEquals(DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION, (badSchema as CharacterDefinitionRepository.CreateResult.InvalidProfile).error.code)
            val badSemantic: CharacterDefinitionRepository.CreateResult = repo.createVersion("op_a", """{"schema_version":1,"core_traits":[{"id":"x","level":2.0}]}""", nowMs = now)
            assertEquals(DefinitionErrorCode.TRAIT_LEVEL_OUT_OF_RANGE, (badSemantic as CharacterDefinitionRepository.CreateResult.InvalidProfile).error.code)
            assertEquals(CharacterDefinitionRepository.CreateResult.CharacterNotFound, repo.createVersion("op_missing", profileJson, nowMs = now))
            assertEquals(CharacterDefinitionRepository.CreateResult.UnknownSource, repo.createVersion("op_a", profileJson, source = "hacker", nowMs = now))
            assertTrue(repo.listVersions("op_a").isEmpty(), "被拒绝的创建不得写入任何行")
            assertEquals(0L, queryLong(driver, "SELECT COUNT(*) FROM character_definitions"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun versionsAccumulateOldOnesRemainAndActivateIsAtomic() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_a", "原文")
            val repo = CharacterDefinitionRepository(RhodesDatabase(driver))

            val c1 = repo.createVersion("op_a", profileJson, source = "manual", privatePromptHash = "h1", nowMs = 100L, activate = true)
            val r1 = (c1 as CharacterDefinitionRepository.CreateResult.Created).record
            assertEquals(1L, r1.version)
            assertTrue(r1.isActive)
            assertEquals(1L, repo.activeCount("op_a"))

            val c2 = repo.createVersion("op_a", profileJsonV2, nowMs = 200L, activate = false)
            val r2 = (c2 as CharacterDefinitionRepository.CreateResult.Created).record
            assertEquals(2L, r2.version, "版本号 = max+1 递增")
            assertFalse(r2.isActive)
            assertEquals(listOf(2L, 1L), repo.listVersions("op_a").map { it.version }, "listVersions 倒序")
            assertEquals(1L, repo.currentActiveVersion("op_a"), "创建新版本不改变旧 active")

            // 旧版本只读保留，内容不被新版本覆盖
            val old = repo.getVersion("op_a", 1L)
            assertNotNull(old)
            assertEquals(profileJson, old.profileJson)
            assertEquals("h1", old.privatePromptHash)

            // 切换 active：原子完成，旧 active 置 0、新 active 置 1
            val act = repo.activate("op_a", 2L, nowMs = 300L)
            assertTrue(act is CharacterDefinitionRepository.ActivateResult.Activated)
            assertEquals(2L, repo.currentActiveVersion("op_a"))
            assertEquals(1L, repo.activeCount("op_a"))
            assertEquals(false, repo.getVersion("op_a", 1L)!!.isActive)
            assertEquals(300L, repo.getVersion("op_a", 2L)!!.updatedAt)

            // 已是 active → no-op（不写库）
            assertEquals(CharacterDefinitionRepository.ActivateResult.AlreadyActive, repo.activate("op_a", 2L, nowMs = 400L))
            assertEquals(300L, repo.getVersion("op_a", 2L)!!.updatedAt, "AlreadyActive 不应更新 updated_at")
            // 不存在的版本
            assertEquals(CharacterDefinitionRepository.ActivateResult.NotFound, repo.activate("op_a", 99L, nowMs = 500L))
            assertEquals(2L, repo.currentActiveVersion("op_a"), "失败的 activate 不得改变当前 active")
            // 切回 v1
            assertTrue(repo.activate("op_a", 1L, nowMs = 600L) is CharacterDefinitionRepository.ActivateResult.Activated)
            assertEquals(1L, repo.currentActiveVersion("op_a"))
            assertEquals(1L, repo.activeCount("op_a"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun failedCreateDoesNotDisturbActiveAndRepeatedCreateNeverOverwrites() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_a", "原文")
            val repo = CharacterDefinitionRepository(RhodesDatabase(driver))
            repo.createVersion("op_a", profileJson, nowMs = 100L, activate = true)

            // 无效创建失败 → active 仍是 v1 且内容不变
            val bad = repo.createVersion("op_a", """{"schema_version":1,"values":[{"value":"x","priority":0}]}""", nowMs = 150L, activate = true)
            assertTrue(bad is CharacterDefinitionRepository.CreateResult.InvalidProfile)
            assertEquals(1L, repo.currentActiveVersion("op_a"))
            assertEquals(1, repo.listVersions("op_a").size)
            assertEquals(profileJson, repo.getActiveRecord("op_a")!!.profileJson)

            // 重复发布同一 profile → 新版本（不覆盖旧版本）
            val again = repo.createVersion("op_a", profileJson, nowMs = 200L, activate = false)
            assertEquals(2L, (again as CharacterDefinitionRepository.CreateResult.Created).record.version)
            assertEquals(profileJson, repo.getVersion("op_a", 1L)!!.profileJson, "v1 内容必须保持不变")
            assertEquals(100L, repo.getVersion("op_a", 1L)!!.createdAt)
            assertEquals(profileJson, repo.getVersion("op_a", 2L)!!.profileJson)
        } finally {
            driver.close()
        }
    }

    @Test
    fun dbPartialUniqueIndexRejectsSecondActiveForSameCharacter() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_a", "原文")
            val insert = "INSERT INTO character_definitions(character_id, version, schema_version, profile_json, source, is_active, created_at, updated_at) VALUES (?, ?, 1, ?, 'manual', 1, 0, 0)"
            exec(driver, insert, listOf("op_a", 1L, profileJson))
            try {
                exec(driver, insert, listOf("op_a", 2L, profileJson))
                fail("部分唯一索引应拒绝同角色第二个 active")
            } catch (t: Throwable) {
                // 预期：UNIQUE constraint failed: character_definitions.character_id
            }
            assertEquals(1L, queryLong(driver, "SELECT COUNT(*) FROM character_definitions WHERE character_id='op_a' AND is_active=1"))
            // 不同角色可以各有 active
            seedOperator(driver, "op_b", "乙原文")
            exec(driver, insert, listOf("op_b", 1L, profileJson))
            assertEquals(2L, queryLong(driver, "SELECT COUNT(*) FROM character_definitions WHERE is_active=1"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun resolverUsesLegacyUntilValidActiveThenFallsBackOnCorruption() {
        val driver = openDriver()
        try {
            val legacy = "  我是原文  \n保留换行与首尾空格  "
            seedOperator(driver, "op_a", legacy)
            val db = RhodesDatabase(driver)
            val repo = CharacterDefinitionRepository(db)
            val resolver = CharacterDefinitionResolver(db)

            // 1) 无 active → 回退原文（Legacy 行为）
            val r0 = resolver.resolve("op_a")
            assertTrue(r0 is ResolvedPersonaSource.LegacyFallback)
            assertEquals("no_active_definition", (r0 as ResolvedPersonaSource.LegacyFallback).reason)
            assertEquals(legacy, r0.privatePrompt)
            assertFalse(repo.hasValidActiveDefinition("op_a"))

            // 2) 发布有效 active → Structured，原文仍在
            val draft = CharacterDefinitionDraftExtractor.extractDraft(legacy)
            assertEquals("我是原文", draft.profile.identity.role)
            val created = repo.createVersion(
                characterId = "op_a",
                profileJson = CharacterDefinitionDraftExtractor.encodeDraft(draft),
                source = CharacterDefinitionSource.EXTRACTED,
                privatePromptHash = CharacterDefinitionRepository.hashPrompt(legacy),
                nowMs = 1000L,
                activate = false,
            )
            assertTrue(created is CharacterDefinitionRepository.CreateResult.Created)
            assertTrue(resolver.resolve("op_a") is ResolvedPersonaSource.LegacyFallback, "草稿未激活前仍回退原文")
            assertTrue(repo.activate("op_a", created.record.version, nowMs = 1100L) is CharacterDefinitionRepository.ActivateResult.Activated)
            val r1 = resolver.resolve("op_a")
            assertTrue(r1 is ResolvedPersonaSource.Structured)
            assertEquals("我是原文", r1.profile.identity.role)
            assertEquals(legacy, r1.legacyPrivatePrompt)
            assertTrue(repo.hasValidActiveDefinition("op_a"))
            assertEquals(legacy, operatorPrivatePrompt(driver, "op_a"), "结构化激活不得改动 privatePrompt 原文")

            // 3) active 记录 JSON 损坏 → 整体回退原文并给出可诊断原因（不把无效数据当人格）
            exec(driver, "UPDATE character_definitions SET profile_json = '{bad-json' WHERE character_id='op_a' AND is_active=1")
            val r2 = resolver.resolve("op_a")
            assertTrue(r2 is ResolvedPersonaSource.LegacyFallback)
            assertEquals("invalid_active_definition:JSON_SYNTAX", (r2 as ResolvedPersonaSource.LegacyFallback).reason)
            assertEquals(legacy, r2.privatePrompt)
            assertTrue(repo.getActive("op_a") is ActiveDefinitionLookup.Invalid)
            assertFalse(repo.hasValidActiveDefinition("op_a"))

            // 4) 未知 schema_version → 回退原文
            exec(driver, "UPDATE character_definitions SET profile_json = '{\"schema_version\":9}' WHERE character_id='op_a' AND is_active=1")
            val r3 = resolver.resolve("op_a")
            assertEquals(
                "invalid_active_definition:UNSUPPORTED_SCHEMA_VERSION",
                (r3 as ResolvedPersonaSource.LegacyFallback).reason,
            )

            // 5) 恢复有效 JSON → 再次 Structured；原文始终未被动过
            exec(driver, "UPDATE character_definitions SET profile_json = ? WHERE character_id='op_a' AND is_active=1", listOf(profileJson))
            assertTrue(resolver.resolve("op_a") is ResolvedPersonaSource.Structured)
            assertEquals(legacy, operatorPrivatePrompt(driver, "op_a"))
            // groupPrompt 也不受影响
            assertEquals("群聊原文", queryStrings(driver, "SELECT groupPrompt FROM operators WHERE id='op_a'").first())
        } finally {
            driver.close()
        }
    }

    @Test
    fun activateFromNoActiveStateWorksAndEndsWithExactlyOneActive() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_a", "原文")
            val repo = CharacterDefinitionRepository(RhodesDatabase(driver))
            val v1 = (repo.createVersion("op_a", profileJson, nowMs = 10L, activate = false) as CharacterDefinitionRepository.CreateResult.Created).record
            assertEquals(0L, repo.activeCount("op_a"))
            val act = repo.activate("op_a", v1.version, nowMs = 20L)
            assertTrue(act is CharacterDefinitionRepository.ActivateResult.Activated)
            assertEquals(1L, repo.activeCount("op_a"))
            assertEquals(1L, repo.currentActiveVersion("op_a"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun migrate35To36CreatesTableAndKeepsExistingOperatorData() {
        val name = newName()
        val legacy = "旧版本原文\n第二行  "
        // 1) 造一个「v35 库」：fresh v36 schema 后删掉新表/new indexes，并把 user_version 退回 35
        val d1 = openDriver(name)
        try {
            seedOperator(d1, "op_old", legacy, groupPrompt = "旧群聊原文")
            exec(d1, "DROP TABLE character_definitions")
            exec(d1, "PRAGMA user_version = 35")
            assertEquals(35L, queryLong(d1, "PRAGMA user_version"))
        } finally {
            d1.close()
        }
        // 2) 用当前驱动重开 → SQLDelight 检测版本 35 < 36 → 执行 35.sqm 迁移
        val d2 = openDriver(name)
        try {
            assertEquals(39L, queryLong(d2, "PRAGMA user_version"), "升级后 user_version 应为 39")
            val tables = queryStrings(d2, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            assertTrue("character_definitions" in tables, "迁移后应存在 character_definitions")
            val indexes = queryStrings(d2, "SELECT name FROM sqlite_master WHERE type='index'").toSet()
            assertTrue("character_definitions_one_active" in indexes)
            assertTrue("character_definitions_character" in indexes)
            assertEquals(listOf("operators"), queryStrings(d2, "SELECT name FROM sqlite_master WHERE type='table' AND name='operators'"))
            // 已有角色数据完整保留（含精确空白/换行）
            assertEquals(legacy, operatorPrivatePrompt(d2, "op_old"), "迁移不得修改 privatePrompt 字节")
            assertEquals("旧群聊原文", queryStrings(d2, "SELECT groupPrompt FROM operators WHERE id='op_old'").first())
            assertEquals(1L, queryLong(d2, "SELECT COUNT(*) FROM operators"))
            // 迁移后的库可正常使用新仓库
            val repo = CharacterDefinitionRepository(RhodesDatabase(d2))
            val created = repo.createVersion("op_old", profileJson, nowMs = 55L, activate = true)
            assertTrue(created is CharacterDefinitionRepository.CreateResult.Created)
            assertEquals(legacy, operatorPrivatePrompt(d2, "op_old"))
        } finally {
            d2.close()
        }
    }

    // ===================== M2-A-Review-02 增补 =====================

    @Test
    fun createVersionAutoFillsSourceHashesFromOriginalPrompts() {
        val driver = openDriver()
        try {
            val privatePrompt = "  带首尾空格和换行的原文\n第二行  \n"
            val groupPrompt = "\n群聊原文有前导换行\t尾随制表符  "
            seedOperator(driver, "op_h", privatePrompt, groupPrompt = groupPrompt)
            val repo = CharacterDefinitionRepository(RhodesDatabase(driver))

            // 1) 不传 hash → 自动生成两枚 hash，各自对应原始 Prompt（UTF-8 原始字节，不 trim）
            val r1 = (repo.createVersion("op_h", profileJson, nowMs = 10L) as CharacterDefinitionRepository.CreateResult.Created).record
            assertEquals(CharacterDefinitionRepository.hashPrompt(privatePrompt), r1.privatePromptHash)
            assertEquals(CharacterDefinitionRepository.hashPrompt(groupPrompt), r1.groupPromptHash)
            assertEquals(16, r1.privatePromptHash.length)
            assertTrue(r1.privatePromptHash.isNotBlank() && r1.groupPromptHash.isNotBlank(), "未传 hash 不得写入空字符串")
            assertTrue(r1.privatePromptHash != r1.groupPromptHash, "两枚 hash 必须独立，不共用")
            // 原文首尾空格/换行参与计算：与 trim 后的 hash 不同
            assertTrue(r1.privatePromptHash != CharacterDefinitionRepository.hashPrompt(privatePrompt.trim()))
            assertTrue(r1.groupPromptHash != CharacterDefinitionRepository.hashPrompt(groupPrompt.trim()))

            // 2) privatePrompt 变化 → private hash 变、group hash 不变
            val changedPrivate = privatePrompt + "\n新增一行"
            exec(driver, "UPDATE operators SET privatePrompt = ? WHERE id = 'op_h'", listOf(changedPrivate))
            val r2 = (repo.createVersion("op_h", profileJson, nowMs = 20L) as CharacterDefinitionRepository.CreateResult.Created).record
            assertEquals(CharacterDefinitionRepository.hashPrompt(changedPrivate), r2.privatePromptHash)
            assertTrue(r2.privatePromptHash != r1.privatePromptHash)
            assertEquals(r1.groupPromptHash, r2.groupPromptHash)

            // 3) groupPrompt 变化 → group hash 变、private hash 不变
            val changedGroup = groupPrompt + "追加"
            exec(driver, "UPDATE operators SET groupPrompt = ? WHERE id = 'op_h'", listOf(changedGroup))
            val r3 = (repo.createVersion("op_h", profileJson, nowMs = 30L) as CharacterDefinitionRepository.CreateResult.Created).record
            assertEquals(r2.privatePromptHash, r3.privatePromptHash, "groupPrompt 变化不应影响 private hash（此时 private 已是 changedPrivate）")
            assertEquals(CharacterDefinitionRepository.hashPrompt(changedGroup), r3.groupPromptHash)
            assertTrue(r3.groupPromptHash != r1.groupPromptHash)

            // 4) 显式覆盖值优先；空字符串/空白视为未传 → 自动计算（不可绕过）
            val r4 = (repo.createVersion("op_h", profileJson, privatePromptHash = "explicit-hash", groupPromptHash = "", nowMs = 40L)
                as CharacterDefinitionRepository.CreateResult.Created).record
            assertEquals("explicit-hash", r4.privatePromptHash)
            assertEquals(CharacterDefinitionRepository.hashPrompt(changedGroup), r4.groupPromptHash, "空白 groupPromptHash 应自动计算")
            // 旧版本数据保持不变
            assertEquals(r1.privatePromptHash, repo.getVersion("op_h", 1L)!!.privatePromptHash)
            assertEquals(r1.groupPromptHash, repo.getVersion("op_h", 1L)!!.groupPromptHash)
            assertEquals(4, repo.listVersions("op_h").size)
        } finally {
            driver.close()
        }
    }

    @Test
    fun schemaVersionColumnMismatchIsInvalidAndFallsBackToLegacy() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_s", "原文S")
            val db = RhodesDatabase(driver)
            val repo = CharacterDefinitionRepository(db)
            val resolver = CharacterDefinitionResolver(db)
            repo.createVersion("op_s", profileJson, nowMs = 10L, activate = true)
            assertTrue(repo.getActive("op_s") is ActiveDefinitionLookup.Valid, "列与 JSON 一致时应 Valid")

            // A) JSON schema_version=1，但数据库列 schema_version=2 → Invalid（列不一致，可诊断）
            exec(driver, "UPDATE character_definitions SET schema_version = 2 WHERE character_id = 'op_s' AND is_active = 1")
            val a = repo.getActive("op_s")
            assertTrue(a is ActiveDefinitionLookup.Invalid, "列不一致不得当 Valid")
            assertEquals(DefinitionErrorCode.SCHEMA_VERSION_COLUMN_MISMATCH, a.error.code)
            assertFalse(repo.hasValidActiveDefinition("op_s"))
            val ra = resolver.resolve("op_s")
            assertTrue(ra is ResolvedPersonaSource.LegacyFallback)
            assertEquals("invalid_active_definition:SCHEMA_VERSION_COLUMN_MISMATCH", (ra as ResolvedPersonaSource.LegacyFallback).reason)
            assertEquals("原文S", ra.privatePrompt)
            // 不自动改写数据库记录
            assertEquals(2L, repo.getActiveRecord("op_s")!!.schemaVersion)

            // B) JSON schema_version=2，数据库列 schema_version=1 → Invalid（UNSUPPORTED_SCHEMA_VERSION）
            exec(
                driver,
                "UPDATE character_definitions SET schema_version = 1, profile_json = ? WHERE character_id = 'op_s' AND is_active = 1",
                listOf("""{"schema_version":2,"identity":{"role":"x"}}"""),
            )
            val b = repo.getActive("op_s")
            assertTrue(b is ActiveDefinitionLookup.Invalid)
            assertEquals(DefinitionErrorCode.UNSUPPORTED_SCHEMA_VERSION, b.error.code)
            val rb = resolver.resolve("op_s")
            assertEquals("invalid_active_definition:UNSUPPORTED_SCHEMA_VERSION", (rb as ResolvedPersonaSource.LegacyFallback).reason)
            assertEquals("原文S", rb.privatePrompt)

            // C) 恢复一致 → Valid；Resolver Structured
            exec(driver, "UPDATE character_definitions SET schema_version = 1, profile_json = ? WHERE character_id = 'op_s' AND is_active = 1", listOf(profileJson))
            assertTrue(repo.getActive("op_s") is ActiveDefinitionLookup.Valid)
            assertTrue(resolver.resolve("op_s") is ResolvedPersonaSource.Structured)
        } finally {
            driver.close()
        }
    }

    @Test
    fun versionConflictIsIdentifiableRetryBoundedAndRecoversAfterCauseRemoved() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_c", "原文C")
            val repo = CharacterDefinitionRepository(RhodesDatabase(driver))
            repo.createVersion("op_c", profileJson, nowMs = 10L) // v1
            repo.createVersion("op_c", profileJson, nowMs = 20L) // v2
            // 模拟并发占用：v3 的插入被数据库忽略（可识别的条件 INSERT 冲突：受影响行数 0）
            exec(driver, "CREATE TRIGGER block_v3 BEFORE INSERT ON character_definitions WHEN NEW.version = 3 BEGIN SELECT RAISE(IGNORE); END")
            val conflict: CharacterDefinitionRepository.CreateResult = repo.createVersion("op_c", profileJson, nowMs = 30L, activate = true)
            assertEquals(CharacterDefinitionRepository.CreateResult.VersionConflict, conflict, "条件 INSERT 冲突重试耗尽 → VersionConflict")
            assertEquals(2, repo.listVersions("op_c").size, "冲突不得写入任何新版本")
            assertEquals(0L, repo.activeCount("op_c"), "冲突且 activate=true 时不得留下 active")
            // 冲突原因移除后可正常创建（重试路径重新计算版本号）
            exec(driver, "DROP TRIGGER block_v3")
            val ok = repo.createVersion("op_c", profileJson, nowMs = 40L, activate = true)
            val rec = (ok as CharacterDefinitionRepository.CreateResult.Created).record
            assertEquals(3L, rec.version)
            assertTrue(rec.isActive)
            assertEquals(1L, repo.activeCount("op_c"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun activateConflictReturnsConflictAndPreservesOldActive() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_d", "原文D")
            val repo = CharacterDefinitionRepository(RhodesDatabase(driver))
            repo.createVersion("op_d", profileJson, nowMs = 10L, activate = true) // v1 active
            repo.createVersion("op_d", profileJsonV2, nowMs = 20L) // v2
            exec(driver, "CREATE TRIGGER block_act2 BEFORE UPDATE OF is_active ON character_definitions WHEN NEW.version = 2 AND NEW.is_active = 1 BEGIN SELECT RAISE(IGNORE); END")
            val res: CharacterDefinitionRepository.ActivateResult = repo.activate("op_d", 2L, nowMs = 30L)
            assertEquals(CharacterDefinitionRepository.ActivateResult.Conflict, res, "条件 UPDATE 0 行重试耗尽 → Conflict")
            assertEquals(1L, repo.activeCount("op_d"))
            assertEquals(1L, repo.currentActiveVersion("op_d"), "冲突后旧 active 必须保持不变")
            assertEquals(false, repo.getVersion("op_d", 2L)!!.isActive)
            exec(driver, "DROP TRIGGER block_act2")
            assertTrue(repo.activate("op_d", 2L, nowMs = 40L) is CharacterDefinitionRepository.ActivateResult.Activated)
            assertEquals(2L, repo.currentActiveVersion("op_d"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun nonConflictDatabaseErrorsBecomeDatabaseErrorNotConflict() {
        val driver = openDriver()
        try {
            seedOperator(driver, "op_e", "原文E")
            val repo = CharacterDefinitionRepository(RhodesDatabase(driver))
            repo.createVersion("op_e", profileJson, nowMs = 10L, activate = true) // v1 active
            // 制造真实 SQLite 错误（缺表）：不得被伪装成 VersionConflict / Conflict
            exec(driver, "DROP TABLE character_definitions")
            val cr: CharacterDefinitionRepository.CreateResult = repo.createVersion("op_e", profileJson, nowMs = 20L)
            assertTrue(cr is CharacterDefinitionRepository.CreateResult.DatabaseError, "真实 DB 错误应返回 DatabaseError，而不是 VersionConflict，实际: $cr")
            assertTrue((cr as CharacterDefinitionRepository.CreateResult.DatabaseError).cause.message != null, "原始异常信息应保留")
            val ar: CharacterDefinitionRepository.ActivateResult = repo.activate("op_e", 1L, nowMs = 30L)
            assertTrue(ar is CharacterDefinitionRepository.ActivateResult.DatabaseError, "activate 真实 DB 错误应返回 DatabaseError，实际: $ar")
        } finally {
            driver.close()
        }
    }

    @Test
    fun migrationPreservesOtherSqliteMasterObjects() {
        val name = newName()
        val legacy = "旧版本文本A\n保留换行  "
        var beforeObjects: Set<String>
        val d1 = openDriver(name)
        try {
            seedOperator(d1, "op_m", legacy)
            exec(d1, "DROP TABLE character_definitions")
            exec(d1, "PRAGMA user_version = 35")
            beforeObjects = queryStrings(d1, "SELECT type || '|' || name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'").toSet()
            assertFalse("table|character_definitions" in beforeObjects, "构造的 v35 库不应含新表")
        } finally {
            d1.close()
        }
        val d2 = openDriver(name)
        try {
            assertEquals(39L, queryLong(d2, "PRAGMA user_version"))
            val afterObjects = queryStrings(d2, "SELECT type || '|' || name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'").toSet()
            // 本用例的 v35 形态只删了 character_definitions（M2-B-01 的 3 表仍在），
            // 所以重开迁移时只有 35.sqm 真正新增对象：character_definitions + 两个索引
            // （36.sqm / 37.sqm 的迁移覆盖见 CharacterStateSqlTest）
            val expectedNew = setOf(
                "table|character_definitions",
                "index|character_definitions_one_active",
                "index|character_definitions_character",
            )
            assertEquals(expectedNew, afterObjects - beforeObjects, "迁移新增对象应恰好为 character_definitions + 两个索引")
            assertEquals(beforeObjects, afterObjects - expectedNew, "其余原有表/索引/对象必须保持不变")
        } finally {
            d2.close()
        }
    }

    @Test
    fun reopenAfterMigrationIsIdempotent() {
        val name = newName()
        val legacy = "迁移幂等原文  "
        val d1 = openDriver(name)
        try {
            seedOperator(d1, "op_r", legacy, groupPrompt = "群聊幂等原文")
            exec(d1, "DROP TABLE character_definitions")
            exec(d1, "PRAGMA user_version = 35")
        } finally {
            d1.close()
        }
        var definitionProfile = ""
        var definitionHash = ""
        val d2 = openDriver(name)
        try {
            assertEquals(39L, queryLong(d2, "PRAGMA user_version"), "第一次迁移后应为 39")
            val repo = CharacterDefinitionRepository(RhodesDatabase(d2))
            val rec = (repo.createVersion("op_r", profileJson, nowMs = 100L, activate = true) as CharacterDefinitionRepository.CreateResult.Created).record
            definitionProfile = rec.profileJson
            definitionHash = rec.privatePromptHash
        } finally {
            d2.close()
        }
        // 再次打开：不得重复迁移、不得丢数据
        val d3 = openDriver(name)
        try {
            assertEquals(39L, queryLong(d3, "PRAGMA user_version"), "重开仍为 39")
            val tables = queryStrings(d3, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            assertTrue("character_definitions" in tables && "operators" in tables)
            val indexes = queryStrings(d3, "SELECT name FROM sqlite_master WHERE type='index'").toSet()
            assertTrue("character_definitions_one_active" in indexes && "character_definitions_character" in indexes)
            assertEquals(legacy, operatorPrivatePrompt(d3, "op_r"))
            assertEquals("群聊幂等原文", queryStrings(d3, "SELECT groupPrompt FROM operators WHERE id='op_r'").first())
            val repo = CharacterDefinitionRepository(RhodesDatabase(d3))
            assertEquals(1, repo.listVersions("op_r").size)
            assertEquals(definitionProfile, repo.getVersion("op_r", 1L)!!.profileJson)
            assertEquals(definitionHash, repo.getVersion("op_r", 1L)!!.privatePromptHash)
            assertEquals(1L, repo.currentActiveVersion("op_r"))
            assertEquals(1L, queryLong(d3, "SELECT COUNT(*) FROM operators"))
        } finally {
            d3.close()
        }
    }
}
