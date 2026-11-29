package com.rhodes.privatechat.shared.photogen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 照片提示词模板单测（0.4.0 / P2-1）。
 *
 * 注意：`PhotoPromptTemplates` 是**独立模板**（独立 VERSION、不进 `GoldenPromptTest` 清单），
 * 因此这里的断言只覆盖「固定措辞 + 槽位替换 + 隐私清洗」，不参与聊天金样计数（27/7/13）。
 *
 * 模板正文来自 lead 用真实 Key 实测验证的版本（希希芙 / 11 号身份均还原），
 * 断言几条关键措辞是为了防止后续迭代误删「图1/图2 语义分工」与「禁止项」。
 */
class PhotoPromptTemplatesTest {

    @Test
    fun i2iPromptKeepsVerifiedWordingAndReplacesAllSlots() {
        val prompt = PhotoPromptTemplates.i2iPrompt(
            characterName = "希希芙",
            scene = "拉面店吧台前，正挑起一筷子拉面",
            lighting = "暖黄吊灯",
        )
        // 两张参考图的语义分工（lead 实测有效写法，最容易被改坏的两句）。
        assertTrue(prompt.contains("图1 是这位角色的官方设定立绘"))
        assertTrue(prompt.contains("图2 是《绝区零》游戏内的一张「手机自拍」截图"))
        assertTrue(prompt.contains("请生成：希希芙 用手机自拍的一张照片。"))
        assertTrue(prompt.contains("场景：拉面店吧台前，正挑起一筷子拉面"))
        assertTrue(prompt.contains("光照暖黄吊灯。"))
        // 负面词内嵌在模板末尾（negativeHint 传空串即可）。
        assertTrue(prompt.contains("禁止：写实真人照"))
        // 无残留槽位（残留 = 把模板语法发给服务商）。
        assertFalse(prompt.contains(PhotoPromptTemplates.CHARACTER_SLOT))
        assertFalse(prompt.contains(PhotoPromptTemplates.SCENE_SLOT))
        assertFalse(prompt.contains(PhotoPromptTemplates.LIGHTING_SLOT))
        assertFalse(prompt.contains("{{"))
    }

    @Test
    fun i2iPromptUsesFallbacksForBlankInputs() {
        val prompt = PhotoPromptTemplates.i2iPrompt("", "", "")
        assertTrue(prompt.contains("请生成：角色 用手机自拍的一张照片。"))
        assertFalse(prompt.contains(PhotoPromptTemplates.CHARACTER_SLOT))
        assertTrue(prompt.contains(PhotoPromptTemplates.DEFAULT_LIGHTING))
    }

    @Test
    fun templateVersionIsIndependentAndExplicit() {
        // 独立 VERSION（与聊天模板的 VERSION 40+ 无关；改动文案必须 +1）。
        assertTrue(PhotoPromptTemplates.VERSION >= 2)
        assertTrue(PhotoPromptTemplates.SCENE_EXTRACT.contains("两行"))
        assertTrue(PhotoPromptTemplates.SCENE_TURNS == 6)
    }

    @Test
    fun sanitizeSceneStripsNicknamePhoneAndAddress() {
        val raw = "场景：小明 住在临港小区 12 号楼，边吃拉面边跟 13812345678 打电话，你 觉得呢"
        val cleaned = PhotoPromptTemplates.sanitizeScene(raw, blockedTerms = listOf("小明"))
        assertFalse(cleaned.contains("小明"))
        assertFalse(cleaned.contains("13812345678"))
        assertFalse(cleaned.contains("住在临港小区"))
        assertFalse(cleaned.contains("你 "))
        assertFalse(cleaned.startsWith("场景："))
        assertTrue(cleaned.length <= PhotoPromptTemplates.SCENE_MAX_CHARS)
    }

    @Test
    fun sanitizeSceneTruncatesToLimit() {
        val raw = "在".repeat(200)
        assertEquals(60, PhotoPromptTemplates.sanitizeScene(raw).length)
        assertEquals(16, PhotoPromptTemplates.sanitizeScene(raw, maxChars = 16).length)
    }

    @Test
    fun styleRefMatchesCourtyardAndDefaultsToStreet() {
        assertEquals(
            PhotoPromptTemplates.StyleRefs.COURTYARD,
            PhotoPromptTemplates.styleRefNameFor("傍晚的老城庭院，正靠着木栏"),
        )
        assertEquals(
            PhotoPromptTemplates.StyleRefs.STREET,
            PhotoPromptTemplates.styleRefNameFor("商业街的白天，正喂鸽子"),
        )
        // 匹配不到默认街道图（lead 口径）。
        assertEquals(PhotoPromptTemplates.StyleRefs.STREET, PhotoPromptTemplates.styleRefNameFor(""))
    }

    @Test
    fun looksUnsafeRejectsLeaksAndLongText() {
        assertTrue(PhotoPromptTemplates.looksUnsafe("", emptyList()))
        assertTrue(PhotoPromptTemplates.looksUnsafe("抱歉，我无法描述这个场景", emptyList()))
        assertTrue(PhotoPromptTemplates.looksUnsafe("打 13812345678 找他", emptyList()))
        assertTrue(PhotoPromptTemplates.looksUnsafe("在便利店门口", listOf("便利店")))
        assertFalse(PhotoPromptTemplates.looksUnsafe("在便利店门口，拎着关东煮", emptyList()))
    }

    @Test
    fun sceneExtractUserUsesOperatorNameAndConversation() {
        val turns = listOf(
            PhotoDialogueTurn(fromOperator = false, text = "我今晚想在拉面店吃"),
            PhotoDialogueTurn(fromOperator = true, text = "好啊，我也去"),
        )
        val user = PhotoPromptTemplates.sceneExtractUser("安比", turns)
        assertTrue(user.contains("角色：安比"))
        assertTrue(user.contains("对话者：我今晚想在拉面店吃"))
        assertTrue(user.contains("安比：好啊，我也去"))
        assertTrue(user.contains("两行"))
    }
}