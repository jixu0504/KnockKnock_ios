import SwiftUI

#if os(iOS)
import UIKit
import UniformTypeIdentifiers
import WebKit

struct MapNavigationView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var colorScheme

    @State private var module = MapNavigationModuleStore.activeModule()
    @State private var moduleReloadID = UUID()
    @State private var isImporting = false
    @State private var isConfirmingReset = false
    @State private var alertTitle = "地图模块"
    @State private var alertMessage = ""
    @State private var showsAlert = false

    var body: some View {
        ZStack {
            KnockTokens.canvas.ignoresSafeArea()

            VStack(spacing: 0) {
                KnockHeader(
                    title: "新艾利都地图",
                    subtitle: module.subtitle,
                    showsBack: true,
                    onBack: { dismiss() }
                ) {
                    Menu {
                        Button("导入地图更新", systemImage: "square.and.arrow.down") {
                            isImporting = true
                        }
                        if module.isImported {
                            Button("恢复内置地图", systemImage: "arrow.uturn.backward") {
                                isConfirmingReset = true
                            }
                        }
                    } label: {
                        Image(systemName: "ellipsis")
                            .font(.system(size: 17, weight: .heavy))
                            .foregroundStyle(KnockTokens.textPrimary)
                            .frame(width: 44, height: 44)
                            .background(KnockTokens.row, in: Capsule())
                            .overlay(Capsule().strokeBorder(KnockTokens.strokeSecondary, lineWidth: 1.5))
                    }
                    .accessibilityLabel("地图模块选项")
                }

                KnockNavigationWebView(
                    htmlURL: module.url,
                    theme: colorScheme == .dark ? "dark" : "light",
                    onClose: { dismiss() }
                )
                // Imported updates replace the same Application Support URL.
                // A distinct identity makes WKWebView reopen the new file.
                .id(moduleReloadID)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .knockHiddenNavigationBar()
        .fileImporter(
            isPresented: $isImporting,
            allowedContentTypes: [.html],
            allowsMultipleSelection: false,
            onCompletion: handleImport
        )
        .confirmationDialog(
            "恢复内置地图？",
            isPresented: $isConfirmingReset,
            titleVisibility: .visible
        ) {
            Button("恢复内置地图", role: .destructive, action: restoreBundledMap)
            Button("取消", role: .cancel) {}
        } message: {
            Text("已导入的地图模块会从本机移除，之后仍可重新导入。")
        }
        .alert(alertTitle, isPresented: $showsAlert) {
            Button("好", role: .cancel) {}
        } message: {
            Text(alertMessage)
        }
    }

    private func handleImport(_ result: Result<[URL], Error>) {
        do {
            let urls = try result.get()
            guard let url = urls.first else { return }
            module = try MapNavigationModuleStore.install(from: url)
            moduleReloadID = UUID()
            alertTitle = "地图已更新"
            let versionLabel = module.version.map { "v\($0)" } ?? "HTML"
            alertMessage = "已启用地图模块（\(versionLabel)）。下次可从“互动 → 新艾利都地图”继续导入更新。"
        } catch {
            alertTitle = "导入失败"
            alertMessage = error.localizedDescription
        }
        showsAlert = true
    }

    private func restoreBundledMap() {
        do {
            module = try MapNavigationModuleStore.restoreBundled()
            moduleReloadID = UUID()
            alertTitle = "已恢复内置地图"
            alertMessage = "当前使用应用内置的地图模块。"
        } catch {
            alertTitle = "恢复失败"
            alertMessage = error.localizedDescription
        }
        showsAlert = true
    }
}

private struct MapNavigationModule {
    let url: URL
    let isImported: Bool
    let version: String?

    var subtitle: String {
        let source = isImported ? "已导入模块" : "内置模块"
        return "\(source)\(version.map { " · v\($0)" } ?? "") · 离线浏览与模拟导航"
    }
}

private enum MapNavigationModuleStore {
    private static let importedFileName = "KnockNav.html"
    private static let importedVersionKey = "map_navigation.imported_version"
    private static let maximumHTMLBytes = 64 * 1024 * 1024

    static func activeModule() -> MapNavigationModule {
        if let installedURL = installedURL,
           FileManager.default.fileExists(atPath: installedURL.path) {
            return MapNavigationModule(
                url: installedURL,
                isImported: true,
                version: UserDefaults.standard.string(forKey: importedVersionKey)
            )
        }
        return MapNavigationModule(
            url: Bundle.main.url(forResource: "KnockNav", withExtension: "html") ?? URL(fileURLWithPath: "/dev/null"),
            isImported: false,
            version: bundledVersion()
        )
    }

    static func install(from sourceURL: URL) throws -> MapNavigationModule {
        guard sourceURL.pathExtension.lowercased() == "html" else {
            throw MapNavigationModuleError.unsupportedFile
        }

        let hasScope = sourceURL.startAccessingSecurityScopedResource()
        defer {
            if hasScope { sourceURL.stopAccessingSecurityScopedResource() }
        }

        if let fileSize = try? sourceURL.resourceValues(forKeys: [.fileSizeKey]).fileSize,
           fileSize > maximumHTMLBytes {
            throw MapNavigationModuleError.fileTooLarge
        }

        let data = try Data(contentsOf: sourceURL, options: .mappedIfSafe)
        guard data.count <= maximumHTMLBytes else { throw MapNavigationModuleError.fileTooLarge }
        guard let html = String(data: data, encoding: .utf8) else {
            throw MapNavigationModuleError.invalidEncoding
        }
        try validate(html)

        guard let destination = installedURL else { throw MapNavigationModuleError.storageUnavailable }
        do {
            try FileManager.default.createDirectory(
                at: destination.deletingLastPathComponent(),
                withIntermediateDirectories: true
            )
            try data.write(to: destination, options: .atomic)
        } catch {
            throw MapNavigationModuleError.cannotSave(error.localizedDescription)
        }

        let version = version(in: html)
        if let version {
            UserDefaults.standard.set(version, forKey: importedVersionKey)
        } else {
            UserDefaults.standard.removeObject(forKey: importedVersionKey)
        }
        return MapNavigationModule(url: destination, isImported: true, version: version)
    }

    static func restoreBundled() throws -> MapNavigationModule {
        guard let bundledURL = Bundle.main.url(forResource: "KnockNav", withExtension: "html") else {
            throw MapNavigationModuleError.bundledMapMissing
        }
        if let installedURL {
            if FileManager.default.fileExists(atPath: installedURL.path) {
                try FileManager.default.removeItem(at: installedURL)
            }
        }
        UserDefaults.standard.removeObject(forKey: importedVersionKey)
        return MapNavigationModule(url: bundledURL, isImported: false, version: bundledVersion())
    }

    private static var installedURL: URL? {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?
            .appendingPathComponent("MapNavigation", isDirectory: true)
            .appendingPathComponent(importedFileName)
    }

    private static func bundledVersion() -> String? {
        guard let url = Bundle.main.url(forResource: "KnockNav", withExtension: "html"),
              let html = try? String(contentsOf: url, encoding: .utf8) else { return nil }
        return version(in: html)
    }

    private static func version(in html: String) -> String? {
        let pattern = #""version"\s*:\s*"([^"\\]+)""#
        guard let regex = try? NSRegularExpression(pattern: pattern),
              let match = regex.firstMatch(in: html, range: NSRange(html.startIndex..., in: html)),
              let capture = Range(match.range(at: 1), in: html) else { return nil }
        return String(html[capture])
    }

    private static func validate(_ html: String) throws {
        let lowercased = html.lowercased()
        guard lowercased.contains("<html"), lowercased.contains("window.knocknav"),
              lowercased.contains("eridunav") else {
            throw MapNavigationModuleError.missingHostInterface
        }

        let blockedPatterns = [
            #"(?is)<script\b[^>]*\bsrc\s*="#,
            #"(?is)<link\b[^>]*\bhref\s*="#,
            #"(?is)<iframe\b"#,
            #"(?is)\bfetch\s*\("#,
            #"(?is)\bXMLHttpRequest\b"#,
            #"(?is)\bWebSocket\s*\("#,
            #"(?is)\bEventSource\s*\("#,
            #"(?is)navigator\.sendBeacon\s*\("#
        ]
        if blockedPatterns.contains(where: { html.range(of: $0, options: .regularExpression) != nil }) {
            throw MapNavigationModuleError.externalDependencies
        }
    }
}

private enum MapNavigationModuleError: LocalizedError {
    case unsupportedFile
    case fileTooLarge
    case invalidEncoding
    case missingHostInterface
    case externalDependencies
    case storageUnavailable
    case bundledMapMissing
    case cannotSave(String)

    var errorDescription: String? {
        switch self {
        case .unsupportedFile:
            return "请选择地图导航模块导出的 .html 文件。"
        case .fileTooLarge:
            return "地图 HTML 超过 64 MB，未替换当前模块。"
        case .invalidEncoding:
            return "文件无法按 UTF-8 读取，当前地图未改变。"
        case .missingHostInterface:
            return "文件缺少敲敲地图导航接口。请导入包含 KnockNav 接口的自包含 HTML。"
        case .externalDependencies:
            return "地图模块包含外部脚本、嵌入页面或网络请求。请先导出为离线自包含 HTML。"
        case .storageUnavailable:
            return "无法访问地图模块的本地存储。"
        case .bundledMapMissing:
            return "应用内置地图资源缺失。"
        case .cannotSave(let detail):
            return "地图没有替换成功，现用版本保持不变。\n\(detail)"
        }
    }
}

private struct KnockNavigationWebView: UIViewRepresentable {
    let htmlURL: URL
    let theme: String
    let onClose: () -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(htmlURL: htmlURL, onClose: onClose)
    }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.userContentController.add(context.coordinator, name: "eriduNav")
        let webView = WKWebView(frame: .zero, configuration: configuration)
        webView.navigationDelegate = context.coordinator
        webView.scrollView.isScrollEnabled = false
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        webView.isOpaque = false
        webView.backgroundColor = .clear
        context.coordinator.apply(theme: theme, to: webView)
        webView.loadFileURL(htmlURL, allowingReadAccessTo: htmlURL.deletingLastPathComponent())
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        context.coordinator.onClose = onClose
        context.coordinator.apply(theme: theme, to: webView)
    }

    static func dismantleUIView(_ webView: WKWebView, coordinator: Coordinator) {
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "eriduNav")
        webView.navigationDelegate = nil
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKScriptMessageHandler {
        private let htmlURL: URL
        var onClose: () -> Void

        init(htmlURL: URL, onClose: @escaping () -> Void) {
            self.htmlURL = htmlURL.standardizedFileURL
            self.onClose = onClose
        }

        func apply(theme: String, to webView: WKWebView) {
            // Keep the HTML masthead hidden to avoid a second header. The
            // native KnockHeader is the visible exit control. Page-originated
            // back/close messages are still routed to the same dismiss action.
            webView.evaluateJavaScript(
                "window.KnockNav?.configure({theme:'\(theme)',topBar:false,host:true,colors:{accent:'#F2FF00'}})",
                completionHandler: nil
            )
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            apply(theme: webView.traitCollection.userInterfaceStyle == .dark ? "dark" : "light", to: webView)
        }

        func userContentController(
            _ userContentController: WKUserContentController,
            didReceive message: WKScriptMessage
        ) {
            guard message.name == "eriduNav",
                  let body = message.body as? [String: Any],
                  let type = body["type"] as? String,
                  type == "back" || type == "close" else { return }
            DispatchQueue.main.async { [weak self] in self?.onClose() }
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            guard let url = navigationAction.request.url else {
                decisionHandler(.cancel)
                return
            }
            if url.isFileURL, url.standardizedFileURL == htmlURL {
                decisionHandler(.allow)
            } else if url.scheme == "about" {
                decisionHandler(.allow)
            } else {
                if navigationAction.navigationType == .linkActivated,
                   let scheme = url.scheme?.lowercased(),
                   scheme == "https" || scheme == "http" {
                    UIApplication.shared.open(url)
                }
                decisionHandler(.cancel)
            }
        }
    }
}
#else
struct MapNavigationView: View {
    var body: some View {
        KnockEmptyState(
            title: "地图导航仅在 iOS 提供",
            message: "请在 iPhone 或 iPad 上浏览新艾利都地图。",
            systemImage: "map"
        )
    }
}
#endif
