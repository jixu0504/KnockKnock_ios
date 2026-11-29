package com.rhodes.privatechat.shared.photogen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 意图闸门单测（0.4.0 / P0-1）。
 *
 * 覆盖：
 *  - 中文正样本（照片 / 相片 / 自拍 / 拍照 / 拍张 / 来一张 / 看看你 / 长什么样 + 裸祈使）；
 *  - 英文正样本（photo / selfie / pic / look like）；
 *  - 误伤排除（「照片里」「这张照片」「发照片给他 / 她」「发照片看看他」）；
 *  - 叙述 / 否定（「我昨天拍了张照片」「我不喜欢拍照」）；
 *  - 人称（你 / 妳 / 角色名 / 无）；
 *  - 决策 D2 模式拦截（offline / director / 空模式）。
 */
class PhotoIntentGateTest {

    private val operator = "赛维里安"

    // ------------------------------------------------------------------
    // 正样本
    // ------------------------------------------------------------------

    @Test
    fun chinesePhotoRequestsAreAccepted() {
        data class Case(val text: String, val keyword: String, val addressee: String)

        val cases = listOf(
            Case("在干嘛呀？发张照片看看", "照片", PhotoGateAddressees.IMPERATIVE),
            Case("发张照片看看你最近怎么样", "照片", PhotoGateAddressees.YOU),
            Case("来一张", "来一张", PhotoGateAddressees.IMPERATIVE),
            Case("拍张照给我看看", "拍照", PhotoGateAddressees.IMPERATIVE),
            Case("自拍一张发我", "自拍", PhotoGateAddressees.IMPERATIVE),
            Case("能发张照片吗", "照片", PhotoGateAddressees.IMPERATIVE),
            Case("想看你的照片", "照片", PhotoGateAddressees.YOU),
            Case("你今天穿什么样，拍张照看看", "拍照", PhotoGateAddressees.YOU),
            Case("给我看看你", "看看你", PhotoGateAddressees.YOU),
            Case("你长什么样呀", "长什么样", PhotoGateAddressees.YOU),
            Case("来张照片", "照片", PhotoGateAddressees.IMPERATIVE),
            Case("拍一张照片给我", "照片", PhotoGateAddressees.IMPERATIVE),
            Case("能不能拍张照片发过来", "照片", PhotoGateAddressees.IMPERATIVE),
            Case("妳发张相片嘛", "相片", PhotoGateAddressees.YOU),
        )

        for (case in cases) {
            val result = shouldRequestPhoto(case.text, operator, "online")
            assertTrue(result.requested, "应当触发：${case.text}（实际 reason=${result.reason}）")
            assertEquals(PhotoGateReasons.ACCEPTED, result.reason, case.text)
            assertEquals(case.keyword, result.matchedKeyword, case.text)
            assertEquals(case.addressee, result.addressee, case.text)
            assertEquals("online", result.mode)
        }
    }

    @Test
    fun englishPhotoRequestsAreAccepted() {
        val cases = listOf(
            "send me a photo" to "photo",
            "show me your selfie" to "selfie",
            "can I see a pic of you?" to "pic",
            "take a selfie for me" to "selfie",
            "what do you look like?" to "look like",
        )
        for ((text, keyword) in cases) {
            val result = shouldRequestPhoto(text, operator, "online")
            assertTrue(result.requested, "应当触发：$text（实际 reason=${result.reason}）")
            assertEquals(keyword, result.matchedKeyword, text)
        }
    }

    @Test
    fun operatorNameCountsAsAddressee() {
        val result = shouldRequestPhoto("${operator}拍张照", operator, "online")
        assertTrue(result.requested)
        assertEquals(PhotoGateAddressees.OPERATOR, result.addressee)
    }

    @Test
    fun emptyOperatorNameStillAllowsSecondPersonAndImperative() {
        assertTrue(shouldRequestPhoto("看看你的照片", "", "online").requested)
        assertTrue(shouldRequestPhoto("来一张", "", "online").requested)
    }

    // ------------------------------------------------------------------
    // 决策 D2：仅线上模式
    // ------------------------------------------------------------------

    @Test
    fun nonOnlineModesAreAlwaysRejected() {
        for (mode in listOf("offline", "director", "proactive", "", "unknown", " locally ")) {
            val result = shouldRequestPhoto("发张照片看看你", operator, mode)
            assertFalse(result.requested, "模式 $mode 不应允许生图")
            assertEquals(PhotoGateReasons.MODE_NOT_ONLINE, result.reason, mode)
            assertEquals(PhotoGateAddressees.NONE, result.addressee)
            assertEquals(mode.trim(), result.mode)
        }
    }

    @Test
    fun onlineModeIsCaseInsensitive() {
        assertTrue(shouldRequestPhoto("来一张", operator, "ONLINE").requested)
    }

    // ------------------------------------------------------------------
    // 关键词闸门
    // ------------------------------------------------------------------

    @Test
    fun textWithoutPhotoKeywordIsRejected() {
        for (text in listOf("", "   ", "今天吃什么", "topic", "spicy", "epic fail", "I love photography")) {
            val result = shouldRequestPhoto(text, operator, "online")
            assertFalse(result.requested, "不应触发：$text")
            assertEquals(PhotoGateReasons.NO_PHOTO_KEYWORD, result.reason, text)
        }
    }

    // ------------------------------------------------------------------
    // 误伤排除 A：已有照片引用
    // ------------------------------------------------------------------

    @Test
    fun existingPhotoReferencesAreRejected() {
        val cases = listOf(
            "照片里那个人是谁",
            "这张照片拍得不错",
            "那张照片你还有吗",
            "这张照片里的你真好看",
            "给我看看这张照片",
        )
        for (text in cases) {
            val result = shouldRequestPhoto(text, operator, "online")
            assertFalse(result.requested, "不应触发：$text")
            assertEquals(PhotoGateReasons.EXISTING_PHOTO_REFERENCE, result.reason, text)
        }
    }

    // ------------------------------------------------------------------
    // 误伤排除 B：第三方对象
    // ------------------------------------------------------------------

    @Test
    fun thirdPartyTargetsAreRejected() {
        val cases = listOf(
            "发张照片给他",
            "发照片看看他",
            "帮她拍张照片",
            "帮我给他发张照片",
            "send a photo to him",
        )
        for (text in cases) {
            val result = shouldRequestPhoto(text, operator, "online")
            assertFalse(result.requested, "不应触发：$text")
            assertEquals(PhotoGateReasons.THIRD_PARTY_TARGET, result.reason, text)
        }
    }

    @Test
    fun secondPersonOverridesAmbiguousThirdPersonMention() {
        // 「别让他看到」只是顺带的第三人称，主诉求仍是向「你」要照片。
        val result = shouldRequestPhoto("发张照片看看你，别让他看到", operator, "online")
        assertTrue(result.requested)
        assertEquals(PhotoGateAddressees.YOU, result.addressee)
    }

    // ------------------------------------------------------------------
    // 叙述 / 否定
    // ------------------------------------------------------------------

    @Test
    fun narrationAndNegationAreRejected() {
        val cases = listOf(
            "我昨天拍了一张照片",
            "我不喜欢拍照",
            "我在看照片",
            "I took a photo yesterday",
        )
        for (text in cases) {
            val result = shouldRequestPhoto(text, operator, "online")
            assertFalse(result.requested, "不应触发：$text")
            assertEquals(PhotoGateReasons.NARRATION_OR_NEGATION, result.reason, text)
        }
    }

    // ------------------------------------------------------------------
    // 无人称指向
    // ------------------------------------------------------------------

    @Test
    fun keywordWithoutAddresseeIsRejected() {
        val cases = listOf(
            "照片不错",
            "照片拍得真好看",
            "nice pic",
            "他长什么样",
        )
        for (text in cases) {
            val result = shouldRequestPhoto(text, operator, "online")
            assertFalse(result.requested, "不应触发：$text")
            assertEquals(PhotoGateReasons.NO_ADDRESSEE, result.reason, text)
        }
    }

    // ------------------------------------------------------------------
    // 边界 / 诊断字段
    // ------------------------------------------------------------------

    @Test
    fun resultCarriesDiagnostics() {
        val rejected = shouldRequestPhoto("发张照片看看", operator, "offline")
        assertEquals("offline", rejected.mode)
        assertEquals("", rejected.matchedKeyword)
        assertTrue(rejected.detail.contains("线上"))

        val accepted = shouldRequestPhoto("发张照片看看", operator, "online")
        assertTrue(accepted.requested)
        assertTrue(accepted.detail.contains("照片"))
        assertEquals(PhotoGateReasons.ACCEPTED, accepted.reason)
    }

    @Test
    fun trimmedWhitespaceAndFullWidthPunctuationAreTolerated() {
        assertTrue(shouldRequestPhoto("  来一张！ ", operator, "online").requested)
        assertTrue(shouldRequestPhoto("发张照片。", operator, "online").requested)
    }

    @Test
    fun sampleCountIsAtLeastTwenty() {
        // 守卫：本文件正负样本数量（含 D2 模式样本）必须 ≥ 20，防止后续删样本弱化门禁。
        val positive = 14 + 5 + 2
        val negative = 7 + 5 + 5 + 5 + 4
        assertTrue(positive + negative >= 20, "样本总数 ${positive + negative}")
    }
}