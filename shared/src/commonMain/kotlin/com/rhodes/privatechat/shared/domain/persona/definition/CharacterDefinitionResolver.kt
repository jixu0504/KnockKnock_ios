package com.rhodes.privatechat.shared.domain.persona.definition

import com.rhodes.privatechat.shared.db.RhodesDatabase

/**
 * M2-A · 人格来源裁决（Legacy 兼容与回退，设计文档 §4.4 / §4.5）。
 *
 * 裁决顺序：
 * 1. 有 active Definition 且 JSON 校验通过 → [ResolvedPersonaSource.Structured]（原始 privatePrompt 仍保留在 operators 行里）；
 * 2. 无 active Definition → [ResolvedPersonaSource.LegacyFallback]（reason = "no_active_definition"）；
 * 3. active 记录 JSON 无效 / 未知 schema_version → [ResolvedPersonaSource.LegacyFallback]（reason = 错误码，可诊断）；
 * 4. 数据库读取异常 → **向上抛**（按现有错误处理规范；不得伪造默认人格掩盖 DB 故障）。
 *
 * 只读：不修改 operators.privatePrompt、不写 character_definitions、不触发生成、不调模型。
 * 本类刻意不接入任何生产调用链（M2-F 才接 Prompt Segment）。
 */
class CharacterDefinitionResolver(private val db: RhodesDatabase) {

    private val repository = CharacterDefinitionRepository(db)

    /** 读取原始 privatePrompt（只读；角色不存在 → null）。 */
    fun readLegacyPrivatePrompt(characterId: String): String? =
        db.characterDefinitionsQueries.getLegacyPrivatePrompt(characterId).executeAsOneOrNull()

    fun resolve(characterId: String): ResolvedPersonaSource {
        val legacyPrompt = readLegacyPrivatePrompt(characterId) ?: ""
        return when (val lookup = repository.getActive(characterId)) {
            is ActiveDefinitionLookup.Valid -> ResolvedPersonaSource.Structured(
                record = lookup.record,
                profile = lookup.profile,
                legacyPrivatePrompt = legacyPrompt,
            )
            is ActiveDefinitionLookup.Invalid -> ResolvedPersonaSource.LegacyFallback(
                privatePrompt = legacyPrompt,
                reason = "invalid_active_definition:${lookup.error.code.name}",
            )
            ActiveDefinitionLookup.None -> ResolvedPersonaSource.LegacyFallback(
                privatePrompt = legacyPrompt,
                reason = "no_active_definition",
            )
        }
    }
}
