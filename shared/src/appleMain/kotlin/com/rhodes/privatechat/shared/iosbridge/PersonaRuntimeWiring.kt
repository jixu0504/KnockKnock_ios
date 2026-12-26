package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.domain.memory.ImpressionNarrative
import com.rhodes.privatechat.shared.data.ImpressionRepository
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionCoordinator
import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionRepository
import com.rhodes.privatechat.shared.domain.persona.context.DefaultPersonaBehaviorHooks
import com.rhodes.privatechat.shared.domain.persona.context.DbPersonaRelationshipSource
import com.rhodes.privatechat.shared.domain.persona.context.GroupPersonaContextAdapter
import com.rhodes.privatechat.shared.domain.persona.context.GroupPersonaPromptContextProvider
import com.rhodes.privatechat.shared.domain.persona.context.PersonaBehaviorHooks
import com.rhodes.privatechat.shared.domain.persona.context.PersonaContextBuilder
import com.rhodes.privatechat.shared.domain.persona.context.PersonaContextAccessPolicy
import com.rhodes.privatechat.shared.domain.persona.context.PersonaContextSurface
import com.rhodes.privatechat.shared.domain.persona.context.PersonaImpressionItem
import com.rhodes.privatechat.shared.domain.persona.context.PersonaImpressionSource
import com.rhodes.privatechat.shared.domain.persona.context.PersonaOptionalSources
import com.rhodes.privatechat.shared.domain.persona.context.PersonaPromptContextProvider
import com.rhodes.privatechat.shared.domain.persona.context.PersonaSignalProvider
import com.rhodes.privatechat.shared.domain.persona.context.PrivatePersonaContextAdapter
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository

/**
 * M2-E · 生产 Persona Runtime 接线（私聊 / 群聊共用）。
 *
 * 仅组合既有领域对象：
 * - CharacterStateRepository / BehaviorDecisionRepository / BehaviorDecisionCoordinator（M2-B/M2-C/M2-D）；
 * - PersonaContextBuilder + Private/Group 适配器（M2-E 核心，只读）；
 * - DefaultPersonaBehaviorHooks（pre/post → Coordinator.decide；默认无语义信号、不接真实 LLM）。
 *
 * 失败隔离：构造或调用失败时调用方回退到 NONE（零行为变化）；hooks 与 Builder 自身捕获异常。
 */
internal class PersonaRuntimeWiring(
    db: RhodesDatabase,
    optionalSources: PersonaOptionalSources = PersonaOptionalSources.NONE,
    signalProvider: PersonaSignalProvider = PersonaSignalProvider.NONE,
    onDiagnostic: (String) -> Unit = {},
) {
    val stateRepository: CharacterStateRepository = CharacterStateRepository(db)
    val decisionRepository: BehaviorDecisionRepository = BehaviorDecisionRepository(db)
    val coordinator: BehaviorDecisionCoordinator = BehaviorDecisionCoordinator(
        db = db,
        stateRepository = stateRepository,
        decisionRepository = decisionRepository,
        applyChatStateDynamics = true,
    )
    val builder: PersonaContextBuilder = PersonaContextBuilder(
        definitionResolver = CharacterDefinitionResolver(db),
        stateRepository = stateRepository,
        decisionRepository = decisionRepository,
        relationshipSource = DbPersonaRelationshipSource(db),
        optionalSources = optionalSources,
    )
    val hooks: PersonaBehaviorHooks = DefaultPersonaBehaviorHooks(
        coordinator = coordinator,
        signalProvider = signalProvider,
        onDiagnostic = onDiagnostic,
    )
    private val privateAdapter = PrivatePersonaContextAdapter(builder)
    private val groupAdapter = GroupPersonaContextAdapter(builder)
    val privatePromptProvider: PersonaPromptContextProvider = privateAdapter
    val groupPromptProvider: GroupPersonaPromptContextProvider = groupAdapter.asProvider()
}

/**
 * 复用既有 impressions 表：ownerType="operator", ownerId=operatorId；仅有效集（active + frozen），
 * rejected 不进入（Builder/Renderer 再次过滤）。
 */
internal fun operaImpressionsSource(db: RhodesDatabase): PersonaImpressionSource = PersonaImpressionSource { request ->
    if (request.characterId.isBlank() || !PersonaContextSurface.isKnown(request.surface)) return@PersonaImpressionSource emptyList()
    if (!PersonaContextAccessPolicy.allowsOptionalQuery(request)) return@PersonaImpressionSource emptyList()
    val repo = ImpressionRepository(db)
    val active = repo.listForCharacter(ownerType = "operator", ownerId = request.characterId, characterId = request.characterId, status = "active", limit = 20)
    val frozen = repo.listForCharacter(ownerType = "operator", ownerId = request.characterId, characterId = request.characterId, status = "frozen", limit = 20)
    val rows = active + frozen
    val aggregates = rows.filter { ImpressionNarrative.aggregate(it.factKey, it.value) }.map { it.id }.toSet()
    val ids = rows.map { it.id }
    val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
    val edited = repo.editedIds(ids)
    val refs = repo.visibleEvidence(ids, now)
    // Reviewed memory bundles are intentionally stored as MANUAL_MEMORY, but their
    // evidence is still private to the target chat. Allow only the explicit bundle
    // namespace here; arbitrary manual memories must not become a wildcard source.
    fun isAllowedPrivateEvidence(row: com.rhodes.privatechat.shared.data.Impression, ref: com.rhodes.privatechat.shared.data.ImpressionMemoryRef): Boolean {
        if (request.surface != PersonaContextSurface.PRIVATE || request.sessionId.isBlank()) return false
        if (ref.sessionId != request.sessionId || ref.observedAt > now) return false
        return ref.sourceKind == "PRIVATE_CHAT" ||
            (ref.sourceKind == "MANUAL_MEMORY" && row.factKey.startsWith("bundle:"))
    }
    val readings = if (request.surface == PersonaContextSurface.PRIVATE && request.sessionId.isNotBlank())
        repo.readings(rows, refs, edited, now, request.sessionId) else emptyMap()
    rows.mapNotNull { row ->
        val aggregate = row.id in aggregates
        val reading = readings[row.id]
        if (reading?.stage in setOf("旧印象", "已发生变化", "以人工确认为准")) return@mapNotNull null
        if (((row.factKey.startsWith("fact:") || row.factKey.startsWith("legacy:")) && row.evidenceCount > 0) || row.id in refs) {
            if (request.surface != PersonaContextSurface.PRIVATE || request.sessionId.isBlank() ||
                refs[row.id].orEmpty().none { isAllowedPrivateEvidence(row, it) }) return@mapNotNull null
        }
        if ((row.id in edited || row.status == "frozen") &&
            refs[row.id].orEmpty().any { !isAllowedPrivateEvidence(row, it) })
            return@mapNotNull null
        // Never pass a private aggregate to a group, or borrow a different session's evidence.
        val value = reading?.text ?: if (aggregate) {
            if (request.surface != PersonaContextSurface.PRIVATE || request.sessionId.isBlank()) return@mapNotNull null
            val texts = refs[row.id].orEmpty().filter { isAllowedPrivateEvidence(row, it) }.map { it.content }
            if (texts.isEmpty()) return@mapNotNull null
            ImpressionNarrative.resolve(row.value, row.id in edited, row.status == "frozen", texts)
                .takeUnless { it == ImpressionNarrative.unavailable } ?: return@mapNotNull null
        } else row.value
        PersonaImpressionItem(
            id = row.id,
            characterId = row.characterId,
            subject = if (reading != null) "主观印象" else if (aggregate) "相关记忆" else row.subject,
            predicate = reading?.stage ?: if (aggregate) "记录" else row.predicate,
            value = value,
            layer = row.layer,
            confidence = reading?.confidence ?: row.confidence,
            status = row.status,
            updatedAt = row.updatedAt,
        )
    }
}
