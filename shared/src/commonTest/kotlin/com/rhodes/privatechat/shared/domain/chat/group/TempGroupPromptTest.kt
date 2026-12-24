package com.rhodes.privatechat.shared.domain.chat.group

import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 0.4.3 R4「临时群聊（相遇场景）」提示词验收。
 *
 * 覆盖四条独立断言线：
 * 1) `TEMP_GROUP_PRIVATE_CONTEXT` 块只对 `tmpgroup_` 会话注入；成员私聊摘要/短期记忆/关系等级/锚点标注齐全；
 * 2) 临时群导演框架：**不再出现**「用户不在场」类硬编码，且包含「在场/不在场由导演指令判定」的三情形；
 * 3) 既有 `group_` 提示词逐字未变（同一 harness 下 system 与改动前一致：无临时群块、无临时群字段、
 *    导演模式仍保留原「导演不在场」文案）；
 * 4) 成员私聊背景绝不泄漏进既有 `group_` 群聊提示词。
 *
 * 本套与 GoldenPromptTest（模板常量逐字节）分工：金样锁模板字面量，本套锁按会话前缀的注入分流。
 */
class TempGroupPromptTest {

    private val tempGroupId = "tmpgroup_11111111-2222-4333-8444-555555555555"

    /** 固定提示词时钟：让「既有 group_ 提示词逐字节不变」可用严格断言（避免 CURRENT_TIME 抖动）。 */
    private val fixedInstant = kotlinx.datetime.Instant.parse("2026-06-15T09:30:00Z")
    private val fixedPromptClock = object : kotlinx.datetime.Clock {
        override fun now(): kotlinx.datetime.Instant = fixedInstant
    }

    private fun tempOperators() = listOf(
        // 临时群提示词只读取显式 userRelation；intimacy 是 UI/关系层数值，不能隐式改变提示词。
        Operator(id = "amiya", name = "阿米娅", intimacy = 60, userRelation = "熟悉"),
        Operator(id = "blaze", name = "煌", intimacy = 0),
    )

    private suspend fun harnessWithPrivateHistory(): GroupEngineHarness {
        val h = GroupEngineHarness(promptClock = fixedPromptClock)
        val ops = tempOperators()
        h.context.operators = ops
        h.extras.operators = ops
        val tempSession = ChatSession(
            id = tempGroupId,
            operatorId = tempGroupId,
            operatorName = "偶遇 · 阿米娅",
            members = "amiya,blaze",
            rules = "雨夜便利店门口，阿米娅和用户同行，煌从巷子里出来",
            mode = "director",
        )
        val amiyaPrivate = ChatSession(
            id = "session_amiya",
            operatorId = "amiya",
            operatorName = "阿米娅",
            members = "",
            rules = "",
            mode = "online",
            lastTime = 2_000L,
        )
        h.store.seedSession(tempSession)
        h.store.seedSession(amiyaPrivate)
        h.extras.sessions = listOf(tempSession, amiyaPrivate)
        h.extras.shortTerm["session_amiya"] = groupMemory(
            "session_amiya",
            "你们约好周末去海边，她答应帮用户瞒着队长。",
            createdAt = 1_000L,
        )
        h.store.seedMessage(
            ChatMessage(
                id = 11L, sessionId = "session_amiya", senderName = "我",
                content = "今晚老地方见，别让队长知道", type = "text",
                timestamp = 1_000L, isMe = true,
            ),
        )
        h.store.seedMessage(
            ChatMessage(
                id = 12L, sessionId = "session_amiya", senderName = "阿米娅",
                content = """{"emotion":"关切","dialogue":"好，我等你。","segments":[{"type":"narration","content":"她把伞往你这边偏了一点。"},{"type":"dialogue","content":"好，我等你，别淋雨。"}]}""",
                type = "ai_json", timestamp = 1_100L, isMe = false,
            ),
        )
        h.store.seedMessage(
            ChatMessage(
                id = 13L, sessionId = "session_amiya", senderName = "我",
                content = "上次你答应我的事还算数吗？", type = "text",
                timestamp = 1_200L, isMe = true,
            ),
        )
        return h
    }

    private suspend fun assemble(
        h: GroupEngineHarness,
        groupId: String,
        mode: String = "director",
        isAuto: Boolean = false,
        requestText: String = "让他们两个在便利店门口对上话。",
    ): GroupPromptBuildResult = h.assembler.assemble(
        GroupPromptBuildRequest(
            groupId = groupId,
            groupName = if (TempGroupIds.isTempGroup(groupId)) "偶遇 · 阿米娅" else "测试群",
            mode = mode,
            isAuto = isAuto,
            autoSpeak = false,
            requestText = requestText,
            originalUserText = requestText,
            userMessage = requestText,
            batchIds = emptySet(),
            retryMessageId = null,
            sourceMessageId = null,
            userMessageAlreadyStored = false,
            turnElapsedMs = { 0L },
        ),
    )

    private fun systemOf(result: GroupPromptBuildResult): String =
        result.apiMessages.first().content

    private fun allText(result: GroupPromptBuildResult): String =
        result.apiMessages.joinToString("\n") { it.content }

    // ------------------------------------------------------------------
    // 1) 临时群块：只对 tmpgroup_ 注入，内容含私聊摘要 + 关系 + 锚点标注
    // ------------------------------------------------------------------

    @Test
    fun tempGroupPromptInjectsPrivateContextBlockWithAnchorAndMembers() = runBlocking {
        val h = harnessWithPrivateHistory()
        val result = assemble(h, tempGroupId)
        val system = systemOf(result)
        assertTrue(system.contains(TempGroupPromptTexts.TEMP_GROUP_PRIVATE_CONTEXT), "临时群块标题必须注入：$system")
        // 0.4.3 需求方修正：临时群成员由用户自行决定，不再区分同行/偶遇 → 不得再出现「与你同行」标注
        assertTrue(system.contains("- 阿米娅："), "成员行必须带名字：$system")
        assertFalse(system.contains("（与你同行）"), "不得再标注同行角色（成员一视同仁）：$system")
        // 最近私聊（≤3 条，台词段提取、旁白不混入）
        assertTrue(system.contains("最近私聊：「我：今晚老地方见，别让队长知道」"), "最近私聊必须注入：$system")
        assertTrue(system.contains("阿米娅：好，我等你，别淋雨。"), "ai_json 台词段必须抽出：$system")
        assertFalse(system.contains("她把伞往你这边偏了一点。"), "私聊旁白不得混入私聊摘要：$system")
        assertTrue(system.contains("上次你答应我的事还算数吗？"), "最接近的私聊消息必须在内：$system")
        // 短期记忆摘要 1 条 + 关系等级
        assertTrue(system.contains("相关记忆：你们约好周末去海边"), "短期记忆摘要必须注入：$system")
        assertTrue(system.contains("与导演的关系：熟悉"), "关系等级必须注入：$system")
        // 无往来的成员按陌生人
        assertTrue(system.contains("煌：无私人往来（初次见面）"), "无私聊往来的成员必须标陌生人：$system")
        println("0.4.3 temp-group block:\n$system\n")
    }

    @Test
    fun tempGroupPromptKeepsOnlyLastThreePrivateMessagesAndClipsThem() = runBlocking {
        val h = harnessWithPrivateHistory()
        // 追加 3 条更新的私聊（含一条 300 字长文），验证「最近 3 条 + ≤120 字」上限
        val long = "长".repeat(300)
        repeat(2) { index ->
            h.store.seedMessage(
                ChatMessage(
                    id = 20L + index, sessionId = "session_amiya", senderName = "我",
                    content = "更近的私聊$index", type = "text", timestamp = 2_000L + index, isMe = true,
                ),
            )
        }
        h.store.seedMessage(
            ChatMessage(
                id = 30L, sessionId = "session_amiya", senderName = "我",
                content = long, type = "text", timestamp = 2_100L, isMe = true,
            ),
        )
        val system = systemOf(assemble(h, tempGroupId))
        assertFalse(system.contains("今晚老地方见"), "只允许最近 3 条私聊，更早的必须被裁掉：$system")
        assertTrue(system.contains("更近的私聊1"), system)
        assertTrue(system.contains("长".repeat(100)), "长文只截前段：$system")
        assertFalse(system.contains(long), "长文必须被截断到 ≤120 字：$system")
        // 截断后单条不会超过 120 字
        val clipped = TempGroupPromptTexts.clip(long, TempGroupPromptTexts.MAX_PRIVATE_MESSAGE_CHARS)
        assertTrue(clipped.length <= 120, "截断上限必须生效：${clipped.length}")
        assertTrue(clipped.endsWith("…"))
    }

    // ------------------------------------------------------------------
    // 2) 临时群导演框架：无「用户不在场」硬编码；含在场判定三情形
    // ------------------------------------------------------------------

    @Test
    fun tempGroupPromptReplacesHardcodedAbsenceWithDirectiveBasedPresence() = runBlocking {
        val h = harnessWithPrivateHistory()
        val system = systemOf(assemble(h, tempGroupId))
        // 既有导演模式的硬编码「用户不在场」文案必须被替换掉
        BANNED_ABSENCE_PHRASES.forEach { banned ->
            assertFalse(system.contains(banned), "临时群提示词不得再出现硬编码「$banned」：$system")
        }
        // 在场判定块：三情形 + 不预设 + 双重身份
        assertTrue(system.contains("【临时群 · 导演与在场判定】"), system)
        assertTrue(system.contains("由每一条导演指令的内容决定，不预设"), system)
        assertTrue(system.contains("指令描述场景或指挥其他角色"), "情形一（用户不在场）必须写明：$system")
        assertTrue(system.contains("指令中用户自己进入场景"), "情形二（用户在场）必须写明：$system")
        assertTrue(system.contains("可以直接对他说话"), "用户在场时成员可直接对他说话：$system")
        assertTrue(system.contains("两种状态可在同一场里来回切换"), "情形三（来回切换）必须写明：$system")
        assertTrue(system.contains("也可能是用户本人在场景中的言行"), "用户消息双重身份必须写明：$system")
        // 用户本轮输入按双重身份投喂（不再一律当导演指令）
        val all = allText(assemble(h, tempGroupId, requestText = "我推开门走进去，拉住妮可的手。"))
        assertTrue(all.contains("【本轮输入 · 可能是导演指令，也可能是用户在场景中的言行】"), all)
        assertFalse(all.contains("【导演指令】\n导演："), "临时群不得一律按场外导演指令投喂：$all")
    }

    @Test
    fun tempGroupFrameKeepsDirectorFormattingAndSensitivityRules() = runBlocking {
        // 修正 2：删掉「不得公开复述私聊隐私」硬禁令，改为分寸感规则
        val block = TempGroupPromptTexts.render(
            listOf(
                TempGroupMemberPrivateSnapshot("阿米娅", true, listOf("我：今晚老地方见"), "约好海边", "熟悉"),
                TempGroupMemberPrivateSnapshot("煌", false, emptyList(), "", "陌生"),
            ),
        )
        assertFalse(block.contains("不得当众复述"), block)
        assertFalse(block.contains("不得把私聊里的隐私内容公开复述"), block)
        assertTrue(block.contains("每个成员对「与导演之间的私聊内容」有自己的分寸"), block)
        assertTrue(block.contains("不要机械回避，也不要当众抖隐私"), block)
        // 修正 2：关系通过行动/旁白/彼此对白体现，不直接对导演喊话
        assertTrue(block.contains("不得对导演说话或向导演喊话"), block)
        assertTrue(block.contains("认得"), block)
        // 修正 3：块首是「相遇场景构建器」语义
        assertTrue(block.startsWith("【临时群聊 · 相遇场景（导演场外指导）】"), block)
        assertTrue(block.contains("本群用于搭建角色之间的相遇/偶遇场景"), block)
        assertTrue(block.contains("而不是对导演说话"), block)
    }

    // ------------------------------------------------------------------
    // 3) 既有 group_ 提示词逐字未变（分流证据）
    // ------------------------------------------------------------------

    @Test
    fun regularGroupPromptIsByteIdenticalWithAndWithoutTempFeatureHistory() = runBlocking {
        // 同一 harness 两条路径：A = 纯 group_（无任何私聊历史）；B = group_ + 存在私聊会话/记忆。
        // 若注入分流有泄漏，B 会多出临时群块或私聊字段 → 断言 A == B（逐字节）。
        val plain = GroupEngineHarness(promptClock = fixedPromptClock)
        plain.seedGroup()
        val plainSystem = systemOf(assemble(plain, GroupEngineHarness.GROUP_ID, mode = "director"))

        val withHistory = harnessWithPrivateHistory()
        val groupSession = withHistory.seedGroup(groupId = "group_regression")
        // seedGroup 会重置 extras.sessions；把私聊会话重新挂上，确保「有私聊历史」的群聊路径被真正走到。
        withHistory.extras.sessions = listOf(
            groupSession,
            ChatSession(
                id = "session_amiya", operatorId = "amiya", operatorName = "阿米娅",
                members = "", rules = "", mode = "online", lastTime = 2_000L,
            ),
        )
        val bigSystem = systemOf(assemble(withHistory, "group_regression", mode = "director"))

        assertEquals(plainSystem, bigSystem, "既有 group_ 提示词必须逐字节不变（私聊历史不得泄漏进群聊）")
        // 反向：既有 group_ 导演提示词仍保留原有「导演不在场」文案（临时群的替换不得外溢）
        assertTrue(plainSystem.contains("本人不在场景里"), "既有 group_ 导演文案必须原样保留：$plainSystem")
        assertTrue(plainSystem.contains("默认导演在场外，不出现、不被提及"), plainSystem)
        assertTrue(plainSystem.contains("成员不得把导演当成在场者"), plainSystem)
        // 且不含任何临时群字段
        listOf(
            TempGroupPromptTexts.TEMP_GROUP_PRIVATE_CONTEXT,
            "【临时群 · 导演与在场判定】",
            "与你同行",
            "与导演的关系：",
            "无私人往来（初次见面）",
            "今晚老地方见",
        ).forEach { marker ->
            assertFalse(plainSystem.contains(marker), "既有 group_ 提示词不得出现临时群标记「$marker」：$plainSystem")
        }
    }

    @Test
    fun regularGroupPromptHasNoTempPrivateBackgroundEvenInOnlineMode() = runBlocking {
        val h = harnessWithPrivateHistory()
        h.seedGroup(groupId = "group_online_regression")
        val online = systemOf(assemble(h, "group_online_regression", mode = "online"))
        assertFalse(online.contains(TempGroupPromptTexts.TEMP_GROUP_PRIVATE_CONTEXT), online)
        assertFalse(online.contains("与你同行"), online)
        assertFalse(online.contains("今晚老地方见"), "私聊内容不得泄漏进线上群聊：$online")
        // 既有线上群聊仍是「不得输出旁白」
        assertTrue(online.contains("不得输出旁白"), online)
    }

    // ------------------------------------------------------------------
    // 4) 纯函数层：id/成员约定、块渲染、关系分档
    // ------------------------------------------------------------------

    @Test
    fun tempGroupIdsFollowPrefixAndAnchorConvention() {
        val id = TempGroupIds.newSessionId(kotlin.random.Random(42))
        assertTrue(id.startsWith("tmpgroup_"), id)
        val uuid = id.removePrefix("tmpgroup_")
        assertTrue(
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(uuid),
            "临时群 uuid 形态不合法：$uuid",
        )
        assertTrue(TempGroupIds.isTempGroup(id))
        assertFalse(TempGroupIds.isTempGroup("group_f01"))
        assertFalse(TempGroupIds.isTempGroup("session_amiya"))
        assertEquals("amiya", TempGroupIds.anchorOperatorId("amiya,blaze"))
        assertEquals(listOf("amiya", "blaze"), TempGroupIds.memberIds("amiya, blaze,"))
        assertEquals(
            listOf("blaze", "amiya"),
            TempGroupIds.orderedMemberIds("blaze", listOf("amiya", "blaze")),
            "锚点必须提到首位",
        )
        assertEquals("", TempGroupIds.anchorOperatorId(""))
    }

    @Test
    fun tempGroupPrivateContextBuilderIgnoresNonTempSessionsAndPrivacySwitch() = runBlocking {
        val h = harnessWithPrivateHistory()
        val builders = TempGroupPrivateContextBuilder(h.store, h.extras, h.settings)
        val tempSession = ChatSession(
            id = tempGroupId, operatorId = tempGroupId, operatorName = "偶遇 · 阿米娅",
            members = "amiya,blaze", rules = "雨夜", mode = "director",
        )
        // 非 tmpgroup_ 会话恒为空（既有群聊零注入的域级证据）
        assertEquals("", builders.build(GroupEngineHarness.GROUP_ID, tempSession, tempOperators()))
        // 隐私总开关关闭 → 整块不注入
        h.settings.setMemoryInjectionAllowed("private_chat", "PRIVATE_CHAT", false)
        assertEquals("", builders.build(tempGroupId, tempSession, tempOperators()))
        h.settings.setMemoryInjectionAllowed("private_chat", "PRIVATE_CHAT", true)
        val injected = builders.build(tempGroupId, tempSession, tempOperators())
        assertTrue(injected.contains(TempGroupPromptTexts.TEMP_GROUP_PRIVATE_CONTEXT), injected)
        // 关系分档
        assertEquals("熟悉", builders.relationshipLevel(Operator(id = "x", name = "X", intimacy = 60, userRelation = "熟悉")))
        assertEquals("陌生", builders.relationshipLevel(Operator(id = "y", name = "Y", intimacy = 0)))
        assertEquals(
            "恋人",
            builders.relationshipLevel(Operator(id = "z", name = "Z", intimacy = 90, userRelation = "恋人")),
        )
    }

    private companion object {
        /** 既有导演模式提示词里「用户不在场」类硬编码（临时群提示词必须一条都不出现）。 */
        val BANNED_ABSENCE_PHRASES = listOf(
            "本人不在场景内",
            "本人不在场景里",
            "本身不在场景内",
            "也不是任何一位在场角色",
            "它不代表导演本人出现在现场",
            "默认导演在场外，不出现、不被提及",
            "不得把导演当成在场者",
            "不得把导演写成在场者",
            "导演在场外观察",
        )
    }
}
