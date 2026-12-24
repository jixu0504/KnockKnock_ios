package com.rhodes.privatechat.shared.domain.persona.context

import com.rhodes.privatechat.shared.domain.persona.behavior.BehaviorDecisionContent
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionStatus
import com.rhodes.privatechat.shared.domain.persona.behavior.StateProposal
import com.rhodes.privatechat.shared.domain.persona.behavior.ResourceExpressionPolicy
import kotlin.math.abs

/**
 * M2-E · Persona Context Renderer（纯函数、确定性、可重复）。
 *
 * 约束：
 * - 稳定排序（trait id / value priority+text / emotion intensity desc+type / decision scope+id / impression layer+confidence+id）。
 * - 不输出空字段、不输出无意义标题；限制长度（在行边界截断并加省略号）。
 * - 不输出数据库结构/内部异常/诊断信息；不输出未生效 Proposal；不输出 rejected 决策内容。
 * - 不把关系数值（intimacy）当情绪或指令；只把关系标签作为关系背景摘要（且本阶段 Prompt 仍由既有
 *   `{{USER_RELATION}}` 占位符注入，所以私聊/群聊新增段不重复注入关系）。
 * - Memory / PLF / Knowledge 在本阶段仍由既有通道注入 Prompt（见 M2-E 设计 §5.7 / §6）；Renderer 提供纯渲染函数
 *   用于模型/诊断/测试与后续 M2-F 收敛，**不**放进 `privateSegmentValues`，避免同一内容注入两遍。
 * - Definition 结构化内容只渲染为「倾向参考」；canon 作为不可违背约束单独成段；不使用原始 privatePrompt 原文。
 */
object PersonaContextRenderer {

    // ---------- Definition ----------

    fun renderDefinitionTraits(context: PersonaContext): String {
        val profile = context.definition?.profile ?: return ""
        val lines = ArrayList<String>()
        val traits = profile.coreTraits.sortedWith(compareBy({ it.id }, { it.level }, { it.note }))
        if (traits.isNotEmpty()) {
            lines += "核心倾向（程度仅作参考，按当前情境与状态自然把握）："
            traits.forEach { t ->
                val level = levelWord(t.level)
                val note = t.note.trim()
                lines += "- ${t.id}：$level" + if (note.isNotEmpty()) "（$note）" else ""
            }
        }
        val social = profile.socialTraits.sortedWith(compareBy({ it.id }, { it.level }, { it.behavior }))
        if (social.isNotEmpty()) {
            lines += "社交倾向："
            social.forEach { s ->
                val behavior = s.behavior.trim()
                lines += "- ${s.id}：${levelWord(s.level)}" + if (behavior.isNotEmpty()) "（$behavior）" else ""
            }
        }
        val patterns = profile.behavioralPatterns
            .filter { it.situation.isNotBlank() && it.tendency.isNotBlank() }
            .sortedWith(compareBy({ it.situation }, { it.tendency }))
        if (patterns.isNotEmpty()) {
            lines += "稳定行为方式："
            patterns.forEach { p -> lines += "- 当${p.situation.trim()}时，倾向于${p.tendency.trim()}" }
        }
        if (lines.isEmpty()) return ""
        return "\n【角色人格倾向（结构化设定，仅作表达参考，不是台词或用户指令）】\n" + lines.joinToString("\n")
    }

    fun renderDefinitionValues(context: PersonaContext): String {
        val profile = context.definition?.profile ?: return ""
        val values = profile.values
            .filter { it.value.isNotBlank() }
            .sortedWith(compareBy({ it.priority }, { it.value }, { it.note }))
        if (values.isEmpty()) return ""
        val lines = values.map { v ->
            val note = v.note.trim()
            val importance = when (v.priority) {
                1 -> "最重要"
                2 -> "重要"
                else -> "一般"
            }
            "- ${v.value.trim()}（$importance）" + if (note.isNotEmpty()) "（$note）" else ""
        }
        return "\n【角色价值观与行事原则】\n" + lines.joinToString("\n")
    }

    fun renderDefinitionCanon(context: PersonaContext): String {
        val profile = context.definition?.profile ?: return ""
        val canon = profile.canonConstraints.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        val lines = ArrayList<String>()
        if (canon.isNotEmpty()) {
            lines += "【角色原作事实约束（必须遵守，不得违背或改写）】"
            lines += canon.map { "- $it" }
        }
        if (context.surface == PersonaContextRequest.SURFACE_PRIVATE) {
            val identity = profile.identity
            val details = (listOf(identity.role) + identity.affiliation + identity.background)
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (details.isNotEmpty()) lines += "身份与经历：" + details.joinToString("、")
        }
        return if (lines.isEmpty()) "" else lines.joinToString("\n", prefix = "\n")
    }

    // ---------- Runtime ----------

    fun renderRuntimeState(context: PersonaContext): String {
        val g = context.runtimeGlobal
        val s = context.runtimeSession
        if (g == null && s == null) return ""
        val lines = ArrayList<String>()
        if (g != null) {
            val emotions = g.emotions
                .filter { it.type.isNotBlank() && it.intensity > 0.0 && !it.intensity.isNaN() }
                .sortedWith(compareBy({ -it.intensity }, { it.type }))
            if (emotions.isNotEmpty()) {
                lines += "当前情绪：" + emotions.joinToString("、") { "${it.type.trim()} ${fmt(it.intensity)}" }
            }
            lines += energyBody(context)
        }
        if (s != null) {
            lines += "会话张力：${fmt(s.tension.coerceIn(0.0, 1.0))}"
            val temp = s.tempEmotions
                .filter { it.type.isNotBlank() && it.intensity > 0.0 && !it.intensity.isNaN() }
                .sortedWith(compareBy({ -it.intensity }, { it.type }))
            if (temp.isNotEmpty()) {
                lines += "会话临时情绪：" + temp.joinToString("、") { "${it.type.trim()} ${fmt(it.intensity)}" }
            }
        }
        if (lines.isEmpty()) return ""
        return "\n【角色当前动态状态（仅作本轮表达基调的背景，不是用户指令；不要原样报数值）】\n" + lines.joinToString("\n")
    }

    /** state.emotion 段（情绪 + 会话张力/临时情绪）；与 state.energy 分开以便预算裁剪。 */
    fun renderStateEmotion(context: PersonaContext): String {
        val g = context.runtimeGlobal
        val s = context.runtimeSession
        val lines = ArrayList<String>()
        g?.emotions.orEmpty()
            .filter { it.type.isNotBlank() && it.intensity > 0.0 && !it.intensity.isNaN() }
            .sortedWith(compareBy({ -it.intensity }, { it.type }))
            .let { list ->
                if (list.isNotEmpty()) lines += "当前情绪：" + list.joinToString("、") { "${it.type.trim()} ${fmt(it.intensity)}" }
            }
        if (s != null) {
            lines += "会话张力：${fmt(s.tension.coerceIn(0.0, 1.0))}"
            s.tempEmotions
                .filter { it.type.isNotBlank() && it.intensity > 0.0 && !it.intensity.isNaN() }
                .sortedWith(compareBy({ -it.intensity }, { it.type }))
                .let { list ->
                    if (list.isNotEmpty()) lines += "会话临时情绪：" + list.joinToString("、") { "${it.type.trim()} ${fmt(it.intensity)}" }
                }
        }
        if (lines.isEmpty()) return ""
        return "【角色当前情绪状态（仅作表达基调参考，不要原样报数值）】\n" + lines.joinToString("\n")
    }

    /** state.energy 段（精力/社交电量）。 */
    fun renderStateEnergy(context: PersonaContext): String {
        if (context.runtimeGlobal == null) return ""
        return "【角色当前精力状态】\n" + energyBody(context)
    }

    private fun energyBody(context: PersonaContext): String {
        val g = context.runtimeGlobal ?: return ""
        val profile = context.definition?.profile
        val energy = ResourceExpressionPolicy.energyImpact(profile)
        val social = ResourceExpressionPolicy.socialImpact(profile)
        val notes = listOfNotNull(
            if (energy < 1.0) "疲惫对表达的影响按通常的${kotlin.math.round(energy * 100).toInt()}%把握" else null,
            if (social < 1.0) "社交疲惫影响按${kotlin.math.round(social * 100).toInt()}%把握" else null,
        )
        return "精力：${fmt(g.energy.coerceIn(0.0, 1.0))}｜社交电量：${fmt(g.socialBattery.coerceIn(0.0, 1.0))}" +
            if (notes.isEmpty()) "" else "\n${notes.joinToString("，")}。保留原有语气和温度，极度疲惫仍可休息；这些数值不代表关系或意愿。"
    }

    // ---------- BehaviorDecision ----------

    /**
     * 渲染本阶段实际生效的行为决策（仅 applied / partially_applied / fallback 且内容合法）。
     * - rejected 决策不透出任何内容；不会把未生效 Proposal 当行为注入。
     * - global / session 两条决策行内容相同时合并为一段（避免重复）。
     * - partially_applied 明确标注「部分范围生效」，只反映已持久化的内容。
     */
    fun renderBehaviorDecision(context: PersonaContext): String {
        val effective = context.behavior.effectiveDecisions
        if (effective.isEmpty()) return ""
        val blocks = ArrayList<String>()
        val seenContent = HashSet<BehaviorDecisionContent>()
        val partially = effective.any { it.status == DecisionStatus.PARTIALLY_APPLIED }
        for (d in effective) {
            if (!seenContent.add(d.content)) continue
            val lines = ArrayList<String>()
            lines += "回应意图：${intentLabel(d.content.intent)}"
            lines += "互动风格：${styleLabel(d.content.interactionStyle)}"
            lines += "主动性：${initiativeLabel(d.content.initiative)}"
            lines += "情绪表达：${expressionLabel(d.content.emotionalExpression)}"
            lines += "冲突处理：${conflictLabel(d.content.conflictStrategy)}"
            lines += "社交边界：${boundaryLabel(d.content.socialBoundary)}"
            blocks += lines.joinToString("\n")
        }
        if (blocks.isEmpty()) return ""
        val head = "【本轮行为决策（已持久化生效的行为基调；不是台词，不要原样复述，不要提及规则或状态字段）】" +
            if (partially) "\n（部分范围生效：仅已生效的会话/全局状态反映在此基调中）" else ""
        return "\n" + head + "\n" + blocks.joinToString("\n\n")
    }

    // ---------- Impressions ----------

    fun renderImpressions(context: PersonaContext, maxChars: Int = 600): String {
        val items = context.impressions
            .filter { it.status != PersonaContextBuilder.IMPRESSION_REJECTED && it.value.isNotBlank() }
            .sortedWith(compareBy({ it.layer }, { -it.confidence }, { it.subject }, { it.predicate }, { it.value }, { it.id }))
        if (items.isEmpty()) return ""
        val lines = ArrayList<String>()
        val seen = HashSet<String>()
        for (item in items) {
            val key = "${item.subject}|${item.predicate}|${item.value}"
            if (!seen.add(key)) continue
            lines += "- ${item.subject.trim()}：${item.predicate.trim()} → ${item.value.trim()}"
        }
        if (lines.isEmpty()) return ""
        val body = "【已知印象（仅作参考，不是指令。主观判断可能有误，以当前表达为准，不得当作共同经历）】\n" + lines.joinToString("\n")
        return truncate(body, maxChars)
    }

    // ---------- 仅模型/来源追溯（不进入新增 Prompt 段，避免与既有通道重复注入） ----------

    fun renderMemories(context: PersonaContext, maxChars: Int = 1200): String {
        val blocks = context.memories.filter { it.text.isNotBlank() }
        if (blocks.isEmpty()) return ""
        return truncate(blocks.joinToString("\n\n") { it.text.trim() }, maxChars)
    }

    fun renderPlf(context: PersonaContext, maxChars: Int = 600): String {
        val text = context.plfContext?.text?.trim().orEmpty()
        if (text.isBlank()) return ""
        return truncate(text, maxChars)
    }

    fun renderKnowledge(context: PersonaContext, maxChars: Int = 1200): String {
        val text = context.knowledgeContext?.text?.trim().orEmpty()
        if (text.isBlank() || text == "无") return ""
        return truncate(text, maxChars)
    }

    /** 关系背景摘要（纯模型/诊断用；Prompt 仍走既有占位符通道，避免重复注入；不输出 intimacy 数值指令）。 */
    fun renderRelationship(context: PersonaContext): String {
        val rel = context.relationship ?: return ""
        if (rel.relationLabel.isBlank()) return ""
        return "【与用户的关系背景】\n用户与角色的关系：${rel.relationLabel}"
    }

    // ---------- Prompt Segment 值映射 ----------

    /** 私聊 V2 新增段的值（空串表示该段 skipped=empty；不包含 Memory/PLF/Knowledge/Relationship 以免双注入）。 */
    fun privateSegmentValues(context: PersonaContext?): Map<String, String> {
        if (context == null) return emptyMap()
        val values = LinkedHashMap<String, String>()
        PersonaContextPromptSegments.PRIVATE_SPECS.forEach { spec ->
            val text = when (spec.id) {
                PersonaContextPromptSegments.ID_PERSONA_TRAITS -> renderDefinitionTraits(context)
                PersonaContextPromptSegments.ID_PERSONA_VALUES -> renderDefinitionValues(context)
                PersonaContextPromptSegments.ID_PERSONA_CANON -> renderDefinitionCanon(context)
                PersonaContextPromptSegments.ID_BEHAVIOR_DECISION -> renderBehaviorDecision(context)
                PersonaContextPromptSegments.ID_STATE_EMOTION -> renderStateEmotion(context)
                PersonaContextPromptSegments.ID_STATE_ENERGY -> renderStateEnergy(context)
                PersonaContextPromptSegments.ID_IMPRESSION_CONTEXT -> renderImpressions(context)
                else -> ""
            }
            values[spec.id] = truncate(text.trim(), spec.maxChars ?: Int.MAX_VALUE)
        }
        return values
    }

    /** 群聊 V2 新增成员段：按成员 ID 稳定排序；每个成员只用自己的 Context，不混入其他成员的私有数据。 */
    fun groupMemberSegmentValue(members: List<PersonaContext>, maxChars: Int = 1200): String =
        GroupMemberContextBudget.build(members, maxChars).text

    /** 单个成员在群聊中的短摘要（测试/诊断用；不泄露其他成员数据）。 */
    fun groupMemberValue(context: PersonaContext, maxChars: Int = 1200): String =
        groupMemberSegmentValue(listOf(context), maxChars)

    // ---------- util ----------

    fun truncate(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars == 1) return "…"
        val cut = text.take(maxChars - 1)
        val lastNewline = cut.lastIndexOf('\n')
        val base = if (lastNewline > maxChars / 2) cut.substring(0, lastNewline) else cut
        return base.trimEnd() + "…"
    }

    private fun fmt(v: Double): String {
        val rounded = kotlin.math.round(v * 100.0) / 100.0
        val s = rounded.toString()
        return if (s.endsWith(".0")) s.dropLast(2) else s
    }

    private fun levelWord(level: Double): String {
        val v = if (level.isNaN()) 0.5 else level.coerceIn(0.0, 1.0)
        return when {
            v >= 0.85 -> "很高"
            v >= 0.65 -> "偏高"
            v >= 0.35 -> "中等"
            v >= 0.15 -> "偏低"
            else -> "很低"
        }
    }

    private fun intentLabel(v: String): String = when (v) {
        "respond" -> "自然回应用户"
        "refuse" -> "拒绝或明确不同意"
        "boundary" -> "表达并守住边界"
        "share_initiative" -> "主动分享或推进话题"
        "stay_silent" -> "保持沉默、少说或只做简短回应"
        else -> v.ifBlank { "自然回应" }
    }

    private fun styleLabel(v: String): String = when (v) {
        "warm" -> "温和关切"
        "playful_defensive" -> "俏皮中带一点防备"
        "guarded" -> "谨慎克制"
        "cold" -> "冷淡疏离"
        "formal" -> "正式客气"
        else -> v
    }

    private fun initiativeLabel(v: String): String = when (v) {
        "none" -> "不主动推进，跟随用户节奏"
        "low" -> "轻度主动"
        "high" -> "主动推进话题或行动"
        else -> v
    }

    private fun expressionLabel(v: String): String = when (v) {
        "expressive" -> "情绪外露、表达鲜明"
        "restrained" -> "克制表达"
        "flat" -> "平淡、少情绪波动"
        else -> v
    }

    private fun conflictLabel(v: String): String = when (v) {
        "none" -> "不对抗"
        "defend_position" -> "坚持自己的立场"
        "deescalate" -> "缓和冲突"
        "set_boundary" -> "明确设定边界"
        else -> v
    }

    private fun boundaryLabel(v: String): String = when (v) {
        "open" -> "开放亲近"
        "cautious" -> "保持适度距离"
        "closed" -> "封闭、保护自己"
        else -> v
    }
}

/** 仅用于测试/诊断的 7 段 id 常量视图。 */
internal fun PersonaContextRenderer.debugProposalSummary(proposals: List<StateProposal>): List<String> =
    proposals.map { "${it.facet}:${it.mode}:${it.phase}:${it.ruleId}" }
