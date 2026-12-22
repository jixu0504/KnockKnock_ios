package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.backup.operatorcard.PublicPersonaCard
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.*
import kotlin.test.*

class PublicCard071Test {
    @Test fun offlineEditorFixture() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"web-card",onConfiguration={it.copy(inMemory=true)})
        try {
            val cards = PublicPersonaCard(RhodesDatabase(driver))
            val preview = cards.preview("""{
    "format": "knockknock.persona",
    "version": 1,
    "name": "弦音",
    "title": "旧物医生",
    "profile": {
        "schema_version": 1,
        "identity": {
            "role": "六分街的修理师",
            "background": [
                "打烊后喜欢收集城市里的声音"
            ],
            "affiliation": [
                "六分街"
            ]
        },
        "core_traits": [
            {
                "id": "warmth",
                "level": 0.75,
                "note": "温暖"
            },
            {
                "id": "curiosity",
                "level": 0.75,
                "note": "好奇"
            }
        ],
        "values": [
            {
                "value": "承诺",
                "priority": 1,
                "note": ""
            },
            {
                "value": "独立判断",
                "priority": 2,
                "note": ""
            }
        ],
        "social_traits": [],
        "behavioral_patterns": [
            {
                "situation": "分歧",
                "tendency": "先听完再解释"
            }
        ],
        "canon_constraints": [
            "没有读心能力"
        ],
        "extra_dimensions": []
    }
}""")
            val id = cards.importNew(preview,10)
            assertEquals(preview,cards.exportPreview(id))
        } finally { driver.close() }
    }

    @Test fun publicExchange() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"card-test",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val ops = db.operatorsQueries
            val defs = CharacterDefinitionRepository(db)
            ops.insertPublicOperator("secret-id","测试角色","画师","secret-original")
            val p = CharacterDefinitionProfile(identity = IdentitySection(role = "画师"),
                coreTraits = listOf(TraitSpec("curiosity",0.8)), speechProfileRef = "secret-voice",
                unstructuredNotes = listOf("secret-notes"))
            defs.createVersion("secret-id", CharacterDefinitionCodec.encode(p), nowMs=10, activate=true)
            val cards = PublicPersonaCard(db)
            val raw = cards.exportPreview("secret-id")
            assertFalse(raw.contains("secret"))
            assertEquals(raw,cards.preview(raw))
            for (bad in listOf("x".repeat(98305),raw.replace("persona","future"),
                raw.replace("0.8","9.0"),raw.replaceFirst("{","{\"memory\":1,"))) {
                assertFails { cards.preview(bad) }
            }
            assertFails { cards.importNew(raw+" ",20) }
            assertEquals(1L,ops.getCount().executeAsOne())
            val id = cards.importNew(raw,30)
            assertNotEquals("secret-id",id)
            assertEquals(2L,ops.getCount().executeAsOne())
            assertEquals(raw,cards.exportPreview(id))
            assertEquals("secret-original",ops.getOperator("secret-id").executeAsOne().description)
            assertEquals("",ops.getOperator(id).executeAsOne().privatePrompt)
        } finally { driver.close() }
    }
    @Test fun versionAndSchemaFailClosedBeforeImport() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"card-validation",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val cards = PublicPersonaCard(db)
            val fixture = """{"format":"knockknock.persona","version":1,"name":"合成角色","title":"","profile":{"schema_version":1,"identity":{"role":"修理师"}}}"""
            assertContains(cards.preview(fixture),"修理师")
            for (invalid in listOf(
                fixture.replace("\"version\":1","\"version\":2"),
                fixture.replace("\"schema_version\":1","\"schema_version\":2"),
                fixture.replace("\"identity\":{","\"identity\":{\"private_memory\":\"不应导入\","),
                fixture.dropLast(1),
            )) {
                assertFails { cards.preview(invalid) }
                assertFails { cards.importNew(invalid,10) }
            }
            assertEquals(0L,db.operatorsQueries.getCount().executeAsOne())
        } finally { driver.close() }
    }

    @Test fun repeatImportCreatesSeparateRolesAndFailedDefinitionRollsBackRole() {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema,"card-rollback",onConfiguration={it.copy(inMemory=true)})
        try {
            val db = RhodesDatabase(driver)
            val cards = PublicPersonaCard(db)
            val fixture = """{"format":"knockknock.persona","version":1,"name":"合成角色","title":"","profile":{"schema_version":1,"identity":{"role":"修理师"}}}"""
            val preview = cards.preview(fixture)
            val first = cards.importNew(preview,10)
            driver.execute(null,"CREATE TRIGGER reject_card_profile BEFORE INSERT ON character_definitions BEGIN SELECT RAISE(ABORT, 'synthetic insertion failure'); END",0)
            assertFails { cards.importNew(preview,20) }
            assertEquals(1L,db.operatorsQueries.getCount().executeAsOne())
            assertEquals(preview,cards.exportPreview(first))
            driver.execute(null,"DROP TRIGGER reject_card_profile",0)
            val second = cards.importNew(preview,30)
            assertNotEquals(first,second)
            assertEquals(2L,db.operatorsQueries.getCount().executeAsOne())
            assertEquals(preview,cards.exportPreview(first))
            assertEquals(preview,cards.exportPreview(second))
        } finally { driver.close() }
    }

}
