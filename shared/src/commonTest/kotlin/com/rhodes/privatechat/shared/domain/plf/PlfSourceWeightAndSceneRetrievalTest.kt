package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 来源权重（task-37）：explicit_user 1.0 > builtin 0.9 > user_import 0.8 > inferred 0.5，
 * 在置信度与检索排序里体现；场景隔离在日常检索中排除 story/unknown 特征。
 */
class PlfSourceWeightAndSceneRetrievalTest {

    private val now = PlfTestSupport.NOW

    private val texts = listOf(
        "今天走了两公里 有点累",
        "咖啡还是那家 有点苦",
        "嗯 就这样",
        "明天再说吧",
        "买了苹果、梨、还有橘子",
    )

    private fun confidenceOf(provenance: String, ownerId: String = PlfTestSupport.OP): Double {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.ingestor.importTexts(
            ownerId = ownerId,
            texts = texts,
            provenance = provenance,
            confirmed = true,
            nowMs = now,
            scene = "daily",
        )
        val key = PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN
        val feature = store.featureByKey(ownerId, key)
        assertTrue(feature != null, "缺少 $key")
        return feature.confidence
    }

    @Test
    fun provenanceWeightsMultiplyIntoConfidence() {
        val builtin = confidenceOf(PlfProvenance.BUILTIN.key)
        val confirmed = confidenceOf(PlfProvenance.USER_CONFIRMED.key)
        val imported = confidenceOf(PlfProvenance.USER_IMPORT.key)
        // 基础置信度 = min(1, occurrence/max(4,samples)) = 1.0 → 置信度即来源权重
        assertEquals(0.9, builtin)
        assertEquals(0.9, confirmed)
        assertEquals(0.8, imported)
        assertTrue(builtin > imported)
        assertEquals(PlfSourceWeight.INFERRED, 0.5)
    }

    @Test
    fun personaAndAutoColdStartUseInferredWeight() {
        assertEquals(0.35, PlfSourceWeight.PERSONA_CONFIDENCE)
        assertEquals(0.35, PlfSourceWeight.AUTO_COLD_START_CONFIDENCE)
        assertEquals(0.5, PlfSourceWeight.INFERRED)
        assertEquals(0, PlfSourceWeight.originRank(PlfOrigin.EXPLICIT_USER))
        assertEquals(1, PlfSourceWeight.originRank(PlfOrigin.OBSERVED))
        assertEquals(2, PlfSourceWeight.originRank(PlfOrigin.INFERRED))
    }

    @Test
    fun explicitConclusionsSortBeforeInferredForSameConfidence() {
        val store = PlfMemoryStore()
        val plf = service(store)
        // 手动校准（explicit）+ 自动初值（inferred）都在同一置信度附近
        plf.saveColdStart(PlfTestSupport.OP, """{"complaint":"high"}""", now)
        plf.ingestor.importTexts(
            PlfTestSupport.OP,
            listOf("今天走了两公里", "咖啡还是那家", "嗯"),
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = true,
            nowMs = now,
        )
        // 手工调低/对齐置信度，验证排序在「同置信度」时按来源
        store.features(PlfTestSupport.OP).forEach { f ->
            store.upsertFeature(f.copy(confidence = 0.5))
        }
        val block = plf.retriever.retrieve(
            operatorId = PlfTestSupport.OP,
            contexts = setOf(PlfContexts12.DAILY_LIFE),
            surface = PlfSurface.MOMENT,
            nowMs = now,
        )
        assertTrue(block.contextFeatureKeys.isNotEmpty())
        assertEquals(
            PlfFeatureKeys.complaintLevel("high"),
            block.contextFeatureKeys.first(),
            "同置信度下 explicit_user 应排在前面：${block.contextFeatureKeys}",
        )
    }

    private fun seedSceneFeature(store: PlfMemoryStore, key: String, confidence: Double, contexts: Set<String>) {
        store.upsertFeature(
            PlfFeatureRecord(
                id = 0,
                ownerId = PlfTestSupport.OP,
                featureKey = key,
                category = PlfFeatureKeys.categoryOf(key),
                name = PlfFeatureKeys.humanName(key),
                value = PlfFeatureValue(0.5, count = 3, samples = 3),
                occurrenceCount = 3,
                sampleCount = 3,
                contexts = contexts,
                origin = PlfOrigin.OBSERVED,
                confidence = confidence,
                status = PlfStatus.STABLE,
                firstSeenAt = now,
                lastObservedAt = now,
                updatedAt = now,
            ),
        )
    }

    @Test
    fun storyFeatureIsExcludedInDailyButAvailableInStoryScene() {
        val store = PlfMemoryStore()
        seedSceneFeature(
            store,
            PlfFeatureKeys.phrase("巡逻"),
            confidence = 0.9,
            contexts = setOf("scene:story", PlfContexts12.STORYTELLING),
        )
        seedSceneFeature(
            store,
            PlfFeatureKeys.phrase("咖啡"),
            confidence = 0.6,
            contexts = setOf("scene:daily", PlfContexts12.FOOD),
        )
        val retriever = PlfRetriever(store)
        val daily = retriever.retrieve(
            operatorId = PlfTestSupport.OP,
            contexts = setOf(PlfContexts12.STORYTELLING, PlfContexts12.FOOD),
            surface = PlfSurface.MOMENT,
            nowMs = now,
            scene = PlfScene.DAILY,
        )
        assertTrue(PlfFeatureKeys.phrase("咖啡") in daily.contextFeatureKeys, daily.contextFeatureKeys.toString())
        assertTrue(PlfFeatureKeys.phrase("巡逻") !in daily.contextFeatureKeys, "日常检索不得用 story 特征")

        val story = retriever.retrieve(
            operatorId = PlfTestSupport.OP,
            contexts = setOf(PlfContexts12.STORYTELLING),
            surface = PlfSurface.MOMENT,
            nowMs = now,
            scene = PlfScene.STORY,
        )
        assertTrue(PlfFeatureKeys.phrase("巡逻") in story.contextFeatureKeys, "剧情检索应允许 story 特征")
    }

    @Test
    fun unknownSceneFeatureIsConservativeInDailyButUsableInStory() {
        val store = PlfMemoryStore()
        seedSceneFeature(store, PlfFeatureKeys.phrase("档案"), 0.8, setOf("scene:unknown", PlfContexts12.STORYTELLING))
        seedSceneFeature(store, PlfFeatureKeys.phrase("地铁"), 0.4, setOf("scene:daily"))
        val retriever = PlfRetriever(store)
        val daily = retriever.retrieve(
            PlfTestSupport.OP,
            setOf(PlfContexts12.STORYTELLING, PlfContexts12.DAILY_LIFE),
            surface = PlfSurface.MOMENT,
            nowMs = now,
            scene = PlfScene.DAILY,
        )
        assertTrue(PlfFeatureKeys.phrase("档案") !in daily.contextFeatureKeys, "unknown 按 story 保守处理")
        val story = retriever.retrieve(
            PlfTestSupport.OP,
            setOf(PlfContexts12.STORYTELLING),
            surface = PlfSurface.MOMENT,
            nowMs = now,
            scene = PlfScene.STORY,
        )
        assertTrue(PlfFeatureKeys.phrase("档案") in story.contextFeatureKeys)
    }

    @Test
    fun sceneTagsDoNotBreakSemanticContextMatching() {
        val store = PlfMemoryStore()
        // 只带 scene 标签、没有语义情境的特征：应当视作全局特征可用
        seedSceneFeature(store, PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN, 0.7, setOf("scene:daily"))
        val block = PlfRetriever(store).retrieve(
            PlfTestSupport.OP,
            setOf(PlfContexts12.FOOD),
            surface = PlfSurface.MOMENT,
            nowMs = now,
        )
        assertTrue(PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN in block.contextFeatureKeys, block.contextFeatureKeys.toString())
    }
}