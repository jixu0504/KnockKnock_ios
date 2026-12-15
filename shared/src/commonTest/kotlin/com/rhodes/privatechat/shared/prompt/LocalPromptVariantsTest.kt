package com.rhodes.privatechat.shared.prompt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalPromptVariantsTest {

    @Test
    fun systemPromptProfileSelectsDeepseekOfficialForDeepseekProvider() {
        assertEquals(SystemPromptProfile.DEEPSEEK_OFFICIAL, SystemPromptProfile.forProvider("deepseek"))
        assertEquals(SystemPromptProfile.DEEPSEEK_OFFICIAL, SystemPromptProfile.forProvider(""))
        assertEquals(SystemPromptProfile.DEEPSEEK_OFFICIAL, SystemPromptProfile.forProvider(null))
        assertEquals(SystemPromptProfile.DEEPSEEK_OFFICIAL, SystemPromptProfile.forProvider("google"))
        assertEquals(SystemPromptProfile.DEEPSEEK_OFFICIAL, SystemPromptProfile.forProvider("anthropic"))
        assertEquals(SystemPromptProfile.OPENAI_COMPAT_LOCAL, SystemPromptProfile.forProvider("custom"))
        assertEquals(SystemPromptProfile.OPENAI_COMPAT_LOCAL, SystemPromptProfile.forProvider(" CUSTOM "))
    }

    @Test
    fun localOnlineProtocolKeepsFourStateFieldsAndRequiresOneDialogue() {
        val protocol = LocalPromptVariants.localPrivateOutputProtocol("online")

        assertTrue(protocol.contains("必须先依次输出【状态】【心情】【位置】【情绪】【本轮简述】"))
        assertTrue(protocol.contains("本轮必须至少输出一条【台词】"))
        assertFalse(protocol.contains("【私聊回合状态】"))
        assertFalse(protocol.contains("【当前主线】"))
        assertTrue(protocol.contains("{{DIA_SEG_MIN}}"))
        assertTrue(protocol.contains("{{DIA_SEG_MAX}}"))
    }

    @Test
    fun localOfflineProtocolKeepsNarrationAndDialogue() {
        val protocol = LocalPromptVariants.localPrivateOutputProtocol("offline")

        assertTrue(protocol.contains("必须先依次输出【状态】【心情】【位置】【情绪】【本轮简述】"))
        assertTrue(protocol.contains("本轮必须至少输出一条【台词】"))
        assertTrue(protocol.contains("【旁白】"))
        assertTrue(protocol.contains("【台词】"))
        assertFalse(protocol.contains("【私聊回合状态】"))
        assertFalse(protocol.contains("【当前主线】"))
    }

    @Test
    fun localOnlineFinalOutputRequirementRequiresOnlyOneDialogue() {
        val requirement = LocalPromptVariants.localFinalOutputRequirement("online")

        assertTrue(requirement.contains("必须继续输出至少一条【台词】"))
        assertFalse(requirement.contains("【私聊回合状态】"))
        assertFalse(requirement.contains("【当前主线】"))
    }

    @Test
    fun localOfflineFinalOutputRequirementRequiresNarrationAndDialogue() {
        val requirement = LocalPromptVariants.localFinalOutputRequirement("offline")

        assertTrue(requirement.contains("输出【旁白】和至少一条【台词】"))
        assertFalse(requirement.contains("【私聊回合状态】"))
        assertFalse(requirement.contains("【当前主线】"))
    }

    @Test
    fun localBehaviorStripsSixFieldTurnStateBlock() {
        val defaultBehavior = com.rhodes.privatechat.shared.prompt.PromptModuleDefaults.behavior("private", "online")
        assertTrue(defaultBehavior.contains("【私聊回合状态】"), "默认行为层应包含 6 字段状态块")

        val local = LocalPromptVariants.localBehavior(defaultBehavior)
        assertFalse(local.contains("【私聊回合状态】"), "本地路径应移除 6 字段状态块")
        assertFalse(local.contains("【当前主线】"))
        assertFalse(local.contains("【未收束事项】"))
        // 角色/口语等不涉及输出格式的规则必须保留。
        assertTrue(local.contains("【说话方式"))
        assertTrue(local.contains("【只能写你确认过的现场】"))
    }
}
