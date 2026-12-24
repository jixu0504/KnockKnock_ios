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
            【线上可见内容规则】
            线上模式仍然必须先输出上述字段，但禁止输出【旁白】；状态标签不是台词，不能省略。
            正文至少有一段【台词】，可按自然停顿分成多段。标签只标记实际片段；完整自然的一句话或一段连续表达不要为了增加气泡而拆开。
            """.trimIndent()
        } else {
            """
            【可见内容组织】
            线下与导演模式可按情境选择只写【台词】、只写【旁白】，或自然组合两者；顺序与数量由当前互动决定，不设旁白/台词比例，也不要求末段必须是台词。
            只有能补充互动信息的可见动作、位置或场景变化才写【旁白】。说话内容只写进【台词】；一个标签对应一个自然片段，片段数量不代表需要扩写。
            每个标签片段在应用中单独显示。不要为增加气泡、凑段数或达到字数拆开完整自然表达；也不要添加无意义动作、重复细节或无依据的场景变化。
            """.trimIndent()
        }
        return """
            【${OutputContract.PRIVATE.title}】
            - 只能输出规定的中文标签和正文，不要输出 JSON、Markdown、代码块、解释或额外前缀。
            - 禁止输出任何 HTML/XML 标签，包括 <br>、<br/>、</br>、<p>、</p>、<div>、</div>；段落之间只使用普通换行。
            $fields
            - 即使本轮没有明显变化，也必须填写全部字段：状态填写“保持原状”或当前持续动作；心情填写最接近的情绪；位置沿用最近已确认位置，没有依据时填写“位置未明确”；其余字段按实际填写，不得省略；没有未收束事项时写“无”。
            - 线上正文只用【台词】；线下与导演模式可按本轮情境用【台词】、【旁白】或两者自然组合。
            $layout
            - 若旧模板或自定义协议中写有每轮必须旁白、固定段数、动作开头/台词结尾、交叉或配对，这些仅适用于历史格式；本协议优先，当前轮不要求采用任何一种组合。
            - 输出片段要有独立表达意义；不为了格式完整而复制固定的旁白与台词组合。
            - 不要输出任何未定义标签或标签外解释。
        """.trimIndent()
    }

    /** 自定义模板路径：用户自定义表达补充 + 应用固定统一输出协议（只有一份字段定义）。 */
    fun customTemplateProtocol(customTagProtocol: String, mode: String, settings: SettingsRepository): String =
        "【用户自定义表达补充】\n$customTagProtocol\n\n【应用固定输出协议，必须优先遵守】\n${unified(mode, settings)}"
}
