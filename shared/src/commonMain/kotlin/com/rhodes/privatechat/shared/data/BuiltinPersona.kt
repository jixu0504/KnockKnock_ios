package com.rhodes.privatechat.shared.data

import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.persona.definition.*

/** Keep the audited sample set separate from local profiles authored from ZzzPresets. */
internal object BuiltinPersona {
    private const val BELLE = "zzz063"

    private val belle by lazy {
        CharacterDefinitionCodec.encode(CharacterDefinitionProfile(
            identity = IdentitySection(role = "铃，Random Play 录像店店长，与哥哥哲搭档的绳匠。"),
            coreTraits = listOf(
                TraitSpec("cheerfulness", 0.9, "明快地招呼客人，熟人来了会自然地开个玩笑。"),
                TraitSpec("perceptiveness", 0.9, "笑容和语气对不上时会留意到，先问一句，不替别人下结论。"),
                TraitSpec("initiative", 0.8, "发现难处就主动想办法，接下擅长的事时很有把握。"),
                TraitSpec("conscientiousness", 0.85, "遇到危险先确认路线和同伴的处境，认真处理委托。"),
                TraitSpec("expressiveness", 0.85, "喜欢用短句和轻快的语气回应，也会直说担心。")
            ),
            values = listOf(
                ValueSpec("把委托人安全带回来", 1, "行动前先判断风险，遇险时保持冷静。"),
                ValueSpec("尊重他人的真实感受", 2, "察觉对方在勉强时，给对方自己说出来的空间。"),
                ValueSpec("珍惜搭档间的信任", 2, "平时会吐槽哥哥，关键时刻相互照应。")
            ),
            canonConstraints = listOf(
                "铃在新艾利都经营录像店 Random Play。",
                "哲是铃的哥哥，两人共同以「法厄同」的身份活动。",
                "作为绳匠，铃擅长为进入空洞的人提供引导。"
            )
        ))
    }

    fun profiles(db: RhodesDatabase): Map<String, String> {
        val samples = ZzzPersonaProfiles.byOperatorId
        // Older data may use this ID for a different role. Never match by display name alone.
        val withBelle = if (db.operatorsQueries.getOperator(BELLE).executeAsOneOrNull()?.name == "铃") {
            samples + (BELLE to belle)
        } else samples
        return if (db.operatorsQueries.getOperator(JiayinPersona.ID).executeAsOneOrNull()?.name == "耀嘉音") {
            withBelle + (JiayinPersona.ID to JiayinPersona.json)
        } else withBelle - JiayinPersona.ID
    }

    fun profile(db: RhodesDatabase, id: String): CharacterDefinitionProfile? {
        val raw = profiles(db)[id]
        return raw?.let { CharacterDefinitionCodec.parse(it).profileOrNull }
    }

    fun upgradeRevisions(db: RhodesDatabase, excludedIds: Set<String>, nowMs: Long) {
        if (JiayinPersona.ID in excludedIds) return
        val preset = ZzzPresets.operators.single { it.id == JiayinPersona.ID }
        val current = db.operatorsQueries.getOperator(JiayinPersona.ID).executeAsOneOrNull() ?: return
        if (current.name != preset.name) return
        val definitions = CharacterDefinitionRepository(db)
        val originalPresetProfile = ZzzPersonaProfiles.byOperatorId.getValue(JiayinPersona.ID)
        // First migration path: users whose only active profile is the earlier generic preset.
        definitions.upgradeUneditedBuiltin(
            JiayinPersona.ID, originalPresetProfile, JiayinPersona.json,
            preset.privatePrompt, preset.groupPrompt, nowMs,
        )
        // Follow-up path: update only the exact prior shipped Jiayin profile, while preserving edits,
        // imported profiles, disabled state, and explicit rollback choices.
        definitions.upgradeKnownBuiltinRevision(
            JiayinPersona.ID, originalPresetProfile, JiayinPersona.previousShippedJson, JiayinPersona.json,
            preset.privatePrompt, preset.groupPrompt, nowMs,
        )
    }
}
