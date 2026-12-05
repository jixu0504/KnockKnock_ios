package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.byKey
import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.requireFeature
import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.samples
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 七维提取正确性：固定样本断言具体特征值（全部纯本机规则，不涉及模型）。
 */
class PlfFeatureExtractorTest {

    private val extractor = PlfFeatureExtractor()

    // ---------------- Lexical ----------------

    @Test
    fun lexicalExtractsParticlesSlangPhrasesAndCodeSwitching() {
        val samples = samples(
            "咖啡还是那家啊 有点苦",
            "今天的咖啡有点苦 但是还行",
            "这杯 coffee 有点苦 绷不住了",
        )
        val result = extractor.extract(PlfTestSupport.OP, samples, nowMs = PlfTestSupport.NOW)
        val byKey = result.byKey()

        // 语气词「啊」：1 条样本
        val particle = byKey.getValue(PlfFeatureKeys.particle("啊"))
        assertEquals(1, particle.sampleCount)
        assertEquals(1, particle.occurrenceCount)
        assertEquals(PlfCategory.LEXICAL, particle.category)
        assertEquals(PlfOrigin.OBSERVED, particle.origin)
        assertTrue(particle.evidence.isNotEmpty())
        assertTrue(particle.evidence.first().excerpt.contains("啊"))

        // 网络语「绷不住了」
        assertTrue(PlfFeatureKeys.slang("绷不住了") in byKey, "实际特征：${byKey.keys}")
        // 高频 2 字词「咖啡」：前两条样本出现（第三条是 latin「coffee」）
        val coffee = byKey.getValue(PlfFeatureKeys.phrase("咖啡"))
        assertEquals(2, coffee.sampleCount)
        assertEquals(2, coffee.occurrenceCount)
        // 3 字短语「有点苦」，文档频率 3
        val bitter = byKey.getValue(PlfFeatureKeys.phrase("有点苦"))
        assertEquals(3, bitter.sampleCount)

        // 中英混排：只有第 3 条
        val switching = byKey.getValue(PlfFeatureKeys.LEXICAL_CODE_SWITCHING)
        assertEquals(1, switching.sampleCount)
        PlfTestSupport.assertClose(1.0 / 3.0, switching.value.value)

        // 句中位置被记录
        assertTrue(particle.value.extra.containsKey("position"))
    }

    @Test
    fun lexicalPossessiveExpressionDetected() {
        val result = extractor.extract(
            PlfTestSupport.OP,
            samples("我的咖啡凉了", "我家的猫又睡了", "今天下雨"),
            nowMs = PlfTestSupport.NOW,
        )
        val feature = result.requireFeature(PlfFeatureKeys.LEXICAL_POSSESSIVE)
        assertEquals(2, feature.sampleCount)
    }

    // ---------------- Syntactic ----------------

    private val syntacticSamples = samples(
        "困",
        "今天跑了五公里 累死了",
        "昨天晚上在楼下看到一只黑猫 它蹲在电箱上看了我很久 然后我就走了 回家之后才想起来没拍照。",
    )

    @Test
    fun syntacticLengthStatsAndDistribution() {
        val result = extractor.extract(PlfTestSupport.OP, syntacticSamples, nowMs = PlfTestSupport.NOW)
        val byKey = result.byKey()
        val lengths = syntacticSamples.map { PlfText.visibleLength(it.text) }

        PlfTestSupport.assertClose(PlfText.mean(lengths), byKey.getValue(PlfFeatureKeys.SYNTACTIC_LENGTH_MEAN).value.value)
        assertEquals(10.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_LENGTH_MEDIAN).value.value)
        PlfTestSupport.assertClose(1.0 / 3.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_SHORT_RATIO).value.value)
        PlfTestSupport.assertClose(1.0 / 3.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_MID_RATIO).value.value)
        PlfTestSupport.assertClose(1.0 / 3.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_LONG_RATIO).value.value)

        // 主语省略：只有最后一条有「我」
        PlfTestSupport.assertClose(2.0 / 3.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_SUBJECT_OMISSION).value.value)
        PlfTestSupport.assertClose(1.0 / 3.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_FIRST_PERSON).value.value)

        // 感叹 / 疑问都为 0，所以陈述率 = 1
        assertEquals(0.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_QUESTION).value.value)
        assertEquals(0.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_EXCLAMATION).value.value)
        assertEquals(1.0, byKey.getValue(PlfFeatureKeys.SYNTACTIC_STATEMENT).value.value)
    }

    @Test
    fun syntacticFragmentRatioCountsUnterminatedSentences() {
        val result = extractor.extract(PlfTestSupport.OP, syntacticSamples, nowMs = PlfTestSupport.NOW)
        // 前两条无句尾标点（碎片），最后一条以「。」收尾
        val fragment = result.requireFeature(PlfFeatureKeys.SYNTACTIC_FRAGMENT_RATIO)
        PlfTestSupport.assertClose(2.0 / 3.0, fragment.value.value)
        assertEquals(2, fragment.sampleCount)
    }

    @Test
    fun syntacticRepeatAndCoordination() {
        val result = extractor.extract(
            PlfTestSupport.OP,
            samples("慢慢 慢慢来", "买了苹果、梨、还有橘子", "今天正常"),
            nowMs = PlfTestSupport.NOW,
        )
        assertTrue(result.requireFeature(PlfFeatureKeys.SYNTACTIC_REPEAT).value.value > 0.0)
        assertTrue(result.requireFeature(PlfFeatureKeys.SYNTACTIC_COORDINATION).value.value > 0.0)
    }

    // ---------------- Orthographic ----------------

    @Test
    fun orthographicPunctuationEmojiAndLayout() {
        val set = samples(
            "困",
            "今天跑了五公里 累死了",
            "昨天晚上在楼下看到一只黑猫 它蹲在电箱上看了我很久。",
            "烦，不想动😩\n明天再说吧",
        )
        val result = extractor.extract(PlfTestSupport.OP, set, nowMs = PlfTestSupport.NOW)
        val byKey = result.byKey()

        PlfTestSupport.assertClose(0.25, byKey.getValue(PlfFeatureKeys.ORTHOGRAPHIC_TERMINAL_PERIOD).value.value)
        PlfTestSupport.assertClose(0.25, byKey.getValue(PlfFeatureKeys.ORTHOGRAPHIC_TERMINAL_ANY).value.value)
        PlfTestSupport.assertClose(0.5, byKey.getValue(PlfFeatureKeys.ORTHOGRAPHIC_SPACE_BREAK).value.value)
        PlfTestSupport.assertClose(0.25, byKey.getValue(PlfFeatureKeys.ORTHOGRAPHIC_NEWLINE).value.value)

        // 标点频率：句号 / 逗号各 1 条样本
        PlfTestSupport.assertClose(0.25, byKey.getValue(PlfFeatureKeys.punct('。')).value.value)
        PlfTestSupport.assertClose(0.25, byKey.getValue(PlfFeatureKeys.punct('，')).value.value)

        // emoji：😩 属于 face
        val emoji = byKey.getValue(PlfFeatureKeys.ORTHOGRAPHIC_EMOJI)
        assertEquals(1, emoji.sampleCount)
        val face = byKey.getValue(PlfFeatureKeys.emojiType("face"))
        assertEquals(1, face.sampleCount)
        assertEquals(1, face.value.count)
        // 样本「烦，不想动😩\n明天再说吧」→ emoji 在中间，不在结尾
        assertEquals(0.0, byKey[PlfFeatureKeys.ORTHOGRAPHIC_EMOJI_END]?.value?.value ?: 0.0)
    }

    // ---------------- Pragmatic ----------------

    @Test
    fun pragmaticNineCategoryDistribution() {
        val result = extractor.extract(
            PlfTestSupport.OP,
            samples(
                "烦死了 又是加班 真受不了",
                "今天去看了电影 然后回家就睡了",
                "笑死 哈哈 好家伙",
                "我觉得这个安排挺好的 说不上特别但也还行",
                "会议改到三点 地址在B栋",
            ),
            nowMs = PlfTestSupport.NOW,
        )
        val byKey = result.byKey()
        assertEquals(1, byKey.getValue(PlfFeatureKeys.pragmatic(PlfPragmatic.COMPLAINT)).sampleCount)
        assertEquals(1, byKey.getValue(PlfFeatureKeys.pragmatic(PlfPragmatic.DAILY_RECORD)).sampleCount)
        assertEquals(1, byKey.getValue(PlfFeatureKeys.pragmatic(PlfPragmatic.INSTANT_REACTION)).sampleCount)
        assertEquals(1, byKey.getValue(PlfFeatureKeys.pragmatic(PlfPragmatic.SELF_EXPRESSION)).sampleCount)
        assertEquals(1, byKey.getValue(PlfFeatureKeys.pragmatic(PlfPragmatic.INFO_RECORD)).sampleCount)
    }

    // ---------------- Emotional ----------------

    @Test
    fun emotionalDimensionsWithContexts() {
        val result = extractor.extract(
            PlfTestSupport.OP,
            samples(
                "累死了 今天跑了五公里",
                "胃疼 头也疼",
                "我真服了自己",
                "真棒 呵呵",
                "可能我活在梦里",
                "还行 就这样",
                "没事 都行",
                "明天去交表",
            ),
            nowMs = PlfTestSupport.NOW,
        )
        val byKey = result.byKey()
        for (key in listOf(
            PlfFeatureKeys.EMOTIONAL_DIRECT,
            PlfFeatureKeys.EMOTIONAL_BODY,
            PlfFeatureKeys.EMOTIONAL_SELF_DEPRECATION,
            PlfFeatureKeys.EMOTIONAL_IRONY,
            PlfFeatureKeys.EMOTIONAL_ABSURD,
            PlfFeatureKeys.EMOTIONAL_UNDERSTATEMENT,
            PlfFeatureKeys.EMOTIONAL_HIDDEN,
            PlfFeatureKeys.EMOTIONAL_PLAIN,
        )) {
            assertTrue(key in byKey, "缺少情绪维度 $key；实际：${byKey.keys}")
        }
        // 「情绪必须同时记录情境」：证据与特征都带 contexts
        val direct = result.requireFeature(PlfFeatureKeys.EMOTIONAL_DIRECT)
        assertTrue(direct.contexts.isNotEmpty())
        assertTrue(direct.evidence.all { it.contextTag.isNotEmpty() }, "证据需带情境：${direct.evidence}")
    }

    // ---------------- Discourse ----------------

    @Test
    fun discourseBackgroundCausalAndNarrativeCompletion() {
        val result = extractor.extract(
            PlfTestSupport.OP,
            samples(
                "当时在下雨。所以我没去。后来他也没来。",
                "今天正常。",
            ),
            nowMs = PlfTestSupport.NOW,
        )
        val byKey = result.byKey()
        val background = result.requireFeature(PlfFeatureKeys.DISCOURSE_BACKGROUND)
        assertEquals(1, background.sampleCount)
        val causal = result.requireFeature(PlfFeatureKeys.DISCOURSE_CAUSAL)
        assertTrue(causal.value.value > 0.0)
        val completion = result.requireFeature(PlfFeatureKeys.DISCOURSE_NARRATIVE_COMPLETION)
        assertEquals(1, completion.sampleCount)
        // 开头/结尾习惯存在
        assertTrue(byKey.keys.any { it.startsWith("discourse.opening.") })
        assertTrue(byKey.keys.any { it.startsWith("discourse.closing.") })
    }

    // ---------------- 数值载体 ----------------

    @Test
    fun featureValueJsonRoundTrip() {
        val value = PlfFeatureValue(
            value = 0.5,
            count = 3,
            samples = 2,
            extra = mapOf("position" to "mid", "terms" to "累/烦"),
        )
        val parsed = PlfFeatureValue.parse(value.toJson())
        assertEquals(value, parsed)
        assertEquals(PlfFeatureValue.EMPTY_VALUE, PlfFeatureValue.parse("{bad json"))
    }
}