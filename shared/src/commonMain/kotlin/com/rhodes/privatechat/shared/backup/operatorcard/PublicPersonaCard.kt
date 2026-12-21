package com.rhodes.privatechat.shared.backup.operatorcard

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.*
import com.rhodes.privatechat.shared.domain.persona.state.CharacterStateRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Public exchange only. Never serialize an Operator or its backup here. */
@Serializable
private data class PublicCard(
    val format: String,
    val version: Int,
    val name: String,
    val title: String,
    val profile: CharacterDefinitionProfile,
)

internal class PublicPersonaCard(private val db: RhodesDatabase) {
    private val codec = Json { prettyPrint = true }
    private val definitions = CharacterDefinitionRepository(db)
    private val format = "knockknock.persona"
    private val limit = 96 * 1024

    private fun decode(raw: String): PublicCard {
        require(raw.length <= limit && raw.encodeToByteArray().size <= limit)
        val card = codec.decodeFromString<PublicCard>(raw)
        require(card.version == 1 && card.format == format)
        require(card.name.isNotBlank() && card.name.length <= 64 && card.title.length <= 128)
        require((card.name + card.title).none { it.isISOControl() })
        val p = card.profile
        require(!p.isEmpty && p.speechProfileRef.isEmpty() && p.unstructuredNotes.isEmpty())
        require(CharacterDefinitionCodec.parse(CharacterDefinitionCodec.encode(p)) is DefinitionValidation.Valid)
        require(CharacterDefinitionCodec.validateSemantics(p) is DefinitionValidation.Valid)
        return card
    }

    fun preview(raw: String): String = codec.encodeToString(decode(raw)).also {
        require(it.encodeToByteArray().size <= limit)
    }

    fun exportPreview(id: String): String = db.transactionWithResult {
        val op = requireNotNull(db.operatorsQueries.getOperator(id).executeAsOneOrNull())
        val active = requireNotNull(definitions.getActive(id) as? ActiveDefinitionLookup.Valid)
        val profile = active.profile.copy(speechProfileRef = "", unstructuredNotes = emptyList())
        preview(codec.encodeToString(PublicCard(format, 1, op.name, op.title, profile)))
    }

    fun importNew(confirmedPreview: String, nowMs: Long): String {
        require(preview(confirmedPreview) == confirmedPreview)
        val card = decode(confirmedPreview)
        val id = "custom_" + CharacterStateRepository.defaultEventId()
        return db.transactionWithResult {
            db.operatorsQueries.insertPublicOperator(id, card.name, card.title, card.profile.identity.role)
            val result = definitions.createVersion(id, CharacterDefinitionCodec.encode(card.profile),
                source = CharacterDefinitionSource.IMPORTED, nowMs = nowMs, activate = true)
            check(result is CharacterDefinitionRepository.CreateResult.Created)
            id
        }
    }
}
