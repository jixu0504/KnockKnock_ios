package com.rhodes.privatechat.shared.domain.plf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 反 AI 味评估器：硬失败判定 / 重试提示 / 按句删除（不替换修辞）/ 软命中不阻断。 */
class PlfReplyEvaluatorTest {

    @Test
    fun unsupportedSpecificityIsHardFailure() {
        val evaluation = PlfReplyEvaluator.evaluate("最近真累。这个月第二十七碗了。回去再说吧。")
        assertTrue(evaluation.hardFailed)
        assertTrue(PlfFeatureKeys.NEGATIVE_UNSUPPORTED_SPECIFICITY in evaluation.hardKeys)
    }

    @Test
    fun inventedRelationshipIsHardFailure() {
        val evaluation = PlfReplyEvaluator.evaluate("长官今天又夸我了。")
        assertTrue(evaluation.hardFailed)
        assertTrue(PlfFeatureKeys.NEGATIVE_INVENTED_RELATIONSHIP in evaluation.hardKeys)
    }

    @Test
    fun retryHintNamesTheDetailsToDelete() {
        val evaluation = PlfReplyEvaluator.evaluate("最近真累。这个月第二十七碗了。回去再说吧。")
        val hint = PlfReplyEvaluator.retryHint(evaluation)
        assertTrue(hint.contains("删除"), hint)
        assertTrue(hint.contains("第二十七碗"), hint)
        assertTrue(hint.contains("不要换成别的修辞"), hint)
    }

    @Test
    fun stripHardSentencesRemovesOnlyHitSentences() {
        val text = "最近真累。这个月第二十七碗了。回去再说吧。"
        val evaluation = PlfReplyEvaluator.evaluate(text)
        val stripped = PlfReplyEvaluator.stripHardSentences(text, evaluation)
        assertFalse(stripped.contains("第二十七碗"), stripped)
        assertTrue(stripped.contains("最近真累"), stripped)
        assertTrue(stripped.contains("回去再说吧"), stripped)
    }

    @Test
    fun softFindingsDoNotBlock() {
        // 强行幽默 / 网络语堆积 → 软命中，不判硬失败。
        val evaluation = PlfReplyEvaluator.evaluate("笑死 哈哈 绝了 好耶")
        assertTrue(evaluation.findings.isNotEmpty())
        assertFalse(evaluation.hardFailed)
    }

    @Test
    fun cleanTextHasNoFindings() {
        val evaluation = PlfReplyEvaluator.evaluate("雨停了啊 那出门转转吧")
        assertTrue(evaluation.findings.isEmpty(), "干净文本不应命中：${evaluation.findings}")
    }

    @Test
    fun stripWithoutHardFailureReturnsOriginal() {
        val text = "雨停了啊 那出门转转吧"
        assertEquals(text, PlfReplyEvaluator.stripHardSentences(text, PlfReplyEvaluator.evaluate(text)))
    }
}
