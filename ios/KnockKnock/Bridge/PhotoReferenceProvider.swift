//
//  PhotoReferenceProvider.swift
//  0.4.0 角色照片生成 · 参考图准备（Swift 侧；只依赖 UIKit / Foundation / Shared）
//
//  背景（计划书 §4.2b 实测结论）：`wan2.5-i2i-preview` 需要**双参考图**：
//    images[0] = 角色头像（锁身份）  —— 内置 `Resources/AvatarsKnock/knock_NNN.png`（250×250，必须放大到 ≥512）
//    images[1] = 内置风格图（锁画风与自拍构图）—— `Resources/PhotoStyleRefs/style_selfie_*.jpg`（768×1024）
//
//  本文件只做「把内置素材变成桥能吃的参考图」：
//    头像 → CoreGraphics 放大到 768×768 → PNG Data；
//    风格图 → 原样 Data（已 768×1024，不再缩放）。
//
//  两种交付方式（PhotoBridge 两者都收）：
//    1. 文件路径（推荐）：写到 NSTemporaryDirectory，调
//       `photo.generatePhotoWithReferenceFiles(sessionId:operatorId:avatarPngPath:styleRefPngPath:onEvent:)`
//       —— 避免把 MB 级字节逐个元素拷进 KotlinByteArray；
//    2. 字节：用 `kotlinByteArray(from:)` 转成 `KotlinByteArray` 后调 `generatePhoto(...)`。
//
//  纪律：不碰 DesignSystem / ChatView / 群聊链路；本文件是新增文件（Xcode 工程用文件系统同步组，自动纳入编译）。
//

import Foundation
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif
import Shared

enum PhotoReferenceProvider {

    /// 头像放大目标边长（lead 实测口径 768×768；两张参考图宽高都必须 ≥512、≤4096）。
    static let avatarSide: CGFloat = 768

    /// 内置风格图（与 `PhotoBridge` / `PhotoPromptTemplates.StyleRefs` 的文件名一致）。
    enum StyleRef: String, CaseIterable {
        /// 庭院版：古风 / 街巷 / 傍晚。
        case courtyard = "style_selfie_courtyard"
        /// 街道版：现代街区 / 日间（匹配不到时的默认值）。
        case street = "style_selfie_street"
    }

    // MARK: - 头像

    /// `knock:008` / `knock_008` / `8` → `knock_008`；无法识别返回 nil。
    static func avatarAssetName(for avatarUri: String) -> String? {
        let raw = avatarUri.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty else { return nil }
        if raw.hasPrefix("knock:") {
            let digits = raw.dropFirst("knock:".count)
            return "knock_" + String(repeating: "0", count: max(0, 3 - digits.count)) + digits
        }
        if raw.hasPrefix("knock_") { return raw }
        let digits = raw.filter(\.isNumber)
        guard !digits.isEmpty else { return nil }
        return "knock_" + String(repeating: "0", count: max(0, 3 - digits.count)) + digits
    }

    /// 内置头像 PNG（原图，250×250）。
    static func avatarImageData(for avatarUri: String) -> Data? {
        guard let name = avatarAssetName(for: avatarUri) else { return nil }
        guard let path = bundledPath(name: name, ext: "png", subdirectory: "AvatarsKnock") else { return nil }
        return try? Data(contentsOf: URL(fileURLWithPath: path))
    }

    /// 头像 → 768×768 PNG Data（CoreGraphics 缩放；不做高质量插值，只满足尺寸下限）。
    static func avatarPNGData(for avatarUri: String) -> Data? {
        guard let data = avatarImageData(for: avatarUri), let image = UIImage(data: data) else { return nil }
        return scaledPNG(image: image, side: avatarSide)
    }

    // MARK: - 风格图

    /// 场景/触发文本 → 风格图（关键字粗匹配；匹配不到默认街道版，与 Kotlin 侧同一口径）。
    static func styleRef(for sceneHint: String) -> StyleRef {
        let markers = ["庭院", "院子", "街巷", "古风", "木质", "和风", "老城", "庙", "亭", "塔",
                       "傍晚", "黄昏", "夕阳", "夕照", "日落", "golden hour"]
        return markers.contains { sceneHint.contains($0) } ? .courtyard : .street
    }

    /// 内置风格图原始字节（768×1024 JPG，直接用）。
    static func styleRefData(_ ref: StyleRef = .street) -> Data? {
        guard let path = bundledPath(name: ref.rawValue, ext: "jpg", subdirectory: "PhotoStyleRefs")
                ?? bundledPath(name: ref.rawValue, ext: "jpeg", subdirectory: "PhotoStyleRefs")
                ?? bundledPath(name: ref.rawValue, ext: "png", subdirectory: "PhotoStyleRefs")
        else { return nil }
        return try? Data(contentsOf: URL(fileURLWithPath: path))
    }

    // MARK: - 交付给 PhotoBridge（文件路径优先）

    /// 把头像 PNG 写到临时目录，返回绝对路径（供 `generatePhotoWithReferenceFiles` 使用）。
    static func writeTemporaryAvatar(avatarUri: String) -> String? {
        guard let data = avatarPNGData(for: avatarUri) else { return nil }
        return writeTemporary(data: data, fileName: "photo_avatar_\(avatarAssetName(for: avatarUri) ?? "unknown").png")
    }

    /// 把风格图写到临时目录，返回绝对路径。
    static func writeTemporaryStyleRef(for sceneHint: String) -> String? {
        let ref = styleRef(for: sceneHint)
        guard let data = styleRefData(ref) else { return nil }
        return writeTemporary(data: data, fileName: "photo_style_\(ref.rawValue).jpg")
    }

    /// 一次备好两张参考图（失败返回 nil；调用方据此提示「这张没拍成」）。
    static func prepareReferenceFiles(avatarUri: String, sceneHint: String) -> (avatarPath: String, stylePath: String)? {
        guard let avatar = writeTemporaryAvatar(avatarUri: avatarUri),
              let style = writeTemporaryStyleRef(for: sceneHint) else { return nil }
        return (avatar, style)
    }

    // MARK: - 字节形态（`generatePhoto(avatarPng:styleRefPng:)` 用）

    /// Data → `KotlinByteArray`（K/N 导出类型；逐元素写入是跨语言唯一可靠方式）。
    ///
    /// 注意：参考图约 0.5–1.5MB，逐元素写入有明显开销；**优先用文件路径版本**。
    static func kotlinByteArray(from data: Data) -> KotlinByteArray {
        let array = KotlinByteArray(size: Int32(data.count))
        data.withUnsafeBytes { raw in
            for index in 0..<data.count {
                array.set(index: Int32(index), value: Int8(bitPattern: raw[index]))
            }
        }
        return array
    }

    // MARK: - 内部

    private static func scaledPNG(image: UIImage, side: CGFloat) -> Data? {
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format)
        let scaled = renderer.image { _ in
            image.draw(in: CGRect(x: 0, y: 0, width: side, height: side))
        }
        #if os(macOS)
        return scaled.knockPNGData
        #else
        return scaled.pngData()
        #endif
    }

    private static func bundledPath(name: String, ext: String, subdirectory: String) -> String? {
        Bundle.main.path(forResource: name, ofType: ext, inDirectory: subdirectory)
            ?? Bundle.main.path(forResource: "\(subdirectory)/\(name)", ofType: ext)
            ?? Bundle.main.path(forResource: name, ofType: ext)
    }

    private static func writeTemporary(data: Data, fileName: String) -> String? {
        let directory = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("photo_refs", isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let url = directory.appendingPathComponent(fileName)
            try data.write(to: url, options: .atomic)
            return url.path
        } catch {
            NSLog("[PhotoReference] write failed: %@", error.localizedDescription)
            return nil
        }
    }
}