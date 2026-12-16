package com.rhodes.privatechat.shared.prompt.engine

/**
 * Token 估算器（**估算值，不是精确 tokenizer**）。
 *
 * 口径与 0.6.0 `PrivatePromptAssembler.estimateTokens` 保持一致：
 * ASCII 字符计 1、其余字符计 2，权重和 × 1.2 后取整。
 * 报告里所有 token 字段都必须带 estimated 字样，不得把字符数说成精确 token 数。
 */
class TokenBudgetEstimator {

    fun estimatedTokens(text: String): Int {
        var total = 0
        for (ch in text) {
            total += if (ch.code <= 0x7F) 1 else 2
        }
        return (total * 1.2).toInt()
    }
}
