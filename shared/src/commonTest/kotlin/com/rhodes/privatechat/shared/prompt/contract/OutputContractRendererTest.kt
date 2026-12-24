package com.rhodes.privatechat.shared.prompt.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * M1-A · 输出协议渲染器：字段说明完全由 OutputContract 推导。
 */
class OutputContractRendererTest {

    @Test
    fun privateFieldsListAllTenLabelsInContractOrder() {
        val text = OutputContractRenderer.renderFields(OutputContract.PRIVATE, "online")
        val chain = "- 必须先依次输出【状态】【心情】【位置】【私聊回合状态】【当前主线】【用户本轮作用】【本轮承接】【本轮新增推进】【主线状态】【未收束事项】，每个标签恰好一次，不能省略、合并或调换顺序。"
        assertTrue(text.contains(chain), "字段顺序链缺失：\n$text")
        assertTrue(text.contains("只能为：提问、情绪表达、邀请、亲密邀约、亲密接触、成人互动请求、确认、拒绝、选择、补充、转题、不明 之一"))
        assertTrue(text.contains("只能为：继续、等待用户、已收束、已转题、不确定 之一"))
        assertTrue(text.contains("不超过10字"))
        assertTrue(text.contains("不超过20字"))
        assertTrue(!text.contains("本轮简述"), "legacy 字段不应出现在渲染结果里")
    }

    @Test
    fun onlineModeOnlyAllowsDialogueAndOthersAllowNarration() {
        val online = OutputContractRenderer.render(OutputContract.PRIVATE, "online")
        assertTrue(online.contains("只输出【台词】，不得输出【旁白】"))
        for (mode in listOf("offline", "director")) {
            val other = OutputContractRenderer.render(OutputContract.PRIVATE, mode)
            assertTrue(other.contains("或【台词】标记实际片段，数量和顺序自由"), mode)
        }
    }

    @Test
    fun renderIsDeterministicAndStartsWithTitle() {
        val a = OutputContractRenderer.render(OutputContract.PRIVATE, "offline")
        val b = OutputContractRenderer.render(OutputContract.PRIVATE, "offline")
        assertEquals(a, b)
        assertTrue(a.startsWith("【私聊回复格式】\n"))
    }

    @Test
    fun groupRenderUsesGroupContractOnly() {
        val text = OutputContractRenderer.render(OutputContract.GROUP, "online")
        assertTrue(text.startsWith("【群聊回复格式】\n"))
        assertTrue(text.contains("【群聊回合状态】【当前主线】【用户本轮作用】【本轮承接】【本轮新增推进】【主线状态】【下轮焦点】"))
        assertTrue(text.contains("无用户发言"))
        assertTrue(!text.contains("不确定"), "群聊主线状态不应包含不确定")
        assertTrue(!text.contains("私聊回合状态"))
    }
}
