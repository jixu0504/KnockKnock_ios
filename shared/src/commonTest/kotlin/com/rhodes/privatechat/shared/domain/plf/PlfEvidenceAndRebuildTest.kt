package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.sample
import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 证据可追溯 + 画像重建幂等 + 人工裁决保护。
 */
class PlfEvidenceAndRebuildTest {

    private val textSet = listOf(
        "今天走了两公里 有点累",
        "咖啡还是那家 有点苦",
        "明天再说吧",
        "烦，不想动😩\n就这样",
        "我觉得这个挺好的",
    )

    private fun seeded(): Pair<PlfMemoryStore, PlfProfileService> {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = textSet,
            provenance = PlfProvenance.USER_IMPORT.key,
            confirmed = true,
            nowMs = PlfTestSupport.NOW,
        )
        return store to plf
    }

    @Test
    fun everyFeatureIsTraceableToSampleAndExcerpt() {
        val (store, plf) = seeded()
        val samples = store.samples(PlfTestSupport.OP).associateBy { it.id }
        val features = store.features(PlfTestSupport.OP)
        assertTrue(features.isNotEmpty())

        val evidence = plf.evidenceIndex.trail(PlfTestSupport.OP)
        assertTrue(evidence.isNotEmpty(), "重建后应有证据链")
        assertTrue(plf.evidenceIndex.featureKeysWithoutEvidence(PlfTestSupport.OP).isEmpty())

        val featureIds = features.map { it.id }.toSet()
        evidence.forEach { row ->
            assertTrue(row.featureId in featureIds, "证据必须挂在已存在特征上：${row}")
            assertNotNull(samples[row.sampleId], "证据必须能回溯到样本：${row}")
            assertTrue(row.excerpt.isNotBlank())
            assertTrue(row.excerpt.length <= PLF_EXCERPT_MAX, "摘录 ≤40 字：${row.excerpt}")
            assertTrue(row.contextTag.isNotBlank(), "证据需带情境")
        }

        // 「展开看证据」：按特征查得到原文片段
        val syntactic = plf.evidenceFor(PlfTestSupport.OP, PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN)
        assertTrue(syntactic.isNotEmpty())
        assertTrue(syntactic.all { it.featureKey == PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN })
    }

    @Test
    fun rebuildIsIdempotent() {
        val (store, plf) = seeded()
        val first = plf.rebuild(PlfTestSupport.OP, PlfTestSupport.NOW)
        val snapshot = snapshotOf(store)
        val second = plf.rebuild(PlfTestSupport.OP, PlfTestSupport.NOW)
        val secondSnapshot = snapshotOf(store)

        assertEquals(first.sampleCount, second.sampleCount)
        assertEquals(first.featureCount, second.featureCount)
        assertEquals(first.evidenceCount, second.evidenceCount)
        assertEquals(first.stableCount, second.stableCount)
        assertEquals(snapshot, secondSnapshot, "同输入重建两次必须完全一致")
    }

    @Test
    fun explicitNegativeSurvivesRebuildAndReachesRetrieval() {
        val (store, plf) = seeded()
        val keys = plf.addExplicitNegative(PlfTestSupport.OP, listOf("绷不住了"), nowMs = PlfTestSupport.NOW)
        assertEquals(listOf(PlfFeatureKeys.explicitNegative("绷不住了")), keys)

        // 重建不会删掉用户明确否定，且派生 disliked 用词特征
        plf.rebuild(PlfTestSupport.OP, PlfTestSupport.NOW)
        val explicit = store.featureByKey(PlfTestSupport.OP, keys.single())
        assertNotNull(explicit)
        assertEquals(PlfOrigin.EXPLICIT_USER, explicit.origin)
        assertEquals(PlfStatus.STABLE, explicit.status)
        assertEquals(1.0, explicit.confidence)
        assertNotNull(
            store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.disliked("绷不住了")),
            "重建应从明确否定派生 lexically disliked 用词",
        )

        val retriever = PlfRetriever(store)
        assertTrue(retriever.negativeConstraints(PlfTestSupport.OP).any { it.featureKey == keys.single() })
    }

    @Test
    fun rejectedFeatureIsNotRevivedByRebuild() {
        val (store, plf) = seeded()
        val key = PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN
        assertTrue(plf.rejectFeature(PlfTestSupport.OP, key, PlfTestSupport.NOW))
        plf.rebuild(PlfTestSupport.OP, PlfTestSupport.NOW)
        val rejected = store.featureByKey(PlfTestSupport.OP, key)
        assertNotNull(rejected)
        assertEquals(PlfStatus.REJECTED, rejected.status)
        assertEquals(0.0, rejected.confidence, "被否定的特征不进 prompt")
        assertTrue(PlfRetriever(store).retrieve(
            PlfTestSupport.OP,
            setOf(PlfContexts12.DAILY_LIFE),
            surface = PlfSurface.MOMENT,
            nowMs = PlfTestSupport.NOW,
        ).contextFeatureKeys.none { it == key })
    }

    @Test
    fun rebuildWithNoSamplesClearsStatisticalFeatures() {
        val (store, plf) = seeded()
        plf.addExplicitNegative(PlfTestSupport.OP, listOf("套话"), nowMs = PlfTestSupport.NOW)
        store.samples(PlfTestSupport.OP).forEach { store.softDeleteSample(PlfTestSupport.OP, it.id) }
        val result = plf.rebuild(PlfTestSupport.OP, PlfTestSupport.NOW)
        assertEquals(0, result.sampleCount)
        // 只剩人工裁决（explicit）特征 + 其派生
        assertTrue(store.features(PlfTestSupport.OP).all { it.origin == PlfOrigin.EXPLICIT_USER })
    }

    @Test
    fun analysisSnapshotRecordsSevenDimensions() {
        val extractor = PlfFeatureExtractor()
        val analysis = extractor.analyze(sample(1L, "今天走了两公里 有点累"))
        assertEquals(0, analysis.causalCount)
        assertTrue(analysis.contexts.isNotEmpty())
        assertTrue(analysis.emotional.isNotEmpty())
        assertTrue(analysis.pragmatic.isNotBlank())
        assertTrue(analysis.negativeHits.isEmpty())
    }

    private fun snapshotOf(store: PlfMemoryStore): List<String> =
        store.features(PlfTestSupport.OP)
            .sortedBy { it.featureKey }
            .map { "${it.featureKey}|${it.origin.key}|${it.status.key}|${it.confidence}|${it.value}|${it.sampleCount}" } +
            store.evidence(PlfTestSupport.OP)
                .sortedWith(compareBy({ it.featureKey }, { it.sampleId }, { it.excerpt }))
                .map { "evidence:${it.featureKey}|${it.sampleId}|${it.excerpt}|${it.contextTag}" }
}