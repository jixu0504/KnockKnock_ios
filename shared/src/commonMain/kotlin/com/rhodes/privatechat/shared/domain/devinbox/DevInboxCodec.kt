package com.rhodes.privatechat.shared.domain.devinbox

import com.rhodes.privatechat.shared.domain.plf.PlfBuiltinSamples
import com.rhodes.privatechat.shared.model.Operator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * KnockDev（macOS 辅助 App）× 敲敲 iOS「文件收件箱」的纯数据层。
 *
 * 契约：[docs/knockdev-mac-桥接契约-v1.md]（目录/文件格式/结果字段以它为准）。
 *
 * 本对象**不碰文件系统、不碰 DB**：只做 JSON 解析、字段补丁、去重/跳过判定与结果 JSON 拼装。
 * 这样 commonTest 无需 SQLite/Foundation 就能覆盖解析矩阵；真正的读文件 / 写 DB 在
 * appleMain 的 `DevInboxBridge` 里。
 *
 * 设计口径：
 * - **只更新给出的字段**：补丁字段为 `null` = Mac 侧没给 → 保持 DB 原值（intimacy / memoryInjection /
 *   avatarUri 等用户数据永不覆盖）。
 * - **坏文件不崩**：任何结构问题都返回 `parseOk=false` + `error`，绝不抛异常。
 * - **未知 operatorId**：由 [resolvePatches] / [resolveNegatives] 用「DB 全量 id 集合」过滤，记 skipped。
 */
object DevInboxCodec {

    // ---------------- 目录 / 文件名（契约 §1–§4） ----------------

    /** App 沙盒 Documents 下的收件箱（Mac 推入）。 */
    const val INBOX_DIR = "KnockDev/inbox"

    /** App 沙盒 Documents 下的回写目录（Mac 拉取）。 */
    const val OUT_DIR = "KnockDev/out"

    const val FILE_OPERATORS = "operators.json"
    const val FILE_PLF_SAMPLES = "plf_samples.json"
    const val FILE_PLF_NEGATIVES = "plf_negatives.json"

    const val OUT_APPLY_RESULT = "dev_apply_result.json"
    const val OUT_PLF_EXPORT = "plf_export.json"
    const val OUT_OPERATORS_EXPORT = "operators_export.json"

    /** 收件箱格式版本（v1）。 */
    const val VERSION = 1

    /** 单文件上限 8MB（契约 §7）。 */
    const val MAX_FILE_BYTES: Long = 8L * 1024 * 1024

    /** operators.json 允许写入的字段（契约 §2.1；其它字段一律忽略，避免覆盖用户数据）。 */
    val PATCHABLE_OPERATOR_FIELDS: List<String> = listOf(
        "name", "title", "description", "privatePrompt", "groupPrompt",
        "userRelation", "gender", "activity", "location", "emotion",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ------------------------------------------------------------------
    // operators.json
    // ------------------------------------------------------------------

    /**
     * 单角色人设补丁：`null` = 该字段没给出（保持原值），空串 = 明确清空。
     */
    data class OperatorPatch(
        val id: String,
        val name: String? = null,
        val title: String? = null,
        val description: String? = null,
        val privatePrompt: String? = null,
        val groupPrompt: String? = null,
        val userRelation: String? = null,
        val gender: String? = null,
        val activity: String? = null,
        val location: String? = null,
        val emotion: String? = null,
    ) {
        /** 至少有一个可写字段；只有 id 的条目视为无效条目（跳过并计数）。 */
        val hasPayload: Boolean
            get() = name != null || title != null || description != null ||
                privatePrompt != null || groupPrompt != null || userRelation != null ||
                gender != null || activity != null || location != null || emotion != null

        /**
         * 套用到 DB 现有行：**只覆盖非 null 字段**。
         * intimacy / memoryInjection / avatarUri / lmb 等一律保留（契约 §2.1 边界）。
         */
        fun applyTo(base: Operator): Operator = base.copy(
            name = name ?: base.name,
            title = title ?: base.title,
            description = description ?: base.description,
            privatePrompt = privatePrompt ?: base.privatePrompt,
            groupPrompt = groupPrompt ?: base.groupPrompt,
            userRelation = userRelation ?: base.userRelation,
            gender = gender ?: base.gender,
            activity = activity ?: base.activity,
            location = location ?: base.location,
            emotion = emotion ?: base.emotion,
        )
    }

    data class OperatorsInbox(
        val parseOk: Boolean,
        val version: Int = VERSION,
        /** 已按 id 去重（同 id 多条 → 后者覆盖前者），且只保留有字段的补丁。 */
        val patches: List<OperatorPatch> = emptyList(),
        /** 被忽略的条目数（缺 id / 非对象 / 合并去重后仍无任何可写字段）。 */
        val ignoredEntries: Int = 0,
        /** 重复出现的 id（后者生效）。 */
        val duplicateIds: List<String> = emptyList(),
        val error: String? = null,
    )

    /** 解析 `{"version":1,"operators":[{...}]}`；坏文件 → `parseOk=false`（不抛异常）。 */
    fun parseOperators(raw: String?): OperatorsInbox {
        val text = raw?.removePrefix("\uFEFF")?.trim()
        if (text.isNullOrEmpty()) return OperatorsInbox(parseOk = false, error = "文件为空")
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull()
            ?: return OperatorsInbox(parseOk = false, error = "JSON 解析失败")
        val obj = root as? JsonObject
            ?: return OperatorsInbox(parseOk = false, error = "根节点必须是 JSON 对象")
        val array = obj["operators"] as? JsonArray
            ?: return OperatorsInbox(parseOk = false, error = "缺少 operators 数组")

        var ignored = 0
        val parsed = mutableListOf<OperatorPatch>()
        array.forEach { element ->
            val item = element as? JsonObject
            if (item == null) {
                ignored++
                return@forEach
            }
            val id = item.stringField("id")?.trim().orEmpty()
            if (id.isEmpty()) {
                ignored++
                return@forEach
            }
            parsed += OperatorPatch(
                id = id,
                name = item.stringField("name"),
                title = item.stringField("title"),
                description = item.stringField("description"),
                privatePrompt = item.stringField("privatePrompt"),
                groupPrompt = item.stringField("groupPrompt"),
                userRelation = item.stringField("userRelation"),
                gender = item.stringField("gender"),
                activity = item.stringField("activity"),
                location = item.stringField("location"),
                emotion = item.stringField("emotion"),
            )
        }

        // 同 id 多条：后者覆盖前者（Mac 端编辑时可能拆成多条补丁）
        val merged = linkedMapOf<String, OperatorPatch>()
        val duplicates = mutableListOf<String>()
        parsed.forEach { patch ->
            if (merged.containsKey(patch.id)) duplicates += patch.id
            merged[patch.id] = patch
        }
        ignored += merged.values.count { !it.hasPayload }

        return OperatorsInbox(
            parseOk = true,
            version = obj.intField("version") ?: VERSION,
            patches = merged.values.filter { it.hasPayload },
            ignoredEntries = ignored,
            duplicateIds = duplicates.distinct(),
        )
    }

    data class ResolvedPatches(
        val applied: List<OperatorPatch>,
        /** 未知 operatorId（契约：跳过并记录）。 */
        val skipped: List<String>,
    )

    /** 用 DB 现有 id 集合过滤补丁；未知 id 进 [ResolvedPatches.skipped]。 */
    fun resolvePatches(patches: List<OperatorPatch>, knownOperatorIds: Set<String>): ResolvedPatches =
        ResolvedPatches(
            applied = patches.filter { it.id in knownOperatorIds },
            skipped = patches.map { it.id }.filter { it !in knownOperatorIds }.distinct(),
        )

    // ------------------------------------------------------------------
    // plf_samples.json（v1，直接透传给 PlfBridge.importBuiltinFromJson）
    // ------------------------------------------------------------------

    data class PlfSamplesInbox(
        val parseOk: Boolean,
        /** 契约 §2.2 可选 `"replace": true`：先删该角色内置样本再导入。 */
        val replace: Boolean = false,
        val operatorIds: List<String> = emptyList(),
        val bundleCount: Int = 0,
        val textCount: Int = 0,
        val error: String? = null,
    )

    /**
     * 解析 `{"version":1,"replace":false,"bundles":[{operatorId,source,scene,texts}]}`。
     *
     * bundles 走 [PlfBuiltinSamples.parse]（与 `importBuiltinFromJson` 同一解析器），
     * 因此这里只做「结构是否可读 / replace 开关 / 角色已知性」的预检，**原始文本**仍原样交给
     * `importBuiltinFromJson` 透传（避免两套解析口径不一致）。
     */
    fun parsePlfSamples(raw: String?): PlfSamplesInbox {
        val text = raw?.removePrefix("\uFEFF")?.trim()
        if (text.isNullOrEmpty()) return PlfSamplesInbox(parseOk = false, error = "文件为空")
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull()
            ?: return PlfSamplesInbox(parseOk = false, error = "JSON 解析失败")
        if (root !is JsonObject && root !is JsonArray) {
            return PlfSamplesInbox(parseOk = false, error = "根节点必须是 JSON 对象或数组")
        }
        val replace = (root as? JsonObject)?.booleanField("replace") == true
        val bundles = runCatching { PlfBuiltinSamples.parse(text) }.getOrDefault(emptyList())
        return PlfSamplesInbox(
            parseOk = true,
            replace = replace,
            operatorIds = bundles.map { it.operatorId }.distinct(),
            bundleCount = bundles.size,
            textCount = bundles.sumOf { it.texts.size },
        )
    }

    // ------------------------------------------------------------------
    // plf_negatives.json
    // ------------------------------------------------------------------

    data class NegativeItem(
        val operatorId: String,
        val phrases: List<String>,
    )

    data class NegativesInbox(
        val parseOk: Boolean,
        val version: Int = VERSION,
        val items: List<NegativeItem> = emptyList(),
        /** 被忽略的条目数（缺 operatorId / 没有有效短语 / 非对象）。 */
        val ignoredEntries: Int = 0,
        val error: String? = null,
    )

    /**
     * 解析 `{"version":1,"items":[{"operatorId":"zzz043","phrases":["绷不住了"]}]}`。
     * 短语也接受 `"phrase"` / `"text"` 单串（按换行 / 中文逗号 / 顿号切分，与桥内 addNegative 口径一致）。
     */
    fun parseNegatives(raw: String?): NegativesInbox {
        val text = raw?.removePrefix("\uFEFF")?.trim()
        if (text.isNullOrEmpty()) return NegativesInbox(parseOk = false, error = "文件为空")
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull()
            ?: return NegativesInbox(parseOk = false, error = "JSON 解析失败")
        val obj = root as? JsonObject
            ?: return NegativesInbox(parseOk = false, error = "根节点必须是 JSON 对象")
        val array = obj["items"] as? JsonArray
            ?: return NegativesInbox(parseOk = false, error = "缺少 items 数组")

        var ignored = 0
        val items = mutableListOf<NegativeItem>()
        array.forEach { element ->
            val item = element as? JsonObject
            if (item == null) {
                ignored++
                return@forEach
            }
            val operatorId = item.stringField("operatorId")?.trim().orEmpty()
            if (operatorId.isEmpty()) {
                ignored++
                return@forEach
            }
            val phrases = buildList {
                (item["phrases"] as? JsonArray)?.forEach { value ->
                    val phrase = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (phrase != null) add(phrase)
                }
                listOf("phrase", "text").forEach { key ->
                    item.stringField(key)?.let { addAll(it.split('\n', ',', '，', '、')) }
                }
            }
            val normalized = normalizePhrases(phrases)
            if (normalized.isEmpty()) {
                ignored++
                return@forEach
            }
            items += NegativeItem(operatorId, normalized)
        }
        return NegativesInbox(
            parseOk = true,
            version = obj.intField("version") ?: VERSION,
            items = items,
            ignoredEntries = ignored,
        )
    }

    /** 去空白 + 去空串 + 保序去重。 */
    fun normalizePhrases(raw: List<String>): List<String> =
        raw.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 同角色多条 items 合并成一条（短语保序去重；减少 rebuild 次数）。 */
    fun mergeNegatives(items: List<NegativeItem>): List<NegativeItem> {
        val byId = linkedMapOf<String, MutableList<String>>()
        items.forEach { item ->
            byId.getOrPut(item.operatorId) { mutableListOf() }.addAll(item.phrases)
        }
        return byId.map { (id, phrases) -> NegativeItem(id, normalizePhrases(phrases)) }
            .filter { it.phrases.isNotEmpty() }
    }

    data class ResolvedNegatives(
        val applied: List<NegativeItem>,
        val skipped: List<String>,
    )

    /** 过滤未知 operatorId（契约：跳过并记录）。 */
    fun resolveNegatives(items: List<NegativeItem>, knownOperatorIds: Set<String>): ResolvedNegatives =
        ResolvedNegatives(
            applied = items.filter { it.operatorId in knownOperatorIds && it.phrases.isNotEmpty() },
            skipped = items.map { it.operatorId }.filter { it !in knownOperatorIds }.distinct(),
        )

    // ------------------------------------------------------------------
    // 结果 / 导出 JSON（契约 §3 / §4）
    // ------------------------------------------------------------------

    data class ApplyOutcome(
        val appliedAt: Long,
        val operatorsUpdated: Int = 0,
        val operatorsSkipped: List<String> = emptyList(),
        val plfInserted: Int = 0,
        val plfBundles: Int = 0,
        val plfSkippedDuplicate: Int = 0,
        val plfRejected: Int = 0,
        val plfReplace: Boolean = false,
        val negativesAdded: Int = 0,
        val negativesSkipped: List<String> = emptyList(),
        val errors: List<String> = emptyList(),
        val warnings: List<String> = emptyList(),
    )

    /** 契约 §3 结果文件：`ok/appliedAt/operators/plfSamples/negatives/errors`（+ warnings 扩展）。 */
    fun applyResultJson(outcome: ApplyOutcome): String = buildJsonObject {
        put("ok", outcome.errors.isEmpty())
        put("appliedAt", outcome.appliedAt)
        put("operators", buildJsonObject {
            put("updated", outcome.operatorsUpdated)
            put("skipped", buildJsonArray { outcome.operatorsSkipped.forEach { add(JsonPrimitive(it)) } })
        })
        put("plfSamples", buildJsonObject {
            put("inserted", outcome.plfInserted)
            put("bundles", outcome.plfBundles)
            put("skippedDuplicate", outcome.plfSkippedDuplicate)
            put("rejected", outcome.plfRejected)
            put("replace", outcome.plfReplace)
        })
        put("negatives", buildJsonObject {
            put("added", outcome.negativesAdded)
            put("skipped", buildJsonArray { outcome.negativesSkipped.forEach { add(JsonPrimitive(it)) } })
        })
        put("errors", buildJsonArray { outcome.errors.forEach { add(JsonPrimitive(it)) } })
        put("warnings", buildJsonArray { outcome.warnings.forEach { add(JsonPrimitive(it)) } })
    }.toString()

    /**
     * 契约 §4 `operators_export.json`：DB 全量角色，字段与收件箱补丁同口径
     * （Mac 拉取 → 编辑 → 原样推回即可）。`avatarUri`/`intimacy` 仅作只读参考，
     * 回推时被 [parseOperators] 忽略，不会覆盖用户数据。
     */
    fun buildOperatorsExport(operators: List<Operator>, exportedAt: Long): String = buildJsonObject {
        put("version", VERSION)
        put("exportedAt", exportedAt)
        put("count", operators.size)
        put("operators", buildJsonArray {
            operators.forEach { op ->
                add(buildJsonObject {
                    put("id", op.id)
                    put("name", op.name)
                    put("title", op.title)
                    put("description", op.description)
                    put("privatePrompt", op.privatePrompt)
                    put("groupPrompt", op.groupPrompt)
                    put("userRelation", op.userRelation)
                    put("gender", op.gender)
                    put("activity", op.activity)
                    put("location", op.location)
                    put("emotion", op.emotion)
                    // 只读参考（回推忽略）
                    put("avatarUri", op.avatarUri)
                    put("intimacy", op.intimacy)
                })
            }
        })
    }.toString()

    data class OperatorPlfExport(
        val operatorId: String,
        val name: String,
        /** `PlfBridge.summaryJson(operatorId)` 原样。 */
        val summaryJson: String,
        /** `PlfBridge.featuresJson(operatorId, "", "")` 原样（全部分类/情境）。 */
        val featuresJson: String,
    )

    /** 契约 §4 `plf_export.json`：所有角色 summary + features。 */
    fun buildPlfExport(entries: List<OperatorPlfExport>, exportedAt: Long): String = buildJsonObject {
        put("version", VERSION)
        put("exportedAt", exportedAt)
        put("count", entries.size)
        put("operators", buildJsonArray {
            entries.forEach { entry ->
                add(buildJsonObject {
                    put("operatorId", entry.operatorId)
                    put("name", entry.name)
                    put("summary", parseOrString(entry.summaryJson))
                    put("features", parseOrString(entry.featuresJson))
                })
            }
        })
    }.toString()

    /** 导出类桥方法的返回值（写文件成功与否 + 路径 + 条数，便于 Swift 日志/Mac 端展示）。 */
    fun exportStatusJson(
        ok: Boolean,
        path: String,
        operators: Int,
        bytes: Long,
        error: String? = null,
    ): String = buildJsonObject {
        put("ok", ok)
        put("path", path)
        put("operators", operators)
        put("bytes", bytes)
        if (error != null) put("error", error)
    }.toString()

    // ------------------------------------------------------------------
    // 内部 JSON 辅助
    // ------------------------------------------------------------------

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.intField(key: String): Int? =
        (this[key] as? JsonPrimitive)?.content?.toIntOrNull()

    private fun JsonObject.booleanField(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.content?.lowercase()?.let {
            when (it) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
        }

    /** summary/features 是桥产出的 JSON 串；万一格式坏了也不让结果文件整体变坏。 */
    private fun parseOrString(text: String): JsonElement =
        runCatching { json.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) }
}