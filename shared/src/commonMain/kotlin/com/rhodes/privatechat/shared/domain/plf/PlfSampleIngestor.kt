package com.rhodes.privatechat.shared.domain.plf

/**
 * 样本入库（任务书 §2 Sample Ingestion + §5 + §9）。
 *
 * 红线（产品决策 2026-12-05）：
 * - 学习对象是角色（operator）：`ownerId` 恒为 operatorId，玩家发言永远不进这里；
 * - 样本来源只有两种：设置页粘贴导入 / 内置预置样本（[PlfBuiltinSamples]）；
 * - **AI 未确认输出禁止入库**：接口强制 `confirmed` 参数，`provenance=ai_unconfirmed` 一律拒绝；
 * - 原始文本原样保存：标点 / emoji / 换行不规范化（只去掉整行首尾空白与空行）；
 * - 去重：同一 owner 下完全相同的文本只留一行（批内 + 库内都查）。
 */
class PlfSampleIngestor(
    private val store: PlfStore,
    private val contextLexicon: PlfContextLexicon = PlfContextLexicon.DEFAULT,
    private val rebuilder: PlfRebuilder? = null,
) {

    /**
     * 导入一批单行文本。
     *
     * @param confirmed 必填：false = 未确认（AI 输出/来路不明）→ 整批拒绝，一行都不落库
     * @param provenance [PlfProvenance] 的 key；未知值或 ai_unconfirmed 一律拒绝
     * @param rebuild 入库后是否立即重建画像（有 [rebuilder] 时才生效）
     * @param scene 场景分档：null = 逐行自动判定（[PlfScene.classify]）；
     *   `""` / `"unknown"` = 显式保守（检索时按 story 处理，不用于日常生成）；
     *   其它 = `daily|social|combat|story|emotional`
     */
    fun importTexts(
        ownerId: String,
        texts: List<String>,
        provenance: String,
        confirmed: Boolean,
        nowMs: Long,
        rebuild: Boolean = true,
        scene: String? = null,
    ): PlfImportResult {
        if (ownerId.isBlank()) {
            return PlfImportResult(operatorId = ownerId, inserted = 0, rejected = texts.size, reasons = listOf("ownerId 为空"))
        }
        val gate = checkProvenance(provenance, confirmed)
        if (gate != null) {
            return PlfImportResult(operatorId = ownerId, inserted = 0, rejected = texts.size, reasons = listOf(gate))
        }

        val insertedIds = mutableListOf<Long>()
        var duplicates = 0
        var rejected = 0
        val reasons = mutableListOf<String>()
        val seenInBatch = mutableSetOf<String>()

        store.transaction {
            texts.forEach { raw ->
                val text = raw.trim()
                if (text.isEmpty()) {
                    rejected++
                    reasons += "空行已跳过"
                    return@forEach
                }
                if (!seenInBatch.add(text)) {
                    duplicates++
                    return@forEach
                }
                if (store.findSampleByText(ownerId, text) != null) {
                    duplicates++
                    return@forEach
                }
                // 场景标签：调用方给了就用（""/unknown 保持保守），没给就按文本自动判定。
                val resolvedScene = if (scene == null) PlfScene.classify(text) else PlfScene.normalize(scene)
                val contexts = contextLexicon.classify(text) + PlfScene.tag(resolvedScene)
                val id = store.insertSample(
                    ownerId = ownerId,
                    text = text,
                    contexts = contexts,
                    provenance = provenance,
                    confirmed = true,
                    createdAt = nowMs,
                )
                insertedIds += id
            }
        }

        val rebuildResult = if (rebuild && insertedIds.isNotEmpty()) rebuilder?.rebuild(ownerId, nowMs) else null
        return PlfImportResult(
            operatorId = ownerId,
            inserted = insertedIds.size,
            insertedSampleIds = insertedIds,
            skippedDuplicate = duplicates,
            rejected = rejected,
            reasons = reasons,
            rebuild = rebuildResult,
        )
    }

    /** 设置页「粘贴导入（一行一条）」/ Bridge 单条导入。 */
    fun importPastedText(
        ownerId: String,
        block: String,
        provenance: String = PlfProvenance.USER_IMPORT.key,
        confirmed: Boolean,
        nowMs: Long,
        rebuild: Boolean = true,
        scene: String? = null,
    ): PlfImportResult {
        val lines = block.replace("\r\n", "\n").replace('\r', '\n')
            .split('\n')
            .map { it.trim() }
        return importTexts(ownerId, lines, provenance, confirmed, nowMs, rebuild, scene)
    }

    /**
     * 导入内置预置样本（[PlfBuiltinSamples]）。
     * provenance = builtin、confirmed = true；每个角色只重建一次画像。
     *
     * @param owners 只导入这些 operatorId（null = 文件里全部）
     */
    fun importBuiltin(
        loader: PlfResourceLoader?,
        nowMs: Long,
        owners: Set<String>? = null,
        rebuild: Boolean = true,
    ): List<PlfImportResult> =
        importBuiltinBundles(PlfBuiltinSamples.load(loader), nowMs, owners, rebuild)

    fun importBuiltinBundles(
        bundles: List<PlfBuiltinBundle>,
        nowMs: Long,
        owners: Set<String>? = null,
        rebuild: Boolean = true,
    ): List<PlfImportResult> {
        val selected = bundles.filter { owners == null || it.operatorId in owners }
        return selected.map { bundle ->
            importTexts(
                ownerId = bundle.operatorId,
                texts = bundle.texts,
                provenance = PlfProvenance.BUILTIN.key,
                confirmed = true,
                nowMs = nowMs,
                rebuild = false,
                scene = bundle.scene,
            )
        }.map { result ->
            if (rebuild && result.inserted > 0) {
                result.copy(rebuild = rebuilder?.rebuild(result.operatorId, nowMs))
            } else {
                result
            }
        }
    }

    /**
     * 直接从 JSON 字符串导入（爬取规格 v1，`docs/plf-角色语料爬取规格-v1.md`）。
     * lead 预处理后的文件可以直接灌入设备，不依赖 App bundle 资源。
     * scene 缺省 → 逐行自动判定（[PlfScene.classify]）。
     */
    fun importBuiltinJson(
        jsonText: String,
        nowMs: Long,
        owners: Set<String>? = null,
        rebuild: Boolean = true,
    ): List<PlfImportResult> = importBuiltinBundles(PlfBuiltinSamples.parse(jsonText), nowMs, owners, rebuild)

    /** 样本删除（软删除）→ 立即重建画像（不删样本行，保留审计）。 */
    fun deleteSample(
        ownerId: String,
        sampleId: Long,
        nowMs: Long,
        rebuild: Boolean = true,
    ): PlfRebuildResult? {
        store.softDeleteSample(ownerId, sampleId)
        return if (rebuild) rebuilder?.rebuild(ownerId, nowMs) else null
    }

    fun sampleCount(ownerId: String): Int = store.samples(ownerId).size

    private fun checkProvenance(provenance: String, confirmed: Boolean): String? {
        if (!confirmed) return "AI 未确认输出禁止入库（confirmed=false）"
        val parsed = PlfProvenance.fromKey(provenance)
            ?: return "未知样本来源「$provenance」"
        if (parsed == PlfProvenance.AI_UNCONFIRMED) return "AI 未确认输出禁止入库（provenance=ai_unconfirmed）"
        if (parsed !in PlfProvenance.ingestible) return "样本来源「$provenance」不允许入库"
        return null
    }
}