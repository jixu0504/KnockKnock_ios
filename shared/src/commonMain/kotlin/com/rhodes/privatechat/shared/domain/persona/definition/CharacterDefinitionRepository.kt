package com.rhodes.privatechat.shared.domain.persona.definition

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.prompt.engine.PromptAssemblyReport
import kotlin.coroutines.cancellation.CancellationException

/**
 * M2-A · character_definitions 仓库（SQLDelight）。
 *
 * 职责：
 * - 读取 active / 指定版本 / 全部版本；校验 definition（[validate]）；创建新版本；切换 active。
 *
 * M2-A-Review-02 修订：
 * 1) **来源 Hash 自动生成**（P2-1）：`createVersion` 在同一事务内读取 operators 的原始
 *    `privatePrompt` / `groupPrompt`，分别用 FNV-1a 64（[PromptAssemblyReport.fnv1a64Hex]，UTF-8 原始字节，
 *    不 trim / 不规范化）计算 `private_prompt_hash` / `group_prompt_hash`；两个 hash 独立计算、不共用。
 *    参数 `privatePromptHash` / `groupPromptHash` 现为**显式覆盖值**（`String?`，默认 null）：
 *    `null` 或空白 → 自动从 operators 原文计算（**不会因调用方未传而写入空字符串**）；非空 → 采用传入值
 *    （供导入/迁移等场景显式指定）。`characterExists` 检查与原始 Prompt 读取已移入创建事务（与插入原子）。
 * 2) **异常结果语义**（P2-2；M2-A-Final-Semantics 澄清）：只把可识别的冲突（SQL 条件写入/条件 UPDATE
 *    受影响行数不符，[DefinitionConflictException]）当作可重试冲突；不变量违背 [DefinitionInvariantException]、
 *    `Error`、`CancellationException` 原样抛出（不吞）；其余 Throwable **不重试、不伪装成
 *    VersionConflict/Conflict**，原样保留为 `CreateResult.DatabaseError(cause)` /
 *    `ActivateResult.DatabaseError(cause)` 返回。
 *    **`DatabaseError` 的真实语义（不严格等于「数据库故障」）**：它表示「**事务执行期间发生的、无法可靠归类为
 *    内部冲突的异常**」——来源可能是 SQLite 驱动（约束/BUSY/LOCKED/损坏/缺表等），**也可能是意外的运行时异常**
 *    （驱动无公共异常类型的限制下，commonMain 无法进一步区分）；原始异常对象始终通过 `cause` 保留，
 *    调用方如需诊断/重试请检查 `cause`。它不是「仅数据库故障」的断言，也不是对故障可恢复性的判断。
 *    **跨平台限制**：commonMain 无法可靠识别各平台 SQLDelight 驱动的异常子类型（iOS `co.touchlab.sqliter`
 *    与 Android `SQLiteConstraintException` 无公共类型），且不以异常 message 字符串包含判断来假装分类 →
 *    SQLite BUSY/LOCKED 与驱动层约束异常统一落入 DatabaseError(保留 cause)，由调用方决定是否整体重试；
 *    如需精准重试策略，后续在平台侧（appleMain/androidMain）加异常适配后再评估。
 *    版本分配本身改用**条件 INSERT**（`WHERE NOT EXISTS` 同版本）+ 行数检查，使「并发同版本」成为
 *    可识别的冲突（不依赖平台异常类型）；PK(character_id, version) 约束与部分唯一索引仍是 DB 层兜底。
 * 3) **双重 schema_version 一致性**（P3-1）：[getActive] 在 JSON 解析成功后，再校验数据库列 `schema_version`
 *    与 `profile_json` 内 `schema_version` 必须一致；不一致 → [ActiveDefinitionLookup.Invalid]
 *    （错误码 [DefinitionErrorCode.SCHEMA_VERSION_COLUMN_MISMATCH]，可诊断）→ Resolver 回退 Legacy 原文。
 *    不自动改写数据库记录。
 *
 * 注意：本阶段**不建** character_state / character_state_events / character_session_state / behavior_decisions。
 */
class CharacterDefinitionRepository(private val db: RhodesDatabase) {

    private val q get() = db.characterDefinitionsQueries

    private val mapper:
        (String, Long, Long, String, String, String, String, Long, Long, Long) -> CharacterDefinitionRecord =
        { characterId, version, schemaVersion, profileJson, source, privateHash, groupHash, isActive, createdAt, updatedAt ->
            CharacterDefinitionRecord(
                characterId = characterId,
                version = version,
                schemaVersion = schemaVersion,
                profileJson = profileJson,
                source = source,
                privatePromptHash = privateHash,
                groupPromptHash = groupHash,
                isActive = isActive == 1L,
                createdAt = createdAt,
                updatedAt = updatedAt,
            )
        }

    // ---------- 读 ----------

    /** 当前 active 行（不校验 JSON）。 */
    fun getActiveRecord(characterId: String): CharacterDefinitionRecord? =
        q.getActiveForCharacter(characterId, mapper).executeAsOneOrNull()

    /**
     * 当前 active 定义（带校验）：Valid / Invalid（JSON 无效、schema 不支持、或列与 JSON 的 schema_version
     * 不一致 → 调用方须回退原文）/ None。
     * 数据库异常**不吞**（按现有错误处理规范向上抛；不得伪造默认人格掩盖 DB 故障）。
     */
    fun getActive(characterId: String): ActiveDefinitionLookup {
        val record = getActiveRecord(characterId) ?: return ActiveDefinitionLookup.None
        return when (val v = CharacterDefinitionCodec.parse(record.profileJson)) {
            is DefinitionValidation.Valid -> {
                val jsonSchemaVersion = v.profile.schemaVersion.toLong()
                if (record.schemaVersion != jsonSchemaVersion) {
                    // P3-1：双重 schema_version 必须一致；不一致不得当有效定义（不改写 DB 记录）
                    ActiveDefinitionLookup.Invalid(
                        record,
                        DefinitionValidation.Invalid(
                            DefinitionErrorCode.SCHEMA_VERSION_COLUMN_MISMATCH,
                            "schema_version 列=${record.schemaVersion} 与 profile_json 内=${jsonSchemaVersion} 不一致",
                        ),
                    )
                } else {
                    ActiveDefinitionLookup.Valid(record, v.profile)
                }
            }
            is DefinitionValidation.Invalid -> ActiveDefinitionLookup.Invalid(record, v)
        }
    }

    fun getVersion(characterId: String, version: Long): CharacterDefinitionRecord? =
        q.getDefinitionVersion(characterId, version, mapper).executeAsOneOrNull()

    fun listVersions(characterId: String): List<CharacterDefinitionRecord> =
        q.getVersionsForCharacter(characterId, mapper).executeAsList()

    fun currentActiveVersion(characterId: String): Long? = getActiveRecord(characterId)?.version

    /** 是否存在「有效」active Definition（无效/未知 schema/列不一致 视为无 → false）。 */
    fun hasValidActiveDefinition(characterId: String): Boolean = getActive(characterId) is ActiveDefinitionLookup.Valid

    /** 校验 profile_json（纯函数；不写库）。 */
    fun validate(profileJson: String): DefinitionValidation = CharacterDefinitionCodec.parse(profileJson)

    // ---------- 写 ----------

    /** One-time, reversible update of an untouched shipped profile. Rollback/disable stays chosen. */
    internal fun upgradeUneditedBuiltin(
        characterId: String,
        previousJson: String,
        updatedJson: String,
        expectedPrivatePrompt: String,
        expectedGroupPrompt: String,
        nowMs: Long,
    ): CreateResult = db.transactionWithResult {
        val history = listVersions(characterId)
        val original = history.singleOrNull() ?: return@transactionWithResult CreateResult.HistoryExists
        if (!original.isActive || original.source != CharacterDefinitionSource.BUILTIN ||
            original.profileJson != previousJson ||
            q.getLegacyPrivatePrompt(characterId).executeAsOneOrNull() != expectedPrivatePrompt ||
            q.getLegacyGroupPrompt(characterId).executeAsOneOrNull() != expectedGroupPrompt ||
            original.privatePromptHash != hashPrompt(expectedPrivatePrompt) ||
            original.groupPromptHash != hashPrompt(expectedGroupPrompt)) {
            return@transactionWithResult CreateResult.HistoryExists
        }
        createVersion(characterId, updatedJson, source = CharacterDefinitionSource.MIGRATED, nowMs = nowMs, activate = true)
    }

    /**
     * Upgrade a known, untouched shipped profile after its first built-in release.
     *
     * Accepted histories are deliberately narrow:
     * - one active BUILTIN row containing [previousShippedJson]; or
     * - one original BUILTIN row plus the active MIGRATED row containing [previousShippedJson].
     *
     * Manual/imported edits, custom legacy prompts, disabled profiles, rollbacks to an older row,
     * and histories with any extra revisions are left exactly as they are.
     */
    internal fun upgradeKnownBuiltinRevision(
        characterId: String,
        originalBuiltinJson: String,
        previousShippedJson: String,
        updatedJson: String,
        expectedPrivatePrompt: String,
        expectedGroupPrompt: String,
        nowMs: Long,
    ): CreateResult = db.transactionWithResult {
        val history = listVersions(characterId)
        val active = history.singleOrNull { it.isActive } ?: return@transactionWithResult CreateResult.HistoryExists
        val privateHash = hashPrompt(expectedPrivatePrompt)
        val groupHash = hashPrompt(expectedGroupPrompt)
        if (q.getLegacyPrivatePrompt(characterId).executeAsOneOrNull() != expectedPrivatePrompt ||
            q.getLegacyGroupPrompt(characterId).executeAsOneOrNull() != expectedGroupPrompt ||
            active.profileJson != previousShippedJson ||
            active.privatePromptHash != privateHash ||
            active.groupPromptHash != groupHash ||
            active.version != history.maxOf { it.version }) {
            return@transactionWithResult CreateResult.HistoryExists
        }

        val knownLineage = when (history.size) {
            1 -> active.version == 1L && active.source == CharacterDefinitionSource.BUILTIN
            2 -> {
                val original = history.singleOrNull { it.version != active.version }
                active.source == CharacterDefinitionSource.MIGRATED &&
                    original != null &&
                    !original.isActive &&
                    original.source == CharacterDefinitionSource.BUILTIN &&
                    original.profileJson == originalBuiltinJson &&
                    original.privatePromptHash == privateHash &&
                    original.groupPromptHash == groupHash
            }
            else -> false
        }
        if (!knownLineage) return@transactionWithResult CreateResult.HistoryExists
        createVersion(characterId, updatedJson, source = CharacterDefinitionSource.MIGRATED, nowMs = nowMs, activate = true)
    }

    sealed interface CreateResult {
        data class Created(val record: CharacterDefinitionRecord) : CreateResult
        data class InvalidProfile(val error: DefinitionValidation.Invalid) : CreateResult
        data object HistoryExists : CreateResult
        data object CharacterNotFound : CreateResult
        data object UnknownSource : CreateResult
        /** 可识别的冲突（版本号/active 条件）且重试耗尽。 */
        data object VersionConflict : CreateResult
        /**
         * 事务执行期间发生的、无法可靠归类为内部冲突的异常（**不严格代表数据库故障**：来源可能是 SQLite 驱动
         * 约束/BUSY/LOCKED/损坏/缺表等，也可能是意外的运行时异常）；不重试、不伪装成 VersionConflict；
         * 原始异常通过 [cause] 原样保留。
         */
        data class DatabaseError(val cause: Throwable) : CreateResult
    }

    /**
     * 创建新的 Definition 版本。
     *
     * @param profileJson 必须是通过 [CharacterDefinitionCodec.parse] 的合法定义；无效 → [CreateResult.InvalidProfile]（不写库）。
     * @param source 见 [CharacterDefinitionSource]。BUILTIN 仅允许无任何历史版本的角色。
     * @param privatePromptHash **显式覆盖值**（默认 null = 自动）。null/空白 → 事务内读 operators.privatePrompt
     *   原文自动计算 FNV-1a 64（UTF-8，不 trim/不规范化）；非空 → 采用给定值（导入/迁移等）。
     * @param groupPromptHash 同上，对应 operators.groupPrompt；与 privatePromptHash 独立计算，不共用。
     * @param activate 为 true 时在同一事务里把新版本置为 active（旧 active 置 0；失败整体回滚 → 旧 active 不变）。
     * @param nowMs 时间戳（UTC millis，由调用方注入，便于测试与确定性）。
     */
    fun createVersion(
        characterId: String,
        profileJson: String,
        source: String = CharacterDefinitionSource.MANUAL,
        privatePromptHash: String? = null,
        groupPromptHash: String? = null,
        nowMs: Long,
        activate: Boolean = false,
    ): CreateResult {
        if (source !in CharacterDefinitionSource.ALL) return CreateResult.UnknownSource
        val isDefault = source == CharacterDefinitionSource.BUILTIN
        val validation = CharacterDefinitionCodec.parse(profileJson)
        if (validation is DefinitionValidation.Invalid) return CreateResult.InvalidProfile(validation)
        val profileSchemaVersion = (validation as DefinitionValidation.Valid).profile.schemaVersion.toLong()

        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            var outcome: CreateResult? = null
            try {
                db.transaction {
                    // 角色存在性 + 原始 Prompt 读取都在事务内（与插入原子；避免「检查后被删」竞态）
                    val legacyPrivatePrompt = q.getLegacyPrivatePrompt(characterId).executeAsOneOrNull()
                    if (legacyPrivatePrompt == null) {
                        outcome = CreateResult.CharacterNotFound
                        return@transaction
                    }
                    val legacyGroupPrompt = q.getLegacyGroupPrompt(characterId).executeAsOneOrNull() ?: ""
                    // 自动来源 Hash（P2-1）：原始字符串直接计算，不 trim/不格式化；两字段各自独立
                    val effectivePrivateHash = privatePromptHash?.takeIf { it.isNotBlank() }
                        ?: hashPrompt(legacyPrivatePrompt)
                    val effectiveGroupHash = groupPromptHash?.takeIf { it.isNotBlank() }
                        ?: hashPrompt(legacyGroupPrompt)

                    val existingActive = q.getActiveForCharacter(characterId, mapper).executeAsOneOrNull()
                    val nextVersion = q.getMaxVersion(characterId).executeAsOne() + 1L
                    if (isDefault && nextVersion != 1L) {
                        outcome = CreateResult.HistoryExists
                        return@transaction
                    }
                    // 创建时顺手激活：先按条件清旧 active（受影响行数不符 → 冲突）
                    if (activate && existingActive != null) {
                        val cleared = q.clearActiveVersion(nowMs, characterId, existingActive.version).value
                        if (cleared != 1L) throw DefinitionConflictException("clearActive: rows=$cleared, want 1")
                    }
                    // 版本分配用条件 INSERT（WHERE NOT EXISTS 该版本）→ 行数 0 即冲突（可识别、可重试），
                    // 不依赖平台异常类型；PK(character_id, version) 约束仍作为 DB 层最终兜底。
                    val inserted = q.insertDefinitionIfVersionFree(
                        characterId,
                        nextVersion,
                        profileSchemaVersion,
                        profileJson,
                        source,
                        effectivePrivateHash,
                        effectiveGroupHash,
                        if (activate) 1L else 0L,
                        nowMs,
                        nowMs,
                        characterId,
                        nextVersion,
                    ).value
                    if (inserted != 1L) throw DefinitionConflictException("insert version=$nextVersion: rows=$inserted, want 1")
                    val after = q.countActiveForCharacter(characterId).executeAsOne()
                    if (after > 1L) throw DefinitionInvariantException("active count=$after > 1")
                    outcome = CreateResult.Created(q.getDefinitionVersion(characterId, nextVersion, mapper).executeAsOne())
                }
            } catch (e: DefinitionConflictException) {
                // 唯一可重试的冲突：重进事务 → 重新读 max(version)/active → 重算 nextVersion
                if (attempt < MAX_ATTEMPTS) continue else return CreateResult.VersionConflict
            } catch (e: DefinitionInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                // 事务执行期间未归类的异常：可能是 SQLite 驱动异常（约束/BUSY/LOCKED/损坏/缺表等），
                // 也可能是意外的运行时异常（不严格等于数据库故障；见类注释与 DatabaseError 定义）。
                // 不重试、不伪装成冲突，原样保留 cause。
                return CreateResult.DatabaseError(e)
            }
            return outcome ?: CreateResult.CharacterNotFound
        }
        return CreateResult.VersionConflict
    }

    sealed interface ActivateResult {
        data class Activated(val record: CharacterDefinitionRecord) : ActivateResult
        data object NotFound : ActivateResult
        data object AlreadyActive : ActivateResult
        /** 可识别的冲突（active 条件写入失败）且重试耗尽。 */
        data object Conflict : ActivateResult
        /**
         * 事务执行期间发生的、无法可靠归类为内部冲突的异常（**不严格代表数据库故障**：来源可能是 SQLite 驱动
         * 约束/BUSY/LOCKED/损坏/缺表等，也可能是意外的运行时异常）；不重试、不伪装成 Conflict；
         * 原始异常通过 [cause] 原样保留。
         */
        data class DatabaseError(val cause: Throwable) : ActivateResult
    }

    /**
     * 切换 active 版本（原子）。
     *
     * 单事务、条件 UPDATE + 受影响行数检查：
     * 1. 目标不存在 → NotFound；已是 active → AlreadyActive（no-op，不写库）；
     * 2. 有旧 active → `clearActiveVersion`（受影响行数必须 == 1，否则 [DefinitionConflictException]）；
     * 3. `setActiveVersion`（必须 == 1 行，否则 [DefinitionConflictException]）；
     * 4. `countActiveForCharacter == 1`（否则 [DefinitionInvariantException]，原样抛出）。
     * 冲突可重试（重进事务、重新读 latest → 重试 ≤ MAX_ATTEMPTS）；耗尽 → [ActivateResult.Conflict]；
     * 其余未归类异常（不严格等于数据库故障：可能是 SQLite 驱动异常，也可能是意外的运行时异常）→
     * [ActivateResult.DatabaseError]（原始异常通过 cause 保留）。
     */
    fun activate(characterId: String, version: Long, nowMs: Long): ActivateResult {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            var result: ActivateResult? = null
            try {
                db.transaction {
                    val target = q.getDefinitionVersion(characterId, version, mapper).executeAsOneOrNull()
                    if (target == null) {
                        result = ActivateResult.NotFound
                        return@transaction
                    }
                    if (target.isActive) {
                        result = ActivateResult.AlreadyActive
                        return@transaction
                    }
                    val prevActive = q.getActiveForCharacter(characterId, mapper).executeAsOneOrNull()
                    if (prevActive != null) {
                        val cleared = q.clearActiveVersion(nowMs, characterId, prevActive.version).value
                        if (cleared != 1L) throw DefinitionConflictException("clearActiveConcurrent: rows=$cleared, want 1")
                    }
                    val set = q.setActiveVersion(nowMs, characterId, version).value
                    if (set != 1L) throw DefinitionConflictException("setActiveConcurrent: rows=$set, want 1")
                    val count = q.countActiveForCharacter(characterId).executeAsOne()
                    if (count != 1L) throw DefinitionInvariantException("activeCountAfterActivate=$count, want 1")
                    result = ActivateResult.Activated(q.getDefinitionVersion(characterId, version, mapper).executeAsOne())
                }
            } catch (e: DefinitionConflictException) {
                if (attempt >= MAX_ATTEMPTS) return ActivateResult.Conflict
                continue
            } catch (e: DefinitionInvariantException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Throwable) {
                // 同 createVersion：事务执行期间未归类的异常（SQLite 驱动或意外运行时异常；
                // 不严格等于数据库故障），不重试、不伪装成 Conflict，原样保留 cause。
                return ActivateResult.DatabaseError(e)
            }
            return result ?: ActivateResult.Conflict
        }
        return ActivateResult.Conflict
    }

    /** 仅用于诊断/测试：当前 active 行数（应恒为 0 或 1）。 */
    fun activeCount(characterId: String): Long = q.countActiveForCharacter(characterId).executeAsOne()

    companion object {
        /** 总尝试次数上限 = 2（首次 + 最多 1 次重试）；仅 [DefinitionConflictException] 才消耗重试。 */
        const val MAX_ATTEMPTS: Int = 2

        /** 兼容旧名（语义同 [MAX_ATTEMPTS]；注意它不是「重试次数」。） */
        const val MAX_RETRY: Int = MAX_ATTEMPTS

        /** FNV-1a 64 哈希（复用 M1 [PromptAssemblyReport.fnv1a64Hex]；UTF-8 原始字节，不 trim/不规范化）。 */
        fun hashPrompt(text: String): String = PromptAssemblyReport.fnv1a64Hex(text)
    }
}

/** 可识别、可重试的冲突（SQL 条件写入 / 条件 UPDATE 的受影响行数不符）。 */
internal class DefinitionConflictException(message: String) : Exception(message)

/** 不变量违背（内部一致性被破坏）：不属于冲突、不重试、不吞，原样向上抛出。 */
internal class DefinitionInvariantException(message: String) : IllegalStateException(message)
