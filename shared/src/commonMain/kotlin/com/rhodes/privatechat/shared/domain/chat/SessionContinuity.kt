package com.rhodes.privatechat.shared.domain.chat

/**
 * 选择新私聊时的连续性语义。
 *
 * 这是纯策略契约，不创建会话、不复制数据库行，也不改变现有时间线 epoch。
 * 调用方仍需用现有 SessionRepository、MemoryV2 和 ConversationTimeline 完成实际装配。
 */
enum class SessionContinuityMode {
    /** 清新的剧情和场景；只使用角色基础人设与当前回合证据。 */
    NEW_SCENE,

    /** 新剧情，但继承同一角色已经完成且仍有权限的长期认识。 */
    INHERIT_LONG_TERM,

    /** 继续原会话的消息、未完成场景和会话级记忆。 */
    CONTINUE_ORIGINAL,
}

data class SessionContinuityRequest(
    val mode: SessionContinuityMode,
    val operatorId: String,
    val targetSessionId: String,
    /** 继承或延续时的来源私聊；NEW_SCENE 必须为空。 */
    val sourceSessionId: String? = null,
)

/**
 * 供会话创建入口和 Prompt/Memory 装配层共同使用的最小计划。
 * `inheritLongTerm` 只表示允许查询同角色长期认识，不代表把所有记录直接塞入 Prompt。
 */
data class SessionContinuityPlan(
    val mode: SessionContinuityMode,
    val operatorId: String,
    val targetSessionId: String,
    val historySessionId: String?,
    val inheritLongTerm: Boolean,
    val includeCompletedSharedExperiences: Boolean,
    val preserveSourcePermissions: Boolean,
    val preserveRevocations: Boolean,
    val crossOperatorSharingAllowed: Boolean = false,
) {
    /** 当前计划是否允许使用另一个角色的私密经历。 */
    val isCrossOperatorSafe: Boolean get() = !crossOperatorSharingAllowed
}

object SessionContinuityPlanner {
    fun plan(request: SessionContinuityRequest): SessionContinuityPlan {
        require(request.operatorId.isNotBlank()) { "operatorId 不能为空" }
        require(request.targetSessionId.isNotBlank()) { "targetSessionId 不能为空" }
        when (request.mode) {
            SessionContinuityMode.NEW_SCENE ->
                require(request.sourceSessionId.isNullOrBlank()) { "全新剧情不能带来源会话" }
            SessionContinuityMode.INHERIT_LONG_TERM,
            SessionContinuityMode.CONTINUE_ORIGINAL ->
                require(!request.sourceSessionId.isNullOrBlank()) { "该连续性语义需要来源会话" }
        }
        val source = request.sourceSessionId?.trim()?.takeIf { it.isNotEmpty() }
        return when (request.mode) {
            SessionContinuityMode.NEW_SCENE -> SessionContinuityPlan(
                mode = request.mode,
                operatorId = request.operatorId.trim(),
                targetSessionId = request.targetSessionId.trim(),
                historySessionId = null,
                inheritLongTerm = false,
                includeCompletedSharedExperiences = false,
                preserveSourcePermissions = true,
                preserveRevocations = true,
            )
            SessionContinuityMode.INHERIT_LONG_TERM -> SessionContinuityPlan(
                mode = request.mode,
                operatorId = request.operatorId.trim(),
                targetSessionId = request.targetSessionId.trim(),
                // Do not copy the source transcript into a new scene.
                historySessionId = null,
                inheritLongTerm = true,
                includeCompletedSharedExperiences = true,
                preserveSourcePermissions = true,
                preserveRevocations = true,
            )
            SessionContinuityMode.CONTINUE_ORIGINAL -> SessionContinuityPlan(
                mode = request.mode,
                operatorId = request.operatorId.trim(),
                targetSessionId = request.targetSessionId.trim(),
                historySessionId = source,
                inheritLongTerm = true,
                includeCompletedSharedExperiences = true,
                preserveSourcePermissions = true,
                preserveRevocations = true,
            )
        }
    }
}
