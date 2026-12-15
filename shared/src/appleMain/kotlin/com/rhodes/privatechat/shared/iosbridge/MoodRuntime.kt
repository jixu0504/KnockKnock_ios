package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.domain.memory.MemoryDiagnostics
import com.rhodes.privatechat.shared.domain.persona.MoodLabel
import com.rhodes.privatechat.shared.domain.persona.MoodPromptBlock
import com.rhodes.privatechat.shared.domain.persona.MoodPromptPort
import com.rhodes.privatechat.shared.domain.persona.MoodPromptRequest
import com.rhodes.privatechat.shared.domain.persona.MoodPresentation
import com.rhodes.privatechat.shared.domain.persona.MoodReport
import com.rhodes.privatechat.shared.domain.persona.MoodReportSink
import com.rhodes.privatechat.shared.domain.persona.MoodState
import com.rhodes.privatechat.shared.domain.persona.MoodStateMachine
import com.rhodes.privatechat.shared.domain.persona.MoodStateStore
import com.rhodes.privatechat.shared.domain.persona.TraitNote
import kotlinx.datetime.Clock

/**
 * 0.7.0 人格系统 v1 · 情绪状态运行时（appleMain 生产接线）。
 *
 * 同时实现两个端口：
 *  - [MoodPromptPort]：拼 prompt 前取「此刻状态 + 怎么表现」（读状态 → 按时间衰减 → 变了就落库）
 *  - [MoodReportSink]：模型回完一轮后，把 `【情绪】` 上报交给状态机（升级/降级/挂账）
 *
 * 所有入口都吞异常（情绪失败绝不影响聊天）。时间戳默认 [Clock.System]；测试可注入 now。
 */
class MoodRuntime(
    dbWrapper: DatabaseWrapper,
    /** 总开关（settings.moodSystemEnabled）；关闭时 block 返回 NONE、report 直接忽略。 */
    private val enabled: () -> Boolean = { true },
    private val nowProvider: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : MoodPromptPort, MoodReportSink {

    private val store = MoodStateStore(dbWrapper.database)
    private val db = dbWrapper.database

    override fun block(request: MoodPromptRequest): MoodPromptBlock = runCatching {
        if (!enabled()) return@runCatching MoodPromptBlock.NONE
        val now = nowProvider()
        // 0.7.0 · 统一人格：性格观察（T31 采的 traits）先读出来；没有状态行也照样能注入性格
        val traitsBlock = MoodPresentation.traitsBlock(loadTraits(request.operatorId))
        val current = store.load(request.operatorId)
            ?: return@runCatching MoodPromptBlock(traitsBlock = traitsBlock)
        // 纯时间衰减（挂账时 tick 内部不动）；衰减跨档 → 落库 + 记流水
        val ticked = MoodStateMachine.tick(current, now)
        if (ticked.state != current) {
            store.save(ticked.state)
            ticked.events.forEach { store.recordEvent(request.operatorId, it, now, source = "app") }
            logTransition("衰减", request.operatorId, current, ticked.state)
        }
        val state = ticked.state
        if (state.label == MoodLabel.CALM && state.intensity <= 0 && !state.tab &&
            request.relationStage.isBlank() && request.identityRelation.isBlank()) {
            return@runCatching MoodPromptBlock(traitsBlock = traitsBlock)
        }
        MoodPromptBlock(
            label = state.label,
            stateBlock = MoodPresentation.stateBlock(state, request.relationStage, request.identityRelation),
            presentationBlock = MoodPresentation.presentationBlock(state.label, online = request.mode == "online"),
            traitsBlock = traitsBlock,
        )
    }.getOrElse { MoodPromptBlock.NONE }

    /** 读该角色的性格观察（operator_traits；异常/空表都返回空表）。 */
    private fun loadTraits(operatorId: String): List<TraitNote> = runCatching {
        db.operatorTraitsQueries.selectTraitsByOwner(operatorId).executeAsList().map { row ->
            TraitNote(
                kind = row.kind, situation = row.situation, behavior = row.behavior, evidence = row.evidence,
                seenCount = row.seenCount.toInt(), lastSeenAt = row.lastSeenAt,
            )
        }
    }.getOrDefault(emptyList())

    override fun onReport(operatorId: String, report: MoodReport, sessionId: String, messageId: Long) {
        runCatching {
            if (!enabled()) return@runCatching
            val now = nowProvider()
            val current = store.load(operatorId) ?: MoodState(operatorId = operatorId)
            val ticked = MoodStateMachine.tick(current, now)
            val applied = MoodStateMachine.applyReport(ticked.state, report, now)
            store.save(applied.state)
            (ticked.events + applied.events).forEach { event ->
                store.recordEvent(
                    operatorId = operatorId,
                    event = event,
                    at = now,
                    sessionId = sessionId,
                    messageId = messageId.toString(),
                    source = "model",
                )
            }
            if (applied.state != ticked.state) logTransition("上报", operatorId, ticked.state, applied.state, sessionId)
        }
    }

    /** 诊断 / 自检用：读当前状态（先按时间衰减）。 */
    fun currentState(operatorId: String): MoodState? = runCatching {
        val now = nowProvider()
        val current = store.load(operatorId) ?: return@runCatching null
        val ticked = MoodStateMachine.tick(current, now)
        if (ticked.state != current) store.save(ticked.state)
        ticked.state
    }.getOrNull()

    /** 修复事件（留给"和解"链路调用；M3/M4 接线）。 */
    fun repair(operatorId: String, reduceTo: Int? = null) {
        runCatching {
            val now = nowProvider()
            val current = store.load(operatorId) ?: return@runCatching
            val out = MoodStateMachine.repair(current, now, reduceTo = reduceTo)
            store.save(out.state)
            out.events.forEach { store.recordEvent(operatorId, it, now, source = "app") }
            if (out.state != current) logTransition("修复", operatorId, current, out.state)
        }
    }

    /**
     * T41 诊断日志：只记录「状态迁移」（情绪/强度/挂账/起因），**绝不写聊天正文**。
     * 走 MemoryDiagnostics 的 sink（与记忆诊断同一个日志通道，见 AppLog）。
     */
    private fun logTransition(source: String, operatorId: String, from: MoodState, to: MoodState, sessionId: String = "") {
        runCatching {
            val who = operatorId.take(24)
            val cause = to.cause.replace(Regex("\\s+"), " ").take(20)
            MemoryDiagnostics.log(
                "Mood",
                "[$source] $who ${from.label.wire}(${from.intensity})→${to.label.wire}(${to.intensity})" +
                    " 挂账=${if (to.tab) "是" else "否"} 起因=${cause.ifBlank { "-" }}" +
                    (if (sessionId.isNotBlank()) " 会话=$sessionId" else "")
            )
        }
    }

}
