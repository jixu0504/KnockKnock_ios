package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * R02 synthetic fidelity matrix. It deliberately checks reachability of
 * distinguishing details, rather than requiring the later summary to copy the
 * original sentence verbatim.
 */
class MemoryLongTermFidelityTest {
    private val now = 1_767_000_000_000L

    private fun rules() = MemoryParseRules(
        SettingsRepository(PromptTestSettings()),
        { it },
        { now },
        { "用户" },
    )

    private fun l1(id: Long, content: String, predicate: String = "visit") = MemoryItem(
        id = id,
        ownerType = "operator",
        ownerId = "jiayin",
        memoryLevel = MemoryLevel.L1,
        memoryType = "event",
        sourceKind = MemorySourceKind.PRIVATE_CHAT,
        sourceRefId = "scene-a:epoch:1-20",
        sessionId = "scene-a",
        content = content,
        privacy = "private",
        createdAt = now,
        updatedAt = now,
        rawJson = """{"type":"event","content":"$content","subject":"relationship","predicate":"$predicate","polarity":"positive","continuity":"completed_together","sourceMessageIds":[101,102]}""",
    )

    @Test
    fun distinguishingDetailsRemainReachableAcrossL1L2L3() {
        val r = rules()
        val source = l1(1, "我们在瀑汤谷拉面店把走错出口叫作特别捷径，最后从光映广场后门出来")
        val l2 = r.parsePromotionItems(
            """[{"type":"event","content":"一起在瀑汤谷拉面店吃面，把走错出口叫作特别捷径，后来从光映广场后门出来","evidence_ids":[1]}]""",
            "operator", "jiayin", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "scene-a:epoch:1-20", listOf(source),
        ).single()
        val l3 = r.parsePromotionItems(
            """[{"type":"event","content":"我们共同经历过瀑汤谷拉面店的特别捷径，出口在光映广场后门","evidence_ids":[2]}]""",
            "operator", "jiayin", MemoryLevel.L3, MemorySourceKind.PRIVATE_CHAT, "scene-a:epoch:1-20", listOf(l2.copy(id = 2)),
        ).single()

        assertTrue(l2.content.contains("特别捷径"))
        assertTrue(l2.content.contains("瀑汤谷拉面店"))
        assertTrue(l3.content.contains("特别捷径"))
        assertTrue(l3.content.contains("光映广场后门"))
        assertEquals(CarryEvidence.COMPLETED, l2.crossSessionEvidence())
        assertEquals(CarryEvidence.COMPLETED, l3.crossSessionEvidence())
        assertNotNull(l3.rawJson)
        assertTrue(l3.rawJson.contains("evidence_ids"))
    }

    @Test
    fun similarEventsRemainSeparateAndMixedSummaryLosesCarryPermission() {
        val r = rules()
        val ramen = l1(11, "我们在瀑汤谷拉面店把走错出口叫作特别捷径")
        val cinema = l1(12, "我们在光映广场看电影，把迟到反过来叫作提前到场", predicate = "watch_movie")

        val separate = r.parsePromotionItems(
            """[{"type":"event","content":"拉面店的特别捷径","evidence_ids":[11]},{"type":"event","content":"看电影时的提前到场玩笑","evidence_ids":[12]}]""",
            "operator", "jiayin", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "events:two", listOf(ramen, cinema),
        )
        assertEquals(2, separate.size)
        assertTrue(separate[0].content.contains("特别捷径"))
        assertTrue(separate[1].content.contains("提前到场"))

        val mixed = r.parsePromotionItems(
            """[{"type":"event","content":"我们有过几次好玩的共同经历","evidence_ids":[11,12]}]""",
            "operator", "jiayin", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "events:mixed", listOf(ramen, cinema),
        ).single()
        assertNull(mixed.crossSessionEvidence())
    }

    @Test
    fun repeatedPromotionRetainsJokeOriginAndDistinguishesSimilarEvents() {
        val r = rules()
        val jokeA = l1(
            21,
            "第一次在瀑汤谷拉面店走错出口，我们把这条路反过来叫作特别捷径；最后从光映广场后门出来",
            predicate = "shared_joke",
        ).copy(rawJson = """{"type":"event","content":"第一次在瀑汤谷拉面店走错出口，我们把这条路反过来叫作特别捷径；最后从光映广场后门出来","subject":"relationship","predicate":"shared_joke","polarity":"positive","continuity":"completed_together","joke_origin":"走错出口","joke_reversal":"特别捷径","sourceMessageIds":[201,202]}""")
        val jokeB = l1(
            22,
            "第二次在六分街看电影迟到，我们把迟到反过来叫作提前到场；散场后去了咖啡店",
            predicate = "shared_joke",
        ).copy(rawJson = """{"type":"event","content":"第二次在六分街看电影迟到，我们把迟到反过来叫作提前到场；散场后去了咖啡店","subject":"relationship","predicate":"shared_joke","polarity":"positive","continuity":"completed_together","joke_origin":"迟到","joke_reversal":"提前到场","sourceMessageIds":[301,302]}""")

        val l2A = r.parsePromotionItems(
            """[{"type":"event","content":"瀑汤谷拉面店走错出口的特别捷径：起因是走错出口，后来从光映广场后门出来","evidence_ids":[21]}]""",
            "operator", "jiayin", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "joke-a:l2", listOf(jokeA),
        ).single().copy(id = 31)
        val l2B = r.parsePromotionItems(
            """[{"type":"event","content":"六分街迟到的提前到场玩笑：起因是迟到，散场后去了咖啡店","evidence_ids":[22]}]""",
            "operator", "jiayin", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "joke-b:l2", listOf(jokeB),
        ).single().copy(id = 32)

        val l3A = r.parsePromotionItems(
            """[{"type":"event","content":"我们把瀑汤谷拉面店走错出口叫作特别捷径，记得它是从光映广场后门出来的","evidence_ids":[31]}]""",
            "operator", "jiayin", MemoryLevel.L3, MemorySourceKind.PRIVATE_CHAT, "joke-a:l3", listOf(l2A),
        ).single()
        val l3B = r.parsePromotionItems(
            """[{"type":"event","content":"我们把六分街迟到叫作提前到场，之后去了咖啡店","evidence_ids":[32]}]""",
            "operator", "jiayin", MemoryLevel.L3, MemorySourceKind.PRIVATE_CHAT, "joke-b:l3", listOf(l2B),
        ).single()

        assertTrue(l2A.content.contains("起因") && l2A.content.contains("特别捷径"))
        assertTrue(l2B.content.contains("起因") && l2B.content.contains("提前到场"))
        assertTrue(l3A.content.contains("瀑汤谷拉面店") && l3A.content.contains("光映广场后门"))
        assertTrue(l3B.content.contains("六分街") && l3B.content.contains("咖啡店"))
        assertTrue(l3A.content !in listOf(l3B.content))
        assertEquals(CarryEvidence.COMPLETED, l3A.crossSessionEvidence())
        assertEquals(CarryEvidence.COMPLETED, l3B.crossSessionEvidence())
    }

    @Test
    fun stagedMatrixKeepsDistinguishingDetailsFromExtractionToArchive() {
        val r = rules()
        val extracted = "第一次在瀑汤谷拉面店走错出口；我们把它反过来叫特别捷径；从光映广场后门离开"
        val extractedOther = "第二次在瀑汤谷拉面店走错出口；我们把它叫另一条捷径；后来回到六分街"
        val sourceA = l1(41, extracted, predicate = "shared_joke").copy(
            rawJson = """{"type":"event","content":"$extracted","subject":"relationship","predicate":"shared_joke","polarity":"positive","continuity":"completed_together","joke_origin":"走错出口","joke_reversal":"特别捷径","sourceMessageIds":[401,402]}""",
        )
        val sourceB = l1(42, extractedOther, predicate = "shared_joke").copy(
            sourceRefId = "scene-b:epoch:1-20",
            rawJson = """{"type":"event","content":"$extractedOther","subject":"relationship","predicate":"shared_joke","polarity":"positive","continuity":"completed_together","joke_origin":"走错出口","joke_reversal":"另一条捷径","sourceMessageIds":[501,502]}""",
        )

        // 抽取前/抽取后：两次相似事件必须已经带有可区分的反转语义。
        assertTrue(extracted.contains("特别捷径") && extractedOther.contains("另一条捷径"))
        assertTrue(sourceA.rawJson.contains("joke_origin") && sourceB.rawJson.contains("joke_reversal"))

        val l2A = r.parsePromotionItems(
            """[{"type":"event","content":"第一次走错出口的特别捷径，出口在光映广场后门","evidence_ids":[41]}]""",
            "operator", "jiayin", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "stage:a:l2", listOf(sourceA),
        ).single().copy(id = 51)
        val l2B = r.parsePromotionItems(
            """[{"type":"event","content":"第二次走错出口的另一条捷径，后来回到六分街","evidence_ids":[42]}]""",
            "operator", "jiayin", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "stage:b:l2", listOf(sourceB),
        ).single().copy(id = 52)

        assertTrue(l2A.content.contains("特别捷径") && l2A.content.contains("光映广场后门"))
        assertTrue(l2B.content.contains("另一条捷径") && l2B.content.contains("六分街"))

        // 重综合只允许同一事件的证据进入；把两个事件混成一条后应失去共同经历携带资格。
        val mixedReintegration = r.parsePromotionItems(
            """[{"type":"event","content":"我们有两次走错出口的共同回忆","evidence_ids":[51,52]}]""",
            "operator", "jiayin", MemoryLevel.L3, MemorySourceKind.PRIVATE_CHAT, "stage:mixed:l3", listOf(l2A, l2B),
        ).single()
        assertNull(mixedReintegration.crossSessionEvidence())

        val l3A = r.parsePromotionItems(
            """[{"type":"event","content":"第一次特别捷径仍指向光映广场后门","evidence_ids":[51]}]""",
            "operator", "jiayin", MemoryLevel.L3, MemorySourceKind.PRIVATE_CHAT, "stage:a:l3", listOf(l2A),
        ).single()
        val archivedA = l3A.copy(status = "archived", updatedAt = now + 10_000L)

        // 长期归档不等于丢失：审计/验证阶段仍能读到辨识度细节，且来源链标记不变。
        assertTrue(archivedA.status == "archived")
        assertTrue(archivedA.content.contains("特别捷径") && archivedA.content.contains("光映广场后门"))
        assertEquals(CarryEvidence.COMPLETED, archivedA.crossSessionEvidence())
        assertTrue(archivedA.rawJson.contains("evidence_ids"))
        assertFalse(archivedA.content.contains("六分街"))
    }
}
