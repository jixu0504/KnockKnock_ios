//
//  MomentsView.swift
//  绳网（T50，与 Android 原版 MomentsScreen 对齐的最小完整面）：
//  - 时间线：头像 / 作者名 / 正文 / 图片 / 相对时间 / 点赞数 / 评论数
//  - 下拉刷新 + 上滑分页 + 空态 / 加载态 / 错误态
//  - 发布器：文本 + PhotosPicker 图片（图片先经 shared 媒体入库 → 发布媒体 ID）
//  - 点赞（即时反馈，失败回滚）、评论 Sheet（列表 + 输入 + 回复）、删除本人动态（二次确认）
//  - 数据全部来自 shared `MomentsBridge` 真实 SQLite（无 mock）
//  - T60：发布后干员 AI 评论/点赞有 10–30s 拟人随机延迟（oracle MomentReplyTask），故发布后短轮询
//    刷新 3 次（8s/20s/35s）+ 回前台刷新；评论数与点赞数随之更新。
//
//  敲敲视觉（P3）：隐藏系统导航栏 → `KnockHeader`（返回 + 黄色发布胶囊）；
//  动态 = 双列卡片，评论按需加载；
//  发布器/评论区 = 面板 + 胶囊输入 + 黄主按钮；删除确认 = 自绘 `KnockDialog`；无毛玻璃/渐变。
//

import PhotosUI
import ImageIO
import SwiftUI

struct MomentsView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.dismiss) private var dismiss

    @State private var items: [MomentItem] = []
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @State private var isLoading = false
    @State private var isLoadingMore = false
    @State private var hasMore = true
    @State private var errorText: String?
    @State private var toast: String?
    @State private var loadedOnce = false
    /// T60：发布后短轮询任务（干员 AI 评论延迟到达后刷新评论/点赞数）。
    @State private var replyPollTask: Task<Void, Never>?

    @State private var showComposer = false
    /// 038-A：指定角色发动态面板（角色选择 + 引导语）。
    @State private var showOperatorComposer = false
    @State private var commentTarget: MomentItem?
    @State private var deleteTarget: MomentItem?
    @State private var fullscreenImage: MomentItem?
    @State private var badgeText = ""

    private let pageSize = 20

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "Inter-Knot", showsBack: true, onBack: { dismiss() }, trailing: {
                    Button { showComposer = true } label: {
                        KnockText("发布", role: .rowTitle, color: KnockTokens.onElectric)
                            .padding(.horizontal, KnockTokens.spacingXL)
                            .frame(minHeight: 32)
                            .background(KnockTokens.electric, in: Capsule())
                            .frame(minHeight: 44)
                            .contentShape(Rectangle())
                    }
                        .buttonStyle(.plain)
                        .accessibilityLabel("发布动态")
                })

                ScrollView {
                    LazyVStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                        headerPanel

                        if let errorText {
                            KnockErrorPanel(title: "加载失败", message: errorText) {
                                Task { await reload() }
                            }
                        }

                        if isLoading && items.isEmpty {
                            KnockLoadingPanel("读取动态…")
                        } else if items.isEmpty && !isLoading {
                            KnockEmptyState(
                                title: "还没有动态",
                                message: "点右上角「发布」，分享今天的新鲜事。"
                            )
                        } else {
                            if typeSize.isAccessibilitySize || voiceOver {
                                feedColumn(items)
                            } else {
                                let lanes = feedLanes
                                HStack(alignment: .top, spacing: 10) {
                                    feedColumn(lanes.left)
                                    feedColumn(lanes.right).padding(.top, 18)
                                }
                            }

                            if isLoadingMore {
                                KnockLoadingPanel("加载更多…")
                            } else if !hasMore && !items.isEmpty {
                                KnockText("没有更多动态了", role: .caption, color: KnockTokens.textTertiary)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, KnockTokens.spacingM)
                            }
                        }
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingS)
                    .padding(.bottom, KnockTokens.spacingXL)
                }
                .scrollIndicators(.hidden)
                .knockScrollEdgeHidden()
                .refreshable { await reload() }
            }

            if let toast {
                VStack {
                    KnockToast(text: toast)
                        .padding(.top, KnockTokens.spacingS)
                        .transition(.opacity)
                    Spacer()
                }
            }
        }
        .knockHiddenNavigationBar()
        .task {
            guard !loadedOnce else { return }
            loadedOnce = true
            await reload()
            // 打开广场即清「新动态」角标（对齐 Android FeaturesScreen → markMomentsSeen）
            await environment.bridge.markMomentsSeen()
            // 动态入口角标 = 新动态 + 未读评论；用户已进入广场阅读，评论角标也应一并清除（否则红点永不消失）。
            await environment.bridge.markMomentCommentsRead()
            badgeText = ""
            // 截图/演示钩子（仅启动参数）：发表器 / 评论区。
            let args = ProcessInfo.processInfo.arguments
            if args.contains("--knock-moment-composer") {
                showComposer = true
            } else if args.contains("--knock-moment-comments"), let first = items.first {
                commentTarget = first
            } else if args.contains("--knock-moment-operator") {
                showOperatorComposer = true
            }
        }
        .onAppear {
            if loadedOnce { Task { await reload() } }
        }
        .sheet(isPresented: $showComposer) {
            MomentComposerView { published in
                if published {
                    // T60：干员 AI 评论/点赞在 10–30s 后才落库 → 先刷一次，再短轮询。
                    Task { await reload() }
                    scheduleReplyPolling()
                }
            }
            .environmentObject(environment)
            .presentationDetents([.large])
        }
        .sheet(isPresented: $showOperatorComposer) {
            OperatorMomentComposerView { published in
                if published {
                    // 角色动态落库后刷新列表（本条动态由角色发布，作者 = 该角色）。
                    Task { await reload() }
                    scheduleReplyPolling()
                }
            }
            .environmentObject(environment)
            .presentationDetents([.large])
        }
        .sheet(item: $commentTarget) { moment in
            MomentCommentsSheet(moment: moment) { newCount in
                if let index = items.firstIndex(where: { $0.id == moment.id }) {
                    items[index] = MomentItem(
                        copyOf: items[index],
                        commentCount: newCount
                    )
                }
            }
            .environmentObject(environment)
        }
        .knockFullScreen(item: $fullscreenImage) { moment in
            MomentFullscreenImage(imageId: moment.imageId) { fullscreenImage = nil }
        }
        .knockConfirmDialog(
            isPresented: Binding(
                get: { deleteTarget != nil },
                set: { if !$0 { deleteTarget = nil } }
            ),
            title: "删除这条动态？",
            message: "删除后无法恢复，该动态的点赞与评论会一并删除。",
            confirmTitle: "删除",
            isDestructive: true
        ) {
            if let target = deleteTarget {
                deleteTarget = nil
                Task { await deleteMoment(target) }
            }
        }
        .onChange(of: scenePhase) { _, phase in
            // T60：回前台刷新（后台期间 A7 catch-up 可能补上干员评论/点赞）。
            if phase == .active, loadedOnce {
                Task { await reload() }
            }
        }
        .onDisappear {
            replyPollTask?.cancel()
        }
    }

    /// T60：发布后干员 AI 评论/点赞有 10–30s 随机延迟；短轮询 3 次（8s/20s/35s，覆盖最晚 30s+执行）刷新评论与点赞数，
    /// 超过次数不再打扰（下拉刷新 / 回前台仍会刷新）。
    private func scheduleReplyPolling() {
        replyPollTask?.cancel()
        replyPollTask = Task {
            for seconds in [8, 20, 35] {
                try? await Task.sleep(nanoseconds: UInt64(seconds) * 1_000_000_000)
                if Task.isCancelled { return }
                await reload()
            }
        }
    }

    // MARK: - 顶部概览卡（真实计数）

    private var headerPanel: some View {
        HStack(spacing: KnockTokens.spacingS) {
            KnockText("已加载 \(items.count) 条\(badgeText.isEmpty ? "" : " · \(badgeText)")",
                      role: .captionStrong, color: KnockTokens.textSecondary)
            Spacer(minLength: 0)
            Button { showOperatorComposer = true } label: {
                Label("指定角色", systemImage: "person.crop.circle.badge.plus")
                    .knockFont(.captionStrong)
                    .foregroundStyle(KnockTokens.textPrimary)
                    .padding(.horizontal, KnockTokens.spacingM)
                    .frame(minHeight: 32)
                    .background(KnockTokens.row, in: Capsule())
                    .overlay(Capsule().strokeBorder(KnockTokens.stroke))
                    .frame(minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("指定角色发动态")
            .accessibilityIdentifier("moment-operator-publish")
        }
    }

    // MARK: - 时间线卡片

    // 只用内容估算列高，后续分页、图片解码和互动计数变化不会把已有卡片换列。
    private var feedLanes: (left: [MomentItem], right: [MomentItem]) {
        var lanes = [[MomentItem](), [MomentItem]()]
        var heights = [0, 18]
        for item in items {
            let lane = heights[0] <= heights[1] ? 0 : 1
            lanes[lane].append(item)
            let length = item.text.prefix(41).count
            let coverHeight = item.hasImage ? 150 : MomentBackdrop.forPost(item).estimatedHeight
            heights[lane] += 118 + coverHeight
                + 21 * ((length + 9) / 10) + (length > 40 ? 44 : 0)
        }
        return (lanes[0], lanes[1])
    }

    private func feedColumn(_ posts: [MomentItem]) -> some View {
        LazyVStack(spacing: 14) {
            ForEach(posts) { item in
                momentCard(item)
                    .onAppear {
                        if item.id == items.last?.id { Task { await loadMore() } }
                    }
            }
        }
        .frame(maxWidth: .infinity)
    }

    private func momentCard(_ item: MomentItem) -> some View {
        MomentFeedCard(item: item, openImage: { fullscreenImage = item }) {
            if item.isMine {
                // 动态操作菜单：敲敲自绘面板（替代系统 `Menu` 的 iOS 26 液态玻璃）
                Button {
                    KnockMenuCenter.shared.present(
                        KnockMenuPresentation(actions: [
                            KnockMenuAction("删除动态", systemImage: "trash", role: .destructive) {
                                deleteTarget = item
                            }
                        ])
                    )
                } label: {
                    Image(systemName: "ellipsis")
                        .font(.system(size: 13, weight: .heavy))
                        .foregroundStyle(KnockTokens.textSecondary)
                        .frame(width: 32, height: 26)
                        .background(Capsule(style: .continuous).fill(KnockTokens.rowIconWell))
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("动态操作")
                .accessibilityIdentifier("moment-menu-\(item.id)")
            }
        } interactions: {
            HStack(spacing: 0) {
                counter(item.isLiked ? "heart.fill" : "heart", item.likeCount, active: item.isLiked) {
                    Task { await toggleLike(item) }
                }
                .accessibilityLabel(item.isLiked ? "取消点赞" : "点赞")
                counter("bubble.right", item.commentCount) { commentTarget = item }
                    .accessibilityLabel("评论")
            }
        }
    }

    private func counter(_ symbol: String, _ count: Int, active: Bool = false,
                         action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 4) {
                Image(systemName: symbol).font(.system(size: 14, weight: .bold))
                Text(count.formatted(.number.notation(.compactName)))
                    .knockFont(.captionStrong).lineLimit(1).minimumScaleFactor(0.7)
            }
            .foregroundStyle(active ? KnockTokens.feedLink : KnockTokens.textSecondary)
            .frame(minWidth: 44, maxWidth: .infinity, minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityValue(String(count))
    }

    // MARK: - 数据

    private func reload() async {
        if items.isEmpty { isLoading = true }
        errorText = nil
        let result = await environment.bridge.loadMoments(offset: 0, limit: pageSize)
        isLoading = false
        switch result {
        case .success(let page):
            items = page.items
            hasMore = page.hasMore
        case .failure(let error):
            errorText = error.message
        }
    }

    private func loadMore() async {
        guard hasMore, !isLoadingMore, !isLoading else { return }
        isLoadingMore = true
        let result = await environment.bridge.loadMoments(offset: items.count, limit: pageSize)
        isLoadingMore = false
        switch result {
        case .success(let page):
            let existing = Set(items.map(\.id))
            let fresh = page.items.filter { !existing.contains($0.id) }
            items.append(contentsOf: fresh)
            hasMore = page.hasMore && !fresh.isEmpty
        case .failure(let error):
            showToast("加载更多失败：\(error.message)")
        }
    }

    private func toggleLike(_ item: MomentItem) async {
        guard let index = items.firstIndex(where: { $0.id == item.id }) else { return }
        let optimistic = !items[index].isLiked
        let optimisticCount = max(0, items[index].likeCount + (optimistic ? 1 : -1))
        items[index] = MomentItem(copyOf: items[index], isLiked: optimistic, likeCount: optimisticCount)
        switch await environment.bridge.toggleMomentLike(momentId: item.id) {
        case .success(let result):
            if let current = items.firstIndex(where: { $0.id == item.id }) {
                items[current] = MomentItem(
                    copyOf: items[current],
                    isLiked: result.liked,
                    likeCount: result.likeCount
                )
            }
        case .failure(let error):
            if let current = items.firstIndex(where: { $0.id == item.id }) {
                items[current] = item
            }
            showToast("点赞失败：\(error.message)")
        }
    }

    private func deleteMoment(_ item: MomentItem) async {
        if let error = await environment.bridge.deleteMoment(momentId: item.id) {
            showToast("删除失败：\(error)")
            return
        }
        items.removeAll { $0.id == item.id }
        showToast("已删除")
        SelfTestLog.add("moments delete ok id=\(item.id)")
    }

    private func showToast(_ message: String) {
        withAnimation { toast = message }
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.8) {
            if toast == message { withAnimation { toast = nil } }
        }
    }
}

// MARK: - 动态卡片局部更新辅助

extension MomentItem {
    init(copyOf base: MomentItem, isLiked: Bool? = nil, likeCount: Int? = nil, commentCount: Int? = nil) {
        self.init(
            id: base.id,
            operatorId: base.operatorId,
            authorName: base.authorName,
            authorAvatarId: base.authorAvatarId,
            text: base.text,
            imageId: base.imageId,
            isUserPost: base.isUserPost,
            isMine: base.isMine,
            likeCount: likeCount ?? base.likeCount,
            commentCount: commentCount ?? base.commentCount,
            isLiked: isLiked ?? base.isLiked,
            createdAt: base.createdAt
        )
    }

    private init(
        id: Int64, operatorId: String, authorName: String, authorAvatarId: String,
        text: String, imageId: String, isUserPost: Bool, isMine: Bool,
        likeCount: Int, commentCount: Int, isLiked: Bool, createdAt: Int64
    ) {
        self.id = id
        self.operatorId = operatorId
        self.authorName = authorName
        self.authorAvatarId = authorAvatarId
        self.text = text
        self.imageId = imageId
        self.isUserPost = isUserPost
        self.isMine = isMine
        self.likeCount = likeCount
        self.commentCount = commentCount
        self.isLiked = isLiked
        self.createdAt = createdAt
    }
}

// MARK: - 图片缩略图 / 全屏

// 装饰图只用于列表，不写入媒体库或动态正文。
private enum MomentBackdrop: String, CaseIterable {
    case moon = "KnotMoon", harbor = "KnotHarbor", stars = "KnotStars", sunset = "KnotSunset"

    var estimatedHeight: Int {
        switch self {
        case .moon: 228
        case .harbor: 119
        case .stars: 152
        case .sunset: 210
        }
    }

    static func forPost(_ item: MomentItem) -> Self {
        let text = item.text.prefix(96)
        if ["海边", "海风", "帆船", "港口", "沙滩"].contains(where: { text.contains($0) }) { return .harbor }
        if ["日落", "晚霞", "夕阳", "黄昏"].contains(where: { text.contains($0) }) { return .sunset }
        if ["星空", "流星", "星星"].contains(where: { text.contains($0) }) { return .stars }
        if ["月亮", "月光", "夜景", "末班车"].contains(where: { text.contains($0) }) { return .moon }
        return allCases[Int(item.id.magnitude % UInt64(allCases.count))]
    }
}

private struct MomentFeedCard<Menu: View, Interactions: View>: View {
    let item: MomentItem
    let openImage: () -> Void
    @ViewBuilder let menu: () -> Menu
    @ViewBuilder let interactions: () -> Interactions
    @State private var cover: UIImage?
    @State private var missing = false

    var body: some View {
        let shape = UnevenRoundedRectangle(topLeadingRadius: 18, bottomLeadingRadius: 18,
                                           bottomTrailingRadius: 3, topTrailingRadius: 18)
        VStack(alignment: .leading, spacing: 0) {
            if !item.hasImage {
                Image(MomentBackdrop.forPost(item).rawValue)
                    .resizable()
                    .scaledToFit()
                    .accessibilityHidden(true)
            } else if !missing {
                let ratio = cover.map { $0.size.width / max(1, $0.size.height) } ?? 1
                Button(action: openImage) {
                    Rectangle().fill(KnockTokens.row)
                        .aspectRatio(min(1.6, max(0.76, ratio)), contentMode: .fit)
                        .overlay {
                            if let cover { Image(uiImage: cover).resizable().scaledToFill() }
                        }
                        .clipped()
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(cover == nil)
                .accessibilityLabel("查看\(item.authorName)的动态原图")
            }
            VStack(alignment: .leading, spacing: 6) {
                HStack(alignment: .top, spacing: 6) {
                    KnockAvatar(avatarId: item.authorAvatarId, name: item.authorName, size: 34)
                        .padding(3)
                        .background(KnockTokens.feedCard, in: Circle())
                        .padding(.top, missing ? 0 : -27)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 3) {
                        KnockText(item.authorName, role: .captionStrong, lineLimit: 2)
                        Capsule().fill(KnockTokens.strokeSecondary).frame(height: 2)
                        KnockText(item.createdAtText, role: .caption, color: KnockTokens.timestampText)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .accessibilityElement(children: .combine)
                }
                if !item.text.isEmpty { MomentExcerpt(text: item.text) }
                if missing {
                    Label("原图暂不可用", systemImage: "photo.badge.exclamationmark")
                        .knockFont(.caption)
                        .foregroundStyle(KnockTokens.textSecondary)
                }
                HStack(spacing: 0) {
                    interactions()
                    menu()
                }
            }
            .padding(.horizontal, 10)
            .padding(.top, 9)
            .padding(.bottom, 2)
        }
        .background(KnockTokens.feedCard)
        .clipShape(shape)
        .overlay(shape.strokeBorder(KnockTokens.feedOutline, lineWidth: 2).allowsHitTesting(false))
        .task(id: item.imageId) {
            cover = nil
            missing = false
            guard item.hasImage else { return }
            let path = AppGraphClient.shared.momentImagePath(imageId: item.imageId)
            let thumbnail = await MomentThumbnails.load(path)
            guard !Task.isCancelled else { return }
            cover = thumbnail
            missing = thumbnail == nil
        }
    }
}

private enum MomentThumbnails {
    @MainActor static let cache: NSCache<NSString, UIImage> = {
        let cache = NSCache<NSString, UIImage>()
        cache.totalCostLimit = 32 * 1024 * 1024
        return cache
    }()

    @MainActor static func load(_ path: String) async -> UIImage? {
        guard !path.isEmpty else { return nil }
        if let hit = cache.object(forKey: path as NSString) { return hit }
        let result = await Task.detached(priority: .utility) { () -> CGImage? in
            guard let source = CGImageSourceCreateWithURL(URL(fileURLWithPath: path) as CFURL, nil) else { return nil }
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceShouldCacheImmediately: true,
                kCGImageSourceThumbnailMaxPixelSize: 1200
            ]
            return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
        }.value
        guard let result else { return nil }
        let image = UIImage(cgImage: result)
        cache.setObject(image, forKey: path as NSString, cost: result.bytesPerRow * result.height)
        return image
    }
}

private struct MomentExcerpt: View {
    let text: String
    @State private var expanded = false
    @State private var fullHeight: CGFloat = 0
    @State private var shortHeight: CGFloat = 0
    @Environment(\.dynamicTypeSize) private var size

    var body: some View {
        // 没有独立标题字段，只突出原文首句，正文不重复首句。
        let end = text.prefix(26).firstIndex { "。！？!?\n".contains($0) }.map { text.index(after: $0) }
        let lead = end.map { String(text[..<$0]).trimmingCharacters(in: .whitespacesAndNewlines) } ?? ""
        let bodyText = end.map { String(text[$0...]).trimmingCharacters(in: .whitespacesAndNewlines) } ?? text
        let color = lead.isEmpty ? KnockTokens.feedLink : KnockTokens.textSecondary
        let full = KnockText(bodyText, role: .rowTitle, color: color, lineSpacing: 3)
            .fixedSize(horizontal: false, vertical: true)
        let short = KnockText(bodyText, role: .rowTitle, color: color, lineSpacing: 3, lineLimit: lead.isEmpty ? 4 : 3)
            .fixedSize(horizontal: false, vertical: true)
        VStack(alignment: .leading, spacing: 5) {
            if !lead.isEmpty {
                KnockText(lead, role: .rowTitle, color: KnockTokens.feedLink, lineSpacing: 3)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if bodyText.isEmpty {
                EmptyView()
            } else if expanded || size.isAccessibilitySize {
                full
            } else {
                short.frame(maxWidth: .infinity, alignment: .leading)
                    .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { shortHeight = $0 }
                    .background {
                        full.hidden().accessibilityHidden(true)
                            .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { fullHeight = $0 }
                    }
            }
            if !size.isAccessibilitySize && (expanded || fullHeight > shortHeight + 1) {
                Button { expanded.toggle() } label: {
                    KnockText(expanded ? "收起" : "展开全文", role: .captionStrong, color: KnockTokens.feedLink)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
        }
    }
}

struct MomentFullscreenImage: View {
    let imageId: String
    var onClose: () -> Void

    /// 保存到相册的结果提示（nil = 不显示；1.8s 后自动消失）。
    @State private var saveFeedback: String?
    @State private var isSaving = false

    var body: some View {
        ZStack {
            KnockTokens.canvas.ignoresSafeArea()
            let path = AppGraphClient.shared.momentImagePath(imageId: imageId)
            if let uiImage = path.isEmpty ? nil : UIImage(contentsOfFile: path) {
                Image(uiImage: uiImage)
                    .resizable()
                    .scaledToFit()
                    .ignoresSafeArea()
            } else {
                KnockText("图片无法显示", role: .body)
            }
            VStack {
                HStack {
                    Spacer()
                    KnockCloseButton(label: "关闭图片") { onClose() }
                }
                .padding(KnockTokens.screenPadding)
                Spacer()
                // 右下角「保存到相册」（0.4.x，与聊天全屏看图同款）
                HStack {
                    Spacer()
                    Button {
                        guard !isSaving else { return }
                        let path = AppGraphClient.shared.momentImagePath(imageId: imageId)
                        guard !path.isEmpty, FileManager.default.fileExists(atPath: path) else {
                            flash("这张图片没有本地文件，无法保存")
                            return
                        }
                        isSaving = true
                        KnockPhotoSaver.save(fileURL: URL(fileURLWithPath: path)) { reason in
                            isSaving = false
                            flash(reason ?? "已保存到相册")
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
                    .disabled(isSaving)
                    .accessibilityLabel("保存到相册")
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.bottom, KnockTokens.spacingM)
            }
            if let saveFeedback {
                VStack {
                    KnockText(saveFeedback, role: .captionStrong, color: KnockTokens.textOnDark, lineLimit: 2)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 9)
                        .background(Capsule(style: .continuous).fill(KnockTokens.panelInset))
                        .padding(.top, 60)
                    Spacer()
                }
            }
        }
        .knockHiddenNavigationBar()
    }

    private func flash(_ text: String) {
        withAnimation(.easeOut(duration: 0.18)) { saveFeedback = text }
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 1_800_000_000)
            withAnimation(.easeIn(duration: 0.18)) {
                if saveFeedback == text { saveFeedback = nil }
            }
        }
    }
}

// MARK: - 发布器（文本 + PhotosPicker 图片 → 媒体入库）

struct MomentComposerView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    @State private var text = ""
    @State private var pickedItem: PhotosPickerItem?
    @State private var pickedImage: UIImage?
    @State private var isIngesting = false
    @State private var isPublishing = false
    @State private var errorText: String?
    private let onFinished: (Bool) -> Void

    private var canPublish: Bool {
        !isPublishing && !isIngesting
            && !(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && pickedImage == nil)
    }

    init(onFinished: @escaping (Bool) -> Void) {
        self.onFinished = onFinished
    }

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "发布动态", trailing: {
                    HStack(spacing: KnockTokens.spacingS) {
                        Button {
                            dismiss()
                        } label: {
                            Text("取消")
                        }
                        .buttonStyle(KnockSecondaryButtonStyle(fullWidth: false, height: 34))
                        .accessibilityLabel("取消发布")

                        Button {
                            Task { await publish() }
                        } label: {
                            if isPublishing || isIngesting {
                                ProgressView().controlSize(.small).tint(KnockTokens.onElectric)
                            } else {
                                Text("发布")
                            }
                        }
                        .buttonStyle(KnockPrimaryButtonStyle(fullWidth: false, height: 34))
                        .disabled(!canPublish)
                        .opacity(canPublish ? 1 : 0.35)
                        .accessibilityLabel("确认发布")
                    }
                })

                ScrollView {
                    VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                        KnockPanel {
                            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                                KnockGroupTitle(title: "正文", systemImage: "text.alignleft")
                                textEditor
                                KnockText("\(text.count) 字", role: .caption, color: KnockTokens.textTertiary)
                            }
                        }

                        if let pickedImage {
                            imagePreview(pickedImage)
                        }

                        KnockPanel(padding: KnockTokens.spacingM) {
                            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                                PhotosPicker(selection: $pickedItem, matching: .images, photoLibrary: .shared()) {
                                    HStack(spacing: KnockTokens.spacingS) {
                                        Image(systemName: "photo")
                                            .font(.system(size: 13, weight: .heavy))
                                        Text(pickedImage == nil ? "选择图片" : "更换图片")
                                    }
                                    .knockFont(.captionStrong)
                                    .foregroundStyle(KnockTokens.textPrimary)
                                    .padding(.horizontal, KnockTokens.spacingL)
                                    .frame(minHeight: KnockTokens.buttonHeight)
                                    .background(
                                        Capsule(style: .continuous)
                                            .strokeBorder(
                                                KnockTokens.strokeDashed,
                                                style: StrokeStyle(lineWidth: KnockTokens.strokeWidth, dash: [5, 4])
                                            )
                                    )
                                }
                                .accessibilityLabel("选择图片")

                                if isIngesting {
                                    KnockLoadingPanel("图片处理中…")
                                }
                            }
                        }

                        if let errorText {
                            KnockErrorPanel(title: "发布失败", message: errorText, retryTitle: nil)
                                .accessibilityLabel("发布错误")
                        }
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingS)
                    .padding(.bottom, KnockTokens.spacingXL)
                }
                .scrollIndicators(.hidden)
                .knockScrollEdgeHidden()
            }
        }
        .knockHiddenNavigationBar()
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            Task { await loadPhoto(item) }
        }
    }

    private var textEditor: some View {
        TextEditor(text: $text)
            .knockFont(.body)
            .scrollContentBackground(.hidden)
            .foregroundStyle(KnockTokens.textPrimary)
            .tint(KnockTokens.electric)
            .frame(minHeight: 160)
            .padding(KnockTokens.spacingS)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(KnockTokens.row)
            )
            .overlay {
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
            }
            .overlay(alignment: .topLeading) {
                if text.isEmpty {
                    KnockText("说点什么…（记录和代理人们的日常）", role: .body, color: KnockTokens.textTertiary)
                        .padding(.horizontal, KnockTokens.spacingM)
                        .padding(.vertical, KnockTokens.spacingM)
                        .allowsHitTesting(false)
                }
            }
            .accessibilityLabel("动态正文")
    }

    private func imagePreview(_ image: UIImage) -> some View {
        ZStack(alignment: .topTrailing) {
            Image(uiImage: image)
                .resizable()
                .scaledToFill()
                .frame(height: 180)
                .frame(maxWidth: .infinity)
                .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                .overlay {
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
                }
            KnockCloseButton(label: "移除图片") {
                self.pickedImage = nil
                pickedItem = nil
            }
            .padding(KnockTokens.spacingS)
        }
    }

    private func loadPhoto(_ item: PhotosPickerItem) async {
        isIngesting = true
        errorText = nil
        defer { isIngesting = false }
        do {
            guard let data = try await item.loadTransferable(type: Data.self),
                  let image = UIImage(data: data) else {
                errorText = "无法读取这张图片，请重新选择"
                return
            }
            pickedImage = image
        } catch {
            errorText = "读取图片失败：\(error.localizedDescription)"
        }
    }

    private func publish() async {
        isPublishing = true
        errorText = nil
        defer { isPublishing = false }
        var mediaId = ""
        if let pickedImage {
            switch await MomentImagePipeline.ingest(pickedImage, bridge: environment.bridge) {
            case .failure(let error):
                errorText = error.message
                return
            case .success(let id):
                mediaId = id
            }
        }
        let cleanText = text.trimmingCharacters(in: .whitespacesAndNewlines)
        switch await environment.bridge.publishMoment(text: cleanText, imageId: mediaId) {
        case .success(let momentId):
            SelfTestLog.add("moments publish ok id=\(momentId) image=\(mediaId.isEmpty ? "-" : mediaId) chars=\(cleanText.count)")
            onFinished(true)
            dismiss()
        case .failure(let error):
            errorText = "发布失败：\(error.message)"
        }
    }
}

// MARK: - 评论 Sheet（列表 + 输入 + 回复）

struct MomentCommentsSheet: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    let moment: MomentItem
    private let onCommentCountChanged: (Int) -> Void

    @State private var comments: [MomentCommentItem] = []
    @State private var draft = ""
    @State private var replyTarget: MomentCommentItem?
    @State private var isLoading = true
    @State private var isSending = false
    @State private var errorText: String?

    init(moment: MomentItem, onCommentCountChanged: @escaping (Int) -> Void) {
        self.moment = moment
        self.onCommentCountChanged = onCommentCountChanged
    }

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(
                    title: "评论",
                    subtitle: "\(comments.count) 条",
                    showsBack: false,
                    trailing: {
                        KnockCloseButton(label: "关闭评论") { dismiss() }
                    }
                )

                Group {
                    if isLoading {
                        KnockLoadingPanel("读取评论…")
                            .padding(.horizontal, KnockTokens.screenPadding)
                            .padding(.top, KnockTokens.spacingL)
                    } else if comments.isEmpty {
                        ScrollView {
                            KnockEmptyState(
                                title: "还没有评论",
                                message: "说点什么，让代理人知道你的想法。"
                            )
                            .padding(.horizontal, KnockTokens.screenPadding)
                            .padding(.top, KnockTokens.spacingL)
                        }
                    } else {
                        ScrollView {
                            LazyVStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                                ForEach(comments) { comment in
                                    commentRow(comment)
                                }
                            }
                            .padding(.horizontal, KnockTokens.screenPadding)
                            .padding(.vertical, KnockTokens.spacingM)
                        }
                        .scrollIndicators(.hidden)
                        .knockScrollEdgeHidden()
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)

                if let replyTarget {
                    HStack(spacing: KnockTokens.spacingS) {
                        KnockText("回复 @\(replyTarget.authorName)", role: .caption, color: KnockTokens.textSecondary, lineLimit: 1)
                        Spacer(minLength: 0)
                        Button {
                            self.replyTarget = nil
                        } label: {
                            KnockText("取消", role: .captionStrong, lineLimit: 1)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("取消回复")
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.top, KnockTokens.spacingS)
                }

                if let errorText {
                    KnockText(errorText, role: .caption, color: KnockTokens.dangerBright)
                        .padding(.horizontal, KnockTokens.screenPadding)
                        .padding(.top, KnockTokens.spacingS)
                }

                HStack(spacing: KnockTokens.spacingS) {
                    TextField(resolveTextFieldPlaceholder(), text: $draft, axis: .vertical)
                        .lineLimit(1...3)
                        .textFieldStyle(KnockTextFieldStyle(height: 44))
                        .accessibilityLabel("评论输入")
                    Button {
                        Task { await send() }
                    } label: {
                        if isSending {
                            ProgressView().controlSize(.small).tint(KnockTokens.onElectric)
                        } else {
                            Image(systemName: "paperplane.fill")
                                .font(.system(size: 15, weight: .heavy))
                        }
                    }
                    .buttonStyle(KnockPrimaryButtonStyle(fullWidth: false, height: 44))
                    .disabled(isSending || draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    .opacity(isSending || draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? 0.35 : 1)
                    .accessibilityLabel("发送评论")
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.vertical, KnockTokens.spacingM)
                .background(KnockTokens.canvas)
            }
        }
        .knockHiddenNavigationBar()
        .task { await reload() }
    }

    private func commentRow(_ comment: MomentCommentItem) -> some View {
        HStack(alignment: .top, spacing: KnockTokens.spacingS) {
            KnockAvatar(avatarId: "", name: comment.authorName, size: 30)
            VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                HStack(spacing: KnockTokens.spacingXS) {
                    KnockText(comment.authorName, role: .captionStrong, lineLimit: 1)
                    if !comment.replyToName.isEmpty {
                        KnockText("回复 @\(comment.replyToName)", role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
                    }
                    Spacer(minLength: 0)
                    KnockText(comment.createdAtText, role: .caption, color: KnockTokens.textTertiary, lineLimit: 1)
                }
                KnockText(comment.text, role: .caption, color: KnockTokens.textPrimary, lineSpacing: 3)
                    .fixedSize(horizontal: false, vertical: true)
                Button {
                    replyTarget = comment
                    draft = ""
                } label: {
                    KnockText("回复", role: .captionStrong, lineLimit: 1)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("回复 \(comment.authorName)")
            }
        }
        .padding(.leading, comment.parentCommentId > 0 ? 18 : 0)
        .padding(.vertical, KnockTokens.spacingXS)
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func resolveTextFieldPlaceholder() -> String {
        if let replyTarget { return "回复 @\(replyTarget.authorName)…" }
        return "说点什么…"
    }

    private func reload() async {
        isLoading = true
        switch await environment.bridge.loadMomentComments(momentId: moment.id) {
        case .success(let list):
            comments = list
        case .failure(let error):
            errorText = "读取评论失败：\(error.message)"
        }
        isLoading = false
    }

    private func send() async {
        let clean = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        isSending = true
        errorText = nil
        defer { isSending = false }
        let result = await environment.bridge.addMomentComment(
            momentId: moment.id,
            text: clean,
            parentCommentId: replyTarget?.id ?? 0,
            replyToName: replyTarget?.authorName ?? ""
        )
        switch result {
        case .success:
            draft = ""
            replyTarget = nil
            await reload()
            onCommentCountChanged(comments.count)
            SelfTestLog.add("moments comment ok moment=\(moment.id) count=\(comments.count)")
        case .failure(let error):
            errorText = "发送失败：\(error.message)"
        }
    }
}
// MARK: - 图片入库（发布器 / 指定角色发动态共用）

/// 图片入库失败（携带可直接展示的中文文案；不走 `BridgeError`，避免 UI 层依赖 shared 类型）。
struct MomentImageIngestError: Error {
    let message: String
}

/// 动态图片管线：`UIImage` → ≤1920px JPEG → 临时文件 → shared 媒体入库（`media/<uuid>.<ext>`）。
enum MomentImagePipeline {
    /// ≤1920px + JPEG 0.8（与聊天图片落盘口径一致）
    static func prepare(_ image: UIImage) -> Data? {
        let maxDimension: CGFloat = 1920
        let longest = max(image.size.width, image.size.height)
        if longest > maxDimension, longest > 0 {
            let ratio = maxDimension / longest
            let size = CGSize(width: image.size.width * ratio, height: image.size.height * ratio)
            let renderer = UIGraphicsImageRenderer(size: size)
            let scaled = renderer.image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
            return scaled.jpegData(compressionQuality: 0.8)
        }
        return image.jpegData(compressionQuality: 0.8)
    }

    /// 图片 → 媒体 ID；失败返回可直接展示的错误文案。
    static func ingest(_ image: UIImage, bridge: AppGraphClient) async -> Result<String, MomentImageIngestError> {
        guard let prepared = prepare(image) else {
            return .failure(MomentImageIngestError(message: "图片处理失败，请重新选择"))
        }
        let tempURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("rhodes-moment-\(UUID().uuidString).jpg")
        do {
            try prepared.write(to: tempURL, options: .atomic)
        } catch {
            return .failure(MomentImageIngestError(message: "图片写入失败：\(error.localizedDescription)"))
        }
        let result = await bridge.ingestMomentImage(sourcePath: tempURL.path)
        try? FileManager.default.removeItem(at: tempURL)
        switch result {
        case .failure(let error):
            return .failure(MomentImageIngestError(message: "图片保存失败：\(error.message)"))
        case .success(let id):
            return .success(id)
        }
    }
}

// MARK: - 038-A 指定角色发动态（角色选择器 + 可选引导语 + 可选图片）

/// 指定角色发动态面板（敲敲视觉：`KnockHeader` + `KnockPanel` + `KnockListRow` + 黄主按钮）：
/// - 角色列表复用联系人数据（`loadRoles()`，与联系人页同源），按名字 / 阵营(title) / 简介搜索；
/// - 选中角色后填一句引导语（可空 = 角色自由发挥）→ 「发布」调用 shared `publishAsOperator`
///   （真实 provider 生成，失败自动兜底「人设摘要 + 引导语」，保证一定有内容）；
/// - 可选带图：图片先经媒体入库再随动态发布（与普通发布器同一口径）。
struct OperatorMomentComposerView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    @State private var roles: [RoleItem] = []
    @State private var searchText = ""
    @State private var selectedRole: RoleItem?
    @State private var guide = ""
    @State private var isLoadingRoles = true
    @State private var errorText: String?
    @State private var isPublishing = false
    @State private var pickedItem: PhotosPickerItem?
    @State private var pickedImage: UIImage?
    @State private var isIngesting = false

    private let onFinished: (Bool) -> Void
    /// ScrollView 锚点：引导语面板（选中角色后自动滚动到这里）。
    private static let guideAnchor = "operator-moment-guide"

    init(onFinished: @escaping (Bool) -> Void) {
        self.onFinished = onFinished
    }

    private var filteredRoles: [RoleItem] {
        let keyword = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !keyword.isEmpty else { return roles }
        return roles.filter { role in
            role.name.localizedCaseInsensitiveContains(keyword)
                || role.title.localizedCaseInsensitiveContains(keyword) // 阵营 / 身份
                || role.intro.localizedCaseInsensitiveContains(keyword)
        }
    }

    private var canPublish: Bool { selectedRole != nil && !isPublishing && !isIngesting }

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(
                    title: "指定角色发动态",
                    subtitle: selectedRole.map { "以 \($0.name) 的身份" },
                    trailing: {
                        KnockCloseButton(label: "取消指定角色发动态") { dismiss() }
                    }
                )

                ScrollViewReader { proxy in
                    ScrollView {
                        VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                            KnockSearchBar(placeholder: "搜索角色 / 阵营", text: $searchText)

                        if isLoadingRoles {
                            KnockLoadingPanel("读取角色…")
                        } else if roles.isEmpty {
                            KnockEmptyState(
                                title: "还没有角色",
                                message: "先去联系人页添加一位代理人，再来让它在绳网发一条动态。"
                            )
                        } else if filteredRoles.isEmpty {
                            KnockEmptyState(
                                title: "没有匹配的角色",
                                message: "没有名字 / 阵营匹配「\(searchText)」的角色。"
                            )
                        } else {
                            VStack(spacing: KnockTokens.spacingS) {
                                ForEach(filteredRoles) { role in
                                    roleRow(role)
                                }
                            }
                        }

                            if let selectedRole {
                                guidePanel(selectedRole)
                                    .id(Self.guideAnchor)
                            }

                            imagePanel

                            if let errorText {
                                KnockErrorPanel(title: "发布失败", message: errorText, retryTitle: nil)
                                    .accessibilityLabel("角色发布错误")
                            }
                        }
                        .padding(.horizontal, KnockTokens.screenPadding)
                        .padding(.top, KnockTokens.spacingS)
                        .padding(.bottom, KnockTokens.spacingXL)
                    }
                    .scrollIndicators(.hidden)
                    .knockScrollEdgeHidden()
                    // 选中角色后自动滚到「引导语」（选择 → 填一句 → 发布，单面板内完成）。
                    .onChange(of: selectedRole?.id) { _, newValue in
                        guard newValue != nil else { return }
                        withAnimation { proxy.scrollTo(Self.guideAnchor, anchor: .top) }
                    }
                }
                .scrollDismissesKeyboard(.immediately)

                // 底部主操作（黄主按钮；与评论/发布器一致的固定底部动作条）。
                VStack(spacing: 0) {
                    Button {
                        Task { await publish() }
                    } label: {
                        if isPublishing || isIngesting {
                            ProgressView().controlSize(.small).tint(KnockTokens.onElectric)
                        } else {
                            Text(selectedRole.map { "以「\($0.name)」的身份发布" } ?? "先选择一位角色")
                        }
                    }
                    .buttonStyle(KnockPrimaryButtonStyle())
                    .disabled(!canPublish)
                    .opacity(canPublish ? 1 : 0.35)
                    .accessibilityLabel("确认由该角色发布")
                }
                .padding(.horizontal, KnockTokens.screenPadding)
                .padding(.vertical, KnockTokens.spacingM)
                .background(KnockTokens.canvas)
            }
        }
        .knockHiddenNavigationBar()
        .task {
            await loadRoles()
            // 截图/自动化钩子（仅启动参数）：
            // `--knock-moment-operator` 打开本面板；`--knock-moment-operator-select` 自动选中第一位角色并预填引导语。
            let args = ProcessInfo.processInfo.arguments
            if args.contains("--knock-moment-operator-select"), let first = roles.first {
                // 等一帧让角色列表完成布局，再选中（选中会自动滚到引导语面板）。
                try? await Task.sleep(nanoseconds: 300_000_000)
                selectedRole = first
                guide = "今天训练场的风很舒服，想记录一下。"
            }
        }
        .onChange(of: pickedItem) { _, item in
            guard let item else { return }
            Task { await loadPhoto(item) }
        }
    }

    // MARK: 角色行

    private func roleRow(_ role: RoleItem) -> some View {
        let selected = selectedRole?.id == role.id
        return KnockListRow(
            title: role.name,
            subtitle: role.subtitle,
            action: { selectedRole = role }
        ) {
            KnockRowAvatar(avatarId: role.avatarId, name: role.name)
        } trailing: {
            if selected {
                Image(systemName: "checkmark.circle.fill")
                    .font(.system(size: 17, weight: .heavy))
                    .foregroundStyle(KnockTokens.electric)
                    .accessibilityHidden(true)
            } else {
                KnockChevron()
            }
        }
        .accessibilityLabel("角色 \(role.name)\(role.title.isEmpty ? "" : "，\(role.title)")")
        .accessibilityIdentifier("moment-operator-row-\(role.id)")
    }

    // MARK: 引导语

    private func guidePanel(_ role: RoleItem) -> some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                KnockGroupTitle(title: "引导语（可选）", systemImage: "text.quote")
                KnockText(
                    "给 \(role.name) 一句方向提示，例如「聊聊今天的训练」；留空则让它自由发挥。",
                    role: .caption,
                    color: KnockTokens.textSecondary,
                    lineSpacing: 2
                )
                TextField("想让它发什么…（可留空）", text: $guide, axis: .vertical)
                    .lineLimit(1...3)
                    .textFieldStyle(KnockTextFieldStyle(height: 44))
                    .accessibilityLabel("角色动态引导语")
                if !guide.isEmpty {
                    KnockText("\(guide.count) 字", role: .caption, color: KnockTokens.textTertiary)
                }
            }
        }
    }

    // MARK: 可选图片

    private var imagePanel: some View {
        KnockPanel(padding: KnockTokens.spacingM) {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                PhotosPicker(selection: $pickedItem, matching: .images, photoLibrary: .shared()) {
                    HStack(spacing: KnockTokens.spacingS) {
                        Image(systemName: "photo")
                            .font(.system(size: 13, weight: .heavy))
                        Text(pickedImage == nil ? "选择图片（可选）" : "更换图片")
                    }
                    .knockFont(.captionStrong)
                    .foregroundStyle(KnockTokens.textPrimary)
                    .padding(.horizontal, KnockTokens.spacingL)
                    .frame(minHeight: KnockTokens.buttonHeight)
                    .background(
                        Capsule(style: .continuous)
                            .strokeBorder(
                                KnockTokens.strokeDashed,
                                style: StrokeStyle(lineWidth: KnockTokens.strokeWidth, dash: [5, 4])
                            )
                    )
                }
                .accessibilityLabel("为角色动态选择图片")

                if let pickedImage {
                    ZStack(alignment: .topTrailing) {
                        Image(uiImage: pickedImage)
                            .resizable()
                            .scaledToFill()
                            .frame(height: 150)
                            .frame(maxWidth: .infinity)
                            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                            .overlay {
                                RoundedRectangle(cornerRadius: 14, style: .continuous)
                                    .strokeBorder(KnockTokens.strokeSecondary, lineWidth: KnockTokens.strokeWidth)
                            }
                        KnockCloseButton(label: "移除图片") {
                            self.pickedImage = nil
                            pickedItem = nil
                        }
                        .padding(KnockTokens.spacingS)
                    }
                }

                if isIngesting {
                    KnockLoadingPanel("图片处理中…")
                }
            }
        }
    }

    // MARK: 数据 / 动作

    private func loadRoles() async {
        isLoadingRoles = true
        switch await environment.bridge.loadRoles() {
        case .success(let list):
            roles = list
        case .failure(let error):
            errorText = "读取角色失败：\(error.message)"
        }
        isLoadingRoles = false
    }

    private func loadPhoto(_ item: PhotosPickerItem) async {
        isIngesting = true
        errorText = nil
        defer { isIngesting = false }
        do {
            guard let data = try await item.loadTransferable(type: Data.self),
                  let image = UIImage(data: data) else {
                errorText = "无法读取这张图片，请重新选择"
                return
            }
            pickedImage = image
        } catch {
            errorText = "读取图片失败：\(error.localizedDescription)"
        }
    }

    private func publish() async {
        guard let role = selectedRole else { return }
        isPublishing = true
        errorText = nil
        defer { isPublishing = false }
        var mediaId = ""
        if let pickedImage {
            switch await MomentImagePipeline.ingest(pickedImage, bridge: environment.bridge) {
            case .failure(let error):
                errorText = error.message
                return
            case .success(let id):
                mediaId = id
            }
        }
        let cleanGuide = guide.trimmingCharacters(in: .whitespacesAndNewlines)
        switch await environment.bridge.publishMomentAsOperator(
            operatorId: role.id,
            guide: cleanGuide,
            imageId: mediaId
        ) {
        case .success(let momentId):
            SelfTestLog.add(
                "moments operator publish ok id=\(momentId) operator=\(role.id)/\(role.name) " +
                    "guide=\(cleanGuide.count) image=\(mediaId.isEmpty ? "-" : mediaId)"
            )
            onFinished(true)
            dismiss()
        case .failure(let error):
            errorText = "发布失败：\(error.message)"
        }
    }
}
