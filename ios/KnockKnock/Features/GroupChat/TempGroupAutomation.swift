import Foundation

@MainActor
enum GroupLaunchOptions {
    private static var didRun = false

    private static var arguments: [String] { ProcessInfo.processInfo.arguments }

    static var requestedCategory: ContactsCategory? {
        guard let index = arguments.firstIndex(of: "--contacts-category"),
              index + 1 < arguments.count else { return nil }
        switch arguments[index + 1].lowercased() {
        case "groups", "group": return .groups
        case "private", "chat", "privatechats": return .privateChat
        default: return nil
        }
    }
    static func openFirstIfRequested(environment: AppEnvironment, router: AppRouter) async {
        guard arguments.contains("--group-open-first-demo"), !didRun else { return }
        didRun = true
        if case .success(let groups) = await environment.bridge.loadGroups(),
           let first = groups.first(where: { $0.memberCount >= 2 }) ?? groups.first {
            router.openGroupChat(sessionId: first.sessionId)
        }
    }
}
