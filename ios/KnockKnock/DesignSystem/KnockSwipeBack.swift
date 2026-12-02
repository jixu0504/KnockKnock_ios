import SwiftUI

#if os(iOS)
import UIKit
#endif

/// 全面屏「左侧边缘右划返回」适配（0.4.2）。
///
/// 本工程所有页面都用 `.knockHideToolbar()` 隐藏系统导航栏并自绘 `KnockHeader`；
/// SwiftUI 在导航栏隐藏时会把 `interactivePopGestureRecognizer` 关掉，导致边缘右划失效。
/// 这里挂一个零尺寸的 UIKit 视图，拿到所在的 `UINavigationController` 后：
/// 1. 重新启用 `interactivePopGestureRecognizer`；
/// 2. 把 delegate 换成本类（只在 `viewControllers.count > 1` 时放行），避免在根页横划把页面带走；
/// 3. 保留系统手势的视觉与物理特性（跟手、可取消），不自造 SwiftUI DragGesture。
///
/// 用法：挂在 `NavigationStack` 的根内容上（见 `TabRootStack`），`background` 方式不参与布局。
#if os(macOS)
/// macOS：没有 `UINavigationController` 的边缘返回手势，整个探针退化为空 View
/// （返回改用 ⌘[，见 `KnockKnockMac/MacCommands.swift`）。
struct KnockSwipeBackEnabler: View {
    var body: some View { Color.clear.frame(width: 0, height: 0) }
}
#else
struct KnockSwipeBackEnabler: UIViewControllerRepresentable {
    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIViewController(context: Context) -> UIViewController {
        let controller = ProbeViewController()
        controller.coordinator = context.coordinator
        controller.view.backgroundColor = .clear
        controller.view.isUserInteractionEnabled = false
        return controller
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {
        (uiViewController as? ProbeViewController)?.coordinator = context.coordinator
    }

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        /// 最近一次成功启用的导航控制器（用于日志/自检）。
        static weak var lastEnabled: UINavigationController?

        /// 当前挂载的导航控制器（delegate 回调里用它判断栈深；
        /// `gestureRecognizer.view` 是 UIView 而不是 UINavigationController，不能强转）。
        private weak var navigation: UINavigationController?

        func attach(to navigationController: UINavigationController?) {
            guard let navigationController else { return }
            guard let gesture = navigationController.interactivePopGestureRecognizer else { return }
            navigation = navigationController
            gesture.isEnabled = true
            gesture.delegate = self
            Coordinator.lastEnabled = navigationController
        }

        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            // 只在有上一级时放行；根页横划不应触发返回（避免把根页移除）。
            guard let navigation else { return false }
            return navigation.viewControllers.count > 1
        }

        /// 与滚动/其它手势共存（`true` = 允许同时识别），不抢横滑关闭的手势。
        func gestureRecognizer(
            _ gestureRecognizer: UIGestureRecognizer,
            shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer
        ) -> Bool {
            true
        }
    }

    /// 探针 VC：出现/布局时反复尝试挂载（SwiftUI 里导航控制器可能晚几帧才就位）。
    final class ProbeViewController: UIViewController {
        weak var coordinator: Coordinator?

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            attach()
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            attach()
        }

        private func attach() {
            guard let navigationController else { return }
            coordinator?.attach(to: navigationController)
            // 诊断：`--swipeback-debug` 时打印手势真实状态（isEnabled / delegate / 栈深），
            // 用于在无法注入触控的环境里确认「手势已重新启用」。
            guard ProcessInfo.processInfo.arguments.contains("--swipeback-debug") else { return }
            let gesture = navigationController.interactivePopGestureRecognizer
            SelfTestLog.add(
                "swipe-back state enabled=\(gesture?.isEnabled == true ? 1 : 0) " +
                "delegate=\(gesture?.delegate.map { String(describing: type(of: $0)) } ?? "nil") " +
                "vcs=\(navigationController.viewControllers.count) " +
                "gestureExists=\(gesture != nil ? 1 : 0)"
            )
        }
    }
}
#endif

extension View {
    /// 启用「左侧边缘右划返回」（导航栏隐藏时系统会禁用，这里恢复）——仅 iOS。
    func knockSwipeBackEnabled() -> some View {
        background(KnockSwipeBackEnabler().frame(width: 0, height: 0).allowsHitTesting(false))
    }
}
