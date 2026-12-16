package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.domain.chat.MoodPromptPort
import com.rhodes.privatechat.shared.domain.chat.MoodReportSink
import com.rhodes.privatechat.shared.domain.persona.IntimacyRule
import com.rhodes.privatechat.shared.domain.persona.MoodEvent
import com.rhodes.privatechat.shared.domain.persona.MoodImpulse
import com.rhodes.privatechat.shared.domain.persona.MoodLabel
import com.rhodes.privatechat.shared.domain.persona.MoodPresentation
import com.rhodes.privatechat.shared.domain.persona.MoodReport
import com.rhodes.privatechat.shared.domain.persona.MoodState
import com.rhodes.privatechat.shared.domain.persona.MoodStateMachine
import com.rhodes.privatechat.shared.domain.persona.TraitNote
import com.rhodes.privatechat.shared.domain.persona.UserEmotionTrigger
import com.rhodes.privatechat.shared.settings.SettingsRepository

/**
 * 0.7.1 人格系统运行时（appleMain 宿主接线）。
 *
 * 两个出口：
 *  - [systemBlock]：每轮拼 prompt 前被 [PrivatePromptAssembler] 调用 ——
 *      1) 先跑时间衰减（落库）；
 *      2) **本地情绪触发判断** [UserEmotionTrigger.judge]：用户这句话是不是在伤人 / 在哄她 →
 *         直接喂状态机（不依赖模型自报），同一条消息只算一次（重试不重复计）；
 *      3) 输出【此刻状态】+【怎么表现】+（有触发时）【本轮情绪触发】。
 *  - [onReport]：引擎回复落库后被调 —— 模型自报的【情绪】信号（强度/起因/挂账）。
 *      若本轮已被本地判定接管（system 里已经带了【本轮情绪触发】），_ignore_ 模型自报，避免同轮计两次。
 *
 * 总开关：`settings.personaSystemEnabled`（默认 true；关掉 = 两个出口都停，system 逐字节回 0.6.0）。
 */
internal class MoodRuntime(
    dbWrapper: DatabaseWrapper,
    private val settings: SettingsRepository,
    private val now: () -> Long = { kotlinx.datetime.Clock.System.now().toEpochMilliseconds() },
) : MoodPromptPort, MoodReportSink {

    private val db = dbWrapper.database

    /** 每会话最近一次判定：userText → impulse（同一轮重复 build prompt 不重复施加）。 */
    private val lastImpulseBySession = mutableMapOf<String, Pair<String, MoodImpulse?>>()
    /** 本地判定命中过（有触发提示）的会话：模型自报忽略一次。 */
    private val ruleTurnBySession = mutableSetOf<String>()

    override fun systemBlock(operatorId: String, sessionId: String, mode: String, userText: String): String {
        if (!settings.personaSystemEnabled) return ""
        return runCatching {
            val t = now()
            var state = load(operatorId) ?: MoodState(operatorId = operatorId)

            // 1) 时间衰减
            val ticked = MoodStateMachine.tick(state, t)
            if (ticked.state != state) persist(ticked.state, ticked.events, sessionId, "", "app")
            state = ticked.state

            // 2) 本地情绪触发判断（同一文本只判一次；重复 build prompt 不重复施加）
            val text = userText.trim()
            val cached = lastImpulseBySession[sessionId]
            val impulse: MoodImpulse? = if (text.isEmpty()) {
                null
            } else if (cached != null && cached.first == text) {
                cached.second
            } else {
                val judged = UserEmotionTrigger.judge(text)
                lastImpulseBySession[sessionId] = text to judged
                if (judged != null) {
                    val trans = MoodStateMachine.applyReport(
                        state,
                        MoodReport(intensity = judged.intensity, cause = judged.cause, tab = judged.tab),
                        t,
                    )
                    persist(trans.state, trans.events, sessionId, "", "rule")
                    state = trans.state
                    ruleTurnBySession.add(sessionId)
                }
                judged
            }

            // 3) 渲染：状态 + 怎么表现 + 本轮情绪触发（有才出）
            val identity = runCatching {
                db.operatorsQueries.getOperator(operatorId).executeAsOneOrNull()?.userRelation.orEmpty()
            }.getOrDefault("")
            val traits = runCatching {
                db.operatorTraitsQueries.selectTraitsByOwner(operatorId, 5L).executeAsList().map { row ->
                    TraitNote(
                        kind = row.kind,
                        situation = row.situation,
                        behavior = row.behavior,
                        evidence = row.evidence,
                        seenCount = row.seenCount.toInt(),
                        lastSeenAt = row.lastSeenAt,
                    )
                }
            }.getOrDefault(emptyList())
            listOf(
                MoodPresentation.stateBlock(state, relationStage = "", identityRelation = identity),
                MoodPresentation.presentationBlock(state.label, online = mode == "online"),
                MoodPresentation.traitsBlock(traits),
                UserEmotionTrigger.promptHint(impulse),
            ).filter { it.isNotBlank() }.joinToString("\n\n")
        }.getOrDefault("")
    }

    override fun onReport(operatorId: String, intensity: Int, cause: String, tab: Boolean, sessionId: String, messageId: Long) {
        if (!settings.personaSystemEnabled) return
        // 0.7.1 好感度：每条成功回复按本轮本地情绪判定给好感加减（每天净增封顶）
        runCatching { applyIntimacy(operatorId, lastImpulseBySession[sessionId]?.second) }
        // 本轮本地判定已命中（system 已带【本轮情绪触发】）→ 模型自报不再重复计
        if (ruleTurnBySession.remove(sessionId)) return
        runCatching {
            val t = now()
            val before = load(operatorId) ?: MoodState(operatorId = operatorId)
            val trans = MoodStateMachine.applyReport(before, MoodReport(intensity = intensity, cause = cause, tab = tab), t)
            persist(trans.state, trans.events, sessionId, messageId.toString(), "model")
        }
    }

    /**
     * 0.7.1：按本轮判定给好感加减（0..100），并累计「今日净增」到 `intimacy_daily_<op>`
     * （排行页好感列读的就是这个键；`intimacy_date_<op>` 存日期，跨天清零）。
     */
    private fun applyIntimacy(operatorId: String, impulse: MoodImpulse?) {
        val row = db.operatorsQueries.getOperator(operatorId).executeAsOneOrNull() ?: return
        val today = kotlinx.datetime.Clock.System.now().toString().take(10)
        val dateKey = "intimacy_date_$operatorId"
        val dailyKey = "intimacy_daily_$operatorId"
        val daily = if (settings.getString(dateKey, "") == today) settings.getInt(dailyKey, 0) else 0
        val current = row.intimacy.toInt()
        val (next, _, nextDaily) = IntimacyRule.apply(current, impulse, daily)
        settings.putString(dateKey, today)
        settings.putInt(dailyKey, nextDaily)
        if (next != current) db.operatorsQueries.updateIntimacy(next.toLong(), operatorId)
    }

    private fun load(operatorId: String): MoodState? {
        val row = db.operatorStateQueries.selectState(operatorId).executeAsOneOrNull() ?: return null
        return MoodState(
            operatorId = row.operatorId,
            label = MoodLabel.fromWire(row.moodLabel) ?: MoodLabel.CALM,
            intensity = row.moodIntensity.toInt(),
            cause = row.moodCause,
            setAt = row.moodSetAt,
            tab = row.moodTab != 0L,
            escalationCandidate = MoodLabel.fromWire(row.escalationCandidate) ?: MoodLabel.CALM,
            escalationStreak = row.escalationStreak.toInt(),
            updatedAt = row.updatedAt,
        )
    }

    private fun persist(state: MoodState, events: List<MoodEvent>, sessionId: String, messageId: String, source: String) {
        db.operatorStateQueries.insertState(
            operatorId = state.operatorId,
            moodLabel = state.label.wire,
            moodIntensity = state.intensity.toLong(),
            moodCause = state.cause,
            moodSetAt = state.setAt,
            moodTab = if (state.tab) 1L else 0L,
            escalationCandidate = state.escalationCandidate.wire,
            escalationStreak = state.escalationStreak.toLong(),
            updatedAt = state.updatedAt,
        )
        val t = now()
        events.forEach { e ->
            db.operatorStateQueries.insertEvent(
                operatorId = state.operatorId,
                at = t,
                kind = e.kind,
                fromLabel = e.fromLabel.wire,
                toLabel = e.toLabel.wire,
                intensity = e.intensity.toLong(),
                cause = e.cause,
                sessionId = sessionId,
                messageId = messageId,
                source = source,
            )
        }
    }
}
