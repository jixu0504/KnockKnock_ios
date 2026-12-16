package com.rhodes.privatechat.shared.prompt

import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DialogueLanguageTemplateSwitchTest {
    @Test
    fun switchingLanguageWritesBundledTemplates() {
        val repo = SettingsRepository(PromptTestSettings())
        repo.putPromptTemplate("private", "director", "CUSTOM_EN_TEMPLATE")
        repo.putBoolean("prompt_private_director_custom", true)
        repo.dialogueLanguage = "en"

        assertEquals("zh", repo.applyDialogueLanguage("zh"))
        assertEquals("zh", repo.dialogueLanguage)
        val zh = repo.getPromptTemplate("private", "director")
        assertTrue(zh.contains("【语言模式（简体中文台词）】"))
        assertEquals(DialogueLanguageTemplates.ZH, zh)

        assertEquals("en", repo.applyDialogueLanguage("en"))
        val en = repo.getPromptTemplate("private", "director")
        assertEquals(DialogueLanguageTemplates.EN, en)
        assertTrue(en.contains("【语言兜底"))
        assertTrue(repo.isPromptTemplateCustom("private", "director"))
    }

    @Test
    fun ensureDialogueTemplate_upgradesLegacyEnglishTemplateOnly() {
        val repo = SettingsRepository(PromptTestSettings())
        repo.dialogueLanguage = "en"
        repo.putPromptTemplate("private", "director", "OLD_EN_TEMPLATE_WITHOUT_FALLBACK")

        repo.ensureDialogueTemplate()
        assertEquals(DialogueLanguageTemplates.EN, repo.getPromptTemplate("private", "director"))

        // 已是新版 → 不动（保留用户可能的手改）
        repo.putPromptTemplate("private", "director", "CUSTOM_EN_V2 【语言兜底】")
        repo.ensureDialogueTemplate()
        assertEquals("CUSTOM_EN_V2 【语言兜底】", repo.getPromptTemplate("private", "director"))
    }

    @Test
    fun sameLanguageIsNoOp() {
        val repo = SettingsRepository(PromptTestSettings())
        repo.putPromptTemplate("private", "director", "KEEP_ME")
        repo.dialogueLanguage = "zh"
        assertEquals("zh", repo.applyDialogueLanguage("zh"))
        assertEquals("KEEP_ME", repo.getPromptTemplate("private", "director"))
    }
}
