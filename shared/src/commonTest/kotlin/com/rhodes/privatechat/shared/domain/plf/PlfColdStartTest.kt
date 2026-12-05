package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 冷启动（task-37）：自动预设为主、手动校准可选；答案 → 特征映射正确且幂等。
 */
class PlfColdStartTest {

    private val now = PlfTestSupport.NOW

    private fun persona(text: String) = PlfPersonaInference.Input(privatePrompt = text)

    @Test
    fun specJsonHasEightQuestionsWithRenderableOptions() {
        val root = Json.parseToJsonElement(PlfColdStart.specJson()).jsonObject
        assertEquals(1, (root["version"] as JsonPrimitive).content.toInt())
        assertEquals(true, (root["optional"] as JsonPrimitive).content.toBoolean())
        val questions = root["questions"]!!.jsonArray
        assertEquals(8, questions.size)
        assertEquals(
            setOf(
                "sentence_length", "punctuation", "emoji", "address",
                "complaint", "slang", "ending", "self_deprecation",
            ),
            questions.map { (it.jsonObject["id"] as JsonPrimitive).content }.toSet(),
        )
        questions.forEach { qElement ->
            val q = qElement.jsonObject
            assertEquals("false", (q["multiSelect"] as JsonPrimitive).content)
            val options = q["options"]!!.jsonArray
            assertTrue(options.size >= 3)
            options.forEach { oElement ->
                val o = oElement.jsonObject
                listOf("value", "label", "hint", "featureKey", "name").forEach { field ->
                    assertTrue(
                        (o[field] as? JsonPrimitive)?.content?.isNotBlank() == true,
                        "选项缺字段 $field：$o",
                    )
                }
                assertEquals(PlfFeatureKeys.humanName((o["featureKey"] as JsonPrimitive).content), (o["name"] as JsonPrimitive).content)
            }
        }
    }

    @Test
    fun manualAnswersWriteExplicitStableFeaturesAndAreIdempotent() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val answers = """{"sentence_length":"short","punctuation":"period"}"""
        val first = plf.saveColdStart(PlfTestSupport.OP, answers, now)
        assertTrue(first.ok)
        assertEquals(2, first.saved)
        val short = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("short"))
        assertNotNull(short)
        assertEquals(PlfOrigin.EXPLICIT_USER, short.origin)
        assertEquals(PlfStatus.STABLE, short.status)
        assertEquals(1.0, short.confidence)
        assertEquals("偏好短句（一句话说完）", short.name)

        // 重复保存：同一特征不新增第二行、saved 不变
        val second = plf.saveColdStart(PlfTestSupport.OP, answers, now)
        assertEquals(2, second.saved)
        assertEquals(0, second.removed)
        assertEquals(first.keys.toSet(), second.keys.toSet())
        assertEquals(2, store.features(PlfTestSupport.OP).size)

        // 换选项：旧选项键被删（幂等覆盖）
        val third = plf.saveColdStart(PlfTestSupport.OP, """{"sentence_length":"long"}""", now)
        assertEquals(1, third.saved)
        assertEquals(1, third.removed)
        assertNotNull(store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("long")))
        assertEquals(null, store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("short")))
        // 剩下：length.pref_long（本次）+ punctuation period（第一次的答案保持不变）
        assertEquals(2, store.features(PlfTestSupport.OP).size)
    }

    @Test
    fun manualAnswersAcceptNestedShapeAndIgnoreUnknown() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val nested = """{"answers":{"emoji":"often","不存在的题":"x","sentence_length":"不存在的选项"}}"""
        val result = plf.saveColdStart(PlfTestSupport.OP, nested, now)
        assertEquals(1, result.saved)
        assertNotNull(store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.emojiHabit("often")))
        // 无法解析 → ok=false 且不写
        val bad = plf.saveColdStart("zzz999", "{not json", now)
        assertTrue(!bad.ok)
        assertEquals(0, store.features("zzz999").size)
    }

    @Test
    fun autoColdStartWritesInferredLowConfidenceFeatures() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val result = plf.autoColdStart(PlfTestSupport.OP, persona("寡言 惜字 不爱说话"), now)
        assertTrue(result.ok)
        assertEquals(PlfColdStart.MODE_AUTO, result.mode)
        assertEquals(8, result.wrote)
        assertTrue("terse" in result.traits)

        val length = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("short"))
        assertNotNull(length)
        assertEquals(PlfOrigin.INFERRED, length.origin, "自动预设不能伪装成 explicit_user")
        assertEquals(PlfStatus.OBSERVED, length.status)
        assertTrue(length.confidence in 0.3..0.4, "实际 ${length.confidence}")
        assertEquals(PlfFeatureKeys.humanName(PlfFeatureKeys.lengthPref("short")), length.name)
        val address = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.addressMode("none"))
        assertNotNull(address)
    }

    @Test
    fun differentPersonasProduceDifferentPresetKeys() {
        val terseStore = PlfMemoryStore()
        val talkativeStore = PlfMemoryStore()
        val terse = service(terseStore).autoColdStart(PlfTestSupport.OP, persona("寡言 惜字 冷淡"), now)
        val talkative = service(talkativeStore).autoColdStart(PlfTestSupport.OP, persona("活泼 话多 爱笑"), now)
        assertNotEquals(terse.keys.toSet(), talkative.keys.toSet())
        assertNotNull(terseStore.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("short")))
        assertNotNull(talkativeStore.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("medium")))
        assertNotNull(talkativeStore.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.emojiHabit("often")))
        assertNotNull(terseStore.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.emojiHabit("none")))
        assertTrue("talkative" in talkative.traits)
    }

    @Test
    fun personaWithoutKeywordsFallsBackToNeutralPreset() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val result = plf.autoColdStart(PlfTestSupport.OP, PlfPersonaInference.Input(privatePrompt = "一名普通的代理人。"), now)
        assertEquals(8, result.wrote)
        assertTrue(result.traits.isEmpty())
        assertNotNull(store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("medium")))
    }

    @Test
    fun autoColdStartNeverOverwritesManualCalibration() {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.saveColdStart(PlfTestSupport.OP, """{"sentence_length":"short"}""", now)
        val auto = plf.autoColdStart(PlfTestSupport.OP, persona("活泼 话多"), now)
        // 该题已有手动答案 → 整题跳过
        assertTrue(auto.skipped >= 1)
        val lengthKeys = store.features(PlfTestSupport.OP).filter { it.featureKey.startsWith("syntactic.length.pref_") }
        assertEquals(1, lengthKeys.size, "同题只能有一条长度偏好：${lengthKeys.map { it.featureKey }}")
        assertEquals(PlfOrigin.EXPLICIT_USER, lengthKeys.single().origin)
    }

    @Test
    fun ensureColdStartIsIdempotentAndSkipsNonEmptyProfile() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val first = plf.ensureColdStart(PlfTestSupport.OP, persona("寡言"), now)
        assertEquals(8, first.wrote)
        val second = plf.ensureColdStart(PlfTestSupport.OP, persona("寡言"), now)
        assertEquals(0, second.wrote)
        assertEquals(1, second.skipped)
        assertEquals(first.keys.toSet(), store.features(PlfTestSupport.OP).map { it.featureKey }.toSet())

        // 有真实样本 → 画像非空 → ensure 不强行补初值
        val other = "zzz002"
        plf.importTexts(other, listOf("今天走了两公里", "咖啡还是那家", "嗯"), nowMs = now)
        val ensured = plf.ensureColdStart(other, persona("话多"), now)
        assertEquals(0, ensured.wrote)
        assertEquals(1, ensured.skipped)
    }

    @Test
    fun coldStartFeaturesSurviveRebuild() {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.autoColdStart(PlfTestSupport.OP, persona("寡言"), now)
        plf.importTexts(PlfTestSupport.OP, listOf("今天走了两公里", "有点累"), nowMs = now)
        val before = store.features(PlfTestSupport.OP).filter { it.featureKey.startsWith("syntactic.length.pref_") }
        assertEquals(1, before.size)
        plf.rebuild(PlfTestSupport.OP, now)
        val after = store.featureByKey(PlfTestSupport.OP, PlfFeatureKeys.lengthPref("short"))
        assertNotNull(after, "重建不得删掉自动冷启动初值")
        assertEquals(PlfOrigin.INFERRED, after.origin)
        assertEquals(before.single().confidence, after.confidence)
    }

    @Test
    fun firstRetrievalOnEmptyProfileAutoInitializesFromPersona() {
        val store = PlfMemoryStore()
        val plf = service(store)
        assertEquals(0, store.features(PlfTestSupport.OP).size)
        val block = plf.retrieveFor(
            operatorId = PlfTestSupport.OP,
            motive = "日常记录",
            text = "今天走了两公里",
            persona = "寡言，惜字如金，不爱说话",
            surface = PlfSurface.PRIVATE,
            nowMs = now,
        )
        // 首次检索：画像为空 → 自动补齐低置信初值，并立即用于本轮注入
        assertTrue(store.features(PlfTestSupport.OP).isNotEmpty())
        assertTrue(store.features(PlfTestSupport.OP).all { it.origin == PlfOrigin.INFERRED })
        assertTrue(block.enabled)
        assertTrue(block.text.contains("偏好短句") || block.text.contains("寡言"), block.text)
        // 第二次不再重复写（幂等）
        val sizeAfterFirst = store.features(PlfTestSupport.OP).size
        plf.retrieveFor(
            operatorId = PlfTestSupport.OP,
            motive = "日常记录",
            text = "今天走了两公里",
            persona = "寡言，惜字如金，不爱说话",
            surface = PlfSurface.PRIVATE,
            nowMs = now,
        )
        assertEquals(sizeAfterFirst, store.features(PlfTestSupport.OP).size)
    }

    @Test
    fun retrieverSurfacesColdStartPreferences() {
        val store = PlfMemoryStore()
        val plf = service(store)
        plf.autoColdStart(PlfTestSupport.OP, persona("寡言 惜字"), now)
        val block = plf.retrieveFor(
            operatorId = PlfTestSupport.OP,
            motive = "日常记录",
            text = "今天走了两公里",
            surface = PlfSurface.PRIVATE,
            nowMs = now,
        )
        assertTrue(block.enabled)
        assertTrue(block.text.contains("偏好短句"), block.text)
        assertTrue(block.text.contains("不用 emoji") || block.text.contains("习惯用空格断句"), block.text)
    }
}