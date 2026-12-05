package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 场景分档（task-37，零 schema 变更）：标签写入 contexts、自动判定规则、检索闸门。
 */
class PlfSceneTest {

    @Test
    fun normalizeAcceptsAliasesAndDefaultsToUnknown() {
        assertEquals(PlfScene.DAILY, PlfScene.normalize("daily"))
        assertEquals(PlfScene.STORY, PlfScene.normalize("剧情"))
        assertEquals(PlfScene.COMBAT, PlfScene.normalize("战斗"))
        assertEquals(PlfScene.SOCIAL, PlfScene.normalize("社交"))
        assertEquals(PlfScene.EMOTIONAL, PlfScene.normalize("情绪"))
        assertEquals(PlfScene.UNKNOWN, PlfScene.normalize(""))
        assertEquals(PlfScene.UNKNOWN, PlfScene.normalize(null))
        assertEquals(PlfScene.UNKNOWN, PlfScene.normalize("随便写的"))
        assertEquals("scene:story", PlfScene.tag("剧情"))
        assertEquals(setOf(PlfScene.STORY), PlfScene.tagsOf(setOf("food", "scene:story")))
        assertEquals(PlfScene.STORY, PlfScene.sceneOf(setOf("food", "scene:story")))
        assertEquals(PlfScene.DAILY, PlfScene.sceneOf(setOf("scene:daily", "scene:story")))
    }

    @Test
    fun classifyMatchesCrawlSpecExamples() {
        // 爬取规格 §1 的示例：日常/口语
        assertEquals(PlfScene.DAILY, PlfScene.classify("收队了 面还烫的"))
        assertEquals(PlfScene.DAILY, PlfScene.classify("这破天气，伞又忘在工位上了"))
        // 社交互动
        assertEquals(PlfScene.SOCIAL, PlfScene.classify("麻烦你了 等我一下"))
        assertEquals(PlfScene.SOCIAL, PlfScene.classify("……行吧，随你。"))
        // 战斗
        assertEquals(PlfScene.COMBAT, PlfScene.classify("敌人从东侧包过来了 掩护我撤退！"))
        // 主线/设定/严肃对白（专名密度高）
        assertEquals(PlfScene.STORY, PlfScene.classify("新艾利都的以太浓度又升了 别靠近空洞。"))
        assertEquals(PlfScene.STORY, PlfScene.classify("记住，代理人守则第一条：不得向普通人透露空洞的存在。"))
        // 明显情绪
        assertEquals(PlfScene.EMOTIONAL, PlfScene.classify("累死了 真的好累"))
        // 拿不准 → unknown（保守）
        assertEquals(PlfScene.UNKNOWN, PlfScene.classify("综上所述，关于后续安排我需要再确认一遍相关细节与流程"))
    }

    @Test
    fun dailySceneExcludesStoryAndUnknownFeatures() {
        // 特征场景标签 → 日常类当前场景
        assertFalse(PlfScene.allowedFor(PlfScene.DAILY, setOf(PlfScene.STORY)))
        assertFalse(PlfScene.allowedFor(PlfScene.DAILY, setOf(PlfScene.UNKNOWN)))
        assertFalse(PlfScene.allowedFor(PlfScene.SOCIAL, setOf(PlfScene.STORY, PlfScene.UNKNOWN)))
        assertFalse(PlfScene.allowedFor(PlfScene.EMOTIONAL, setOf(PlfScene.STORY)))
        // 日常类特征在日常可用
        assertTrue(PlfScene.allowedFor(PlfScene.DAILY, setOf(PlfScene.DAILY)))
        assertTrue(PlfScene.allowedFor(PlfScene.DAILY, setOf(PlfScene.DAILY, PlfScene.STORY)))
        // 剧情/战斗场景全部放开
        assertTrue(PlfScene.allowedFor(PlfScene.STORY, setOf(PlfScene.STORY)))
        assertTrue(PlfScene.allowedFor(PlfScene.COMBAT, setOf(PlfScene.STORY)))
        // 老数据（无 scene 标签）不设限
        assertTrue(PlfScene.allowedFor(PlfScene.DAILY, emptySet()))
    }

    @Test
    fun ingestionWritesSceneTagFromExplicitOrAutoClassify() {
        val store = PlfMemoryStore()
        val plf = service(store)

        plf.importTexts(PlfTestSupport.OP, listOf("敌人从东侧包过来了 掩护我撤退！"), nowMs = PlfTestSupport.NOW, scene = "combat")
        plf.importTexts(PlfTestSupport.OP, listOf("收队了 面还烫的"), nowMs = PlfTestSupport.NOW, scene = "")
        plf.importTexts(PlfTestSupport.OP, listOf("今天走了两公里"), nowMs = PlfTestSupport.NOW) // null → auto

        val scenes = store.samples(PlfTestSupport.OP).map { it.scene }
        assertEquals(listOf(PlfScene.COMBAT, PlfScene.UNKNOWN, PlfScene.DAILY), scenes)
        assertTrue(store.samples(PlfTestSupport.OP).all { sample -> sample.contexts.any { it.startsWith("scene:") } })
    }

    @Test
    fun v2RawDeliveryFormatsAreAccepted() {
        val store = PlfMemoryStore()
        val plf = service(store)
        // v2 爬取原始交付：roles + lines，无 scene
        val v2 = """
            {"roles":[
              {"name":"「11号」","operatorId":"zzz043","source":"voice","lines":["收队了 面还烫的","今天走了两公里"]}
            ]}
        """.trimIndent()
        val results = plf.importBuiltinFromJson(v2, PlfTestSupport.NOW)
        assertEquals(1, results.size)
        assertEquals(2, results.first().inserted)
        assertEquals(2, store.samples("zzz043").size)
        assertTrue(store.samples("zzz043").all { it.scene == PlfScene.DAILY })

        // 极简 map：{"operatorId": ["台词", ...]}
        val mapped = """{"zzz044":["新艾利都的以太浓度又升了","巡逻路线换了"]}"""
        val mappedResults = plf.importBuiltinFromJson(mapped, PlfTestSupport.NOW)
        assertEquals(1, mappedResults.size)
        assertEquals(2, mappedResults.first().inserted)
    }

    @Test
    fun builtinBundleSceneIsPreservedAndMissingSceneAutoClassifies() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val json = """
            {"version":1,"bundles":[
              {"operatorId":"zzz001","source":"voice","scene":"story","texts":["新艾利都的以太浓度又升了","记住，不得向普通人透露空洞的存在"]},
              {"operatorId":"zzz001","source":"voice","texts":["今天走了两公里","咖啡还是那家"]}
            ]}
        """.trimIndent()
        val results = plf.importBuiltinFromJson(json, PlfTestSupport.NOW)
        assertEquals(2, results.size, "同角色不同 scene 拆成两个 bundle")
        assertEquals(2 + 2, results.sumOf { it.inserted })

        val samples = store.samples("zzz001")
        assertEquals(2, samples.count { it.scene == PlfScene.STORY })
        assertTrue(samples.filter { it.scene == PlfScene.STORY }.all { it.provenance == PlfProvenance.BUILTIN.key })
        assertEquals(0, samples.count { it.scene == PlfScene.UNKNOWN }, "缺 scene 的语料应逐行自动判定")
    }
}