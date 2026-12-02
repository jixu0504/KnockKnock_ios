//
//  IosFolderPicker.swift
//  把 iOS 的 `UIDocumentPickerViewController` 包成 SwiftUI / async 都能用的目录选择器
//  （计划书 v1.1 §9.1–§9.2：iOS 没有 NSOpenPanel，iCloud 容器又需要付费 entitlement，
//  所以只能让用户手工在「文件」App 里选一次 iCloud 云盘目录）。
//
//  两种调用方式：
//  1) 代码流（推荐给设置页按钮）：`await IosFolderPicker.pickFolder()`；
//     `try FolderStoreIos.shared.setFolder(from: url)` 持久化 bookmark。
//  2) 视图流（`.sheet`）：`IosFolderPickerView { outcome in … }` 或
//     `.iosFolderPicker(isPresented:onFinish:)` 修饰符。
//
//  iOS 特有的一次性坑：用户第一次到 iCloud 云盘里可能**根本没有**「敲敲同步」文件夹，
//  选择器里只能看到「新建文件夹」——此时给出 `missingFolderHint` 中文引导，而不是静默失败。
//

#if os(iOS)
import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// 目录选择结果。
enum IosFolderPickOutcome {
    /// 用户选中了一个目录（可能不是「敲敲同步」，选择器无法限定目录名）。
    case picked(URL)
    /// 用户取消（含「第一次没建目录、直接返回」）。
    case cancelled
    /// 当前没有可呈现的 ViewController（例如极早期启动或已在呈现别的页面）。
    case unavailable
}

@MainActor
enum IosFolderPicker {
    /// 约定的目录名（计划书 §5.1 / §10-A2）。
    static let expectedFolderName = "敲敲同步"

    /// 第一次选不到目录时的中文引导。
    static let missingFolderHint = "请先在「文件」App 的 iCloud 云盘里新建「敲敲同步」文件夹，再回来选择"

    /// 单选正在进行的协调器（Picker 的 delegate 是 weak，必须自己持有）。
    private static var activeCoordinator: FolderPickerCoordinator?

    /// 呈现系统目录选择器并等待结果。
    static func pickFolder() async -> IosFolderPickOutcome {
        guard let presenter = topViewController() else { return .unavailable }
        return await withCheckedContinuation { continuation in
            let coordinator = FolderPickerCoordinator { outcome in
                activeCoordinator = nil
                continuation.resume(returning: outcome)
            }
            activeCoordinator = coordinator

            let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.folder], asCopy: false)
            picker.delegate = coordinator
            picker.allowsMultipleSelection = false
            picker.shouldShowFileExtensions = false
            presenter.present(picker, animated: true)
        }
    }

    /// 选中的目录是否就是约定的「敲敲同步」（名字不符仍然可用，只是可能选错目录）。
    static func isExpectedFolder(_ url: URL) -> Bool {
        url.lastPathComponent == expectedFolderName
    }

    /// 从当前场景找最上层可呈现的控制器。
    private static func topViewController() -> UIViewController? {
        let keyWindow = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .flatMap { $0.windows }
            .first { $0.isKeyWindow }
        var controller = keyWindow?.rootViewController
        while let presented = controller?.presentedViewController, !(presented is UIAlertController) {
            controller = presented
        }
        return controller
    }
}

// MARK: - 协调器

private final class FolderPickerCoordinator: NSObject, UIDocumentPickerDelegate {
    private let completion: (IosFolderPickOutcome) -> Void
    private var finished = false

    init(completion: @escaping (IosFolderPickOutcome) -> Void) {
        self.completion = completion
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { return finish(.cancelled) }
        finish(.picked(url))
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        finish(.cancelled)
    }

    private func finish(_ outcome: IosFolderPickOutcome) {
        guard !finished else { return }
        finished = true
        completion(outcome)
    }
}

// MARK: - SwiftUI 视图流

/// `.sheet` 里直接用的目录选择器。
struct IosFolderPickerView: UIViewControllerRepresentable {
    let onFinish: (IosFolderPickOutcome) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onFinish: onFinish)
    }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.folder], asCopy: false)
        picker.delegate = context.coordinator
        picker.allowsMultipleSelection = false
        picker.shouldShowFileExtensions = false
        return picker
    }

    func updateUIViewController(_ uiViewController: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        private let onFinish: (IosFolderPickOutcome) -> Void
        private var finished = false

        init(onFinish: @escaping (IosFolderPickOutcome) -> Void) {
            self.onFinish = onFinish
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            guard let url = urls.first else { return finish(.cancelled) }
            finish(.picked(url))
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            finish(.cancelled)
        }

        private func finish(_ outcome: IosFolderPickOutcome) {
            guard !finished else { return }
            finished = true
            onFinish(outcome)
        }
    }
}

extension View {
    /// `.sheet` 形态的目录选择：选中/取消后自动关 sheet 并回调。
    func iosFolderPicker(
        isPresented: Binding<Bool>,
        onFinish: @escaping (IosFolderPickOutcome) -> Void
    ) -> some View {
        sheet(isPresented: isPresented) {
            IosFolderPickerView { outcome in
                isPresented.wrappedValue = false
                onFinish(outcome)
            }
        }
    }
}

// MARK: - 与 FolderStoreIos 的接线

extension FolderStoreIos {
    /// 弹选择器 → 持久化 bookmark；取消/无 presenter 返回 nil，失败原因记在 `lastError`。
    @MainActor
    func requestAccessInteractively() async -> URL? {
        switch await IosFolderPicker.pickFolder() {
        case .picked(let url):
            return try? setFolder(from: url)
        case .cancelled, .unavailable:
            return nil
        }
    }

    /// 用户取消但目录还没建时，设置页应展示的中文提示。
    @MainActor
    static var firstTimeHint: String { IosFolderPicker.missingFolderHint }
}
#endif