package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.backup.operatorcard.PublicPersonaCard
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.*
import kotlin.test.*

class PublicCard071Test {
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
}
