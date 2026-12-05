package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 情境检索：负向约束全量在前 / 情境特征 ≤4 / 标志 ≤maxSignature / 场景开关 / 必要性闸门 / 200 token 预算。
 */
class PlfRetrieverTest {

    private fun seededStore(): PlfMemoryStore {
        val store = PlfMemoryStore()
        val now = PlfTestSupport.NOW
        // 手工种特征（状态确定，便于断言检索排序与裁剪）
        seed(store, PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN, PlfStatus.TREND, 0.8, value = 12.0)
        seed(store, PlfFeatureKeys.SYNTACTIC_SHORT_RATIO, PlfStatus.TREND, 0.7, value = 0.55)
        seed(store, PlfFeatureKeys.punct('。'), PlfStatus.TREND, 0.6, value = 0.4)
        seed(store, PlfFeatureKeys.pragmatic(PlfPragmatic.DAILY_RECORD), PlfStatus.STABLE, 0.9, setOf(PlfContexts12.FOOD))
        seed(store, PlfFeatureKeys.pragmatic(PlfPragmatic.COMPLAINT), PlfStatus.TREND, 0.65, setOf(PlfContexts12.COMPLAINT))
        seed(store, PlfFeatureKeys.EMOTIONAL_SELF_DEPRECATION, PlfStatus.STABLE, 0.85)
        seed(store, PlfFeatureKeys.particle("啊"), PlfStatus.STABLE, 0.9)
        seed(store, PlfFeatureKeys.EMOTIONAL_DIRECT, PlfStatus.STABLE, 0.75)
        // 明确负向
        PlfProfileService(store).rebuilder.addExplicitNegative(
            PlfTestSupport.OP,
            listOf("绷不住了", "强行正能量"),
            nowMs = now,
            rebuild = false,
        )
        return store
    }

    private fun seed(
        store: PlfMemoryStore,
        key: String,
        status: PlfStatus,
        confidence: Double,
        contexts: Set<String> = emptySet(),
        value: Double = 0.5,
    ) {
        store.upsertFeature(
            PlfFeatureRecord(
                id = 0,
                ownerId = PlfTestSupport.OP,
                featureKey = key,
                category = PlfFeatureKeys.categoryOf(key),
                name = PlfFeatureKeys.humanName(key),
                value = PlfFeatureValue(value, count = 3, samples = 3),
                occurrenceCount = 3,
                sampleCount = 5,
                contexts = contexts,
                origin = PlfOrigin.INFERRED,
                confidence = confidence,
                status = status,
                firstSeenAt = PlfTestSupport.NOW,
                lastObservedAt = PlfTestSupport.NOW,
                updatedAt = PlfTestSupport.NOW,
            ),
        )
    }

    @Test
    fun blockSectionsAreOrderedNegativeThenContextThenSignature() {
        val store = seededStore()
        val retriever = PlfRetriever(store)
        val block = retriever.retrieve(
            operatorId = PlfTestSupport.OP,
            contexts = setOf(PlfContexts12.FOOD, PlfContexts12.DAILY_LIFE),
            maxSignature = 2,
            surface = PlfSurface.MOMENT,
            nowMs = PlfTestSupport.NOW,
        )
        assertTrue(block.enabled)
        assertTrue(block.text.isNotBlank())
        val negativeIdx = block.text.indexOf("负向约束")
        val contextIdx = block.text.indexOf("本情境习惯")
        val signatureIdx = block.text.indexOf("稳定标志")
        assertTrue(negativeIdx >= 0 && contextIdx > negativeIdx && signatureIdx > contextIdx, block.text)
        assertTrue(block.negativeKeys.contains(PlfFeatureKeys.explicitNegative("绷不住了")))
        assertTrue(block.negativeKeys.contains(PlfFeatureKeys.explicitNegative("强行正能量")))
        assertTrue(block.contextFeatureKeys.size <= 4)
        assertTrue(block.signatureKeys.size <= 2)
        assertTrue(block.text.length <= 400, "紧凑块应 ≤ 约 320 字，实际 ${block.text.length}")
    }

    @Test
    fun maxSignatureLimitsFlagsAndNeverRequiresExactCount() {
        val store = seededStore()
        val retriever = PlfRetriever(store)
        val one = retriever.retrieve(
            PlfTestSupport.OP,
            setOf(PlfContexts12.FOOD),
            maxSignature = 1,
            surface = PlfSurface.MOMENT,
            nowMs = PlfTestSupport.NOW,
        )
        assertTrue(one.signatureKeys.size <= 1)
        assertEquals(1, one.signatureKeys.size)
        // 标志不重复出现在情境特征里
        assertTrue(one.contextFeatureKeys.none { it in one.signatureKeys })
    }

    @Test
    fun privateAndGroupSurfacesUseCommunicationFeaturesOnly() {
        val store = seededStore()
        val retriever = PlfRetriever(store)
        val block = retriever.retrieve(
            PlfTestSupport.OP,
            setOf(PlfContexts12.FOOD, PlfContexts12.COMPLAINT),
            maxSignature = 2,
            surface = PlfSurface.PRIVATE,
            nowMs = PlfTestSupport.NOW,
        )
        assertTrue(block.contextFeatureKeys.isNotEmpty())
        assertTrue(block.contextFeatureKeys.all { PlfFeatureKeys.isCommunicationKey(it) }, block.contextFeatureKeys.toString())
        assertTrue(block.signatureKeys.isEmpty(), "私聊默认不注入动态专属标志")
        assertTrue(PlfFeatureKeys.pragmatic(PlfPragmatic.DAILY_RECORD) !in block.contextFeatureKeys)
        // 负向约束在私聊也必须有
        assertTrue(block.negativeKeys.isNotEmpty())
    }

    @Test
    fun surfaceSwitchAndGlobalSwitchCanDisableEverything() {
        val store = seededStore()
        val momentOff = PlfRetriever(store, PlfConfig(surfaceMoment = false))
        assertFalse(momentOff.retrieve(PlfTestSupport.OP, setOf(PlfContexts12.FOOD), surface = PlfSurface.MOMENT, nowMs = PlfTestSupport.NOW).enabled)

        val allOff = PlfRetriever(store, PlfConfig(enabled = false))
        assertFalse(allOff.retrieve(PlfTestSupport.OP, setOf(PlfContexts12.FOOD), surface = PlfSurface.MOMENT, nowMs = PlfTestSupport.NOW).enabled)
        assertTrue(allOff.retrieve(PlfTestSupport.OP, setOf(PlfContexts12.FOOD), surface = PlfSurface.MOMENT, nowMs = PlfTestSupport.NOW).isEmpty)
    }

    @Test
    fun emptyProfileProducesEmptyBlock() {
        val retriever = PlfRetriever(PlfMemoryStore())
        val block = retriever.retrieve(PlfTestSupport.OP, setOf(PlfContexts12.FOOD), surface = PlfSurface.MOMENT, nowMs = PlfTestSupport.NOW)
        assertTrue(block.isEmpty)
        assertTrue(block.text.isBlank())
    }

    @Test
    fun necessityGateAllowsSkippingOnlyPresenceOnlyMoments() {
        val retriever = PlfRetriever(PlfMemoryStore())
        assertFalse(retriever.expressionNecessityGate("纯存在感（没有具体内容）", factsPresent = false))
        assertFalse(retriever.expressionNecessityGate("", factsPresent = false))
        assertTrue(retriever.expressionNecessityGate("日常记录", factsPresent = true))
        assertTrue(retriever.expressionNecessityGate("即时反应", factsPresent = false))
        // 关闭闸门 → 恒 true
        val gateOff = PlfRetriever(PlfMemoryStore(), PlfConfig(necessityGateEnabled = false))
        assertTrue(gateOff.expressionNecessityGate("纯存在感", factsPresent = false))
    }

    @Test
    fun gateClosedNoteIsInjectedIntoBlock() {
        val store = seededStore()
        val retriever = PlfRetriever(store)
        val block = retriever.retrieveFor(
            operatorId = PlfTestSupport.OP,
            motive = "纯存在感",
            text = "",
            surface = PlfSurface.MOMENT,
            factsPresent = false,
            nowMs = PlfTestSupport.NOW,
        )
        assertFalse(block.necessityGateOpen)
        assertTrue(block.text.contains("允许只写极短") || block.text.contains("允许不写") || block.text.contains("极短"), block.text)
    }

    @Test
    fun retrieveForClassifiesContextsFromMotiveAndText() {
        val store = seededStore()
        val retriever = PlfRetriever(store)
        val block = retriever.retrieveFor(
            operatorId = PlfTestSupport.OP,
            motive = "分享照片/一个画面",
            text = "楼下有只黑猫",
            surface = PlfSurface.MOMENT,
            nowMs = PlfTestSupport.NOW,
        )
        assertTrue(block.contexts.contains(PlfContexts12.OBSERVATION), block.contexts.toString())
        assertTrue(block.contexts.contains(PlfContexts12.DAILY_LIFE) || block.contexts.contains(PlfContexts12.OBSERVATION))
    }

    @Test
    fun hintOfNeverLeaksRawLongNumbers() {
        val store = seededStore()
        val retriever = PlfRetriever(store)
        val feature = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN)!!
        assertEquals("平均 12 字", retriever.hintOf(feature))
        val ratio = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.SYNTACTIC_SHORT_RATIO)!!
        assertEquals("占比 55%", retriever.hintOf(ratio))
    }
}