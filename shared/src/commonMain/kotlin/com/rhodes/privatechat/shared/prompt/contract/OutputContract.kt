package com.rhodes.privatechat.shared.prompt.contract

/**
 * 输出协议字段类型。
 *
 * - [TEXT] 自由文本（受 [OutputField.maxChars] 限制）。
 * - [ENUM] 只允许 [OutputField.allowedValues] 里的值；无法识别时回退到 [OutputField.defaultValue]。
 * - [MARKER] 只有标签、没有值的小节头（例如【私聊回合状态】【群聊回合状态】）。
 */
enum class OutputFieldType { TEXT, ENUM, MARKER }

/**
 * 输出协议里的一个字段（单一权威定义：渲染与解析都从这里取）。
 *
 * @param id 稳定标识（代码里引用用，不会出现在 Prompt 文本里）
 * @param label 中文标签，模型输出里的 `【label】`
 * @param required 10 字段格式里是否必须输出（解析时不强制；缺失走 [defaultValue]）
 * @param maxChars 值截断长度（null = 不截断）
 * @param defaultValue 缺失或非法时的安全默认值（不得是编造的剧情）
 * @param allowedValues [OutputFieldType.ENUM] 的允许取值
 * @param legacyOnly 仅属于 0.6.0 四字段旧格式的字段（兼容解析用；新协议不再要求）
 * @param description 渲染到 Prompt 里的一句说明
 */
data class OutputField(
    val id: String,
    val label: String,
    val type: OutputFieldType,
    val required: Boolean = true,
    val maxChars: Int? = null,
    val defaultValue: String = "",
    val allowedValues: List<String> = emptyList(),
    val legacyOnly: Boolean = false,
    val description: String = "",
)

/**
 * 一套聊天模式的输出协议定义（字段、顺序、默认值、允许值、可见内容起始标签）。
 */
data class OutputContract(
    val id: String,
    val title: String,
    val fields: List<OutputField>,
    /** 可见内容的起始标签（字段块只出现在这些标签之前；之后的类似标签文本一律不当作字段）。 */
    val contentLabels: List<String> = listOf("旁白", "台词", "台詞"),
    /** 可见内容起始标签前缀（群聊的 `【发言人: 标识】`）。 */
    val contentLabelPrefixes: List<String> = emptyList(),
) {
    /** 有值的字段（排除 MARKER）。 */
    val valueFields: List<OutputField> get() = fields.filter { it.type != OutputFieldType.MARKER }

    /** 10 字段格式要求的字段（不含 legacyOnly）。 */
    val contractFields: List<OutputField> get() = fields.filter { !it.legacyOnly }

    val labels: List<String> get() = fields.map { it.label }

    fun fieldById(id: String): OutputField? = fields.firstOrNull { it.id == id }

    fun fieldByLabel(label: String): OutputField? = fields.firstOrNull { it.label == label }

    companion object {
        const val PRIVATE_ID = "private"
        const val GROUP_ID = "group"

        // 字段 id
        const val ID_STATE = "state"
        const val ID_MOOD = "mood"
        const val ID_LOCATION = "location"
        const val ID_TURN_HEADER = "turnHeader"
        const val ID_THREAD_TOPIC = "threadTopic"
        const val ID_USER_TURN_TYPE = "userTurnType"
        const val ID_TURN_ANCHOR = "turnAnchor"
        const val ID_TURN_ADVANCE = "turnAdvance"
        const val ID_THREAD_STATUS = "threadStatus"
        const val ID_TURN_UNRESOLVED = "turnUnresolved"
        const val ID_CONTINUITY_BRIEF = "continuityBrief"
        const val ID_GROUP_TURN_HEADER = "groupTurnHeader"
        const val ID_NEXT_FOCUS = "nextFocus"

        val PRIVATE_USER_TURN_TYPES: List<String> = listOf(
            "提问", "情绪表达", "邀请", "亲密邀约", "亲密接触", "成人互动请求",
            "确认", "拒绝", "选择", "补充", "转题", "不明",
        )
        val PRIVATE_THREAD_STATUSES: List<String> = listOf("继续", "等待用户", "已收束", "已转题", "不确定")

        val GROUP_USER_TURN_TYPES: List<String> = listOf(
            "提问", "情绪表达", "邀请", "亲密邀约", "亲密接触", "成人互动请求",
            "确认", "拒绝", "选择", "补充", "转题", "无用户发言", "不明",
        )
        val GROUP_THREAD_STATUSES: List<String> = listOf("继续", "等待用户", "已收束", "已转题")

        /**
         * 私聊输出协议（10 字段）。
         * 旧 0.6.0 四字段格式【状态】【心情】【位置】【本轮简述】仍可解析：
         * [ID_CONTINUITY_BRIEF] 为 legacyOnly 字段；其余缺失字段取各自 defaultValue。
         */
        val PRIVATE: OutputContract = OutputContract(
            id = PRIVATE_ID,
            title = "私聊回复格式",
            fields = listOf(
                OutputField(ID_STATE, "状态", OutputFieldType.TEXT, maxChars = 10, description = "角色正在进行的动作、姿势或互动状态"),
                OutputField(ID_MOOD, "心情", OutputFieldType.TEXT, maxChars = 5, description = "角色当前最主要的情绪"),
                OutputField(ID_LOCATION, "位置", OutputFieldType.TEXT, maxChars = 10, description = "角色当前所在地点、可辨认位置或线上状态"),
                OutputField(ID_TURN_HEADER, "私聊回合状态", OutputFieldType.MARKER, description = "回合状态小节头"),
                OutputField(ID_THREAD_TOPIC, "当前主线", OutputFieldType.TEXT, maxChars = 20, description = "当前正在处理的主线"),
                OutputField(ID_USER_TURN_TYPE, "用户本轮作用", OutputFieldType.ENUM, maxChars = 6, defaultValue = "不明", allowedValues = PRIVATE_USER_TURN_TYPES, description = "用户这一轮对主线起到的作用"),
                OutputField(ID_TURN_ANCHOR, "本轮承接", OutputFieldType.TEXT, maxChars = 20, description = "本轮承接的用户内容"),
                OutputField(ID_TURN_ADVANCE, "本轮新增推进", OutputFieldType.TEXT, maxChars = 20, description = "本轮可见内容中已经体现的新增量"),
                OutputField(ID_THREAD_STATUS, "主线状态", OutputFieldType.ENUM, maxChars = 6, defaultValue = "继续", allowedValues = PRIVATE_THREAD_STATUSES, description = "当前主线的状态"),
                OutputField(ID_TURN_UNRESOLVED, "未收束事项", OutputFieldType.TEXT, maxChars = 20, description = "当前主线中仍待回应或确认的事项"),
                OutputField(ID_CONTINUITY_BRIEF, "本轮简述", OutputFieldType.TEXT, maxChars = 160, legacyOnly = true, description = "0.6.0 四字段旧协议的简述字段（仅兼容解析）"),
            ),
        )

        /** 群聊输出协议（群聊回合状态 7 标签）。 */
        val GROUP: OutputContract = OutputContract(
            id = GROUP_ID,
            title = "群聊回复格式",
            fields = listOf(
                OutputField(ID_GROUP_TURN_HEADER, "群聊回合状态", OutputFieldType.MARKER, description = "群聊回合状态小节头"),
                OutputField(ID_THREAD_TOPIC, "当前主线", OutputFieldType.TEXT, maxChars = 20, description = "当前正在处理的主线"),
                OutputField(ID_USER_TURN_TYPE, "用户本轮作用", OutputFieldType.ENUM, maxChars = 6, defaultValue = "不明", allowedValues = GROUP_USER_TURN_TYPES, description = "用户这一轮对主线起到的作用"),
                OutputField(ID_TURN_ANCHOR, "本轮承接", OutputFieldType.TEXT, maxChars = 20, description = "本轮承接的用户内容"),
                OutputField(ID_TURN_ADVANCE, "本轮新增推进", OutputFieldType.TEXT, maxChars = 20, description = "本轮可见内容中已经体现的新增量"),
                OutputField(ID_THREAD_STATUS, "主线状态", OutputFieldType.ENUM, maxChars = 6, defaultValue = "继续", allowedValues = GROUP_THREAD_STATUSES, description = "当前主线的状态"),
                OutputField(ID_NEXT_FOCUS, "下轮焦点", OutputFieldType.TEXT, maxChars = 60, defaultValue = "无", description = "下一轮值得接住的焦点"),
            ),
            contentLabels = listOf("旁白"),
            contentLabelPrefixes = listOf("发言人"),
        )

        fun byId(id: String): OutputContract? = when (id) {
            PRIVATE_ID -> PRIVATE
            GROUP_ID -> GROUP
            else -> null
        }
    }
}
