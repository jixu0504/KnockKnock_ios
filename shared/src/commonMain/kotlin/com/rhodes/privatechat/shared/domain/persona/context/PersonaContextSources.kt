package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRepository
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionStatus
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionStatusRules
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRules
import com.rhodes.privatechat.shared.domain.persona.behavior.ContentValidation
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.definition.ResolvedPersonaSource
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository

/**
 * M2-E · Persona Context 数据源抽象。
 *
 * 复用原则：
 * - 必需数据：Definition（复用 [CharacterDefinitionResolver]）、Runtime（[CharacterStateRepository.readGlobal]/[readSession]）、
 *   BehaviorDecision（[BehaviorDecisionRepository.listByTurn] 已持久化行）、Relationship（operators 只读列）。
 * - 可选数据：Memory V2 / impressions / PLF / Knowledge 通过本文件端口注入；任一不可用、超时、失败、为空或过期
 *   都只记录 provenance/diagnostics 并跳过，**绝不**使聊天失败。
 * - 生产接线位于 appleMain 的 `PersonaRuntimeWiring`（复用 PrivatePromptWiring 的 MemoryV2Pipeline / KnowledgeBaseService /
 *   PlfPromptPort 与 ImpressionRepository）；测试可注入确定性桩。
 */

fun interface PersonaRelationshipSource {
    suspend fun load(request: PersonaContextSourceRequest): PersonaRelationshipSummary?

    companion object {
        val NONE: PersonaRelationshipSource = PersonaRelationshipSource { null }
    }
}

/** 关系只读来源：operators.userRelation / operators.intimacy（不新增表、不写回）。 */
class DbPersonaRelationshipSource(private val db: RhodesDatabase) : PersonaRelationshipSource {
    override suspend fun load(request: PersonaContextSourceRequest): PersonaRelationshipSummary? {
        if (request.characterId.isBlank() || !PersonaContextSurface.isKnown(request.surface)) return null
        if (request.surface != PersonaContextSurface.PRIVATE) return null
        val row = db.operatorsQueries.getOperator(request.characterId).executeAsOneOrNull() ?: return null
        val label = row.userRelation.trim()
        if (label.isBlank() && row.intimacy == null) return null
        return PersonaRelationshipSummary(relationLabel = label, intimacy = row.intimacy)
    }
}

fun interface PersonaMemorySource {
    suspend fun load(request: PersonaContextSourceRequest): PersonaOptionalBlock?
    companion object {
        val NONE: PersonaMemorySource = PersonaMemorySource { null }
    }
}

fun interface PersonaImpressionSource {
    suspend fun load(request: PersonaContextSourceRequest): List<PersonaImpressionItem>
    companion object {
        val NONE: PersonaImpressionSource = PersonaImpressionSource { emptyList() }
    }
}

fun interface PersonaPlfSource {
    suspend fun load(request: PersonaContextSourceRequest): PersonaOptionalBlock?
    companion object {
        val NONE: PersonaPlfSource = PersonaPlfSource { null }
    }
}

fun interface PersonaKnowledgeSource {
    suspend fun load(request: PersonaContextSourceRequest): PersonaOptionalBlock?
    companion object {
        val NONE: PersonaKnowledgeSource = PersonaKnowledgeSource { null }
    }
}

data class PersonaOptionalSources(
    val memory: PersonaMemorySource = PersonaMemorySource.NONE,
    val impressions: PersonaImpressionSource = PersonaImpressionSource.NONE,
    val plf: PersonaPlfSource = PersonaPlfSource.NONE,
    val knowledge: PersonaKnowledgeSource = PersonaKnowledgeSource.NONE,
) {
    companion object {
        val NONE: PersonaOptionalSources = PersonaOptionalSources()
    }
}

/**
 * M2-E · 共享上下文聚合核心（私聊 / 群聊共用）。
 *
 * 只读聚合 + 降级：
 * 1. Definition：调用既有 Resolver；Structured → 结构化段；LegacyFallback → 不重复注入 privatePrompt 原文（由既有模板通道负责），
 *    definitionSource=legacy_fallback 并记录 reason；异常 → definitionSource=unavailable + 诊断，不抛给聊天。
 * 2. Runtime：readGlobal（sessionId 非空时 readSession）；捕获异常 → runtime=null + 诊断（不虚构新状态）。
 *    同一次构建使用同一 nowMs，避免多个读取时间基准不一致。
 * 3. BehaviorDecision：只读数据库已持久化行（listByTurn，精确 characterId/sessionId/turnId，再按 phase 过滤与 scope 排序）；
 *    status ∈ applied/partially_applied/fallback 且内容校验通过 → effective；rejected 永不 effective；无记录 → 空。
 * 4. Relationship：只读来源；缺失 = null（不虚构关系）。
 * 5. 可选源（Memory / impressions / PLF / Knowledge）：独立 try/catch；过期（expiresAtMs < nowMs）→ 丢弃 + provenance=expired；
 *    impressions 过滤 status=rejected 与空白内容；全部失败不影响其它部分。
 * 所有来源都产生一条 provenance（source/status/detail）和必要的安全诊断码（不含异常 message/数据库路径/私人内容）。
 */
class PersonaContextBuilder(
    private val definitionResolver: CharacterDefinitionResolver,
    private val stateRepository: CharacterStateRepository,
    private val decisionRepository: BehaviorDecisionRepository,
    private val relationshipSource: PersonaRelationshipSource = PersonaRelationshipSource.NONE,
    private val optionalSources: PersonaOptionalSources = PersonaOptionalSources.NONE,
    /** 印象最大条数（有效集 active+frozen 合并后）。 */
    private val maxImpressions: Int = 8,
) {

    constructor(
        db: RhodesDatabase,
        stateRepository: CharacterStateRepository,
        decisionRepository: BehaviorDecisionRepository,
        relationshipSource: PersonaRelationshipSource = DbPersonaRelationshipSource(db),
        optionalSources: PersonaOptionalSources = PersonaOptionalSources.NONE,
    ) : this(
        definitionResolver = CharacterDefinitionResolver(db),
        stateRepository = stateRepository,
        decisionRepository = decisionRepository,
        relationshipSource = relationshipSource,
        optionalSources = optionalSources,
    )

    suspend fun build(request: PersonaContextRequest): PersonaContext {
        val nowMs = request.nowMs
        val provenance = ArrayList<PersonaContextProvenance>()
        val diagnostics = ArrayList<String>()

        // ---- 1) Definition（结构化优先；Legacy 回退不重复注入原文）----
        var definition: PersonaDefinitionContext? = null
        var definitionSource = PersonaContext.DEFINITION_NONE
        var definitionDiagnostic = ""
        try {
            when (val resolved = definitionResolver.resolve(request.characterId)) {
                is ResolvedPersonaSource.Structured -> {
                    if (resolved.profile.isEmpty) {
                        definitionSource = PersonaContext.DEFINITION_LEGACY_FALLBACK
                        definitionDiagnostic = "empty_structured_definition"
                        provenance += PersonaContextProvenance("definition", PersonaSourceStatus.EMPTY, definitionDiagnostic)
                    } else {
                        definition = PersonaDefinitionContext(request.characterId, resolved.record.version, resolved.profile)
                        definitionSource = PersonaContext.DEFINITION_STRUCTURED
                        provenance += PersonaContextProvenance("definition", PersonaSourceStatus.OK, "version=${resolved.record.version}")
                    }
                }
                is ResolvedPersonaSource.LegacyFallback -> {
                    definitionSource = PersonaContext.DEFINITION_LEGACY_FALLBACK
                    definitionDiagnostic = resolved.reason
                    provenance += PersonaContextProvenance("definition", PersonaSourceStatus.EMPTY, resolved.reason)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            definitionSource = PersonaContext.DEFINITION_UNAVAILABLE
            definitionDiagnostic = "definition_read_failed:${e::class.simpleName}"
            diagnostics += definitionDiagnostic
            provenance += PersonaContextProvenance("definition", PersonaSourceStatus.FAILED, definitionDiagnostic)
        }

        // ---- 2) Runtime（只读 + 读时衰减；失败不虚构状态）----
        var global: PersonaRuntimeSnapshot? = null
        var session: PersonaSessionSnapshot? = null
        var globalRev = 0L
        var sessionRev = 0L
        try {
            val g = stateRepository.readGlobal(request.characterId, nowMs)
            global = PersonaRuntimeSnapshot(
                emotions = g.decayed.emotion,
                energy = g.decayed.energy,
                socialBattery = g.decayed.socialBattery,
                revision = g.snapshot.revision,
                protected = g.snapshot.isProtected,
            )
            globalRev = g.snapshot.revision
            provenance += PersonaContextProvenance("runtime.global", PersonaSourceStatus.OK, "revision=${g.snapshot.revision}")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics += "runtime_global_read_failed:${e::class.simpleName}"
            provenance += PersonaContextProvenance("runtime.global", PersonaSourceStatus.FAILED, e::class.simpleName ?: "error")
        }
        if (request.sessionId.isNotBlank()) {
            try {
                val s = stateRepository.readSession(request.characterId, request.sessionId, nowMs)
                session = PersonaSessionSnapshot(
                    tension = s.decayed.tension,
                    tempEmotions = s.decayed.tempEmotion,
                    revision = s.snapshot.revision,
                    protected = s.snapshot.isProtected,
                )
                sessionRev = s.snapshot.revision
                provenance += PersonaContextProvenance("runtime.session", PersonaSourceStatus.OK, "revision=${s.snapshot.revision}")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                diagnostics += "runtime_session_read_failed:${e::class.simpleName}"
                provenance += PersonaContextProvenance("runtime.session", PersonaSourceStatus.FAILED, e::class.simpleName ?: "error")
            }
        }

        // ---- 3) BehaviorDecision（仅持久化数据库行）----
        var behavior = PersonaBehaviorContext(phase = request.phase)
        try {
            val rows = decisionRepository.listByTurn(request.characterId, request.sessionId, request.turnId)
                .filter { it.phase == request.phase }
                .sortedWith(compareBy({ it.scope }, { it.decisionId }))
            val views = rows.map { row ->
                val statusValid = DecisionStatusRules.isValid(row.status)
                val contentCheck = BehaviorDecisionRules.validateContent(row.content)
                val contentValid = contentCheck is ContentValidation.Valid
                val terminalEffective = row.status == DecisionStatus.APPLIED ||
                    row.status == DecisionStatus.PARTIALLY_APPLIED ||
                    row.status == DecisionStatus.FALLBACK
                val effective = statusValid && terminalEffective && contentValid
                if (!effective && row.status == DecisionStatus.REJECTED) {
                    diagnostics += "decision_rejected:${row.scope}"
                } else if (!effective && terminalEffective) {
                    diagnostics += "decision_invalid_content:${row.scope}"
                }
                PersonaBehaviorDecisionView(
                    decisionId = row.decisionId,
                    scope = row.scope,
                    status = row.status,
                    origin = row.origin,
                    inputRevision = row.inputRevision,
                    content = row.content,
                    ruleIds = row.ruleHits.map { it.ruleId },
                    confidence = row.confidence,
                    failureReason = row.failureReason,
                    appliedEventIds = row.appliedEventIds,
                    effective = effective,
                )
            }
            behavior = PersonaBehaviorContext(
                phase = request.phase,
                decisions = views,
                rejectedCount = views.count { it.status == DecisionStatus.REJECTED },
            )
            provenance += PersonaContextProvenance(
                "behavior.${request.phase}",
                if (views.isEmpty()) PersonaSourceStatus.EMPTY else PersonaSourceStatus.OK,
                if (views.isEmpty()) "no_decision_record" else "rows=${views.size},effective=${behavior.effectiveDecisions.size}",
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics += "behavior_read_failed:${e::class.simpleName}"
            provenance += PersonaContextProvenance("behavior.${request.phase}", PersonaSourceStatus.FAILED, e::class.simpleName ?: "error")
        }

        // ---- 4) Relationship（只读；仅 private surface 可读，group/temporary 跳过）----
        var relationship: PersonaRelationshipSummary? = null
        try {
            if (PersonaContextAccessPolicy.allowsRelationship(request.surface)) {
                relationship = relationshipSource.load(request.sourceRequest())?.let { rel ->
                    val label = rel.relationLabel.trim()
                    if (label.isBlank()) null else rel
                }
                provenance += PersonaContextProvenance(
                    "relationship",
                    if (relationship == null) PersonaSourceStatus.EMPTY else PersonaSourceStatus.OK,
                    "",
                )
            } else {
                provenance += PersonaContextProvenance("relationship", PersonaSourceStatus.SKIPPED, "surface_not_allowed")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics += "relationship_read_failed:${e::class.simpleName}"
            provenance += PersonaContextProvenance("relationship", PersonaSourceStatus.FAILED, e::class.simpleName ?: "error")
        }

        // ---- 5) 可选来源：各自独立降级；未知场景/非成员/权限元数据 fail-closed（M2-F-02）----
        val sourceRequest = request.sourceRequest()
        val allowOptionalQuery = PersonaContextAccessPolicy.allowsOptionalQuery(request)
        val memories = ArrayList<PersonaOptionalBlock>()
        try {
            if (!allowOptionalQuery) {
                provenance += PersonaContextProvenance("memory", PersonaSourceStatus.SKIPPED, "query_not_allowed")
            } else {
                val block = optionalSources.memory.load(sourceRequest)
                when {
                    block == null || block.text.isBlank() -> provenance += PersonaContextProvenance("memory", PersonaSourceStatus.EMPTY)
                    block.isExpiredAt(nowMs) -> {
                        diagnostics += "memory_expired"
                        provenance += PersonaContextProvenance("memory", PersonaSourceStatus.EXPIRED)
                    }
                    else -> {
                        if (PersonaContextAccessPolicy.allowsOptionalBlock(request, block)) {
                            memories += block.copy(text = block.text.trim().take(MAX_MEMORY_CHARS))
                            provenance += PersonaContextProvenance("memory", PersonaSourceStatus.OK)
                        } else {
                            diagnostics += "memory_visibility_denied"
                            provenance += PersonaContextProvenance("memory", PersonaSourceStatus.REJECTED, "visibility")
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics += "memory_read_failed:${e::class.simpleName}"
            provenance += PersonaContextProvenance("memory", PersonaSourceStatus.FAILED, e::class.simpleName ?: "error")
        }

        var impressions: List<PersonaImpressionItem> = emptyList()
        try {
            if (!allowOptionalQuery) {
                provenance += PersonaContextProvenance("impressions", PersonaSourceStatus.SKIPPED, "query_not_allowed")
            } else {
                val raw = optionalSources.impressions.load(sourceRequest)
                val seen = HashSet<String>()
                impressions = raw.asSequence()
                    .filter { PersonaContextAccessPolicy.allowsImpressionsItem(request, it) }
                    .filter { it.status != IMPRESSION_REJECTED }
                    .filter { it.value.isNotBlank() && it.subject.isNotBlank() && it.predicate.isNotBlank() }
                    .sortedWith(compareBy({ it.layer }, { -it.confidence }, { it.subject }, { it.predicate }, { it.value }, { it.id }))
                    .filter { item -> seen.add("${item.subject}|${item.predicate}|${item.value}") }
                    .take(maxImpressions.coerceAtLeast(0))
                    .toList()
                provenance += PersonaContextProvenance(
                    "impressions",
                    if (impressions.isEmpty()) PersonaSourceStatus.EMPTY else PersonaSourceStatus.OK,
                    "items=${impressions.size}",
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics += "impressions_read_failed:${e::class.simpleName}"
            provenance += PersonaContextProvenance("impressions", PersonaSourceStatus.FAILED, e::class.simpleName ?: "error")
        }

        var plf: PersonaOptionalBlock? = null
        try {
            if (!allowOptionalQuery) {
                provenance += PersonaContextProvenance("plf", PersonaSourceStatus.SKIPPED, "query_not_allowed")
            } else {
                val block = optionalSources.plf.load(sourceRequest)
                when {
                    block == null || block.text.isBlank() -> provenance += PersonaContextProvenance("plf", PersonaSourceStatus.EMPTY)
                    block.isExpiredAt(nowMs) -> {
                        diagnostics += "plf_expired"
                        provenance += PersonaContextProvenance("plf", PersonaSourceStatus.EXPIRED)
                    }
                    else -> {
                        if (PersonaContextAccessPolicy.allowsOptionalBlock(request, block)) {
                            plf = block.copy(text = block.text.trim().take(MAX_PLF_CHARS))
                            provenance += PersonaContextProvenance("plf", PersonaSourceStatus.OK)
                        } else {
                            diagnostics += "plf_visibility_denied"
                            provenance += PersonaContextProvenance("plf", PersonaSourceStatus.REJECTED, "visibility")
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics += "plf_read_failed:${e::class.simpleName}"
            provenance += PersonaContextProvenance("plf", PersonaSourceStatus.FAILED, e::class.simpleName ?: "error")
        }

        var knowledge: PersonaOptionalBlock? = null
        try {
            if (!allowOptionalQuery) {
                provenance += PersonaContextProvenance("knowledge", PersonaSourceStatus.SKIPPED, "query_not_allowed")
            } else {
                val block = optionalSources.knowledge.load(sourceRequest)
                when {
                    block == null || block.text.isBlank() || block.text.trim() == "无" -> provenance += PersonaContextProvenance("knowledge", PersonaSourceStatus.EMPTY)
                    block.isExpiredAt(nowMs) -> {
                        diagnostics += "knowledge_expired"
                        provenance += PersonaContextProvenance("knowledge", PersonaSourceStatus.EXPIRED)
                    }
                    else -> {
                        if (PersonaContextAccessPolicy.allowsOptionalBlock(request, block)) {
                            knowledge = block.copy(text = block.text.trim().take(MAX_KNOWLEDGE_CHARS))
                            provenance += PersonaContextProvenance("knowledge", PersonaSourceStatus.OK)
                        } else {
                            diagnostics += "knowledge_visibility_denied"
                            provenance += PersonaContextProvenance("knowledge", PersonaSourceStatus.REJECTED, "visibility")
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            diagnostics += "knowledge_read_failed:${e::class.simpleName}"
            provenance += PersonaContextProvenance("knowledge", PersonaSourceStatus.FAILED, e::class.simpleName ?: "error")
        }

        return PersonaContext(
            characterId = request.characterId,
            sessionId = request.sessionId,
            turnId = request.turnId,
            phase = request.phase,
            surface = request.surface,
            mode = request.mode,
            nowMs = nowMs,
            definition = definition,
            definitionSource = definitionSource,
            definitionDiagnostic = definitionDiagnostic,
            runtimeGlobal = global,
            runtimeSession = session,
            behavior = behavior,
            relationship = relationship,
            memories = memories,
            impressions = impressions,
            plfContext = plf,
            knowledgeContext = knowledge,
            provenance = provenance,
            diagnostics = diagnostics,
            globalRevision = globalRev,
            sessionRevision = sessionRev,
            builtAtMs = nowMs,
        )
    }

    private fun PersonaOptionalBlock.isExpiredAt(nowMs: Long): Boolean =
        expiresAtMs != null && expiresAtMs < nowMs

    companion object {
        const val IMPRESSION_REJECTED = "rejected"
        const val MAX_MEMORY_CHARS = 1200
        const val MAX_PLF_CHARS = 600
        const val MAX_KNOWLEDGE_CHARS = 1200
        private val VALID_PHASES = DecisionPhase.ALL
    }
}
