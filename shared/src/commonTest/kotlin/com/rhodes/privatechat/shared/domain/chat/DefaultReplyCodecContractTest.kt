package com.rhodes.privatechat.shared.domain.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M1-A · DefaultReplyCodec 接入统一输出协议解析后的行为：
 * - 修掉旧 captureTag 跨行 bug（多行标签脚本里状态/心情/位置不再为空）
 * - 10 字段输出能把回合状态填进 OfflineModeResponse
 * - 台词里的假标签不会污染字段
 */
class DefaultReplyCodecContractTest {

    private val codec = DefaultReplyCodec()

    @Test
    fun multilineLegacyFourFieldsAreAllParsed() {
        val raw = """
            【状态】坐在沙发上
            【心情】有点困
            【位置】客厅
            【本轮简述】用户在聊周末计划
            【台词】嗯……你说。
        """.trimIndent()
        val r = codec.normalize(raw)
        assertEquals("坐在沙发上", r.state)
        assertEquals("有点困", r.emotion)
        assertEquals("客厅", r.location)
        assertEquals("用户在聊周末计划", r.continuity)
        assertEquals(1, r.segments?.size)
        assertEquals("dialogue", r.segments?.first()?.type)
        assertEquals("嗯……你说。", r.segments?.first()?.content)
    }

    @Test
    fun tenFieldOutputPopulatesTurnStateFields() {
        val raw = """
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
            【旁白】她把手机往下压了压。
            【台词】我还没想好，你想去哪？
        """.trimIndent()
        val r = codec.normalize(raw)
        assertEquals("坐在沙发上看手机", r.state)
        assertEquals("平静", r.emotion)
        assertEquals("客厅", r.location)
        // 10 字段新协议没有【本轮简述】：continuity 保持空，不得用【当前主线】冒充
        assertEquals("", r.continuity)
        assertEquals("提问", r.turnUserType)
        assertEquals("用户问周末安排", r.turnAnchor)
        assertEquals("提出两个去处", r.turnAdvance)
        assertEquals("继续", r.turnStatus)
        assertEquals("等用户选地点", r.turnUnresolved)
        assertEquals(listOf("narration", "dialogue"), r.segments?.map { it.type })
    }

    @Test
    fun legacyFourFieldLeavesTurnFieldsAtSafeDefaults() {
        val r = codec.normalize("【状态】站着\n【心情】平静\n【位置】线上\n【本轮简述】闲聊\n【台词】嗯。\n")
        assertEquals("闲聊", r.continuity) // 旧协议【本轮简述】映射到 continuity
        assertEquals("不明", r.turnUserType)
        assertEquals("继续", r.turnStatus)
        assertEquals("", r.turnAnchor)
        assertEquals("", r.turnAdvance)
        assertEquals("", r.turnUnresolved)
    }

    @Test
    fun fakeTagsInsideDialogueDoNotPolluteFields() {
        val raw = """
            【状态】站着
            【心情】平静
            【位置】客厅
            【台词】她说【心情】气死了，然后走了。
            【旁白】门被带上。
            【状态】假状态
        """.trimIndent()
        val r = codec.normalize(raw)
        assertEquals("平静", r.emotion)
        assertEquals("站着", r.state)
        assertEquals("客厅", r.location)
        assertTrue(r.segments?.first()?.content?.contains("她说【心情】气死了") == true)
    }

    @Test
    fun plainTextStillBecomesDialogueSegment() {
        val r = codec.normalize("你好呀")
        assertEquals("", r.state)
        assertEquals(1, r.segments?.size)
        assertEquals("你好呀", r.segments?.first()?.content)
    }

    @Test
    fun offlineReplyMayContainOnlyNarrationAndKeepsItVisible() {
        val r = codec.normalize("""
            【状态】走到窗边
            【心情】安静
            【位置】客厅
            【旁白】她把窗帘拉开一条缝，外面的灯光落进来。
        """.trimIndent())
        assertTrue(VisibleReplyContract.isCompletePrivateReply(r, "offline"))
        val ensured = VisibleReplyContract.ensureVisiblePrivateReply(r, "offline")
        assertEquals(listOf("narration"), ensured.segments?.map { it.type })
    }

    @Test
    fun offlineReplyKeepsArbitrarySegmentOrderWithoutRewrite() {
        val r = codec.normalize("""
            【状态】靠着桌边
            【心情】平静
            【位置】工作室
            【台词】先听我说完。
            【台词】然后你再决定要不要笑我。
            【旁白】她把手里的笔转了一圈。
        """.trimIndent())
        assertEquals(listOf("dialogue", "dialogue", "narration"), r.segments?.map { it.type })
        assertTrue(VisibleReplyContract.isCompletePrivateReply(r, "offline"))
    }

    @Test
    fun directorReplySupportsRepeatedAndInterleavedSegments() {
        val raw = """{"segments":[
            {"type":"dialogue","content":"先等一下。"},
            {"type":"narration","content":"她抬手挡住门。"},
            {"type":"narration","content":"走廊灯闪了一下。"},
            {"type":"dialogue","content":"外面好像有人。"},
            {"type":"dialogue","content":"你先别出去。"}
        ]}"""
        val parsed = codec.normalize(raw)

        assertEquals(
            listOf("dialogue", "narration", "narration", "dialogue", "dialogue"),
            parsed.segments?.map { it.type },
        )
        assertEquals(
            listOf("先等一下。", "她抬手挡住门。", "走廊灯闪了一下。", "外面好像有人。", "你先别出去。"),
            parsed.segments?.map { it.content },
        )
        assertTrue(VisibleReplyContract.isCompletePrivateReply(parsed, "director"))
        assertEquals("types=d,n,n,d,d;lengths=s,s,s,s,s;count=5", VisibleReplyContract.privateReplyShape(parsed, "director"))
    }

    @Test
    fun legacyJsonWithoutSegmentsPreservesRawDialogueNarrationKeyOrder() {
        val dialogueFirst = codec.normalize("""{"dialogue":"我先听你说。","narration":"她把杯子放下。"}""")
        val narrationFirst = codec.normalize("""{"narration":"她把杯子放下。","dialogue":"我先听你说。"}""")

        assertEquals(listOf("dialogue", "narration"), dialogueFirst.segments?.map { it.type })
        assertEquals(listOf("narration", "dialogue"), narrationFirst.segments?.map { it.type })
    }
}
