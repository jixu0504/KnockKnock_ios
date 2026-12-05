package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.plf.PlfTestSupport.service
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Prompt 块样例（给 B 的 4 表面注入做肉眼验收）：跑一遍真实检索并打印 [PlfPromptBlock.text]。
 *
 * 这不是金样；只断言「有内容 + 结构顺序正确 + 预算内」，具体文案允许随词表演进。
 */
class PlfPromptBlockDemoTest {

    @Test
    fun printRealisticPromptBlockForMomentSurface() {
        val store = PlfMemoryStore()
        val plf = service(store)
        val now = PlfTestSupport.NOW
        val samples = listOf(
            "今天的委托收工了 回去睡一会儿",
            "雨停了啊 那出门转转吧",
            "嗯 就这样",
            "咖啡还是那家啊 有点苦",
            "买了苹果、梨、还有橘子",
            "有点累 但还是想出门走走",
            "又是蛋包饭 这个月第二十七碗 账记长官头上",
            "明天再说吧",
        )
        plf.ingestor.importTexts(
            ownerId = PlfTestSupport.OP,
            texts = samples,
            provenance = PlfProvenance.BUILTIN.key,
            confirmed = true,
            nowMs = now,
        )
        plf.addExplicitNegative(PlfTestSupport.OP, listOf("强行正能量", "长官"), nowMs = now)

        val block = plf.retrieveFor(
            operatorId = PlfTestSupport.OP,
            motive = "日常记录（动机可以不明确；允许不完整）",
            text = "今天想去楼下买杯咖啡",
            surface = PlfSurface.MOMENT,
            nowMs = now,
        )
        println("===== PLF PROMPT BLOCK BEGIN =====")
        println(block.text)
        println("===== PLF PROMPT BLOCK END (${block.text.length} chars / contexts=${block.contexts}) =====")

        assertTrue(block.enabled && block.text.isNotBlank())
        assertTrue(block.negativeKeys.isNotEmpty())
        assertTrue(block.text.indexOf("负向约束") < block.text.indexOf("本情境习惯"))
        assertTrue(block.text.length <= 400)
    }
}