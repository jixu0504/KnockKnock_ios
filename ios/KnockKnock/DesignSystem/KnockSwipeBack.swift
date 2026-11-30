import SwiftUI
import UIKit

/// 全面屏「左侧边缘右划返回」适配（0.4.2）。
///
/// 本工程所有页面都用 `.toolbar(.hidden, for: .navigationBar)` 隐藏系统导航栏并自绘 `KnockHeader`；
/// SwiftUI 在导航栏隐藏时会把 `interactivePopGestureRecognizer` 关掉，导致边缘右划失效。
/// 这里挂一个零尺寸的 UIKit 视图，拿到所在的 `UINavigationController` 后：
/// 1. 重新启用 `interactivePopGestureRecognizer`；
/// 2. 把 delegate 换成本类（只在 `viewControllers.count > 1` 时放行），避免在根页横划把页面带走；
/// 3. 保留系统手势的视觉与物理特性（跟手、可取消），不自造 SwiftUI DragGesture。
///
/// 用法：挂在 `NavigationStack` 的根内容上（见 `TabRootStack`），`background` 方式不参与布局。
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

        func attach(to navigationController: UINavigationController?) {
            guard let navigationController else { return }
            guard let gesture = navigationController.interactivePopGestureRecognizer else { return }
            gesture.isEnabled = true
            gesture.delegate = self
            Coordinator.lastEnabled = navigationController
        }

        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            (gestureRecognizer.view as? UINavigationController)?.viewControllers.count ?? 0 > 1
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
            SelfTestLog.add("swipe-back attached nav=vcs\(navigationController.viewControllers.count)")
        }
    }
}

extension View {
    /// 启用「左侧边缘右划返回」（导航栏隐藏时系统会禁用，这里恢复）。
    func knockSwipeBackEnabled() -> some View {
        background(KnockSwipeBackEnabler().frame(width: 0, height: 0).allowsHitTesting(false))
    }
}
