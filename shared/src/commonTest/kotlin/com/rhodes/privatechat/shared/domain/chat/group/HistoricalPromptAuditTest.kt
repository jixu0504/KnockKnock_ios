package com.rhodes.privatechat.shared.domain.chat.group

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class HistoricalPromptAuditTest {

    private val fixedInstant = kotlinx.datetime.Instant.parse("2026-06-15T09:30:00Z")
    private val fixedClock = object : kotlinx.datetime.Clock {
        override fun now(): kotlinx.datetime.Instant = fixedInstant
    }

    private fun fnv1a(text: String): Long {
        var hash = 0xcbf29ce484222325UL
        for (byte in text.encodeToByteArray()) {
            hash = (hash xor byte.toUByte().toULong()) * 0x100000001b3UL
        }
        return hash.toLong()
    }

    /** 与 0.4.2 基线同构的组装：空历史、默认测试设置、固定提示词时钟。 */
    private suspend fun snapshot(mode: String): String {
        val h = GroupEngineHarness()
        h.seedGroup()
        val assembler = DefaultGroupPromptAssembler(
            store = h.store,
            extras = h.extras,
            contextSource = h.context,
            promptSource = SettingsGroupPromptSource(h.settings, fixedClock),
            settings = h.settings,
            config = h.config,
            clock = h.clock,
        )
        val result = assembler.assemble(
            GroupPromptBuildRequest(
                groupId = GroupEngineHarness.GROUP_ID,
                groupName = "测试群",
                mode = mode,
                isAuto = false,
                autoSpeak = false,
                requestText = "你们在吗？",
                originalUserText = "你们在吗？",
                userMessage = "你们在吗？",
                batchIds = emptySet(),
                retryMessageId = null,
                sourceMessageId = null,
                userMessageAlreadyStored = false,
                turnElapsedMs = { 0L },
            ),
        )
        return result.apiMessages.mapIndexed { index, message ->
            "[$index|${message.role}]\n${message.content}"
        }.joinToString("\n")
    }

    @Test
    fun languageRuleAccountsForEntireLegacyDelta() = runBlocking {
        val addition = "\n\n" + com.rhodes.privatechat.shared.prompt.LanguageModeRule.TEXT
        assertEquals(164, addition.length)
        for ((mode, hash) in listOf("online" to 2892080928893709632L, "director" to -5758770970547777004L)) {
            val actual = snapshot(mode)
            assertEquals(2, actual.split(addition).size)
            assertEquals(hash, fnv1a(actual.replaceFirst(addition, "")), mode)
        }
    }
}
