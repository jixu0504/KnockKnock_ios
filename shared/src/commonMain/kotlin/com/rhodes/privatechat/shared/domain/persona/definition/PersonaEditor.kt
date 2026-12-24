package com.rhodes.privatechat.shared.domain.persona.definition

import com.rhodes.privatechat.shared.data.BuiltinPersona
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.context.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable
internal data class PersonaFields(
    val traits: List<TraitSpec>,
    val principles: List<ValueSpec>,
    val canon: List<String>,
)

@Serializable
internal data class PersonaEdition(val number: Long, val created: Long)

@Serializable
internal data class PersonaSheet(
    val revision: String,
    val active: Long,
    val versions: List<PersonaEdition>,
    val fields: PersonaFields,
    val preview: String,
    val clipped: Boolean,
    val builtin: PersonaFields? = null,
    val activeBuiltin: Boolean = false,
)

internal class PersonaEditor(private val db: RhodesDatabase) {
    private val repo = CharacterDefinitionRepository(db)
    private val queries get() = db.characterDefinitionsQueries
    private val json = Json { encodeDefaults = true }

    private class Rejected(val code: String) : RuntimeException()
    private fun reject(code: String): Nothing = throw Rejected(code)

    // Version 0 means the original operator prompts, never a database version.
    fun run(id: String, action: String, revision: String, target: Long, input: String, now: Long): String = try {
        db.transactionWithResult {
            val original = queries.getLegacyPrivatePrompt(id).executeAsOneOrNull() ?: reject("missing")
            val group = queries.getLegacyGroupPrompt(id).executeAsOneOrNull().orEmpty()
            val active = repo.getActiveRecord(id)
            val number = active?.version ?: 0L
            val latest = queries.getMaxVersion(id).executeAsOne()
            val token = CharacterDefinitionRepository.hashPrompt(
                listOf(id, number, latest, active?.updatedAt, original.length, original, group).joinToString("|")
            )
            if (action != "load" && token != revision) reject("stale")
            if (action == "activate" && target == 0L) {
                if (number != 0L && queries.clearActiveVersion(now, id, number).value != 1L) reject("stale")
                return@transactionWithResult "ok"
            }
            val row = when (action) {
                "history", "activate" -> repo.getVersion(id, target) ?: reject("missing")
                "load", "save", "preview", "previewImport", "saveImport" -> active
                else -> reject("invalid")
            }
            // A disabled profile stays disabled. A read-only draft can still show the bundled defaults.
            val builtin = if (action == "load" || row == null) BuiltinPersona.profile(db, id) else null
            val base = if (row == null) builtin ?: CharacterDefinitionDraftExtractor.extractDraft(original).profile else {
                val profile = CharacterDefinitionCodec.parse(row.profileJson).profileOrNull ?: reject("invalid")
                if (profile.schemaVersion.toLong() != row.schemaVersion) reject("invalid")
                profile
            }
            if (action == "activate") {
                when (repo.activate(id, target, now)) {
                    is CharacterDefinitionRepository.ActivateResult.Activated,
                    CharacterDefinitionRepository.ActivateResult.AlreadyActive -> return@transactionWithResult "ok"
                    else -> reject("failed")
                }
            }
            val editing = action == "preview" || action == "save"
            val fields = if (editing) {
                if (input.length > CharacterDefinitionCodec.MAX_PROFILE_JSON_CHARS) reject("invalid")
                runCatching { json.decodeFromString<PersonaFields>(input) }.getOrNull() ?: reject("invalid")
            } else PersonaFields(base.coreTraits, base.values, base.canonConstraints)
            val importing = action == "previewImport" || action == "saveImport"
            val profile = if (importing) {
                CharacterDefinitionCodec.parse(input).profileOrNull ?: reject("invalidImport")
            } else base.copy(coreTraits = fields.traits, values = fields.principles, canonConstraints = fields.canon)
            val encoded = CharacterDefinitionCodec.encode(profile)
            if (editing && CharacterDefinitionCodec.parse(encoded).profileOrNull == null) reject("invalid")
            val ctx = PersonaContext(id, "", "", "pre", "private", "online", now,
                definition = PersonaDefinitionContext(id, row?.version ?: 0L, profile))
            val renderer = PersonaContextRenderer
            val segments = renderer.privateSegmentValues(ctx)
            val raw = listOf(renderer.renderDefinitionTraits(ctx), renderer.renderDefinitionValues(ctx),
                renderer.renderDefinitionCanon(ctx)).map { it.trim() }
            val visible = listOf("persona.traits", "persona.values", "persona.canon").map { segments[it].orEmpty() }
            val preview = visible.filter { it.isNotBlank() }.joinToString("\n\n")
            if ((editing || importing) && preview.isBlank()) reject("empty")
            if (action == "save" || action == "saveImport") {
                if (active != null && (if (importing) active.profileJson == input else profile == base)) reject("unchanged")
                // Retain extension fields outside the three editable sections.
                val updated = if (importing) input else if (active == null) encoded else {
                    val originalJson = json.parseToJsonElement(active.profileJson).jsonObject
                    val patch = json.parseToJsonElement(encoded).jsonObject.filterKeys {
                        it in setOf("core_traits", "values", "canon_constraints")
                    }
                    JsonObject(originalJson + patch).toString()
                }
                if (repo.createVersion(id, updated, nowMs = now, activate = true)
                    !is CharacterDefinitionRepository.CreateResult.Created) reject("failed")
                return@transactionWithResult "ok"
            }
            val versions = if (action == "load") repo.listVersions(id).map { PersonaEdition(it.version, it.createdAt) }
                else emptyList()
            json.encodeToString(PersonaSheet(
                token, number, versions, PersonaFields(profile.coreTraits, profile.values, profile.canonConstraints),
                preview, raw != visible,
                builtin = builtin?.let { PersonaFields(it.coreTraits, it.values, it.canonConstraints) },
                activeBuiltin = active?.source == CharacterDefinitionSource.BUILTIN ||
                    (active?.source == CharacterDefinitionSource.MIGRATED && profile == builtin)
            ))
        }
    } catch (e: Rejected) {
        e.code
    } catch (_: Exception) {
        "failed"
    }
}
