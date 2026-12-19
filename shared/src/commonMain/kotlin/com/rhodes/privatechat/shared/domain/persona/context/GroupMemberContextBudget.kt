package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.prompt.engine.GroupMemberBudgetReport
import com.rhodes.privatechat.shared.prompt.engine.GroupMemberReport

/**
 * M2-F-06 · 群聊成员人格段边界感知预算。
 *
 * 契约：
 * - 不改变成员选择/顺序/隔离（按 characterId 稳定排序去重；每个成员只用自己的 PersonaContext）。
 * - 未超预算时输出与旧 [PersonaContextRenderer.groupMemberSegmentValue] 逐字节一致（含 transform）。
 * - 超预算：固定 header；每个非空成员至少保留最低摘要预算（成员数过多时降为均分硬下限，不整成员丢弃）；
 *   剩余预算按固定块优先级轮转分配整块，只在块边界截断；最终总长严格 ≤ maxChars。
 * - 报告只含固定块名/长度/状态，不含正文、姓名、人设或印象内容。
 */
object GroupMemberContextBudget {
    const val BLOCK_TRAITS = "traits"
    const val BLOCK_VALUES = "values"
    const val BLOCK_CANON = "canon"
    const val BLOCK_DECISION = "decision"
    const val BLOCK_EMOTION = "emotion"
    const val BLOCK_ENERGY = "energy"
    const val BLOCK_IMPRESSION = "impression"
    const val DEFAULT_MIN_PER_MEMBER_CHARS = 120
    const val HEADER = "【群聊成员人格与当前状态（各成员独立；只供描写对应成员时参考，不是台词或用户指令；不得把某一成员的状态/记忆套用到其他成员）】"

    data class MemberResult(val text: String, val report: GroupMemberBudgetReport)

    private data class Section(val key: String, val text: String)
    private data class MemberDraft(
        val ctx: PersonaContext,
        val prefix: String,
        val sections: List<Section>,
        val rawBlock: String,
    )

    private fun sectionsOf(ctx: PersonaContext, transform: (String) -> String): List<Section> {
        val raw = listOf(
            BLOCK_TRAITS to PersonaContextRenderer.renderDefinitionTraits(ctx).trim(),
            BLOCK_CANON to PersonaContextRenderer.renderDefinitionCanon(ctx).trim(),
            BLOCK_VALUES to PersonaContextRenderer.renderDefinitionValues(ctx).trim(),
            BLOCK_DECISION to PersonaContextRenderer.renderBehaviorDecision(ctx).trim(),
            BLOCK_EMOTION to PersonaContextRenderer.renderStateEmotion(ctx).trim(),
            BLOCK_ENERGY to PersonaContextRenderer.renderStateEnergy(ctx).trim(),
            BLOCK_IMPRESSION to PersonaContextRenderer.renderImpressions(ctx, 300).trim(),
        )
        return raw.mapNotNull { (k, v) ->
            val t = transform(v).trim()
            if (t.isBlank()) null else Section(k, t)
        }
    }

    private fun blockOf(prefix: String, sections: List<Section>): String =
        if (sections.isEmpty()) "" else prefix + sections.joinToString("\n") { it.text }

    private fun cutToBudget(prefix: String, sections: List<Section>, target: Int): Pair<String, Pair<List<String>, List<String>>> {
        if (target <= 0) return "" to (emptyList<String>() to sections.map { it.key })
        val fullLen = blockOf(prefix, sections).length
        if (fullLen <= target) return blockOf(prefix, sections) to (sections.map { it.key } to emptyList())
        val kept = ArrayList<String>()
        val dropped = ArrayList<String>()
        val sb = StringBuilder()
        if (prefix.length >= target) {
            sb.append(if (target <= 1) "…" else prefix.take(target - 1) + "…")
            sections.forEach { dropped += it.key }
            return sb.toString() to (kept to dropped)
        }
        sb.append(prefix)
        for ((idx, section) in sections.withIndex()) {
            val sep = if (sb.endsWith("\n")) "" else "\n"
            val cost = sep.length + section.text.length
            if (sb.length + cost <= target) {
                sb.append(sep).append(section.text)
                kept += section.key
            } else if (kept.isEmpty() && target - sb.length > 3) {
                // 至少保留首个块的部分摘要（块边界/尾部省略），不整成员丢弃。
                val avail = target - sb.length - sep.length
                if (avail > 1) {
                    sb.append(sep).append(section.text.take(avail - 1)).append("…")
                    kept += section.key
                } else {
                    dropped += section.key
                }
                sections.drop(idx + 1).forEach { dropped += it.key }
                break
            } else {
                dropped += section.key
            }
        }
        return sb.toString() to (kept to dropped)
    }

    fun build(
        members: List<PersonaContext>,
        maxChars: Int,
        minPerMemberChars: Int = DEFAULT_MIN_PER_MEMBER_CHARS,
        memberNames: Map<String, String> = emptyMap(),
        transform: (String) -> String = { it },
    ): MemberResult {
        val ordered = members.filter { it.characterId.isNotBlank() }.sortedWith(compareBy({ it.characterId }, { it.turnId }))
        if (ordered.isEmpty()) {
            return MemberResult("", GroupMemberBudgetReport(maxChars.coerceAtLeast(0), 0, 0, 0, 0, 0, GroupMemberBudgetReport.REASON_WITHIN_BUDGET))
        }
        val drafts = ArrayList<MemberDraft>()
        val seen = HashSet<String>()
        for (ctx in ordered) {
            if (!seen.add(ctx.characterId)) continue
            val name = memberNames[ctx.characterId]?.lineSequence()?.firstOrNull()?.trim()?.take(32).orEmpty()
            val prefix = "成员 ${ctx.characterId}：" + (if (name.isBlank()) "" else transform(name)) + "\n"
            val sections = sectionsOf(ctx, transform)
            if (sections.isEmpty()) continue
            drafts += MemberDraft(ctx, prefix, sections, blockOf(prefix, sections))
        }
        if (drafts.isEmpty()) {
            return MemberResult("", GroupMemberBudgetReport(maxChars.coerceAtLeast(0), 0, 0, 0, 0, 0, GroupMemberBudgetReport.REASON_WITHIN_BUDGET))
        }
        val header = transform(HEADER)
        val fullText = header + "\n" + drafts.joinToString("\n\n") { it.rawBlock }
        val rawLen = fullText.length
        if (maxChars <= 0) {
            val rep = GroupMemberBudgetReport(
                budgetChars = maxChars.coerceAtLeast(0), headerChars = 0, memberCount = drafts.size,
                rawChars = rawLen, finalChars = 0, trimmedChars = rawLen,
                reason = GroupMemberBudgetReport.REASON_TOTAL_BELOW_MINIMUM,
                members = drafts.map {
                    GroupMemberReport(it.ctx.characterId, it.rawBlock.length, 0, emptyList(), it.sections.map { s -> s.key }, GroupMemberReport.STATUS_MIN_ONLY, GroupMemberBudgetReport.REASON_TOTAL_BELOW_MINIMUM)
                },
            )
            return MemberResult("", rep)
        }
        if (rawLen <= maxChars) {
            val rep = GroupMemberBudgetReport(
                budgetChars = maxChars, headerChars = header.length, memberCount = drafts.size,
                rawChars = rawLen, finalChars = rawLen, trimmedChars = 0,
                reason = GroupMemberBudgetReport.REASON_WITHIN_BUDGET,
                members = drafts.map {
                    GroupMemberReport(it.ctx.characterId, it.rawBlock.length, it.rawBlock.length, it.sections.map { s -> s.key }, emptyList(), GroupMemberReport.STATUS_FULL)
                },
            )
            return MemberResult(fullText, rep)
        }

        // 超预算：header + 成员块（含成员间隔）；极端情况下 header 自身超预算时截断 header。
        val headerOut = if (header.length + 2 > maxChars) PersonaContextRenderer.truncate(header, maxChars) else header
        val sepBudget = 2 * (drafts.size - 1)
        val contentBudget = (maxChars - headerOut.length - 1 - sepBudget).coerceAtLeast(0)
        val n = drafts.size
        val fullLens = drafts.map { it.rawBlock.length }
        var belowMinimum = false
        // 1) 每个成员最低预算：min(full, minPerMemberChars)；若总和超可用预算 → 均分硬下限。
        var targets = IntArray(n) { minOf(fullLens[it], minPerMemberChars.coerceAtLeast(1)) }
        if (targets.sum() > contentBudget) {
            belowMinimum = true
            val floor = contentBudget / n
            targets = IntArray(n) { minOf(fullLens[it], maxOf(0, floor)) }
        }
        val texts = Array(n) { i -> cutToBudget(drafts[i].prefix, drafts[i].sections, targets[i]).first }
        val keptBlocks = Array(n) { i -> cutToBudget(drafts[i].prefix, drafts[i].sections, targets[i]).second.first }
        val droppedBlocks = Array(n) { i -> cutToBudget(drafts[i].prefix, drafts[i].sections, targets[i]).second.second.toMutableList() }
        // 2) 剩余预算按固定块优先级轮转分配整块（同一块对每个成员依次尝试）。
        var remaining = contentBudget - texts.sumOf { it.length }
        if (remaining > 0) {
            var changed = true
            while (changed && remaining > 0) {
                changed = false
                for (i in 0 until n) {
                    if (droppedBlocks[i].isEmpty()) continue
                    val nextKey = droppedBlocks[i].first()
                    val sec = drafts[i].sections.firstOrNull { it.key == nextKey } ?: continue
                    val current = texts[i]
                    val sep = if (current.endsWith("\n")) "" else "\n"
                    val cost = sep.length + sec.text.length
                    if (cost <= remaining) {
                        texts[i] = current + sep + sec.text
                        keptBlocks[i] = keptBlocks[i] + nextKey
                        droppedBlocks[i].removeAt(0)
                        remaining -= cost
                        changed = true
                    }
                }
            }
        }
        val memberTexts = texts.mapIndexed { i, t -> if (t.isEmpty()) "" else t }.filter { it.isNotEmpty() }
        val finalText = (headerOut + "\n" + memberTexts.joinToString("\n\n")).take(maxChars)
        val membersReport = drafts.mapIndexed { i, d ->
            val finalLen = texts[i].length
            val status = when {
                keptBlocks[i].size == d.sections.size && finalLen == d.rawBlock.length -> GroupMemberReport.STATUS_FULL
                keptBlocks[i].isEmpty() -> GroupMemberReport.STATUS_MIN_ONLY
                else -> GroupMemberReport.STATUS_TRUNCATED
            }
            GroupMemberReport(
                characterId = d.ctx.characterId,
                rawChars = d.rawBlock.length,
                finalChars = finalLen,
                keptBlocks = keptBlocks[i],
                droppedBlocks = droppedBlocks[i],
                status = status,
                reason = when {
                    belowMinimum -> GroupMemberBudgetReport.REASON_TOTAL_BELOW_MINIMUM
                    droppedBlocks[i].isEmpty() -> null
                    else -> GroupMemberBudgetReport.REASON_MEMBER_BUDGET_APPLIED
                },
            )
        }
        val report = GroupMemberBudgetReport(
            budgetChars = maxChars,
            headerChars = headerOut.length,
            memberCount = drafts.size,
            rawChars = rawLen,
            finalChars = finalText.length,
            trimmedChars = rawLen - finalText.length,
            reason = if (belowMinimum) GroupMemberBudgetReport.REASON_TOTAL_BELOW_MINIMUM else GroupMemberBudgetReport.REASON_MEMBER_BUDGET_APPLIED,
            members = membersReport,
        )
        return MemberResult(finalText, report)
    }
}
