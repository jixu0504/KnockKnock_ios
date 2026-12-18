package com.rhodes.privatechat.shared.prompt.engine

import com.rhodes.privatechat.shared.model.AiMessage
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/** Compares local assembly only. Fixtures never send a model request. */
internal fun comparePromptAssembly(
    scenario: String,
    legacy: () -> List<AiMessage>,
    v2: () -> List<AiMessage>,
) {
    val variants = listOf(legacy, v2)
    val baselines = variants.map { it() }
    assertTrue(baselines.all { it.isNotEmpty() && it.first().role == "system" })
    assertEquals(baselines[0].map { it.role }, baselines[1].map { it.role })
    repeat(8) { variants.forEach { it() } }

    val samples = List(2) { mutableListOf<Long>() }
    repeat(40) { trial ->
        // Reverse order every round to make warm caches and runtime drift less one-sided.
        for (index in if (trial % 2 == 0) listOf(0, 1) else listOf(1, 0)) {
            val start = TimeSource.Monotonic.markNow()
            val messages = variants[index]()
            samples[index] += start.elapsedNow().inWholeMicroseconds
            assertEquals(baselines[index].map { it.content }, messages.map { it.content })
        }
    }

    val estimator = TokenBudgetEstimator()
    for ((index, variant) in listOf("legacy", "v2").withIndex()) {
        val sorted = samples[index].sorted()
        val tokens = baselines[index].sumOf { estimator.estimatedTokens(it.content) }
        // Emit aggregate measurements only, excluding text, identifiers, and hashes.
        println(
            "prompt_assembly scenario=$scenario engine=$variant n=${sorted.size} " +
                "p50_us=${sorted[19]} p95_us=${sorted[37]} estimated_content_tokens=$tokens",
        )
    }
}
