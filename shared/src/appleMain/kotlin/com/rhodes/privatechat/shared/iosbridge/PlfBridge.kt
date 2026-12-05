package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.plf.PlfAppleResourceLoader
import com.rhodes.privatechat.shared.domain.plf.PlfCategory
import com.rhodes.privatechat.shared.domain.plf.PlfColdStart
import com.rhodes.privatechat.shared.domain.plf.PlfColdStartResult
import com.rhodes.privatechat.shared.domain.plf.PlfConfig
import com.rhodes.privatechat.shared.domain.plf.PlfPersonaInference
import com.rhodes.privatechat.shared.domain.plf.PlfProfileService
import com.rhodes.privatechat.shared.domain.plf.PlfResourceLoader
import com.rhodes.privatechat.shared.domain.plf.PlfRuntime
import com.rhodes.privatechat.shared.domain.plf.PlfScene
import com.rhodes.privatechat.shared.domain.plf.PlfSettingsSource
import com.rhodes.privatechat.shared.domain.plf.PlfSqlStore
import com.rhodes.privatechat.shared.domain.plf.SettingsRepositoryPlfSource
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlin.time.Clock

/**
 * PLF 设置页桥（Swift 侧唯一入口，C 方案 UI 使用）。
 *
 * 线程：**全部同步**。Swift 请统一在后台队列（`DispatchQueue.global`）调用，
 * 结果回主线程再刷新 UI；config 保存后下一次生成自动生效（[PlfRuntime] 每次读 settings）。
 *
 * 参数键：与 `PlfConfig` 常量一一对应（`plf_enabled` / `plf_surface_*` / 阈值 / 衰减 / 闸门…）。
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "PlfBridge")
class PlfBridge internal constructor(
    private val database: RhodesDatabase,
    private val settings: SettingsRepository,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun settingsSource(): PlfSettingsSource = SettingsRepositoryPlfSource(settings)

    private fun service(): PlfProfileService = PlfProfileService(PlfSqlStore(database), PlfConfig.from(settingsSource()))

    // ------------------------------------------------------------------
    // 概览 / 样本 / 特征 / 证据
    // ------------------------------------------------------------------

    fun summaryJson(operatorId: String): String = buildJsonObject {
        val s = service().summary(operatorId)
        put("ownerId", s.ownerId)
        put("samples", s.sampleCount)
        put("features", s.featureCount)
        put("stable", s.stableCount)
        put("trend", s.trendCount)
        put("observed", s.observedCount)
        put("rejected", s.rejectedCount)
        put("evidence", s.evidenceCount)
        put("explicitNegatives", s.explicitNegativeCount)
        put("latestObservedAt", s.latestObservedAt)
        put("categories", buildJsonObject { s.categoryCounts.forEach { (k, v) -> put(k, v) } })
        put("contexts", buildJsonObject { s.contextCounts.forEach { (k, v) -> put(k, v) } })
        put("scenes", buildJsonObject { s.sceneCounts.forEach { (k, v) -> put(k, v) } })
    }.toString()

    fun overviewJson(operatorId: String): String = service().overviewJson(operatorId, clock())

    fun samplesJson(operatorId: String): String = buildJsonArray {
        service().samples(operatorId).forEach { sample ->
            add(buildJsonObject {
                put("id", sample.id)
                put("text", sample.text)
                put("provenance", sample.provenance)
                put("confirmed", sample.confirmed)
                put("createdAt", sample.createdAt)
                put("scene", sample.scene)
                put("contexts", buildJsonArray { sample.contexts.sorted().forEach { add(JsonPrimitive(it)) } })
            })
        }
    }.toString()

    fun featuresJson(operatorId: String, category: String, context: String): String {
        val cat = category.trim().takeIf { it.isNotEmpty() }?.let { PlfCategory.fromKey(it) }
        val ctx = context.trim().takeIf { it.isNotEmpty() }
        return buildJsonArray {
            service().features(operatorId, cat, ctx).forEach { f ->
                add(buildJsonObject {
                    put("key", f.featureKey)
                    put("category", f.category.key)
                    put("name", f.name)
                    put("value", f.value.value)
                    put("count", f.value.count)
                    put("samples", f.value.samples)
                    put("occurrenceCount", f.occurrenceCount)
                    put("sampleCount", f.sampleCount)
                    put("origin", f.origin.key)
                    put("confidence", f.confidence)
                    put("status", f.status.key)
                    put("lastObservedAt", f.lastObservedAt)
                    put("contexts", buildJsonArray { f.contexts.sorted().forEach { add(JsonPrimitive(it)) } })
                })
            }
        }.toString()
    }

    fun evidenceJson(operatorId: String, featureKey: String): String = buildJsonArray {
        service().evidenceFor(operatorId, featureKey).forEach { e ->
            add(buildJsonObject {
                put("featureKey", e.featureKey)
                put("sampleId", e.sampleId)
                put("excerpt", e.excerpt)
                put("contextTag", e.contextTag)
                put("observedAt", e.observedAt)
            })
        }
    }.toString()

    // ------------------------------------------------------------------
    // 样本管理
    // ------------------------------------------------------------------

    /** 旧签名（兼容）：scene 缺省 → 逐行自动判定（[PlfScene.classify]）。 */
    fun importPasted(operatorId: String, text: String): String = importPasted(operatorId, text, "")

    /**
     * 新签名：scene = `daily|social|combat|story|emotional|unknown`；
     * 空串 `""` = 逐行自动判定；`"unknown"` = 显式保守（检索时按 story 处理，不用于日常）。
     */
    fun importPasted(operatorId: String, text: String, scene: String): String {
        val normalized = if (scene.trim().isEmpty()) null else PlfScene.normalize(scene)
        val result = service().importPasted(operatorId, text, nowMs = clock(), scene = normalized)
        return importResultJson(result.operatorId, result.inserted, result.skippedDuplicate, result.rejected, result.reasons)
    }

    fun importBuiltin(): String = importResultsJson(service().importBuiltin(PlfAppleResourceLoader, nowMs = clock()))

    /**
     * 直接从爬取规格 v1 的 JSON 字符串批量导入（lead 预处理后的语料灌入设备）。
     * JSON 走 `PlfBuiltinSamples.parse`：scene 缺省 → 逐行自动判定；显式 unknown → 保守。
     */
    fun importBuiltinFromJson(jsonText: String): String =
        importResultsJson(service().importBuiltinFromJson(jsonText, nowMs = clock()))

    // ------------------------------------------------------------------
    // 冷启动 / 人设推断（task-37；用户不需要手工填问卷）
    // ------------------------------------------------------------------

    /** 可选手动校准问卷（8 题）JSON；UI 标「可选」。 */
    fun coldStartSpecJson(): String = service().coldStartSpecJson()

    /** 可选手动校准：写入 explicit_user/stable；同题换选项幂等。 */
    fun saveColdStart(operatorId: String, answersJson: String): String =
        coldStartJson(service().saveColdStart(operatorId, answersJson, nowMs = clock()))

    /** 自动冷启动（强制重算一套人设预设，origin=inferred，confidence≈0.35）。 */
    fun autoColdStart(operatorId: String): String {
        val persona = personaInput(operatorId)
            ?: return coldStartJson(PlfColdStartResult(operatorId, ok = false, error = "operator 不存在"))
        return coldStartJson(service().autoColdStart(operatorId, persona, nowMs = clock()))
    }

    /** 幂等自动初始化：画像已有特征 → 跳过；「自动初始化该角色」按钮用它。 */
    fun ensureColdStart(operatorId: String): String {
        val persona = personaInput(operatorId)
            ?: return coldStartJson(PlfColdStartResult(operatorId, ok = false, error = "operator 不存在"))
        return coldStartJson(service().ensureColdStart(operatorId, persona, nowMs = clock()))
    }

    /** 人设口吻推断（再次执行）；返回新增/更新的特征数。 */
    fun personaInfer(operatorId: String): Int {
        val persona = personaInput(operatorId) ?: return 0
        return service().personaInfer(operatorId, persona, nowMs = clock()).updatedCount
    }

    /** 单条文本的场景自动判定（与爬取脚本对齐口径；供预览/诊断）。 */
    fun classifyScene(text: String): String = PlfScene.classify(text)

    fun deleteSample(operatorId: String, sampleId: Long): String {
        val rebuild = service().deleteSample(operatorId, sampleId, nowMs = clock())
        return buildJsonObject {
            put("ok", rebuild != null)
            if (rebuild != null) {
                put("sampleCount", rebuild.sampleCount)
                put("featureCount", rebuild.featureCount)
                put("stableCount", rebuild.stableCount)
            }
        }.toString()
    }

    fun rebuild(operatorId: String): String {
        val r = service().rebuild(operatorId, nowMs = clock())
        return buildJsonObject {
            put("ownerId", r.ownerId)
            put("sampleCount", r.sampleCount)
            put("featureCount", r.featureCount)
            put("stableCount", r.stableCount)
            put("evidenceCount", r.evidenceCount)
            put("contexts", buildJsonObject { r.contextCounts.forEach { (k, v) -> put(k, v) } })
        }.toString()
    }

    // ------------------------------------------------------------------
    // 负面偏好 / 特征裁决
    // ------------------------------------------------------------------

    fun addNegative(operatorId: String, phrase: String): String {
        val terms = phrase.split('\n', ',', '，', '、').map { it.trim() }.filter { it.isNotEmpty() }
        val keys = service().addExplicitNegative(operatorId, terms, nowMs = clock())
        return buildJsonObject {
            put("added", keys.size)
            put("keys", buildJsonArray { keys.forEach { add(JsonPrimitive(it)) } })
        }.toString()
    }

    fun removeNegative(operatorId: String, phrase: String): String {
        val removed = service().removeExplicitNegative(operatorId, phrase.trim())
        return buildJsonObject { put("removed", removed) }.toString()
    }

    fun rejectFeature(operatorId: String, featureKey: String): String {
        val ok = service().rejectFeature(operatorId, featureKey, nowMs = clock())
        return buildJsonObject { put("ok", ok) }.toString()
    }

    fun unrejectFeature(operatorId: String, featureKey: String): String {
        val ok = service().unrejectFeature(operatorId, featureKey, nowMs = clock())
        return buildJsonObject { put("ok", ok) }.toString()
    }

    // ------------------------------------------------------------------
    // 配置
    // ------------------------------------------------------------------

    fun configJson(): String {
        val cfg = PlfConfig.from(settingsSource()).sanitized()
        return buildJsonObject {
            put("enabled", cfg.enabled)
            put("surfacePrivate", cfg.surfacePrivate)
            put("surfaceGroup", cfg.surfaceGroup)
            put("surfaceMoment", cfg.surfaceMoment)
            put("surfaceProactive", cfg.surfaceProactive)
            put("observeMin", cfg.observeMin)
            put("trendMin", cfg.trendMin)
            put("stableMin", cfg.stableMin)
            put("decayMode", cfg.decayMode)
            put("decayHalfLifeDays", cfg.decayHalfLifeDaysOverride)
            put("maxSignatureFeatures", cfg.maxSignatureFeatures)
            put("contextFeatureLimit", cfg.contextFeatureLimit)
            put("necessityGateEnabled", cfg.necessityGateEnabled)
        }.toString()
    }

    /**
     * 保存配置（只覆盖 json 里出现的键；未知键忽略）。
     * 返回 true = 已写入（下一次生成/检索自动生效）。
     */
    fun saveConfig(jsonText: String): Boolean {
        val root = runCatching { json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull() ?: return false
        fun str(key: String): String? = (root[key] as? JsonPrimitive)?.content
        fun int(key: String): Int? = (root[key] as? JsonPrimitive)?.content?.toIntOrNull()
        fun bool(key: String): Boolean? = (root[key] as? JsonPrimitive)?.content?.let {
            when (it.lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
        }
        str(PlfConfig.KEY_DECAY_MODE)?.let { settings.putString(PlfConfig.KEY_DECAY_MODE, PlfConfig.normalizeDecayMode(it)) }
        int(PlfConfig.KEY_OBSERVE_MIN)?.let { settings.putInt(PlfConfig.KEY_OBSERVE_MIN, it) }
        int(PlfConfig.KEY_TREND_MIN)?.let { settings.putInt(PlfConfig.KEY_TREND_MIN, it) }
        int(PlfConfig.KEY_STABLE_MIN)?.let { settings.putInt(PlfConfig.KEY_STABLE_MIN, it) }
        int(PlfConfig.KEY_DECAY_HALF_LIFE_DAYS)?.let { settings.putInt(PlfConfig.KEY_DECAY_HALF_LIFE_DAYS, it) }
        int(PlfConfig.KEY_MAX_SIGNATURE)?.let { settings.putInt(PlfConfig.KEY_MAX_SIGNATURE, it) }
        int(PlfConfig.KEY_CONTEXT_FEATURE_LIMIT)?.let { settings.putInt(PlfConfig.KEY_CONTEXT_FEATURE_LIMIT, it) }
        bool(PlfConfig.KEY_NECESSITY_GATE)?.let { settings.putBoolean(PlfConfig.KEY_NECESSITY_GATE, it) }
        bool(PlfConfig.KEY_ENABLED)?.let { settings.putBoolean(PlfConfig.KEY_ENABLED, it) }
        bool(PlfConfig.KEY_SURFACE_PRIVATE)?.let { settings.putBoolean(PlfConfig.KEY_SURFACE_PRIVATE, it) }
        bool(PlfConfig.KEY_SURFACE_GROUP)?.let { settings.putBoolean(PlfConfig.KEY_SURFACE_GROUP, it) }
        bool(PlfConfig.KEY_SURFACE_MOMENT)?.let { settings.putBoolean(PlfConfig.KEY_SURFACE_MOMENT, it) }
        bool(PlfConfig.KEY_SURFACE_PROACTIVE)?.let { settings.putBoolean(PlfConfig.KEY_SURFACE_PROACTIVE, it) }
        return true
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun personaInput(operatorId: String): PlfPersonaInference.Input? =
        database.operatorsQueries.getOperator(operatorId).executeAsOneOrNull()?.let { op ->
            PlfPersonaInference.Input(
                name = op.name,
                title = op.title,
                description = op.description,
                privatePrompt = op.privatePrompt,
                groupPrompt = op.groupPrompt,
                location = op.location,
            )
        }

    private fun coldStartJson(result: PlfColdStartResult): String = buildJsonObject {
        put("ok", result.ok)
        put("mode", result.mode)
        put("saved", result.saved)
        put("removed", result.removed)
        put("wrote", result.wrote)
        put("skipped", result.skipped)
        put("traits", buildJsonArray { result.traits.forEach { add(JsonPrimitive(it)) } })
        put("keys", buildJsonArray { result.keys.forEach { add(JsonPrimitive(it)) } })
        put("error", result.error)
    }.toString()

    private fun importResultsJson(results: List<com.rhodes.privatechat.shared.domain.plf.PlfImportResult>): String =
        buildJsonObject {
            put("totalInserted", results.sumOf { it.inserted })
            put("bundles", buildJsonArray {
                results.forEach { r ->
                    add(importResultObject(r.operatorId, r.inserted, r.skippedDuplicate, r.rejected, r.reasons))
                }
            })
        }.toString()

    private fun importResultObject(
        ownerId: String,
        inserted: Int,
        duplicates: Int,
        rejected: Int,
        reasons: List<String>,
    ): JsonObject = buildJsonObject {
        put("operatorId", ownerId)
        put("inserted", inserted)
        put("skippedDuplicate", duplicates)
        put("rejected", rejected)
        put("reasons", buildJsonArray { reasons.forEach { add(JsonPrimitive(it)) } })
    }

    private fun importResultJson(
        ownerId: String,
        inserted: Int,
        duplicates: Int,
        rejected: Int,
        reasons: List<String>,
    ): String = importResultObject(ownerId, inserted, duplicates, rejected, reasons).toString()
}
