package com.rhodes.privatechat.shared.domain.chat.group

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 0.4.3「既有群聊提示词零漂移」快照门禁（跨版本逐字节比对）。
 *
 * 基线来源：**0.4.2 交付提交 `0ad7028` 的原始代码**（未含临时群聊）在同一 harness/固定时钟下
 * 组装 `group_` 线上与导演两种模式的完整 `apiMessages` 全文，分别算出 FNV-1a 64 位哈希：
 *
 * | 模式 | 哈希 | 长度 |
 * |---|---|---|
 * | online   | 2892080928893709632  | 5981  |
 * | director | -5758770970547777004 | 11125 |
 *
 * 0.4.3 的临时群聊只在 `sessionId.startsWith("tmpgroup_")` 分支追加内容，因此这两个哈希必须**一字不差**。
 * 任何对既有群聊模板 / 行为模块 / 排序 / 字体排版的非预期改动都会在这里红。
 */
class GroupPromptSnapshotTest {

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
    fun regularGroupOnlinePromptMatchesPre043SnapshotByteForByte() = runBlocking {
        val text = snapshot("online")
        assertEquals(5981, text.length, "既有 group_ 线上提示词长度漂移（0.4.2 基线 5981）")
        assertEquals(
            2892080928893709632L,
            fnv1a(text),
            "既有 group_ 线上提示词发生字节漂移（0.4.2 基线哈希 2892080928893709632）",
        )
    }

    @Test
    fun regularGroupDirectorPromptMatchesPre043SnapshotByteForByte() = runBlocking {
        val text = snapshot("director")
        assertEquals(11125, text.length, "既有 group_ 导演提示词长度漂移（0.4.2 基线 11125）")
        assertEquals(
            -5758770970547777004L,
            fnv1a(text),
            "既有 group_ 导演提示词发生字节漂移（0.4.2 基线哈希 -5758770970547777004）",
        )
    }
}