//
//  PlatformImage.swift
//  位图平台抽象（计划书 v1.1 §7.2 / 参考文档 §4.8）：`UIImage` ↔ `NSImage`、缩放、裁剪。
//
//  用途（只读、不落盘，C5：媒体只能经 Kotlin `MediaRepository`）：
//  - 头像：中心方形裁剪 + 缩放（角色头像上传 / 渲染）；
//  - 生图参考图：长边压到模型允许的尺寸后再交给 shared（`ingestImage` 由 Kotlin 负责）。
//
//  两端语义差异（P3 逐条对齐时以此为唯一入口）：
//  - 编解码：iOS `jpegData(compressionQuality:)` / `pngData()`；macOS 走 `NSBitmapImageRep`；
//  - 坐标：`cropped(to:)` 的 rect 用**图片自身像素坐标**；macOS `NSImage` 原点在左下，
//    这里统一按 CGImage（左上原点、y 向下）语义实现，调用方无需关心差异；
//  - 缩放：iOS `UIGraphicsImageRenderer`；macOS 用 `NSImage(size:flipped:drawingHandler:)`。
//

import Foundation
import CoreGraphics

#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

enum PlatformImage {
    #if os(iOS)
    typealias Image = UIImage
    #elseif os(macOS)
    typealias Image = NSImage
    #endif

    /// 解码（失败返回 nil，调用方给中文提示，不抛异常）。
    static func decode(_ data: Data) -> Image? {
        #if os(iOS)
        return UIImage(data: data)
        #elseif os(macOS)
        return NSImage(data: data)
        #endif
    }

    /// 从文件读取（同步 IO，调用方负责放到后台队列）。
    static func decode(fileURL: URL) -> Image? {
        #if os(iOS)
        return UIImage(contentsOfFile: fileURL.path)
        #elseif os(macOS)
        return NSImage(contentsOf: fileURL)
        #endif
    }

    /// 像素尺寸（macOS `NSImage.size` 是点尺寸；这里按位图表示的真实像素返回）。
    static func pixelSize(_ image: Image) -> CGSize {
        #if os(iOS)
        return CGSize(width: image.size.width * image.scale, height: image.size.height * image.scale)
        #elseif os(macOS)
        if let rep = image.representations.first {
            return CGSize(width: rep.pixelsWide, height: rep.pixelsHigh)
        }
        return image.size
        #endif
    }

    /// JPEG 编码（用于聊天图片 / 参考图上传）。
    static func jpegData(_ image: Image, quality: CGFloat = 0.8) -> Data? {
        #if os(iOS)
        return image.jpegData(compressionQuality: quality)
        #elseif os(macOS)
        guard let tiff = image.tiffRepresentation,
              let rep = NSBitmapImageRep(data: tiff) else { return nil }
        return rep.representation(using: .jpeg, properties: [.compressionFactor: quality])
        #endif
    }

    /// PNG 编码（用于头像 / 保存图片 / 透明通道场景）。
    static func pngData(_ image: Image) -> Data? {
        #if os(iOS)
        return image.pngData()
        #elseif os(macOS)
        guard let tiff = image.tiffRepresentation,
              let rep = NSBitmapImageRep(data: tiff) else { return nil }
        return rep.representation(using: .png, properties: [:])
        #endif
    }

    /// 长边缩放到 `maxDimension`（小于等于目标尺寸时原样返回，不放大）。
    static func scaled(_ image: Image, maxDimension: CGFloat) -> Image {
        let current = pixelSize(image)
        let longest = max(current.width, current.height)
        guard longest > maxDimension, longest > 0, maxDimension > 0 else { return image }
        let ratio = maxDimension / longest
        let target = CGSize(width: (current.width * ratio).rounded(), height: (current.height * ratio).rounded())
        return resized(image, to: target)
    }

    /// 按像素矩形裁剪（超出边界自动收敛到图片范围内）。
    static func cropped(_ image: Image, to rect: CGRect) -> Image {
        #if os(iOS)
        guard let cg = image.cgImage else { return image }
        guard let cropped = cg.cropping(to: clamp(rect, in: CGSize(width: cg.width, height: cg.height))) else {
            return image
        }
        return UIImage(cgImage: cropped, scale: image.scale, orientation: image.imageOrientation)
        #elseif os(macOS)
        guard let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil) else { return image }
        guard let cropped = cg.cropping(to: clamp(rect, in: CGSize(width: cg.width, height: cg.height))) else {
            return image
        }
        return NSImage(cgImage: cropped, size: NSSize(width: cropped.width, height: cropped.height))
        #endif
    }

    /// 中心方形裁剪后缩放到 `side`（头像统一口径：裁掉长边多余部分，不拉伸变形）。
    static func squared(_ image: Image, side: CGFloat) -> Image {
        let current = pixelSize(image)
        let shortest = min(current.width, current.height)
        guard shortest > 0, side > 0 else { return image }
        let origin = CGPoint(x: (current.width - shortest) / 2, y: (current.height - shortest) / 2)
        let center = cropped(image, to: CGRect(origin: origin, size: CGSize(width: shortest, height: shortest)))
        if shortest == side { return center }
        return resized(center, to: CGSize(width: side, height: side))
    }

    // MARK: - 内部

    private static func resized(_ image: Image, to target: CGSize) -> Image {
        guard target.width > 0, target.height > 0 else { return image }
        #if os(iOS)
        let format = UIGraphicsImageRendererFormat.default()
        // scale = 1：本文件所有尺寸都用**像素**口径（见 `pixelSize`），
        // 若沿用原图 scale 会按 @2x/@3x 再放大一次，导致输出像素与 target 不一致。
        format.scale = 1
        return UIGraphicsImageRenderer(size: target, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
        #elseif os(macOS)
        return NSImage(size: NSSize(width: target.width, height: target.height), flipped: false) { rect in
            NSGraphicsContext.current?.imageInterpolation = .high
            image.draw(in: rect, from: .zero, operation: .copy, fraction: 1)
            return true
        }
        #endif
    }

    /// 把裁剪矩形收敛到图片范围内（避免越界返回 nil）。
    private static func clamp(_ rect: CGRect, in size: CGSize) -> CGRect {
        let width = min(rect.width, size.width)
        let height = min(rect.height, size.height)
        let x = max(0, min(rect.origin.x, size.width - width))
        let y = max(0, min(rect.origin.y, size.height - height))
        return CGRect(x: x.rounded(), y: y.rounded(), width: width.rounded(), height: height.rounded())
    }
}