package com.rhodes.privatechat.shared.prompt.engine

import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.time.TimeSource

/** 组装一次的结果。 */
data class PromptAssemblyResult(
    val text: String,
    val segments: List<PromptSegment>,
    val report: PromptAssemblyReport,
)

/**
 * Prompt Engine V2 组装器（M1-B：基础设施，**尚未**接入私聊/群聊主链路）。
 *
 * 流程：Registry 候选（type/mode 过滤 + priority 升序）→ 启用条件 → 依赖检查 → 取内容 →
 * 单段字符上限 → 总预算（字符 + 估算 token）→ 拼接（"\n\n"）→ 生成报告与 hash。
 *
 * 约束：
 * - required 段（app.foundation / persona.identity / output.contract）不参与预算丢弃，也不会被
 *   maxChars 截断；若仅核心段就超出预算，只记录 warning `core_budget_exceeded`，核心段内容原样保留。
 * - 可选段超预算时整段丢弃（skipReason = budget_exceeded），不做半句截断。
 * - 字符预算与 token 预算分开计算；token 永远是估算值（TokenBudgetEstimator）。
 */
class PromptAssembler(
    private val registry: PromptRegistry = PromptRegistry.default(),
    private val estimator: TokenBudgetEstimator = TokenBudgetEstimator(),
    private val separator: String = "\n\n",
) {

    fun assemble(
        context: PromptAssemblyContext,
        budget: PromptBudget? = null,
    ): PromptAssemblyResult {
        val startedAt = TimeSource.Monotonic.markNow()
        val warnings = mutableListOf<String>()
        val ordered = registry.candidates(context.type, context.mode)
        val states = LinkedHashMap<String, PromptSegment>()

        for (reg in ordered) {
            val spec = reg.spec
            // 1) 启用条件
            val conditionOk = try {
                spec.condition.test(context)
            } catch (_: Exception) {
                warnings.add("condition_failed:${spec.id}")
                false
            }
            if (!conditionOk) {
                states[spec.id] = PromptSegment(spec, "", included = false, skipReason = "condition_false")
                continue
            }
            // 2) 依赖段必须已经被纳入（依赖只能指向更早的优先级；循环依赖自然按 missing_dependency 处理）
            val missingDep = spec.dependsOn.firstOrNull { dep -> states[dep]?.included != true }
            if (missingDep != null) {
                states[spec.id] = PromptSegment(spec, "", included = false, skipReason = "missing_dependency:$missingDep")
                continue
            }
            // 3) 取内容
            val raw = try {
                reg.content.content(context).trim()
            } catch (_: Exception) {
                warnings.add("provider_failed:${spec.id}")
                ""
            }
            if (raw.isEmpty()) {
                states[spec.id] = PromptSegment(spec, "", included = false, skipReason = "empty")
                continue
            }
            // 4) 单段字符上限：核心段只告警不截断；可选段截断
            var content = raw
            var trimmed = 0
            if (spec.maxChars != null && content.length > spec.maxChars) {
                if (spec.required) {
                    warnings.add("required_segment_exceeds_max_chars:${spec.id}")
                } else {
                    trimmed = content.length - spec.maxChars
                    content = content.take(spec.maxChars)
                }
            }
            states[spec.id] = PromptSegment(spec, content, included = true, trimmedChars = trimmed)
        }

        // 5) 总预算：从最低优先级的可选段开始整段丢弃，直到不超过预算或没有可选段可丢
        if (budget != null && budget.hasLimit) {
            while (isOverBudget(states.values, budget)) {
                val victim = states.values.lastOrNull { it.included && !it.spec.required } ?: break
                states[victim.spec.id] = victim.copy(content = "", included = false, skipReason = "budget_exceeded", trimmedChars = 0)
            }
            if (isOverBudget(states.values, budget)) {
                warnings.add("core_budget_exceeded")
            }
        }

        // 6) 拼接 + 报告
        val included = states.values.filter { it.included }
        val text = included.joinToString(separator) { it.content }
        val report = PromptAssemblyReport(
            type = context.type,
            mode = context.mode,
            segments = states.values.map { s ->
                PromptSegmentReport(
                    id = s.spec.id,
                    category = s.spec.category,
                    priority = s.spec.priority,
                    required = s.spec.required,
                    source = s.spec.source,
                    included = s.included,
                    chars = s.content.length,
                    estimatedTokens = estimator.estimatedTokens(s.content),
                    trimmedChars = s.trimmedChars,
                    skipReason = s.skipReason,
                    maxChars = s.spec.maxChars,
                )
            },
            totalChars = text.length,
            totalEstimatedTokens = estimator.estimatedTokens(text),
            budget = budget,
            warnings = warnings,
            contentHash = PromptAssemblyReport.fnv1a64Hex(text),
            assemblyDurationMs = startedAt.elapsedNow().inWholeMilliseconds,
            assemblyDurationUs = startedAt.elapsedNow().inWholeMicroseconds,
            correlation = context.correlation,
        )
        return PromptAssemblyResult(text, states.values.toList(), report)
    }

    private fun isOverBudget(segments: Collection<PromptSegment>, budget: PromptBudget): Boolean {
        val text = segments.filter { it.included }.joinToString(separator) { it.content }
        if (budget.maxChars != null && text.length > budget.maxChars) return true
        if (budget.maxEstimatedTokens != null && estimator.estimatedTokens(text) > budget.maxEstimatedTokens) return true
        return false
    }

    companion object {
        const val FLAG_KEY = "prompt_engine_v2_enabled"
        const val DEFAULT_ENABLED = false

        /** Prompt Engine V2 总开关读取（默认 false；M1 完成前不得开启）。 */
        fun isEnabled(settings: SettingsRepository): Boolean = settings.promptEngineV2Enabled
    }
}
