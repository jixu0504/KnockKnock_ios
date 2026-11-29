package com.rhodes.privatechat.shared.photogen

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 场景构建单测（0.4.0 / P2-2）。
 *
 * 覆盖：模型成功 → 采用；模型超时 / 抛异常 / 输出不合规 → 本地兜底；
 * 兜底关键词（地点+动作+光线）；隐私（用户昵称不得进场景）。
 */
class PhotoSceneBuilderTest {

    private fun context(turns: List<PhotoDialogueTurn>) = PhotoContextProvider { _, _ -> turns }

    private val noodleTurns = listOf(
        PhotoDialogueTurn(fromOperator = false, text = "我今晚想在拉面店吃"),
        PhotoDialogueTurn(fromOperator = true, text = "那家吧台的灯很暖"),
    )

    @Test
    fun modelOutputIsUsedWhenValid() = runBlocking {
        val builder = PhotoSceneBuilder(
            context = context(noodleTurns),
            extractor = PhotoSceneExtractor { _, user ->
                assertTrue(user.contains("角色：希希芙"))
                "拉面店吧台前，正挑起一筷子拉面\n暖黄吊灯"
            },
        )
        val scene = builder.build("session_zzz008", "希希芙", seedText = "发张照片看看")
        assertTrue(scene.fromModel)
        assertEquals("拉面店吧台前，正挑起一筷子拉面", scene.text)
        assertEquals("暖黄吊灯", scene.lighting)
        assertEquals(PhotoSceneSources.MODEL, scene.source)
        assertTrue(scene.combined.contains("拉面"))
    }

    @Test
    fun modelTimeoutFallsBackToHeuristic() = runBlocking {
        val builder = PhotoSceneBuilder(
            context = context(noodleTurns),
            extractor = PhotoSceneExtractor { _, _ ->
                delay(500)
                "拉面店吧台前\n暖黄吊灯"
            },
            timeoutMillis = 30,
        )
        val scene = builder.build("session_zzz008", "安比")
        assertFalse(scene.fromModel)
        assertEquals(PhotoSceneSources.HEURISTIC, scene.source)
        assertTrue(scene.text.contains("拉面店"), "兜底应命中地点关键词：${scene.text}")
        assertTrue(scene.text.contains("安比"))
        assertTrue(scene.lighting.isNotBlank())
    }

    @Test
    fun modelExceptionFallsBackWithoutThrowing() = runBlocking {
        val builder = PhotoSceneBuilder(
            context = context(noodleTurns),
            extractor = PhotoSceneExtractor { _, _ -> throw IllegalStateException("provider down") },
        )
        val scene = builder.build("session_zzz008", "安比")
        assertEquals(PhotoSceneSources.HEURISTIC, scene.source)
        assertTrue(scene.detail.contains("模型抽取失败"))
    }

    @Test
    fun unsafeModelOutputIsReplacedByHeuristic() = runBlocking {
        val builder = PhotoSceneBuilder(
            context = context(noodleTurns),
            extractor = PhotoSceneExtractor { _, _ -> "抱歉，我无法描述这个场景\n" },
            blockedTerms = { listOf("小明") },
        )
        val scene = builder.build("session_zzz008", "安比")
        assertFalse(scene.fromModel)
        assertFalse(scene.text.contains("抱歉"))
    }

    @Test
    fun blockedNicknameNeverSurvivesFallback() = runBlocking {
        val builder = PhotoSceneBuilder(
            context = context(noodleTurns),
            extractor = PhotoSceneExtractor { _, _ -> "小明在便利店门口\n冷白灯牌" },
            blockedTerms = { listOf("小明") },
        )
        val scene = builder.build("session_zzz008", "安比")
        assertFalse(scene.combined.contains("小明"))
    }

    @Test
    fun heuristicExtractsLocationActionAndLighting() {
        val (scene, lighting, source) = heuristicScene(
            "11号",
            listOf("刚在拉面店吃了碗面，今晚还要加班到很晚"),
        )
        assertEquals(PhotoSceneSources.HEURISTIC, source)
        assertTrue(scene.startsWith("11号"))
        assertTrue(scene.contains("拉面店吧台前"))
        assertTrue(scene.contains("一筷子拉面"))
        assertTrue(lighting.isNotBlank())
        assertTrue(scene.length <= 40)
    }

    @Test
    fun heuristicUsesDefaultSceneWithoutKeywords() {
        val (scene, lighting, source) = heuristicScene("安比", listOf("嗯", "好"))
        assertEquals(PhotoSceneSources.DEFAULT, source)
        assertTrue(scene.contains("房间"))
        assertEquals(PhotoPromptTemplates.DEFAULT_LIGHTING, lighting)
    }

    @Test
    fun heuristicHandlesMissingContext() = runBlocking {
        val builder = PhotoSceneBuilder(context = context(emptyList()), extractor = null)
        val scene = builder.build("session_x", "安比")
        assertEquals(PhotoSceneSources.DEFAULT, scene.source)
        assertTrue(scene.detail.contains("未注入场景抽取器"))
    }

    @Test
    fun parseExtractedSceneAcceptsCommonModelShapes() {
        val twoLines = parseExtractedScene("场景：深夜便利店门口，拎着关东煮\n光照：头顶冷白灯牌")
        assertEquals("深夜便利店门口，拎着关东煮", twoLines?.first)
        assertEquals("头顶冷白灯牌", twoLines?.second)

        val oneLine = parseExtractedScene("- 在天台吹风")
        assertEquals("在天台吹风", oneLine?.first)
        assertEquals("", oneLine?.second)

        assertEquals(null, parseExtractedScene("   \n \n"))
    }
}