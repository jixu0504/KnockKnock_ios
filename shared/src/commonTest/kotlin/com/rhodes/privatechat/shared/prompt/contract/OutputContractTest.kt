package com.rhodes.privatechat.shared.prompt.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M1-A · OutputContract 定义自检：字段数量、顺序、默认值合法性。
 */
class OutputContractTest {

    @Test
    fun privateContractHasExactlyTenOrderedFields() {
        val labels = OutputContract.PRIVATE.contractFields.map { it.label }
        assertEquals(
            listOf(
                "状态", "心情", "位置", "私聊回合状态",
                "当前主线", "用户本轮作用", "本轮承接", "本轮新增推进", "主线状态", "未收束事项",
            ),
            labels,
        )
        assertEquals(10, OutputContract.PRIVATE.contractFields.size)
        assertTrue(OutputContract.PRIVATE.contractFields.all { it.required })
    }

    @Test
    fun idsAndLabelsAreUniqueWithinEachContract() {
        for (c in listOf(OutputContract.PRIVATE, OutputContract.GROUP)) {
            assertEquals(c.fields.size, c.fields.map { it.id }.toSet().size, "${c.id} 的 id 重复")
            assertEquals(c.fields.size, c.fields.map { it.label }.toSet().size, "${c.id} 的 label 重复")
        }
    }

    @Test
    fun enumDefaultsAreAlwaysAllowedValues() {
        for (c in listOf(OutputContract.PRIVATE, OutputContract.GROUP)) {
            for (f in c.fields.filter { it.type == OutputFieldType.ENUM }) {
                assertTrue(f.allowedValues.isNotEmpty(), "${f.id} 缺 allowedValues")
                assertTrue(f.defaultValue in f.allowedValues, "${f.id} 默认值 ${f.defaultValue} 不在允许值里")
            }
        }
        assertTrue("不明" in OutputContract.PRIVATE_USER_TURN_TYPES)
        assertTrue("继续" in OutputContract.PRIVATE_THREAD_STATUSES)
        assertTrue("无用户发言" in OutputContract.GROUP_USER_TURN_TYPES)
        assertTrue("不确定" !in OutputContract.GROUP_THREAD_STATUSES)
    }

    @Test
    fun legacyFourFieldFieldIsOnlyInPrivateAndOptional() {
        val legacy = OutputContract.PRIVATE.fieldByLabel("本轮简述")
        assertNotNull(legacy)
        assertEquals(OutputContract.ID_CONTINUITY_BRIEF, legacy.id)
        assertTrue(legacy.legacyOnly)
        assertNull(OutputContract.GROUP.fieldByLabel("本轮简述"))
        // legacyOnly 字段不计入 10 字段
        assertTrue(OutputContract.PRIVATE.contractFields.none { it.legacyOnly })
    }

    @Test
    fun groupContractHasSevenFields() {
        assertEquals(
            listOf("群聊回合状态", "当前主线", "用户本轮作用", "本轮承接", "本轮新增推进", "主线状态", "下轮焦点"),
            OutputContract.GROUP.contractFields.map { it.label },
        )
        assertEquals("无", OutputContract.GROUP.fieldById(OutputContract.ID_NEXT_FOCUS)?.defaultValue)
        assertEquals(listOf("旁白"), OutputContract.GROUP.contentLabels)
        assertEquals(listOf("发言人"), OutputContract.GROUP.contentLabelPrefixes)
    }

    @Test
    fun byIdFindsContracts() {
        assertEquals(OutputContract.PRIVATE, OutputContract.byId(OutputContract.PRIVATE_ID))
        assertEquals(OutputContract.GROUP, OutputContract.byId(OutputContract.GROUP_ID))
        assertNull(OutputContract.byId("unknown"))
    }
}
