package com.rhodes.privatechat.shared.domain.persona

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 0.7.1 · 本地情绪触发判断（规则，纯文本输入 → 强度/起因/挂账）。
 *
 * 冒犯/贬低/威胁 → HOSTILE（至少 3，权重和最高 9）；道歉/示好 → SOOTHING（2，降档）；
 * 普通对话 → null（不动现有情绪）。
 */
class UserEmotionTriggerTest {

    @Test
    fun hostileInsultsProduceHostileImpulseWithCause() {
        val a = UserEmotionTrigger.judge("你能不能别这么啰嗦，烦死了。")!!
        assertEquals(MoodImpulse.Kind.HOSTILE, a.kind)
        assertTrue(a.intensity >= 3)
        assertTrue(a.cause.contains("烦死") || a.cause.contains("啰嗦"))
        assertTrue(a.tab)

        val b = UserEmotionTrigger.judge("说真的，我觉得你没什么用，什么都要靠我。")!!
        assertTrue(b.intensity >= 3)
        assertTrue(b.cause.contains("没用") || b.cause.contains("没什么用"))
        assertTrue(b.tab)
    }

    @Test
    fun repeatedBangsPushIntensityUpAndClampAtNine() {
        val heavy = UserEmotionTrigger.judge("滚！！废物！！")!!
        assertTrue(heavy.intensity >= 5)
        assertTrue(heavy.intensity <= 9)
        assertEquals(MoodImpulse.Kind.HOSTILE, heavy.kind)
    }

    @Test
    fun apologyOrWarmthProducesSoothingImpulse() {
        val a = UserEmotionTrigger.judge("……对不起，我刚才说的都不是真心话。")!!
        assertEquals(MoodImpulse.Kind.SOOTHING, a.kind)
        assertEquals(2, a.intensity)
        assertTrue(!a.tab)
        assertEquals(MoodImpulse.Kind.SOOTHING, UserEmotionTrigger.judge("我陪着你，不走。")!!.kind)
    }

    @Test
    fun neutralTextReturnsNull() {
        assertNull(UserEmotionTrigger.judge("今天天气不错，中午吃什么？"))
        assertNull(UserEmotionTrigger.judge(""))
        assertNull(UserEmotionTrigger.judge(null))
    }

    @Test
    fun promptHintIsEmptyForNullAndDescribesBothKinds() {
        assertEquals("", UserEmotionTrigger.promptHint(null))
        val hostile = UserEmotionTrigger.promptHint(UserEmotionTrigger.judge("你真没用"))
        assertTrue(hostile.contains("【本轮情绪触发】") && hostile.contains("不开心").not() && hostile.contains("不高兴"))
        val soothe = UserEmotionTrigger.promptHint(UserEmotionTrigger.judge("对不起"))
        assertTrue(soothe.contains("【本轮情绪触发】") && soothe.contains("道歉"))
    }
}
