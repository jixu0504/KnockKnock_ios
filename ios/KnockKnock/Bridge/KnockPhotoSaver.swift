import Photos
import UIKit

/// 相册保存（仅「添加照片」权限，不请求读取相册）。
///
/// 0.4.x：全屏看图右下角「保存到相册」使用。
/// - 只做写入，`PHPhotoLibrary.requestAuthorization(for: .addOnly)`；
/// - 回调回主线程；失败时给中文原因，不抛异常；
/// - 已在 info.plist 声明 `NSPhotoLibraryAddUsageDescription`（缺了会直接崩）。
enum KnockPhotoSaver {

    /// 保存一张图片到相册。
    /// - Parameters:
    ///   - image: 要保存的图片
    ///   - completion: 主线程回调；成功 `nil`，失败为中文原因
    static func save(_ image: UIImage, completion: @escaping (String?) -> Void) {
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
    }

    /// 便捷版：先从本地文件读图再保存（异步读取，不阻塞主线程）。
    static func save(fileURL: URL, completion: @escaping (String?) -> Void) {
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
    }
}
