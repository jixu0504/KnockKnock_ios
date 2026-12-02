//
//  PlatformNotifier.swift
//  本地通知的统一门面（计划书 v1.1 §7.2 / §8；参考文档 §4.7）。
//
//  两端底层都是 `UNUserNotificationCenter`，差异只有三处：
//  - 前台展示选项：iOS 可 `.list`（通知中心列表），macOS 只有 `.banner`；
//  - 授权选项：iOS 多要 `.badge`（App 图标角标），macOS 没有角标；
//  - 「去系统设置」的 URL 不同 —— 该串由 Kotlin 侧 `platformSettingsURL` 提供，本文件不管。
//
//  口径与既有桥一致：方法返回 `String?`，`nil` = 成功，非 nil = 可直接展示的中文原因。
//  **不新建通知调度**：A7 / 提醒的调度仍在 Kotlin（`IosNotificationScheduler`），
//  这里只做 Swift 侧「申请权限 / 查询状态 / 投递一条」的薄门面，供 P7 的平台差异收尾使用。
//

import Foundation
import UserNotifications

enum PlatformNotifier {
    /// 当前授权状态（未决定 / 已拒绝 / 已授权 / provisional / ephemeral）。
    static func authorizationStatus() async -> UNAuthorizationStatus {
        await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    /// 申请授权；返回 `nil` = 已授权，非 nil = 可直接展示的中文原因。
    @discardableResult
    static func requestAuthorization() async -> String? {
        #if os(iOS)
        let options: UNAuthorizationOptions = [.alert, .sound, .badge]
        #elseif os(macOS)
        let options: UNAuthorizationOptions = [.alert, .sound]
        #endif
        do {
            let granted = try await UNUserNotificationCenter.current().requestAuthorization(options: options)
            return granted ? nil : "通知权限未开启，请在 系统设置 → 通知 中允许「敲敲」"
        } catch {
            return "通知授权失败：\(error.localizedDescription)"
        }
    }

    /// 投递一条本地通知（`delay = nil` 立即送达）；返回 `nil` = 已交给系统。
    @discardableResult
    static func deliver(
        identifier: String = UUID().uuidString,
        title: String,
        body: String,
        userInfo: [String: String] = [:],
        delay: TimeInterval? = nil
    ) async -> String? {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        if !userInfo.isEmpty { content.userInfo = userInfo }

        let request = UNNotificationRequest(
            identifier: identifier,
            content: content,
            trigger: delay.map { UNTimeIntervalNotificationTrigger(timeInterval: max($0, 1), repeats: false) }
        )
        do {
            try await UNUserNotificationCenter.current().add(request)
            return nil
        } catch {
            return "通知投递失败：\(error.localizedDescription)"
        }
    }

    /// 前台展示选项（App 在前台时是否弹横幅）；两端差异集中在这里。
    static var foregroundPresentation: UNNotificationPresentationOptions {
        #if os(iOS)
        return [.banner, .list, .sound]
        #elseif os(macOS)
        return [.banner, .sound]
        #endif
    }
}