package com.rhodes.privatechat.shared.domain.persona.behavior

import kotlinx.serialization.Serializable

/**
 * M2-D · 语义信号接口（LLM 语义层 → Behavior Engine 的唯一入口）。
 *
 * 设计依据：设计 §7.5（规则 vs 模型）、M2-D 设计 §7。
 *
 * 安全原则：
 * - 语义信号只是**输入提示**，不能指定状态最终值、不能直接写数据库、不能绕过 StateUpdater。
 * - 信号类型/来源/置信度/参数白名单/有效时间全部由 [BehaviorSignalGate] 确定性校验；
 *   未知类型、未知参数、非法值、低置信度（< [BehaviorSignalGate.MIN_CONFIDENCE]）、过期或时间窗口非法一律拒绝并留痕。
 * - 只有白名单规则可以读取已接受的信号并生成 StateProposal；所有提案仍要经过 StateUpdater + Repository。
 * - M2-D 不接入真实 LLM 调用；本文件仅定义接口与确定性门限。
 */

object SignalSources {
    const val LLM = "llm"
    const val RULE = "rule"
    const val SYSTEM = "system"
    val ALL: Set<String> = setOf(LLM, RULE, SYSTEM)
}

object SignalTypes {
    const val USER_INSULT = "user_insult"
    const val USER_APOLOGY = "user_apology"
    const val USER_AFFECTION = "user_affection"
    const val USER_GRATITUDE = "user_gratitude"
    const val USER_DISTRESS = "user_distress"
    const val USER_PLAYFUL = "user_playful"
    val ALL: Set<String> = setOf(USER_INSULT, USER_APOLOGY, USER_AFFECTION, USER_GRATITUDE, USER_DISTRESS, USER_PLAYFUL)
}

object SignalErrorCodes {
    const val UNKNOWN_TYPE = "unknown_type"
    const val UNKNOWN_SOURCE = "unknown_source"
    const val CONFIDENCE_OUT_OF_RANGE = "confidence_out_of_range"
    const val LOW_CONFIDENCE = "low_confidence"
    const val UNKNOWN_PARAM = "unknown_param"
    const val PARAM_NOT_FINITE = "param_not_finite"
    const val PARAM_OUT_OF_RANGE = "param_out_of_range"
    const val ISSUED_IN_FUTURE = "issued_in_future"
    const val EXPIRED = "expired"
    const val INVALID_TIME_WINDOW = "invalid_time_window"
    const val TOO_MANY_SIGNALS = "too_many_signals"
    const val SEMANTIC_LAYER_FAILED = "semantic_layer_failed"
}

/**
 * 语义信号。只有受约束字段：
 * - type ∈ [SignalTypes.ALL]
 * - confidence ∈ [0,1]（< MIN_CONFIDENCE 会被拒绝，不参与规则）
 * - source ∈ [SignalSources.ALL]；语义层失败时 llm 来源信号整体被拒
 * - params 仅允许该 type 白名单内的数值参数（见 [BehaviorSignalGate.ALLOWED_PARAMS]）
 * - issuedAtMs / validUntilMs 可选窗口（与 nowMs 比较）
 *
 * 注意：模型**没有**字段可以直接表达「把 energy 设为 0.9」「把 emotion 写成 X」
 * ——任何类似字段只能作为未知参数被 rejection 拒绝，无法进入状态请求。
 */
@Serializable
data class BehaviorSignal(
    val type: String,
    val confidence: Double,
    val source: String = SignalSources.LLM,
    val params: Map<String, Double> = emptyMap(),
    val issuedAtMs: Long? = null,
    val validUntilMs: Long? = null,
)

data class RejectedSignal(
    val signal: BehaviorSignal,
    val code: String,
    val detail: String,
)

data class SignalGateResult(
    val accepted: List<BehaviorSignal>,
    val rejected: List<RejectedSignal>,
)

/**
 * 信号门限：纯函数、确定性（输出按 (type, source, -confidence, issuedAtMs) 排序以保证输入顺序无关）。
 */
object BehaviorSignalGate {

    /** LLM 信号采纳门限（设计 §7.4：confidence < 0.5 不采纳，仅参考）。 */
    const val MIN_CONFIDENCE: Double = 0.5

    /** 单轮最多接受的信号数（超出按排序截断并拒绝多余项）。 */
    const val MAX_ACCEPTED_SIGNALS: Int = 8

    /**
     * 每种信号允许的数值参数及合法范围（闭区间）。
     * 只允许「强度/程度」类参考参数，不允许状态字段名（energy/emotion/tension 等）。
     */
    val ALLOWED_PARAMS: Map<String, Map<String, ClosedFloatingPointRange<Double>>> = mapOf(
        SignalTypes.USER_INSULT to mapOf("intensity" to 0.0..1.0),
        SignalTypes.USER_APOLOGY to mapOf("sincerity" to 0.0..1.0),
        SignalTypes.USER_AFFECTION to mapOf("intensity" to 0.0..1.0),
        SignalTypes.USER_GRATITUDE to mapOf("intensity" to 0.0..1.0),
        SignalTypes.USER_DISTRESS to mapOf("intensity" to 0.0..1.0),
        SignalTypes.USER_PLAYFUL to mapOf("intensity" to 0.0..1.0),
    )

    fun filter(
        signals: List<BehaviorSignal>,
        nowMs: Long,
        semanticLayerStatus: String = SemanticLayerStatus.OK,
    ): SignalGateResult {
        val accepted = ArrayList<Pair<BehaviorSignal, String>>() // signal + sort key
        val rejected = ArrayList<RejectedSignal>()
        val layerFailed = semanticLayerStatus == SemanticLayerStatus.FAILED || semanticLayerStatus == SemanticLayerStatus.INVALID
        for (s in signals) {
            if (layerFailed && s.source == SignalSources.LLM) {
                rejected.add(RejectedSignal(s, SignalErrorCodes.SEMANTIC_LAYER_FAILED, "semantic layer=$semanticLayerStatus; llm signals ignored"))
                continue
            }
            if (s.type !in SignalTypes.ALL) {
                rejected.add(RejectedSignal(s, SignalErrorCodes.UNKNOWN_TYPE, "unknown signal type ${s.type}"))
                continue
            }
            if (s.source !in SignalSources.ALL) {
                rejected.add(RejectedSignal(s, SignalErrorCodes.UNKNOWN_SOURCE, "unknown source ${s.source}"))
                continue
            }
            if (s.confidence.isNaN() || s.confidence < 0.0 || s.confidence > 1.0) {
                rejected.add(RejectedSignal(s, SignalErrorCodes.CONFIDENCE_OUT_OF_RANGE, "confidence=${s.confidence}"))
                continue
            }
            if (s.confidence < MIN_CONFIDENCE) {
                rejected.add(RejectedSignal(s, SignalErrorCodes.LOW_CONFIDENCE, "confidence=${s.confidence} < $MIN_CONFIDENCE"))
                continue
            }
            if (s.issuedAtMs != null && s.validUntilMs != null && s.issuedAtMs > s.validUntilMs) {
                rejected.add(RejectedSignal(s, SignalErrorCodes.INVALID_TIME_WINDOW, "issuedAt > validUntil"))
                continue
            }
            if (s.issuedAtMs != null && s.issuedAtMs > nowMs) {
                rejected.add(RejectedSignal(s, SignalErrorCodes.ISSUED_IN_FUTURE, "issuedAt=${s.issuedAtMs} > now=$nowMs"))
                continue
            }
            if (s.validUntilMs != null && nowMs > s.validUntilMs) {
                rejected.add(RejectedSignal(s, SignalErrorCodes.EXPIRED, "now=$nowMs > validUntil=${s.validUntilMs}"))
                continue
            }
            val allowedParams = ALLOWED_PARAMS.getValue(s.type)
            var paramError: RejectedSignal? = null
            for ((k, v) in s.params) {
                val range = allowedParams[k]
                if (range == null) {
                    paramError = RejectedSignal(s, SignalErrorCodes.UNKNOWN_PARAM, "param $k not allowed for ${s.type}")
                    break
                }
                if (v.isNaN() || v.isInfinite()) {
                    paramError = RejectedSignal(s, SignalErrorCodes.PARAM_NOT_FINITE, "param $k=$v")
                    break
                }
                if (v < range.start || v > range.endInclusive) {
                    paramError = RejectedSignal(s, SignalErrorCodes.PARAM_OUT_OF_RANGE, "param $k=$v outside $range")
                    break
                }
            }
            if (paramError != null) {
                rejected.add(paramError)
                continue
            }
            val confKey = (s.confidence * 1_000_000.0).toLong()
            accepted.add(s to "${s.type}|${s.source}|$confKey|${s.issuedAtMs ?: -1L}")
        }
        val sorted = accepted.sortedBy { it.second }.map { it.first }
        val kept = sorted.take(MAX_ACCEPTED_SIGNALS)
        for (extra in sorted.drop(MAX_ACCEPTED_SIGNALS)) {
            rejected.add(RejectedSignal(extra, SignalErrorCodes.TOO_MANY_SIGNALS, "more than $MAX_ACCEPTED_SIGNALS accepted signals"))
        }
        return SignalGateResult(accepted = kept, rejected = rejected)
    }
}
