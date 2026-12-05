package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 人设推断（task-37）：寡言/话多/冷淡/暴躁/严谨/温柔/自嘲/骄傲/成熟/吃货，
 * 写 origin=inferred、confidence≈0.35、status=observed；不覆盖手动校准；重建保留。
 */
class PlfPersonaInferenceTest {

    private val now = PlfTestSupport.NOW

    private fun input(text: String) = PlfPersonaInference.Input(privatePrompt = text)

    @Test
    fun terseAndTalkativeProduceDifferentPersonaKeys() {
        val terse = PlfPersonaInference.records(PlfTestSupport.OP, input("寡言，惜字如金，不爱说话"), now)
            .map { it.featureKey }.toSet()
        val talkative = PlfPersonaInference.records(PlfTestSupport.OP, input("活泼话多，爱笑，自来熟"), now)
            .map { it.featureKey }.toSet()
        assertTrue(PlfFeatureKeys.PERSONA_TERSE in terse, "actual=$terse")
        assertTrue(PlfFeatureKeys.PERSONA_TALKATIVE in talkative, "actual=$talkative")
        assertTrue(PlfFeatureKeys.PERSONA_TERSE !in talkative)
        assertTrue(PlfFeatureKeys.PERSONA_TALKATIVE !in terse)
    }

    @Test
    fun otherVoiceTraitsAreDetected() {
        fun keys(text: String) = PlfPersonaInference.detectText(text).map { it.id }.toSet()
        assertTrue("cold" in keys("冷淡 冷静 理性"))
        assertTrue("temper" in keys("暴躁 易怒 毒舌"))
        assertTrue("precise" in keys("严谨 纪律 军人"))
        assertTrue("gentle" in keys("温柔 体贴 会照顾人"))
        assertTrue("self_deprecating" in keys("自嘲 社恐 内向"))
        assertTrue("proud" in keys("骄傲 自信 张扬"))
        assertTrue("mature" in keys("成熟 稳重 靠谱"))
        assertTrue("foodie" in keys("吃货 爱吃 零食"))
    }

    @Test
    fun inferredFeaturesAreLowConfidenceObservedAndNotExplicit() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val result = plf.personaInfer(PlfTestSupport.OP, input("寡言 惜字 冷淡"), now)
        assertTrue(result.updatedCount >= 1)
        assertTrue("terse" in result.traits)
        val feature = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.PERSONA_TERSE)
        assertNotNull(feature)
        assertEquals(PlfOrigin.INFERRED, feature.origin)
        assertEquals(PlfStatus.OBSERVED, feature.status)
        assertEquals(0.35, feature.confidence)
        assertEquals("寡言：句子短、能省则省", feature.name)
        assertTrue(feature.tagsLabel().contains("persona_infer"))
    }

    @Test
    fun personaInferIsIdempotentAndNeverOverwritesManualCalibration() {
        val store = PlfMemoryStore()
        val plf = service(store)
        // 手动校准该角色短句偏好（explicit）
        plf.saveColdStart(PlfTestSupport.OP, """{"sentence_length":"medium"}""", now)
        plf.personaInfer(PlfTestSupport.OP, input("寡言 惜字"), now)
        val firstSize = store.features(PlfTestSupport.OP).size
        plf.personaInfer(PlfTestSupport.OP, input("寡言 惜字"), now)
        assertEquals(firstSize, store.features(PlfTestSupport.OP).size, "重复推断不新增行")
        // 手动校准的长度偏好仍在（不需要词表冲突；人设只写 persona 键）
        val length = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("medium"))
        assertNotNull(length)
        assertEquals(PlfOrigin.EXPLICIT_USER, length.origin)
    }

    @Test
    fun personaFeaturesSurviveRebuild() {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.personaInfer(PlfTestSupport.OP, input("严谨 纪律 军人"), now)
        plf.importTexts(PlfTestSupport.OP, listOf("今天走了两公里", "检查了一下装备"), nowMs = now)
        plf.rebuild(PlfTestSupport.OP, now)
        val feature = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.PERSONA_PRECISE)
        assertNotNull(feature, "重建不得删掉人设推断特征")
        assertEquals(0.35, feature.confidence)
    }

    @Test
    fun blankPersonaProducesNothing() {
        val store = PlfMemoryStore()
        val result = service(store).personaInfer(PlfTestSupport.OP, PlfPersonaInference.Input(), now)
        assertEquals(0, result.updatedCount)
        assertEquals(0, store.features(PlfTestSupport.OP).size)
    }

    private fun PlfFeatureRecord.tagsLabel(): String = value.extra.toString()
}