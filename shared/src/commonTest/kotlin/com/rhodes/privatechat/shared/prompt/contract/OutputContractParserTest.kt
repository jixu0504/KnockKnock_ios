package com.rhodes.privatechat.shared.prompt.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M1-A · 输出协议解析器：10 字段、4 字段旧格式兼容、安全默认值、台词内假标签防护。
 */
class OutputContractParserTest {

    private val tenFieldOutput = """
        【状态】坐在沙发上看手机
        【心情】平静
        【位置】客厅
        【私聊回合状态】
        【当前主线】周末去哪玩
        【用户本轮作用】提问
        【本轮承接】用户问周末安排
        【本轮新增推进】提出两个去处
        【主线状态】继续
        【未收束事项】等用户选地点
        【台词】我还没想好，你想去哪？
    """.trimIndent()

    @Test
    fun parsesTenFieldOutputInOrder() {
        val p = OutputContractParser.parsePrivate(tenFieldOutput)
        assertEquals(
            listOf(
                OutputContract.ID_STATE, OutputContract.ID_MOOD, OutputContract.ID_LOCATION,
                OutputContract.ID_TURN_HEADER, OutputContract.ID_THREAD_TOPIC, OutputContract.ID_USER_TURN_TYPE,
                OutputContract.ID_TURN_ANCHOR, OutputContract.ID_TURN_ADVANCE, OutputContract.ID_THREAD_STATUS,
                OutputContract.ID_TURN_UNRESOLVED,
            ),
            p.appearanceOrder,
        )
        assertEquals("坐在沙发上看手机", p.get(OutputContract.ID_STATE))
        assertEquals("平静", p.get(OutputContract.ID_MOOD))
        assertEquals("客厅", p.get(OutputContract.ID_LOCATION))
        assertTrue(p.isPresent(OutputContract.ID_TURN_HEADER))
        assertEquals("周末去哪玩", p.get(OutputContract.ID_THREAD_TOPIC))
        assertEquals("提问", p.get(OutputContract.ID_USER_TURN_TYPE))
        assertEquals("用户问周末安排", p.get(OutputContract.ID_TURN_ANCHOR))
        assertEquals("提出两个去处", p.get(OutputContract.ID_TURN_ADVANCE))
        assertEquals("继续", p.get(OutputContract.ID_THREAD_STATUS))
        assertEquals("等用户选地点", p.get(OutputContract.ID_TURN_UNRESOLVED))
        assertTrue(p.missingRequired(OutputContract.PRIVATE).isEmpty())
        assertTrue(p.orderViolations(OutputContract.PRIVATE).isEmpty())
        assertEquals(tenFieldOutput.indexOf("【台词】"), p.contentStartIndex)
    }

    @Test
    fun parsesLegacyFourFieldOutputWithSafeDefaults() {
        val raw = """
            【状态】靠在沙发上
            【心情】有点困
            【位置】客厅
            【本轮简述】用户在聊周末计划
            【台词】嗯……你说。
        """.trimIndent()
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals(
            listOf(
                OutputContract.ID_STATE, OutputContract.ID_MOOD, OutputContract.ID_LOCATION,
                OutputContract.ID_CONTINUITY_BRIEF,
            ),
            p.appearanceOrder,
        )
        assertEquals("靠在沙发上", p.get(OutputContract.ID_STATE))
        assertEquals("有点困", p.get(OutputContract.ID_MOOD))
        assertEquals("客厅", p.get(OutputContract.ID_LOCATION))
        assertEquals("用户在聊周末计划", p.get(OutputContract.ID_CONTINUITY_BRIEF))
        // 4 字段缺失的 10 字段部分走安全默认值，不编造
        assertEquals("不明", p.get(OutputContract.ID_USER_TURN_TYPE))
        assertEquals("继续", p.get(OutputContract.ID_THREAD_STATUS))
        assertEquals("", p.get(OutputContract.ID_THREAD_TOPIC))
        assertEquals("", p.get(OutputContract.ID_TURN_ANCHOR))
        assertEquals("", p.get(OutputContract.ID_TURN_ADVANCE))
        assertEquals("", p.get(OutputContract.ID_TURN_UNRESOLVED))
        assertTrue(OutputContract.ID_THREAD_TOPIC in p.missingRequired(OutputContract.PRIVATE))
        assertTrue(OutputContract.ID_STATE !in p.missingRequired(OutputContract.PRIVATE))
    }

    @Test
    fun colonVariantsAndMissingColonAllParse() {
        val raw = "【状态】：站着\n【心情】: 平静\n【位置】沙发上\n【台词】好。\n"
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals("站着", p.get(OutputContract.ID_STATE))
        assertEquals("平静", p.get(OutputContract.ID_MOOD))
        assertEquals("沙发上", p.get(OutputContract.ID_LOCATION))
    }

    @Test
    fun emptyValueIsAllowedAndMarkedPresent() {
        val raw = """
            【状态】站着
            【心情】平静
            【位置】
            【私聊回合状态】
            【当前主线】周末
            【用户本轮作用】提问
            【本轮承接】问安排
            【本轮新增推进】未确认新事件
            【主线状态】继续
            【未收束事项】
            【台词】你说。
        """.trimIndent()
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals("", p.get(OutputContract.ID_LOCATION))
        assertTrue(p.isPresent(OutputContract.ID_LOCATION))
        assertEquals("", p.get(OutputContract.ID_TURN_UNRESOLVED))
        assertTrue(p.isPresent(OutputContract.ID_TURN_UNRESOLVED))
    }

    @Test
    fun enumInvalidValueFallsBackToDefaultAndValidIsKept() {
        val raw = """
            【状态】站着
            【心情】烦躁
            【位置】线上
            【私聊回合状态】
            【当前主线】被骂了
            【用户本轮作用】嘲讽
            【本轮承接】用户在贬低她
            【本轮新增推进】她表达了不满
            【主线状态】完结
            【未收束事项】对方是否道歉
            【台词】这话过分了。
        """.trimIndent()
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals("不明", p.get(OutputContract.ID_USER_TURN_TYPE))
        assertEquals("继续", p.get(OutputContract.ID_THREAD_STATUS))

        val raw2 = raw.replace("【用户本轮作用】嘲讽", "【用户本轮作用】拒绝").replace("【主线状态】完结", "【主线状态】等待用户")
        val p2 = OutputContractParser.parsePrivate(raw2)
        assertEquals("拒绝", p2.get(OutputContract.ID_USER_TURN_TYPE))
        assertEquals("等待用户", p2.get(OutputContract.ID_THREAD_STATUS))
    }

    @Test
    fun overlongValuesAreTruncatedPerFieldLimit() {
        val raw = "【状态】正坐在沙发上一边看手机一边等消息\n【心情】有点疲惫但还挺开心的样子\n【位置】客厅\n【台词】嗯。\n"
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals(10, p.get(OutputContract.ID_STATE).length)
        assertEquals(5, p.get(OutputContract.ID_MOOD).length)
    }

    @Test
    fun tagsInsideDialogueAreNeverParsedAsFields() {
        val raw = """
            【状态】站着
            【心情】平静
            【位置】客厅
            【台词】她说【状态】随便你 【心情】气死了
            【旁白】她扭头看向窗外
            【状态】假状态
            【用户本轮作用】拒绝
        """.trimIndent()
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals(listOf(OutputContract.ID_STATE, OutputContract.ID_MOOD, OutputContract.ID_LOCATION), p.appearanceOrder)
        assertEquals("平静", p.get(OutputContract.ID_MOOD))
        assertEquals("站着", p.get(OutputContract.ID_STATE))
        assertEquals("不明", p.get(OutputContract.ID_USER_TURN_TYPE))
        assertNotNull(p.contentStartIndex)
        assertEquals(raw.indexOf("【台词】"), p.contentStartIndex)
    }

    @Test
    fun duplicateLabelKeepsFirstOccurrence() {
        val raw = "【状态】坐着\n【状态】站着\n【台词】嗯。\n"
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals("坐着", p.get(OutputContract.ID_STATE))
        assertEquals(1, p.appearanceOrder.count { it == OutputContract.ID_STATE })
    }

    @Test
    fun orderViolationsAreDetected() {
        val raw = "【状态】站着\n【位置】客厅\n【心情】平静\n【台词】嗯。\n"
        val p = OutputContractParser.parsePrivate(raw)
        // appearanceOrder 保留模型实际输出顺序（没有被重排成契约顺序）
        assertEquals(
            listOf(OutputContract.ID_STATE, OutputContract.ID_LOCATION, OutputContract.ID_MOOD),
            p.appearanceOrder,
        )
        // contractOrder 是 OutputContract 规定的静态顺序
        assertEquals(
            listOf(
                OutputContract.ID_STATE, OutputContract.ID_MOOD, OutputContract.ID_LOCATION,
                OutputContract.ID_TURN_HEADER, OutputContract.ID_THREAD_TOPIC, OutputContract.ID_USER_TURN_TYPE,
                OutputContract.ID_TURN_ANCHOR, OutputContract.ID_TURN_ADVANCE, OutputContract.ID_THREAD_STATUS,
                OutputContract.ID_TURN_UNRESOLVED, OutputContract.ID_CONTINUITY_BRIEF,
            ),
            p.contractOrder(OutputContract.PRIVATE),
        )
        // 乱序检测 = appearanceOrder 与 contractOrder 的比较
        assertEquals(listOf(OutputContract.ID_MOOD), p.orderViolations(OutputContract.PRIVATE))
    }

    @Test
    fun appearanceOrderIsNotReorderedToContractOrderForInOrderOutput() {
        val p = OutputContractParser.parsePrivate(tenFieldOutput)
        assertEquals(
            p.contractOrder(OutputContract.PRIVATE).filter { it != OutputContract.ID_CONTINUITY_BRIEF },
            p.appearanceOrder,
        )
        assertTrue(p.orderViolations(OutputContract.PRIVATE).isEmpty())
    }

    @Test
    fun multipleSwappedFieldsAreAllReported() {
        val raw = """
            【状态】站着
            【心情】平静
            【位置】客厅
            【私聊回合状态】
            【当前主线】周末
            【本轮承接】问安排
            【用户本轮作用】提问
            【主线状态】继续
            【本轮新增推进】提出去处
            【未收束事项】等回复
            【台词】嗯。
        """.trimIndent()
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals(
            listOf(OutputContract.ID_USER_TURN_TYPE, OutputContract.ID_TURN_ADVANCE),
            p.orderViolations(OutputContract.PRIVATE),
        )
    }

    @Test
    fun codeFencesAreStripped() {
        val raw = "```json\n【状态】站着\n【心情】平静\n【位置】线上\n【台词】嗯。\n```"
        val p = OutputContractParser.parsePrivate(raw)
        assertEquals("站着", p.get(OutputContract.ID_STATE))
        assertEquals("平静", p.get(OutputContract.ID_MOOD))
    }

    @Test
    fun groupContractParsesSevenFieldsAndStopsAtNarration() {
        val raw = """
            【群聊回合状态】
            【当前主线】晚饭吃什么
            【用户本轮作用】提问
            【本轮承接】问大家晚饭建议
            【本轮新增推进】成员提出火锅
            【主线状态】继续
            【下轮焦点】等用户拍板
            【旁白】几个人围在桌边
            【发言人: anby】
            【心情】认真
            我觉得火锅可以
            【当前主线】假主线
        """.trimIndent()
        val p = OutputContractParser.parseGroup(raw)
        assertEquals(
            listOf(
                OutputContract.ID_GROUP_TURN_HEADER, OutputContract.ID_THREAD_TOPIC, OutputContract.ID_USER_TURN_TYPE,
                OutputContract.ID_TURN_ANCHOR, OutputContract.ID_TURN_ADVANCE, OutputContract.ID_THREAD_STATUS,
                OutputContract.ID_NEXT_FOCUS,
            ),
            p.appearanceOrder,
        )
        assertEquals("晚饭吃什么", p.get(OutputContract.ID_THREAD_TOPIC))
        assertEquals("等用户拍板", p.get(OutputContract.ID_NEXT_FOCUS))
        assertEquals("", p.get("mood")) // 群聊合同里没有心情字段
        assertEquals(raw.indexOf("【旁白】"), p.contentStartIndex)
    }

    @Test
    fun groupWithoutNarrationStopsAtSpeakerTag() {
        val raw = """
            【群聊回合状态】
            【当前主线】晚饭
            【用户本轮作用】不明
            【本轮承接】
            【本轮新增推进】未确认新事件
            【主线状态】继续
            【下轮焦点】无
            【发言人: anby】
            【心情】平静
            晚上吃面吧
        """.trimIndent()
        val p = OutputContractParser.parseGroup(raw)
        assertEquals("无", p.get(OutputContract.ID_NEXT_FOCUS))
        assertEquals(raw.indexOf("【发言人"), p.contentStartIndex)
    }

    @Test
    fun noContentTagMeansWholeTextIsHeader() {
        val p = OutputContractParser.parsePrivate("【状态】坐着\n【心情】平静\n【位置】客厅\n")
        assertNull(p.contentStartIndex)
        assertEquals("坐着", p.get(OutputContract.ID_STATE))
        assertEquals("平静", p.get(OutputContract.ID_MOOD))
    }

    @Test
    fun emptyTextReturnsAllDefaults() {
        val p = OutputContractParser.parsePrivate("")
        assertTrue(p.presentFields.isEmpty())
        assertEquals("不明", p.get(OutputContract.ID_USER_TURN_TYPE))
        assertEquals("继续", p.get(OutputContract.ID_THREAD_STATUS))
        assertNull(p.contentStartIndex)
    }
}
