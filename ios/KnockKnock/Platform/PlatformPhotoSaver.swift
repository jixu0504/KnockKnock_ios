//
//  PlatformPhotoSaver.swift
//  「保存图片」平台抽象（计划书 v1.1 §7.2 / §8）。
//
//  iOS ：写入系统相册（复用既有 `KnockPhotoSaver`，请求 `addOnly` 权限）；
//  macOS：没有相册 API → `NSSavePanel`，默认目录 `~/Pictures`，PNG 落盘（用户选区 entitlement 已开）。
//
//  回调口径沿用 `KnockPhotoSaver`：主线程回调，`nil` = 成功，非 nil = 可直接展示的中文原因。
//  **注意**：macOS 分支把「用户取消」也以文案返回（现有调用方把非 nil 当失败展示），
//  P7 收口时再区分「取消」与「失败」（届时改调用方判定，不改本文件的签名）。
//

import Foundation

#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
import UniformTypeIdentifiers
#endif

enum PlatformPhotoSaver {
    #if os(iOS)
    typealias Image = UIImage
    #elseif os(macOS)
    typealias Image = NSImage
    #endif

    /// 保存一张图片。
    /// - Parameters:
    ///   - image: 要保存的位图
    ///   - suggestedName: 建议文件名（macOS 保存面板的默认名）
    ///   - completion: 主线程回调；`nil` = 成功
    static func save(_ image: Image, suggestedName: String = "敲敲-图片.png", completion: @escaping (String?) -> Void) {
        #if os(iOS)
        KnockPhotoSaver.save(image, completion: completion)
        #elseif os(macOS)
        guard let data = PlatformImage.pngData(image) else {
            DispatchQueue.main.async { completion("图片编码失败，请稍后重试") }
            return
        }
        presentSavePanelOnMain(data: data, suggestedName: suggestedName, completion: completion)
        #endif
    }

    /// 保存本地文件：异步读图后走 `save(_:suggestedName:completion:)`，不阻塞主线程。
    static func save(fileURL: URL, suggestedName: String = "敲敲-图片.png", completion: @escaping (String?) -> Void) {
        #if os(iOS)
        KnockPhotoSaver.save(fileURL: fileURL, completion: completion)
        #elseif os(macOS)
        Task.detached(priority: .userInitiated) {
            guard let image = PlatformImage.decode(fileURL: fileURL) else {
                await MainActor.run { completion("图片文件读不出来，可能已被清理") }
                return
            }
            await MainActor.run {
                save(image, suggestedName: suggestedName, completion: completion)
            }
        }
        #endif
    }

    #if os(macOS)
    /// 主线程入口：AppKit 面板只能在主线程弹（调用方可能来自任意队列）。
    private static func presentSavePanelOnMain(data: Data, suggestedName: String, completion: @escaping (String?) -> Void) {
        Task { @MainActor in
            presentSavePanel(data: data, suggestedName: suggestedName, completion: completion)
        }
    }

    /// 弹出保存面板（主线程）；用户选定后写 PNG。
    @MainActor
    static func presentSavePanel(data: Data, suggestedName: String, completion: @escaping (String?) -> Void) {
        let panel = NSSavePanel()
        panel.title = "保存图片"
        panel.prompt = "保存"
        panel.allowedContentTypes = [.png]
        panel.canCreateDirectories = true
        panel.nameFieldStringValue = suggestedName
        panel.directoryURL = defaultPictureDirectory()
        panel.begin { response in
            guard response == .OK, let url = panel.url else {
                completion("已取消保存")
                return
            }
            do {
                try data.write(to: url, options: .atomic)
                completion(nil)
            } catch {
                completion("保存失败：\(error.localizedDescription)")
            }
        }
    }

    /// 保存面板默认目录：`~/Pictures`（沙盒下经 `NSSearchPathForDirectoriesInDomains` 解析）。
    private static func defaultPictureDirectory() -> URL? {
        FileManager.default.urls(for: .picturesDirectory, in: .userDomainMask).first
    }
    #endif
}