package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.domain.chat.DefaultReplyCodec
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Apple history bridge must expose each stored segment in its original order and boundary. */
class ReplySegmentOrderBridgeTest {

    @Test
    fun bridgeDoesNotMergeOrReorderIndependentReplySegments() {
        val storedAiJson = """{"segments":[
            {"type":"dialogue","content":"嗯。"},
            {"type":"narration","content":"她拉开抽屉。"},
            {"type":"narration","content":"抽屉里空着。"},
            {"type":"dialogue","content":"原来放这儿的东西不见了。"},
            {"type":"dialogue","content":"你有看见吗？"}
        ]}"""

        val segments = visibleReplySegments(storedAiJson, DefaultReplyCodec())

        assertEquals(listOf(0, 1, 2, 3, 4), segments.map { it.index })
        assertEquals(listOf("dialogue", "narration", "narration", "dialogue", "dialogue"), segments.map { it.type })
        assertEquals(
            listOf("嗯。", "她拉开抽屉。", "抽屉里空着。", "原来放这儿的东西不见了。", "你有看见吗？"),
            segments.map { it.text },
        )
    }
}
