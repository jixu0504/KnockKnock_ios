package com.rhodes.privatechat.shared.domain.chat

/**
 * 0.7.1 人格系统 · 每轮【情绪】信号的上报出口（默认 [NONE]：不接线时零行为变化）。
 *
 * 引擎在回复落库后调用；实现方（appleMain 的 MoodRuntime）把它交给 MoodStateMachine.applyReport。
 * 只传原始信号（强度/起因/挂账），不传 MoodReport 对象层——保持 commonMain 域之间低耦合。
 */
fun interface MoodReportSink {
    fun onReport(operatorId: String, intensity: Int, cause: String, tab: Boolean, sessionId: String, messageId: Long)

    companion object {
        val NONE: MoodReportSink = MoodReportSink { _, _, _, _, _, _ -> }
    }
}
