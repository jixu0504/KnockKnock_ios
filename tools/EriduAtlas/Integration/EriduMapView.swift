import SwiftUI
import WebKit

/// Standalone example. Add Navigator.html to the app target's resources.
struct EriduMapView: UIViewRepresentable {
    @Environment(\.colorScheme) private var colorScheme
    var onPlaceSelected: (([String: Any]) -> Void)? = nil

    func makeCoordinator() -> Coordinator {
        Coordinator(onPlaceSelected: onPlaceSelected)
    }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.userContentController.add(context.coordinator, name: "eriduMap")
        let view = WKWebView(frame: .zero, configuration: config)
        view.navigationDelegate = context.coordinator
        view.scrollView.isScrollEnabled = false
        view.isOpaque = false
        context.coordinator.theme = colorScheme == .dark ? "dark" : "light"
        context.coordinator.onPlaceSelected = onPlaceSelected
        if let url = Bundle.main.url(forResource: "Navigator", withExtension: "html") {
            view.loadFileURL(url, allowingReadAccessTo: url.deletingLastPathComponent())
        }
        return view
    }

    func updateUIView(_ view: WKWebView, context: Context) {
        context.coordinator.theme = colorScheme == .dark ? "dark" : "light"
        context.coordinator.onPlaceSelected = onPlaceSelected
        view.evaluateJavaScript(
            "window.EriduMap?.setTheme('\(context.coordinator.theme)')",
            completionHandler: nil
        )
    }

    static func dismantleUIView(_ uiView: WKWebView, coordinator: Coordinator) {
        uiView.configuration.userContentController.removeScriptMessageHandler(forName: "eriduMap")
        uiView.navigationDelegate = nil
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKScriptMessageHandler {
        var theme = "light"
        var onPlaceSelected: (([String: Any]) -> Void)?

        init(onPlaceSelected: (([String: Any]) -> Void)?) {
            self.onPlaceSelected = onPlaceSelected
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            webView.evaluateJavaScript(
                "window.EriduMap?.setTheme('\(theme)')",
                completionHandler: nil
            )
        }

        func userContentController(
            _ userContentController: WKUserContentController,
            didReceive message: WKScriptMessage
        ) {
            guard message.name == "eriduMap",
                  let body = message.body as? [String: Any],
                  body["type"] as? String == "placeSelected",
                  let place = body["place"] as? [String: Any] else { return }
            onPlaceSelected?(place)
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
                return
            }
            // Source links are explicitly opened by the user.
            if navigationAction.navigationType == .linkActivated,
               url.scheme == "https" {
                UIApplication.shared.open(url)
            }
            // Browser image downloads require a host-app sharing implementation.
            decisionHandler(.cancel)
        }
    }
}
