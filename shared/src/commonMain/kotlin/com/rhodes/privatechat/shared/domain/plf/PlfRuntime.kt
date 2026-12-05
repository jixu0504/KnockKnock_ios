package com.rhodes.privatechat.shared.domain.plf

import kotlinx.datetime.Clock

/**
 * PLF 运行时门面（commonMain）：把「存储 + 设置源」收成一个可注入对象，
 * 供 4 个生成表面（私聊/群聊/动态/自动消息）与反馈闭环共用。
 *
 * - 实现 [PlfPromptPort]：生成前检索一段紧凑块（开关关闭 / 无画像 → 空串，零行为变化）。
 * - 实现 [PlfFeedbackPort]：用户否掉上一版时记 reject，并触发 PLF 层降权。
 *
 * 配置（[PlfConfig]）每次调用都从 settings 读取，因此**设置页改开关/阈值后无需重建对象**；
 * [PlfProfileService] 构造本身只是包一层（无 IO），按需创建。
 *
 * 全部方法同步；Bridge / 组装器在后台线程调用。
 */
class PlfRuntime(
    val store: PlfStore,
    private val settings: PlfSettingsSource,
) : PlfPromptPort, PlfFeedbackPort {

    private val feedbackLoop = PlfFeedbackLoop(store)

    fun config(): PlfConfig = PlfConfig.from(settings).sanitized()

    fun isEnabled(surface: PlfSurface): Boolean {
        val cfg = config()
        return cfg.enabled && cfg.surfaceEnabled(surface)
    }

    /** 每次按当前 settings 新建（config 变化即生效）。 */
    fun service(): PlfProfileService = PlfProfileService(store, config())

    /** 生成前检索；任何异常都降级为空块（绝不影响本轮生成）。 */
    override fun systemSuffix(request: PlfPromptRequest): String {
        if (request.operatorId.isBlank()) return ""
        val cfg = config()
        if (!cfg.enabled || !cfg.surfaceEnabled(request.surface)) return ""
        return runCatching {
            PlfProfileService(store, cfg).retrieveFor(
                operatorId = request.operatorId,
                motive = request.motive,
                text = request.text,
                persona = request.persona,
                surface = request.surface,
                factsPresent = request.factsPresent,
            ).text
        }.getOrDefault("")
    }

    /** 反 AI 味评估（纯规则）。 */
    fun evaluate(text: String): PlfReplyEvaluation = PlfReplyEvaluator.evaluate(text)

    /** 记录一次评估反馈（软命中：记录但不阻断；硬命中失败后也会调用）。 */
    fun recordEvaluation(
        operatorId: String,
        surface: PlfSurface,
        previousReply: String,
        nextReply: String,
        evaluation: PlfReplyEvaluation,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): PlfFeedbackLoop.Outcome {
        if (operatorId.isBlank()) return PlfFeedbackLoop.Outcome(0, emptyList())
        val keys = (evaluation.hardKeys + evaluation.allKeys).distinct()
        return runCatching {
            feedbackLoop.recordReject(operatorId, surface, previousReply, nextReply, keys, nowMs)
        }.getOrDefault(PlfFeedbackLoop.Outcome(0, emptyList()))
    }

    /** [PlfFeedbackPort]：聊天侧重新生成 / 撤回时调用。 */
    override fun onReplyRejected(
        operatorId: String,
        surface: PlfSurface,
        previousReply: String,
        nextReply: String,
    ) {
        if (operatorId.isBlank()) return
        if (!isEnabled(surface)) return
        val evaluation = runCatching { evaluate(previousReply) }.getOrDefault(PlfReplyEvaluation())
        recordEvaluation(operatorId, surface, previousReply, nextReply, evaluation)
    }

    /** 生成后评估 + 记录（动态/自动消息用；返回评估结果供硬失败重试判定）。 */
    fun evaluateAndRecord(
        operatorId: String,
        surface: PlfSurface,
        text: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): PlfReplyEvaluation {
        val evaluation = evaluate(text)
        if (evaluation.findings.isNotEmpty()) {
            recordEvaluation(operatorId, surface, text, "", evaluation, nowMs)
        }
        return evaluation
    }
}
