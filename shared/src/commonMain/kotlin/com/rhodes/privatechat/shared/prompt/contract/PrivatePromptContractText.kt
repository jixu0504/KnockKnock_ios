package com.rhodes.privatechat.shared.prompt.contract

import com.rhodes.privatechat.shared.settings.SettingsRepository

/**
 * Prompt Engine V2 私聊统一输出协议文本（唯一的字段定义来自 [OutputContract.PRIVATE]，经
 * [OutputContractRenderer] 渲染；本文件只补充「非字段定义」的排版/写作约束与示例）。
 *
 * 与 0.6.0 的 Legacy 文本差异（M1-C 差异报告逐条列出）：
 * - Legacy 默认路径同时存在 4 字段（buildDefaultTagProtocol）与 10 字段（尾部【输出要求】）两份协议；
 *   V2 只注入本文件这一份 10 字段协议，尾部【输出要求】降为指向本协议的指针（[TAIL_POINTER]）。
 * - 字段列表、顺序、字数上限、枚举允许值全部由 OutputContract 生成，不再手写在协议文本里。
 */
object PrivatePromptContractText {

    /** V2 尾部【输出要求】消息：只指向 system 里的统一协议，不再重复定义字段。 */
    const val TAIL_POINTER: String =
        "【输出要求】\n严格按 system 消息里【私聊回复格式】规定的字段顺序输出全部字段，再输出可见内容；字段只写短词组，不要写成句子。"

    fun unified(mode: String, settings: SettingsRepository): String = unified(
        mode = mode,
        diaSegMin = settings.diaSegMin,
        diaSegMax = settings.diaSegMax,
        diaMin = settings.diaMin,
        diaMax = settings.diaMax,
        narSegMin = settings.narSegMin,
        narSegMax = settings.narSegMax,
        narMin = settings.narMin,
        narMax = settings.narMax,
    )

    fun unified(
        mode: String,
        diaSegMin: Int,
        diaSegMax: Int,
        diaMin: Int,
        diaMax: Int,
        narSegMin: Int,
        narSegMax: Int,
        narMin: Int,
        narMax: Int,
    ): String {
        val fields = OutputContractRenderer.renderFields(OutputContract.PRIVATE, mode)
        val layout = if (mode == "online") {
            """
            【线上台词数量与标签规则】
            线上模式仍然必须先输出上述字段，但禁止输出【旁白】；状态标签不是台词，不能省略。
            线上模式只能输出【台词】，不得输出【旁白】。本轮必须输出${diaSegMin}~${diaSegMax}段台词，每段${diaMin}~${diaMax}字。
            这里的一段台词就是应用中的一条独立聊天消息、一个独立气泡，不是同一气泡中的换行、空行、编号或两个自然段。
            每一段台词前必须单独输出一次【台词】标签；有N段台词就必须有N个【台词】标签。每个标签后只能写一段正文；下一段台词必须重新写【台词】标签。
            禁止在同一个【台词】标签下用空行、换行或多个自然段来凑段数。
            正确格式示例（2段）：【台词】第一段内容。【台词】第二段内容。
            """.trimIndent()
        } else {
            """
            【段落数量、标签与编排规则】
            本轮必须输出${narSegMin}~${narSegMax}段【旁白】，每段${narMin}~${narMax}字；还必须输出${diaSegMin}~${diaSegMax}段【台词】，每段${diaMin}~${diaMax}字。
            每一段【旁白】或【台词】都是应用中的一个独立展示段。每段前必须单独写对应标签；有N段旁白就写N次【旁白】，有D段台词就写D次【台词】。每个标签后只能写一段正文，禁止用空行、换行、编号或多个自然段伪装成多段。
            先满足本轮设置的旁白数量和台词数量，再安排顺序。第一段应为【旁白】，最后一段必须为【台词】。
            除非本轮只有一段旁白，否则优先采用【旁白】→【台词】→【旁白】→【台词】的交叉顺序。
            不得为了凑段数无故换地点、切换时间、制造新事件或重复同一动作和同一句话。
            """.trimIndent()
        }
        val exampleContent = if (mode == "online") {
            "- 【台词】那、那你跟我来吧……但是不许笑我。"
        } else {
            "- 【旁白】角色攥紧手里的木盒，视线躲闪了一下。\n- 【台词】那、那你跟我来吧……但是不许笑我。"
        }
        return """
            【${OutputContract.PRIVATE.title}】
            - 只能输出规定的中文标签和正文，不要输出 JSON、Markdown、代码块、解释或额外前缀。
            - 禁止输出任何 HTML/XML 标签，包括 <br>、<br/>、</br>、<p>、</p>、<div>、</div>；段落之间只使用普通换行。
            $fields
            - 即使本轮没有明显变化，也必须填写全部字段：状态填写“保持原状”或当前持续动作；心情填写最接近的情绪；位置沿用最近已确认位置，没有依据时填写“位置未明确”；其余字段按实际填写，不得省略；没有未收束事项时写“无”。
            - 【旁白】写第三人称的可见动作、环境或即时场景变化；【台词】写角色实际说出口或发送给用户的话。至少一条【台词】。
            $layout
            - 完整格式示例（仅模仿标签、顺序和写法，不要照抄示例剧情）：
            - 【状态】整理木盒
            - 【心情】害羞
            - 【位置】帐篷内
            - 【私聊回合状态】
            - 【当前主线】用户想去角色房间
            - 【用户本轮作用】邀请
            - 【本轮承接】用户提出想去角色房间
            - 【本轮新增推进】角色同意带用户进去
            - 【主线状态】继续
            - 【未收束事项】进入房间后
            $exampleContent
            - 不要输出任何未定义标签或标签外解释。
        """.trimIndent()
    }

    /** 自定义模板路径：用户自定义表达补充 + 应用固定统一输出协议（只有一份字段定义）。 */
    fun customTemplateProtocol(customTagProtocol: String, mode: String, settings: SettingsRepository): String =
        "【用户自定义表达补充】\n$customTagProtocol\n\n【应用固定输出协议，必须优先遵守】\n${unified(mode, settings)}"
}
