//
//  PhotoClient.swift
//  0.4.0 角色照片生成 · PhotoBridge 的 Swift 窄门面（独立文件，遵循 ios-bridge-spec 纪律：
//  Kotlin 类型只在本文件内出现，SwiftUI 只接触 struct / enum / 句柄 / 闭包）。
//
//  对应 shared 侧 `IosAppGraph.photo()` → `PhotoBridge`：
//  - `photoStatus(sessionId:)`：能力状态（开关/配置/配额余量，设置页与诊断用）；
//  - `generatePhoto(...)` / `retryPhoto(...)`：参考图由 `PhotoReferenceProvider` 写到临时目录后
//    走**文件路径**桥（避免 MB 级 ByteArray 跨语言逐元素拷贝）；
//  - `cancelPhoto()` / `isGeneratingPhoto`；
//  - 事件（Main 队列回调）→ `PhotoEventItem`：started / scene / progress / succeeded /
//    failed / rejected / cancelled。
//
//  回调语义：与 GroupChatClient / ChatOpsClient 一致 —— 事件闭包内断言 Main 队列，
//  UI 层只按 `PhotoEventItem.type` 做状态机。
//

import Foundation
import Shared

// MARK: - Swift 侧事件类型（与 Kotlin `PhotoEventTypes` 一一对应，按字符串映射）

/// 照片事件类型。Kotlin 侧用常量字符串，这里映射成 Swift enum，避免 Feature 层直接引用 Shared。
enum PhotoEventType: String, Equatable {
    case started
    case scene
    case progress
    case succeeded
    case failed
    case rejected
    case cancelled
    /// 未来 Kotlin 侧新增类型（未知事件一律忽略，不 crash、不清状态）。
    case unknown

    init(photoType: String) {
        let types = PhotoEventTypes.shared
        if photoType == types.STARTED {
            self = .started
        } else if photoType == types.SCENE {
            self = .scene
        } else if photoType == types.PROGRESS {
            self = .progress
        } else if photoType == types.SUCCEEDED {
            self = .succeeded
        } else if photoType == types.FAILED {
            self = .failed
        } else if photoType == types.REJECTED {
            self = .rejected
        } else if photoType == types.CANCELLED {
            self = .cancelled
        } else {
            self = .unknown
        }
    }
}

// MARK: - Swift 侧数据模型（与 Shared DTO 一一对应）

/// 一条照片事件（`PhotoEventDto` 的 Swift 镜像）。
struct PhotoEventItem: Equatable {
    let type: PhotoEventType
    /// progress 专用：`submitted` / `polling` / `downloading`
    let stage: String
    /// 中文占位气泡文案（可直接显示，如「正在冲印…」）
    let label: String
    /// 成功时为媒体 ID（`media/<uuid>.<ext>`）
    let mediaId: String
    /// 成功时为插入的图片消息 id
    let messageId: Int64
    /// 失败/拒绝的中文原因（可直接给角色文案用，不含技术细节）
    let reason: String
    /// 失败是否值得再试（UI 决定是否显示「重试」）
    let retryable: Bool
    /// 失败分类（`content` / `quota` / `unauthorized` / `network` / `busy` …）
    let kind: String
    /// 成功/场景就绪时为场景描述（供重试/审计）
    let scene: String
    /// 实际尝试次数（1 = 没重试）
    let attempts: Int
    /// 事件所属会话（聊天自动触发时用于过滤，避免多会话串台）
    let sessionId: String
    /// 场景来源（`model` / `heuristic` / `default`）
    let source: String

    init(dto: PhotoEventDto) {
        type = PhotoEventType(photoType: dto.type)
        stage = dto.stage
        label = dto.label
        mediaId = dto.mediaId
        messageId = dto.messageId
        reason = dto.reason
        retryable = dto.retryable
        kind = dto.kind
        scene = dto.scene
        attempts = Int(dto.attempts)
        sessionId = dto.sessionId
        source = dto.source
    }
}

/// 照片能力状态（设置页/诊断用；与 `PhotoStatusDto` 一一对应）。
struct PhotoStatusItem: Equatable {
    let configured: Bool
    let enabled: Bool
    let ready: Bool
    let provider: String
    let providerName: String
    let model: String
    let size: String
    let reason: String
    let dailyUsedSession: Int
    let dailyLimitSession: Int
    let dailyUsedGlobal: Int
    let dailyLimitGlobal: Int
    let hourlyUsed: Int
    let hourlyLimit: Int
    let cooldownRemainingSeconds: Int

    init(dto: PhotoStatusDto) {
        configured = dto.configured
        enabled = dto.enabled
        ready = dto.ready
        provider = dto.provider
        providerName = dto.providerName
        model = dto.model
        size = dto.size
        reason = dto.reason
        dailyUsedSession = Int(dto.dailyUsedSession)
        dailyLimitSession = Int(dto.dailyLimitSession)
        dailyUsedGlobal = Int(dto.dailyUsedGlobal)
        dailyLimitGlobal = Int(dto.dailyLimitGlobal)
        hourlyUsed = Int(dto.hourlyUsed)
        hourlyLimit = Int(dto.hourlyLimit)
        cooldownRemainingSeconds = Int(dto.cooldownRemainingSeconds)
    }

    /// 一句话诊断（「照片生成未开启（photo_gen_enabled=false）」这类中文短句）。
    var summary: String { reason }
}

/// 照片生成句柄（对上层隐藏 Kotlin `IosCancellable`；与 `GroupSendHandle` / `ChatSendHandle` 同构）。
final class PhotoGenerateHandle {
    private let cancellable: IosCancellable

    init(cancellable: IosCancellable) {
        self.cancellable = cancellable
    }

    func cancel() { cancellable.cancel() }
}

// MARK: - AppGraphClient 照片扩展

@MainActor
extension AppGraphClient {

    /// 是否有照片任务在飞（UI 占位/防重入用；对应 Kotlin `PhotoBridge.isGenerating()`）。
    var isGeneratingPhoto: Bool { photoBridge.isGenerating() }

    /// 能力状态（带会话：冷却/会话日余量按该会话算；空 sessionsId 走无会话上下文口径）。
    func photoStatus(sessionId: String = "") -> PhotoStatusItem {
        let dto = sessionId.isEmpty
            ? photoBridge.photoStatus()
            : photoBridge.photoStatusForSession(sessionId: sessionId)
        return PhotoStatusItem(dto: dto)
    }

    /// 生成（或重试）一张角色照片。
    ///
    /// 参考图在本方法内用 `PhotoReferenceProvider` 备好（头像放大到 768×768 PNG + 内置风格图 JPG），
    /// 写到临时目录后走文件路径桥：头像 → `generatePhotoWithReferenceFiles`；
    /// 重试 → `retryPhotoWithReferenceFiles`（跳过同会话冷却，日/时/全局闸仍然生效）。
    ///
    /// - Parameters:
    ///   - sessionId: 会话 id（`session_<operatorId>`）
    ///   - operatorId: 角色 id（重试必须带，失败时为当前会话的 operatorId）
    ///   - avatarUri: 角色头像 URI（`knock:008` 等；`PhotoReferenceProvider` 解析）
    ///   - sceneHint: 风格匹配提示（最近一条用户消息文本；空串 = 默认街道版风格图）
    ///   - retry: true = 重试路径（跳过冷却）
    ///   - onEvent: 事件回调（Main 队列；`started → progress… → succeeded/failed/rejected/cancelled`）
    /// - Returns: 生成句柄；`nil` = 参考图准备失败（缺内置头像/风格图，调用方应提示「这张没拍成」）。
    func generatePhoto(
        sessionId: String,
        operatorId: String,
        avatarUri: String,
        sceneHint: String,
        retry: Bool,
        onEvent: @escaping (PhotoEventItem) -> Void
    ) -> PhotoGenerateHandle? {
        guard let references = PhotoReferenceProvider.prepareReferenceFiles(
            avatarUri: avatarUri,
            sceneHint: sceneHint
        ) else {
            NSLog(
                "[KnockKnock][Photo] reference files unavailable session=%@ operator=%@ avatarUri=%@",
                sessionId, operatorId, avatarUri
            )
            return nil
        }

        let handler: (PhotoEventDto) -> Void = { dto in
            assertMainQueue("photo.event")
            onEvent(PhotoEventItem(dto: dto))
        }

        let cancellable = retry
            ? photoBridge.retryPhotoWithReferenceFiles(
                sessionId: sessionId,
                operatorId: operatorId,
                avatarPngPath: references.avatarPath,
                styleRefPngPath: references.stylePath,
                onEvent: handler
            )
            : photoBridge.generatePhotoWithReferenceFiles(
                sessionId: sessionId,
                operatorId: operatorId,
                avatarPngPath: references.avatarPath,
                styleRefPngPath: references.stylePath,
                onEvent: handler
            )
        return PhotoGenerateHandle(cancellable: cancellable)
    }

    /// 取消当前照片生成（幂等；桥会先上报 `cancelled` 事件再结束协程）。
    func cancelPhoto() { photoBridge.cancelPhoto() }

    /// 照片生成总开关（`photo_gen_enabled`）。
    func setPhotoEnabled(_ enabled: Bool) { photoBridge.setEnabled(enabled: enabled) }

    /// 注册/注销**常驻**事件监听（主队列回调）。
    ///
    /// 聊天自动触发（用户说「发张照片看看」→ `ReplyStored` → 内部生成）的事件只会走这条通道，
    /// 单次 `generatePhoto(onEvent:)` 收不到。聊天页 `.task` 里注册、`.onDisappear` 里传 nil 注销。
    func setPhotoEventListener(_ handler: ((PhotoEventItem) -> Void)?) {
        guard let handler else {
            photoBridge.setEventListener(listener: nil)
            return
        }
        photoBridge.setEventListener(listener: { dto in
            assertMainQueue("photo.persistent")
            handler(PhotoEventItem(dto: dto))
        })
    }
}