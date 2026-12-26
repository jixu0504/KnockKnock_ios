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
 * 0.7.1 长对话结构专项更新了群聊默认输出协议，允许旁白与台词按场景自由组合，因此本文件的
 * 0.4.2 字节基线已更新为当前有意变更后的长度/哈希。之后的漂移仍视为回归；临时群分流断言另在
 * `TempGroupPromptTest` 中维护。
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
        assertEquals(6183, text.length, "当前 group_ 线上提示词长度发生非预期漂移")
        assertEquals(
            1418066474730260637L,
            fnv1a(text),
            "当前 group_ 线上提示词发生非预期漂移（已更新自由片段结构基线）",
        )
    }

    @Test
    fun regularGroupDirectorPromptMatchesPre043SnapshotByteForByte() = runBlocking {
        val text = snapshot("director")
        kotlin.test.assertTrue("当前为导演群聊" in text)
        kotlin.test.assertFalse("【亲密与成人主题（NSFW）】" in text)
        kotlin.test.assertFalse("直接回应用户这轮的内容；根据情境选择台词" in text)
        assertEquals(10816, text.length, "当前 group_ 导演提示词长度发生非预期漂移")
        assertEquals(
            4477184137215379363L,
            fnv1a(text),
            "当前 group_ 导演提示词发生非预期漂移（已更新自由片段结构基线）",
        )
    }
}
