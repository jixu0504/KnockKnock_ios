package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.domain.persona.MoodLabel
import com.rhodes.privatechat.shared.domain.persona.MoodPresentation
import com.rhodes.privatechat.shared.domain.persona.MoodState
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 0.7.1 人格状态桥（P4：只读展示 + 总开关）。
 *
 * - [overview]：读 `operator_state` + `operators`，给「有情绪（moodLabel != calm 或 moodTab == 1）」的角色
 *   产出 JSON 数组字符串（每条：operatorId / name / mood 中文名 / cause / tab / relation）；
 *   没有这样的角色返回 `"[]"`。失败回调 `(null, errorMessage)`。
 * - [isEnabled] / [setEnabled]：读写 `settings.personaSystemEnabled`（`persona_system_enabled`）。
 *
 * 纪律（同 ios-bridge-spec.md）：只导出简单类型；回调一律 Main 队列；错误经第二参数回传。
 * 注意：不引用 operator_traits（P3 并行新增，避免编译耦合）。
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "PersonaBridge")
class PersonaBridge internal constructor(
    private val dbWrapper: DatabaseWrapper,
    private val settings: SettingsRepository,
    private val chatRepo: ChatRepository,
    private val workScope: CoroutineScope,
    private val mainScope: CoroutineScope,
) {
    private val db get() = dbWrapper.database

    /** 人格状态概览（JSON 数组字符串；无情绪角色返回 "[]"）。 */
    fun overview(onResult: (String?, String?) -> Unit) {
        workScope.launch {
            try {
                val json = overviewJson()
                mainScope.launch { onResult(json, null) }
            } catch (t: Throwable) {
                mainScope.launch { onResult(null, t.message ?: "人格状态读取失败") }
            }
        }
    }

    /** 总开关当前值。 */
    fun isEnabled(onResult: (Boolean, String?) -> Unit) {
        workScope.launch {
            try {
                val enabled = settings.personaSystemEnabled
                mainScope.launch { onResult(enabled, null) }
            } catch (t: Throwable) {
                mainScope.launch { onResult(false, t.message ?: "人格开关读取失败") }
            }
        }
    }

    /** 写总开关：成功回调 null，失败回调错误文案。 */
    fun setEnabled(enabled: Boolean, onResult: (String?) -> Unit) {
        workScope.launch {
            try {
                settings.personaSystemEnabled = enabled
                mainScope.launch { onResult(null) }
            } catch (t: Throwable) {
                mainScope.launch { onResult(t.message ?: "人格开关保存失败") }
            }
        }
    }

    private fun overviewJson(): String {
        val states = db.operatorStateQueries.selectAllStates().executeAsList()
            .filter { it.moodLabel.trim().lowercase() != MoodLabel.CALM.wire || it.moodTab != 0L }
            .sortedByDescending { it.updatedAt }
        if (states.isEmpty()) return "[]"

        val operators = db.operatorsQueries.getAllOperators {
                id, name, _, _, _, _, _, _, _, _, _, _, _, userRelation, _, _, _, _, _, _, _, _ ->
            PersonaOperator(id = id, name = name, userRelation = userRelation)
        }.executeAsList().associateBy { it.id }

        val array = buildJsonArray {
            states.forEach { state ->
                val op = operators[state.operatorId]
                val label = MoodLabel.fromWire(state.moodLabel) ?: MoodLabel.CALM
                add(
                    buildJsonObject {
                        put("operatorId", state.operatorId)
                        put("name", op?.name?.takeIf { it.isNotBlank() } ?: state.operatorId)
                        put("mood", MoodPresentation.moodText(label))
                        put("cause", state.moodCause)
                        put("tab", state.moodTab != 0L)
                        put("relation", op?.userRelation.orEmpty())
                        put(
                            "tension",
                            MoodPresentation.tensionText(
                                MoodState(
                                    operatorId = state.operatorId,
                                    label = label,
                                    intensity = state.moodIntensity.toInt(),
                                    cause = state.moodCause,
                                    tab = state.moodTab != 0L,
                                ),
                            ),
                        )
                    },
                )
            }
        }
        return array.toString()
    }

    private data class PersonaOperator(val id: String, val name: String, val userRelation: String)
}
