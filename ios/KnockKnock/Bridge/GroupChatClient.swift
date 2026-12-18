//
//  GroupChatClient.swift
//  T43 群聊桥的 Swift 包装（独立文件，遵循 ios-bridge-spec 纪律：
//  Kotlin 类型只在本文件内出现，SwiftUI 只接触 struct / async 方法 / GroupSendHandle）。
//
//  对应 shared 侧 `GroupChatBridge`（群列表 / 群详情+成员 / 群消息分页 / 真实
//  GroupChatEngine 发送 / 自动互动开关 / 分段撤回 / 重试 / 新建群聊）。
//
//  回调语义：`async -> Result` 或 `async -> String?`（nil = 成功，非 nil = 中文错误）。
//

import Foundation
import Shared

// MARK: - Swift 侧数据模型（与 Shared DTO 一一对应）

/// 群列表行（真实 chat_sessions：operatorId LIKE 'group_%'）
struct GroupItem: Identifiable, Hashable {
    let sessionId: String
    let name: String
    let memberCount: Int
    let mutedCount: Int
    let lastMessage: String
    let lastTime: Int64
    let unreadCount: Int
    let isPinned: Bool
    let mode: String
    let autoEnabled: Bool
    let autoStatus: String

    var id: String { sessionId }

    init(dto: GroupSummaryDto) {
        sessionId = dto.sessionId
        name = dto.name
        memberCount = Int(dto.memberCount)
        mutedCount = Int(dto.mutedCount)
        lastMessage = dto.lastMessage
        lastTime = dto.lastTime
        unreadCount = Int(dto.unreadCount)
        isPinned = dto.isPinned
        mode = dto.mode
        autoEnabled = dto.autoEnabled
        autoStatus = dto.autoStatus
    }

    var memberCountText: String { "\(memberCount) 位成员" }

    var lastTimeText: String {
        guard lastTime > 0 else { return "" }
        let seconds = lastTime > 10_000_000_000 ? Double(lastTime) / 1000 : Double(lastTime)
        let date = Date(timeIntervalSince1970: seconds)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.dateFormat = Calendar.current.isDateInToday(date) ? "HH:mm" : "M/d"
        return formatter.string(from: date)
    }

    var modeText: String {
        switch mode.lowercased() {
        case "online", "": return "在线"
        case "offline": return "面对面"
        case "director": return "导演"
        default: return mode
        }
    }
}

/// 群成员（禁言 = Android 群聊唯一成员权限维度）
struct GroupMemberItem: Identifiable, Hashable {
    let id: String
    let name: String
    let title: String
    let avatarId: String
    let isMuted: Bool
    let isResolved: Bool
    let permissionText: String

    init(dto: GroupMemberDto) {
        id = dto.id
        name = dto.name
        title = dto.title
        avatarId = dto.avatarId
        isMuted = dto.isMuted
        isResolved = dto.isResolved
        permissionText = dto.permissionText
    }
}

/// 群详情 + 成员名册 + 自动互动开关状态
struct GroupDetailItem: Hashable {
    let sessionId: String
    let name: String
    let avatarId: String
    let mode: String
    let rules: String
    let memberCount: Int
    let mutedCount: Int
    let members: [GroupMemberItem]
    let lastMessage: String
    let lastTime: Int64
    let unreadCount: Int
    let isPinned: Bool
    let autoEnabled: Bool
    let autoMasterEnabled: Bool
    let autoStatus: String
    let autoMaxRounds: Int

    init(dto: GroupDetailDto) {
        sessionId = dto.sessionId
        name = dto.name
        avatarId = dto.avatarId
        mode = dto.mode
        rules = dto.rules
        memberCount = Int(dto.memberCount)
        mutedCount = Int(dto.mutedCount)
        members = dto.members.map(GroupMemberItem.init(dto:))
        lastMessage = dto.lastMessage
        lastTime = dto.lastTime
        unreadCount = Int(dto.unreadCount)
        isPinned = dto.isPinned
        autoEnabled = dto.autoEnabled
        autoMasterEnabled = dto.autoMasterEnabled
        autoStatus = dto.autoStatus
        autoMaxRounds = Int(dto.autoMaxRounds)
    }

    var modeText: String {
        switch mode.lowercased() {
        case "online", "": return "在线群聊"
        case "offline": return "面对面群聊"
        case "director": return "导演模式"
        default: return mode
        }
    }
}

/// 0.4.3 R4：临时群聊列表行（真实 chat_sessions：`operatorId/id LIKE 'tmpgroup_%'`）。
///
/// 与 `GroupItem` 独立：临时群**不进** `listGroups()`，只在 `listTempGroups()`；
/// 字段来自 shared `TempGroupSummaryDto`（锚点 = `members` 首位，场景 = `rules`，模式恒 director）。
struct TempGroupItem: Identifiable, Hashable {
    let sessionId: String
    let name: String
    /// 同行角色（用户当前与之在一起）
    let anchorOperatorId: String
    let anchorName: String
    let memberIdsCsv: String
    let memberCount: Int
    let memberNames: [String]
    /// 相遇场景（`chat_sessions.rules`，创建时写入）
    let sceneText: String
    let lastMessage: String
    let lastTime: Int64
    let unreadCount: Int
    let isPinned: Bool
    let mode: String

    var id: String { sessionId }

    init(dto: TempGroupSummaryDto) {
        sessionId = dto.sessionId
        name = dto.name
        anchorOperatorId = dto.anchorOperatorId
        anchorName = dto.anchorName
        memberIdsCsv = dto.memberIdsCsv
        memberCount = Int(dto.memberCount)
        memberNames = dto.memberNames
        sceneText = dto.sceneText
        lastMessage = dto.lastMessage
        lastTime = dto.lastTime
        unreadCount = Int(dto.unreadCount)
        isPinned = dto.isPinned
        mode = dto.mode
    }

    /// 成员名册（0.4.3 修正：成员一视同仁，不再标注「同行」；锚点仅作 members 首位存储细节）。
    var memberNamesText: String {
        guard !memberNames.isEmpty else { return "\(memberCount) 位成员" }
        return memberNames.joined(separator: " · ")
    }

    /// 场景摘要（单行，最多 24 字；空则退化为「未写场景」）。
    var sceneSummary: String {
        let trimmed = sceneText
            .replacingOccurrences(of: "\n", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "未写场景" }
        return trimmed.count > 24 ? String(trimmed.prefix(24)) + "…" : trimmed
    }

    /// 卡片副标题：成员 + 场景 + 最后消息（最有辨识度的信息优先）。
    var subtitleText: String {
        let last = lastMessage
            .replacingOccurrences(of: "\n", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return [
            memberNamesText,
            "「\(sceneSummary)」",
            last.isEmpty ? "（暂无对白）" : last,
        ].joined(separator: " · ")
    }

    var lastTimeText: String {
        guard lastTime > 0 else { return "" }
        let seconds = lastTime > 10_000_000_000 ? Double(lastTime) / 1000 : Double(lastTime)
        let date = Date(timeIntervalSince1970: seconds)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.dateFormat = Calendar.current.isDateInToday(date) ? "HH:mm" : "M/d"
        return formatter.string(from: date)
    }
}

/// 群消息的一个发言段（AI 行按发言人拆分）
struct GroupMessageSegmentItem: Identifiable, Hashable {
    let index: Int
    let speakerName: String
    let speakerId: String
    let avatarId: String
    let text: String
    let emotion: String
    let isNarration: Bool
    let isRecalled: Bool

    /// 稳定 id：同一消息内的段序号（消息 id 由上层 Message 提供）
    var id: Int { index }
}

/// 群消息行（一条 chat_messages 行；ai_json 行含多段）
struct GroupMessageItem: Identifiable, Hashable {
    let id: Int64
    let sessionId: String
    let senderName: String
    let isMe: Bool
    let type: String
    let text: String
    let imageId: String
    let timePayload: String
    let timestamp: Int64
    let mode: String
    let isRecalled: Bool
    let segments: [GroupMessageSegmentItem]

    init(dto: GroupMessageDto) {
        id = dto.id
        sessionId = dto.sessionId
        senderName = dto.senderName
        isMe = dto.isMe
        type = dto.type
        text = dto.text
        imageId = dto.imageId
        timePayload = dto.timePayload
        timestamp = dto.timestamp
        mode = dto.mode
        isRecalled = dto.isRecalled
        segments = dto.segments.map { segment in
            GroupMessageSegmentItem(
                index: Int(segment.index),
                speakerName: segment.speakerName,
                speakerId: segment.speakerId,
                avatarId: segment.avatarId,
                text: segment.text,
                emotion: segment.emotion,
                isNarration: segment.isNarration,
                isRecalled: segment.isRecalled
            )
        }
    }

    var createdAt: Date { Date(timeIntervalSince1970: Double(timestamp) / 1000.0) }
    var isSystem: Bool { type == "system" }
    var isSendFailed: Bool { type == "send_failed" || type == "gift_reply_failed" }
    var isAI: Bool { type == "ai_json" }
    var isImage: Bool { type == "image" }
}

struct GroupMessagePage: Hashable {
    let items: [GroupMessageItem]
    let hasMore: Bool
    let nextBeforeId: Int64
    let totalCount: Int
}

/// 群聊发送结果
struct GroupSendResultItem {
    let ok: Bool
    let userMessageId: Int64
    let aiMessageId: Int64
    let text: String
    let speakersCsv: String
    let narrationCount: Int
    let error: String
    let isDemo: Bool
}

/// 发送句柄（对上层隐藏 Kotlin IosCancellable）
final class GroupSendHandle {
    private let cancellable: IosCancellable
    init(cancellable: IosCancellable) { self.cancellable = cancellable }
    func cancel() { cancellable.cancel() }
}

// MARK: - AppGraphClient 群聊扩展

@MainActor
extension AppGraphClient {
    // MARK: 列表 / 详情 / 成员

    /// 诊断（0.4.3 验收）：最近一次临时群回合实际注入的「成员私聊背景」原文。
    func debugLastTempGroupPrivateContext() -> String {
        groupBridge.debugLastTempGroupPrivateContext()
    }

    func loadGroupKnowledge(sessionId: String) async -> Result<[String], BridgeError> {
        await withCheckedContinuation { continuation in
            groupBridge.loadGroupKnowledge(sessionId: sessionId) { ids, error in
                if let ids { continuation.resume(returning: .success(ids)) }
                else { continuation.resume(returning: .failure(BridgeError(message: error ?? "无法读取授权"))) }
            }
        }
    }

    func saveGroupKnowledge(sessionId: String, bookIds: [String]) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.saveGroupKnowledge(sessionId: sessionId, bookIds: bookIds) {
                continuation.resume(returning: $0)
            }
        }
    }

    func loadGroups() async -> Result<[GroupItem], BridgeError> {
        await withCheckedContinuation { continuation in
            groupBridge.listGroups { dtos, error in
                assertMainQueue("groups.list")
                if let error {
                    continuation.resume(returning: .failure(BridgeError(message: error)))
                } else {
                    continuation.resume(returning: .success(dtos.map(GroupItem.init(dto:))))
                }
            }
        }
    }

    func loadGroupDetail(sessionId: String) async -> Result<GroupDetailItem, BridgeError> {
        await withCheckedContinuation { continuation in
            groupBridge.groupDetail(sessionId: sessionId) { dto, error in
                assertMainQueue("groups.detail")
                if let error {
                    continuation.resume(returning: .failure(BridgeError(message: error)))
                } else if let dto {
                    continuation.resume(returning: .success(GroupDetailItem(dto: dto)))
                } else {
                    continuation.resume(returning: .failure(BridgeError(message: "群聊不存在")))
                }
            }
        }
    }

    // MARK: 分页

    func loadGroupMessagePage(
        sessionId: String,
        beforeId: Int64 = 0,
        limit: Int = 50
    ) async -> Result<GroupMessagePage, BridgeError> {
        await withCheckedContinuation { continuation in
            groupBridge.page(sessionId: sessionId, beforeId: beforeId, limit: Int32(limit)) { dto, error in
                assertMainQueue("groups.page")
                if let error {
                    continuation.resume(returning: .failure(BridgeError(message: error)))
                } else {
                    continuation.resume(
                        returning: .success(
                            GroupMessagePage(
                                items: dto.items.map(GroupMessageItem.init(dto:)),
                                hasMore: dto.hasMore,
                                nextBeforeId: dto.nextBeforeId,
                                totalCount: Int(dto.totalCount)
                            )
                        )
                    )
                }
            }
        }
    }

    // MARK: 发送 / 取消

    func sendGroupChat(
        sessionId: String,
        text: String,
        onDelta: @escaping (String) -> Void,
        onDone: @escaping (GroupSendResultItem) -> Void
    ) -> GroupSendHandle {
        let cancellable = groupBridge.send(
            sessionId: sessionId,
            text: text,
            onDelta: { delta in
                assertMainQueue("group.send.onDelta")
                onDelta(delta)
            },
            onDone: { dto in
                assertMainQueue("group.send.onDone")
                onDone(GroupSendResultItem(
                    ok: dto.ok,
                    userMessageId: dto.userMessageId,
                    aiMessageId: dto.aiMessageId,
                    text: dto.text,
                    speakersCsv: dto.speakersCsv,
                    narrationCount: Int(dto.narrationCount),
                    error: dto.error,
                    isDemo: dto.demo
                ))
            }
        )
        return GroupSendHandle(cancellable: cancellable)
    }

    func cancelGroupChat() { groupBridge.cancel() }

    /// 当前查看的群（未读自增排除当前群；进入/退出群聊页时更新）
    func setActiveGroup(sessionId: String) { groupBridge.setActiveGroup(sessionId: sessionId) }

    /// 撤回自己发的群消息（群聊无「对方」语义：从本机群记录移除 + 重算预览）。返回 nil = 成功。
    func recallGroupMessage(sessionId: String, messageId: Int64) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.recallGroupMessage(sessionId: sessionId, messageId: messageId) { error in
                assertMainQueue("groups.recall")
                continuation.resume(returning: error)
            }
        }
    }

    /// 本地删除群消息（不撤回语义）。返回 nil = 成功。
    func deleteGroupMessage(sessionId: String, messageId: Int64) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.deleteGroupMessage(sessionId: sessionId, messageId: messageId) { error in
                assertMainQueue("groups.delete")
                continuation.resume(returning: error)
            }
        }
    }

    /// 本地删除**任意发送者**的群消息（0.4.2：长按菜单对全部消息行开放「删除（本地）」）。
    /// 等价 shared 侧 `removeGroupMessage`：只删消息域（chat_messages / reply_turns / 显示事件），
    /// **不碰任何记忆表**；私聊 sessionId（非 `group_` 前缀）会被 shared 侧拒绝。返回 nil = 成功。
    func deleteGroupMessageAny(sessionId: String, messageId: Int64) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.deleteGroupMessageAny(sessionId: sessionId, messageId: messageId) { error in
                assertMainQueue("groups.deleteAny")
                continuation.resume(returning: error)
            }
        }
    }

    /// 清空某群聊的**全部聊天记录**（0.4.2「⋯ → 清空聊天记录」）。
    /// shared 侧强校验 `group_` 前缀（私聊 id 直接拒绝且零删除），只删消息域并重算会话预览，
    /// **记忆 / 印象 / 关系一行都不动**。返回 nil = 成功。
    func clearGroupMessages(sessionId: String) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.clearGroupMessages(sessionId: sessionId) { error in
                assertMainQueue("groups.clear")
                continuation.resume(returning: error)
            }
        }
    }

    /// 切换群聊模式（online/offline/director）：写 `chat_sessions.mode` 并失效群引擎缓存，
    /// 下一轮发送即按新模式规则组装提示词。返回 nil = 成功。
    func setGroupMode(sessionId: String, mode: String) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.setGroupMode(sessionId: sessionId, mode: mode) { error in
                assertMainQueue("groups.setMode")
                continuation.resume(returning: error)
            }
        }
    }

    func isGroupDemoMode() -> Bool { groupBridge.isDemoMode() }

    // MARK: 群操作

    /// 自动互动开关：回调更新后的状态文案（如「等待下一轮自动聊天（约N秒）」）。返回 nil = 成功。
    func setGroupAutoChat(sessionId: String, enabled: Bool) async -> Result<String, BridgeError> {
        await withCheckedContinuation { continuation in
            groupBridge.setAutoGroupChatEnabled(sessionId: sessionId, enabled: enabled) { status, error in
                assertMainQueue("groups.setAuto")
                if let error {
                    continuation.resume(returning: .failure(BridgeError(message: error)))
                } else {
                    continuation.resume(returning: .success(status ?? ""))
                }
            }
        }
    }

    func groupAutoChatStatus(sessionId: String) -> String {
        groupBridge.autoGroupChatStatus(sessionId: sessionId)
    }

    /// 撤回 AI 消息分段（全段撤回 → 引擎删整条）。nil = 成功。
    func recallGroupSegment(sessionId: String, messageId: Int64, segmentIndex: Int32) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.recallSegment(sessionId: sessionId, messageId: messageId, segmentIndex: segmentIndex) { error in
                assertMainQueue("groups.recallSegment")
                continuation.resume(returning: error)
            }
        }
    }

    /// 重试未送达群消息。nil = 成功。
    func retryGroupMessage(sessionId: String, messageId: Int64) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.retryMessage(sessionId: sessionId, messageId: messageId) { error in
                assertMainQueue("groups.retryMessage")
                continuation.resume(returning: error)
            }
        }
    }

    /// 新建群聊：写 chat_sessions（group_<hex>），成功返回新群 sessionId。
    func createGroup(name: String, memberIds: [String]) async -> Result<String, BridgeError> {
        await withCheckedContinuation { continuation in
            groupBridge.createGroup(name: name, memberIds: memberIds) { sessionId, error in
                assertMainQueue("groups.create")
                if let error {
                    continuation.resume(returning: .failure(BridgeError(message: error)))
                } else if let sessionId {
                    continuation.resume(returning: .success(sessionId))
                } else {
                    continuation.resume(returning: .failure(BridgeError(message: "新建群聊失败")))
                }
            }
        }
    }

    // MARK: - 0.4.3 R1：群成员移除

    /// 移除群成员（`group_*` / `tmpgroup_*` 均放行；私聊 id 被 shared 侧拒绝）。
    ///
    /// 语义（计划书 §2.2）：只改 `chat_sessions.members`，**历史发言保留**（群历史），
    /// **记忆 / 关系 / 印象一行都不动**；至少保留 1 名成员（清空会被拒绝）。
    /// 返回 nil = 成功；非 nil = 可直接展示的中文错误。
    func removeGroupMember(sessionId: String, memberOperatorId: String) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.removeGroupMember(sessionId: sessionId, memberOperatorId: memberOperatorId) { error in
                assertMainQueue("groups.removeMember")
                continuation.resume(returning: error)
            }
        }
    }

    // MARK: - 0.4.3 R4：临时群聊（偶遇 / 相遇场景）

    /// 临时群聊列表（`tmpgroup_%`，按最后活跃倒序）。与 `loadGroups()` 完全分离。
    func loadTempGroups() async -> Result<[TempGroupItem], BridgeError> {
        await withCheckedContinuation { continuation in
            groupBridge.listTempGroups { dtos, error in
                assertMainQueue("groups.listTemp")
                if let error {
                    continuation.resume(returning: .failure(BridgeError(message: error)))
                } else {
                    continuation.resume(returning: .success(dtos.map(TempGroupItem.init(dto:))))
                }
            }
        }
    }

    /// 创建临时群聊：`memberOperatorIds` 为**偶遇角色**（不含锚点），`anchorOperatorId` 为同行角色。
    /// 落库 id = `tmpgroup_<uuid>`，`mode` 固定 `director`，`rules` = 场景文本。
    /// 成功返回新会话 sessionId（可直接 `router.openGroupChat(sessionId:)` 进群）。
    func createTempGroup(
        memberOperatorIds: [String],
        anchorOperatorId: String,
        sceneText: String
    ) async -> Result<String, BridgeError> {
        await withCheckedContinuation { continuation in
            groupBridge.createTempGroup(
                memberOperatorIds: memberOperatorIds,
                anchorOperatorId: anchorOperatorId,
                sceneText: sceneText
            ) { sessionId, error in
                assertMainQueue("groups.createTemp")
                if let error {
                    continuation.resume(returning: .failure(BridgeError(message: error)))
                } else if let sessionId {
                    continuation.resume(returning: .success(sessionId))
                } else {
                    continuation.resume(returning: .failure(BridgeError(message: "创建临时群聊失败")))
                }
            }
        }
    }

    /// 清空临时群聊消息（**记忆保留**；只删消息域）。返回 nil = 成功。
    func clearTempGroupMessages(sessionId: String) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.clearTempGroupMessages(sessionId: sessionId) { error in
                assertMainQueue("groups.clearTemp")
                continuation.resume(returning: error)
            }
        }
    }

    /// 删除临时群聊单条消息（任意发送者）。返回 nil = 成功。
    func deleteTempGroupMessage(sessionId: String, messageId: Int64) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.deleteTempGroupMessage(sessionId: sessionId, messageId: messageId) { error in
                assertMainQueue("groups.deleteTemp")
                continuation.resume(returning: error)
            }
        }
    }

    /// 删除整个临时群聊（场景结束后的清理）：只删会话行 + 消息域，**记忆一行不删**。
    /// 返回 nil = 成功。
    func deleteTempGroup(sessionId: String) async -> String? {
        await withCheckedContinuation { continuation in
            groupBridge.deleteTempGroup(sessionId: sessionId) { error in
                assertMainQueue("groups.deleteTempGroup")
                continuation.resume(returning: error)
            }
        }
    }
}
