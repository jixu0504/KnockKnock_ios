@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.devinbox.DevInboxCodec
import com.rhodes.privatechat.shared.domain.devinbox.DevInboxCodec.ApplyOutcome
import com.rhodes.privatechat.shared.domain.plf.PlfConfig
import com.rhodes.privatechat.shared.domain.plf.PlfProfileService
import com.rhodes.privatechat.shared.domain.plf.PlfProvenance
import com.rhodes.privatechat.shared.domain.plf.PlfSqlStore
import com.rhodes.privatechat.shared.domain.plf.SettingsRepositoryPlfSource
import com.rhodes.privatechat.shared.files.FileIo
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.runBlocking
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlin.time.Clock
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSLog
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask

/**
 * KnockDev（macOS 辅助 App）文件收件箱桥 —— iOS 侧唯一入口。
 *
 * 契约：[docs/knockdev-mac-桥接契约-v1.md]
 *
 * 目录（App 沙盒 Documents）：
 * ```
 * Documents/KnockDev/inbox/   ← Mac 用 devicectl copy to 推入（operators.json / plf_samples.json / plf_negatives.json）
 * Documents/KnockDev/out/     ← iOS 回写（dev_apply_result.json / plf_export.json / operators_export.json）
 * ```
 *
 * 触发（仅 DEBUG 构建，见 `ios/KnockKnock/KnockKnockApp.swift` 的 `DevInboxLaunchHook`）：
 * - `--dev-apply` → [applyInbox]（读 inbox → 应用 → 写 out/dev_apply_result.json，返回同一份 JSON）
 * - `--dev-export-plf` → [exportPlfJson]（全部角色 summary + features → out/plf_export.json）
 * - `--dev-export-operators` → [exportOperatorsJson]（DB 全量角色 → out/operators_export.json）
 *
 * 线程：**全部同步**（内部 `runBlocking` 等待 DB 协程）。Swift 必须在后台队列调用，
 * 结果回主线程只做日志/UI；不要在主线程直接调（会卡启动首帧）。
 *
 * 失败语义（契约 §7）：单个文件解析/读取失败只记进 `errors` 并继续处理其它文件；
 * 未知 operatorId 只记 `skipped`（不算错误）；坏文件绝不抛异常到 Swift。
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "DevInboxBridge")
class DevInboxBridge internal constructor(
    private val database: RhodesDatabase,
    private val settings: SettingsRepository,
    private val chatRepo: ChatRepository,
    private val plfBridge: PlfBridge,
    private val documentsDirectory: String = defaultDocumentsDirectory(),
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val inboxDirectory: String = "$documentsDirectory/${DevInboxCodec.INBOX_DIR}"
    private val outDirectory: String = "$documentsDirectory/${DevInboxCodec.OUT_DIR}"

    /** PLF 门面：每次新建（与 [PlfBridge] 同口径；本类只在后台队列、低频调用）。 */
    private fun plfService(): PlfProfileService =
        PlfProfileService(PlfSqlStore(database), PlfConfig.from(SettingsRepositoryPlfSource(settings)))

    // ------------------------------------------------------------------
    // --dev-apply
    // ------------------------------------------------------------------

    /**
     * 读 inbox 目录下的三个 json → 应用 → 写 `out/dev_apply_result.json`，返回同一份结果 JSON。
     *
     * 顺序：operators → plf_samples → plf_negatives（互不依赖；任一失败不影响后续）。
     */
    fun applyInbox(): String = runBlocking { applyInboxInternal() }

    private suspend fun applyInboxInternal(): String {
        val appliedAt = clock()
        ensureDirectory(inboxDirectory)
        ensureDirectory(outDirectory)

        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val skippedOperatorIds = mutableListOf<String>()
        val skippedNegativeIds = mutableListOf<String>()
        var operatorsUpdated = 0
        var plfInserted = 0
        var plfBundles = 0
        var plfSkippedDuplicate = 0
        var plfRejected = 0
        var plfReplace = false
        var negativesAdded = 0

        // DB 全量 id：既用于「未知 id 跳过」，也用于避免给不存在的角色写 PLF 样本。
        val knownOperatorIds: Set<String> = runCatching {
            chatRepo.getAllOperatorsSync().map { it.id }.toSet()
        }.getOrElse {
            errors += "读取角色列表失败（${it.message ?: "未知错误"}）"
            emptySet()
        }

        // 1) operators.json
        readInboxText(DevInboxCodec.FILE_OPERATORS, errors, warnings)?.let { raw ->
            val parsed = DevInboxCodec.parseOperators(raw)
            if (!parsed.parseOk) {
                errors += "${DevInboxCodec.FILE_OPERATORS}: ${parsed.error}"
            } else {
                if (parsed.ignoredEntries > 0) {
                    warnings += "${DevInboxCodec.FILE_OPERATORS}: 忽略 ${parsed.ignoredEntries} 条无效条目（缺 id 或无字段）"
                }
                if (parsed.duplicateIds.isNotEmpty()) {
                    warnings += "${DevInboxCodec.FILE_OPERATORS}: id 重复 ${parsed.duplicateIds.size} 个（后者生效）"
                }
                val resolved = DevInboxCodec.resolvePatches(parsed.patches, knownOperatorIds)
                skippedOperatorIds += resolved.skipped
                resolved.applied.forEach { patch ->
                    val base = runCatching { chatRepo.getOperator(patch.id) }.getOrNull()
                    if (base == null) {
                        skippedOperatorIds += patch.id
                        return@forEach
                    }
                    runCatching { chatRepo.updateOperator(patch.applyTo(base)) }
                        .onSuccess { operatorsUpdated++ }
                        .onFailure {
                            errors += "${DevInboxCodec.FILE_OPERATORS}: 更新 ${patch.id} 失败（${it.message ?: "未知错误"}）"
                        }
                }
            }
        }

        // 2) plf_samples.json（原样透传 importBuiltinFromJson；replace=true 先删该角色内置样本）
        readInboxText(DevInboxCodec.FILE_PLF_SAMPLES, errors, warnings)?.let { raw ->
            val parsed = DevInboxCodec.parsePlfSamples(raw)
            if (!parsed.parseOk) {
                errors += "${DevInboxCodec.FILE_PLF_SAMPLES}: ${parsed.error}"
            } else {
                plfReplace = parsed.replace
                val targets = parsed.operatorIds.filter { it in knownOperatorIds }
                val unknown = parsed.operatorIds.filter { it !in knownOperatorIds }
                if (unknown.isNotEmpty()) {
                    warnings += "${DevInboxCodec.FILE_PLF_SAMPLES}: 跳过未知角色 ${unknown.joinToString(",")}"
                }
                if (targets.isEmpty()) {
                    warnings += "${DevInboxCodec.FILE_PLF_SAMPLES}: 没有可导入的角色（bundles=${parsed.bundleCount}），已跳过"
                } else if (parsed.bundleCount == 0) {
                    warnings += "${DevInboxCodec.FILE_PLF_SAMPLES}: 没有可导入的 bundles，已跳过"
                } else {
                    runCatching {
                        val service = plfService()
                        if (parsed.replace) {
                            targets.forEach { operatorId ->
                                service.store.samples(operatorId)
                                    .filter { it.provenance == PlfProvenance.BUILTIN.key }
                                    .forEach { sample -> service.store.softDeleteSample(operatorId, sample.id) }
                                // 删完立刻重建：保证 replace 后旧内置样本派生的特征不残留
                                service.rebuild(operatorId, appliedAt)
                            }
                        }
                        val results = service.importBuiltinFromJson(
                            raw,
                            nowMs = appliedAt,
                            owners = targets.toSet(),
                        )
                        plfInserted = results.sumOf { it.inserted }
                        plfBundles = results.size
                        plfSkippedDuplicate = results.sumOf { it.skippedDuplicate }
                        plfRejected = results.sumOf { it.rejected }
                    }.onFailure {
                        errors += "${DevInboxCodec.FILE_PLF_SAMPLES}: 导入失败（${it.message ?: "未知错误"}）"
                    }
                }
            }
        }

        // 3) plf_negatives.json（经 addExplicitNegative；同角色多条合并后再写，只 rebuild 一次/角色）
        readInboxText(DevInboxCodec.FILE_PLF_NEGATIVES, errors, warnings)?.let { raw ->
            val parsed = DevInboxCodec.parseNegatives(raw)
            if (!parsed.parseOk) {
                errors += "${DevInboxCodec.FILE_PLF_NEGATIVES}: ${parsed.error}"
            } else {
                if (parsed.ignoredEntries > 0) {
                    warnings += "${DevInboxCodec.FILE_PLF_NEGATIVES}: 忽略 ${parsed.ignoredEntries} 条无效条目"
                }
                val merged = DevInboxCodec.mergeNegatives(parsed.items)
                val resolved = DevInboxCodec.resolveNegatives(merged, knownOperatorIds)
                skippedNegativeIds += resolved.skipped
                if (resolved.applied.isNotEmpty()) {
                    val service = plfService()
                    resolved.applied.forEach { item ->
                        runCatching { service.addExplicitNegative(item.operatorId, item.phrases, appliedAt) }
                            .onSuccess { keys -> negativesAdded += keys.size }
                            .onFailure {
                                errors += "${DevInboxCodec.FILE_PLF_NEGATIVES}: ${item.operatorId} 写入失败（${it.message ?: "未知错误"}）"
                            }
                    }
                }
            }
        }

        val outcome = ApplyOutcome(
            appliedAt = appliedAt,
            operatorsUpdated = operatorsUpdated,
            operatorsSkipped = skippedOperatorIds.distinct(),
            plfInserted = plfInserted,
            plfBundles = plfBundles,
            plfSkippedDuplicate = plfSkippedDuplicate,
            plfRejected = plfRejected,
            plfReplace = plfReplace,
            negativesAdded = negativesAdded,
            negativesSkipped = skippedNegativeIds.distinct(),
            errors = errors.toList(),
            warnings = warnings.toList(),
        )

        val resultPath = "$outDirectory/${DevInboxCodec.OUT_APPLY_RESULT}"
        var payload = DevInboxCodec.applyResultJson(outcome)
        if (!writeText(resultPath, payload)) {
            errors += "写结果文件失败：$resultPath"
            payload = DevInboxCodec.applyResultJson(outcome.copy(errors = errors.toList()))
        }
        NSLog(
            "%@",
            "[KnockDev] applyInbox ok=${errors.isEmpty()} updated=$operatorsUpdated " +
                "plfInserted=$plfInserted bundles=$plfBundles negatives=$negativesAdded errors=${errors.size} path=$resultPath",
        )
        return payload
    }

    // ------------------------------------------------------------------
    // --dev-export-plf / --dev-export-operators
    // ------------------------------------------------------------------

    /** 所有角色 summaryJson + featuresJson → `out/plf_export.json`；返回状态 JSON（ok/path/operators/bytes）。 */
    fun exportPlfJson(): String = runBlocking { exportPlfInternal() }

    private suspend fun exportPlfInternal(): String {
        val exportedAt = clock()
        ensureDirectory(outDirectory)
        val path = "$outDirectory/${DevInboxCodec.OUT_PLF_EXPORT}"
        val operators = runCatching { chatRepo.getAllOperatorsSync() }.getOrElse {
            return DevInboxCodec.exportStatusJson(
                ok = false,
                path = path,
                operators = 0,
                bytes = 0L,
                error = "读取角色列表失败：${it.message ?: "未知错误"}",
            )
        }.sortedBy { it.id }
        val entries = operators.map { op ->
            DevInboxCodec.OperatorPlfExport(
                operatorId = op.id,
                name = op.name,
                summaryJson = runCatching { plfBridge.summaryJson(op.id) }.getOrDefault("{}"),
                featuresJson = runCatching { plfBridge.featuresJson(op.id, "", "") }.getOrDefault("[]"),
            )
        }
        val payload = DevInboxCodec.buildPlfExport(entries, exportedAt)
        val ok = writeText(path, payload)
        val bytes = payload.encodeToByteArray().size.toLong()
        NSLog("%@", "[KnockDev] exportPlf ok=$ok operators=${operators.size} bytes=$bytes path=$path")
        return DevInboxCodec.exportStatusJson(
            ok = ok,
            path = path,
            operators = operators.size,
            bytes = bytes,
            error = if (ok) null else "写文件失败：$path",
        )
    }

    /** DB 全量角色 → `out/operators_export.json`（Mac 拉取编辑后可原样推回）；返回状态 JSON。 */
    fun exportOperatorsJson(): String = runBlocking { exportOperatorsInternal() }

    private suspend fun exportOperatorsInternal(): String {
        val exportedAt = clock()
        ensureDirectory(outDirectory)
        val path = "$outDirectory/${DevInboxCodec.OUT_OPERATORS_EXPORT}"
        val operators = runCatching { chatRepo.getAllOperatorsSync() }.getOrElse {
            return DevInboxCodec.exportStatusJson(
                ok = false,
                path = path,
                operators = 0,
                bytes = 0L,
                error = "读取角色列表失败：${it.message ?: "未知错误"}",
            )
        }.sortedBy { it.id }
        val payload = DevInboxCodec.buildOperatorsExport(operators, exportedAt)
        val ok = writeText(path, payload)
        val bytes = payload.encodeToByteArray().size.toLong()
        NSLog("%@", "[KnockDev] exportOperators ok=$ok operators=${operators.size} bytes=$bytes path=$path")
        return DevInboxCodec.exportStatusJson(
            ok = ok,
            path = path,
            operators = operators.size,
            bytes = bytes,
            error = if (ok) null else "写文件失败：$path",
        )
    }

    // ------------------------------------------------------------------
    // 文件读写（FileIo + Foundation 目录）
    // ------------------------------------------------------------------

    /**
     * 读收件箱单个文件。返回 null = 文件不存在 / 读失败 / 超过 8MB（后两者已记 errors）。
     * 空文件只记 warning（不算失败）。
     */
    private fun readInboxText(
        name: String,
        errors: MutableList<String>,
        warnings: MutableList<String>,
    ): String? {
        val path = "$inboxDirectory/$name"
        if (!FileIo.exists(path)) return null
        val bytes = runCatching { FileIo.readBytes(path) }.getOrNull()
        if (bytes == null) {
            errors += "$name: 读取失败（可能无权访问或文件被占用）"
            return null
        }
        if (bytes.size.toLong() > DevInboxCodec.MAX_FILE_BYTES) {
            errors += "$name: 文件 ${bytes.size} 字节，超过 8MB 上限，已跳过"
            return null
        }
        val text = bytes.decodeToString().removePrefix("\uFEFF")
        if (text.isBlank()) {
            warnings += "$name: 空文件，已跳过"
            return null
        }
        return text
    }

    private fun writeText(path: String, text: String): Boolean =
        runCatching { FileIo.writeBytes(path, text.encodeToByteArray()) }.getOrDefault(false)

    private fun ensureDirectory(path: String) {
        val fm = NSFileManager.defaultManager
        if (fm.fileExistsAtPath(path)) return
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            fm.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = null, error = error.ptr)
        }
    }

}

/**
 * Documents 目录（NSSearchPath 优先；真机/模拟器一致，退化到 NSHomeDirectory/Documents）。
 * 放顶层而非 companion：构造器默认参数不允许引用实例/伴生成员。
 */
private fun defaultDocumentsDirectory(): String =
    (NSSearchPathForDirectoriesInDomains(
        NSDocumentDirectory, NSUserDomainMask, true
    ).firstOrNull() as? String) ?: (NSHomeDirectory() + "/Documents")
