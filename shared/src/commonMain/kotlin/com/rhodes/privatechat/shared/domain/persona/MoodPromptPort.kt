package com.rhodes.privatechat.shared.domain.persona

/**
 * 情绪状态注入端口（0.7.0 §1.5）——与 [com.rhodes.privatechat.shared.domain.plf.PlfPromptPort] 同一套设计：
 *
 * - 组装器（commonMain）不持有 DB / settings；
 * - 默认 [NONE] 返回 [MoodPromptBlock.NONE]（label=CALM、两块文本为空）→ **system 逐字节零变化**；
 * - 生产接线在 appleMain（[MoodRuntime]），单测可塞假实现。
 *
 * 实现必须自行吞掉所有异常（状态读失败绝不影响本轮生成）。
 */
fun interface MoodPromptPort {

    /** 取当轮的情绪注入块。 */
    fun block(request: MoodPromptRequest): MoodPromptBlock

    companion object {
        /** 未接线 / 关闭：恒不注入（零行为变化）。 */
        val NONE: MoodPromptPort = MoodPromptPort { MoodPromptBlock.NONE }
    }
}

/** 一次注入请求的最小信息。 */
data class MoodPromptRequest(
    val operatorId: String,
    val mode: String = "online",
    /** 亲密阶段（由 intimacy 映射：陌生/熟络/亲近/恋人）；空则不出。 */
    val relationStage: String = "",
    /** 身份关系（静态，operators.userRelation）：妹妹/上司/恋人…；空则不出。与 [relationStage] 可以并存不一致。 */
    val identityRelation: String = "",
)

/**
 * 当轮注入块。
 *
 * @param label 当前情绪档位——组装器据此查「有效字数表」（[MoodPresentation.effectiveLimits]）
 * @param stateBlock `【此刻状态】`（应用算好的事实；不含数值/倒计时）
 * @param presentationBlock `【怎么表现】`（查表现规则 v0.1；只有非 CALM 才有）
 */
data class MoodPromptBlock(
    val label: MoodLabel = MoodLabel.CALM,
    val stateBlock: String = "",
    val presentationBlock: String = "",
    /** 0.7.0 · 统一人格：性格观察块【她的性格】（T31 采集的 traits 注入回来）；空则不出。 */
    val traitsBlock: String = "",
) {
    companion object {
        val NONE = MoodPromptBlock()
    }
}

/**
 * 模型 `【情绪】` 上报的接收端口（0.7.0 §1.4）。
 *
 * 引擎（commonMain）解析出 [MoodReport] 后调这里；默认 [NONE] 什么也不做（关闭时零行为变化）。
 * 生产实现在 appleMain（[com.rhodes.privatechat.shared.iosbridge.MoodRuntime]）：读状态 → tick → applyReport → 落库 + 记流水。
 * 实现必须自行吞掉所有异常（情绪更新失败绝不影响本轮回复）。
 */
fun interface MoodReportSink {

    /** @param messageId 本轮回复消息 id（可能为 0，用于流水审计） */
    fun onReport(operatorId: String, report: MoodReport, sessionId: String, messageId: Long)

    companion object {
        val NONE: MoodReportSink = MoodReportSink { _, _, _, _ -> }
    }
}
