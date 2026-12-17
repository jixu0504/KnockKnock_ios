package com.rhodes.privatechat.shared.domain.persona.context

/**
 * M2-F-05 · pre 阶段预算策略（整轮预算内；不改变 post）。
 *
 * 语义：
 * - pre 总预算 = min(配置的 pre 上限, 引擎剩余整轮预算)；引擎把结果放入 PersonaTurnEvent.preBudgetMs。
 * - 进入 pre 前若预算低于最小启动阈值 → 直接 Skipped("pre_budget_exhausted")，不调用语义层、不写任何表。
 * - LLM 语义信号仅可使用 signalBudgetMs（且为规则保留 minRuleReserveMs）；
 *   信号阶段超时/失败回退确定性规则；信号阶段后预算耗尽则跳过 pre，不启动 Coordinator 事务/重算。
 * - Coordinator 内只在安全边界检查 remainingBudgetMs：启动新重算前/首次应用事务前；
 *   已经开始的状态事务完整提交或回滚，不中途取消 SQLite 事务，避免半写。
 */
data class PersonaPreBudgetPolicy(
    val maxPreBudgetMs: Long = PersonaPreBudget.DEFAULT_MAX_MS,
    val signalBudgetMs: Long = PersonaPreBudget.DEFAULT_SIGNAL_BUDGET_MS,
    val minRuleReserveMs: Long = PersonaPreBudget.MIN_RULE_RESERVE_MS,
    val minStartThresholdMs: Long = PersonaPreBudget.MIN_START_THRESHOLD_MS,
)

object PersonaPreBudget {
    /** pre 默认上限：1.5 秒（整轮预算仍可进一步压缩）。 */
    const val DEFAULT_MAX_MS: Long = 1_500L
    /** 语义信号默认上限：600 毫秒（为规则执行保留时间）。 */
    const val DEFAULT_SIGNAL_BUDGET_MS: Long = 600L
    /** 为确定性规则/StateUpdater 预留的最小预算。 */
    const val MIN_RULE_RESERVE_MS: Long = 100L
    /** 低于此阈值不启动 pre（避免刚启动就超时/产生无意义事务）。 */
    const val MIN_START_THRESHOLD_MS: Long = 25L

    fun effectiveBudget(configuredPreBudgetMs: Long, turnRemainingMs: Long?): Long {
        val turn = turnRemainingMs ?: Long.MAX_VALUE
        return minOf(configuredPreBudgetMs.coerceAtLeast(0L), turn.coerceAtLeast(0L))
    }

    fun effectiveSignalBudget(policy: PersonaPreBudgetPolicy, effectivePreBudgetMs: Long): Long {
        val availableForSignal = (effectivePreBudgetMs - policy.minRuleReserveMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        return minOf(policy.signalBudgetMs.coerceAtLeast(0L), availableForSignal)
    }
}
