package com.rhodes.privatechat.shared.domain.plf

import com.rhodes.privatechat.shared.domain.automation.ProactiveMessageComposer
import com.rhodes.privatechat.shared.model.Operator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 主动消息表面：
 * - [ProactiveMessageComposer] 在 system 尾部追加 PLF 块（空串时逐字节不变）；
 * - [PlfRuntime] 在 surface=PROACTIVE 下产出非空块，开关/场景关闭时为空。
 */
class PlfProactivePromptTest {

    private val operator = Operator(id = "zzz001", name = "演示员", privatePrompt = "话不多", title = "")

    private fun prompt(plfSuffix: String) = ProactiveMessageComposer.compose(
        ProactiveMessageComposer.Input(operator = operator, userName = "绳匠", nowLabel = "今天 20:00"),
        plfSuffix = plfSuffix,
    )

    @Test
    fun systemAppendsPlfBlockAtTail() {
        val block = "【语言指纹·本人表达证据（参考即可，不强制照搬）】\n- 常用语气词「啊」"
        val withBlock = prompt(block)
        val baseline = prompt("")
        assertTrue(withBlock.system.contains(block))
        assertTrue(withBlock.system.endsWith(block), "块必须在 system 尾部")
        assertTrue(!baseline.system.contains("语言指纹"))
        assertEquals(baseline.system + "\n\n" + block, withBlock.system, "空串时逐字节不变，非空时只追加")
    }

    @Test
    fun runtimeSuffixForProactiveAndMomentSurfaces() {
        val store = PlfMemoryStore()
        val src = PlfMapSettingsSource()
        val runtime = PlfRuntime(store, src)
        runtime.service().addExplicitNegative("zzz001", listOf("尬聊"), nowMs = PlfTestSupport.NOW)

        val moment = runtime.systemSuffix(
            PlfPromptRequest(operatorId = "zzz001", surface = PlfSurface.MOMENT, factsPresent = true),
        )
        val proactive = runtime.systemSuffix(
            PlfPromptRequest(operatorId = "zzz001", surface = PlfSurface.PROACTIVE, factsPresent = true),
        )
        assertTrue(moment.isNotBlank() && moment.contains("尬聊"), moment)
        assertTrue(proactive.isNotBlank() && proactive.contains("尬聊"), proactive)

        // 单场景关闭：MOMENT 关闭后为空，其他表面不受影响
        src.put(PlfConfig.KEY_SURFACE_MOMENT, false)
        assertTrue(runtime.systemSuffix(PlfPromptRequest(operatorId = "zzz001", surface = PlfSurface.MOMENT)).isBlank())
        assertTrue(runtime.systemSuffix(PlfPromptRequest(operatorId = "zzz001", surface = PlfSurface.PROACTIVE)).isNotBlank())

        // 总开关关闭：全部为空
        src.put(PlfConfig.KEY_ENABLED, false)
        assertTrue(runtime.systemSuffix(PlfPromptRequest(operatorId = "zzz001", surface = PlfSurface.PROACTIVE)).isBlank())
    }
}
