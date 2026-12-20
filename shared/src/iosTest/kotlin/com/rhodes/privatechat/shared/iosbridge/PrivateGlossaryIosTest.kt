package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.chat.PromptBuildRequest
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PrivateGlossaryIosTest {
    @Test fun bundleAndProductionWiring() = runBlocking {
        val index = assertNotNull(partnerGlossary)
        assertEquals(95, index.entries.size)
        val aliases = index.entries.flatMap { entry -> entry.aliases.map { it to entry.id } }
        assertEquals(317, aliases.size)
        for (prior in listOf("", "之前说的蝴蝶吻是什么意思？")) {
            val hits = aliases.count { (term, id) ->
                index.recall(term + "是什么意思？", prior).firstOrNull()?.id == id
            }
            assertTrue(hits * 100 >= aliases.size * 95)
            assertTrue(index.entries.all { index.recall(it.name + "是什么意思？", prior).firstOrNull()?.id == it.id })
        }
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "glossary_test_${kotlin.random.Random.nextLong()}.db")
        try {
            RhodesDatabase.Schema.create(driver)
            val wrapper = DatabaseWrapper().also { it.injectForTest(RhodesDatabase(driver)) }
            val settings = SettingsRepository(PromptTestSettings())
            val repo = ChatRepository(wrapper, settings)
            val bridge = KnowledgeBaseBridge(repo, wrapper, settings, this, this)
            val assembler = PrivatePromptWiring(repo, wrapper, settings).promptAssembler
            val marker = index.entries.single { it.id == "K12" }.description
            for (id in listOf("testA", "testB")) repo.operators.insertOperator(Operator(id, id))
            suspend fun copies(id: String, text: String = "睫毛吻是什么意思？"): Int {
                val session = repo.getOrCreateSession(id, id)
                val messages = assembler.build(PromptBuildRequest(
                    session, text, mode = "online", glossaryUserText = text
                ))
                return messages.sumOf { it.content.split(marker).size - 1 }
            }
            assertEquals(95, bridge.partnerTermCount())
            val rows = bridge.partnerTerms()
            assertEquals(index.entries.map { it.id }, rows.map { it.id })
            assertEquals(317, rows.sumOf { it.aliases.size })
            assertTrue(rows.all { it.name.isNotBlank() && it.explanation.isNotBlank() })
            assertEquals(listOf("K12"), bridge.previewPartnerRecall("睫毛吻是什么意思？"))
            assertTrue(bridge.previewPartnerRecall("今天去看蝴蝶").isEmpty())
            assertEquals(0, copies("testA"))
            bridge.setPartnerEnabled("testA", true)
            for (v2 in listOf(true, false)) {
                settings.promptEngineV2Enabled = v2
                assertEquals(1, copies("testA"))
                assertEquals(0, copies("testB"))
                assertEquals(0, copies("testA", "今天看见蝴蝶了"))
            }
            bridge.setPartnerEnabled("testA", false)
            assertEquals(0, copies("testA"))
        } finally {
            driver.close()
        }
    }
}
