package com.rhodes.privatechat.shared.domain.plf

/**
 * 生成前 PLF 注入端口（4 个表面的唯一注入抽象）。
 *
 * 为什么用端口而不是直接依赖 [PlfProfileService]：
 * - 私聊/群聊组装器在 commonMain，不持有 DB / settings 存储；
 * - 默认实现 [NONE] 返回空串，**开关关闭 / 未接线时逐字节零变化**；
 * - 生产接线在 appleMain（[PlfRuntime] 包一层 PlfSqlStore + SettingsRepositoryPlfSource），
 *   单测可塞入返回固定块的假实现。
 *
 * 实现必须自行吞掉所有异常（画像读失败绝不影响本轮生成）。
 */
fun interface PlfPromptPort {

    /** 返回要追加到 system 尾部的紧凑块文本；空串 = 不追加。 */
    fun systemSuffix(request: PlfPromptRequest): String

    companion object {
        /** 未接线 / 关闭：恒不注入（零行为变化）。 */
        val NONE: PlfPromptPort = PlfPromptPort { "" }
    }
}

/** 一次注入请求（4 个表面共用的最小信息集）。 */
data class PlfPromptRequest(
    /** 学习对象 = 角色（operator）；玩家发言只作为上下文事实。 */
    val operatorId: String,
    /** 本轮表达动机（私聊取当前 turn 类型 / 动态取 inferMotive 结果 / 主动消息为空）。 */
    val motive: String = "",
    /** 本轮上下文文本（用户发言 / 动态引导 / 最近对话）。 */
    val text: String = "",
    /** 角色人设（用于情境兜底，不写入画像）。 */
    val persona: String = "",
    val surface: PlfSurface = PlfSurface.PRIVATE,
    /** 本轮是否有可依据的事实（记忆/历史）；false 时必要性闸门可放行「极短/不说」。 */
    val factsPresent: Boolean = true,
)

/**
 * 反馈端口（Phase 6 闭环）：聊天/动态/自动消息侧只负责上报「上一版被否」，降权逻辑在 PLF 层。
 *
 * 默认 [NONE] 不做任何事（关闭时零行为变化）。
 */
fun interface PlfFeedbackPort {

    /**
     * 用户对上一版回复不满意（重新生成 / 撤回 / 分段撤回 / 投递失败）。
     *
     * @param previousReply 被否的上一版文本（评估器据此定位命中的负向特征）
     * @param nextReply 新版文本（没有则空串）
     */
    fun onReplyRejected(
        operatorId: String,
        surface: PlfSurface,
        previousReply: String,
        nextReply: String,
    )

    companion object {
        val NONE: PlfFeedbackPort = PlfFeedbackPort { _, _, _, _ -> }
    }
}
