package com.rhodes.privatechat.shared.prompt.engine

/**
 * Prompt 段的语义分类（用于报告展示与后续按类控制预算；M1-B 不做按类裁剪策略）。
 */
enum class PromptCategory {
    FOUNDATION, PERSONA, SCENE, BEHAVIOR, STATE, RELATIONSHIP, MEMORY, IMPRESSION, KNOWLEDGE, VOICE, USER, OUTPUT
}

/**
 * 组装上下文：M1-B 只做基础设施，**不**接入任何业务装配逻辑。
 * 段内容由调用方通过 [values] 传入（M1-C 由旧装配器 / 模板 / 记忆等填充），
 * 启用条件可读 [flags]。
 */
data class PromptAssemblyContext(
    val type: String,
    val mode: String,
    val values: Map<String, String> = emptyMap(),
    val flags: Map<String, Boolean> = emptyMap(),
    /** M2-F-06：安全关联元数据（session/turn/mode/auto/temp）；不进入 Prompt 正文与 report.toText()。 */
    val correlation: PromptAssemblyCorrelation? = null,
) {
    fun value(key: String): String = values[key].orEmpty()

    fun flag(key: String): Boolean = flags[key] ?: false
}

/** 内容提供者：给定上下文返回本段内容；空串 = 本段没有内容（会被跳过，原因 empty）。 */
fun interface PromptSegmentContent {
    fun content(context: PromptAssemblyContext): String
}

/** 启用条件：返回 false 时本段被跳过（原因 condition_false）。 */
fun interface PromptSegmentCondition {
    fun test(context: PromptAssemblyContext): Boolean

    companion object {
        val ALWAYS: PromptSegmentCondition = PromptSegmentCondition { true }
    }
}

/**
 * 一个语义段的静态定义（注册用）。
 *
 * @param id 唯一语义 ID（如 `app.foundation`、`memory.context`）
 * @param category 语义分类
 * @param priority 升序拼接顺序（数值小的在前）
 * @param type 适用聊天类型（"private" / "group"；null = 全部）
 * @param modes 适用模式（online/offline/director；null = 全部模式）
 * @param required 核心段：预算不足时不得被丢弃、也不得被截断
 * @param maxChars 单段字符预算（字符数，不是 token）
 * @param dependsOn 依赖的段 ID 列表（依赖段必须已纳入，否则本段以 missing_dependency 跳过）
 * @param source 来源标记（builtin / template / memory / impression / custom ...）
 * @param condition 启用条件
 * @param description 给报告/调试用的一句人话
 */
data class PromptSegmentSpec(
    val id: String,
    val category: PromptCategory,
    val priority: Int,
    val type: String? = null,
    val modes: Set<String>? = null,
    val required: Boolean = false,
    val maxChars: Int? = null,
    val dependsOn: List<String> = emptyList(),
    val source: String = "builtin",
    val condition: PromptSegmentCondition = PromptSegmentCondition.ALWAYS,
    val description: String = "",
)

/** 注册表里的一条记录：定义 + 内容提供者。 */
data class RegisteredSegment(
    val spec: PromptSegmentSpec,
    val content: PromptSegmentContent,
)

/** 组装结果里的一个段（含是否纳入、跳过原因、截断字符数）。 */
data class PromptSegment(
    val spec: PromptSegmentSpec,
    val content: String,
    val included: Boolean,
    val skipReason: String? = null,
    val trimmedChars: Int = 0,
)
