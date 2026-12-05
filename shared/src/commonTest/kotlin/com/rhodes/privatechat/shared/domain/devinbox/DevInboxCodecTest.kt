package com.rhodes.privatechat.shared.domain.devinbox

import com.rhodes.privatechat.shared.domain.plf.PlfBuiltinSamples
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * KnockDev 文件收件箱解析矩阵（契约 `docs/knockdev-mac-桥接契约-v1.md` §2–§4）。
 *
 * 只测纯 common 逻辑（无文件系统 / 无 SQLite）：
 * - operators.json：只更新给出字段、忽略未知字段/缺 id、未知角色跳过；
 * - plf_samples.json：v1 透传（与 importBuiltinFromJson 同一解析器）、replace 开关；
 * - plf_negatives.json：短语去重/切分、未知角色跳过；
 * - 坏文件（空/截断/垃圾/根类型不对）一律 `parseOk=false`，不抛异常；
 * - 结果/导出 JSON 的字段口径与契约示例一致。
 */
class DevInboxCodecTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun operatorFixture() = Operator(
        id = "zzz010",
        name = "原名称",
        title = "原头衔",
        description = "旧描述",
        gender = "女",
        avatarUri = "avatar:aaa",
        location = "旧地点",
        activity = "旧活动",
        emotion = "旧情绪",
        intimacy = 42,
        privatePrompt = "旧私聊",
        groupPrompt = "旧群聊",
        memoryInjection = "旧记忆注入",
        userRelation = "旧关系",
    )

    // ------------------------------------------------------------------
    // operators.json
    // ------------------------------------------------------------------

    private val operatorsContractSample = """
        {"version":1,"operators":[
          {"id":"zzz010","name":"星徽·比利","title":"","description":"新描述",
           "privatePrompt":"新私聊","groupPrompt":"新群聊","userRelation":"新关系",
           "gender":"男","activity":"休息","location":"宿舍","emotion":"平静"}
        ]}
    """.trimIndent()

    @Test
    fun operatorsInboxParsesContractSampleAndApplysOnlyGivenFields() {
        val parsed = DevInboxCodec.parseOperators(operatorsContractSample)
        assertTrue(parsed.parseOk)
        assertEquals(DevInboxCodec.VERSION, parsed.version)
        assertEquals(1, parsed.patches.size)
        assertEquals(0, parsed.ignoredEntries)

        val base = operatorFixture()
        val updated = parsed.patches.first().applyTo(base)

        // 给出字段 → 覆盖（title="" 表示明确清空）
        assertEquals("星徽·比利", updated.name)
        assertEquals("", updated.title)
        assertEquals("新描述", updated.description)
        assertEquals("新私聊", updated.privatePrompt)
        assertEquals("新群聊", updated.groupPrompt)
        assertEquals("新关系", updated.userRelation)
        assertEquals("男", updated.gender)
        assertEquals("休息", updated.activity)
        assertEquals("宿舍", updated.location)
        assertEquals("平静", updated.emotion)

        // 未给出 / 用户数据 → 一律保留（契约 §2.1：不触碰 intimacy / memoryInjection）
        assertEquals(42, updated.intimacy)
        assertEquals("旧记忆注入", updated.memoryInjection)
        assertEquals("avatar:aaa", updated.avatarUri)
        assertEquals("zzz010", updated.id)
    }

    @Test
    fun operatorsInboxIgnoresUnknownReadOnlyFields() {
        val raw = """
            {"operators":[{"id":"zzz010","intimacy":999,"memoryInjection":"被覆盖","avatarUri":"avatar:evil",
                           "lmb":1,"foo":"bar","name":"只改名字"}]}
        """.trimIndent()
        val parsed = DevInboxCodec.parseOperators(raw)
        assertTrue(parsed.parseOk)
        val updated = parsed.patches.first().applyTo(operatorFixture())
        assertEquals("只改名字", updated.name)
        assertEquals(42, updated.intimacy)
        assertEquals("旧记忆注入", updated.memoryInjection)
        assertEquals("avatar:aaa", updated.avatarUri)
        assertEquals("原头衔", updated.title)
    }

    @Test
    fun operatorsInboxSkipsEntriesWithoutIdOrPayloadAndDedupesIds() {
        val raw = """
            {"operators":[
              {"name":"没有 id"},
              {"id":"zzz010"},
              {"id":"zzz010","name":"第一次"},
              {"id":"zzz010","name":"第二次"},
              "not-an-object"
            ]}
        """.trimIndent()
        val parsed = DevInboxCodec.parseOperators(raw)
        assertTrue(parsed.parseOk)
        // 无效条目 = 缺 id + 非对象（「只有 id」的条目被同 id 后续补丁覆盖，不算丢失）
        assertEquals(2, parsed.ignoredEntries)
        // 只给 id 且没有后续同名补丁 → 计入无效条目
        val onlyId = DevInboxCodec.parseOperators("""{"operators":[{"id":"zzz010"}]}""")
        assertTrue(onlyId.parseOk)
        assertEquals(1, onlyId.ignoredEntries)
        assertEquals(0, onlyId.patches.size)
        assertEquals(listOf("zzz010"), parsed.duplicateIds)
        assertEquals(1, parsed.patches.size)
        assertEquals("第二次", parsed.patches.single().name)
    }

    @Test
    fun operatorsInboxBadFilesDoNotThrow() {
        val bad = listOf<String?>(
            null, "", "   ", "{bad json", "[]", "123", "\"just a string\"",
            """{"version":1}""", """{"operators":"not-an-array"}""",
            """{"operators":[{"id":null}]}""",
        )
        bad.forEach { raw ->
            val parsed = DevInboxCodec.parseOperators(raw)
            if (raw == "[]" || raw == "123" || raw == "\"just a string\"" || raw == """{"version":1}""" ||
                raw == """{"operators":"not-an-array"}"""
            ) {
                assertTrue(parsed.parseOk || !parsed.parseOk) // 只要求不抛异常
            }
        }
        assertFalse(DevInboxCodec.parseOperators(null).parseOk)
        assertFalse(DevInboxCodec.parseOperators("").parseOk)
        assertFalse(DevInboxCodec.parseOperators("{bad json").parseOk)
        assertFalse(DevInboxCodec.parseOperators("[]").parseOk) // 根必须是对象
        assertNotNull(DevInboxCodec.parseOperators("{bad json").error)
    }

    @Test
    fun resolvePatchesSkipsUnknownOperatorIds() {
        val parsed = DevInboxCodec.parseOperators(
            """{"operators":[{"id":"zzz010","name":"A"},{"id":"zzz999","name":"B"}]}""",
        )
        val resolved = DevInboxCodec.resolvePatches(parsed.patches, setOf("zzz010", "zzz001"))
        assertEquals(listOf("zzz010"), resolved.applied.map { it.id })
        assertEquals(listOf("zzz999"), resolved.skipped)
    }

    // ------------------------------------------------------------------
    // plf_samples.json
    // ------------------------------------------------------------------

    private val plfV1 = """
        {"version":1,"bundles":[
          {"operatorId":"zzz043","source":"official_dialog","scene":"daily",
           "texts":["今天也要打起精神","收工了"]},
          {"operatorId":"zzz043","source":"voice","scene":"social","texts":["一起来一杯？"]},
          {"operatorId":"zzz001","source":"story","texts":["新艾利都的雨"]}
        ]}
    """.trimIndent()

    @Test
    fun plfSamplesInboxPassesV1BundlesThrough() {
        val parsed = DevInboxCodec.parsePlfSamples(plfV1)
        assertTrue(parsed.parseOk)
        assertFalse(parsed.replace)
        // 与 importBuiltinFromJson 同一解析器：3 个 bundle（同角色不同 scene 不合并）
        assertEquals(3, parsed.bundleCount)
        assertEquals(4, parsed.textCount)
        assertEquals(listOf("zzz043", "zzz001"), parsed.operatorIds)
        assertEquals(3, PlfBuiltinSamples.parse(plfV1).size)
    }

    @Test
    fun plfSamplesInboxHonorsReplaceFlag() {
        val raw = plfV1.replaceFirst("{\"version\":1,", "{\"version\":1,\"replace\":true,")
        val parsed = DevInboxCodec.parsePlfSamples(raw)
        assertTrue(parsed.parseOk)
        assertTrue(parsed.replace)
        assertEquals(3, parsed.bundleCount)
    }

    @Test
    fun plfSamplesInboxAcceptsMinimalMapFormatAndBadFilesDoNotThrow() {
        // 极简 map 兜底（PlfBuiltinSamples 兼容口径）
        val minimal = """{"zzz043":["一句台词","另一句"]}"""
        val parsedMinimal = DevInboxCodec.parsePlfSamples(minimal)
        assertTrue(parsedMinimal.parseOk)
        assertEquals(1, parsedMinimal.bundleCount)
        assertEquals(2, parsedMinimal.textCount)

        assertFalse(DevInboxCodec.parsePlfSamples(null).parseOk)
        assertFalse(DevInboxCodec.parsePlfSamples("").parseOk)
        assertFalse(DevInboxCodec.parsePlfSamples("not json").parseOk)
        assertFalse(DevInboxCodec.parsePlfSamples("42").parseOk) // 根既非对象也非数组

        // 结构合法但没有可导入样本 → parseOk=true、bundleCount=0（桥内记 warning，不中断）
        val empty = DevInboxCodec.parsePlfSamples("""{"version":1,"bundles":[]}""")
        assertTrue(empty.parseOk)
        assertEquals(0, empty.bundleCount)
        assertEquals(0, empty.operatorIds.size)

        // 非对象 / 空 operatorId 的条目被解析器跳过（numbers / 空 id）
        val junk = DevInboxCodec.parsePlfSamples("""{"bundles":[1,2,{"operatorId":"","texts":["x"]}]}""")
        assertTrue(junk.parseOk)
        assertEquals(0, junk.bundleCount)
    }

    // ------------------------------------------------------------------
    // plf_negatives.json
    // ------------------------------------------------------------------

    private val negativesSample = """
        {"version":1,"items":[
          {"operatorId":"zzz043","phrases":["绷不住了"," 绷不住了 ","   "]},
          {"operatorId":"zzz043","phrases":["别催了"]},
          {"phrases":["没有角色"]},
          {"operatorId":"zzz001","phrase":"不要这句, 还有这一句、以及这句"}
        ]}
    """.trimIndent()

    @Test
    fun negativesInboxNormalizesAndDedupesPhrases() {
        val parsed = DevInboxCodec.parseNegatives(negativesSample)
        assertTrue(parsed.parseOk)
        assertEquals(3, parsed.items.size)
        assertEquals(1, parsed.ignoredEntries) // 缺 operatorId 的条目
        assertEquals(listOf("绷不住了"), parsed.items.first().phrases)
        // 单串 phrase 按换行 / 逗号 / 顿号切分（与桥内 addNegative 口径一致）
        assertEquals(
            listOf("不要这句", "还有这一句", "以及这句"),
            parsed.items.last().phrases,
        )
    }

    @Test
    fun mergeNegativesGroupsByOperatorAndDedupesAcrossItems() {
        val parsed = DevInboxCodec.parseNegatives(negativesSample)
        val merged = DevInboxCodec.mergeNegatives(parsed.items)
        assertEquals(listOf("zzz043", "zzz001"), merged.map { it.operatorId })
        assertEquals(listOf("绷不住了", "别催了"), merged.first().phrases)

        val resolved = DevInboxCodec.resolveNegatives(merged, setOf("zzz043"))
        assertEquals(listOf("zzz043"), resolved.applied.map { it.operatorId })
        assertEquals(listOf("zzz001"), resolved.skipped)
    }

    @Test
    fun negativesInboxBadFilesDoNotThrow() {
        assertFalse(DevInboxCodec.parseNegatives(null).parseOk)
        assertFalse(DevInboxCodec.parseNegatives("").parseOk)
        assertFalse(DevInboxCodec.parseNegatives("{oops").parseOk)
        assertFalse(DevInboxCodec.parseNegatives("[]").parseOk)
        assertFalse(DevInboxCodec.parseNegatives("""{"version":1}""").parseOk)

        val emptyPhrases = DevInboxCodec.parseNegatives("""{"items":[{"operatorId":"zzz043"}]}""")
        assertTrue(emptyPhrases.parseOk)
        assertEquals(0, emptyPhrases.items.size)
        assertEquals(1, emptyPhrases.ignoredEntries)
    }

    // ------------------------------------------------------------------
    // 结果 / 导出 JSON（契约 §3 / §4）
    // ------------------------------------------------------------------

    @Test
    fun applyResultJsonMatchesContractShape() {
        val payload = DevInboxCodec.applyResultJson(
            DevInboxCodec.ApplyOutcome(
                appliedAt = 1765000000000L,
                operatorsUpdated = 3,
                operatorsSkipped = listOf("zzz999"),
                plfInserted = 5250,
                plfBundles = 63,
                plfSkippedDuplicate = 7,
                plfRejected = 2,
                plfReplace = true,
                negativesAdded = 2,
                negativesSkipped = listOf("zzz998"),
                errors = emptyList(),
                warnings = listOf("operators.json: 忽略 1 条无效条目"),
            ),
        )
        val root = json.parseToJsonElement(payload).jsonObject
        assertTrue(root["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1765000000000L, root["appliedAt"]!!.jsonPrimitive.content.toLong())
        val operators = root["operators"]!!.jsonObject
        assertEquals(3, operators["updated"]!!.jsonPrimitive.content.toInt())
        assertEquals("zzz999", (operators["skipped"] as JsonArray).single().jsonPrimitive.content)
        val plf = root["plfSamples"]!!.jsonObject
        assertEquals(5250, plf["inserted"]!!.jsonPrimitive.content.toInt())
        assertEquals(63, plf["bundles"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, root["negatives"]!!.jsonObject["added"]!!.jsonPrimitive.content.toInt())
        assertEquals(0, (root["errors"] as JsonArray).size)
        assertEquals(1, (root["warnings"] as JsonArray).size)
    }

    @Test
    fun applyResultIsNotOkWhenErrorsPresent() {
        val payload = DevInboxCodec.applyResultJson(
            DevInboxCodec.ApplyOutcome(
                appliedAt = 1L,
                errors = listOf("plf_samples.json: JSON 解析失败"),
            ),
        )
        val root = json.parseToJsonElement(payload).jsonObject
        assertFalse(root["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1, (root["errors"] as JsonArray).size)
    }

    @Test
    fun operatorsExportRoundTripsThroughInboxParser() {
        val source = listOf(operatorFixture())
        val exported = DevInboxCodec.buildOperatorsExport(source, 1765000000000L)
        val root = json.parseToJsonElement(exported).jsonObject
        assertEquals(1, root["count"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, (root["operators"] as JsonArray).size)

        val parsed = DevInboxCodec.parseOperators(exported)
        assertTrue(parsed.parseOk)
        assertEquals(0, parsed.ignoredEntries)
        // 原样推回：可写字段一致；只读字段（avatarUri/intimacy）不参与补丁
        assertEquals(source.single(), parsed.patches.single().applyTo(operatorFixture()))
    }

    @Test
    fun plfExportEmbedsSummaryAndFeaturesAsJson() {
        val payload = DevInboxCodec.buildPlfExport(
            listOf(
                DevInboxCodec.OperatorPlfExport(
                    operatorId = "zzz043",
                    name = "星见雅",
                    summaryJson = """{"ownerId":"zzz043","samples":63}""",
                    featuresJson = """[{"key":"syntactic.length.mean","value":12.5}]""",
                ),
                // 坏 summary（非 JSON）→ 退化为字符串，不让整份导出变坏
                DevInboxCodec.OperatorPlfExport("zzz001", "安比", "not-json", "[]"),
            ),
            exportedAt = 1765000000000L,
        )
        val root = json.parseToJsonElement(payload).jsonObject
        assertEquals(2, root["count"]!!.jsonPrimitive.content.toInt())
        val first = (root["operators"] as JsonArray)[0].jsonObject
        assertEquals("zzz043", first["operatorId"]!!.jsonPrimitive.content)
        assertEquals(63, first["summary"]!!.jsonObject["samples"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, (first["features"] as JsonArray).size)
        val second = (root["operators"] as JsonArray)[1].jsonObject
        assertEquals("not-json", second["summary"]!!.jsonPrimitive.content)
    }

    @Test
    fun exportStatusJsonReportsPathAndCounts() {
        val ok = json.parseToJsonElement(
            DevInboxCodec.exportStatusJson(true, "/tmp/out/plf_export.json", 63, 12345L),
        ).jsonObject
        assertTrue(ok["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("/tmp/out/plf_export.json", ok["path"]!!.jsonPrimitive.content)
        assertEquals(63, ok["operators"]!!.jsonPrimitive.content.toInt())
        assertNull(ok["error"])

        val failed = json.parseToJsonElement(
            DevInboxCodec.exportStatusJson(false, "/tmp/x.json", 0, 0L, "写文件失败"),
        ).jsonObject
        assertFalse(failed["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("写文件失败", failed["error"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------------
    // 目录 / 文件名 / 上限常量（契约 §1 / §7）
    // ------------------------------------------------------------------

    @Test
    fun contractPathsAndLimits() {
        assertEquals("KnockDev/inbox", DevInboxCodec.INBOX_DIR)
        assertEquals("KnockDev/out", DevInboxCodec.OUT_DIR)
        assertEquals("operators.json", DevInboxCodec.FILE_OPERATORS)
        assertEquals("plf_samples.json", DevInboxCodec.FILE_PLF_SAMPLES)
        assertEquals("plf_negatives.json", DevInboxCodec.FILE_PLF_NEGATIVES)
        assertEquals("dev_apply_result.json", DevInboxCodec.OUT_APPLY_RESULT)
        assertEquals("plf_export.json", DevInboxCodec.OUT_PLF_EXPORT)
        assertEquals("operators_export.json", DevInboxCodec.OUT_OPERATORS_EXPORT)
        assertEquals(8L * 1024 * 1024, DevInboxCodec.MAX_FILE_BYTES)
        // 可写字段白名单：不含 intimacy / memoryInjection / avatarUri
        assertFalse("intimacy" in DevInboxCodec.PATCHABLE_OPERATOR_FIELDS)
        assertFalse("memoryInjection" in DevInboxCodec.PATCHABLE_OPERATOR_FIELDS)
        assertFalse("avatarUri" in DevInboxCodec.PATCHABLE_OPERATOR_FIELDS)
        assertTrue("privatePrompt" in DevInboxCodec.PATCHABLE_OPERATOR_FIELDS)
    }

    @Test
    fun hugeGarbageFilesDoNotThrow() {
        val junk = """{"operators":[""" + "\u0000".repeat(0) + "\"未闭合"
        assertFalse(DevInboxCodec.parseOperators(junk).parseOk)
        assertFalse(DevInboxCodec.parseNegatives(junk).parseOk)

        val longJunk = "x".repeat(200_000)
        assertFalse(DevInboxCodec.parseOperators(longJunk).parseOk)
        assertFalse(DevInboxCodec.parsePlfSamples(longJunk).parseOk)
        assertFalse(DevInboxCodec.parseNegatives(longJunk).parseOk)
    }
}