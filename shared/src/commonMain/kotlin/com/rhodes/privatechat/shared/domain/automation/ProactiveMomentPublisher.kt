package com.rhodes.privatechat.shared.domain.automation

/**
 * 「每日固定动态」的发布端口（H4 补齐）。
 *
 * 计划器会为每位有动态权限的角色排 `kind = moment` 条目；此前投递执行器只处理私聊，
 * 导致「自动内容开启后没有动态」。此端口把「生成并发布一条角色动态」交给平台层
 * （iOS 侧 = MomentsBridge + A7 的 moment 生成链路，含 PLF 与长度档位）。
 */
fun interface ProactiveMomentPublisher {
    /**
     * 生成并发布一条该角色的动态。
     * @return 新动态 id（>0）；失败返回 0 或抛异常（由调用方归类为 Retryable/Fatal）。
     */
    suspend fun publish(operatorId: String, nowMs: Long): Long
}
