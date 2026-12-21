package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.domain.persona.definition.*
import kotlin.test.*

class ImpressionEvolutionTest {
    private val now = 200 * ImpressionEvolution.DAY
    private val key = "fact:positive:user|prefer|柠檬茶"
    private fun obs(age: Int, source: String = "$age") =
        ImpressionEvolution.Observation(source, now - age * ImpressionEvolution.DAY, key)

    @Test fun independentObservationsOnly() {
        fun stage(vararg ages: Int) = ImpressionEvolution.read(key, ages.map { obs(it) }, now)?.stage
        assertNull(stage(-1))
        assertEquals("初步印象", stage(0, 0))
        assertEquals("最近留意到", stage(0, 1, 2))
        assertEquals("长期观察", stage(0, 1, 7))
        assertEquals("近况待确认", stage(60))
        assertEquals("旧印象", ImpressionEvolution.read(key, listOf(obs(90), obs(0,"90")), now)?.stage)
    }

    @Test fun perspectiveNeverChangesEvidence() {
        val refs = listOf(obs(0), obs(3), obs(9))
        fun view(id: String) = ImpressionEvolution.read(key, refs, now,
            CharacterDefinitionProfile(coreTraits = listOf(TraitSpec(id, 0.9))))!!
        assertNotEquals(view("warmth").text, view("reserve").text)
        assertEquals(view("warmth").confidence, view("reserve").confidence)
        assertEquals("有待确认", ImpressionEvolution.read(key, refs, now, conflict = true)?.stage)
        val mixed = key.replace("柠檬茶", "汇总")
        val grouped = ImpressionEvolution.read(mixed, refs.map { it.copy(topic = mixed) }, now,
            aggregateEvidence = "以前喜欢茶，最近喜欢咖啡")!!
        assertEquals("反复聊到的话题", grouped.stage)
        assertFalse(grouped.text.contains("汇总"))
        assertFalse(grouped.text.contains("一直喜欢"))
        for (other in listOf(key.replace("positive","negative"),key.replace("柠檬茶","汇总"),key.replace("user","other")))
            assertNull(ImpressionEvolution.read(other, refs.map { it.copy(topic = other) }, now))
    }

    @Test fun intentionsAndRevisions() {
        fun read(predicate: String, ages: List<Int>, against: List<Int> = emptyList()): ImpressionEvolution.Reading {
            val topic = "fact:positive:user|$predicate|合成事项"
            return ImpressionEvolution.read(topic, ages.map { obs(it).copy(topic=topic) }, now,
                contrary=against.map { obs(it).at })!!
        }
        assertEquals("有待确认", read("prefer",listOf(2), listOf(0)).stage)
        assertEquals("近期变化", read("prefer",listOf(3,0), listOf(9)).stage)
        assertEquals("已发生变化", read("prefer",listOf(9), listOf(3,0)).stage)
        assertEquals("初步印象", read("prefer",listOf(0), listOf(100)).stage)
        assertTrue("催促" in read("promise", listOf(9,4,0)).text)
        assertTrue("似乎" in read("plan", listOf(9,4,0)).text)
        assertTrue("我猜" in read("study", listOf(9,4,0)).text)
    }
}
