package com.rhodes.privatechat.shared.prompt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DialogueLanguageRuleTest {
    @Test
    fun defaultZhKeepsLanguageModeRuleAndAddsChineseRequirement() {
        val t = DialogueLanguageRule.text(null)
        assertEquals(DialogueLanguageRule.ZH_TEXT, t)
        assertEquals(DialogueLanguageRule.ZH_TEXT, DialogueLanguageRule.text("zh"))
        assertTrue(t.contains("默认使用简体中文"))
        assertTrue(t.contains("【台词语言（当前：简体中文台词）】"))
        assertTrue(t.contains("优先于"))
    }

    @Test
    fun enTextReplacesLanguageModeAndKeepsNarrationChinese() {
        val t = DialogueLanguageRule.text("en")
        assertEquals(DialogueLanguageRule.EN_TEXT, t)
        assertTrue(t.contains("【台词】一律使用英文"))
        assertTrue(t.contains("【旁白】与内部索引字段保持简体中文"))
        assertTrue(t.contains("历史"))
        assertFalse(t.contains("默认使用简体中文"))
    }

    @Test
    fun isEnglishOnlyForEn() {
        assertTrue(DialogueLanguageRule.isEnglish("en"))
        assertTrue(DialogueLanguageRule.isEnglish(" EN "))
        assertFalse(DialogueLanguageRule.isEnglish("zh"))
        assertFalse(DialogueLanguageRule.isEnglish(null))
        assertFalse(DialogueLanguageRule.isEnglish(""))
    }
}
