package com.rhodes.privatechat.shared.prompt.contract

import com.rhodes.privatechat.shared.model.OfflineModeResponse

/**
 * 把新的 [ParsedOutput] 适配到旧业务响应模型 [OfflineModeResponse]（不修改旧模型定义）。
 *
 * 映射（私聊）：
 * - 状态 → state；心情 → emotion；位置 → location
 * - 【本轮简述】（legacy，仅 4 字段旧格式有）→ continuity；新协议没有该字段时 continuity 留空
 * - 用户本轮作用 → turnUserType；本轮承接 → turnAnchor；本轮新增推进 → turnAdvance
 * - 主线状态 → turnStatus；未收束事项 → turnUnresolved
 *
 * 兼容限制（当前旧业务模型 OfflineModeResponse 没有「当前主线」字段）：
 * - 新协议的【当前主线】【本轮承接】【本轮新增推进】等语义与旧 continuity（本轮简述）不同，
 *   因此 **不得** 用【当前主线】冒充 continuity；10 字段输出的 continuity 恒为 ""。
 * - 旧模型缺「当前主线」的落库字段，该值只在 ParsedOutput.fields 里可读；要保存它需要后续
 *   （非 M1）扩展 PrivateTurnState / 新表，属语义独立演进，不在本次改动内。
 * - 只在「字段确实存在或合同定义了默认值」时填值；4 字段旧输出缺失的新字段取安全默认（不明 / 继续 / 空）。
 */
object ParsedOutputAdapter {

    fun toOfflineModeResponse(parsed: ParsedOutput): OfflineModeResponse {
        return OfflineModeResponse(
            state = parsed.get(OutputContract.ID_STATE),
            emotion = parsed.get(OutputContract.ID_MOOD),
            location = parsed.get(OutputContract.ID_LOCATION),
            // 只认旧协议【本轮简述】；新协议没有该字段 → 留空（不得用 当前主线 冒充 continuity）
            continuity = parsed.get(OutputContract.ID_CONTINUITY_BRIEF),
            turnUserType = parsed.get(OutputContract.ID_USER_TURN_TYPE),
            turnAnchor = parsed.get(OutputContract.ID_TURN_ANCHOR),
            turnAdvance = parsed.get(OutputContract.ID_TURN_ADVANCE),
            turnStatus = parsed.get(OutputContract.ID_THREAD_STATUS),
            turnUnresolved = parsed.get(OutputContract.ID_TURN_UNRESOLVED),
        )
    }
}
