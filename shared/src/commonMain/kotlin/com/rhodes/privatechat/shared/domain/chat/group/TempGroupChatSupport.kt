package com.rhodes.privatechat.shared.domain.chat.group

import com.rhodes.privatechat.shared.domain.chat.ChatStore
import com.rhodes.privatechat.shared.model.ChatMessage
import com.rhodes.privatechat.shared.model.ChatSession
import com.rhodes.privatechat.shared.model.OfflineModeResponse
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.serialization.json.Json

/**
 * 0.4.3 R4「临时群聊（偶遇）」的域支持（**零 schema 变更**）。
 *
 * 数据模型完全复用既有列：
 * - 会话 id 前缀 `tmpgroup_<uuid>`（既有群 `group_*`、私聊 `session_*`，三者互不重叠）；
 * - `chat_sessions.members` 逗号分隔 operatorId，**约定第一位 = 锚点角色（同行角色）**；
 * - `chat_sessions.rules` 写偶遇场景描述（纯文本，UI 可直接展示）；
 * - `chat_sessions.mode` 固定 `director`（用户是场外导演，不可切换）；
 *   `operatorName` = `偶遇 · <锚点角色名>`。
 *
 * 本文件只提供：id/成员约定、成员私聊背景采集（**只读**消息与记忆表）、
 * `TEMP_GROUP_PRIVATE_CONTEXT` 提示词块渲染。不新增表、不改既有 prompt 模板、不写任何记忆表。
 */
object TempGroupIds {

    /** 临时群聊会话 id 前缀（与 `group_` 严格区分：既有群聊路径不得命中本前缀）。 */
    const val PREFIX: String = "tmpgroup_"

    fun isTempGroup(sessionId: String): Boolean = sessionId.startsWith(PREFIX)

    /** `members` 列 → operatorId 列表（保持存储顺序，去重；锚点恒在首位）。 */
    fun memberIds(members: String): List<String> =
        members.split(',').map { it.trim() }.filter { it.isNotBlank() }.distinct()

    /** 锚点（同行）角色 = members 第一位；空群返回空串。 */
    fun anchorOperatorId(members: String): String = memberIds(members).firstOrNull().orEmpty()

    /** 把锚点提到首位并去重（`createTempGroup` 的落库顺序）。 */
    fun orderedMemberIds(anchorOperatorId: String, memberOperatorIds: List<String>): List<String> =
        (listOf(anchorOperatorId.trim()) + memberOperatorIds.map { it.trim() })
            .filter { it.isNotBlank() }
            .distinct()

    /**
     * 生成 `tmpgroup_<uuid>`（UUID v4 形态：8-4-4-4-12 小写十六进制）。
     * 不用平台 UUID：Kotlin/Native + 模拟器 + 测试三方一致，且便于单测用正则断言前缀与形态。
     */
    fun newSessionId(random: kotlin.random.Random = kotlin.random.Random.Default): String {
        val hex = "0123456789abcdef"
        fun block(size: Int): String = buildString(size) {
            repeat(size) { append(hex[random.nextInt(16)]) }
        }
        val variant = "89ab"[random.nextInt(4)]
        return PREFIX + listOf(
            block(8),
            block(4),
            "4" + block(3),
            "$variant" + block(3),
            block(12),
        ).joinToString("-")
    }
}

/** 单个临时群成员的私聊背景快照（渲染输入；不含任何敏感字段，只有可见台词/摘要/关系等级）。 */
data class TempGroupMemberPrivateSnapshot(
    val name: String,
    val isAnchor: Boolean,
    /** 最近私聊可见文本（已格式化「我：…／角色名：…」并截断 ≤ [TempGroupPromptTexts.MAX_PRIVATE_MESSAGE_CHARS]）。 */
    val privateMessages: List<String>,
    /** 短期记忆摘要（1 条，已拍平+截断；空串表示无）。 */
    val memorySummary: String,
    /** 关系等级（亲密/熟悉/认识/初识/陌生，可带 userRelation 备注）。 */
    val relationshipLevel: String,
)

/**
 * `TEMP_GROUP_PRIVATE_CONTEXT` 提示词块：**仅** `tmpgroup_` 会话注入。
 *
 * 既有 `group_` 群聊路径不引用本对象，因此 47 件金样与既有群聊提示词逐字节不变。
 *
 * 语义（计划书 §4.3 + 需求方 0.4.3 修正 2/3）：
 * - 临时群聊**固定导演模式**：用户是导演，在场外指导，本身不在场景内、不作为角色出场；
 * - 本块是「相遇场景构建器」：成员把场景演出来（环境/动作/神态/彼此对白），不对导演说话；
 * - 有私聊往来的成员认得导演，只能通过行动、旁白与彼此对白体现（不得对镜头喊话）；
 * - 私聊隐私没有硬禁令，改为「分寸感」：成员自行判断哪些可提、哪些点到为止、哪些不该说出口。
 */
object TempGroupPromptTexts {

    /** 块首（块标识 = `TEMP_GROUP_PRIVATE_CONTEXT`；与 GROUP_* 占位符命名风格一致）。 */
    const val TEMP_GROUP_PRIVATE_CONTEXT: String = "【临时群聊 · 相遇场景（导演场外指导）】"

    /** 每位成员最近私聊条数上限（计划书 §4.3：最近 3 条）。 */
    const val MAX_PRIVATE_MESSAGES: Int = 3

    /** 单条私聊消息截断上限（计划书 §4.3：各截 ≤120 字）。 */
    const val MAX_PRIVATE_MESSAGE_CHARS: Int = 120

    /** 短期记忆摘要截断上限（只取 1 条）。 */
    const val MAX_MEMORY_CHARS: Int = 100

    /**
     * 0.4.3 修正（需求方）：临时群成员**由用户自行决定**，不再区分「同行角色 / 偶遇角色」，
     * 因此不再输出「（与你同行）」这类标注 —— 所有成员一视同仁，只有「有无私聊往来」的区别。
     * 常量保留（置空）以兼容既有测试/调用方的引用。
     */
    const val ANCHOR_TAG: String = ""

    /** 渲染完整块；`members` 为空或全部无信息时仍渲染规则（保证临时群一定有该约束）。 */
    fun render(members: List<TempGroupMemberPrivateSnapshot>, userNickname: String = ""): String {
        val sb = StringBuilder()
        sb.append(TEMP_GROUP_PRIVATE_CONTEXT).append('\n')
        sb.append("本群用于搭建角色之间的相遇/偶遇场景。导演（用户）在场外给出场景与指令，")
            .append("你的任务是把场景演出来：环境、动作、神态、彼此之间的对白，而不是对导演说话。\n")
        sb.append("以下是各位成员与导演之间的私聊近况，仅用于把握各自的处境与分寸，不必点破来源：\n")
        members.forEach { sb.append(memberLine(it)).append('\n') }
        sb.append("规则：\n")
        sb.append("1. 有私聊往来的成员必须「认得」导演，可自然延续之前的称呼/话题/情绪，不得假装初次见面；")
            .append("用户不在场时，这种关系只能通过行动、旁白与成员彼此之间的对白体现，不得对导演说话或向导演喊话；\n")
        sb.append("2. 无往来的成员按陌生人处理；\n")
        sb.append("3. 保持偶遇现场感：场景由本群 rules 描述，成员之间可能互不相识；\n")
        sb.append("4. 每个成员对「与导演之间的私聊内容」有自己的分寸：根据私聊内容的私密程度与当下场景")
            .append("（谁在场、场合是否公开），自行判断哪些可以自然提起、哪些只适合点到为止、哪些不该说出口；")
            .append("不要机械回避，也不要当众抖隐私。")
        return sb.toString()
    }

    /** 单个成员行（`- 名字（与你同行）：最近私聊 … ｜ 与导演的关系：… ｜ 相关记忆：…`）。 */
    fun memberLine(member: TempGroupMemberPrivateSnapshot): String {
        val head = "- ${member.name}："
        if (member.privateMessages.isEmpty()) {
            return head + "无私人往来（初次见面）"
        }
        val parts = mutableListOf<String>()
        parts += "最近私聊：" + member.privateMessages.joinToString("｜") { "「$it」" }
        parts += "与导演的关系：${member.relationshipLevel.ifBlank { "陌生" }}"
        if (member.memorySummary.isNotBlank()) parts += "相关记忆：${member.memorySummary}"
        return head + parts.joinToString(" ｜ ")
    }

    /** 截断到 ≤ [max] 字符（超长以「…」收尾且总长不超过 max）。 */
    fun clip(text: String, max: Int): String {
        if (max <= 0) return ""
        val normalized = flatten(text)
        if (normalized.length <= max) return normalized
        return normalized.take(max - 1) + "…"
    }

    /** 折行/多空白 → 单行（提示词块按行渲染，避免破坏成员行结构）。 */
    fun flatten(text: String): String = text.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        .replace(Regex("[ \\t]{2,}"), " ").trim()
}

/**
 * 临时群聊的**导演框架**（需求方 0.4.3 修正 4）。
 *
 * 既有 `group_` 导演模式的固定文案里硬编码了「用户在场外／不在场」。临时群聊沿用 `director` 模式，
 * 但语义是「用户是否在场由每一条导演指令决定」——两者冲突。这里集中处理：
 * 1) [PRESENCE_BLOCK] 追加「在场/不在场由指令判定」的三情形说明；
 * 2) [foundation] 提供临时群专属的群聊回复原则（不预设用户在场状态）；
 * 3) [sanitize] 对**已渲染的临时群 system 文本**做定点替换，把「导演不在场」类硬约束换成条件表述。
 *
 * 这些替换只作用于 `tmpgroup_` 会话；既有 `group_*` 的模板常量与默认模块**逐字不动**（47 件金样零漂移）。
 */
object TempGroupDirectorFrame {

    /** 临时群导演/在场判定块（无论用户在场与否都不预设，按每条指令判定）。 */
    const val PRESENCE_BLOCK: String = """【临时群 · 导演与在场判定】
导演（用户）是否在场，由每一条导演指令的内容决定，不预设：
- 指令描述场景或指挥其他角色（如「让他们两个吵起来」「镜头转向街角」）→ 用户不在场，只作为场外导演；角色之间的对白与行动照常推进，不对用户说话。
- 指令中用户自己进入场景（如「我推开门走进去」「我拉着妮可的手」）→ 用户在场，角色应当把他当作现场的一员：可以直接对他说话、可以被他的动作影响，事件随之发展。
- 两种状态可在同一场里来回切换（用户走出去 = 离场，再进来 = 回场）。
- 用户的消息既可能是导演指令，也可能是用户本人在场景中的言行：先判断是哪一种，再据此推进，不要一律当作场外旁白指令。
本块优先于其他「导演不在场」类说明；冲突时以本块与每条指令的实际内容为准。"""

    /**
     * 临时群专属「群聊回复原则」（替代 `GroupPromptTexts.foundation("director")`）。
     * 保留导演模式的全部硬要求（只让成员发言 / 旁白第三人称 / 名单外角色不得在场 / 系统称呼禁用），
     * 但把「用户不在场」改成「由指令决定」。
     */
    fun foundation(): String = """【群聊回复原则】
- 当前为临时群的相遇场景（导演场外指导）：用户是导演；他本人是否在场景内，由每一条导演指令的内容决定，不预设。
- 只能让当前成员资料中的角色发言，不替导演发言，也不替导演指令之外的角色发言。所有成员围绕同一主线自然回应，不要各自开启无关话题。
- 成员只按导演指令行动：指令给出的地点、时间、人物状态、行动与事件结果视为已发生；指令没写的现场延续上一轮。
- 用户不在场时，成员只彼此交流并按指令演出，不对导演说话、提问或邀请参与；用户在场时，成员应把他当作现场的一员：可以直接对他说话，也可以被他的动作影响。
- 旁白只写当前成员与共享场景中的可见动作、环境或即时变化，使用第三人称，不写内心独白；用户在场时，可按指令写他明确做出的可见动作，但不得补写其表情、内心或未明确的后续动作。
- 旁白只描述当前成员名单中的角色与共享场景；不得在旁白中提及、描写或暗示名单外角色在场、动作或状态。成员台词可在话题自然相关时提及名单外角色，但不得把其写成正在参与本轮互动。
- “用户”“玩家”“群内用户”“对方”“导演”仅是系统说明与上下文标签，严禁出现在成员实际台词、旁白或 @ 称呼中。直接称呼用户时，使用用户昵称、由昵称自然形成的称谓，或符合用户身份设定与关系的称呼；无需每句话都称呼。
- 最近聊天、剧情进展和参考资料用于理解背景；导演本轮消息才是当前需要执行或回应的内容。"""

    /** 临时群的用户输入标签（双重身份：导演指令 / 用户在场景中的言行）。 */
    fun userTurnLabel(userText: String): String =
        "【本轮输入 · 可能是导演指令，也可能是用户在场景中的言行】\n用户：$userText"

    /**
     * 定点替换「导演不在场」类硬约束 → 条件表述。
     *
     * 只做**精确子串**替换（不碰用户自定义模块里的其他文案）；每组替换都带上下文，
     * 命中数不需要计数——弱文本没命中时 [PRESENCE_BLOCK] 仍会明确覆盖，不会出现冲突指令。
     */
    fun sanitize(system: String): String {
        var text = system
        for ((from, to) in REPLACEMENTS) {
            if (text.contains(from)) text = text.replace(from, to)
        }
        return text
    }

    /** 已知「用户不在场」硬编码文本 → 临时群的在场判定表述。 */
    private val REPLACEMENTS: List<Pair<String, String>> = listOf(
        // PromptTemplates.TAG_GROUP_DIRECTOR（金样模板只读，仅在临时群渲染结果上替换）
        "当前为导演群聊：用户是这场戏的导演，本人不在场景里，也不是任何一位在场角色。" to
            "当前为临时群的相遇场景：用户是导演，他本人是否在场景内由每一条导演指令决定，不预设。",
        "用户每一条消息都是导演指令，只用于设定场景、事件、人物状态、行动和结果；它不代表导演本人出现在现场，也不构成场景内任何人物的台词或动作。" to
            "用户每一条消息既可能是导演指令（设定场景、事件、人物状态、行动和结果），也可能是用户本人在场景中的言行；先判断是哪一种，再据此演出。",
        "成员不得把导演当成在场者：不得对导演说话、提问或邀请导演参与，也不得在台词和旁白里描写导演的动作、位置、外貌、情绪或任何在场的痕迹。默认导演在场外，不出现、不被提及。" to
            "用户不在场时，成员只彼此交流：不对导演说话、提问或邀请参与，也不描写导演在场的痕迹；一旦导演指令让用户进入场景，则按在场者处理（可以直接对他说话、可以被他的动作影响）。",
        "内部字段【用户本轮作用】在导演群聊中表示“导演本轮指令的作用”，按最接近的枚举值填写（如补充、转题、不明），不得因此把导演写成在场者。" to
            "内部字段【用户本轮作用】表示本轮输入的作用（如补充、转题、不明）；用户在场时他明确做出的言行同样计入，不得因此凭空补写用户的表情、内心或后续动作。",
        // GroupPromptTexts.foundation("director")（临时群已整体改用 TempGroupDirectorFrame.foundation，这里兜底）
        "- 当前为导演群聊：用户是导演，本身不在场景内，不是在场角色。用户本轮消息是指令，不是在场者的发言。" to
            "- 当前为临时群的相遇场景：用户是导演，本人是否在场景内由每条指令决定，不预设；用户本轮消息可能是指令，也可能是他在场景中的言行。",
        "- 成员不得把导演当成在场者：不得对导演说话、提问或邀请参与；不得在台词与旁白中描写导演的动作、位置、外貌、情绪或在场的任何痕迹。" to
            "- 用户不在场时，成员不得把他当成在场者；用户在场时，成员可以对他说话，但旁白仍只写可见动作与场景变化。",
        // PromptModuleDefaults.behavior("director")（默认行为模块；用户自定义模块同样过一遍）
        "- 当前为导演群聊：用户是导演，本人不在场景内。成员台词都是当面说出口的话；旁白只写当前成员与共享场景中的可见动作、环境或即时变化，使用第三人称。" to
            "- 当前为临时群相遇场景：用户是导演，本人是否在场由导演指令决定。成员台词都是当面说出口的话；旁白只写当前成员、共享场景与用户在场时的可见动作，使用第三人称。",
        "- 不得把导演写成在场者：不接导演的话、不向导演提问、不邀请导演参与，也不在台词与旁白里描写导演的动作、位置、外貌、情绪或在场的痕迹。" to
            "- 用户不在场时只写成员之间的互动，别把导演写进现场；用户在场时，成员可以接他的话、被他的动作影响，但旁白仍只写可见动作与场景变化。",
        // 本组装器追加的【导演群聊旁白约束】前两条
        "- 用户是导演，本人不在场景内。旁白不得描写导演的动作、姿势、位置、外貌、表情、情绪或状态，也不得出现任何暗示导演在场的描写。" to
            "- 用户作为场外导演时，旁白不得描写他的动作、姿势、位置、外貌、表情、情绪或状态；用户进入场景后，只写他本轮明确做出的可见动作，不补写其表情、内心或未明确的后续动作。",
        "- 成员台词不得对导演说话、提问、请示、邀请参与或等待导演反应；成员只彼此交流并按导演指令行事。" to
            "- 用户不在场时，成员台词不得对导演说话、提问、请示、邀请参与或等待导演反应，只彼此交流并按导演指令行事；用户在场时，成员可以对他说话，也可以被他的动作影响。",
        // auto 轮次的导演观察文案
        "导演在场外观察，没有下达新指令；成员按上一条导演指令继续演出。" to
            "导演此刻没有新指令；成员按上一条指令继续推进场景（用户是否在场沿用上一轮判定，不预设）。",
    )
}

/**
 * 临时群成员私聊背景采集器：**只读**既有消息/会话/记忆表，不写任何行。
 *
 * 隐私开关：沿用「私聊回忆」总开关（`memory_inject_private_chat_private_chat`，默认开）。
 * 临时群默认允许「成员私聊背景」，但用户在设置里关掉私聊回忆后本块即整体注入为空（规则也不注入），
 * 与既有两个群聊上下文块的最大区别只在于触发条件（会话 id 前缀）。
 */
class TempGroupPrivateContextBuilder(
    private val store: ChatStore,
    private val extras: GroupChatExtras,
    private val settings: SettingsRepository,
) {

    /** 私聊窗口（DB LIMIT）：留足余量以过滤掉系统/旁白/失败行后仍能凑满 3 条。 */
    private val RECENT_PRIVATE_WINDOW: Long = 16L

    /** 非 `tmpgroup_` 会话恒返回空串（既有 `group_` 路径因此零变化）。 */
    suspend fun build(sessionId: String, session: ChatSession, members: List<Operator>): String {
        if (!TempGroupIds.isTempGroup(sessionId)) return ""
        if (members.isEmpty()) return ""
        if (!settings.isMemoryInjectionAllowed("private_chat", "PRIVATE_CHAT")) return ""
        val anchorId = TempGroupIds.anchorOperatorId(session.members)
        val sessions = runCatching { extras.allSessions() }.getOrDefault(emptyList())
        val snapshots = members.map { member -> snapshot(member, member.id == anchorId, sessions) }
        return TempGroupPromptTexts.render(snapshots)
    }

    private suspend fun snapshot(
        member: Operator,
        isAnchor: Boolean,
        allSessions: List<ChatSession>,
    ): TempGroupMemberPrivateSnapshot {
        val privateSession = resolvePrivateSession(member, allSessions)
        val privateMessages = privateSession?.let { session ->
            // 只取最近一窗（DB 侧 LIMIT，避免每次临时群回合把整条私聊历史读进内存）；
            // `getRecentMessagesSync` 返回**最新在前**，反转后再按时间正序格式化。
            runCatching { store.getRecentMessagesSync(session.id, RECENT_PRIVATE_WINDOW) }.getOrDefault(emptyList())
                .asReversed()
                .mapNotNull { message -> privateMessageLine(message, member) }
                .takeLast(TempGroupPromptTexts.MAX_PRIVATE_MESSAGES)
        }.orEmpty()
        val memorySummary = privateSession?.let { session ->
            runCatching { extras.shortTermSummary(session.id) }.getOrNull()
                ?.content?.takeIf { it.isNotBlank() }
                ?.let { TempGroupPromptTexts.clip(it, TempGroupPromptTexts.MAX_MEMORY_CHARS) }
        }.orEmpty()
        return TempGroupMemberPrivateSnapshot(
            name = member.name,
            isAnchor = isAnchor,
            privateMessages = privateMessages,
            memorySummary = memorySummary,
            relationshipLevel = relationshipLevel(member),
        )
    }

    /** 私聊会话解析：优先稳定 id `session_<operatorId>`，否则按最后消息时间取最近一条。 */
    fun resolvePrivateSession(member: Operator, allSessions: List<ChatSession>): ChatSession? {
        val candidates = allSessions.filter { session ->
            session.operatorId == member.id &&
                !session.id.startsWith("group_") &&
                !TempGroupIds.isTempGroup(session.id) &&
                !session.id.startsWith("__probe_")
        }
        return candidates.firstOrNull { it.id == "session_${member.id}" }
            ?: candidates.maxByOrNull { it.lastTime }
    }

    /** 关系等级：以角色与用户的好感度分档，`userRelation` 有值时作为备注（只读 operators 行）。 */
    fun relationshipLevel(member: Operator): String {
        val tier = when {
            member.intimacy >= 80 -> "亲密"
            member.intimacy >= 50 -> "熟悉"
            member.intimacy >= 20 -> "认识"
            member.intimacy > 0 -> "初识"
            else -> "陌生"
        }
        val relation = TempGroupPromptTexts.flatten(member.userRelation)
        return if (relation.isBlank()) tier else "$tier（$relation）"
    }

    /** 单条私聊消息 → 提示词行；旁白/系统/失败占位一律跳过（避免把 JSON 或内部状态带进群聊）。 */
    private fun privateMessageLine(message: ChatMessage, member: Operator): String? {
        val text = when (message.type) {
            "text" -> message.content
            "ai_json" -> privateVisibleText(message.content)
            "image" -> "[图片]"
            "system", "send_failed", "gift_hidden", "gift_reply_failed" -> ""
            else -> message.content
        }.trim()
        if (text.isBlank()) return null
        val speaker = if (message.isMe) "我" else member.name
        val clipped = TempGroupPromptTexts.clip(text, TempGroupPromptTexts.MAX_PRIVATE_MESSAGE_CHARS)
        if (clipped.isBlank()) return null
        return "$speaker：$clipped"
    }

    /** 私聊回复落库为 `ai_json`（OfflineModeResponse）：只取台词段，忽略旁白与内部状态字段。 */
    private fun privateVisibleText(raw: String): String {
        if (raw.isBlank()) return ""
        val parsed = runCatching { privateJson.decodeFromString<OfflineModeResponse>(raw) }.getOrNull() ?: return ""
        val dialogue = parsed.segments.orEmpty()
            .filter { it.content.isNotBlank() && !it.type.equals("narration", ignoreCase = true) }
            .joinToString(" ") { it.content.trim() }
        return dialogue.ifBlank { parsed.dialogue.trim() }
    }

    private val privateJson = Json { ignoreUnknownKeys = true; isLenient = true }
}