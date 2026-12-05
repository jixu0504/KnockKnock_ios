import Foundation

// MARK: - 设备信息

/// 从 `devicectl list devices --json-output` 解析出的一台设备。
struct DeviceInfo: Identifiable, Hashable {
    /// devicectl 的 `identifier`（UUID），用于 UI 选择与记忆
    let id: String
    /// 硬件 UDID（如 00008150-...），用于 --device
    let udid: String
    let name: String
    let model: String
    let osVersion: String
    let transport: String
    let pairingState: String
    let tunnelState: String
    /// 是否可下发命令（启发式判断，最终以命令返回为准）
    let available: Bool

    /// 传给 devicectl --device 的值：优先用 UDID，回退 UUID。
    var deviceArgument: String { udid.isEmpty ? id : udid }

    var statusText: String {
        if available { return "可连接" }
        return "当前不可用"
    }

    var displayNameDetail: String {
        var parts: [String] = []
        if !model.isEmpty { parts.append(model) }
        if !osVersion.isEmpty { parts.append("iOS \(osVersion)") }
        if !pairingState.isEmpty { parts.append(pairingState) }
        return parts.joined(separator: " · ")
    }

    static func parseList(_ data: Data) throws -> [DeviceInfo] {
        let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        let result = root["result"] as? [String: Any]
        let rawDevices = (result?["devices"] as? [[String: Any]]) ?? []
        return rawDevices.compactMap { parseOne($0) }
    }

    private static func parseOne(_ d: [String: Any]) -> DeviceInfo? {
        let identifier = (d["identifier"] as? String) ?? ""
        guard !identifier.isEmpty else { return nil }

        let props = d["properties"] as? [String: Any]
        let hw = (d["hardwareProperties"] as? [String: Any])
            ?? (props?["hardware"] as? [String: Any]) ?? [:]
        let dp = d["deviceProperties"] as? [String: Any] ?? [:]
        let cp = (d["connectionProperties"] as? [String: Any])
            ?? (props?["connection"] as? [String: Any]) ?? [:]
        let st = props?["state"] as? [String: Any] ?? [:]
        let sw = props?["software"] as? [String: Any] ?? [:]

        let udid = (hw["udid"] as? String) ?? ""
        let name = (dp["name"] as? String)
            ?? (st["name"] as? String)
            ?? (hw["marketingName"] as? String)
            ?? identifier
        let model = (hw["marketingName"] as? String)
            ?? (hw["productType"] as? String)
            ?? ""
        let osVersion = (dp["osVersionNumber"] as? String)
            ?? ((sw["osVersionNumber"] as? [String: Any])?["stringValue"] as? String)
            ?? ""
        let transport = (cp["transportType"] as? String) ?? ""
        let pairing = (cp["pairingState"] as? String) ?? ""
        let tunnel = (cp["tunnelState"] as? String)
            ?? (cp["state"] as? String)
            ?? ""
        let boot = dp["bootState"] as? String

        // 观测样本：iPhone=true 显示 available(paired)，其 tunnelState=disconnected 且有 bootState；
        // iPad 不可用 tunnelState=unavailable 且无 bootState。据此启发式判断。
        let available = (tunnel != "unavailable" && !tunnel.isEmpty) || (boot != nil)

        return DeviceInfo(
            id: identifier,
            udid: udid,
            name: name,
            model: model,
            osVersion: osVersion,
            transport: transport,
            pairingState: pairing,
            tunnelState: tunnel,
            available: available
        )
    }
}

// MARK: - 角色人设记录

/// 与契约 §2.1 operators.json 对齐的可编辑角色字段。
struct OperatorRecord: Identifiable, Equatable {
    var id: String
    var name: String
    var title: String = ""
    var description: String = ""
    var privatePrompt: String = ""
    var groupPrompt: String = ""
    var userRelation: String = ""
    var gender: String = ""
    var activity: String = ""
    var location: String = ""
    var emotion: String = ""

    static func from(json: [String: Any]) -> OperatorRecord? {
        let id = (json["id"] as? String) ?? ""
        guard !id.isEmpty else { return nil }
        func str(_ key: String) -> String {
            if let v = json[key] as? String { return v }
            if let n = json[key] as? NSNumber { return n.stringValue }
            return ""
        }
        let desc = (json["description"] as? String)
            ?? (json["intro"] as? String)
            ?? ""
        return OperatorRecord(
            id: id,
            name: str("name"),
            title: str("title"),
            description: desc,
            privatePrompt: str("privatePrompt"),
            groupPrompt: str("groupPrompt"),
            userRelation: str("userRelation"),
            gender: str("gender"),
            activity: str("activity"),
            location: str("location"),
            emotion: str("emotion")
        )
    }

    /// 推送给 iOS 时使用的字段集合（不含 intimacy/memoryInjection，避免覆盖用户数据）。
    var jsonObject: [String: Any] {
        [
            "id": id,
            "name": name,
            "title": title,
            "description": description,
            "privatePrompt": privatePrompt,
            "groupPrompt": groupPrompt,
            "userRelation": userRelation,
            "gender": gender,
            "activity": activity,
            "location": location,
            "emotion": emotion
        ]
    }

    /// 解析 operators_export.json：支持 `{ "operators": [...] }` 或裸数组 `[...]`。
    static func parseExport(_ data: Data) throws -> [OperatorRecord] {
        let obj = try JSONSerialization.jsonObject(with: data)
        var arr: [[String: Any]] = []
        if let root = obj as? [String: Any], let ops = root["operators"] as? [[String: Any]] {
            arr = ops
        } else if let direct = obj as? [[String: Any]] {
            arr = direct
        }
        return arr.compactMap { OperatorRecord.from(json: $0) }
    }
}

// MARK: - dev_apply_result.json

/// 契约 §3 的结果文件（iOS 侧还会附带 warnings / plfSamples 细项，一并展示）。
struct DevApplyResult {
    let ok: Bool?
    let appliedAt: Int64?
    let operatorsUpdated: Int?
    let operatorsSkipped: [String]
    let plfInserted: Int?
    let plfBundles: Int?
    let plfSkippedDuplicate: Int?
    let plfRejected: Int?
    let negativesAdded: Int?
    let negativesSkipped: [String]
    let errors: [String]
    let warnings: [String]
    let raw: String

    private static func int(_ v: Any?) -> Int? {
        if let n = v as? NSNumber { return n.intValue }
        if let i = v as? Int { return i }
        return nil
    }

    static func parse(_ data: Data) throws -> DevApplyResult {
        let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] ?? [:]
        let ops = obj["operators"] as? [String: Any]
        let plf = obj["plfSamples"] as? [String: Any]
        let neg = obj["negatives"] as? [String: Any]

        var appliedAt: Int64? = nil
        if let n = obj["appliedAt"] as? NSNumber { appliedAt = n.int64Value }
        else if let n = obj["appliedAt"] as? Int64 { appliedAt = n }

        let raw = String(decoding: data, as: UTF8.self)
        return DevApplyResult(
            ok: obj["ok"] as? Bool,
            appliedAt: appliedAt,
            operatorsUpdated: int(ops?["updated"]),
            operatorsSkipped: (ops?["skipped"] as? [String]) ?? [],
            plfInserted: int(plf?["inserted"]),
            plfBundles: int(plf?["bundles"]),
            plfSkippedDuplicate: int(plf?["skippedDuplicate"]),
            plfRejected: int(plf?["rejected"]),
            negativesAdded: int(neg?["added"]),
            negativesSkipped: (neg?["skipped"] as? [String]) ?? [],
            errors: (obj["errors"] as? [String]) ?? [],
            warnings: (obj["warnings"] as? [String]) ?? [],
            raw: raw
        )
    }

    var summaryLines: [String] {
        var lines: [String] = []
        if let ok { lines.append(ok ? "应用成功 ✅" : "应用失败 ❌") }
        if let operatorsUpdated { lines.append("角色更新：\(operatorsUpdated)") }
        if !operatorsSkipped.isEmpty { lines.append("跳过角色（未知 id）：\(operatorsSkipped.joined(separator: ", "))") }
        if let plfInserted { lines.append("指纹样本插入：\(plfInserted)") }
        if let plfBundles { lines.append("指纹 bundles：\(plfBundles)") }
        if let plfSkippedDuplicate, plfSkippedDuplicate > 0 { lines.append("指纹重复跳过：\(plfSkippedDuplicate)") }
        if let plfRejected, plfRejected > 0 { lines.append("指纹被拒：\(plfRejected)") }
        if let negativesAdded { lines.append("负面偏好新增：\(negativesAdded)") }
        if !negativesSkipped.isEmpty { lines.append("负面偏好跳过（未知 id）：\(negativesSkipped.joined(separator: ", "))") }
        if !warnings.isEmpty { lines.append("警告：\n" + warnings.joined(separator: "\n")) }
        if !errors.isEmpty { lines.append("错误：\n" + errors.joined(separator: "\n")) }
        return lines
    }

    var isOK: Bool { ok ?? false }
}
