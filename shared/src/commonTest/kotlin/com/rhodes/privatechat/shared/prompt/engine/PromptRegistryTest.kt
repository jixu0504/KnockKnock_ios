package com.rhodes.privatechat.shared.prompt.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M1-B · PromptRegistry：默认语义段定义、按 type/mode 过滤、按 priority 排序。
 */
class PromptRegistryTest {

    @Test
    fun defaultRegistryRegistersAllSeventeenSemanticSegments() {
        val all = PromptRegistry.default().all()
        assertEquals(17, all.size)
        assertEquals(PromptRegistry.DEFAULT_SPECS.map { it.id }, all.map { it.spec.id })
        assertEquals(17, all.map { it.spec.id }.toSet().size)
        val ids = all.map { it.spec.id }
        for (expected in listOf(
            "app.foundation", "persona.identity", "persona.traits", "persona.values", "persona.canon",
            "scene.mode", "scene.continuity", "behavior.decision", "state.emotion", "state.energy",
            "relationship.context", "memory.context", "impression.context", "knowledge.context",
            "user.profile", "voice.plf", "output.contract",
        )) {
            assertTrue(expected in ids, "缺少语义段 $expected")
        }
    }

    @Test
    fun coreRequiredSegmentsAreFoundationIdentityAndOutputContract() {
        val required = PromptRegistry.DEFAULT_SPECS.filter { it.required }.map { it.id }
        assertEquals(listOf("app.foundation", "persona.identity", "output.contract"), required)
    }

    @Test
    fun defaultProvidersReadValuesById() {
        val ctx = PromptAssemblyContext(
            type = "private",
            mode = "offline",
            values = mapOf("app.foundation" to "FOUNDATION-TEXT", "memory.context" to "MEM-TEXT"),
        )
        val registry = PromptRegistry.default()
        assertEquals("FOUNDATION-TEXT", registry.find("app.foundation")!!.content.content(ctx))
        assertEquals("MEM-TEXT", registry.find("memory.context")!!.content.content(ctx))
        assertEquals("", registry.find("persona.traits")!!.content.content(ctx))
    }

    @Test
    fun duplicateSegmentRegistrationIsRejected() {
        val registry = PromptRegistry()
        val spec = PromptSegmentSpec("x.test", PromptCategory.SCENE, priority = 1)
        registry.register(spec)
        assertFailsWith<IllegalArgumentException> { registry.register(spec) }
    }

    @Test
    fun candidatesFilterByModeAndTypeAndSortByPriorityStable() {
        val registry = PromptRegistry()
        registry.register(PromptSegmentSpec("a.later", PromptCategory.SCENE, priority = 30))
        registry.register(PromptSegmentSpec("b.first", PromptCategory.SCENE, priority = 10))
        registry.register(PromptSegmentSpec("c.same", PromptCategory.SCENE, priority = 20))
        registry.register(PromptSegmentSpec("d.same", PromptCategory.SCENE, priority = 20))
        registry.register(PromptSegmentSpec("e.offlineOnly", PromptCategory.SCENE, priority = 5, modes = setOf("offline")))
        registry.register(PromptSegmentSpec("f.groupOnly", PromptCategory.SCENE, priority = 5, type = "group"))

        val privateOnline = registry.candidates("private", "online").map { it.spec.id }
        assertEquals(listOf("b.first", "c.same", "d.same", "a.later"), privateOnline)

        val privateOffline = registry.candidates("private", "offline").map { it.spec.id }
        assertEquals(listOf("e.offlineOnly", "b.first", "c.same", "d.same", "a.later"), privateOffline)

        val groupOnline = registry.candidates("group", "online").map { it.spec.id }
        assertEquals(listOf("f.groupOnly", "b.first", "c.same", "d.same", "a.later"), groupOnline)
    }

    @Test
    fun findReturnsNullForUnknownId() {
        assertNull(PromptRegistry.default().find("nope"))
        assertNotNull(PromptRegistry.default().find("output.contract"))
    }
}
