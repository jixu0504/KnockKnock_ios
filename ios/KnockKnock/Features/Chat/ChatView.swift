//
//  ChatView.swift
//  私聊页（P1 视觉重写，业务逻辑零改动）。
//
//  设计依据：docs/敲敲UI改版计划书-v1.1.md 图 A + 7.1 验收 12 条：
//  ① 顶部 44pt 自绘 `KnockHeader`（返回胶囊 + 左对齐 heavy 标题 + 右侧模式胶囊），隐藏系统导航栏；
//  ② 中部纯黑底 + 斜切迷彩纹理；白/蓝胶囊气泡（见 MessageBubble）+ 时间分隔 `- … -`；
//     消息区间距：同人 10pt / 换人 18pt / 页边距 12pt；头像 36pt 每消息独立；
//  ③ 底部仅输入栏（附件 + 描边胶囊输入框 + 黄色圆形发送/停止），聊天页隐藏 TabBar；
//  ④ 错误条 / 引用条换敲敲视觉（实色面板 + 1.5pt 描边 + 黄竖条），无毛玻璃；
//  ⑤ iOS 26+ `.scrollEdgeEffectHidden()` 关闭系统滚动边缘玻璃效果。
//
//  能力保留（与 T34/T42/T55/T59 完全一致）：
//  - 时间线按 `displayItems` 渲染（一条 ai_json → 旁白/台词交错多气泡），长按菜单/操作按 messageId 回落；
//  - 首屏滚动到底后开启上滑分页；前插锚点保持阅读位置；流式跟随滚动；
//  - 图片附件（PhotosPicker → shared 媒体入库 → sendImage）、全屏查看、本地删除二次确认；
//  - 模式切换（线上/线下/导演，写 chat_sessions.mode）、操作结果轻提示、自检钩子（--chat-ops /
//    --bubble-split / --mode-switch-* / --history-load-more / --image-send-demo）全部保留。
//

import SwiftUI
import Combine
import PhotosUI

struct ChatView: View {
    /// 端到端照片调试钩子的一次性闸门（防止每次进入聊天页重复自动发送）。
    static var photoE2EDidRun = false
    /// PLF 私聊取证钩子的一次性闸门。
    private static var plfChatE2EDidRun = false
    /// 看图/保存截图钩子的一次性闸门。
    static var imagePreviewDidRun = false
    /// 确认弹窗截图钩子的一次性闸门。
    static var confirmDialogDidRun = false
    /// 删除自检钩子的一次性闸门。
    static var deleteSelftestDidRun = false
    @StateObject private var model: ChatViewModel
    @EnvironmentObject private var router: AppRouter
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dismiss) private var dismiss
    /// Mac 分栏注入的弹窗左基准（nil = 居中，iOS 原样）。
    @Environment(\.knockDialogLeadingInset) private var dialogLeadingInset
    /// 首屏滚到底完成后才允许上滑分页（否则初始布局时顶部 header 的 onAppear 会误触发预加载）
    @State private var didInitialScroll = false
    /// T42：图片附件选择（+ → PhotosPicker → shared 媒体入库 → 引擎发送）
    @State private var pickedPhotoItem: PhotosPickerItem?
    @State private var isPhotoPickerPresented = false
    /// 表情选择面板（仅线上模式；表情不进识图管线）
    @State private var isEmojiPickerPresented = false
    /// T42：等待删除确认的消息（本地删除）
    @State private var pendingDeleteMessage: ChatMessage?
    @State private var isClearHistoryPresented = false
    /// T55：聊天模式选择弹窗（线上 / 线下 / 导演）
    @State private var isModePickerPresented = false
    /// H3：心跳状态卡（点顶栏心跳指示器展开）
    /// Mac 分栏模式：列表常驻左侧，聊天页不再需要返回键，也不重复加页边距。
    private let embeddedInSplit: Bool
    /// Mac 分栏模式下由右栏容器自绘顶栏，聊天页不再画自己的顶栏。
    private let showsHeader: Bool
    /// 顶部「消息滚到顶栏下方渐隐」的边界效果（默认关；仅 Mac 分栏传开，iOS 行为不变）。
    private let showsTopScrollFade: Bool

    init(
        sessionId: String,
        embeddedInSplit: Bool = false,
        showsHeader: Bool = true,
        showsTopScrollFade: Bool = false
    ) {
        _model = StateObject(wrappedValue: ChatViewModel(sessionId: sessionId))
        self.embeddedInSplit = embeddedInSplit
        self.showsHeader = showsHeader
        self.showsTopScrollFade = showsTopScrollFade
    }

    var body: some View {
        VStack(spacing: 6) {
            if showsHeader { header }
            // 参考图：消息 + 输入栏同处一块内凹圆角面板
            VStack(spacing: 0) {
                timeline
                composerStack
            }
            // Mac 分栏里右栏已是一块独立面板：再铺一层 chatPanel（纯黑）会在面板上
            // 切出一个色差明显的黑框，消息与输入栏会与左栏底色脱节，故分栏时留透明。
            .background {
                if !embeddedInSplit {
                    KnockTokens.chatPanel
                    KnockDotOverlay().opacity(0.5)
                }
            }
            .overlay {
                if !embeddedInSplit {
                    RoundedRectangle(cornerRadius: KnockTokens.chatPanelRadius, style: .continuous)
                        .strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth)
                        .allowsHitTesting(false)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: KnockTokens.chatPanelRadius, style: .continuous))
            .padding(.horizontal, embeddedInSplit ? 0 : KnockTokens.chatPanelInset)
            .padding(.bottom, 4)
        }
        .background {
            // 分栏时右栏容器（MacChatPane）已提供背景与纹理，聊天页不再叠自己的一层，
            // 否则迷彩 + chatPanel 两层叠在面板上会形成一块明显更黑的内嵌框。
            if embeddedInSplit {
                Color.clear
            } else {
                chatBackground
            }
        }
        // 计划书 2.3 / 7.1-9：隐藏系统导航栏与 TabBar，顶栏自绘
        .knockHideToolbar()
        .knockHideTabBar()
        // 键盘避让由 GlassInputBar 显式监听抬升（此处禁用系统自动推导，避免双重偏移）
        .ignoresSafeArea(.keyboard, edges: .bottom)
        // T55：模式弹窗（自绘敲敲面板，替代系统 confirmationDialog）
        .overlay {
            if isModePickerPresented {
                modePickerOverlay
            }
        }
        .task {
            await model.load()
            // 0.4.5 删除链路自检（仅启动参数）：断言确认弹窗执行顺序 + 走真实删除路径
            await runChatDeleteSelftestIfNeeded()
            // v0.4.0 端到端验证钩子（仅启动参数）：自动发送指定文本，等待照片生成并落日志
            // 用法：--photo-e2e-test "<用户消息>"；配合 --imagegen-setup 注入生图 Key。
            // **只跑一次**：ChatView.task 会在每次进入/切换会话时重跑，若不设一次性标志
            // 会反复自动发消息（真机调试时曾误触发，务必保持此防抖）。
            // 截图/验证钩子：`--image-preview-hold` 打开最近一张图片的全屏查看并停留；
            // 附带 `--image-save-test` 时自动保存一次到相册并记录结果（仅启动参数触发）。
            // 截图钩子：`--confirm-dialog-demo` 打开「删除这条消息？」确认弹窗并停留（验证自绘风格）。
            if ChatView.confirmDialogDidRun == false,
               ProcessInfo.processInfo.arguments.contains("--confirm-dialog-demo") {
                ChatView.confirmDialogDidRun = true
                try? await Task.sleep(nanoseconds: 1_800_000_000)
                if let message = model.messages.last(where: { $0.id > 0 }) {
                    pendingDeleteMessage = message
                    SelfTestLog.add("confirm dialog demo messageId=\(message.id)")
                }
            }
            if ChatView.imagePreviewDidRun == false,
               ProcessInfo.processInfo.arguments.contains("--image-preview-hold") {
                ChatView.imagePreviewDidRun = true
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                if let imageMessage = model.messages.last(where: { $0.isImage && model.imageURL(for: $0) != nil }) {
                    model.fullscreenImage = imageMessage
                    SelfTestLog.add("image preview hold messageId=\(imageMessage.id)")
                    if ProcessInfo.processInfo.arguments.contains("--image-save-test"),
                       let url = model.imageURL(for: imageMessage) {
                        KnockPhotoSaver.save(fileURL: url) { reason in
                            SelfTestLog.add("image save test result=\(reason ?? "已保存到相册")")
                            NSLog("[KnockKnock][ImageSaveTest] %@", reason ?? "ok")
                        }
                    }
                }
            }
            if ChatView.photoE2EDidRun == false,
               let idx = ProcessInfo.processInfo.arguments.firstIndex(of: "--photo-e2e-test"),
               idx + 1 < ProcessInfo.processInfo.arguments.count {
                ChatView.photoE2EDidRun = true
                let text = ProcessInfo.processInfo.arguments[idx + 1]
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                SelfTestLog.add("photo e2e send text=\(text)")
                model.draft = text
                model.send()
                // 等聊天回合 + 照片生成（预算 120s）：先是 pending，出图后回 idle
                var waited = 0
                while waited < 120 {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    waited += 1
                    if case .failed = model.photoState { break }
                    if waited > 3, model.photoState == .idle { break }
                }
                SelfTestLog.add("photo e2e done state=\(model.photoState) waited=\(waited)s")
            }
            // 清理钩子：`--purge-message-ids 1,2,3` 在指定会话里删除消息（仅调试/清理测试残留）
            if let idx = ProcessInfo.processInfo.arguments.firstIndex(of: "--purge-message-ids"),
               idx + 1 < ProcessInfo.processInfo.arguments.count {
                let ids = ProcessInfo.processInfo.arguments[idx + 1]
                    .split(separator: ",").compactMap { Int64($0.trimmingCharacters(in: .whitespaces)) }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                for id in ids {
                    let msg = ChatMessage(
                        id: id, side: .incoming, text: "", isStreaming: false,
                        narration: "", timeText: "", imageId: "", isRecalled: false,
                        type: "text", mode: ""
                    )
                    model.deleteLocal(msg)
                    SelfTestLog.add("[PURGE] delete id=\(id) session=\(model.sessionIdForAutomation)")
                    try? await Task.sleep(nanoseconds: 400_000_000)
                }
            }
            // PLF 私聊取证钩子：`--plf-chat-e2e` 自动发一条消息并记录回复（只跑一次）
            if ChatView.plfChatE2EDidRun == false,
               ProcessInfo.processInfo.arguments.contains("--plf-chat-e2e") {
                // 安全闸门：只允许在「显式期望的会话」里发测试消息，避免落到别的会话（例如用户正在聊的角色）。
                if let idx = ProcessInfo.processInfo.arguments.firstIndex(of: "--plf-chat-expect"),
                   idx + 1 < ProcessInfo.processInfo.arguments.count {
                    let expect = ProcessInfo.processInfo.arguments[idx + 1]
                    guard model.sessionIdForAutomation == expect else {
                        SelfTestLog.add("[PLF-CHAT] skip: current=\(model.sessionIdForAutomation) expect=\(expect)")
                        return
                    }
                }
                ChatView.plfChatE2EDidRun = true
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                let args = ProcessInfo.processInfo.arguments
                func argValue(_ flag: String) -> String? {
                    guard let i = args.firstIndex(of: flag), i + 1 < args.count else { return nil }
                    return args[i + 1]
                }
                var texts: [String] = [argValue("--plf-chat-text") ?? "在吗"]
                if let t2 = argValue("--plf-chat-text2") { texts.append(t2) }
                if let t3 = argValue("--plf-chat-text3") { texts.append(t3) }
                for (index, text) in texts.enumerated() {
                    SelfTestLog.add("[LANG-CHAT] turn\(index + 1) send=\(text)")
                    var baseline = model.messages.last(where: { $0.side != .outgoing })?.id ?? 0
                    model.draft = text
                    model.send()
                    var waited = 0
                    var last = ""
                    while waited < 60 {
                        try? await Task.sleep(nanoseconds: 1_000_000_000)
                        waited += 1
                        if let msg = model.messages.last(where: { $0.side != .outgoing }), msg.id != baseline, !msg.text.isEmpty, !model.isStreaming {
                            last = msg.text
                            baseline = msg.id
                            break
                        }
                    }
                    SelfTestLog.add("[LANG-CHAT] turn\(index + 1) waited=\(waited)s reply=\(last.prefix(300))")
                    try? await Task.sleep(nanoseconds: 800_000_000)
                }
                SelfTestLog.add("[LANG-CHAT] done session=\(model.sessionIdForAutomation)")
            }
            // 新需求取证钩子：--chat-avatar-profile 自动触发「点头像进角色简介」同一路径
            if ProcessInfo.processInfo.arguments.contains("--chat-avatar-profile") {
                try? await Task.sleep(nanoseconds: 600_000_000)
                openRoleProfile()
            }
            await runEmojiLaunchHooksIfNeeded()
            // 敲敲自绘长按菜单演示/取证钩子（仅 --knock-menu-demo；对用户路径零影响）
            if ProcessInfo.processInfo.arguments.contains("--knock-menu-demo") {
                await runKnockMenuDemoIfNeeded()
            }
            // T42 消息操作自检（--chat-ops-selftest；真实引擎走撤回/重试/重说/继续/图片）
            if ChatOpsAutomation.isEnabled {
                Task { await ChatOpsAutomation.runIfNeeded(model: model) }
            }
            // 图片发送自检钩子（仅 --image-send-demo；走与 PhotosPicker 同一条 sendImage 路径）
            if ProcessInfo.processInfo.arguments.contains("--image-send-demo") {
                let renderer = UIGraphicsImageRenderer(size: CGSize(width: 320, height: 320))
                let image = renderer.image { ctx in
                    UIColor.systemTeal.setFill()
                    ctx.fill(CGRect(x: 0, y: 0, width: 320, height: 320))
                    UIColor.white.setFill()
                    ctx.fill(CGRect(x: 80, y: 80, width: 160, height: 160))
                }
                if let data = image.jpegData(compressionQuality: 0.8) {
                    ImageSendLog.add("image-send-demo generated bytes=\(data.count)")
                    model.sendImage(data, caption: "")
                } else {
                    ImageSendLog.add("image-send-demo FAILED to encode jpeg")
                }
            }
            // T55 模式切换 UI 演示/取证（仅 --mode-switch-ui-demo / --mode-switch-menu）：
            // 自动展开模式弹窗并依次切三模式，供 xcrun simctl 定时截图；对用户路径零影响。
            if ModeSwitchAutomation.isEnabled || ModeSwitchAutomation.isMenuShotEnabled {
                await ModeSwitchAutomation.run(
                    model: model,
                    presentPicker: { isModePickerPresented = true },
                    dismissPicker: { isModePickerPresented = false }
                )
            }
            // T59 气泡分段自检钩子（仅 --bubble-split-selftest）
            if BubbleSplitAutomation.isEnabled {
                Task { await BubbleSplitAutomation.runIfNeeded(model: model) }
            }
            // 历史分页自动化钩子（仅 --history-load-more；用于无 GUI 触控的模拟器证据）
            if ProcessInfo.processInfo.arguments.contains("--history-load-more") {
                for _ in 0..<50 where !model.paginationEnabledForUI {
                    try? await Task.sleep(nanoseconds: 100_000_000)
                }
                SelfTestLog.add("history automation: loadMore start loaded=\(model.loadedCount)/\(model.totalCount) hasMore=\(model.hasMoreHistory) enabled=\(model.paginationEnabledForUI)")
                await model.loadMore()
                await model.loadMore()
                SelfTestLog.add("history automation: done loaded=\(model.loadedCount)/\(model.totalCount) hasMore=\(model.hasMoreHistory)")
            }
            // 0.4.0 照片状态 UI 演示/取证（仅 --photo-ui-demo）：
            // 依次置 pending（停留 4s，其间第 3s 出现「取消」）→ failed（限流示例，停留）。
            if ChatViewModel.isPhotoUIDemoEnabled {
                await model.runPhotoUIDemoIfNeeded()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .shellSelfTestSendMessage)) { notification in
            model.send(notification.object as? String)
        }

        #if os(iOS)
        .sheet(isPresented: $isEmojiPickerPresented) {
            EmojiPickerSheet { emoji in
                isEmojiPickerPresented = false
                model.sendEmoji(emoji)
            } onCancel: {
                isEmojiPickerPresented = false
            }
        }
        #endif
        // T42 图片附件：PhotosPicker → Data → 缩放 → shared 媒体入库 → 引擎 sendImageMessage
        .photosPicker(
            isPresented: $isPhotoPickerPresented,
            selection: $pickedPhotoItem,
            matching: .images,
            photoLibrary: .shared()
        )
        .onChange(of: pickedPhotoItem) { _, item in
            guard let item else { return }
            let selectedRevision = model.timelineRevision
            Task {
                do {
                    guard let data = try await item.loadTransferable(type: Data.self) else {
                        SelfTestLog.add("chat image picker FAILED (no data)")
                        ImageSendLog.add("FAILED: PhotosPicker returned no data")
                        return
                    }
                    guard model.timelineRevision == selectedRevision else { return }
                    SelfTestLog.add("chat image picker bytes=\(data.count)")
                    ImageSendLog.add("picker bytes=\(data.count)")
                    model.sendImage(data, caption: model.draft)
                } catch {
                    SelfTestLog.add("chat image picker FAILED error=\(error.localizedDescription)")
                    ImageSendLog.add("FAILED: PhotosPicker loadTransferable \(error.localizedDescription)")
                }
                pickedPhotoItem = nil
            }
        }
        // T42 本地删除二次确认（对齐原版危险操作确认习惯）
        // 确认弹窗：敲敲自绘面板（与长按菜单同款），不用系统 `.alert`。
        .knockConfirmDialog(
            isPresented: deleteAlertBinding,
            title: "删除这条消息？",
            message: "仅从本机记录中删除，不会撤回或通知对方。此操作不可恢复。",
            confirmTitle: "删除",
            isDestructive: true
        ) {
            confirmPendingDelete()
        }
        .knockConfirmDialog(
            isPresented: $isClearHistoryPresented,
            title: "清空这段私聊？",
            message: "将删除本会话的全部聊天记录、存档和摘要，并停用由这些对话形成的记忆、印象与约定，后续聊天不再使用。角色人设、关系设置和知识库保留。此操作不可恢复。",
            confirmTitle: "清空记录",
            isDestructive: true
        ) {
            pickedPhotoItem = nil
            model.clearHistory()
        }
        // T42 图片全屏查看
        .knockFullScreen(item: $model.fullscreenImage) { message in
            FullScreenImageView(
                url: model.imageURL(for: message),
                caption: message.text,
                onClose: { model.fullscreenImage = nil }
            )
        }
        // T42 操作结果轻提示（复制/撤回/重说等 1.8s 自动消失）——敲敲黑底胶囊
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
        .onReceive(NotificationCenter.default.publisher(for: .chatOpsSelftestRefresh)) { _ in
            Task { await model.refresh() }
        }
        // 外部请求打开「聊天模式」弹窗（Mac 左栏「关键信息」入口 → 与顶栏模式胶囊同一套机制）
        .onReceive(NotificationCenter.default.publisher(for: .knockOpenChatModePicker)) { _ in
            isModePickerPresented = true
        }
    }

    // MARK: - 顶栏

    private var header: some View {
        HStack(spacing: KnockTokens.spacingS) {
            if !embeddedInSplit { backButton }
            Image("KnockPhone")
                .resizable()
                .scaledToFit()
                .frame(width: 34, height: 34)
                .accessibilityHidden(true)
            ConversationTitle(name: model.title, sessionID: model.sessionIdForAutomation,
                              latest: model.messages.last?.id ?? 0, count: model.messages.count,
                              mode: model.mode, streaming: model.isStreaming,
                              activityRevision: model.activityRevision)
            Spacer(minLength: 0)
            modeChip
            Menu {
                Button(role: .destructive) { isClearHistoryPresented = true } label: {
                    Label("清空聊天记录", systemImage: "trash")
                }
            } label: {
                Image(systemName: "ellipsis")
                    .font(.system(size: 17, weight: .bold))
                    .foregroundStyle(KnockTokens.textSecondary)
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .disabled(!model.hasLoaded || model.isActionBusy || model.isLoadingHistory || model.isLoadingMore)
            .accessibilityLabel("私聊选项")
        }
        .padding(.horizontal, KnockTokens.spacingM)
        .frame(minHeight: 54)
        .background(KnockTokens.chatHeaderBar, in: Capsule())
        .overlay(Capsule().strokeBorder(KnockTokens.stroke, lineWidth: KnockTokens.strokeWidth))
        .padding(.horizontal, embeddedInSplit ? 0 : KnockTokens.chatPanelInset)
        .padding(.top, KnockTokens.spacingXS)
    }

    private var backButton: some View {
        KnockExitKey(accessibilityLabel: "返回") {
            dismiss()
        }
    }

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
            .frame(minHeight: 32)
            .background(KnockTokens.chatRow, in: Capsule())
            .overlay(KnockDotOverlay().clipShape(Capsule()))
            .overlay(Capsule().strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth))
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(model.isModeBusy)
        .accessibilityLabel("切换聊天模式，当前\(model.modeText)")
        .accessibilityHint("线上 / 线下 / 导演，切换后下一轮回复生效")
    }

    // MARK: - 模式弹窗（自绘敲敲面板）

    private var modePickerOverlay: some View {
        ZStack {
            Color.black.opacity(0.55)
                .ignoresSafeArea()
                .onTapGesture { isModePickerPresented = false }

            // Mac 分栏注入左基准：面板贴着左栏右缘向右展开；iOS 未注入 → 居中（原样）
            HStack(spacing: 0) {
                if let inset = dialogLeadingInset {
                    Spacer().frame(width: inset)
                }
                dialogContent
                if dialogLeadingInset != nil { Spacer(minLength: 0) }
            }
        }
        .transition(.opacity)
    }

    @ViewBuilder
    private var dialogContent: some View {
            KnockDialogPanel(title: "切换模式") {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    ForEach(ChatViewModel.chatModes) { item in
                        modeOptionRow(item)
                    }
                    KnockText(
                        "线上：只写发送的文字；线下：面对面场景互动；导演：由你描述场景与事件。切换后下一轮回复生效。",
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
                        .font(.system(size: 13, weight: .heavy))
                        .foregroundStyle(KnockTokens.onElectric)
                }
            }
            .padding(.horizontal, 14)
            .frame(minHeight: 44)
            .background {
                Capsule(style: .continuous)
                    .fill(isCurrent ? KnockTokens.electric : KnockTokens.row)
            }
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
        .accessibilityLabel(isCurrent ? "\(item.label)，当前模式" : item.label)
        .accessibilityAddTraits(isCurrent ? [.isSelected] : [])
    }

    // MARK: - 心跳状态卡（H3）

    // MARK: - 底部组合（错误条 + 引用条 + 输入栏）

    /// 表情取证钩子（仅启动参数；普通启动直接返回）：--emoji-picker-demo / --emoji-send <id>。
    private func runEmojiLaunchHooksIfNeeded() async {
        let args = ProcessInfo.processInfo.arguments
        if args.contains("--emoji-picker-demo") {
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            isEmojiPickerPresented = true
        }
        guard let index = args.firstIndex(of: "--emoji-send"), index + 1 < args.count else { return }
        let emojiId = args[index + 1]
        try? await Task.sleep(nanoseconds: 1_200_000_000)
        let catalog = model.emojiCatalog()
        guard let emoji = catalog.first(where: { $0.id.caseInsensitiveCompare(emojiId) == .orderedSame }) else { return }
        model.sendEmoji(emoji)
    }

    private var composerStack: some View {
        VStack(spacing: 0) {
            if let err = model.errorText {
                errorBar(err)
            }
            if let quoted = model.quotedMessage {
                quoteBar(for: quoted)
            }
            #if os(macOS)
            // 桌面端不弹独立窗口：表情面板从输入栏正上方展开，随聊天区一起留在原窗口内。
            if isEmojiPickerPresented {
                EmojiPickerPanel { emoji in
                    isEmojiPickerPresented = false
                    model.sendEmoji(emoji)
                } onClose: {
                    isEmojiPickerPresented = false
                }
                .padding(.horizontal, KnockTokens.spacingM)
                .padding(.bottom, KnockTokens.spacingS)
                .transition(.opacity.combined(with: .move(edge: .bottom)))
            }
            #endif
            GlassInputBar(
                text: $model.draft,
                isStreaming: model.isStreaming,
                placeholder: "输入消息",
                onSend: { model.send() },
                onCancel: { model.cancel() },
                onAddAttachment: { isPhotoPickerPresented = true },
                onOpenEmoji: model.mode.lowercased() == "online" ? { isEmojiPickerPresented = true } : nil,
                showsBackdrop: !embeddedInSplit
            )
        }
        .animation(.easeOut(duration: 0.18), value: isEmojiPickerPresented)
    }

    /// 错误条：实色面板 + 1.5pt 描边 + 危险红图标（无毛玻璃）。
    private func errorBar(_ text: String) -> some View {
        HStack(spacing: KnockTokens.spacingS) {
            Image(systemName: "exclamationmark.circle.fill")
                .font(.system(size: 14, weight: .heavy))
                .foregroundStyle(KnockTokens.dangerBright)
            KnockText(text, role: .caption, color: KnockTokens.textPrimary, lineLimit: 2)
            Spacer(minLength: KnockTokens.spacingS)
            KnockCloseButton(label: "关闭错误提示") { model.clearError() }
        }
        .padding(.horizontal, KnockTokens.spacingM)
        .padding(.vertical, KnockTokens.spacingS)
        .background(KnockTokens.panel)
        .overlay(alignment: .top) {
            Rectangle().fill(KnockTokens.stroke).frame(height: KnockTokens.hairline)
        }
    }

    /// 引用条：2pt 黄竖条 + 次文字说明（黄仅竖条 2pt，面积远小于 5%）。
    private func quoteBar(for message: ChatMessage) -> some View {
        HStack(spacing: KnockTokens.spacingS) {
            Rectangle()
                .fill(KnockTokens.electric)
                .frame(width: 2, height: 26)
                .accessibilityHidden(true)
            KnockText(
                "引用 \(message.side == .outgoing ? "我" : model.title)：\(quotePreview(message.text))",
                role: .caption,
                color: KnockTokens.textSecondary,
                lineLimit: 1
            )
            Spacer(minLength: KnockTokens.spacingXS)
            KnockCloseButton(label: "取消引用") { model.clearQuote() }
        }
        .padding(.horizontal, KnockTokens.spacingM)
        .padding(.vertical, 6)
        .background(KnockTokens.panel)
        .overlay(alignment: .top) {
            Rectangle().fill(KnockTokens.stroke).frame(height: KnockTokens.hairline)
        }
    }

    private func quotePreview(_ text: String) -> String {
        String(text.replacingOccurrences(of: "\n", with: " ").prefix(40))
    }

    private var deleteAlertBinding: Binding<Bool> {
        Binding(
            get: { pendingDeleteMessage != nil },
            set: { if !$0 { pendingDeleteMessage = nil } }
        )
    }

    // MARK: - 背景（固定敲敲黑底 + 斜切迷彩，无毛玻璃）

    private var chatBackground: some View {
        GlassTokens.chatBackground
    }

    // MARK: - 时间线

    private var timeline: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 0) {
                    // 加载更早消息：仅在加载中显示小菊花（不显示说明性文案）
                    if model.hasMoreHistory && model.isLoadingMore {
                        ProgressView()
                            .controlSize(.small)
                            .tint(KnockTokens.electric)
                            .padding(.vertical, 10)
                    }

                    // 只有「首屏读完且确实没有消息」才显示空态：
                    // 打开会话的头几帧还没开始加载，若用 !isLoadingHistory 判断会闪一下空态。
                    if model.messages.isEmpty && model.didFinishInitialLoad {
                        emptyState
                    } else if model.messages.isEmpty {
                        // 加载中：留空（面板底色），避免空态约 1–2 帧的闪烁
                        Color.clear.frame(height: 1)
                    } else {
                        // T59：渲染派生显示项（ai_json 一条消息按旁白/台词段展开成多条独立气泡）
                        let items = model.displayItems
                        ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
                            VStack(spacing: 0) {
                                if item.showsTimeSeparator {
                                    TimeSeparator(text: item.timeText)
                                        .padding(.top, index == 0 ? 0 : 12)
                                }
                                displayRow(item)
                                    .padding(.top, topSpacing(for: item, at: index, in: items))
                            }
                            .id(item.id)
                            .onAppear { model.loadMoreIfNeeded(currentID: item.messageId) }
                            // 长按菜单：敲敲自绘面板（替代系统 `.contextMenu` 的 iOS 26 液态玻璃）
                            .knockContextMenu(actions: displayMenuActions(for: item))
                        }
                    }

                    // 0.4.0 照片生成占位：冲印中 / 失败重试（幂等插入，紧贴图片消息将要出现的位置）
                    if model.photoState != .idle {
                        photoPendingRow
                            .padding(.top, 10)
                            .transition(.opacity)
                    }

                    // Mac 分栏：时间线末尾的「· 以上为最新 ·」提示（参考图底部灰字，iOS 不显示）
                    if showsTopScrollFade && !model.messages.isEmpty {
                        KnockText(
                            "· 以上为最新 ·",
                            role: .caption,
                            color: KnockTokens.timestampText,
                            lineLimit: 1,
                            alignment: .center
                        )
                        .frame(maxWidth: .infinity)
                        .padding(.top, 14)
                        .accessibilityLabel("以上为最新消息")
                    }

                    Color.clear
                        .frame(height: 1)
                        .id("timeline-bottom")
                }
                .padding(.horizontal, 12)
                .padding(.top, 10)
                .padding(.bottom, 12)
            }
            // 首次出现时直接把内容定位到末尾：否则会先渲染最旧一屏，再由
            // scrollToBottom 动画滚到最新，观感上就是「打开会话时跳一下」。
            // 锚点必须是常量：若依赖 model.messages.isEmpty，加载中取值翻转会反复
            // 重建 ScrollView，连带取消加载任务，表现为「打开会话空白」。
            .defaultScrollAnchor(.bottom)
            // 短会话从顶端排版，避免延迟测量时旧的底部对齐偏移遮住末条消息。
            .defaultScrollAnchor(.top, for: .alignment)
            .scrollIndicators(.hidden)
            .scrollDismissesKeyboard(.interactively)
            .knockDismissComposerOnTap()
            // 计划书 7.1-9 / 第五章：iOS 26+ 关闭系统滚动边缘玻璃效果
            .knockScrollEdgeEffectHidden()
            // Mac 分栏：消息滚到顶栏下方时渐隐（macOS 26+ 走系统软边缘，低版本自绘遮罩）
            // 分栏时聊天页不再铺 chatPanel，渐隐色必须跟随右栏面板底，否则会留一条色差横带
            .knockTopScrollFade(
                enabled: showsTopScrollFade,
                tint: embeddedInSplit ? KnockTokens.panel : KnockTokens.chatPanel
            )
            // 只在「末尾新增」时滚到底（发送/首屏），前插更早消息时不打断阅读位置；
            // T59：以最后一个显示项 id/文本为准（一条消息展开多段后仍能跟随打字机滚动）。
            .onChange(of: model.displayItems.last?.id) { _, _ in
                // 首屏落位用无动画（配合 defaultScrollAnchor，正常情况下不会产生可见位移）
                let isFirstLayout = !didInitialScroll
                scrollToBottom(proxy, animated: !isFirstLayout)
                if isFirstLayout {
                    didInitialScroll = true
                    // 首屏滚动到底完成后再延迟开启分页：LazyVStack 初始布局的 onAppear
                    // 可能在滚到底后一拍才派发，立即开启会误触发一次预加载。
                    Task {
                        try? await Task.sleep(nanoseconds: 600_000_000)
                        model.enablePagination()
                    }
                }
            }
            .onChange(of: model.displayItems.last?.text ?? "") { _, _ in
                if model.isStreaming { scrollToBottom(proxy) }
            }
            // 0.4.0 照片状态气泡出现/切换（pending ↔ failed）→ 跟随到时间线末尾
            .onChange(of: model.photoState) { _, _ in
                scrollToBottom(proxy)
            }
            // 前插更早一页后，把原最早一条消息滚回顶部锚点（保持阅读位置；锚点 = 首段 item id）
            .onChange(of: model.prependGeneration) { _, _ in
                if let anchor = model.lastPrependAnchor {
                    proxy.scrollTo(model.scrollTargetID(forMessageID: anchor), anchor: .top)
                }
            }
            .task {
                if TimelineStress.isEnabled {
                    try? await Task.sleep(nanoseconds: 300_000_000)
                    scrollToBottom(proxy, animated: false)
                }
            }
        }
    }

    /// 消息区间距（计划书 1.1）：同人 10pt / 换人 18pt；时间分隔后 8pt；旁白行 12pt。
    private func topSpacing(for item: ChatDisplayItem, at index: Int, in items: [ChatDisplayItem]) -> CGFloat {
        guard index > 0 else { return 0 }
        if item.showsTimeSeparator { return 8 }
        let previous = items[index - 1]
        if item.type == .narration || previous.type == .narration { return 12 }
        if item.type == .system || previous.type == .system { return 12 }
        return previous.side == item.side ? 10 : 18
    }

    // MARK: - T59 显示项渲染（旁白/台词交错，每段一个气泡）

    @ViewBuilder
    private func displayRow(_ item: ChatDisplayItem) -> some View {
        switch item.type {
        case .narration:
            // 旁白：漫画旁白（左 2pt 黄竖条 + 斜体灰白字），无头像
            NarrationBubble(text: item.text, isStreaming: item.isStreaming)
        case .system:
            MessageBubble(text: item.text, side: .system)
        case .image:
            imageRow(item)
        case .emoji:
            emojiRow(item)
        case .dialogue:
            bubbleRow(item, side: .incoming)
        case .text:
            if item.side == .outgoing {
                bubbleRow(item, side: .outgoing)
            } else if item.side == .system {
                MessageBubble(text: item.text, side: .system)
            } else {
                bubbleRow(item, side: .incoming)
            }
        }
    }

    /// 台词 / 图片气泡行：头像 36pt 每消息独立（接收在左、发送在右），气泡本身见 MessageBubble。
    private func bubbleRow(
        _ item: ChatDisplayItem,
        side: BubbleSide,
        isImageMessage: Bool = false,
        imageURL: URL? = nil,
        onImageTap: (() -> Void)? = nil
    ) -> some View {
        HStack(alignment: .top, spacing: KnockTokens.spacingS) {
            if side == .incoming {
                messageAvatar(for: side)
            }
            MessageBubble(
                text: item.text,
                side: side,
                isStreaming: item.isStreaming,
                isRecalled: item.isRecalled,
                imageURL: imageURL,
                isImageMessage: isImageMessage,
                onImageTap: onImageTap
            )
            if side == .outgoing {
                messageAvatar(for: side)
            }
        }
        .frame(maxWidth: .infinity, alignment: side == .outgoing ? .trailing : .leading)
    }

    /// 聊天头像：角色侧走 `RoleAvatar`（敲敲素材/上传头像/首字占位），玩家侧首字占位。
    /// 角色侧头像可点击 → 打开角色简介页（与「联系人」页同一个 RoleDetailView）。
    @ViewBuilder
    private func messageAvatar(for side: BubbleSide) -> some View {
        if side == .outgoing {
            KnockAvatar(name: "我", size: KnockTokens.chatAvatarSize)
                .accessibilityHidden(true)
        } else {
            Button {
                openRoleProfile()
            } label: {
                RoleAvatar(avatarId: model.roleAvatarId, name: model.title, size: KnockTokens.chatAvatarSize)
            }
            .buttonStyle(.plain)
            .disabled(model.operatorId.isEmpty)
            .accessibilityLabel("查看\(model.title)的档案")
            .accessibilityHint("打开角色简介页")
        }
    }

    /// 头像点击统一入口：push 到聊天 Tab 自己的导航栈，返回键回到私聊（不跳转联系人 Tab）。
    private func openRoleProfile() {
        guard !model.operatorId.isEmpty else {
            SelfTestLog.add("chat avatar profile skipped (operatorId empty)")
            return
        }
        router.chatPath.append(Route.roleDetail(roleId: model.operatorId))
        SelfTestLog.add("chat avatar profile push roleId=\(model.operatorId) depth=\(router.chatPath.count)")
    }

    /// 表情消息行：本地资源小图，不套相框、不点开全屏（表情不是可放大的图片消息）。
    @ViewBuilder
    private func emojiRow(_ item: ChatDisplayItem) -> some View {
        let side: BubbleSide = item.side == .outgoing ? .outgoing : .incoming
        HStack(alignment: .top, spacing: KnockTokens.spacingS) {
            if side == .incoming { messageAvatar(for: side) }
            MessageBubble(
                text: item.text,
                side: side,
                emojiAssetName: item.emojiAssetName
            )
            if side == .outgoing { messageAvatar(for: side) }
        }
        .frame(maxWidth: .infinity, alignment: side == .outgoing ? .trailing : .leading)
    }

    /// 图片消息行：仍按整条消息渲染（不拆段），点击全屏（T42 路径不变）
    @ViewBuilder
    private func imageRow(_ item: ChatDisplayItem) -> some View {
        let message = model.baseMessage(for: item)
        let side: BubbleSide = item.side == .outgoing ? .outgoing : .incoming
        bubbleRow(
            item,
            side: side,
            isImageMessage: true,
            imageURL: message.flatMap { model.imageURL(for: $0) },
            onImageTap: {
                guard let message, model.imageURL(for: message) != nil else { return }
                model.fullscreenImage = message
                SelfTestLog.add("chat ops fullscreen image messageId=\(message.id)")
            }
        )
    }

    /// 长按菜单动作（敲敲自绘 `KnockMenuAction` 列表；顺序与系统版完全一致）：
    /// 复制当前段文本；其它操作按所属 messageId 落到整条消息（撤回/重说/删除等语义不变）。
    /// 旁白段与 Android 一致只给「复制」（旁白不属于可撤回的台词段）。
    private func displayMenuActions(for item: ChatDisplayItem) -> [KnockMenuAction] {
        if item.type == .narration {
            return [
                KnockMenuAction("复制", systemImage: "doc.on.doc") {
                    model.copyText(item)
                }
            ]
        }
        guard let message = model.baseMessage(for: item) else { return [] }
        var actions = messageMenuActions(for: message, copyText: item.text)
        // AI 消息的段级撤回（0.4.2 保留项）：只撤回当前这一段台词，其余段与整条消息都保留。
        // 整条消息的「撤回」已按产品决策移除（与「删除（本地）」等价）。
        if message.isAIMessage, message.id > 0, item.type != .image, item.type != .emoji {
            actions.insert(
                KnockMenuAction("撤回这一段", systemImage: "arrow.uturn.backward", role: .destructive) {
                    model.recallSegment(message, segmentIndex: Int32(item.segmentIndex))
                },
                at: min(2, actions.count) // 复制 / 引用 之后插入
            )
        }
        return actions
    }

    // MARK: - T42 消息长按菜单（对齐 Android MessageList.kt:532-563 的菜单项与条件）

    /// 消息操作动作集合：复制 → 引用 →（AI 段：撤回这一段）→ 重试 → 重说 → 继续说 → 删除（本地）。
    /// 与系统 `.contextMenu` 版的文案 / 图标 / 顺序 / 条件 / destructive 标记逐一对应。
    private func messageMenuActions(for message: ChatMessage, copyText: String? = nil) -> [KnockMenuAction] {
        var actions: [KnockMenuAction] = []

        actions.append(
            KnockMenuAction("复制", systemImage: "doc.on.doc") {
                if let copyText {
                    model.copyText(copyText, messageId: message.id)
                } else {
                    model.copyText(message)
                }
            }
        )
        if message.side != .system {
            actions.append(
                KnockMenuAction("引用", systemImage: "quote.bubble") {
                    model.quote(message)
                }
            )
        }
        // 0.4.2（产品决策）：私聊**去掉整条「撤回」** —— 它与「删除（本地）」结果完全一致
        // （都是删行 + 重算预览），只在「AI 正在生成回复」那一刻才有额外价值，而该场景
        // 已有独立的停止生成入口。段级撤回保留，见 displayMenuActions（AI 消息的「撤回这一段」）。
        // 重试：未送达 / 图片识别失败（引擎 retryFailedMessage / resumeImageReply）
        if message.isSendFailed || message.isFailedImage {
            actions.append(
                KnockMenuAction("重试", systemImage: "arrow.clockwise") {
                    model.retry(message)
                }
            )
        }
        if message.isAIMessage {
            actions.append(
                KnockMenuAction("重说", systemImage: "arrow.triangle.2.circlepath") {
                    model.regenerate(message)
                }
            )
            actions.append(
                KnockMenuAction("继续说", systemImage: "forward.end") {
                    model.continueGenerating(message)
                }
            )
        }
        // 删除（本地）：H5（0.6.0）「中断生成的消息可删除」。
        // 旧条件只有 `id > 0`（= 已落库行），导致两类残留永远删不掉：
        //   1) 生成中断/失败后残留的气泡（负数临时 id、isStreaming=false，文案「（已停止生成）」/「发送失败：…」）；
        //   2) 半截/未完成的 ai_json 与 send_failed / 图片识别失败行（长按菜单此前只在「重试」里出现）。
        // 新条件：只要**不在流式生成中**，落库行（send_failed / 识别失败 / ai_json 残段）与
        // 负数 id 的 AI 占位都可删。删除行为不变：
        //   - id > 0 → shared `deleteMessageLocal` 删行（顺带清 reply_turns，见 MessageRepository.deleteMessage）；
        //   - id <= 0 → shared 视作「已不存在」直接成功，`ChatViewModel` 的 `.remove(id)` 把该占位从时间线摘掉。
        // 仍在流式生成的那条不给删除（有独立的「停止生成」入口），避免与引擎回写竞争。
        let isResidualAI = message.type == "ai_json" && !message.isStreaming
        let isDetachedAIPlaceholder = message.id <= 0 && message.side == .incoming && !message.isStreaming
        let deletable = !message.isStreaming && (
            message.id > 0
                || message.isSendFailed
                || message.isFailedImage
                || isResidualAI
                || isDetachedAIPlaceholder
        )
        if deletable {
            actions.append(
                KnockMenuAction("删除（本地）", systemImage: "trash", role: .destructive) {
                    pendingDeleteMessage = message
                }
            )
        }
        return actions
    }

    /// 确认删除当前待删消息（弹窗回调；抽成方法便于自检复用）。
    private func confirmPendingDelete() {
        guard let message = pendingDeleteMessage else {
            SelfTestLog.add("delete confirm: pendingDeleteMessage=nil（顺序缺陷会走到这里）")
            return
        }
        pendingDeleteMessage = nil
        SelfTestLog.add("delete confirm execute messageId=\(message.id) side=\(message.side) type=\(message.type)")
        model.deleteLocal(message)
    }

    /// 自检：`--chat-delete-selftest`
    /// 1) 断言 KnockConfirmSequence 的执行顺序（回调先于关闭，回调里还能读到目标）；
    /// 2) 走真实「设置待删 → 确认删除」路径，检查 DB 行确实消失。
    private func runChatDeleteSelftestIfNeeded() async {
        guard ProcessInfo.processInfo.arguments.contains("--chat-delete-selftest"),
              ChatView.deleteSelftestDidRun == false else { return }
        ChatView.deleteSelftestDidRun = true
        try? await Task.sleep(nanoseconds: 2_000_000_000)

        // 1) 顺序断言
        var captured: String?
        var pending: String? = "target"
        KnockConfirmSequence.run(confirmed: true, onConfirm: { captured = pending }, close: { pending = nil })
        let orderOK = (captured == "target")
        SelfTestLog.add("delete selftest orderOK=\(orderOK) captured=\(captured ?? "nil")")

        // 2) 真实删除（入站 AI 消息）：在本页 VM 内真发一条消息，等回复落库后删它
        if !model.messages.contains(where: { $0.side != .outgoing && $0.id > 0 }) {
            model.draft = "自检：验证删除链路"
            model.send()
            for _ in 0..<120 where !model.messages.contains(where: { $0.side != .outgoing && $0.id > 0 }) {
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
        guard let target = model.messages.last(where: { $0.side != .outgoing && $0.id > 0 }) else {
            SelfTestLog.add("delete selftest SKIP: 没有可删的入站消息（等待超时）")
            return
        }
        pendingDeleteMessage = target
        confirmPendingDelete()
        var gone = false
        for _ in 0..<30 {
            try? await Task.sleep(nanoseconds: 300_000_000)
            if case .success(let page) = await AppGraphClient.shared.loadMessagePage(
                sessionId: model.sessionIdForAutomation, beforeId: 0, limit: 50
            ), !page.items.contains(where: { $0.id == target.id }) {
                gone = true
                break
            }
        }
        SelfTestLog.add(
            "delete selftest RESULT PASS=\(orderOK && gone) messageId=\(target.id) gone=\(gone)"
        )
    }

    // MARK: - 自绘菜单截图钩子（仅 --knock-menu-demo）

    /// 演示 / 取证钩子：等首屏消息加载后，用**真实**动作集合弹出一次自绘长按菜单并保持，
    /// 供 `xcrun simctl io <udid> screenshot` 定时截图（深/浅双主题）。
    /// 只由启动参数触发，对用户路径零影响；动作点击后仍走真实的 ChatViewModel 方法。
    private func runKnockMenuDemoIfNeeded() async {
        let deadline = Date().addingTimeInterval(30)
        while model.displayItems.isEmpty, Date() < deadline {
            try? await Task.sleep(nanoseconds: 200_000_000)
        }
        guard !model.displayItems.isEmpty else {
            SelfTestLog.add("knock-menu demo ABORT: no display items")
            return
        }
        // 优先选动作最多的那一条（AI 消息：复制/引用/重说/继续说/删除 等，最能覆盖面板样式）
        let best = model.displayItems
            .map { (item: $0, actions: displayMenuActions(for: $0)) }
            .max { $0.actions.count < $1.actions.count }
        try? await Task.sleep(nanoseconds: 1_200_000_000)
        let actions = best?.actions ?? []
        KnockMenuCenter.shared.present(
            KnockMenuPresentation(title: "消息操作", showsChecker: true, actions: actions)
        )
        SelfTestLog.add(
            "knock-menu demo presented actions=\(actions.count) titles=\(actions.map(\.title).joined(separator: "/"))"
        )
    }

    // MARK: - 0.4.0 照片生成占位（冲印中 / 失败重试）

    /// 时间线末尾的照片状态气泡：与接收侧消息同一行布局（角色头像 + 气泡）。
    /// 形状/配色/字体由 `PhotoPendingBubble` 负责（复用 `KnockBubbleShape(tail: .leading)`）；
    /// 本视图只把 `ChatViewModel.photoState` 映射成气泡参数，并在 `.idle` 时不渲染。
    @ViewBuilder
    private var photoPendingRow: some View {
        switch model.photoState {
        case .idle:
            EmptyView()
        case .pending(let stage):
            HStack(alignment: .top, spacing: KnockTokens.spacingS) {
                messageAvatar(for: .incoming)
                PhotoPendingBubble(
                    mode: .pending(stage: stage),
                    elapsed: model.photoElapsedSeconds > 0 ? "已等 \(model.photoElapsedSeconds) 秒" : nil,
                    onCancel: { model.cancelPhoto() }
                )
                Spacer(minLength: 0)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        case .failed(let reason, let retryable):
            HStack(alignment: .top, spacing: KnockTokens.spacingS) {
                messageAvatar(for: .incoming)
                PhotoPendingBubble(
                    mode: .failed(reason: reason, retryable: retryable),
                    onRetry: { model.retryPhoto() }
                )
                Spacer(minLength: 0)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    // MARK: - 空态（敲敲 E M P T Y 面板）

    private var emptyState: some View {
        KnockEmptyState(
            title: "还没有消息",
            message: "发一条消息，开始和\(model.title)的对话。",
            systemImage: "bubble.left.and.bubble.right"
        )
        .padding(.top, 80)
        .padding(.horizontal, KnockTokens.spacingXS)
    }

    private func scrollToBottom(_ proxy: ScrollViewProxy, animated: Bool = true) {
        guard !model.messages.isEmpty else { return }
        if reduceMotion || !animated {
            proxy.scrollTo("timeline-bottom", anchor: .bottom)
        } else {
            withAnimation(.easeOut(duration: 0.18)) {
                proxy.scrollTo("timeline-bottom", anchor: .bottom)
            }
        }
    }
}

// MARK: - 外部通知（Mac 左栏「关键信息」入口复用同一套模式切换）

extension Notification.Name {
    /// 请求打开聊天模式弹窗；`object` 可带 sessionId 以只作用于当前会话。
    static let knockOpenChatModePicker = Notification.Name("knockOpenChatModePicker")
}

// MARK: - 时间分隔条（图 A：`- 一分钟前 -` 灰色居中）

/// 时间分隔：13pt medium `#8A8A8E`，居中 `- … -`（计划书 1.1 / 7.1-7）。
struct TimeSeparator: View {
    var text: String

    var body: some View {
        KnockText(
            "- \(text) -",
            role: .caption,
            color: KnockTokens.timestampText,
            alignment: .center
        )
        .frame(maxWidth: .infinity)
        .padding(.vertical, 6)
        .accessibilityHidden(true)
    }
}

// MARK: - 顶部渐隐边界（Mac 分栏用）

extension View {
    /// 顶部「消息渐隐消失」边界：
    /// - macOS 26+：系统 `scrollEdgeEffectStyle(.soft, for: .top)`；
    /// - 更早系统（含 iOS）：自绘一条与面板底色**完全相同**的渐变遮罩（面板底 → 透明），
    ///   避免出现一条颜色对不上的横带。`enabled == false` 时原样返回（iOS 默认行为不变）。
    @ViewBuilder
    func knockTopScrollFade(enabled: Bool, tint: Color) -> some View {
        if enabled {
            #if os(macOS)
            if #available(macOS 26.0, *) {
                self.scrollEdgeEffectStyle(.soft, for: .top)
            } else {
                self.overlay(alignment: .top) {
                    LinearGradient(
                        colors: [tint, tint.opacity(0)],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .frame(height: 34)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
                }
            }
            #else
            self.overlay(alignment: .top) {
                LinearGradient(
                    colors: [tint, tint.opacity(0)],
                    startPoint: .top,
                    endPoint: .bottom
                )
                .frame(height: 34)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
            }
            #endif
        } else {
            self
        }
    }
}

// MARK: - 滚动边缘效果（iOS 26+ 条件编译）

extension View {
    /// 计划书第五章 / 7.1-9：关闭系统滚动边缘玻璃效果（仅 iOS 26+ 存在该 API）。
    /// iOS 走系统 API；macOS 由 `KnockMacCompat` 提供同名 no-op（AppKit 没有该效果）。
    @ViewBuilder
    func knockScrollEdgeEffectHidden() -> some View {
        #if os(iOS)
        if #available(iOS 26.0, *) {
            self.scrollEdgeEffectHidden()
        } else {
            self
        }
        #else
        self
        #endif
    }
}

// MARK: - T42 图片全屏查看

/// T42 图片全屏查看：黑底 + 等比缩放 + 关闭按钮（本地文件走 UIImage，远程走 AsyncImage）。
struct FullScreenImageView: View {
    let url: URL?
    let caption: String
    var onClose: () -> Void

    @State private var image: UIImage?
    /// 保存到相册的结果提示（nil = 不显示；1.8s 后自动消失）
    @State private var saveFeedback: String?
    @State private var isSaving = false

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let image {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFit()
                    .ignoresSafeArea()
            } else if let url, !url.isFileURL {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let loaded):
                        loaded.resizable().scaledToFit()
                    case .failure:
                        unavailable
                    default:
                        ProgressView().tint(KnockTokens.electric)
                    }
                }
            } else {
                unavailable
            }

            VStack {
                HStack {
                    Spacer()
                    KnockCloseButton(label: "关闭图片", action: onClose)
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.top, KnockTokens.spacingS)
                Spacer()
                // 右下角「保存到相册」（0.4.x）：只写入相册，不读相册、不上传。
                HStack {
                    Spacer()
                    saveButton
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.bottom, KnockTokens.spacingM)
                if !caption.isEmpty {
                    KnockText(
                        caption,
                        role: .caption,
                        color: KnockTokens.textOnDark,
                        lineSpacing: 3,
                        alignment: .center
                    )
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 24)
                    .padding(.bottom, 24)
                }
            }
        }
        .overlay(alignment: .top) {
            if let saveFeedback {
                KnockText(saveFeedback, role: .captionStrong, color: KnockTokens.textOnDark, lineLimit: 2)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(Capsule(style: .continuous).fill(KnockTokens.panelInset))
                    .padding(.top, 60)
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .transition(.opacity)
            }
        }
        .task(id: url) {
            guard let url, url.isFileURL else { return }
            let path = url.path
            image = await Task.detached(priority: .userInitiated) {
                UIImage(contentsOfFile: path)
            }.value
        }
        .onTapGesture { onClose() }
    }

    /// 右下角保存按钮（胶囊 + 相册图标；保存中显示进度，完成后显示「已保存」）。
    private var saveButton: some View {
        Button {
            guard !isSaving else { return }
            guard let url, url.isFileURL else {
                flash("这张图片没有本地文件，无法保存")
                return
            }
            isSaving = true
            KnockPhotoSaver.save(fileURL: url) { reason in
                isSaving = false
                if let reason {
                    flash(reason)
                } else {
                    flash("已保存到相册")
                    SelfTestLog.add("photo save to album ok path=\(url.lastPathComponent)")
                }
            }
        } label: {
            HStack(spacing: 6) {
                if isSaving {
                    ProgressView().tint(KnockTokens.canvas).scaleEffect(0.7)
                } else {
                    Image(systemName: "square.and.arrow.down")
                        .font(.system(size: 13, weight: .bold))
                }
                KnockText(isSaving ? "保存中" : "保存到相册", role: .captionStrong, color: KnockTokens.canvas, lineLimit: 1)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 9)
            .background(Capsule(style: .continuous).fill(KnockTokens.electric))
        }
        .buttonStyle(.plain)
        .disabled(isSaving || image == nil)
        .opacity(image == nil ? 0.4 : 1)
        .accessibilityLabel("保存到相册")
        .id("image-save-button")
    }

    /// 轻提示（复用聊天页同款黑底胶囊观感）。
    private func flash(_ text: String) {
        withAnimation(.easeOut(duration: 0.18)) { saveFeedback = text }
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 1_800_000_000)
            withAnimation(.easeIn(duration: 0.18)) {
                if saveFeedback == text { saveFeedback = nil }
            }
        }
    }

    private var unavailable: some View {
        VStack(spacing: KnockTokens.spacingS) {
            Image(systemName: "photo")
                .font(.system(size: 40, weight: .heavy))
            KnockText("图片无法显示", role: .caption, color: KnockTokens.textSecondary)
        }
        .foregroundStyle(KnockTokens.textTertiary)
    }
}

/// A single scheduled refresh at expiry. No per-second timer or network request.
/// 桥接回调若永不返回（workScope 已取消等），原实现会让 .task 永久挂起、标题栏永远空白，
/// 因此这里加了超时兜底；超时只做有限次重试，不引入常驻轮询。
private struct ConversationTitle: View {
    let name: String
    let sessionID: String
    let latest: Int64
    let count: Int
    let mode: String
    let streaming: Bool
    let activityRevision: Int
    @Environment(\.scenePhase) private var phase
    @State private var label = ""
    @State private var owner = ""
    @State private var loadedRevision: Int?
    @State private var expiresAt: Int64 = 0

    private var remaining: TimeInterval {
        Double(expiresAt) / 1000 - Date().timeIntervalSince1970
    }

    private var title: some View {
        KnockText(name, role: .pageTitle, lineLimit: 1, minimumScaleFactor: 0.7)
    }
    private var status: some View {
        let text = owner == sessionID && loadedRevision == activityRevision && !label.isEmpty && (expiresAt == 0 || remaining > 0) ? label : "暂无近况"
        return HStack(spacing: 4) {
            Image(systemName: text.contains("·") ? "mappin.circle.fill" : "clock")
                .accessibilityHidden(true)
            Text(verbatim: text).lineLimit(1).minimumScaleFactor(0.82)
        }
        .font(.system(size: 12, weight: .semibold, design: .rounded))
        .foregroundStyle(KnockTokens.textSecondary)
    }

    var body: some View {
        Group {
            if phase == .active {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 7) { title; status }.fixedSize(horizontal: true, vertical: false)
                    VStack(alignment: .leading, spacing: 1) { title; status }
                }
            } else { title }
        }
        .accessibilityElement(children: .combine)
        .task(id: "\(sessionID)|\(latest)|\(count)|\(mode)|\(streaming)|\(phase)|\(activityRevision)") {
            guard phase == .active else { return }
            if streaming, owner == sessionID, loadedRevision == activityRevision {
                // Before the next reply commits, keep the existing status until it expires.
                guard expiresAt > 0 else { return }
                let delay = remaining
                if delay > 0, delay < 86400 {
                    do { try await Task.sleep(for: .seconds(delay)) } catch { return }
                }
                guard !Task.isCancelled else { return }
                label = ""
                expiresAt = 0
                return
            }
            var retries = 0
            while !Task.isCancelled {
                guard let (text, until) = await AppGraphClient.shared.chatActivity(sessionID: sessionID, timeout: .seconds(4)) else {
                    // 桥接超时：最多重试两次后放弃，避免标题栏永久空白，也避免常驻轮询耗电。
                    guard retries < 2, !Task.isCancelled else { return }
                    retries += 1
                    do { try await Task.sleep(for: .seconds(1.5)) } catch { return }
                    continue
                }
                guard !Task.isCancelled else { return }
                label = text
                owner = sessionID
                loadedRevision = activityRevision
                expiresAt = until
                guard until > 0 else { return }
                let delay = remaining
                guard delay > 0, delay < 86400 else { return }
                do { try await Task.sleep(for: .seconds(delay)) }
                catch { return }
                guard !Task.isCancelled else { return }
                label = ""
                expiresAt = 0
                retries = 0
            }
        }
    }
}
