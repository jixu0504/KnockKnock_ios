package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MemoryPromotion071Test {
    private val now = 1_767_225_600_000L
    private val rules = MemoryParseRules(SettingsRepository(PromptTestSettings()), { it }, { now }, { "用户" })

    private fun item(id: Long, type: String, key: String, importance: Int) = MemoryItem(
        id = id, ownerType = "operator", ownerId = "synthetic",
        memoryLevel = MemoryLevel.L2, memoryType = type,
        sourceKind = MemorySourceKind.PRIVATE_CHAT, sourceRefId = "source-$id",
        sessionId = "session-$id", content = "合成证据 $id",
        importance = importance, privacy = "private", createdAt = now, updatedAt = now,
        topicKey = key,
    )

    @Test
    fun unstableHigherScoreGroupDoesNotStarveStableCandidate() {
        val transient = (1L..4L).map { item(it, "event", "event:临时闲聊", 79) }
        val stable = (5L..7L).map {
            item(it, "preference_expression", "fact:positive:user|prefer|茶", 55)
        }
        val picked = assertNotNull(rules.pickPromotionTopic(transient + stable, 3, requireStable = true))
        assertEquals(stable.map { it.id }.toSet(), picked.items.map { it.id }.toSet())
        assertEquals("fact:positive:user|prefer|茶", picked.topicKey)
    }

    @Test
    fun mixedPreferencesKeepAggregateKeyWithoutInventingSpecificObject() {
        val items = listOf("咖啡", "茶", "果汁").mapIndexed { index, objectText ->
            item(index.toLong(), "preference_expression", "fact:positive:user|prefer|$objectText", 55)
        }
        assertEquals("fact:positive:user|prefer|汇总",
            assertNotNull(rules.pickPromotionTopic(items, 20)).topicKey)
    }

    @Test
    fun identicalConditionalPreferencesKeepTheFullFact() {
        val key = "fact:positive:user|prefer|咖啡|q=早餐,不加糖"
        val items = (1L..3L).map { item(it, "preference_expression", key, 55) }
        assertEquals(key, assertNotNull(rules.pickPromotionTopic(items, 20)).topicKey)
    }

    @Test
    fun mixedConditionsAndObjectModifiersDoNotProduceAnUnconditionalFact() {
        for (values in listOf(
            listOf("咖啡|q=早餐", "咖啡|q=下午", "咖啡"),
            listOf("咖啡不加糖", "咖啡加奶", "咖啡"),
        )) {
            val items = values.mapIndexed { index, value ->
                item(index.toLong() + 1, "preference_expression", "fact:positive:user|prefer|$value", 55)
            }
            assertEquals("fact:positive:user|prefer|汇总",
                assertNotNull(rules.pickPromotionTopic(items, 20)).topicKey)
        }
    }

    @Test
    fun singleValuedFactsRequireMatchingConditions() {
        val key = "fact:positive:user|reside|咖啡店楼上|q=装修期间"
        val matching = (1L..3L).map { item(it, "event", key, 55) }
        assertEquals(key, assertNotNull(rules.pickPromotionTopic(matching, 20)).topicKey)
        val conflicting = matching.take(2) + item(3, "event", "fact:positive:user|reside|咖啡店楼上", 55)
        assertNull(rules.pickPromotionTopic(conflicting, 20))
    }
}
