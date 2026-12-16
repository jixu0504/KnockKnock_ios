package com.rhodes.privatechat.shared.prompt

/**
 * 台词语言中/英切换（设置项 `dialogue_language`，默认 zh）。0.6.0(22) 主线基线补丁。
 *
 * 追加在 system 末尾（模板、固定输出协议、旁白协议之后），优先级最高：
 * - zh：原纯中文模式 —— 保留 [LanguageModeRule.TEXT]（可临时要求英文），并补一条中文要求压过模板里的英文规定；
 * - en：纯英文台词 —— 取代 [LanguageModeRule.TEXT]；只改【台词】，【旁白】与内部索引字段保持简体中文。
 *
 * 仅用于私聊（online / offline / director）。
 */
object DialogueLanguageRule {
    const val KEY = "dialogue_language"
    const val ZH = "zh"
    const val EN = "en"

    fun isEnglish(value: String?): Boolean = value?.trim()?.equals(EN, ignoreCase = true) == true

    /** 返回应追加到 system 末尾的语言规则。 */
    fun text(value: String?): String = if (isEnglish(value)) EN_TEXT else ZH_TEXT

    /** zh：原语言模式规则 + 中文台词要求（默认，原纯中文模式）。 */
    val ZH_TEXT: String = LanguageModeRule.TEXT + "\n" +
        "【台词语言（当前：简体中文台词）】\n" +
        "- 除非用户明确要求说英文，本轮【台词】一律使用简体中文（专有名词除外）；【旁白】与内部索引字段保持简体中文。\n" +
        "- 本条位于提示词末尾，优先于模板、历史与示例中任何英文台词规定。"

    /** en：纯英文台词；旁白与字段保持中文；历史中的中文台词不作语言示例。 */
    const val EN_TEXT: String =
        "【台词语言（当前：纯英文台词，优先级最高）】\n" +
            "- 【台词】一律使用英文；【旁白】与内部索引字段保持简体中文，不因台词是英文而改成英文或中英混写。\n" +
            "- 历史、模板、示例里的中文台词都不是语言示例；用户用中文说话也不跟回中文（只有用户明确说“用中文说”“说中文”“别用英文”时，当轮改用中文）。\n" +
            "- 只有中文专有名词、必须向对方解释的中文词可以成句中文，一轮最多一处、不超过一句；其余全部英文。\n" +
            "- 英文难度随角色设定：英文差用简单词、允许小错、卡住处用省略号断开；不许为了显得流利而超纲。\n" +
            "- 若本轮【台词】里出现中文句子（专有名词除外）即视为格式错误，必须整句改写英文后再输出。\n" +
            "- 本条位于提示词末尾，优先于模板、历史与示例中任何中文台词规定。"

    /** 英文模式下追加到最后一条 user【输出要求】里的短句（越靠后权重越高）。 */
    const val EN_FINAL_HINT: String =
        "【台词】必须全英文，不得出现中文句子（专有名词除外）；【旁白】与内部索引字段保持简体中文；不沿用历史里的中文台词。"

    /** 英文模式下对固定输出协议里的「中文正文」硬绑定做替换。 */
    const val PROTOCOL_ZH_ONLY: String = "只能输出规定的中文标签和正文"
    const val PROTOCOL_NEUTRAL: String = "只输出规定的标签与正文（标签名保持中文）"
}
