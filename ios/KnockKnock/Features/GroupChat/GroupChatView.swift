//
//  GroupChatView.swift
//  T43 群聊页（P1 视觉重写，业务逻辑零改动）。
//
//  设计依据：docs/敲敲UI改版计划书-v1.1.md 图 A + 第 2.3 / 7.1 节：
//  - 顶栏换 44pt 自绘 `KnockHeader`（返回胶囊 + 群名/成员数副标题 + 成员按钮），隐藏系统导航栏；
//  - 纯黑底 + 斜切迷彩；消息区间距同人 10pt / 换人 18pt；时间分隔 `- … -` 灰色居中；
//  - 旁白使用漫画旁白（左 2pt 黄竖条 + 斜体灰白字）；系统消息灰色小字居中；
//  - 成员 Sheet 换敲敲面板 + 胶囊行 + 黄色开关，背景实色（无毛玻璃）。
//
//  能力保留（T43）：
//  - 多发言人气泡（senderName）+ 群标题/成员数头部 + 成员列表 Sheet（成员/禁言/权限/自动互动开关）；
//  - 长按 AI 气泡「撤回分段」、未送达「重试」；无「重说/继续说」（群聊引擎无此入口，差异白名单）；
//  - 自检钩子 `--group-selftest` / `--group-unread-selftest` / `--group-open-members` 全部保留。
//
//  0.4.2（群聊内容删除 + 记忆保留）：
//  - 长按菜单「删除（本地）」对所有已落库且未撤回的行开放（任意发送者 / 旁白 / 系统）；
//    outgoing 保留「撤回」，incoming `ai_json` 保留「撤回这一段」；既有行为不变；
//  - 顶栏「⋯」→ 敲敲自绘菜单「清空聊天记录」→ `.knockConfirmDialog` 二次确认 → `clearAllMessages()`；
//    只删消息域，**记忆与印象保留**（不碰任何记忆表）；
//  - 撤回（shared 0.4.2）：线上模式留墓碑「你撤回了一条消息」（居中灰字），线下/导演模式仍删行；
//    `recallOwn` 不再 dropping，改为整页 refresh 让墓碑生效；
//  - 取证钩子 `--group-clear-demo` / `--group-menu-any-demo` / `--group-delete-any-demo` /
//    `--group-clear-selftest` / `--group-recall-tombstone-demo`（进程级一次性闸门）。
//

import SwiftUI

struct GroupChatView: View {
    @StateObject private var model: GroupChatViewModel
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dismiss) private var dismiss
    @State private var pendingRecall: GroupBubbleRow?
    /// 自己发的群消息：待撤回（二次确认）
    @State private var pendingOwnRecall: GroupBubbleRow?
    /// 0.4.2：待删除的群消息（二次确认）—— 任意发送者 / 旁白 / 系统行都可删
    @State private var pendingDelete: GroupBubbleRow?
    /// 0.4.2：群聊操作「⋯」→ 清空聊天记录 的二次确认
    @State private var showsClearConfirm = false
    /// 0.4.3 R4：临时群「⋯ → 删除临时群」二次确认
    @State private var showsDeleteTempConfirm = false
    /// 群聊模式切换弹窗（线上 / 线下 / 导演）
    @State private var isModePickerPresented = false

    /// Mac 分栏模式：列表常驻左侧，群聊页不再需要返回键，也不重复加页边距。
    private let embeddedInSplit: Bool

    init(sessionId: String, embeddedInSplit: Bool = false) {
        _model = StateObject(wrappedValue: GroupChatViewModel(sessionId: sessionId))
        self.embeddedInSplit = embeddedInSplit
    }

    var body: some View {
        VStack(spacing: 6) {
            header
            VStack(spacing: 0) {
                timeline
                GlassInputBar(
                    text: $model.draft,
                    isStreaming: model.isStreaming,
                    placeholder: "在群里说点什么…",
                    onSend: { model.send() },
                    onCancel: { model.cancel() },
                    showsBackdrop: !embeddedInSplit
                )
            }
            // Mac 分栏里右栏已是独立面板，再叠 chatPanel 会切出色差明显的黑框
            .background(embeddedInSplit ? Color.clear : KnockTokens.chatPanel)
            .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
            .padding(.horizontal, embeddedInSplit ? 0 : KnockTokens.screenPadding)
            .padding(.bottom, 4)
        }
        .background {
            if embeddedInSplit {
                Color.clear
            } else {
                GlassTokens.chatBackground
            }
        }
        // 计划书 2.3 / 7.1-9：隐藏系统导航栏与 TabBar
        .knockHideToolbar()
        .knockHideTabBar()
        .ignoresSafeArea(.keyboard, edges: .bottom)
        .task {
            await model.load()
            // 0.4.3 验收钩子：临时群「连续性」验证——发一条导演指令 → 等回复 → dump 实际注入的
            // 成员私聊背景（证明角色读到了对应私聊消息与记忆）。仅启动参数触发，一次性。
            if GroupContinuityHook.didRun == false,
               ProcessInfo.processInfo.arguments.contains("--tempgroup-continuity-selftest") {
                GroupContinuityHook.didRun = true
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                GroupSelfTestLog.add("tempgroup continuity start session=\(model.sessionId) isTemp=\(model.isTempGroup)")
                if !model.isTempGroup {
                    GroupSelfTestLog.add("tempgroup continuity SKIP: 不是临时群")
                } else {
                    model.draft = "便利店门口，两个人撞见彼此，谁都没先开口。"
                    model.send()
                    for _ in 0..<90 where model.isStreaming {
                        try? await Task.sleep(nanoseconds: 1_000_000_000)
                    }
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    model.dumpTempGroupContext()
                    let latest = model.messages.last(where: { !$0.isMe && !$0.text.isEmpty })?.text ?? ""
                    GroupSelfTestLog.add("tempgroup continuity reply=\(latest.prefix(160))")
                }
            }
            // 自动化证据钩子：`--group-open-members` 启动参数直接展开成员 Sheet（无触控环境截图用）
            if ProcessInfo.processInfo.arguments.contains("--group-open-members") {
                try? await Task.sleep(nanoseconds: 400_000_000)
                model.openMembers()
                GroupSelfTestLog.add("group view members auto-opened (launch arg)")
            }
        }
        .onDisappear { model.onDisappear() }
        // 0.4.3 R4：删除临时群成功 → 退出本页（回到联系人「临时群聊」分类）
        .onChange(of: model.didDeleteGroup) { _, deleted in
            if deleted { dismiss() }
        }
        .sheet(isPresented: $model.showMembers) {
            // 0.4.3：Sheet 直接观察 ViewModel（而不是持有 detail 值快照），
            // 这样「移出成员」后 detail 刷新会即时反映到成员列表 / 人数 / 入口可用性。
            GroupMembersSheet(model: model)
        }
        // 确认弹窗统一用敲敲自绘面板（与长按列表同款），不用系统 `.alert` 的玻璃背景。
        .knockConfirmDialog(
            isPresented: recallAlertBinding,
            title: "撤回这一段？",
            message: "只撤回这一位成员的发言段；全部段撤回时整条消息会消失。",
            confirmTitle: "撤回",
            isDestructive: true
        ) {
            if let row = pendingRecall { model.recallSegment(row: row) }
            pendingRecall = nil
        }
        .knockConfirmDialog(
            isPresented: ownRecallAlertBinding,
            title: "撤回这条消息？",
            message: "这条消息会从本机的群聊记录里移除。",
            confirmTitle: "撤回",
            isDestructive: true
        ) {
            if let row = pendingOwnRecall { model.recallOwn(row: row) }
            pendingOwnRecall = nil
        }
        .knockConfirmDialog(
            isPresented: deleteAlertBinding,
            title: "删除这条消息？",
            message: "仅从本机记录中删除，不会撤回。记忆与印象会保留。此操作不可恢复。",
            confirmTitle: "删除",
            isDestructive: true
        ) {
            if let row = pendingDelete { model.deleteAny(row: row) }
            pendingDelete = nil
        }
        // 0.4.2「⋯ → 清空聊天记录」二次确认：文案必须写明「记忆与印象会保留」。
        .knockConfirmDialog(
            isPresented: $showsClearConfirm,
            title: "清空聊天记录？",
            message: "聊天内容将从本机删除，记忆与印象会保留。此操作不可恢复。",
            confirmTitle: "清空",
            isDestructive: true
        ) {
            model.clearAllMessages()
        }
        // 0.4.3 R4「⋯ → 删除临时群」二次确认：临时群是场景构建器，删除只清会话与消息，**记忆保留**。
        .knockConfirmDialog(
            isPresented: $showsDeleteTempConfirm,
            title: "删除这个临时群？",
            message: "临时群与其中的对白会从本机删除；与角色相关的记忆、关系与印象会保留。此操作不可恢复。",
            confirmTitle: "删除",
            isDestructive: true
        ) {
            model.deleteTempGroup()
        }
        .knockNoticeDialog(
            isPresented: errorAlertBinding,
            title: "操作失败",
            message: model.errorText ?? "",
            confirmTitle: "好"
        ) {
            model.clearError()
        }
        // 操作结果轻提示：敲敲黑底胶囊
        .overlay(alignment: .top) {
            if let feedback = model.actionFeedback {
                KnockText(feedback, role: .captionStrong, color: KnockTokens.textOnDark, lineLimit: 1)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(Capsule(style: .continuous).fill(KnockTokens.panelInset))
                    .overlay {
                        Capsule(style: .continuous)
                            .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
                    }
                    .padding(.top, 8)
                    .transition(.opacity)
                    .accessibilityLabel("操作结果：\(feedback)")
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .groupSelfTestRefresh)) { _ in
            Task { await model.refresh() }
        }
        // 群聊模式切换弹窗（自绘敲敲面板）
        .overlay {
            if isModePickerPresented {
                modePickerOverlay
            }
        }
        // 自动化取证钩子：`--group-mode-picker` 直接展开模式弹窗
        .task {
            if ProcessInfo.processInfo.arguments.contains("--group-mode-picker") {
                try? await Task.sleep(nanoseconds: 900_000_000)
                isModePickerPresented = true
                GroupSelfTestLog.add("group mode picker auto-opened (launch arg) current=\(model.modeText)")
            }
            // 自动化自检：`--group-mode-selftest` 依次切三模式并落盘证据（实机无触控）
            if ProcessInfo.processInfo.arguments.contains("--group-mode-selftest") {
                try? await Task.sleep(nanoseconds: 700_000_000)
                for target in ["offline", "director", "online"] {
                    await model.setMode(target)
                    GroupSelfTestLog.add("group mode selftest target=\(target) -> mode=\(model.mode) text=\(model.modeText)")
                }
                let ok = model.mode == "online"
                GroupSelfTestLog.add("group mode selftest RESULT PASS=\(ok) final=\(model.mode)")
            }
            // 自动化自检：`--group-recall-selftest` 发一条 → 撤回（0.4.2：线上模式留墓碑）→ 断言
            if ProcessInfo.processInfo.arguments.contains("--group-recall-selftest") {
                try? await Task.sleep(nanoseconds: 800_000_000)
                model.draft = "撤回自检消息 A"
                model.send()
                // 等发送完成（真实供应商可能较慢）
                for _ in 0..<60 where model.isStreaming {
                    try? await Task.sleep(nanoseconds: 500_000_000)
                }
                try? await Task.sleep(nanoseconds: 1_200_000_000)
                let mine = model.rows.last { $0.kind == .outgoing && $0.messageId > 0 }
                GroupSelfTestLog.add("group recall selftest sent ok=\(mine != nil) rows=\(model.rows.count)")
                if let mine {
                    let mid = mine.messageId
                    model.recallOwn(row: mine)
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    let recalledRow = model.rows.first { $0.messageId == mid }
                    // 0.4.2：线上模式撤回留墓碑（type=system 居中灰字）；线下/导演模式仍是删行。
                    let tombstone = recalledRow?.kind == .system
                        && recalledRow?.text.contains("撤回了一条消息") == true
                    let gone = recalledRow == nil
                    GroupSelfTestLog.add(
                        "group recall selftest PASS=\(tombstone || gone) mode=\(model.mode) " +
                        "messageId=\(mid) tombstone=\(tombstone) gone=\(gone) " +
                        "rowKind=\(recalledRow.map { String(describing: $0.kind) } ?? "-") rows=\(model.rows.count)"
                    )
                } else {
                    GroupSelfTestLog.add("group recall selftest FAIL reason=no-outgoing-row")
                }
                // 再测删除：发一条 → 删除
                model.draft = "删除自检消息 B"
                model.send()
                for _ in 0..<60 where model.isStreaming {
                    try? await Task.sleep(nanoseconds: 500_000_000)
                }
                try? await Task.sleep(nanoseconds: 1_200_000_000)
                if let mine2 = model.rows.last(where: { $0.kind == .outgoing && $0.messageId > 0 }) {
                    let mid2 = mine2.messageId
                    model.deleteLocal(row: mine2)
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    let still2 = model.rows.contains { $0.messageId == mid2 }
                    GroupSelfTestLog.add("group delete selftest PASS=\(!still2) messageId=\(mid2) stillInTimeline=\(still2) rows=\(model.rows.count)")
                } else {
                    GroupSelfTestLog.add("group delete selftest FAIL reason=no-outgoing-row")
                }
                GroupSelfTestLog.add("group recall/delete selftest done")
                await runLegacyCleanup()
            }
            // 自动化取证：`--group-mode-offline-demo` / `--group-mode-director-demo` 切模式后保持（截图用）
            if ProcessInfo.processInfo.arguments.contains("--group-mode-offline-demo") {
                try? await Task.sleep(nanoseconds: 700_000_000)
                await model.setMode("offline")
                GroupSelfTestLog.add("group mode offline demo mode=\(model.modeText)")
            }
            // v0.3.6 真实对话测试：`--director-live-test` 按顺序发多轮导演指令，逐轮落盘完整回复
            // （仅诊断用；指令文本由启动参数 `--director-lines` 之后逐条传入，避免写死进源码）
            if ProcessInfo.processInfo.arguments.contains("--director-live-test") {
                try? await Task.sleep(nanoseconds: 800_000_000)
                await model.setMode("director")
                let lines = ProcessInfo.processInfo.arguments.directorInstructionLines
                for (idx, line) in lines.enumerated() {
                    GroupSelfTestLog.add("director live turn=\(idx + 1) INSTRUCTION=\(line)")
                    model.draft = line
                    model.send()
                    for _ in 0..<180 where model.isStreaming {
                        try? await Task.sleep(nanoseconds: 500_000_000)
                    }
                    try? await Task.sleep(nanoseconds: 1_200_000_000)
                    let lastAI = model.messages.last { !$0.isMe }
                    GroupSelfTestLog.add("director live turn=\(idx + 1) REPLY_BEGIN")
                    for rawLine in (lastAI?.text ?? "<无回复>").split(separator: "\n") {
                        GroupSelfTestLog.add("director live | \(rawLine)")
                    }
                    GroupSelfTestLog.add("director live turn=\(idx + 1) REPLY_END")
                }
                GroupSelfTestLog.add("director live test done")
            }
            if ProcessInfo.processInfo.arguments.contains("--group-mode-director-demo") {
                try? await Task.sleep(nanoseconds: 700_000_000)
                await model.setMode("director")
                GroupSelfTestLog.add("group mode director demo mode=\(model.modeText)")
            }
            // 0.4.3 R4 取证：`--tempgroup-chat-demo` 在临时群里发一条导演指令，
            // 等成员把「偶遇」演出来再停留（截图 / 验证临时群提示词链路；空时间线也能截图）。
            if ProcessInfo.processInfo.arguments.contains("--tempgroup-chat-demo"),
               model.isTempGroup,
               !TempGroupChatDemoGate.didRun {
                TempGroupChatDemoGate.didRun = true
                for _ in 0..<40 where !model.hasLoaded {
                    try? await Task.sleep(nanoseconds: 250_000_000)
                }
                try? await Task.sleep(nanoseconds: 800_000_000)
                if model.rows.isEmpty, !model.isDemo {
                    model.draft = "电影散场后，两个人在便利店门口撞见彼此，谁都没先开口。"
                    model.send()
                    for _ in 0..<180 where model.isStreaming {
                        try? await Task.sleep(nanoseconds: 500_000_000)
                    }
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    GroupSelfTestLog.add(
                        "tempGroup chat demo sent ok=\(model.rows.contains { $0.kind == .incoming }) " +
                        "rows=\(model.rows.count) speakers=\(Set(model.rows.map(\.senderName)).count)"
                    )
                } else {
                    GroupSelfTestLog.add(
                        "tempGroup chat demo skip rows=\(model.rows.count) demo=\(model.isDemo) " +
                        "temp=\(model.isTempGroup) mode=\(model.mode)"
                    )
                }
            }
            // 0.4.3 R4 自检：`--tempgroup-delete-selftest` 走真实删除链路
            // （与「⋯ → 删除临时群 → 确认」同一个 `model.deleteTempGroup()`），
            // 断言入口置位（视图 dismiss）+ 外部 sqlite3 复核会话行消失、记忆不变。
            if ProcessInfo.processInfo.arguments.contains("--tempgroup-delete-selftest"),
               model.isTempGroup,
               !TempGroupChatDemoGate.deleteDidRun {
                TempGroupChatDemoGate.deleteDidRun = true
                for _ in 0..<40 where !model.hasLoaded {
                    try? await Task.sleep(nanoseconds: 250_000_000)
                }
                try? await Task.sleep(nanoseconds: 700_000_000)
                GroupSelfTestLog.add(
                    "tempGroup delete selftest start session=\(model.sessionId) rows=\(model.rows.count)"
                )
                model.deleteTempGroup()
                for _ in 0..<60 where !model.didDeleteGroup {
                    try? await Task.sleep(nanoseconds: 250_000_000)
                }
                GroupSelfTestLog.add(
                    "tempGroup delete selftest RESULT PASS=\(model.didDeleteGroup) didDeleteGroup=" +
                    "\(model.didDeleteGroup) rows=\(model.rows.count) session=\(model.sessionId) " +
                    "feedback=\(model.actionFeedback ?? "-")"
                )
            }
            // 0.4.3 R4 取证：`--tempgroup-actions-demo` 临时群里直接展开「⋯」操作菜单
            // （验收「删除临时群」项存在；截图用）
            if ProcessInfo.processInfo.arguments.contains("--tempgroup-actions-demo"),
               model.isTempGroup,
               !TempGroupChatDemoGate.actionsDidRun {
                TempGroupChatDemoGate.actionsDidRun = true
                for _ in 0..<40 where !model.hasLoaded {
                    try? await Task.sleep(nanoseconds: 250_000_000)
                }
                try? await Task.sleep(nanoseconds: 700_000_000)
                showGroupActions()
            }
            // 0.4.2 群聊删除取证钩子（--group-clear-demo / --group-menu-any-demo / --group-delete-any-demo）：
            // **一次性闸门**：同一进程只跑一次，进群重入 / `.task` 重跑都不会重复触发。
            if GroupDeleteDemoHooks.hasAnyHook {
                if !GroupDeleteDemoHooks.didRun {
                    GroupDeleteDemoHooks.didRun = true
                    await runGroupDeleteDemoHooks()
                } else {
                    GroupSelfTestLog.add("group delete demo skipped (already ran once)")
                }
            }
        }
    }

    /// 0.4.2 群聊删除取证钩子（仅启动参数触发；对用户路径零影响）：
    /// - `--group-clear-demo`：「⋯ → 清空聊天记录」确认弹窗自动打开并停留（截图用）；
    /// - `--group-menu-any-demo`：对最近一条 incoming 行展开长按菜单（截图 / 验收「删除（本地）」对任意行开放）；
    /// - `--group-delete-any-demo`：对最近一条 incoming 行执行 `deleteAny`，并回读 DB 断言真删。
    private func runGroupDeleteDemoHooks() async {
        let arguments = ProcessInfo.processInfo.arguments
        // 等首屏加载完成（两个 `.task` 并行启动，避免在 rows 还空时取样）。
        for _ in 0..<40 where !model.hasLoaded {
            try? await Task.sleep(nanoseconds: 250_000_000)
        }
        try? await Task.sleep(nanoseconds: 900_000_000)

        if arguments.contains("--group-clear-demo") {
            showsClearConfirm = true
            GroupSelfTestLog.add(
                "group clear demo confirm opened session=\(model.sessionId) rows=\(model.rows.count)"
            )
        }

        if arguments.contains("--group-menu-any-demo") {
            guard let row = model.rows.last(where: {
                $0.kind == .incoming && $0.messageId > 0 && !$0.isRecalled
            }) else {
                GroupSelfTestLog.add("group menu-any demo FAIL reason=no-incoming-row")
                return
            }
            let actions = messageMenuActions(for: row)
            GroupSelfTestLog.add(
                "group menu-any demo messageId=\(row.messageId) sender=\(row.senderName) " +
                "type=\(row.type) actions=\(actions.map(\.title).joined(separator: "/"))"
            )
            KnockMenuCenter.shared.present(KnockMenuPresentation(actions: actions))
        }

        if arguments.contains("--group-delete-any-demo") {
            guard let row = model.rows.last(where: {
                $0.kind == .incoming && $0.messageId > 0 && !$0.isRecalled
            }) else {
                GroupSelfTestLog.add("group delete-any demo FAIL reason=no-incoming-row")
                return
            }
            let messageId = row.messageId
            GroupSelfTestLog.add(
                "group delete-any demo target=\(messageId) sender=\(row.senderName) beforeRows=\(model.rows.count)"
            )
            model.deleteAny(row: row)
            for _ in 0..<40 where model.isActionBusy {
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            try? await Task.sleep(nanoseconds: 800_000_000)
            let stillInTimeline = model.rows.contains { $0.messageId == messageId }
            var stillInDB = -1
            switch await model.reloadPageFromDB() {
            case .success(let items):
                stillInDB = items.filter { $0.id == messageId }.count
            case .failure:
                stillInDB = -1
            }
            GroupSelfTestLog.add(
                "group delete-any demo RESULT PASS=\(!stillInTimeline && stillInDB == 0) " +
                "messageId=\(messageId) stillInTimeline=\(stillInTimeline) stillInDB=\(stillInDB) rows=\(model.rows.count)"
            )
        }

        // 截图 + 自检：`--group-recall-tombstone-demo` 线上模式撤回最近一条自己发的消息，
            // 断言时间线出现「你撤回了一条消息」墓碑行（type=system → 居中灰字），并保持停留供截图。
            if arguments.contains("--group-recall-tombstone-demo") {
                guard model.mode == "online" else {
                    GroupSelfTestLog.add("group recall tombstone demo SKIP reason=mode=\(model.mode)")
                    return
                }
                guard let row = model.rows.last(where: {
                    $0.kind == .outgoing && $0.messageId > 0 && !$0.isRecalled
                }) else {
                    GroupSelfTestLog.add("group recall tombstone demo FAIL reason=no-outgoing-row")
                    return
                }
                let messageId = row.messageId
                GroupSelfTestLog.add(
                    "group recall tombstone demo target=\(messageId) text=\(row.text.prefix(30)) " +
                    "beforeRows=\(model.rows.count)"
                )
                model.recallOwn(row: row)
                for _ in 0..<40 where model.isActionBusy {
                    try? await Task.sleep(nanoseconds: 250_000_000)
                }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                let tombstoneRow = model.rows.first { $0.messageId == messageId }
                let isTombstone = tombstoneRow?.kind == .system
                    && tombstoneRow?.text.contains("撤回了一条消息") == true
                GroupSelfTestLog.add(
                    "group recall tombstone demo RESULT PASS=\(isTombstone) messageId=\(messageId) " +
                    "kind=\(tombstoneRow.map { String(describing: $0.kind) } ?? "-") " +
                    "text=\(tombstoneRow?.text ?? "-") rows=\(model.rows.count)"
                )
            }

            // 端到端自检（非截图）：清空聊天记录后时间线 / DB 均为 0 条；
        // 记忆表由 sqlite3 侧复核（本钩子只调 shared API，绝不碰任何记忆表）。
        if arguments.contains("--group-clear-selftest") {
            GroupSelfTestLog.add(
                "group clear selftest before rows=\(model.rows.count) messages=\(model.messages.count)"
            )
            model.clearAllMessages()
            for _ in 0..<40 where model.isActionBusy {
                try? await Task.sleep(nanoseconds: 250_000_000)
            }
            try? await Task.sleep(nanoseconds: 800_000_000)
            var dbMessages = -1
            switch await model.reloadPageFromDB() {
            case .success(let items):
                dbMessages = items.count
            case .failure:
                dbMessages = -1
            }
            GroupSelfTestLog.add(
                "group clear selftest RESULT PASS=\(dbMessages == 0 && model.rows.isEmpty) " +
                "dbMessages=\(dbMessages) rows=\(model.rows.count) feedback=\(model.actionFeedback ?? "-") " +
                "error=\(model.errorText ?? "-")"
            )
        }
    }

    /// 清理早期自检遗留的「自检消息 A/B」（当时钩子用乐观 id 删除无效导致残留）。
    private func runLegacyCleanup() async {
        try? await Task.sleep(nanoseconds: 600_000_000)
        var candidates: [GroupBubbleRow] = []
        for row in model.rows {
            guard row.kind == .outgoing, row.messageId > 0 else { continue }
            if row.text.contains("自检消息 A") || row.text.contains("自检消息 B") {
                candidates.append(row)
            }
        }
        GroupSelfTestLog.add("group selftest cleanup candidates=\(candidates.count)")
        for row in candidates {
            model.deleteLocal(row: row)
            try? await Task.sleep(nanoseconds: 1_200_000_000)
        }
        var leftover = -1
        switch await model.reloadPageFromDB() {
        case .success(let items):
            leftover = items.filter { $0.text.contains("自检消息 A") || $0.text.contains("自检消息 B") }.count
        case .failure:
            leftover = -1
        }
        GroupSelfTestLog.add("group selftest cleanup RESULT leftoverInDB=\(leftover)")
    }

    // MARK: - 模式切换（线上 / 线下 / 导演）

    /// 顶栏模式胶囊：显示当前模式，点击展开三模式弹窗。
    private var modeChip: some View {
        Button {
            isModePickerPresented = true
        } label: {
            HStack(spacing: 3) {
                KnockText(model.modeText, role: .captionStrong, lineLimit: 1)
                Image(systemName: "chevron.down")
                    .font(.system(size: 8, weight: .heavy))
                    .foregroundStyle(KnockTokens.textSecondary)
            }
            .padding(.horizontal, 10)
            .frame(minHeight: 26)
            .background(Capsule(style: .continuous).fill(KnockTokens.row))
            .overlay {
                Capsule(style: .continuous)
                    .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
            }
            .contentShape(Capsule(style: .continuous))
        }
        .buttonStyle(.plain)
        .disabled(model.isModeBusy)
        .accessibilityLabel("群聊模式：\(model.modeText)")
        .accessibilityHint("切换线上、线下或导演模式")
    }

    /// 模式选择弹窗（与私聊同款自绘面板）。
    private var modePickerOverlay: some View {
        ZStack {
            Color.black.opacity(0.55)
                .ignoresSafeArea()
                .onTapGesture { isModePickerPresented = false }

            KnockDialogPanel(title: "切换群聊模式") {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    ForEach(ChatViewModel.chatModes) { item in
                        modeOptionRow(item)
                    }
                    KnockText(
                        "线上：成员只发文字，像在群里打字；线下：面对面群聊，成员会带【旁白】描述动作与环境；导演：你描述场景，成员按你的安排演出。切换后下一轮回复生效。",
                        role: .caption,
                        color: KnockTokens.textSecondary,
                        lineSpacing: 3
                    )
                    Button("取消") { isModePickerPresented = false }
                        .buttonStyle(KnockSecondaryButtonStyle())
                }
            }
            .padding(.horizontal, 28)
        }
        .transition(.opacity)
    }

    private func modeOptionRow(_ item: ChatModeOption) -> some View {
        let isCurrent = item.code == model.mode
        return Button {
            isModePickerPresented = false
            guard !isCurrent else { return }
            Task { await model.setMode(item.code) }
        } label: {
            HStack(spacing: KnockTokens.spacingS) {
                Text(item.icon)
                    .font(.system(size: 15))
                KnockText(
                    item.label,
                    role: .rowTitle,
                    color: isCurrent ? KnockTokens.onElectric : KnockTokens.textPrimary,
                    lineLimit: 1
                )
                Spacer(minLength: KnockTokens.spacingS)
                if isCurrent {
                    Image(systemName: "checkmark")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(KnockTokens.onElectric)
                }
            }
            .padding(.horizontal, KnockTokens.spacingM)
            .frame(minHeight: 44)
            .background(
                Capsule(style: .continuous)
                    .fill(isCurrent ? KnockTokens.electric : KnockTokens.row)
            )
            .overlay {
                Capsule(style: .continuous)
                    .strokeBorder(
                        isCurrent ? KnockTokens.electricRing : KnockTokens.strokeSecondary,
                        lineWidth: KnockTokens.strokeWidth
                    )
            }
            .contentShape(Capsule(style: .continuous))
        }
        .buttonStyle(.plain)
        .disabled(model.isModeBusy)
        .accessibilityLabel("\(item.label)模式")
        .accessibilityAddTraits(isCurrent ? .isSelected : [])
    }

    // MARK: - 群聊操作（⋯ → 清空聊天记录）

    /// 0.4.2：群聊「⋯」操作面板（敲敲自绘菜单，与长按菜单同款；不用系统 sheet/alert）。
    /// 唯一入口「清空聊天记录」→ 自绘二次确认 → `clearAllMessages()`
    /// （只删消息域，**记忆与印象保留**）。
    private func showGroupActions() {
        var actions: [KnockMenuAction] = [
            KnockMenuAction("清空聊天记录", systemImage: "trash", role: .destructive) {
                showsClearConfirm = true
            }
        ]
        // 0.4.3 R4：临时群额外提供「删除临时群」（场景结束后整个归档掉，二次确认）。
        if model.isTempGroup {
            actions.append(
                KnockMenuAction("删除临时群", systemImage: "trash.slash", role: .destructive) {
                    showsDeleteTempConfirm = true
                }
            )
        }
        KnockMenuCenter.shared.present(
            KnockMenuPresentation(title: "群聊操作", actions: actions)
        )
        GroupSelfTestLog.add(
            "group view actions opened session=\(model.sessionId) temp=\(model.isTempGroup) " +
            "actions=\(actions.map(\.title).joined(separator: "/")) rows=\(model.rows.count)"
        )
    }

    // MARK: - 顶栏

    /// 参考图聊天顶栏（群聊版）：浮动圆角黑条 = 返回 + 黄色手机标识 + 群名 + 成员胶囊。
    private var header: some View {
        HStack(spacing: KnockTokens.spacingS) {
            if !embeddedInSplit { backButton }
            Image("KnockPhone")
                .resizable()
                .scaledToFit()
                .frame(width: 34, height: 34)
                .accessibilityHidden(true)
            KnockText(model.title, role: .pageTitle, lineLimit: 1, minimumScaleFactor: 0.7)
            // 0.4.3 R4：临时群在群名旁加「临时」徽标（与既有群一眼区分）
            if model.isTempGroup {
                KnockBadge(text: "临时", variant: .chat)
                    .accessibilityLabel("临时群聊")
            }
            Spacer(minLength: KnockTokens.spacingS)
            // 0.4.3 R4：临时群固定导演模式，**不渲染模式切换按钮**（后端 setGroupMode 也会拒绝）。
            if !model.isTempGroup {
                modeChip
            }
            KnockCapsuleIconButton(
                systemImage: "person.2.fill",
                variant: .neutral,
                accessibilityLabel: "群成员"
            ) {
                model.openMembers()
            }
            .accessibilityHint("查看成员、禁言状态与自动互动开关")
            // 0.4.2：群聊「⋯」→ 清空聊天记录（敲敲自绘菜单 + 自绘二次确认；记忆与印象保留）
            KnockCapsuleIconButton(
                systemImage: "ellipsis",
                variant: .neutral,
                accessibilityLabel: "更多群聊操作"
            ) {
                showGroupActions()
            }
            .accessibilityHint("清空聊天记录")
        }
        .padding(.horizontal, KnockTokens.spacingM)
        .frame(height: 50)
        .background(
            RoundedRectangle(cornerRadius: 22, style: .continuous)
                .fill(KnockTokens.chatHeaderBar)
        )
        .padding(.horizontal, embeddedInSplit ? 0 : KnockTokens.screenPadding)
        .padding(.top, KnockTokens.spacingXS)
    }

    /// 返回胶囊（左侧操作槽；不参与标题居中计算）。
    private var backButton: some View {
        Button {
            dismiss()
        } label: {
            Image(systemName: "chevron.left")
                .font(.system(size: 13, weight: .heavy))
                .foregroundStyle(KnockTokens.textPrimary)
                .frame(width: 30, height: 30)
                .background(Capsule(style: .continuous).fill(KnockTokens.panel))
                .overlay {
                    Capsule(style: .continuous)
                        .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
                }
        }
        .buttonStyle(.plain)
        .accessibilityLabel("返回")
    }

    private var headerSubtitle: String {
        model.isDemo ? "\(model.subtitle) · 演示" : model.subtitle
    }

    // MARK: - 时间线

    private var timeline: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 0) {
                    if model.hasMore && model.isLoadingMore {
                        ProgressView()
                            .controlSize(.small)
                            .tint(KnockTokens.electric)
                            .padding(.vertical, 10)
                    }

                    if model.rows.isEmpty && !model.isLoading {
                        emptyState
                    } else {
                        let rows = model.rows
                        ForEach(Array(rows.enumerated()), id: \.element.id) { index, row in
                            VStack(spacing: 0) {
                                if showsTimeSeparator(at: index, row: row) {
                                    TimeSeparator(text: row.timeText)
                                        .padding(.top, index == 0 ? 0 : 12)
                                }
                                rowView(row)
                                    .padding(.top, topSpacing(at: index, row: row, in: rows))
                            }
                            .id(row.id)
                            .onAppear { model.loadMoreIfNeeded(currentRowID: row.id) }
                        }
                    }

                    Color.clear.frame(height: 1).id("group-timeline-bottom")
                }
                .padding(.horizontal, 12)
                .padding(.top, 10)
                .padding(.bottom, 12)
            }
            .scrollIndicators(.hidden)
            .scrollDismissesKeyboard(.interactively)
            .knockScrollEdgeEffectHidden()
            .onChange(of: model.rows.last?.id) { _, _ in
                scrollToBottom(proxy)
            }
            .onChange(of: model.rows.last?.text ?? "") { _, _ in
                if model.isStreaming { scrollToBottom(proxy) }
            }
        }
    }

    @ViewBuilder
    private func rowView(_ row: GroupBubbleRow) -> some View {
        switch row.kind {
        case .narration:
            // 旁白：漫画旁白（左 2pt 黄竖条 + 斜体灰白字），无头像
            NarrationBubble(text: row.text)
        case .system:
            MessageBubble(text: row.text, side: .system)
        case .incoming:
            bubbleRow(
                row,
                side: .incoming,
                avatarName: row.senderName.isEmpty ? "成员" : row.senderName
            )
        case .outgoing:
            bubbleRow(row, side: .outgoing, avatarName: "我")
        }
    }

    /// 气泡行：头像 36pt 每消息独立（接收在左 / 发送在右），气泡本身见 MessageBubble。
    private func bubbleRow(
        _ row: GroupBubbleRow,
        side: BubbleSide,
        avatarName: String
    ) -> some View {
        HStack(alignment: .top, spacing: KnockTokens.spacingS) {
            if side == .incoming {
                groupAvatar(name: avatarName)
            }
            MessageBubble(
                text: row.text,
                side: side,
                isStreaming: row.type == "streaming",
                isRecalled: row.isRecalled,
                imageURL: row.imageId.isEmpty ? nil : model.imageURL(for: row),
                isImageMessage: !row.imageId.isEmpty,
                onImageTap: row.imageId.isEmpty ? nil : {
                    model.fullscreenImage = row
                    GroupSelfTestLog.add("group view fullscreen image row=\(row.id)")
                },
                senderName: row.kind == .incoming ? row.senderName : ""
            )
            if side == .outgoing {
                groupAvatar(name: avatarName)
            }
        }
        .frame(maxWidth: .infinity, alignment: side == .outgoing ? .trailing : .leading)
        // 长按菜单：敲敲自绘面板（替代系统 `.contextMenu` 的 iOS 26 液态玻璃）
        .knockContextMenu(actions: messageMenuActions(for: row))
    }

    private func groupAvatar(name: String) -> some View {
        KnockAvatar(name: name, size: KnockTokens.chatAvatarSize)
            .accessibilityHidden(true)
    }

    /// 行间距（计划书 1.1）：同人 10pt / 换人 18pt；时间分隔后 8pt；旁白/系统 12pt。
    private func topSpacing(at index: Int, row: GroupBubbleRow, in rows: [GroupBubbleRow]) -> CGFloat {
        guard index > 0 else { return 0 }
        if showsTimeSeparator(at: index, row: row) { return 8 }
        let previous = rows[index - 1]
        if row.kind == .narration || previous.kind == .narration { return 12 }
        if row.kind == .system || previous.kind == .system { return 12 }
        if row.kind != previous.kind { return 18 }
        if row.senderName != previous.senderName { return 18 }
        return 10
    }

    /// 群消息操作动作集合：复制 → 撤回（自己）/ 撤回这一段（AI 分段）→ 删除（本地）→ 重试。
    /// 0.4.2：**「删除（本地）」对所有已落库且未撤回的行开放**（US-1：我发的 / 角色发的 / 旁白 / 系统都可删），
    /// 走 shared `deleteGroupMessageAny`（只删消息域，记忆与印象保留）。
    /// 撤回类动作语义不变：outgoing 保留「撤回」，incoming `ai_json` 保留「撤回这一段」。
    private func messageMenuActions(for row: GroupBubbleRow) -> [KnockMenuAction] {
        var actions: [KnockMenuAction] = [
            KnockMenuAction("复制", systemImage: "doc.on.doc") {
                model.copy(row: row)
            }
        ]
        // 自己发出去的消息：撤回（群聊无「对方」语义，从本机群记录移除）
        if row.kind == .outgoing && row.messageId > 0 && !row.isRecalled {
            actions.append(
                KnockMenuAction("撤回", systemImage: "arrow.uturn.backward", role: .destructive) {
                    pendingOwnRecall = row
                }
            )
        }
        if row.kind == .incoming && row.type == "ai_json" {
            actions.append(
                KnockMenuAction("撤回这一段", systemImage: "arrow.uturn.backward", role: .destructive) {
                    pendingRecall = row
                }
            )
        }
        // 删除（本地）：0.4.2 起对所有发送者开放（不再限定 outgoing）。
        if row.messageId > 0 && !row.isRecalled {
            actions.append(
                KnockMenuAction("删除（本地）", systemImage: "trash", role: .destructive) {
                    pendingDelete = row
                }
            )
        }
        if row.type == "send_failed" || row.type == "gift_reply_failed" {
            actions.append(
                KnockMenuAction("重试", systemImage: "arrow.clockwise") {
                    model.retry(row: row)
                }
            )
        }
        return actions
    }

    private func showsTimeSeparator(at index: Int, row: GroupBubbleRow) -> Bool {
        guard !row.timeText.isEmpty else { return false }
        guard index > 0 else { return true }
        let previous = model.rows[index - 1]
        return row.createdAt.timeIntervalSince(previous.createdAt) >= 5 * 60
    }

    private var emptyState: some View {
        KnockEmptyState(
            title: "群里还没有消息",
            message: "说句话，让群成员依次回应你。",
            systemImage: "person.3.fill"
        )
        .padding(.top, 80)
        .padding(.horizontal, KnockTokens.spacingXS)
    }

    private func scrollToBottom(_ proxy: ScrollViewProxy) {
        guard !model.rows.isEmpty else { return }
        if reduceMotion {
            proxy.scrollTo("group-timeline-bottom", anchor: .bottom)
        } else {
            withAnimation(.easeOut(duration: 0.18)) {
                proxy.scrollTo("group-timeline-bottom", anchor: .bottom)
            }
        }
    }

    private var ownRecallAlertBinding: Binding<Bool> {
        Binding(
            get: { pendingOwnRecall != nil },
            set: { if !$0 { pendingOwnRecall = nil } }
        )
    }

    private var deleteAlertBinding: Binding<Bool> {
        Binding(
            get: { pendingDelete != nil },
            set: { if !$0 { pendingDelete = nil } }
        )
    }

    private var recallAlertBinding: Binding<Bool> {
        Binding(
            get: { pendingRecall != nil },
            set: { if !$0 { pendingRecall = nil } }
        )
    }

    private var errorAlertBinding: Binding<Bool> {
        Binding(
            get: { model.errorText != nil },
            set: { if !$0 { model.clearError() } }
        )
    }
}

// MARK: - 成员列表 Sheet（成员 / 禁言 / 权限 / 自动互动开关 / 移出成员）

struct GroupMembersSheet: View {
    /// 直接观察群聊 ViewModel：detail / 自动互动 / 移出成员都从这里读，
    /// 避免用值快照导致「移出后成员列表不刷新」（0.4.3 实测缺陷）。
    @ObservedObject var model: GroupChatViewModel

    @Environment(\.dismiss) private var dismiss
    @State private var showGroupKnowledge = false
    @State private var autoEnabled: Bool = false
    /// 默认展开为大尺寸（成员列表可见；系统默认会选最小 detent）
    @State private var detent: PresentationDetent = .large
    /// 0.4.3 R1：待移出成员（二次确认）
    @State private var pendingRemove: GroupMemberItem?
    /// 0.4.3 R1：移除请求进行中
    @State private var isRemoveBusy = false
    /// 0.4.3 R1：Sheet 内联结果提示（「已移出 X」/ 错误原因）
    @State private var removeNotice: String?
    @State private var removeNoticeIsError = false

    /// 群详情（来自 ViewModel，随移出成员刷新）
    private var detail: GroupDetailItem? { model.detail }
    private var isBusy: Bool { model.isAutoBusy }
    /// 0.4.3 R1：仅剩 1 人时移除入口禁用（与 shared 侧「至少保留一位成员」同口径）
    private var canRemoveMember: Bool { model.canRemoveMember }

    var body: some View {
        VStack(spacing: 0) {
            header
            ScrollView {
                VStack(spacing: KnockTokens.spacingL) {
                    if let detail {
                        infoPanel(detail)
                        autoPanel(detail)
                        if !model.isTempGroup {
                            Button("群知识库授权", systemImage: "books.vertical") { showGroupKnowledge = true }
                                .frame(minHeight: 44)
                        }
                        if let removeNotice {
                            removeNoticeRow(removeNotice)
                        }
                        membersPanel(detail)
                    } else {
                        loadingRow
                    }
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.vertical, KnockTokens.spacingM)
            }
            .scrollIndicators(.hidden)
            .knockScrollEdgeEffectHidden()
        }
        .background(KnockTokens.canvas)
        .knockHideToolbar()
        .presentationDetents([.large, .medium], selection: $detent)
        .sheet(isPresented: $showGroupKnowledge) {
            GroupKnowledgeGrantView(sessionId: model.sessionId)
        }
        .presentationBackground(KnockTokens.canvas)
        // 0.4.3 R1：移出成员二次确认（敲敲自绘面板；文案写明历史发言 / 记忆保留）
        .knockConfirmDialog(
            isPresented: removeConfirmBinding,
            title: "移出「\(pendingRemove?.name ?? "")」？",
            message: "TA 在本群的历史发言会保留（群历史不删）；与 TA 的记忆、关系与印象不受影响。移出后 TA 不会再参与本群聊天。",
            confirmTitle: "移出",
            isDestructive: true
        ) {
            guard let member = pendingRemove else { return }
            pendingRemove = nil
            runRemove(member)
        }
        .onAppear {
            autoEnabled = detail?.autoEnabled ?? false
            // 0.4.3 R1 自检：`--group-member-remove-selftest` 走真实移除链路（不弹确认框），
            // 断言「成员真的从 members 消失 + 历史消息/记忆行数不变」由外部 sqlite3 复核。
            if ProcessInfo.processInfo.arguments.contains("--group-member-remove-selftest") {
                Task {
                    try? await Task.sleep(nanoseconds: 1_200_000_000)
                    guard canRemoveMember, let target = detail?.members.last else {
                        GroupSelfTestLog.add(
                            "group members remove selftest SKIP reason=canRemove\(canRemoveMember) " +
                            "members=\(detail?.members.count ?? 0)"
                        )
                        return
                    }
                    GroupSelfTestLog.add(
                        "group members remove selftest start session=\(detail?.sessionId ?? "-") " +
                        "member=\(target.id):\(target.name) beforeMembers=\(detail?.members.count ?? -1)"
                    )
                    runRemove(target)
                    for _ in 0..<40 where isRemoveBusy {
                        try? await Task.sleep(nanoseconds: 250_000_000)
                    }
                    try? await Task.sleep(nanoseconds: 800_000_000)
                    let stillPresent = detail?.members.contains { $0.id == target.id } ?? true
                    GroupSelfTestLog.add(
                        "group members remove selftest RESULT PASS=\(!stillPresent) notice=\(removeNotice ?? "-") " +
                        "afterMembers=\(detail?.members.count ?? -1) stillPresent=\(stillPresent)"
                    )
                }
            }
            // 自动化取证钩子：`--group-member-remove-demo` 打开成员 Sheet 后直接弹出移出确认（无触控截图用）
            if ProcessInfo.processInfo.arguments.contains("--group-member-remove-demo") {
                Task {
                    try? await Task.sleep(nanoseconds: 900_000_000)
                    guard canRemoveMember, let target = detail?.members.last else {
                        GroupSelfTestLog.add(
                            "group members remove demo SKIP reason=canRemove\(canRemoveMember) " +
                            "members=\(detail?.members.count ?? 0)"
                        )
                        return
                    }
                    pendingRemove = target
                    GroupSelfTestLog.add(
                        "group members remove demo confirm opened member=\(target.id) name=\(target.name) " +
                        "canRemove=\(canRemoveMember)"
                    )
                }
            }
        }
        .onChange(of: detail?.autoEnabled) { _, newValue in
            autoEnabled = newValue ?? false
        }
    }

    private var removeConfirmBinding: Binding<Bool> {
        Binding(
            get: { pendingRemove != nil },
            set: { if !$0 { pendingRemove = nil } }
        )
    }

    /// 0.4.3 R1：执行移出（成功 → 内联「已移出」；失败 → 内联错误）。
    private func runRemove(_ member: GroupMemberItem) {
        guard !isRemoveBusy else { return }
        isRemoveBusy = true
        Task {
            let error = await model.removeMember(member)
            isRemoveBusy = false
            if let error {
                removeNotice = "移出失败：\(error)"
                removeNoticeIsError = true
            } else {
                removeNotice = "已移出「\(member.name)」"
                removeNoticeIsError = false
            }
            GroupSelfTestLog.add(
                "group members remove result member=\(member.id) name=\(member.name) " +
                "ok=\(error == nil) error=\(error ?? "-")"
            )
        }
    }

    // MARK: 顶栏

    private var header: some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockText("群成员", role: .pageTitle, lineLimit: 1)
            Spacer(minLength: KnockTokens.spacingS)
            KnockCloseButton(label: "关闭群成员") { dismiss() }
        }
        .padding(.horizontal, KnockTokens.screenPadding)
        .frame(minHeight: KnockTokens.headerHeight)
        .background(KnockTokens.canvas)
        .overlay(alignment: .bottom) {
            Rectangle()
                .fill(KnockTokens.stroke)
                .frame(height: KnockTokens.hairline)
        }
    }

    private var loadingRow: some View {
        HStack(spacing: KnockTokens.spacingM) {
            ProgressView().controlSize(.small).tint(KnockTokens.electric)
            KnockText("读取群成员…", role: .caption, color: KnockTokens.textSecondary)
            Spacer(minLength: 0)
        }
        .padding(KnockTokens.spacingL)
        .background(Capsule(style: .continuous).fill(KnockTokens.panel))
        .overlay {
            Capsule(style: .continuous)
                .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
        }
    }

    // MARK: 群资料

    private func infoPanel(_ detail: GroupDetailItem) -> some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                KnockGroupTitle(title: "群资料", systemImage: "person.3.fill")
                infoRow("群名", detail.name)
                infoRow("模式", detail.modeText)
                infoRow("成员", "\(detail.memberCount) 人")
                infoRow("禁言", detail.mutedCount == 0 ? "无" : "\(detail.mutedCount) 人")
                if !detail.rules.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                        KnockText("群规则", role: .caption, color: KnockTokens.textSecondary)
                        KnockText(detail.rules, role: .caption, color: KnockTokens.textPrimary, lineSpacing: 3)
                    }
                }
            }
        }
    }

    private func infoRow(_ label: String, _ value: String) -> some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockText(label, role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
            Spacer(minLength: KnockTokens.spacingS)
            KnockText(value, role: .captionStrong, lineLimit: 1)
        }
        .frame(minHeight: 24)
    }

    // MARK: 自动互动

    private func autoPanel(_ detail: GroupDetailItem) -> some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                KnockGroupTitle(title: "自动互动", systemImage: "bolt.fill")
                Toggle(isOn: Binding(
                    get: { autoEnabled },
                    set: { value in
                        autoEnabled = value
                        model.toggleAutoChat(value)
                    }
                )) {
                    VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                        KnockText("自动互动", role: .rowTitle, lineLimit: 1)
                        KnockText(
                            detail.autoEnabled ? detail.autoStatus : "本群已关闭",
                            role: .caption,
                            color: KnockTokens.textSecondary,
                            lineLimit: 2
                        )
                    }
                }
                .tint(KnockTokens.electric)
                .disabled(isBusy)

                infoRow("总自动内容开关", detail.autoMasterEnabled ? "已开启" : "已关闭")
                infoRow("轮数上限", "\(detail.autoMaxRounds) 轮")
                if !detail.autoMasterEnabled {
                    KnockText(
                        "总自动内容开关关闭时，即使群开关打开也不会自动产生轮次。",
                        role: .caption,
                        color: KnockTokens.textTertiary,
                        lineSpacing: 2
                    )
                }
                KnockText(
                    "自动互动在前台或系统允许的后台时机运行，可能不是准点触发。",
                    role: .caption,
                    color: KnockTokens.textTertiary,
                    lineSpacing: 2
                )
            }
        }
    }

    // MARK: 移除结果提示（Sheet 内联）

    private func removeNoticeRow(_ text: String) -> some View {
        HStack(spacing: KnockTokens.spacingS) {
            Image(systemName: removeNoticeIsError ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                .font(.system(size: 14, weight: .heavy))
                .foregroundStyle(removeNoticeIsError ? KnockTokens.dangerBright : KnockTokens.electric)
            KnockText(text, role: .captionStrong, lineLimit: 2)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, KnockTokens.spacingL)
        .padding(.vertical, KnockTokens.spacingM)
        .background(Capsule(style: .continuous).fill(KnockTokens.panel))
        .overlay {
            Capsule(style: .continuous)
                .strokeBorder(
                    removeNoticeIsError ? KnockTokens.danger : KnockTokens.stroke,
                    lineWidth: KnockTokens.strokeWidth
                )
        }
        .accessibilityLabel(text)
    }

    // MARK: 成员

    private func membersPanel(_ detail: GroupDetailItem) -> some View {
        VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
            KnockGroupTitle(title: "成员（\(detail.memberCount) 人 · 禁言=权限）")
                .padding(.horizontal, KnockTokens.spacingXS)
            ForEach(detail.members) { member in
                memberRow(member)
            }
            KnockText(
                canRemoveMember
                    ? "成员权限：「禁言」或「可发言」。行尾「⋯」→「移出群聊」可移除成员；历史发言与记忆保留。"
                    : "成员权限：「禁言」或「可发言」。至少保留一位成员，当前无法再移出。",
                role: .caption,
                color: KnockTokens.textTertiary,
                lineSpacing: 2
            )
            .padding(.horizontal, KnockTokens.spacingXS)
        }
    }

    private func memberRow(_ member: GroupMemberItem) -> some View {
        HStack(spacing: KnockTokens.spacingM) {
            KnockAvatar(avatarId: member.avatarId, name: member.name, size: KnockTokens.rowIconSize)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                KnockText(member.name, role: .rowTitle, lineLimit: 1)
                if !member.title.isEmpty {
                    KnockText(member.title, role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
                }
                if !member.isResolved {
                    KnockText("资料未同步", role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
                }
            }
            Spacer(minLength: KnockTokens.spacingS)
            KnockBadge(text: member.permissionText, variant: member.isMuted ? .danger : .neutral)
            removeMenuButton(member)
        }
        .padding(.horizontal, KnockTokens.rowPaddingLeading)
        .padding(.trailing, KnockTokens.rowPaddingTrailing)
        .padding(.vertical, KnockTokens.spacingS)
        .frame(minHeight: KnockTokens.rowHeight)
        .background {
            Capsule(style: .continuous)
                .fill(KnockTokens.row)
                .overlay(KnockCheckerOverlay())
                .clipShape(Capsule(style: .continuous))
        }
        .overlay {
            Capsule(style: .continuous)
                .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
        }
    }

    /// 行尾「⋯」：自绘菜单「移出群聊」→ 二次确认。只剩 1 人时禁用。
    private func removeMenuButton(_ member: GroupMemberItem) -> some View {
        Button {
            showMemberMenu(member)
        } label: {
            Image(systemName: "ellipsis")
                .font(.system(size: 13, weight: .heavy))
                .foregroundStyle(canRemoveMember ? KnockTokens.textPrimary : KnockTokens.textTertiary)
                .frame(width: 28, height: 28)
                .background(Circle().fill(KnockTokens.panel))
                .overlay {
                    Circle().strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
                }
                .frame(width: 40, height: 40)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!canRemoveMember)
        .accessibilityLabel("\(member.name) 的更多操作")
        .accessibilityHint(canRemoveMember ? "可移出群聊" : "至少要保留一位成员")
    }

    private func showMemberMenu(_ member: GroupMemberItem) {
        KnockMenuCenter.shared.present(
            KnockMenuPresentation(
                title: member.name,
                actions: [
                    KnockMenuAction(
                        "移出群聊",
                        systemImage: "person.badge.minus",
                        role: .destructive,
                        isEnabled: canRemoveMember
                    ) {
                        pendingRemove = member
                    }
                ]
            )
        )
        GroupSelfTestLog.add(
            "group members menu opened member=\(member.id) name=\(member.name) canRemove=\(canRemoveMember)"
        )
    }
}

// MARK: - 0.4.2 群聊删除取证钩子闸门

/// 一次性闸门：同一 App 进程内只允许触发一次群聊删除类取证钩子。
/// （此前出现过钩子每次进页面重复触发的教训 → 进程级静态标记兜底，重入页面不再重跑。）
@MainActor
private enum GroupDeleteDemoHooks {
    static let hasAnyHook = ProcessInfo.processInfo.arguments.contains {
        $0 == "--group-clear-demo" || $0 == "--group-menu-any-demo" ||
            $0 == "--group-delete-any-demo" || $0 == "--group-clear-selftest" ||
            $0 == "--group-recall-tombstone-demo"
    }
    static var didRun = false
}

/// 一次性闸门：`--tempgroup-chat-demo` 在进程内只发一条导演指令（进群重入不再重复发送）。
@MainActor
private enum TempGroupChatDemoGate {
    static var didRun = false
    static var actionsDidRun = false
    static var deleteDidRun = false
}

extension Notification.Name {
    /// T43 自检：请群聊页刷新最新一页（自动化钩子使用）
    static let groupSelfTestRefresh = Notification.Name("rhodeslink.group.selftest.refresh")
}

/// 0.4.3 临时群连续性验收钩子的一次性闸门（进程级）。
private enum GroupContinuityHook {
    static var didRun = false
}
