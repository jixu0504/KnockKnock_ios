package com.rhodes.privatechat.shared.domain.automation

/** 无昨日私聊时不让旧日记、群聊或公开评论变成与用户的私人经历。 */
internal object DiaryGrounding {
    fun unsupportedUserReference(text: String, userName: String, privateFacts: String): Boolean {
        if (privateFacts.isNotBlank()) return false
        val name = userName.trim()
        return "绳匠" in text || (name.length >= 2 && text.contains(name, ignoreCase = true)) ||
            listOf("我们俩昨天", "昨天我和你", "昨天你和我", "昨晚你陪我", "昨天你陪我").any { it in text }
    }
}
