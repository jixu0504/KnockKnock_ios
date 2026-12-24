import SwiftUI
import WebKit

/// WKWebView host for the self-contained offline Navigator.html resource.
/// Add Navigator.html to the app target's Copy Bundle Resources.
struct KnockNavView: UIViewRepresentable {
    @Environment(\.colorScheme) private var colorScheme
    var showsWebTopBar = false
    var onNavigationAction: ((String) -> Void)? = nil

    func makeCoordinator() -> Coordinator {
        Coordinator(showsWebTopBar: showsWebTopBar, onNavigationAction: onNavigationAction)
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
        context.coordinator.apply(theme: colorScheme == .dark ? "dark" : "light", to: webView)

        if let url = Bundle.main.url(forResource: "Navigator", withExtension: "html") {
            webView.loadFileURL(url, allowingReadAccessTo: url.deletingLastPathComponent())
        } else {
            assertionFailure("Navigator.html is missing from the app target resources")
        }
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        context.coordinator.showsWebTopBar = showsWebTopBar
        context.coordinator.onNavigationAction = onNavigationAction
        context.coordinator.apply(theme: colorScheme == .dark ? "dark" : "light", to: webView)
    }

    static func dismantleUIView(_ webView: WKWebView, coordinator: Coordinator) {
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "eriduNav")
        webView.navigationDelegate = nil
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKScriptMessageHandler {
        var showsWebTopBar: Bool
        var onNavigationAction: ((String) -> Void)?
        private weak var webView: WKWebView?

        init(showsWebTopBar: Bool, onNavigationAction: ((String) -> Void)?) {
            self.showsWebTopBar = showsWebTopBar
            self.onNavigationAction = onNavigationAction
        }

        func apply(theme: String, to webView: WKWebView) {
            self.webView = webView
            let topBar = showsWebTopBar ? "true" : "false"
            webView.evaluateJavaScript(
                "window.KnockNav?.configure({theme:'\(theme)',topBar:\(topBar),host:true})",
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
                  let type = body["type"] as? String else { return }
            DispatchQueue.main.async { [weak self] in
                self?.onNavigationAction?(type)
            }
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
            if url.isFileURL || url.scheme == "about" {
                decisionHandler(.allow)
            } else {
                decisionHandler(.cancel)
            }
        }
    }
}
