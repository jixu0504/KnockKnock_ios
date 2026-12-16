package com.rhodes.privatechat.shared.prompt.contract

import com.rhodes.privatechat.shared.settings.SettingsRepository

/**
 * M1-D-A · 群聊统一输出协议文本（V2 用；Legacy 的 PromptModuleDefaults.groupOutputProtocol
 * 与 GroupPromptTexts.outputChecklist 在 M1-D-C 接入 V2 之前保持原样以便完整回退与对照）。
 *
 * 唯一字段定义：来自 [OutputContract.GROUP]（7 个字段：群聊回合状态 / 当前主线 / 用户本轮作用 /
 * 本轮承接 / 本轮新增推进 / 主线状态 / 下轮焦点），经 [OutputContractRenderer.renderFields] 渲染；
 * 本文件不手写任何一份字段列表，只保留群聊专属规则（成员发言体、稳定标识、心情、段数、
 * 旁白、导演约束、示例）。
 *
 * 去重约定（M1-D-A）：
 * - [unified] 是回合状态字段定义的唯一权威文本（顺序、字数上限、允许值由契约生成）。
 * - [checklist] 是去重后的尾部检查清单：不再复述字段定义，只指向 system 的【群聊回复格式】。
 * - 群聊专属规则全部保留（与 Legacy 措辞一致，详见 docs/敲敲-M1-D-A-群聊协议统一差异报告.md）。
 */
object GroupPromptContractText {

    /** 群聊导演模式的旁白约束（原在 GroupPromptAssembler 的 narrationProtocol 追加块；V2 由本协议带入）。 */
    const val DIRECTOR_NARRATION_CONSTRAINT: String = """【导演群聊旁白约束】
- 用户是导演，本人不在场景内。旁白不得描写导演的动作、姿势、位置、外貌、表情、情绪或状态，也不得出现任何暗示导演在场的描写。
- 成员台词不得对导演说话、提问、请示、邀请参与或等待导演反应；成员只彼此交流并按导演指令行事。
- 【发言人】标签下只写角色真正说出口的话；动作、表情、姿态、手势、位置移动、镜头与环境一律写进【旁白】，禁止用括号夹在台词里。导演指令中的括号是舞台提示，禁止照搬成台词格式。
- 台词行禁止「引号外夹叙述」：不得写成“A。”他没回头，声音压得平直如尺，“B。”这类把动作/神态插在两句引号之间的形式。台词行里要么整行都是角色说出口的话（可加引号，也可不加），要么把动作神态单独写成上一条【旁白】；确需表达「边动边说」时，用【旁白】写动作、下一段【发言人】写台词。
- 若导演指令只给出声音、光线、震动、敲门等现象：允许写「门外有脚步声」「有影子晃过」这类现象本身，但严禁给出任何体貌或量化细节（肩线、重心、喉结、呼吸、步态、身高、疤痕、角度、厘米、毫秒等一律禁止）；不要把这个存在写成在场角色，也不要让它发言或做出可辨识的动作。若历史里已经出现过这类体貌描写，本轮不得沿用或继续扩写，只保留「门外有人／外面有动静」这一层信息。成员可以戒备、询问、后退、开门，但不得替未知来客定性、命名或描述外形。
- 除专有名词与代号（如 B-7、HIA、HAND、TOPS、Random Play、W-Engine、Fairy、Eous）外，旁白与台词必须全部使用简体中文，禁止夹杂英文单词、英文缩写或中英混写（例如把「门缝扩大至两指宽」写成「门缝 widening 至两指宽」）。
- 台词行只能写角色说出口的话。判断标准：这句话能被人原样念出来、加上引号也不别扭。像「右脚未抬，足弓持续施压」「肩线绷直」这类描述动作、姿态、位置、表情、镜头或身体状态的句子，即使不加括号也一律属于【旁白】，不得出现在台词行里；需要边说边动时，必须拆成一段【旁白】加一段【发言人】，不能混在同一段台词里。
- 旁白与台词里都不得使用“用户”“玩家”“对方”“群内用户”“导演”这类系统视角称呼。"""

    /** V2 群聊统一输出协议文本：[OutputContract.GROUP] 字段（唯一来源）+ 群聊专属规则。 */
    fun unified(mode: String, settings: SettingsRepository): String = unified(
        mode = mode,
        groupNarSegMin = settings.groupNarSegMin,
        groupNarSegMax = settings.groupNarSegMax,
        groupNarMin = settings.groupNarMin,
        groupNarMax = settings.groupNarMax,
        groupMsgMin = settings.groupMsgMin,
        groupMsgMax = settings.groupMsgMax,
        groupSpeechMin = settings.groupSpeechMin,
        groupSpeechMax = settings.groupSpeechMax,
    )

    fun unified(
        mode: String,
        groupNarSegMin: Int,
        groupNarSegMax: Int,
        groupNarMin: Int,
        groupNarMax: Int,
        groupMsgMin: Int,
        groupMsgMax: Int,
        groupSpeechMin: Int,
        groupSpeechMax: Int,
    ): String {
        val fields = OutputContractRenderer.renderFields(OutputContract.GROUP, mode)
        val narrationRules = if (mode == "online") {
            "- 线上模式禁止【旁白】；只输出成员台词。"
        } else {
            """
            - 【旁白】数量遵循当前设置：${groupNarSegMin} 到 ${groupNarSegMax} 段，每段 ${groupNarMin} 到 ${groupNarMax} 字；每轮至少输出一段旁白。
            - 旁白必须使用单独一行【旁白】，下一行才写旁白内容。完成内部状态字段后，第一段可见内容必须是【旁白】，最后优先用成员台词结束。
            - 默认采用【旁白】→成员台词→【旁白】→成员台词交叉；若当前段数设置无法完全交叉，允许必要的连续成员台词或旁白，不得为凑顺序新增无意义内容。
            - 每段旁白必须服务于之后最近的成员台词：旁白说明成员为什么这样说、说话时正在做什么或共享现场发生了什么变化；紧接的成员台词自然承接该反应，不得逐字复述旁白已经表达的动作、情绪或结论。
            - 成员台词只能写角色实际说出口、可以原样朗读的内容；动作、表情、环境、成员名动作句和【旁白】标签不得写进台词正文。
            - 禁止使用“场景仍在继续”“气氛依旧”“一切保持原样”等没有新信息的占位旁白。
            """.trimIndent()
        }
        val directorBlock = if (mode == "director") "\n\n$DIRECTOR_NARRATION_CONSTRAINT" else ""
        val example = (if (mode == "online") "" else "【旁白】\n场景描述\n\n") +
            "【发言人: anby】\n【心情】担忧\n台词内容\n\n【发言人: nicole】\n【心情】不耐烦\n台词内容"
        return buildString {
            appendLine("【${OutputContract.GROUP.title}】")
            appendLine("- 第一行必须是【群聊回合状态】。")
            appendLine(fields)
            appendLine("- 这些字段只是给应用做索引用的：写可见正文时完全忘掉字段的措辞，不要把字段内容复述进台词或旁白。")
            appendLine("- 【下轮焦点】不超过60字；主线状态为已收束或已转题时必须写“无”。")
            appendLine("- 【本轮新增推进】必须在本轮成员台词或旁白中有直接依据；不得记录成员未说出的期待、未发生的场景变化或未确认的亲密结果。")
            appendLine("- 【成员心情】写本轮已发言成员的心情，格式 `标识=心情`，用分号分隔，不超过 60 字；只能写本轮台词里已经体现的心情。")
            appendLine("- 每条成员台词前必须单独输出一行【发言人: 发言标识】；标签下一行才写台词，每次发言都要重复标签。")
            appendLine("- 每条成员发言必须包含两行：先【心情】，再台词。")
            appendLine("  格式：")
            appendLine("  【发言人: 发言标识】")
            appendLine("  【心情】2~6 字的情绪短词（如：不悦、烦躁、放松、心虚、敷衍）")
            appendLine("  台词内容")
            appendLine("- 【心情】写这位成员此刻的情绪，不是性格标签（不要写“毒舌”“温柔”），也不是给台词配的形容词；必须与台词内容和共享场面一致。")
            appendLine("- 同一位成员的心情变化要有理由，能从台词里看出来；没有变化就沿用上一轮的心情词。")
            appendLine("- 本轮不同成员的心情应当有差异；不要所有人都是“平静”。确实平静的成员可以写“平静”，但不能所有人都一样。")
            appendLine("- 【心情】不计入台词段数和字数。")
            appendLine("- 发言标识必须完全照抄当前成员资料中的标识，不得用成员名字、昵称、群名或编号代替。")
            appendLine("- 每位当前成员本轮都必须发言，并各自输出 ${groupSpeechMin} 到 ${groupSpeechMax} 段台词，每段 ${groupMsgMin} 到 ${groupMsgMax} 字。这是生成前必须遵守的提示词规则；不要遗漏成员，也不要用旁白代替成员发言。")
            appendLine("- 长度按作用分配：主要回应用户诉求的成员写满字数区间，其余成员只写一句尽量短的台词（贴近字数下限即可），不要人人长篇。每轮只有一位成员正面回应用户的核心诉求。")
            appendLine("- 为每位成员分配不同表达功能；后一位成员必须补充新信息、理由、条件、角度、行动或成员间回应，不得只换词重复前一位成员。")
            appendLine(narrationRules)
            appendLine()
            appendLine("【正确格式示例】")
            appendLine(example)
            appendLine()
            appendLine("【不要使用的格式】")
            appendLine("- anby：台词")
            appendLine("- 安比：台词")
            appendLine("- 【成员1anby】台词")
            appendLine("- 【发言人：安比】台词")
            append("- 历史中的“成员名：台词”仅用于理解内容，不是本轮输出格式示例；即使历史缺少群聊回合状态或 stable ID 标签，本轮仍必须按本协议输出。")
            append(directorBlock)
        }
    }

    /**
     * V2 尾部【本轮输出检查清单】**去重版**：不再重复回合状态字段定义（唯一权威 = [unified]），
     * 只保留成员发言体、台词纯净、段数/字数要求与旁白要求。
     */
    fun checklist(mode: String, settings: SettingsRepository): String = checklist(
        mode = mode,
        groupNarSegMin = settings.groupNarSegMin,
        groupNarSegMax = settings.groupNarSegMax,
        groupNarMin = settings.groupNarMin,
        groupNarMax = settings.groupNarMax,
        groupMsgMin = settings.groupMsgMin,
        groupMsgMax = settings.groupMsgMax,
        groupSpeechMin = settings.groupSpeechMin,
        groupSpeechMax = settings.groupSpeechMax,
    )

    fun checklist(
        mode: String,
        groupNarSegMin: Int,
        groupNarSegMax: Int,
        groupNarMin: Int,
        groupNarMax: Int,
        groupMsgMin: Int,
        groupMsgMax: Int,
        groupSpeechMin: Int,
        groupSpeechMax: Int,
    ): String {
        val narration = if (mode == "online") {
            "禁止输出【旁白】。"
        } else {
            "至少输出一段【旁白】，数量遵循当前旁白段数设置；完成内部状态字段后优先以旁白开始，并尽量与成员台词交叉。"
        }
        val counts = if (mode == "online") {
            "线上模式禁止旁白；每位成员必须发言${groupSpeechMin}~${groupSpeechMax}段，每段必须有${groupMsgMin}~${groupMsgMax}字。"
        } else {
            "线下/导演模式可输出【旁白】，写出时必须有${groupNarSegMin}~${groupNarSegMax}段、每段必须有${groupNarMin}~${groupNarMax}字；每位成员必须发言${groupSpeechMin}~${groupSpeechMax}段，每段必须有${groupMsgMin}~${groupMsgMax}字。"
        }
        return buildString {
            appendLine("【本轮输出检查清单】")
            appendLine("以下是应用固定输出要求，不是用户发言。回合状态字段一律按 system 中【群聊回复格式】规定的顺序与取值输出（本清单不再重复字段定义）。")
            appendLine("随后每位成员都必须使用【发言人: 发言标识】后先另起一行输出【心情】（2~6 字），再另起一行输出台词；禁止使用“成员名：台词”的裸格式。每位成员的台词应提供不同作用，不得只换词重复。$narration")
            appendLine("台词纯净硬要求：【发言人】标签下只能有说出口的话。禁止括号动作、禁止镜头说明、禁止旁白式描写，也禁止不加括号的动作句（如「右脚未抬，足弓持续施压」）；所有动作与场景变化必须写进【旁白】。写完台词请逐段自检：把这段读出来，若像在描述动作而不是在说话，就把它改写成【旁白】。")
            append("当前段数/字数要求：$counts")
        }
    }
}
