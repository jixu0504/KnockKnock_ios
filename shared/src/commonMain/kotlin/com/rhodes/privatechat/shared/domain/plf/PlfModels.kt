package com.rhodes.privatechat.shared.domain.plf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * PLF（个人语言指纹）领域模型。
 *
 * 口径（设计文档 v1 §0 + 任务书 §9）：
 * - 学习对象 = 角色（operator），`ownerId` 恒为 `operatorId`；
 * - 玩家（绳匠）私聊发言只作为上下文事实，**不进角色画像**；
 * - 全部特征由本机规则/统计产生，不调用任何模型（任务书 §2：样本分析不得依赖模型）。
 */

/** 七维特征维度（任务书 §3）。 */
enum class PlfCategory(val key: String) {
    LEXICAL("lexical"),
    SYNTACTIC("syntactic"),
    ORTHOGRAPHIC("orthographic"),
    PRAGMATIC("pragmatic"),
    EMOTIONAL("emotional"),
    DISCOURSE("discourse"),
    NEGATIVE("negative");

    companion object {
        fun fromKey(key: String): PlfCategory =
            entries.firstOrNull { it.key == key } ?: LEXICAL
    }
}

/**
 * 学习状态（任务书 §5 阈值 + 设计文档 §2.3）。
 * observed = 1~observeMin 次；trend = 达到 trendMin；stable = 达到 stableMin 且多个独立样本；
 * rejected = 人工否定（不参与检索，重建也不复活）。
 */
enum class PlfStatus(val key: String) {
    OBSERVED("observed"),
    TREND("trend"),
    STABLE("stable"),
    REJECTED("rejected");

    companion object {
        fun fromKey(key: String): PlfStatus = entries.firstOrNull { it.key == key } ?: OBSERVED
    }
}

/** 结论来源：直接观察 / 规则推断 / 用户明确要求（优先级最高）。 */
enum class PlfOrigin(val key: String) {
    OBSERVED("observed"),
    INFERRED("inferred"),
    EXPLICIT_USER("explicit_user");

    companion object {
        fun fromKey(key: String): PlfOrigin = entries.firstOrNull { it.key == key } ?: OBSERVED
    }
}

/**
 * 样本来源。`AI_UNCONFIRMED` 只是用于「拒绝入库」的显式标记，永远不会落库。
 * `BUILTIN` = 内置官方素材（2026-12-05 产品决策），confirmed 恒为 true。
 */
enum class PlfProvenance(val key: String) {
    USER_IMPORT("user_import"),
    USER_CONFIRMED("user_confirmed"),
    PERSONA_MATERIAL("persona_material"),
    BUILTIN("builtin"),
    AI_UNCONFIRMED("ai_unconfirmed");

    companion object {
        fun fromKey(key: String): PlfProvenance? = entries.firstOrNull { it.key == key }
        /** 可入库的来源（AI 未确认输出不在内）。 */
        val ingestible: Set<PlfProvenance> = setOf(USER_IMPORT, USER_CONFIRMED, PERSONA_MATERIAL, BUILTIN)
    }
}

/** 生成表面（设计文档 §Phase 5 的 4 个注入点）。 */
enum class PlfSurface(val key: String) {
    PRIVATE("private"),
    GROUP("group"),
    MOMENT("moment"),
    PROACTIVE("proactive");

    companion object {
        fun fromKey(key: String): PlfSurface = entries.firstOrNull { it.key == key } ?: PRIVATE
    }
}

/** 情境标签（任务书 §6：可重叠）。 */
object PlfContexts12 {
    // 说明：任务书 6 章给了 10 个情境名；这里只做常量收敛，分类逻辑在 PlfContextLexicon。
    const val DAILY_LIFE = "daily_life"
    const val FOOD = "food"
    const val EXERCISE = "exercise"
    const val HOBBY = "hobby"
    const val SOCIAL = "social"
    const val COMPLAINT = "complaint"
    const val EMOTIONAL = "emotional"
    const val ACHIEVEMENT = "achievement"
    const val OBSERVATION = "observation"
    const val STORYTELLING = "storytelling"

    val all: List<String> = listOf(
        DAILY_LIFE, FOOD, EXERCISE, HOBBY, SOCIAL,
        COMPLAINT, EMOTIONAL, ACHIEVEMENT, OBSERVATION, STORYTELLING,
    )
}

/**
 * 特征的数值载体。写库时序列化成 JSON（valueJson），设置页/测试可读回。
 * - [value]：主数值（比值 / 均值 / 频率，语义由 featureKey 决定）
 * - [count]：出现次数
 * - [samples]：覆盖的样本数
 * - [extra]：定性附加信息（句中位置、情绪触发词、开头类型等）
 */
data class PlfFeatureValue(
    val value: Double,
    val count: Int = 0,
    val samples: Int = 0,
    val extra: Map<String, String> = emptyMap(),
) {
    fun toJson(): String = buildJsonObject {
        put("value", round4(value))
        put("count", count)
        put("samples", samples)
        if (extra.isNotEmpty()) {
            putJsonObject("extra") {
                extra.forEach { (k, v) -> put(k, v) }
            }
        }
    }.toString()

    companion object {
        val EMPTY_VALUE = PlfFeatureValue(0.0)

        fun round4(v: Double): Double {
            if (v.isNaN() || v.isInfinite()) return 0.0
            val scaled = v * 10_000.0
            return kotlin.math.round(scaled) / 10_000.0
        }

        private val json = Json { ignoreUnknownKeys = true }

        /** 宽容解析：坏 JSON 一律回落成 [EMPTY]，不抛异常（画像不能因一行坏数据整页崩）。 */
        fun parse(raw: String): PlfFeatureValue {
            val obj = try {
                json.parseToJsonElement(raw) as? JsonObject
            } catch (_: Throwable) {
                null
            } ?: return EMPTY_VALUE
            fun d(key: String): Double = (obj[key] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
            fun i(key: String): Int = (obj[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            val extra = (obj["extra"] as? JsonObject)
                ?.mapValues { (_, v) -> (v as? JsonPrimitive)?.content ?: "" }
                ?: emptyMap()
            return PlfFeatureValue(d("value"), i("count"), i("samples"), extra)
        }
    }
}

/** 读模型：一条原始样本。 */
data class PlfSample(
    val id: Long,
    val ownerId: String,
    val text: String,
    val contexts: Set<String> = emptySet(),
    val provenance: String = PlfProvenance.USER_IMPORT.key,
    val confirmed: Boolean = true,
    val createdAt: Long = 0,
    val deleted: Boolean = false,
) {
    /** 场景标签（写在 contextTags 的 scene:*；task-37 零 schema 变更）。 */
    val scene: String get() = PlfScene.sceneOf(contexts)
}

/** 读模型：一条画像特征（含证据条数，供设置页概览）。 */
data class PlfFeatureRecord(
    val id: Long,
    val ownerId: String,
    val featureKey: String,
    val category: PlfCategory,
    val name: String,
    val value: PlfFeatureValue,
    val occurrenceCount: Int,
    val sampleCount: Int,
    val contexts: Set<String>,
    val origin: PlfOrigin,
    val confidence: Double,
    val status: PlfStatus,
    val firstSeenAt: Long,
    val lastObservedAt: Long,
    val updatedAt: Long,
)

/** 写模型：提取器产出、准备落库的一条特征。 */
data class PlfFeatureDraft(
    val featureKey: String,
    val category: PlfCategory,
    val name: String,
    val value: PlfFeatureValue,
    val occurrenceCount: Int,
    val sampleCount: Int,
    val contexts: Set<String>,
    val origin: PlfOrigin,
    val evidence: List<PlfEvidenceHit>,
    val firstSeenAt: Long,
    val lastObservedAt: Long,
)

/** 一条证据命中：样本 id + 原文片段（≤40 字）+ 情境。 */
data class PlfEvidenceHit(
    val sampleId: Long,
    val excerpt: String,
    val contextTag: String,
)

/** 证据写模型（按 featureKey 归属，落库时解析成 featureId）。 */
data class PlfEvidenceWrite(
    val ownerId: String,
    val featureKey: String,
    val sampleId: Long,
    val excerpt: String,
    val contextTag: String,
    val observedAt: Long,
)

/** 证据读模型（join 出 featureKey，供设置页「展开看证据」与单测追溯）。 */
data class PlfEvidenceRecord(
    val id: Long,
    val featureId: Long,
    val featureKey: String,
    val sampleId: Long,
    val excerpt: String,
    val contextTag: String,
    val observedAt: Long,
)

/** 反馈写模型（Phase 6 用；本阶段只落库）。 */
data class PlfFeedbackWrite(
    val ownerId: String,
    val featureKey: String,
    val kind: String,
    val surface: String,
    val beforeText: String,
    val afterText: String,
    val payload: String,
    val createdAt: Long,
)

/** 反馈读模型。 */
data class PlfFeedbackRecord(
    val id: Long,
    val ownerId: String,
    val featureKey: String,
    val kind: String,
    val surface: String,
    val beforeText: String,
    val afterText: String,
    val payload: String,
    val createdAt: Long,
)

/**
 * 检索产物：一段可直接拼进 system prompt 的紧凑文本（≤约 200 token，设计文档 §3.3）。
 *
 * 结构固定为：负向约束（全量、强制）→ 情境特征（≤contextFeatureLimit）→ 全局稳定标志（≤maxSignature）。
 * [enabled] = false 表示总开关/场景开关关闭（或没有任何可用画像），调用方**不应**把空块拼进去。
 */
data class PlfPromptBlock(
    val text: String,
    val enabled: Boolean,
    val contexts: Set<String> = emptySet(),
    val negativeKeys: List<String> = emptyList(),
    val contextFeatureKeys: List<String> = emptyList(),
    val signatureKeys: List<String> = emptyList(),
    val necessityGateOpen: Boolean = true,
) {
    val isEmpty: Boolean get() = !enabled || text.isBlank()

    companion object {
        val DISABLED = PlfPromptBlock(text = "", enabled = false)
    }
}

/** 检索请求（把参数收成一个对象，B/C 侧接线更稳）。 */
data class PlfRetrieveRequest(
    val operatorId: String,
    val contexts: Set<String>,
    /**
     * 当前场景：`daily|social|combat|story|emotional|unknown`（默认 daily）。
     * 日常类场景排除只看得到 story/unknown 样本的特征；剧情/战斗场景才放开
     * （见 [PlfScene.allowedFor]）。
     */
    val scene: String = PlfScene.DAILY,
    val surface: PlfSurface = PlfSurface.PRIVATE,
    val maxSignature: Int? = null,
    val motive: String = "",
    val factsPresent: Boolean = true,
    val nowMs: Long = 0L,
)

/** 重建结果（设置页显示「样本 12 条 → 特征 78 条 / 稳定 6 条」）。 */
data class PlfRebuildResult(
    val ownerId: String,
    val sampleCount: Int,
    val featureCount: Int,
    val stableCount: Int,
    val evidenceCount: Int,
    val contextCounts: Map<String, Int> = emptyMap(),
)

/** 样本导入结果（设置页反馈「新增 5 条 / 重复 2 条 / 拒绝 1 条」）。 */
data class PlfImportResult(
    val operatorId: String,
    val inserted: Int,
    val insertedSampleIds: List<Long> = emptyList(),
    val skippedDuplicate: Int = 0,
    val rejected: Int = 0,
    val reasons: List<String> = emptyList(),
    val rebuild: PlfRebuildResult? = null,
) {
    val changed: Boolean get() = inserted > 0
}