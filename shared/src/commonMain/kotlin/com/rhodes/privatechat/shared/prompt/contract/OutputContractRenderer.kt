package com.rhodes.privatechat.shared.prompt.contract

/**
 * 把 [OutputContract] 渲染成给模型看的「输出字段说明」。
 *
 * 字段名、顺序、默认值、允许值、长度上限全部来自 [OutputContract]（单一权威定义）；
 * 本文件不持有任何字段文案副本，也不解析模型回复。
 */
object OutputContractRenderer {

    /**
     * 只渲染「字段说明」部分（不含可见内容提示）。
     * @param mode online / offline / director（当前字段说明不区分模式，保留给后续扩展）
     */
    fun renderFields(contract: OutputContract, @Suppress("UNUSED_PARAMETER") mode: String): String = buildString {
        val chain = contract.contractFields.joinToString("") { "【${it.label}】" }
        appendLine("- 只能输出规定的中文标签和正文，不输出 JSON、Markdown、代码块、解释或额外前缀。")
        appendLine("- 必须先依次输出$chain，每个标签恰好一次，不能省略、合并或调换顺序。")
        appendLine("- 字段只写词组，不要写成句子；写完字段后才输出可见内容。")
        for (f in contract.contractFields) {
            if (f.type == OutputFieldType.MARKER) continue
            val parts = buildList {
                if (f.description.isNotBlank()) add(f.description)
                if (f.maxChars != null) add("不超过${f.maxChars}字")
                if (f.type == OutputFieldType.ENUM && f.allowedValues.isNotEmpty()) {
                    add("只能为：${f.allowedValues.joinToString("、")} 之一")
                }
            }
            appendLine("- 【${f.label}】${parts.joinToString("，")}。")
        }
    }.trimEnd()

    /** 可见内容起始说明（按模式：online 只有台词，其余有旁白+台词）。 */
    fun renderContentIntro(contract: OutputContract, mode: String): String = when (contract.id) {
        OutputContract.PRIVATE_ID -> if (mode == "online") {
            "完成上述字段后，只输出【台词】，不得输出【旁白】。"
        } else {
            "完成上述字段后，才按情境输出可见正文，使用【旁白】或【台词】标记实际片段，数量和顺序自由。"
        }
        OutputContract.GROUP_ID -> "完成上述字段后，才输出群聊可见内容（【旁白】或成员发言）。"
        else -> "完成上述字段后，才输出可见内容。"
    }

    /** 字段说明 + 可见内容起始说明，合起来是一段可用的输出协议说明。 */
    fun render(contract: OutputContract, mode: String): String =
        "【${contract.title}】\n${renderFields(contract, mode)}\n${renderContentIntro(contract, mode)}"
}
