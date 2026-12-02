//
//  GroupChatViewModel.swift
//  T43 群聊页状态：群详情/成员 + 真实群消息分页（GroupChatBridge）+ 真实 GroupChatEngine 发送/取消
//  + 自动互动开关 + 分段撤回 / 重试。
//
//  关键差异（与私聊 ChatViewModel）：
//  - 同一条 `ai_json` 行会被拆成多位发言人的多个气泡（senderName + 心情 + 旁白）；
//  - 消息来自 `GroupChatBridge.page`，发送走 `GroupChatBridge.send`（引擎落库 `ai_json` 整包）；
//  - 打开群聊时 `setActiveGroup` 告知 shared（未读自增排除当前群），离开时清空。
//

import Foundation
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

/// 时间线展示行（一条 DB 行可展开成多段；id 稳定用于 ForEach/scrollTo）
struct GroupBubbleRow: Identifiable, Hashable {
    enum Kind: Hashable {
        case incoming
        case outgoing
        case system
        case narration
    }

    let id: String
    let messageId: Int64
    let segmentIndex: Int
    let kind: Kind
    let senderName: String
    let text: String
    let emotion: String
    let isRecalled: Bool
    let timeText: String
    let createdAt: Date
    let type: String
    let imageId: String

    var bubbleSide: BubbleSide {
        switch kind {
        case .incoming, .narration: return .incoming
        case .outgoing: return .outgoing
        case .system: return .system
        }
    }
}

@MainActor
final class GroupChatViewModel: ObservableObject {
    @Published private(set) var messages: [GroupMessageItem] = []
    @Published private(set) var rows: [GroupBubbleRow] = []
    @Published private(set) var detail: GroupDetailItem?
    @Published var draft: String = ""
    @Published private(set) var isStreaming = false
    @Published private(set) var streamingText = ""
    @Published private(set) var hasLoaded = false
    @Published private(set) var isLoading = false
    @Published private(set) var isLoadingMore = false
    @Published private(set) var hasMore = false
    @Published private(set) var errorText: String?
    @Published private(set) var isDemo = false
    /// 群聊模式切换进行中（防重复点击）
    @Published private(set) var isModeBusy = false
    @Published private(set) var actionFeedback: String?
    @Published private(set) var isActionBusy = false
    @Published private(set) var isAutoBusy = false
    /// 成员列表 Sheet
    @Published var showMembers = false
    /// 0.4.3：临时群聊删除成功后置 true（视图据此 dismiss 回上一层）
    @Published private(set) var didDeleteGroup = false
    /// 图片全屏（群图片消息；本卡主要文本，保留渲染入口）
    @Published var fullscreenImage: GroupBubbleRow?

    let sessionId: String
    private let bridge: AppGraphClient
    private static let pageSize = 50
    private var cursor: Int64 = 0
    private var cancellable: GroupSendHandle?
    private var feedbackTask: Task<Void, Never>?
    private var lastSendAt: Date = .distantPast
    private var lastSentText: String = ""
    private var nextOptimisticId: Int64 = -1

    init(sessionId: String, bridge: AppGraphClient = AppGraphClient.shared) {
        self.sessionId = sessionId
        self.bridge = bridge
    }

    var title: String { detail?.name ?? "群聊" }

    /// 0.4.3 R4：本会话是否为临时群聊（`tmpgroup_*`）。
    /// 临时群固定导演模式且**不提供模式切换**（后端 `setGroupMode` 也会拒绝）。
    var isTempGroup: Bool { sessionId.hasPrefix("tmpgroup_") }

    /// 成员移除入口可用性：至少保留 1 名成员（与 shared 侧校验同口径）。
    var canRemoveMember: Bool { (detail?.members.count ?? 0) > 1 }

    var subtitle: String {
        guard let detail else { return "群聊" }
        let muted = detail.mutedCount > 0 ? " · \(detail.mutedCount) 人禁言" : ""
        return "\(detail.memberCount) 位成员\(muted) · \(detail.modeText)"
    }

    /// 当前群聊模式（online / offline / director），来自 chat_sessions.mode。
    var mode: String { (detail?.mode ?? "online").lowercased() }

    /// 模式短标签（与私聊口径一致：线上 / 线下 / 导演）。
    var modeText: String {
        ChatViewModel.chatModes.first(where: { $0.code == mode })?.label ?? "线上"
    }

    /// 切换群聊模式：写 chat_sessions.mode → 重读群详情刷新 UI；下一轮发送按新规则生效。
    func setMode(_ newMode: String) async {
        let normalized = newMode.lowercased()
        guard ChatViewModel.chatModes.contains(where: { $0.code == normalized }) else { return }
        guard normalized != mode, !isModeBusy else { return }
        let old = mode
        isModeBusy = true
        defer { isModeBusy = false }
        let error = await bridge.setGroupMode(sessionId: sessionId, mode: normalized)
        if let error {
            errorText = "切换模式失败：\(error)"
            GroupSelfTestLog.add("group mode switch FAILED session=\(sessionId) \(old)->\(normalized) error=\(error)")
            return
        }
        if case .success(let item) = await bridge.loadGroupDetail(sessionId: sessionId) {
            detail = item
        }
        showFeedback("已切换到\(modeText)模式")
        GroupSelfTestLog.add("group mode switch session=\(sessionId) \(old)->\(normalized) ok")
    }

    var canSend: Bool {
        !isStreaming && !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var historySummary: String {
        let total = messages.filter { $0.id > 0 }.count
        return total > 0 ? "群消息 · \(total) 条（真实 DB）" : "群消息 · 空"
    }

    // MARK: - 加载

    func load() async {
        guard !hasLoaded else { return }
        hasLoaded = true
        isLoading = true
        defer { isLoading = false }
        bridge.setActiveGroup(sessionId: sessionId)
        isDemo = bridge.isGroupDemoMode()
        // 打开群聊即标记已读（与 Android GroupDetailScreen 进入群聊清零未读同语义；T44 私聊同款链路）
        _ = await bridge.markSessionRead(id: sessionId)

        switch await bridge.loadGroupDetail(sessionId: sessionId) {
        case .success(let item):
            detail = item
        case .failure(let error):
            errorText = "群聊详情加载失败：\(error.message)"
            GroupSelfTestLog.add("group view detail FAILED session=\(sessionId) error=\(error.message)")
        }

        switch await bridge.loadGroupMessagePage(sessionId: sessionId, beforeId: 0, limit: Self.pageSize) {
        case .success(let page):
            messages = page.items.reversed()
            cursor = page.nextBeforeId
            hasMore = page.hasMore
            rebuildRows()
            GroupSelfTestLog.add(
                "group view page1 session=\(sessionId) count=\(page.items.count) hasMore=\(page.hasMore) " +
                "total=\(page.totalCount) newestId=\(page.items.first?.id ?? 0)"
            )
        case .failure(let error):
            errorText = "群消息加载失败：\(error.message)"
            GroupSelfTestLog.add("group view page1 FAILED error=\(error.message)")
        }
        GroupSelfTestLog.add(
            "group view loaded session=\(sessionId) title=\(title) members=\(detail?.memberCount ?? 0) " +
            "auto=\(detail?.autoEnabled ?? false) status=\(detail?.autoStatus ?? "-") demo=\(isDemo)"
        )
    }

    /// 上滑加载更早一页（前插；稳定 id 去重）
    func loadMore() async {
        guard hasMore, !isLoadingMore, !isLoading, cursor > 0 else { return }
        isLoadingMore = true
        defer { isLoadingMore = false }
        switch await bridge.loadGroupMessagePage(sessionId: sessionId, beforeId: cursor, limit: Self.pageSize) {
        case .success(let page):
            let existing = Set(messages.map(\.id))
            let older = page.items.reversed().filter { !existing.contains($0.id) }
            messages = older + messages
            if page.nextBeforeId > 0 { cursor = page.nextBeforeId }
            hasMore = page.hasMore && !older.isEmpty
            rebuildRows()
            GroupSelfTestLog.add("group view pageMore prepended=\(older.count) hasMore=\(page.hasMore) cursor=\(cursor)")
        case .failure(let error):
            errorText = "加载更早消息失败：\(error.message)"
        }
    }

    func loadMoreIfNeeded(currentRowID: String) {
        guard hasMore, !isLoadingMore else { return }
        guard rows.first(where: { !$0.isOptimistic })?.id == currentRowID else { return }
        Task { await loadMore() }
    }

    /// 重新拉取详情 + 最新一页（发送后/操作后）
    /// 刷新群聊列表。
    /// - Parameter dropping: 刚刚撤回/删除的消息 id；这些行必须从「更早已加载」缓存里剔除，
    ///   否则 `olderKept` 会按 id 把它们原样回填（首屏只取最新 50 条，删旧消息时必然残留）。
    func refresh(dropping: Set<Int64> = []) async {
        if case .success(let item) = await bridge.loadGroupDetail(sessionId: sessionId) {
            detail = item
        }
        switch await bridge.loadGroupMessagePage(sessionId: sessionId, beforeId: 0, limit: Self.pageSize) {
        case .success(let page):
            let fresh = page.items.reversed().filter { !dropping.contains($0.id) }
            let oldestFresh = fresh.first?.id ?? Int64.max
            let olderKept = messages.filter { $0.id > 0 && $0.id < oldestFresh && !dropping.contains($0.id) }
            // 乐观气泡只用于「本轮尚未落库」的瞬间：
            // 1) 非流式（本轮回合已结束）时一律清空——真实行已由 DB 提供，否则旧气泡会堆在列表末尾，
            //    表现为「新回复下面又出现一遍之前发过的消息」；
            // 2) 流式中也只保留 DB 里还没有同文本自己消息的那几条，避免同一条消息显示两遍。
            let freshSelfTexts = Set(
                fresh.filter { $0.isMe }.suffix(5)
                    .map { $0.text.trimmingCharacters(in: .whitespacesAndNewlines) }
            )
            let pending = messages.filter { message in
                guard message.id < 0, isStreaming else { return false }
                let text = message.text.trimmingCharacters(in: .whitespacesAndNewlines)
                return !freshSelfTexts.contains(text)
            }
            messages = olderKept + fresh + pending
            let remainingOptimistic = messages.filter { $0.id < 0 }.count
            cursor = page.nextBeforeId
            hasMore = page.hasMore && !olderKept.isEmpty
            rebuildRows()
            GroupSelfTestLog.add(
                "group view refresh total=\(page.totalCount) loaded=\(messages.count) newest=\(page.items.first?.id ?? 0) " +
                "optimistic=\(remainingOptimistic) streaming=\(isStreaming)"
            )
        case .failure(let error):
            GroupSelfTestLog.add("group view refresh FAILED error=\(error.message)")
        }
    }

    /// 直接从 DB 读最新一页（自检用：区分「内存里消失」和「DB 里真的删掉」）。
    func reloadPageFromDB() async -> Result<[GroupMessageItem], BridgeError> {
        switch await bridge.loadGroupMessagePage(sessionId: sessionId, beforeId: 0, limit: Self.pageSize) {
        case .success(let page): return .success(page.items)
        case .failure(let error): return .failure(error)
        }
    }

    // MARK: - 发送（真实 GroupChatEngine）

    /// 诊断（0.4.3 验收）：打印最近一次临时群回合**实际注入**的「成员私聊背景」原文，
    /// 用于证明临时群里的角色确实读到了对应私聊消息与记忆。仅诊断钩子调用。
    func dumpTempGroupContext() {
        let text = bridge.debugLastTempGroupPrivateContext()
        GroupSelfTestLog.add("tempgroup context dump chars=\(text.count)")
        guard !text.isEmpty else {
            GroupSelfTestLog.add("tempgroup context EMPTY（无注入）")
            return
        }
        text.split(separator: "\n").forEach { GroupSelfTestLog.add("tempgroup ctx| \($0)") }
    }

    func send(_ overrideText: String? = nil) {
        let text = (overrideText ?? draft).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !isStreaming else { return }
        let now = Date()
        if text == lastSentText, now.timeIntervalSince(lastSendAt) < 0.8 {
            GroupSelfTestLog.add("group view send ignored duplicate text=\(text)")
            return
        }
        lastSentText = text
        lastSendAt = now
        if overrideText == nil { draft = "" }
        errorText = nil
        streamingText = ""
        isStreaming = true

        // 乐观用户气泡（负数 id；onDone 刷新后被真实 DB 行替换）
        let optimisticId = nextOptimisticId
        nextOptimisticId -= 1
        messages.append(
            GroupMessageItem(
                optimisticId: optimisticId,
                sessionId: sessionId,
                senderName: "我",
                text: text
            )
        )
        rebuildRows()
        GroupSelfTestLog.add("group view send text=\(text) optimisticId=\(optimisticId)")

        cancellable = bridge.sendGroupChat(
            sessionId: sessionId,
            text: text,
            onDelta: { [weak self] delta in
                Task { @MainActor in
                    guard let self else { return }
                    self.streamingText += delta
                    self.rebuildRows()
                }
            },
            onDone: { [weak self] result in
                Task { @MainActor in self?.finish(result) }
            }
        )
    }

    func cancel() {
        cancellable?.cancel()
        cancellable = nil
        bridge.cancelGroupChat()
        isStreaming = false
        streamingText = ""
        rebuildRows()
        GroupSelfTestLog.add("group view cancel session=\(sessionId)")
    }

    private func finish(_ result: GroupSendResultItem) {
        guard isStreaming else {
            GroupSelfTestLog.add("group view done ignored ok=\(result.ok)")
            return
        }
        isStreaming = false
        streamingText = ""
        isDemo = result.isDemo
        if !result.ok {
            let reason = result.error.isEmpty ? "本轮未生成可见回复" : result.error
            errorText = reason
            showFeedback("发送失败：\(reason)")
        } else {
            showFeedback("群成员已回应")
            // 同步接入点 3：群聊发送成功后触发（空实现，零副作用）
            SyncTrigger.shared.onLocalWrite()
        }
        GroupSelfTestLog.add(
            "group view send done ok=\(result.ok) user=\(result.userMessageId) ai=\(result.aiMessageId) " +
            "speakers=\(result.speakersCsv) narration=\(result.narrationCount) chars=\(result.text.count) error=\(result.error)"
        )
        Task { [weak self] in
            await self?.refresh()
        }
    }

    // MARK: - 成员 / 自动互动 / 消息操作

    func openMembers() {
        showMembers = true
        GroupSelfTestLog.add("group view members opened session=\(sessionId) count=\(detail?.memberCount ?? 0)")
    }

    // MARK: - 0.4.3 R1：移除群成员

    /// 把成员移出本群：只改 `chat_sessions.members`，**历史发言保留**、**记忆 / 关系 / 印象不动**。
    /// 返回 nil = 成功；非 nil = 可直接展示的中文错误（供成员 Sheet 内联提示）。
    @discardableResult
    func removeMember(_ member: GroupMemberItem) async -> String? {
        guard !isActionBusy else { return "正在处理其它操作，请稍后再试" }
        guard (detail?.members.count ?? 0) > 1 else { return "至少要保留一位成员" }
        isActionBusy = true
        let error = await bridge.removeGroupMember(sessionId: sessionId, memberOperatorId: member.id)
        isActionBusy = false
        if let error {
            // 失败原因由成员 Sheet 内联展示（不弹父页「操作失败」弹窗，避免同一错误出现两次）。
            showFeedback("移除失败")
            GroupSelfTestLog.add(
                "group view removeMember FAILED session=\(sessionId) member=\(member.id) " +
                "name=\(member.name) error=\(error)"
            )
            return error
        }
        if case .success(let item) = await bridge.loadGroupDetail(sessionId: sessionId) {
            detail = item
        }
        showFeedback("已移出 \(member.name)")
        GroupSelfTestLog.add(
            "group view removeMember ok session=\(sessionId) member=\(member.id) name=\(member.name) " +
            "remaining=\(detail?.members.count ?? -1) tempGroup=\(isTempGroup)"
        )
        return nil
    }

    /// 0.4.3 R4：「⋯ → 删除临时群」（场景结束后的清理）。
    /// shared 侧只删会话行 + 消息域，**记忆一行不删**；成功后置 `didDeleteGroup` 让视图退出本页。
    func deleteTempGroup() {
        guard isTempGroup else { return }
        guard !isActionBusy else { return }
        isActionBusy = true
        Task {
            let error = await bridge.deleteTempGroup(sessionId: sessionId)
            isActionBusy = false
            if let error {
                errorText = "删除临时群失败：\(error)"
                showFeedback("删除失败")
                GroupSelfTestLog.add("group view deleteTempGroup FAILED session=\(sessionId) error=\(error)")
                return
            }
            messages = []
            rows = []
            cursor = 0
            hasMore = false
            showFeedback("临时群已删除（记忆与印象已保留）")
            GroupSelfTestLog.add("group view deleteTempGroup ok session=\(sessionId)")
            didDeleteGroup = true
        }
    }

    func toggleAutoChat(_ enabled: Bool) {
        guard !isAutoBusy else { return }
        isAutoBusy = true
        Task {
            let result = await bridge.setGroupAutoChat(sessionId: sessionId, enabled: enabled)
            isAutoBusy = false
            switch result {
            case .success(let status):
                showFeedback(enabled ? "已开启自动互动" : "已关闭自动互动")
                GroupSelfTestLog.add("group view auto enabled=\(enabled) status=\(status)")
                if case .success(let item) = await bridge.loadGroupDetail(sessionId: sessionId) { detail = item }
            case .failure(let error):
                errorText = "切换自动互动失败：\(error.message)"
                GroupSelfTestLog.add("group view auto FAILED enabled=\(enabled) error=\(error.message)")
            }
        }
    }

    /// 撤回自己发的群消息（仅 outgoing 行）。
    /// 0.4.2 语义（shared）：**线上模式**撤回 = 保留消息行并写成墓碑
    /// （`type=system` +「你撤回了一条消息」，UI 渲染为居中灰字）；线下/导演模式仍是直接删行。
    /// 因此**不能** `refresh(dropping:)`（会把线上墓碑从刷新结果里过滤掉，看起来像被删）；
    /// 先让本地缓存的旧行失效，再整页刷新，由 DB 里的最新形态（墓碑 / 删除）接管。
    /// 两种模式都不动记忆表。
    func recallOwn(row: GroupBubbleRow) {
        messages.removeAll { $0.id == row.messageId }
        runOperation("撤回") { [weak self] in
            guard let self else { return "已取消" }
            return await self.bridge.recallGroupMessage(sessionId: self.sessionId, messageId: row.messageId)
        }
    }

    /// 本地删除群消息（仅 outgoing 行；整条移除）。
    func deleteLocal(row: GroupBubbleRow) {
        runOperation("删除", dropping: [row.messageId]) { [weak self] in
            guard let self else { return "已取消" }
            return await self.bridge.deleteGroupMessage(sessionId: self.sessionId, messageId: row.messageId)
        }
    }

    /// 0.4.2：本地删除**任意发送者**的群消息（US-1：我发的 / 角色发的 / 旁白都可删）。
    /// 只调 shared `deleteGroupMessageAny`（消息域收敛，**记忆与印象不删**）。
    func deleteAny(row: GroupBubbleRow) {
        guard !isActionBusy else { return }
        isActionBusy = true
        Task {
            // 0.4.3：临时群走专属 API（语义相同：只删消息域，记忆不删；shared 侧额外校验 tmpgroup_ 前缀）。
            let error = isTempGroup
                ? await bridge.deleteTempGroupMessage(sessionId: sessionId, messageId: row.messageId)
                : await bridge.deleteGroupMessageAny(sessionId: sessionId, messageId: row.messageId)
            isActionBusy = false
            if let error {
                errorText = "删除失败：\(error)"
                showFeedback("删除失败")
                GroupSelfTestLog.add(
                    "group view deleteAny FAILED messageId=\(row.messageId) kind=\(row.kind) error=\(error)"
                )
                return
            }
            showFeedback("已删除")
            GroupSelfTestLog.add(
                "group view deleteAny ok messageId=\(row.messageId) kind=\(row.kind) " +
                "sender=\(row.senderName) segment=\(row.segmentIndex)"
            )
            await refresh(dropping: [row.messageId])
        }
    }

    /// 0.4.2：清空本群全部聊天记录（US-2）。只调 shared `clearGroupMessages`；
    /// 成功后时间线立即清空并重新读库，**记忆与印象保留**（不改任何记忆表）。
    func clearAllMessages() {
        guard !isActionBusy else { return }
        isActionBusy = true
        Task {
            // 0.4.3：临时群走专属清空 API（同样只删消息域，记忆与印象保留）。
            let error = isTempGroup
                ? await bridge.clearTempGroupMessages(sessionId: sessionId)
                : await bridge.clearGroupMessages(sessionId: sessionId)
            isActionBusy = false
            if let error {
                errorText = "清空失败：\(error)"
                showFeedback("清空失败")
                GroupSelfTestLog.add("group view clearAll FAILED error=\(error)")
                return
            }
            // 先清内存缓存：refresh() 会保留「更早已加载」的旧行（olderKept），
            // 不清空会把刚删的消息原样回填进时间线。
            messages = []
            rows = []
            cursor = 0
            hasMore = false
            showFeedback("群聊天记录已清空（记忆与印象已保留）")
            GroupSelfTestLog.add("group view clearAll ok session=\(sessionId)")
            await refresh()
            GroupSelfTestLog.add("group view clearAll rows=\(rows.count)")
        }
    }

    func recallSegment(row: GroupBubbleRow) {
        runOperation("撤回分段", dropping: [row.messageId]) { [weak self] in
            guard let self else { return "已取消" }
            return await self.bridge.recallGroupSegment(
                sessionId: self.sessionId,
                messageId: row.messageId,
                segmentIndex: Int32(row.segmentIndex)
            )
        }
    }

    func retry(row: GroupBubbleRow) {
        runOperation("重试") { [weak self] in
            guard let self else { return "已取消" }
            return await self.bridge.retryGroupMessage(sessionId: self.sessionId, messageId: row.messageId)
        }
    }

    func copy(row: GroupBubbleRow) {
        UIPasteboard.general.string = row.text
        showFeedback("已复制")
        GroupSelfTestLog.add("group view copy messageId=\(row.messageId) segment=\(row.segmentIndex)")
    }

    func imageURL(for row: GroupBubbleRow) -> URL? {
        guard !row.imageId.isEmpty else { return nil }
        let path = bridge.imagePath(for: row.imageId)
        guard !path.isEmpty else { return nil }
        if path.hasPrefix("http://") || path.hasPrefix("https://") { return URL(string: path) }
        return URL(fileURLWithPath: path)
    }

    private func runOperation(
        _ name: String,
        dropping: Set<Int64> = [],
        _ operation: @escaping () async -> String?
    ) {
        guard !isActionBusy else { return }
        isActionBusy = true
        Task {
            let error = await operation()
            isActionBusy = false
            if let error {
                errorText = "\(name)失败：\(error)"
                showFeedback("\(name)失败")
                GroupSelfTestLog.add("group view \(name) FAILED error=\(error)")
            } else {
                showFeedback("\(name)完成")
                GroupSelfTestLog.add("group view \(name) ok dropped=\(dropping.count)")
            }
            await refresh(dropping: dropping)
        }
    }

    func clearError() { errorText = nil }

    func onDisappear() {
        bridge.setActiveGroup(sessionId: "")
    }

    private func showFeedback(_ text: String) {
        actionFeedback = text
        feedbackTask?.cancel()
        feedbackTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 1_800_000_000)
            guard !Task.isCancelled else { return }
            self?.actionFeedback = nil
        }
    }

    // MARK: - 行展开

    private func rebuildRows() {
        var result: [GroupBubbleRow] = []
        for message in messages {
            if message.id < 0 {
                result.append(
                    GroupBubbleRow(
                        id: "optimistic-\(message.id)",
                        messageId: message.id,
                        segmentIndex: 0,
                        kind: .outgoing,
                        senderName: "我",
                        text: message.text,
                        emotion: "",
                        isRecalled: false,
                        timeText: "",
                        createdAt: message.createdAt,
                        type: "text",
                        imageId: ""
                    )
                )
                continue
            }
            if message.isSystem {
                result.append(
                    GroupBubbleRow(
                        id: "\(message.id)-system",
                        messageId: message.id,
                        segmentIndex: 0,
                        kind: .system,
                        senderName: "系统",
                        text: message.text,
                        emotion: "",
                        isRecalled: message.isRecalled,
                        timeText: message.timePayload,
                        createdAt: message.createdAt,
                        type: message.type,
                        imageId: ""
                    )
                )
                continue
            }
            if !message.isAI {
                result.append(
                    GroupBubbleRow(
                        id: "\(message.id)-0",
                        messageId: message.id,
                        segmentIndex: 0,
                        kind: message.isMe ? .outgoing : .incoming,
                        senderName: message.isMe ? "我" : message.senderName,
                        text: message.text,
                        emotion: "",
                        isRecalled: message.isRecalled,
                        timeText: message.timePayload,
                        createdAt: message.createdAt,
                        type: message.type,
                        imageId: message.imageId
                    )
                )
                continue
            }
            if message.segments.isEmpty {
                result.append(
                    GroupBubbleRow(
                        id: "\(message.id)-0",
                        messageId: message.id,
                        segmentIndex: 0,
                        kind: .incoming,
                        senderName: message.senderName,
                        text: message.text,
                        emotion: "",
                        isRecalled: message.isRecalled,
                        timeText: message.timePayload,
                        createdAt: message.createdAt,
                        type: message.type,
                        imageId: ""
                    )
                )
                continue
            }
            for segment in message.segments {
                if segment.isRecalled { continue }
                let kind: GroupBubbleRow.Kind = segment.isNarration ? .narration : .incoming
                let emotionSuffix = segment.emotion.isEmpty ? "" : "（\(segment.emotion)）"
                result.append(
                    GroupBubbleRow(
                        id: "\(message.id)-\(segment.index)",
                        messageId: message.id,
                        segmentIndex: segment.index,
                        kind: kind,
                        senderName: segment.speakerName + emotionSuffix,
                        text: segment.text,
                        emotion: segment.emotion,
                        isRecalled: segment.isRecalled,
                        timeText: message.timePayload,
                        createdAt: message.createdAt,
                        type: message.type,
                        imageId: ""
                    )
                )
            }
        }
        if isStreaming, !streamingText.isEmpty {
            result.append(
                GroupBubbleRow(
                    id: "streaming",
                    messageId: 0,
                    segmentIndex: 0,
                    kind: .incoming,
                    senderName: "群成员",
                    text: streamingText,
                    emotion: "",
                    isRecalled: false,
                    timeText: "",
                    createdAt: .now,
                    type: "streaming",
                    imageId: ""
                )
            )
        }
        rows = result
    }
}

private extension GroupBubbleRow {
    var isOptimistic: Bool { messageId < 0 || messageId == 0 }
}

// MARK: - 群消息的乐观构造

extension GroupMessageItem {
    /// 乐观用户气泡（负数 id，仅 UI 占位；发送回调后由真实 DB 行替换）
    init(optimisticId: Int64, sessionId: String, senderName: String, text: String) {
        self.init(
            id: optimisticId,
            sessionId: sessionId,
            senderName: senderName,
            isMe: true,
            type: "text",
            text: text,
            imageId: "",
            timePayload: "",
            timestamp: Int64(Date().timeIntervalSince1970 * 1000),
            mode: "online",
            isRecalled: false,
            segments: []
        )
    }

    init(
        id: Int64,
        sessionId: String,
        senderName: String,
        isMe: Bool,
        type: String,
        text: String,
        imageId: String,
        timePayload: String,
        timestamp: Int64,
        mode: String,
        isRecalled: Bool,
        segments: [GroupMessageSegmentItem]
    ) {
        self.id = id
        self.sessionId = sessionId
        self.senderName = senderName
        self.isMe = isMe
        self.type = type
        self.text = text
        self.imageId = imageId
        self.timePayload = timePayload
        self.timestamp = timestamp
        self.mode = mode
        self.isRecalled = isRecalled
        self.segments = segments
    }
}
