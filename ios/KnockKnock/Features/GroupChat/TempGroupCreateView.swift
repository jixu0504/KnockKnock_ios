// 旧备份里的临时群记录仅保留存储，不允许进入私聊或普通群聊。
enum SessionVisibility {
    static func canOpen(_ id: String) -> Bool {
        !id.hasPrefix("tmpgroup_")
    }
}
