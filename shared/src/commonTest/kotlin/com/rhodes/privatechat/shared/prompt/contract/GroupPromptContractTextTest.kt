package com.rhodes.privatechat.shared.prompt.contract

import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * M1-D-A · 群聊统一输出协议文本：字段唯一来自 OutputContract.GROUP、顺序/枚举完整、去重、群聊专属规则保留。
 */
class GroupPromptContractTextTest {

    private fun settings(): SettingsRepository = SettingsRepository(PromptTestSettings())

    private fun expectedChain(): String =
        OutputContract.GROUP.contractFields.joinToString("") { "【${it.label}】" }

    @Test
    fun fieldsComeFromOutputContractNotAHandWrittenCopy() {
        val expectedRenderer = OutputContractRenderer.renderFields(OutputContract.GROUP, "offline")
        for (mode in listOf("online", "offline", "director")) {
            val text = GroupPromptContractText.unified(mode, settings())
            assertTrue(text.contains(expectedRenderer), "mode=$mode 未包含 OutputContractRenderer.renderFields(GROUP) 的渲染结果")
            assertTrue(text.contains("- 必须先依次输出${expectedChain()}，每个标签恰好一次"), "mode=$mode 缺契约生成的字段顺序句")
            assertTrue(text.contains("只能为：${OutputContract.GROUP_USER_TURN_TYPES.joinToString("、")} 之一"))
            assertTrue(text.contains("只能为：${OutputContract.GROUP_THREAD_STATUSES.joinToString("、")} 之一"))
        }
        // 标题来自契约
        assertEquals("【${OutputContract.GROUP.title}】", GroupPromptContractText.unified("offline", settings()).lines().first())
    }

    @Test
    fun fieldOrderMatchesContractOrder() {
        val text = GroupPromptContractText.unified("offline", settings())
        val chainStart = text.indexOf("- 必须先依次输出")
        var cursor = chainStart
        for (f in OutputContract.GROUP.contractFields) {
            val idx = text.indexOf("【${f.label}】", cursor)
            assertTrue(idx >= cursor, "字段【${f.label}】顺序错误或缺失")
            cursor = idx + 1
        }
        assertEquals(
            listOf("群聊回合状态", "当前主线", "用户本轮作用", "本轮承接", "本轮新增推进", "主线状态", "下轮焦点"),
            OutputContract.GROUP.contractFields.map { it.label },
        )
    }

    @Test
    fun groupOnlyEnumValuesAreComplete() {
        val text = GroupPromptContractText.unified("offline", settings())
        // 群聊独有的 无用户发言
        assertTrue("无用户发言" in OutputContract.GROUP_USER_TURN_TYPES)
        assertTrue(text.contains("无用户发言"))
        // 主线状态 4 值，不含私聊的 不确定
        assertEquals(listOf("继续", "等待用户", "已收束", "已转题"), OutputContract.GROUP_THREAD_STATUSES)
        assertTrue(!("不确定" in OutputContract.GROUP_THREAD_STATUSES))
        assertTrue(!text.contains("不确定"))
        // 下轮焦点 默认值 无
        assertEquals("无", OutputContract.GROUP.fieldById(OutputContract.ID_NEXT_FOCUS)?.defaultValue)
        assertTrue(text.contains("【下轮焦点】不超过60字；主线状态为已收束或已转题时必须写“无”。"))
    }

    @Test
    fun fieldDefinitionAppearsExactlyOnceAcrossProtocolAndChecklist() {
        for (mode in listOf("online", "offline", "director")) {
            val unified = GroupPromptContractText.unified(mode, settings())
            val checklist = GroupPromptContractText.checklist(mode, settings())
            assertEquals(1, Regex("必须先依次输出").findAll(unified).count(), "mode=$mode 字段顺序定义出现多次")
            assertTrue(!checklist.contains("必须先依次输出") && !checklist.contains("必须依次输出"), "checklist 不应再定义字段顺序")
            // checklist 不得复述回合状态字段标签
            for (label in listOf("群聊回合状态", "当前主线", "用户本轮作用", "本轮承接", "本轮新增推进", "主线状态", "下轮焦点")) {
                assertTrue(!checklist.contains("【$label】"), "checklist 仍含字段标签【$label】")
            }
            // 两份拼起来，字段顺序句也只有一处
            assertEquals(1, Regex("必须先依次输出").findAll(unified + "\n\n" + checklist).count())
            assertTrue(checklist.startsWith("【本轮输出检查清单】"))
            assertTrue(checklist.contains("回合状态字段一律按 system 中【群聊回复格式】规定的顺序与取值输出"))
        }
    }

    @Test
    fun memberSpeechFormatRulesAreStillPresent() {
        val text = GroupPromptContractText.unified("offline", settings())
        assertTrue(text.contains("【发言人: 发言标识】"))
        assertTrue(text.contains("【心情】2~6 字的情绪短词"))
        assertTrue(text.contains("每条成员发言必须包含两行：先【心情】，再台词。"))
        assertTrue(text.contains("先【心情】，再台词") || text.contains("先【心情】，再台词"))
        assertTrue(text.contains("【心情】写这位成员此刻的情绪，不是性格标签"))
        assertTrue(text.contains("【心情】不计入台词段数和字数。"))
        assertTrue(text.contains("禁止使用“成员名：台词”的裸格式") || text.contains("- anby：台词"))
        assertTrue(text.contains("【不要使用的格式】"))
        assertTrue(text.contains("【标签写法（不是完整回复模板）】"))
        // 成员心情聚合行也保留
        assertTrue(text.contains("【成员心情】写本轮已发言成员的心情，格式 `标识=心情`，用分号分隔，不超过 60 字"))
        // checklist 也保留成员格式与台词纯净
        val checklist = GroupPromptContractText.checklist("offline", settings())
        assertTrue(checklist.contains("【发言人: 发言标识】"))
        assertTrue(checklist.contains("【心情】（2~6 字）"))
        assertTrue(checklist.contains("台词纯净硬要求"))
    }

    @Test
    fun stableMemberIdRulesAreKept() {
        val text = GroupPromptContractText.unified("offline", settings())
        assertTrue(text.contains("发言标识必须完全照抄当前成员资料中的标识，不得用成员名字、昵称、群名或编号代替。"))
        assertTrue(text.contains("stable ID"))
    }

    @Test
    fun directorGroupConstraintsAreKept() {
        val director = GroupPromptContractText.unified("director", settings())
        assertTrue(director.contains("【导演群聊旁白约束】"))
        assertTrue(director.contains(GroupPromptContractText.DIRECTOR_NARRATION_CONSTRAINT))
        val online = GroupPromptContractText.unified("online", settings())
        val offline = GroupPromptContractText.unified("offline", settings())
        assertTrue(!online.contains("【导演群聊旁白约束】"))
        assertTrue(!offline.contains("【导演群聊旁白约束】"))
    }

    @Test
    fun modeVariantsDifferOnNarrationRules() {
        val online = GroupPromptContractText.unified("online", settings())
        val offline = GroupPromptContractText.unified("offline", settings())
        assertTrue(online.contains("- 线上模式禁止【旁白】；只输出成员台词。"))
        assertTrue(!online.contains("旁白可选"))
        assertTrue(online.contains("标签写法（不是完整回复模板）"))
        assertTrue(offline.contains("线下与导演模式按当前场景决定是否需要【旁白】"))
        assertTrue(offline.contains("不要求固定顺序、交叉或配对"))
        assertTrue(offline.contains("不是完整回复模板"))
        assertTrue(!offline.contains("线上模式禁止【旁白】"))
        val onlineChecklist = GroupPromptContractText.checklist("online", settings())
        val offlineChecklist = GroupPromptContractText.checklist("offline", settings())
        assertTrue(onlineChecklist.contains("线上模式禁止旁白；每位成员必须发言"))
        assertTrue(offlineChecklist.contains("【旁白】可选"))
        assertNotEquals(online, offline)
    }

    @Test
    fun segmentCountSettingsRenderIntoProtocolAndChecklist() {
        val s = settings()
        // SettingsRepository 的 min 设置器会 clamp 到当前 max → 必须先设 max 再设 min
        s.groupNarSegMax = 4
        s.groupNarSegMin = 2
        s.groupNarMax = 120
        s.groupNarMin = 30
        s.groupMsgMax = 60
        s.groupMsgMin = 8
        s.groupSpeechMax = 3
        s.groupSpeechMin = 2
        val offline = GroupPromptContractText.unified("offline", s)
        assertTrue(offline.contains("旧旁白段数和字数设置不限制本轮正文"))
        assertTrue(offline.contains("各自输出 2 到 3 段台词，每段 8 到 60 字"))
        val offlineChecklist = GroupPromptContractText.checklist("offline", s)
        assertTrue(offlineChecklist.contains("旁白不受旧段数和字数设置约束"))
        assertTrue(offlineChecklist.contains("每位成员必须发言2~3段，每段必须有8~60字"))
        val onlineChecklist = GroupPromptContractText.checklist("online", s)
        assertTrue(onlineChecklist.contains("每位成员必须发言2~3段，每段必须有8~60字"))
    }

    @Test
    fun noUnresolvedTemplatePlaceholdersInProtocolOrChecklist() {
        val placeholder = Regex("\\{\\{\\s*[A-Za-z0-9_]*\\s*\\}\\}")
        for (mode in listOf("online", "offline", "director")) {
            for (text in listOf(
                GroupPromptContractText.unified(mode, settings()),
                GroupPromptContractText.checklist(mode, settings()),
            )) {
                assertTrue(!placeholder.containsMatchIn(text), "mode=$mode 出现未解析占位符")
                assertTrue(!text.contains("{{") && !text.contains("}}"), "mode=$mode 出现 {{ }} 残留")
            }
        }
    }
}
