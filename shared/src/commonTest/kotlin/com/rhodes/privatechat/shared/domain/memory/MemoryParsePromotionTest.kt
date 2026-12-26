package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.model.MemoryItem
import com.rhodes.privatechat.shared.model.MemoryLevel
import com.rhodes.privatechat.shared.model.MemorySourceKind
import com.rhodes.privatechat.shared.model.MomentComment
import com.rhodes.privatechat.shared.prompt.PromptTestSettings
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 验收 #5：晋升/解析矩阵（oracle MemoryV2Pipeline.kt:862-952/:1126-1347）。
 * L1≤5 / L2≤2 / L3≤1；非数组/零有效/不足一半 → 抛错走重试；evidence_ids 校验；
 * 稳定性门（3 天跨度 / 4 条 / 90 分）；topicKey 分组与强信号阈值；SCHEMA 字段约束。
 */
class MemoryParsePromotionTest {

    private var now = 1767225600000L
    private val cleanJson: (String) -> String = { it }

    private fun rules(settings: SettingsRepository = SettingsRepository(PromptTestSettings())): MemoryParseRules =
        MemoryParseRules(settings, cleanJson, { now }, { "用户" })

    private fun item(
        id: Long,
        type: String = "event",
        content: String = "内容",
        importance: Int = 50,
        created: Long = now,
        privacy: String? = "private",
        level: MemoryLevel = MemoryLevel.L1,
    ) = MemoryItem(
        id = id, ownerType = "operator", ownerId = "op1", memoryLevel = level, memoryType = type,
        sourceKind = MemorySourceKind.PRIVATE_CHAT, sourceRefId = "src", sessionId = "s1", content = content,
        importance = importance, privacy = privacy, createdAt = created, updatedAt = created,
    )

    private fun json(vararg objects: String): String = objects.joinToString(",", "[", "]")

    @Test
    fun qualifierVariantsFormOnePromotionGroup() {
        // 58 轮实测：三句「喜欢美式咖啡」被模型写成 3 个不同键，永远凑不满组门。
        val l1 = listOf(
            item(1, type = "preference_expression", content = "喜欢美式咖啡不加糖", importance = 60).copy(
                topicKey = "fact:positive:user|prefer|美式咖啡不加糖", sessionId = "s1",
            ),
            item(2, type = "preference_expression", content = "每天一杯美式", importance = 60).copy(
                topicKey = "fact:positive:user|prefer|美式咖啡|q=每天一杯", sessionId = "s2",
            ),
            item(3, type = "preference_expression", content = "冰美式冬天也喝", importance = 60).copy(
                topicKey = "fact:positive:user|prefer|美式咖啡|q=不加糖", sessionId = "s3",
            ),
        )
        val topic = rules().pickPromotionTopic(l1, threshold = 20)
        assertNotNull(topic, "归并后应达到结构化组门 3 条")
        // 限定词不一致时保留主题汇总键，避免把「每天一杯」等条件误写成无条件偏好。
        assertEquals("fact:positive:user|prefer|汇总", topic!!.topicKey)
        assertEquals(3, topic.items.size)
    }

    @Test
    fun livingPlaceChangeDoesNotFormPromotionGroup() {
        val l1 = listOf(
            item(1, content = "住杭州", importance = 60).copy(topicKey = "fact:positive:user|reside|杭州", sessionId = "s1"),
            item(2, content = "住上海", importance = 60).copy(topicKey = "fact:positive:user|reside|上海", sessionId = "s2"),
        )
        assertNull(rules().pickPromotionTopic(l1, threshold = 20), "不同取值不应合并成一条事实")
    }

    @Test
    fun schemaFieldsAndForcedSourcePrivacyMatchOracle() {
        val r = rules()
        val parsed = r.parseMemoryItems(
            json(
                """{"type":"event","content":"用户答应周末一起去海边","importance":120,"privacy":"public","emotion_valence":"happy"}""",
                """{"type":"bogus","content":"非法类型应被丢弃"}""",
                """{"type":"agreement_commitment","content":"约定下个月看日出","importance":88}""",
            ),
            "operator", "op1", MemoryLevel.L1, MemorySourceKind.PRIVATE_CHAT, "src", "s1",
        )
        assertEquals(2, parsed.size)
        assertEquals("event", parsed[0].memoryType)
        assertEquals(100, parsed[0].importance, "importance 必须 clamp 到 0-100")
        assertEquals("private", parsed[0].privacy, "PRIVATE_CHAT 来源强制 private（模型不能改）")
        assertEquals("neutral", parsed[0].emotionValence, "非法 emotion_valence 回落 neutral")
        assertEquals("用户", parsed[0].nickname)
        assertTrue(parsed[0].content.startsWith("用户答应"))
        // MOMENT 来源强制 public
        val publicItems = r.parseMemoryItems(
            json("""{"type":"event","content":"用户发了动态","privacy":"private"}"""),
            "operator", "op1", MemoryLevel.L1, MemorySourceKind.MOMENT, "m1", "",
        )
        assertEquals("public", publicItems.single().privacy)
        // 内容清洗：机制词移除 + 截 120 字
        val cleaned = r.sanitizeContent("系统记录：记忆锚点摘要好感度affection " + "很".repeat(200))
        assertFalse(cleaned.contains("系统记录"))
        assertFalse(cleaned.contains("锚点"))
        assertFalse(cleaned.contains("affection"))
        assertEquals(120, cleaned.length)
    }

    @Test
    fun l1ParseFailureSemanticsDecideRetryVersusSave() {
        val r = rules()
        // 合法空数组 = 无值得保存的信息，正常完成
        assertEquals(emptyList(), r.parseExtractedL1("[]", "operator", "op1", MemorySourceKind.PRIVATE_CHAT, "ref", "s1"))
        // 非 JSON 数组 → 抛错进重试
        assertFailsWith<IllegalStateException> {
            r.parseExtractedL1("""{"type":"event"}""", "operator", "op1", MemorySourceKind.PRIVATE_CHAT, "ref", "s1")
        }
        // 返回了内容但零有效项 → 抛错
        assertFailsWith<IllegalStateException> {
            r.parseExtractedL1(json("""{"type":"bogus","content":"无效"}"""), "operator", "op1", MemorySourceKind.PRIVATE_CHAT, "ref", "s1")
        }
        // 对象数≥2 且有效项≤一半 → 抛错
        assertFailsWith<IllegalStateException> {
            r.parseExtractedL1(
                json("""{"type":"event","content":"有效内容"}""", """{"type":"bogus","content":"无效"}"""),
                "operator", "op1", MemorySourceKind.PRIVATE_CHAT, "ref", "s1",
            )
        }
        // 多数有效 → 正常保存并 take(5)（每窗口 L1 ≤ 5 条）
        val many = (1..7).joinToString(",", "[", "]") { """{"type":"event","content":"事件${it}内容"}""" }
        val saved = r.parseExtractedL1(many, "operator", "op1", MemorySourceKind.PRIVATE_CHAT, "ref", "s1")
        assertEquals(5, saved.size, "MAX_L1_ITEMS_PER_EXTRACTION=5")
        assertEquals(MemoryLevel.L1, saved.first().memoryLevel)
        assertEquals(now, saved.first().createdAt)
    }

    @Test
    fun promotionEvidenceIdsAreValidatedAgainstParentIds() {
        val r = rules()
        val parents = listOf(item(11, "agreement_commitment", "约定看日出"), item(12, "agreement_commitment", "约定看海"))
        val raw = json(
            """{"type":"agreement_commitment","content":"用户和角色约定一起看日出","evidence_ids":[11]}""",
            """{"type":"agreement_commitment","content":"无效证据的项","evidence_ids":[99]}""",
            """{"type":"agreement_commitment","content":"没有证据字段"}""",
        )
        val l2 = r.parsePromotionItems(raw, "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "plan:x", parents)
        assertEquals(1, l2.size, "evidence_ids 缺失或引用本次输入之外的 id → 整条丢弃")
        assertEquals(MemoryLevel.L2, l2.single().memoryLevel)
        assertEquals("plan:x", l2.single().topicKey)
    }

    @Test
    fun promotionOutputCapsAndMetaMatchOracle() {
        val r = rules()
        val parents = (1..3).map { item(it.toLong(), "agreement_commitment", "约定${it}", privacy = if (it == 2) "private" else "shared") }
        val three = (1..3).joinToString(",", "[", "]") {
            """{"type":"agreement_commitment","content":"合并内容${it}","importance":70,"evidence_ids":[1,2,3]}"""
        }
        assertEquals(2, r.parsePromotionItems(three, "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "plan:x", parents).size, "MAX_L2_ITEMS_PER_PROMOTION=2")
        assertEquals(1, r.parsePromotionItems(three, "operator", "op1", MemoryLevel.L3, MemorySourceKind.PRIVATE_CHAT, "plan:x", parents).size, "MAX_L3_ITEMS_PER_PROMOTION=1")
        val promoted = r.parsePromotionItems(three, "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "plan:x", parents).first()
        assertEquals("private", promoted.privacy, "任一父为 private → 子为 private")
        assertEquals(parents.first().sourceRefId, promoted.sourceRefId, "继承主父 sourceRefId（删除传播）")
        assertEquals(parents.first().sessionId, promoted.sessionId, "继承主父 sessionId")
        assertEquals(0.86, promoted.confidence, 1e-9) // 0.8 + 3*0.02
        assertTrue(promoted.rawJson.contains("evidence_ids"))
        assertTrue(promoted.rawJson.contains("promoted_to"))
        assertTrue(promoted.rawJson.contains("source_kinds"))
        assertEquals(now, promoted.createdAt)
    }

    @Test
    fun explicitContinuitySurvivesPromotionOnlyForUniformVerifiedEvidence() {
        val r = rules()
        fun l1(id: Long, type: String, content: String, subject: String, predicate: String, continuity: String) =
            item(id, type, content).copy(
                sourceRefId = "s1:epoch:1-3", sessionId = "s1",
                rawJson = """{"type":"$type","content":"$content","subject":"$subject","predicate":"$predicate","polarity":"positive","continuity":"$continuity","sourceMessageIds":[101,102]}""",
            )

        val completed = l1(41, "event", "我们已经一起去了光映广场", "relationship", "visit", "completed_together")
        val l2 = r.parsePromotionItems(
            """[{"type":"event","content":"我们共同去过光映广场","evidence_ids":[41]}]""",
            "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "event:visit", listOf(completed),
        ).single()
        assertEquals(CarryEvidence.COMPLETED, l2.crossSessionEvidence())

        val l2WithId = l2.copy(id = 51)
        val l3 = r.parsePromotionItems(
            """[{"type":"event","content":"一起逛过光映广场","evidence_ids":[51]}]""",
            "operator", "op1", MemoryLevel.L3, MemorySourceKind.PRIVATE_CHAT, "event:visit", listOf(l2WithId),
        ).single()
        assertEquals(CarryEvidence.COMPLETED, l3.crossSessionEvidence(), "L1→L2→L3 必须保留已完成经历标记")

        val preference = l1(61, "preference_expression", "用户喜欢柠檬茶", "user", "prefer", "stable_preference")
        val promotedPreference = r.parsePromotionItems(
            """[{"type":"preference_expression","content":"用户偏好柠檬茶","evidence_ids":[61]}]""",
            "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "preference:tea", listOf(preference),
        ).single()
        assertEquals(CarryEvidence.PREFERENCE, promotedPreference.crossSessionEvidence())

        val differentEvent = l1(42, "event", "我们已经一起看过电影", "relationship", "watch_movie", "completed_together")
        val mixed = r.parsePromotionItems(
            """[{"type":"event","content":"共同活动摘要","evidence_ids":[41,42]}]""",
            "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "event:mixed", listOf(completed, differentEvent),
        ).single()
        assertNull(mixed.crossSessionEvidence(), "语义不同的混合父证据不得继承跨会话资格")

        val planned = l1(43, "event", "我们计划下周一起去光映广场", "relationship", "plan", "completed_together")
        val uncompleted = r.parsePromotionItems(
            """[{"type":"event","content":"一起去光映广场的安排","evidence_ids":[43]}]""",
            "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "event:plan", listOf(planned),
        ).single()
        assertNull(uncompleted.crossSessionEvidence(), "计划或未完成的活动不得成为共同经历继承")
    }

    @Test
    fun l1CarryFieldsAreSelectedByPersistedLevelNotForgedPromotionMarker() {
        val l1 = item(71, "event", "我们已经一起去了光映广场").copy(
            sourceRefId = "s1:epoch:1-3",
            sessionId = "s1",
            // A legacy/imported row may contain a stale derived marker. L1 must still
            // read its own source fields and never switch to continuity_* fields.
            rawJson = """{"type":"event","content":"我们已经一起去了光映广场","subject":"relationship","predicate":"visit","polarity":"positive","continuity":"completed_together","promoted_to":"L2","sourceMessageIds":[101]}""",
        )
        assertEquals(CarryEvidence.COMPLETED, l1.crossSessionEvidence())
    }

    @Test
    fun structuredFieldsProduceFactTopicKeyWithCanonicalPredicate() {
        val r = rules()
        val parsed = r.parseMemoryItems(
            json(
                """{"type":"preference_expression","content":"用户不喜欢吃香菜","subject":"用户","predicate":"不喜欢","object":"吃香菜","polarity":"negative"}""",
                """{"type":"event","content":"用户生日是三月十四日","subject":"用户","predicate":"生日","object":"三月十四日"}""",
            ),
            "operator", "op1", MemoryLevel.L1, MemorySourceKind.PRIVATE_CHAT, "src", "s1",
        )
        assertEquals("fact:negative:用户|dislike|吃香菜", parsed[0].topicKey)
        // 未给 polarity 时按谓词推断：生日属于肯定事实
        assertEquals("fact:positive:用户|birthday|三月十四日", parsed[1].topicKey)
    }

    @Test
    fun structuredParaphrasesGroupWithoutTwentyIdenticalStrings() {
        val r = rules()
        // 同一事实的三种措辞：只有结构化 fact_key 相同，content 完全不同。
        val items = listOf(
            item(1, "preference_expression", "用户喜欢吃辣", importance = 60).copy(
                topicKey = "fact:positive:用户|prefer|川菜", sessionId = "s1",
            ),
            item(2, "preference_expression", "用户口味偏重，爱吃川菜", importance = 55).copy(
                topicKey = "fact:positive:用户|prefer|川菜", sessionId = "s2",
            ),
            item(3, "preference_expression", "用户无辣不欢", importance = 50).copy(
                topicKey = "fact:positive:用户|prefer|川菜", sessionId = "s3",
            ),
        )
        val picked = r.pickPromotionTopic(items, threshold = 20)
        assertNotNull(picked, "结构化事实键 3 条应达到晋升组门（旧版内容指纹需 20 条逐字相同）")
        assertEquals(3, picked.items.size)
        assertEquals("fact:positive:用户|prefer|川菜", picked.topicKey)
    }

    @Test
    fun oppositePolarityIsNeverMergedIntoOneTopic() {
        val r = rules()
        val positive = item(1, "preference_expression", "用户喜欢吃辣", importance = 60).copy(
            topicKey = "fact:positive:用户|prefer|川菜", sessionId = "s1",
        )
        val negative = item(2, "preference_expression", "用户不喜欢吃辣", importance = 60).copy(
            topicKey = "fact:negative:用户|prefer|川菜", sessionId = "s2",
        )
        assertNull(r.pickPromotionTopic(listOf(positive, negative), threshold = 20), "相反极性不得合并")
    }

    @Test
    fun structuredGroupNeedsTwoSessionsUnlessStrongSignal() {
        val r = rules()
        // 单会话只有 2 条：证据太薄，不合并。
        val thin = (1..2).map {
            item(it.toLong(), "event", "普通事实 $it", importance = 50).copy(
                topicKey = "fact:positive:用户|prefer|川菜", sessionId = "s1",
            )
        }
        assertNull(r.pickPromotionTopic(thin, threshold = 20), "单会话 2 条不得合并")

        val strongSameSession = (1..2).map {
            item(it.toLong(), "agreement_commitment", "用户答应周六看电影 $it", importance = 50).copy(
                topicKey = "fact:positive:用户|promise|电影", sessionId = "s1",
            )
        }
        val picked = r.pickPromotionTopic(strongSameSession, threshold = 20)
        assertNotNull(picked, "强信号允许单会话多条（组门=importantPromotionThreshold）")
        assertEquals(2, picked.items.size)
    }

    @Test
    fun legacyContentFingerprintGroupingStillRequiresTwentyItems() {
        val r = rules()
        val legacy = (1..4).map {
            item(it.toLong(), "event", "同一句没有结构的事实", importance = 40).copy(sessionId = "s$it")
        }
        assertNull(r.pickPromotionTopic(legacy, threshold = 20), "无结构化字段时保持旧门槛，避免误合并")
    }

    @Test
    fun promotionEvidenceFollowsOriginalArrayIndexWhenItemsAreDropped() {
        val r = rules()
        val parents = listOf(item(11), item(22), item(33))
        // 第 0 项非法会被丢弃：若按下标对齐「解析后列表」，证据会整体错位（审计 P1-5）。
        val raw = json(
            """{"type":"bogus","content":"非法类型"}""",
            """{"type":"event","content":"新结论A","evidence_ids":[11]}""",
            """{"type":"event","content":"新结论B","evidence_ids":[22,33]}""",
        )
        val promoted = r.parsePromotionItems(
            raw, "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "event:x", parents,
        )
        assertEquals(2, promoted.size)
        assertEquals(listOf(11L), r.evidenceIdsFrom(promoted[0].rawJson), "结论A必须挂父项 11")
        assertEquals(listOf(22L, 33L), r.evidenceIdsFrom(promoted[1].rawJson), "结论B必须挂父项 22/33")
        assertEquals("新结论B", promoted[1].content)
    }

    @Test
    fun promotionEvidenceSurvivesDuplicateDedup() {
        val r = rules()
        val parents = listOf(item(11), item(22))
        // 第 2 项与第 1 项内容重复 → 去重丢弃；剩余结论的证据仍须按各自原始下标取。
        val raw = json(
            """{"type":"event","content":"新结论A","evidence_ids":[11]}""",
            """{"type":"event","content":"新结论B","evidence_ids":[22]}""",
            """{"type":"event","content":"新结论A","evidence_ids":[22]}""",
        )
        val promoted = r.parsePromotionItems(
            raw, "operator", "op1", MemoryLevel.L2, MemorySourceKind.PRIVATE_CHAT, "event:x", parents,
        )
        assertEquals(2, promoted.size)
        assertEquals(listOf(11L), r.evidenceIdsFrom(promoted[0].rawJson))
        assertEquals(listOf(22L), r.evidenceIdsFrom(promoted[1].rawJson))
    }

    @Test
    fun l2PromotionThresholdAndStrongSignalOverride() {
        val settings = SettingsRepository(PromptTestSettings())
        settings.memoryV2PromoteL1Threshold = 20
        settings.memoryV2ImportantPromotionThreshold = 2
        val r = rules(settings)
        val normal = (1..4).map { item(it.toLong(), "event", "普通事件内容${it}", importance = 40, created = now - it * 86_400_000L) }
        assertNull(r.pickPromotionTopic(normal, threshold = 20), "普通事件需达 20 条阈值")
        val strong = (1..3).map { item(it.toLong(), "agreement_commitment", "答应一起去海边看日出", importance = 40, created = now - it * 86_400_000L) }
        // oracle：外层 items.size < threshold 仍按基准阈值拦；强信号改的是组内阈值 topicThreshold
        assertEquals(2, r.topicThreshold(20, strong), "含承诺/重要度≥80/unmetNeed → 用 importantPromotionThreshold=2")
        assertEquals(20, r.topicThreshold(20, (1..3).map { item(it.toLong(), "event", "普通事件", importance = 40) }))
        val picked = r.pickPromotionTopic(strong, threshold = 3)
        assertNotNull(picked, "3 条承诺同主题 → 达到 importantPromotionThreshold=2")
        assertEquals(3, picked.items.size)
        assertEquals(12, r.pickPromotionTopic((1..20).map { item(it.toLong(), "event", "同一主题内容", importance = 40) }, threshold = 20)!!.items.size)
    }

    @Test
    fun l3StabilityGateMatchesOracle() {
        val r = rules()
        fun stableItems(size: Int, spanDays: Long, maxImportance: Int = 60) =
            (1..size).map {
                item(
                    it.toLong(), "preference_expression", "用户喜欢清淡口味${it}",
                    importance = if (it == size) maxImportance else 50,
                    created = now - ((size - it) * spanDays / maxOf(1, size - 1)) * 86_400_000L,
                )
            }
        assertFalse(r.isStableEnoughForL3(stableItems(2, 0, maxImportance = 60)), "不足 3 条且无 importance≥85 → 拒绝")
        assertTrue(r.isStableEnoughForL3(stableItems(2, 0, maxImportance = 90)), "2 条但含 importance≥85 可通过")
        assertTrue(r.isStableEnoughForL3(stableItems(3, 4)), "3 天跨度（size=3 → span=4 天）")
        assertTrue(r.isStableEnoughForL3(stableItems(3, 1)), "同一日内 3 条稳定类型证据可通过")
        assertTrue(r.isStableEnoughForL3(stableItems(4, 1)), "≥4 条")
        assertTrue(r.isStableEnoughForL3(stableItems(3, 1, maxImportance = 95)), "含 importance≥90")
        val eventOnly = (1..5).map { item(it.toLong(), "event", "事件内容${it}", created = now - it * 86_400_000L) }
        assertFalse(r.isStableEnoughForL3(eventOnly), "必须含稳定类型")
    }

    @Test
    fun topicKeyGroupingAndNoiseFilteringMatchOracle() {
        val r = rules()
        assertEquals("preference", r.topicKey("preference_expression", "用户喜欢清淡口味").substringBefore(':'))
        assertEquals("plan", r.topicKey("agreement_commitment", "答应一起看日出").substringBefore(':'))
        assertEquals("plan", r.topicKey("care_reminder", "提醒带伞").substringBefore(':'))
        assertEquals("state", r.topicKey("emotion_state", "最近情绪低落").substringBefore(':'))
        assertEquals("relation", r.topicKey("evaluation_opinion", "认为用户嘴硬心软").substringBefore(':'))
        assertEquals("knowledge", r.topicKey("external_knowledge", "罗德岛的历史").substringBefore(':'))
        assertEquals("event", r.topicKey("event", "用户去了海边").substringBefore(':'))
        // 2-gram 去噪：常见噪音词不进入 topic token
        val key = r.topicKey("event", "用户今天觉得希望没有可以去看海边日落")
        assertTrue(key.startsWith("event:"))
        assertTrue(key.length <= "event:".length + 24, "topic token 上限 24 字")
        // oracle 噪音过滤只剔除「包含噪音词的 2-gram」（用户/今天/觉得/希望/没有/可以），
        // 重叠 gram 仍可能拼接出原词，因此只锁定分组前缀与 token 上限（与 oracle 行为一致）。
        assertTrue(key.removePrefix("event:").isNotBlank())
    }

    @Test
    fun promotionItemScorePrefersImportanceThenRecency() {
        val r = rules()
        assertEquals(50 * 100L + 30L, r.promotionItemScore(item(1, importance = 50, created = now)))
        assertEquals(50 * 100L + 29L, r.promotionItemScore(item(1, importance = 50, created = now - 86_400_000L)))
        assertTrue(r.promotionItemScore(item(1, importance = 51, created = now - 10 * 86_400_000L)) >
            r.promotionItemScore(item(1, importance = 50, created = now)))
    }

    @Test
    fun expiryPrivacyAndCommentRulesMatchOracle() {
        val settings = SettingsRepository(PromptTestSettings())
        settings.cleanDaysMemoryItems = 30
        now = 1767225600000L
        val r = rules(settings)
        assertEquals(now + 30L * 86_400_000L, r.expiresAtFor("event", MemoryLevel.L1))
        settings.cleanDaysMemoryItems = -1
        assertEquals(Long.MAX_VALUE, r.expiresAtFor("event", MemoryLevel.L1))
        assertEquals("private", r.defaultPrivacy(MemorySourceKind.PRIVATE_CHAT))
        assertEquals("public", r.defaultPrivacy(MemorySourceKind.GROUP_CHAT))
        assertEquals("public", r.defaultPrivacy(MemorySourceKind.MOMENT))
        assertEquals("shared", r.defaultPrivacy(MemorySourceKind.DIARY))
        assertEquals("shared", r.defaultPrivacy(MemorySourceKind.MANUAL_MEMORY))
        assertTrue(r.isHighValueComment(MomentComment(momentId = 1, operatorId = "user", operatorName = "用户", content = "随便看看")))
        assertTrue(r.isHighValueComment(MomentComment(momentId = 1, operatorId = "op1", operatorName = "角色", content = "约定周末见")))
        assertFalse(r.isHighValueComment(MomentComment(momentId = 1, operatorId = "op1", operatorName = "角色", content = "哈哈")))
    }
    @Test
    fun sameSessionThreeItemsCanConsolidate() {
        // 真实使用里用户很少跨会话重复同一件事：单会话 3 条同话题应能整合，否则 L2/L3 永不出现。
        val r = rules()
        val items = (1..3).map {
            item(it.toLong(), "preference_expression", "用户喜欢冰美式 $it", importance = 55).copy(
                topicKey = "fact:positive:user|prefer|美式咖啡", sessionId = "s1",
            )
        }
        val picked = r.pickPromotionTopic(items, threshold = 20)
        assertNotNull(picked, "单会话 3 条同话题应达到组门")
        assertEquals(3, picked.items.size)
    }

    @Test
    fun samePredicateDifferentObjectsShareConsolidationGroup() {
        // 事实键为精确召回带宾语，导致逐条几乎不重复；整合要按「极性+主语+谓语」聚合。
        val r = rules()
        val items = listOf(
            item(1, "preference_expression", "用户喜欢铃身上的香气", importance = 45).copy(
                topicKey = "fact:positive:user|prefer|铃身上的香气", sessionId = "s1",
            ),
            item(2, "preference_expression", "用户喜欢铃推荐餐厅", importance = 40).copy(
                topicKey = "fact:positive:user|prefer|铃推荐餐厅", sessionId = "s1",
            ),
            item(3, "preference_expression", "用户喜欢被铃触碰", importance = 55).copy(
                topicKey = "fact:positive:user|prefer|被铃触碰", sessionId = "s1",
            ),
        )
        val picked = r.pickPromotionTopic(items, threshold = 20)
        assertNotNull(picked, "同一谓语的多种宾语应聚成一组")
        assertEquals("fact:positive:user|prefer|汇总", picked.topicKey)
        assertEquals(3, picked.items.size)
    }

    @Test
    fun functionalPredicatesStillKeepTheirObject() {
        // 居住地是单值事实：换城市代表事实变了，不能并成「住杭州/上海」。
        val r = rules()
        val items = listOf(
            item(1, "event", "住杭州", importance = 60).copy(topicKey = "fact:positive:user|reside|杭州", sessionId = "s1"),
            item(2, "event", "住上海", importance = 60).copy(topicKey = "fact:positive:user|reside|上海", sessionId = "s1"),
            item(3, "event", "住北京", importance = 60).copy(topicKey = "fact:positive:user|reside|北京", sessionId = "s1"),
        )
        assertNull(r.pickPromotionTopic(items, threshold = 20), "单值谓语不同取值不得合并")
    }

    @Test
    fun sameDayEvidenceCanReachL3() {
        // 旧口径要求跨 3 天或 ≥4 条，实际不可达；同日 3 条稳定型认知应可升长期。
        val r = rules()
        val now = 1_760_000_000_000L
        val items = (1..3).map {
            item(it.toLong(), "preference_expression", "用户喜欢冰美式 $it", importance = 70).copy(
                topicKey = "fact:positive:user|prefer", sessionId = "s1", createdAt = now + it * 60_000L,
            )
        }
        val picked = r.pickPromotionTopic(items, threshold = 3, requireStable = true)
        assertNotNull(picked, "同日 3 条稳定型证据应可升为长期")
    }

    @Test
    fun singleWeakItemNeverBecomesLongTerm() {
        val r = rules()
        val only = listOf(
            item(1, "event", "用户随口提了一句", importance = 30).copy(
                topicKey = "fact:positive:user|prefer|随口", sessionId = "s1",
            )
        )
        assertNull(r.pickPromotionTopic(only, threshold = 3, requireStable = true), "单条弱证据不得升长期")
    }

}
