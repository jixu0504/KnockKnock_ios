import SwiftUI

/// Per-character authorization for carrying ordinary stable preferences into
/// later private sessions. Events, imported memories and sensitive content
/// remain session-bound regardless of this switch.
struct StablePreferenceAuthorizationView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    @State private var roles: [RoleItem] = []
    @State private var enabledByRole: [String: Bool] = [:]
    @State private var loading = true
    @State private var errorText: String?

    var body: some View {
        ZStack {
            AmbientBackground(parallax: 0, showsStandee: false)
            VStack(spacing: 0) {
                KnockHeader(title: "跨会话偏好授权", showsBack: true, onBack: { dismiss() })
                ScrollView {
                    VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                        explanation
                        if loading {
                            KnockLoadingPanel("读取角色授权…")
                        } else if roles.isEmpty {
                            KnockPanel {
                                KnockText("还没有可授权的角色。", role: .body, color: KnockTokens.textSecondary)
                            }
                        } else {
                            ForEach(roles) { role in
                                roleRow(role)
                            }
                        }
                        if let errorText {
                            KnockText(errorText, role: .caption, color: KnockTokens.dangerBright, lineSpacing: 2)
                        }
                    }
                    .padding(.horizontal, KnockTokens.screenPadding)
                    .padding(.vertical, KnockTokens.spacingM)
                }
            }
        }
        .knockHiddenNavigationBar()
        .task { await load() }
    }

    private var explanation: some View {
        KnockPanel {
            VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                KnockText("只延续普通稳定偏好", role: .rowTitle, lineLimit: 1)
                KnockText(
                    "开启后，这位角色可以在后续私聊中自然沿用已确认的普通偏好。共同经历、事件、导入记忆包、敏感内容和其他角色的记忆不会跨会话带入。撤销后立即停止使用；重新开启会生成新的授权版本。",
                    role: .caption,
                    color: KnockTokens.textSecondary,
                    lineSpacing: 3
                )
            }
        }
    }

    private func roleRow(_ role: RoleItem) -> some View {
        KnockPanel {
            HStack(spacing: KnockTokens.spacingS) {
                RoleAvatar(avatarId: role.avatarId, name: role.name, size: 38)
                VStack(alignment: .leading, spacing: 2) {
                    KnockText(role.name, role: .rowTitle, lineLimit: 1)
                    KnockText(
                        enabledByRole[role.id] == true ? "普通稳定偏好可跨私聊沿用" : "仅使用当前私聊记忆",
                        role: .caption,
                        color: KnockTokens.textSecondary,
                        lineLimit: 1
                    )
                }
                Spacer(minLength: 0)
                Toggle("", isOn: Binding(
                    get: { enabledByRole[role.id] == true },
                    set: { value in
                        enabledByRole[role.id] = value
                        let version = environment.bridge.setStablePreferenceAuthorization(operatorId: role.id, enabled: value)
                        SelfTestLog.add("memory stable preference grant role=\(role.id) enabled=\(value) version=\(version)")
                    }
                ))
                .labelsHidden()
                .tint(KnockTokens.electric)
                .accessibilityLabel("\(role.name)跨会话偏好授权")
            }
        }
    }

    private func load() async {
        loading = true
        defer { loading = false }
        guard case .success(let loaded) = await environment.bridge.loadRoles() else {
            errorText = "角色列表读取失败，请稍后重试。"
            return
        }
        roles = loaded.sorted { $0.name.localizedCompare($1.name) == .orderedAscending }
        enabledByRole = Dictionary(uniqueKeysWithValues: roles.map { role in
            (role.id, environment.bridge.stablePreferenceAuthorizationVersion(operatorId: role.id) > 0)
        })
    }
}
