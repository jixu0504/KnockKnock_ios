import Foundation

#if os(iOS)
import Photos
import UIKit
#elseif os(macOS)
import AppKit
#endif

/// 相册保存（仅「添加照片」权限，不请求读取相册）。
///
/// 0.4.x：全屏看图右下角「保存到相册」使用。
/// - 只做写入，`PHPhotoLibrary.requestAuthorization(for: .addOnly)`；
/// - 回调回主线程；失败时给中文原因，不抛异常；
/// - 已在 info.plist 声明 `NSPhotoLibraryAddUsageDescription`（缺了会直接崩）。
///
/// macOS：没有相册 API，`save` 转发到 `PlatformPhotoSaver`（`NSSavePanel` 落盘 PNG），
/// 对外签名与回调口径完全一致，5 处调用点零改动。
enum KnockPhotoSaver {

    /// 保存一张图片到相册（iOS）/ 导出 PNG（macOS）。
    /// - Parameters:
    ///   - image: 要保存的图片
    ///   - completion: 主线程回调；成功 `nil`，失败为中文原因
    static func save(_ image: UIImage, completion: @escaping (String?) -> Void) {
        #if os(macOS)
        PlatformPhotoSaver.save(image, completion: completion)
        #else
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
            guard status == .authorized || status == .limited else {
                let reason = status == .denied
                    ? "没有相册写入权限，请在 设置 → 敲敲 → 照片 中允许「添加照片」"
                    : "相册权限不可用，请稍后重试"
                DispatchQueue.main.async { completion(reason) }
                return
            }
            PHPhotoLibrary.shared().performChanges {
                PHAssetChangeRequest.creationRequestForAsset(from: image)
            } completionHandler: { success, error in
                DispatchQueue.main.async {
                    if success {
                        completion(nil)
                    } else {
                        completion(error?.localizedDescription ?? "保存失败，请稍后重试")
                    }
                }
            }
        }
        #endif
    }

    /// 便捷版：先从本地文件读图再保存（异步读取，不阻塞主线程）。
    static func save(fileURL: URL, completion: @escaping (String?) -> Void) {
        #if os(macOS)
        PlatformPhotoSaver.save(fileURL: fileURL, completion: completion)
        #else
        Task.detached(priority: .userInitiated) {
            let image = UIImage(contentsOfFile: fileURL.path)
            await MainActor.run {
                guard let image else {
                    completion("图片文件读不出来，可能已被清理")
                    return
                }
                save(image, completion: completion)
            }
        }
        #endif
    }
}
