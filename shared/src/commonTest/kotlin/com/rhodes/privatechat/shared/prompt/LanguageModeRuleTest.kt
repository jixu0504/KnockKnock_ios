package com.rhodes.privatechat.shared.prompt

import kotlin.test.Test
import kotlin.test.assertTrue

class LanguageModeRuleTest {
    @Test
    fun ruleMentionsDefaultPersistenceAndPrecedence() {
        val t = LanguageModeRule.TEXT
        assertTrue(t.contains("默认使用简体中文"))
        assertTrue(t.contains("持续保持"))
        assertTrue(t.contains("直到用户明确要求停止"))
        assertTrue(t.contains("优先级高于"))
        assertTrue(t.contains("不改变") || t.contains("不得改变"))
    }
}
