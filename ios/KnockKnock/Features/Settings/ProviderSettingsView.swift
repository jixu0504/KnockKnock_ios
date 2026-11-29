//
//  ProviderSettingsView.swift
//  T37「模型供应商」设置页（11 家供应商 + 自定义端点 + API Key（Keychain）+ 连接测试），
//  P4 敲敲视觉改造：胶囊行供应商列表 / 描边等宽表单 / 自绘滑杆 / 连接测试状态（成功黄描边、失败红描边）。
//
//  数据全部走 Shared.ProviderBridge（真实 SettingsRepository + Keychain），业务逻辑零改动：
//  - 保存后写入 provider / model_name / custom_url / ai_temperature，Key 只进 Keychain；
//  - 聊天客户端每次发送前重新解析配置 → 本页保存后**下一次发送立即生效**，无需重启；
//  - 未配置时聊天回退演示模式，本页与聊天页都会显示状态提示。
//
//  验证钩子：`--provider-selftest`（见 ProviderAutomation.swift）；截图钩子：`--settings-vision`、
//  `--settings-photo-gen`（0.4.0：自动切到「生图模型」选项卡，决策 D1）；
//  `--settings-photo-gen-seed`（仅截图：写入演示 i2i 配置，证明保存→回读→configured=true）。
//

import SwiftUI

/// 模型供应商页三档选项卡（决策 D1：生图模型与聊天/识图并列，不做独立设置页）。
private enum ProviderModelTab: String, CaseIterable, Hashable {
    case chat
    case vision
    case image

    var title: String {
        switch self {
        case .chat: return "聊天模型"
        case .vision: return "识图模型"
        case .image: return "生图模型"
        }
    }

    var systemImage: String {
        switch self {
        case .chat: return "bubble.left.and.bubble.right"
        case .vision: return "eye"
        case .image: return "photo"
        }
    }
}

/// 生图模型供应商预设（与 shared SettingsBridge 的默认端点/模型保持一致）。
private struct ImageGenProviderPreset {
    let id: String
    let name: String
    let endpoint: String
    let model: String
}

struct ProviderSettingsView: View {
    @EnvironmentObject private var environment: AppEnvironment
    @Environment(\.dismiss) private var dismiss

    @State private var providers: [ProviderItem] = []
    @State private var status: ProviderStatusItem?
    @State private var selection: ProviderSelectionItem?

    // 编辑态
    @State private var editingId: String = ""
    @State private var editingName: String = ""
    @State private var model: String = ""
    @State private var customUrl: String = ""
    @State private var apiKey: String = ""
    @State private var temperature: Double = 0.95
    @State private var requiresCustomUrl = false
    @State private var modelSuggestions: [String] = []
    @State private var keyConfigured = false
    @State private var keyPreview = ""

    // 反馈
    @State private var saveMessage = ""
    @State private var saveOK = false
    @State private var testing = false
    @State private var testResult: ProviderTestResultItem?
    @State private var testHandle: ProviderTestHandle?

    // T46 识图模型（图片聊天）
    @State private var visionStatus: VisionStatusItem?
    @State private var visionProvider: String = "ali"
    @State private var visionEndpoint: String = ""
    @State private var visionModel: String = ""
    @State private var visionApiKey: String = ""
    @State private var visionSaveMessage = ""
    @State private var visionSaveOK = false

    // 0.4.0 生图模型（provider 页第三档选项卡；决策 D1）
    @State private var modelTab: ProviderModelTab = .chat
    @State private var imageGenStatus: ImageGenStatusItem?
    @State private var imageGenProvider: String = "qwen_image_3_0"
    /// 角色照片总开关（settings 键 `photo_gen_enabled`；默认关闭，需用户显式开启）。
    @State private var photoEnabled = false
    @State private var imageGenEndpoint: String = ""
    @State private var imageGenModel: String = ""
    @State private var imageGenSize: String = "768x1024"
    @State private var imageGenApiKey: String = ""
    @State private var imageGenSaveMessage = ""
    @State private var imageGenSaveOK = false
    @State private var imageGenTestNote = ""

    @State private var scrollOffset: CGFloat = 0

    var body: some View {
        ZStack {
            AmbientBackground(parallax: scrollOffset, showsStandee: false)

            VStack(spacing: 0) {
                KnockHeader(title: "模型供应商", showsBack: true, onBack: { dismiss() })

                ScrollViewReader { proxy in
                    ScrollView {
                        VStack(spacing: KnockTokens.spacingXL) {
                            modelTabBar
                                .id("provider-model-tabs")

                            switch modelTab {
                            case .chat:
                                statusGroup
                                providerListGroup
                                if !editingId.isEmpty {
                                    editorGroup
                                }
                            case .vision:
                                visionGroup
                                    .id("vision-card")
                            case .image:
                                imageGenGroup
                                    .id("image-card")
                            }

                            helpGroup
                        }
                        .padding(.horizontal, KnockTokens.screenPadding)
                        .padding(.top, KnockTokens.spacingM)
                        .padding(.bottom, KnockTokens.spacingXXL)
                    }
                    .scrollIndicators(.hidden)
                    .settingsKnockScrollEdgeHidden()
                    .onScrollGeometryChange(for: CGFloat.self) { geometry in
                        geometry.contentOffset.y
                    } action: { _, newValue in
                        scrollOffset = newValue
                    }
                    .task {
                        // 截图证据钩子（仅启动参数，对用户路径零影响）：
                        //  - `--settings-vision`：自动滚到「识图模型」分组；
                        //  - `--settings-photo-gen`：切到「生图模型」选项卡并滚到该分组。
                        let arguments = ProcessInfo.processInfo.arguments
                        if arguments.contains("--settings-vision") {
                            try? await Task.sleep(nanoseconds: 900_000_000)
                            withAnimation(.none) { proxy.scrollTo("vision-card", anchor: .top) }
                        } else if arguments.contains("--settings-photo-gen") {
                            modelTab = .image
                            if arguments.contains("--settings-photo-gen-seed") {
                                // 仅截图取证：写入一份演示生图配置（模拟器本地 Keychain/settings），
                                // 让截图能同时证明「保存 → 回读 → configured=true + Key 预览」链路。
                                _ = environment.bridge.saveImageGenConfiguration(
                                    provider: "ali_wanx_i2i",
                                    endpoint: "https://dashscope.aliyuncs.com/api/v1/services/aigc/image2image/image-synthesis",
                                    model: "wan2.5-i2i-preview",
                                    size: "768x1024",
                                    apiKey: "sk-photogen-demo-1234"
                                )
                                reloadImageGen()
                                SelfTestLog.add("provider imagegen seed=--settings-photo-gen-seed")
                            }
                            // 停在顶部：截图同时能看到「聊天模型 / 识图模型 / 生图模型」三档选项卡。
                            try? await Task.sleep(nanoseconds: 600_000_000)
                            if arguments.contains("--settings-photo-gen-bottom") {
                                // 截图取证：滚到配置区底部，让成本提示与保存按钮同屏。
                                withAnimation(.none) { proxy.scrollTo("imagegen-cost-note", anchor: .bottom) }
                            } else {
                                withAnimation(.none) { proxy.scrollTo("provider-model-tabs", anchor: .top) }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("模型供应商")
        .settingsKnockNavigationChrome()
        .task {
            reload()
            reloadVision()
            reloadImageGen()
        }
    }

    // MARK: - 选项卡（决策 D1：聊天模型 / 识图模型 / 生图模型）

    /// 顶部三档选项卡：选中哪档只显示对应分组（聊天 = 状态 + 供应商列表 + 编辑；
    /// 识图 = visionGroup；生图 = imageGenGroup），不做独立设置页。
    private var modelTabBar: some View {
        KnockSegmentedBar(
            items: ProviderModelTab.allCases.map {
                KnockSegmentItem(value: $0, title: $0.title, systemImage: $0.systemImage)
            },
            selection: $modelTab,
            height: KnockTokens.segmentedHeight
        )
        .accessibilityLabel("模型供应商分类")
        .accessibilityHint("切换聊天模型 / 识图模型 / 生图模型配置")
    }

    // MARK: - 状态

    private var statusGroup: some View {
        SettingsKnockGroup("当前状态", systemImage: "bolt.horizontal.circle") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    HStack(spacing: KnockTokens.spacingM) {
                        KnockRowGlyph(
                            systemImage: status?.isDemo == false ? "bolt.horizontal.circle.fill" : "play.circle.fill",
                            tint: status?.isDemo == false ? KnockTokens.electric : KnockTokens.textSecondary,
                            size: 36
                        )
                        VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                            KnockText(
                                status?.isDemo == false ? "真实模型已启用" : "当前为演示模式",
                                role: .rowTitle,
                                lineLimit: 1
                            )
                            KnockText(
                                status?.providerName ?? "读取中…",
                                role: .caption,
                                color: KnockTokens.textSecondary,
                                lineLimit: 1
                            )
                        }
                        Spacer(minLength: KnockTokens.spacingS)
                        KnockBadge(
                            text: status?.isDemo == false ? "真实" : "演示",
                            variant: status?.isDemo == false ? .accent : .neutral
                        )
                    }

                    if let status {
                        KnockText(
                            status.summary,
                            role: .caption,
                            color: KnockTokens.textSecondary,
                            lineSpacing: 2
                        )
                        SettingsKnockInfoLine("模型", status.model, monospaced: true)
                        SettingsKnockInfoLine("端点", status.endpoint, monospaced: true)
                        if status.isDemo {
                            SettingsKnockStatusBanner(
                                kind: .info,
                                title: "未配置时聊天使用本地演示回复",
                                detail: "填写任一供应商的 API Key 并保存后，下一句话即走真实模型。"
                            )
                        }
                    } else {
                        HStack(spacing: KnockTokens.spacingS) {
                            ProgressView().controlSize(.small)
                            KnockText("读取供应商状态…", role: .caption, color: KnockTokens.textSecondary)
                        }
                    }
                }
            }
        }
    }

    // MARK: - 供应商列表（胶囊行）

    private var providerListGroup: some View {
        SettingsKnockGroup("供应商（11 家）", systemImage: "server.rack") {
            VStack(spacing: KnockTokens.spacingS) {
                ForEach(providers) { provider in
                    Button {
                        beginEditing(provider)
                    } label: {
                        KnockListRow(
                            title: provider.name,
                            subtitle: provider.requiresCustomUrl
                                ? "自定义端点（OpenAI 兼容）"
                                : provider.endpointHint
                        ) {
                            KnockRowGlyph(
                                systemImage: provider.selected ? "largecircle.fill.circle" : "circle",
                                tint: provider.selected ? KnockTokens.electric : KnockTokens.textSecondary
                            )
                        } trailing: {
                            HStack(spacing: KnockTokens.spacingS) {
                                if provider.selected {
                                    KnockBadge(text: "当前", variant: .accent)
                                } else if provider.configured {
                                    KnockBadge(text: "已配置", variant: .neutral)
                                }
                                KnockChevron()
                            }
                        }
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    // MARK: - 配置编辑

    private var editorGroup: some View {
        SettingsKnockGroup("配置 · \(editingName)", systemImage: "slider.horizontal.3") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    HStack(spacing: KnockTokens.spacingS) {
                        if keyConfigured {
                            KnockBadge(text: "Key \(keyPreview)", variant: .neutral)
                        } else {
                            KnockBadge(text: "未配置 Key", variant: .danger)
                        }
                        Spacer(minLength: 0)
                    }

                    SettingsKnockField(
                        "模型",
                        text: $model,
                        placeholder: "模型名，如 deepseek-v4-flash",
                        footnote: nil
                    )

                    if !modelSuggestions.isEmpty {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: KnockTokens.spacingS) {
                                ForEach(modelSuggestions, id: \.self) { suggestion in
                                    KnockChip(
                                        title: suggestion,
                                        isSelected: model == suggestion,
                                        action: { model = suggestion }
                                    )
                                }
                            }
                            .padding(.vertical, 1)
                        }
                    }

                    if requiresCustomUrl {
                        SettingsKnockField(
                            "API 地址（OpenAI 兼容）",
                            text: $customUrl,
                            placeholder: "https://your-host/v1",
                            footnote: "填到 /v1 即可，客户端会自动补 /chat/completions；也可直接填完整 endpoint。",
                            keyboardType: .URL
                        )
                    }

                    SettingsKnockField(
                        "API Key",
                        text: $apiKey,
                        placeholder: keyConfigured ? "已保存 \(keyPreview)，留空则保持不变" : "粘贴 API Key（保存到系统 Keychain）",
                        isSecure: true,
                        footnote: "Key 只写入 Keychain，不落 NSUserDefaults、不进备份包。"
                    )

                    SettingsKnockSliderRow(
                        title: "温度",
                        valueText: String(format: "%.2f", temperature),
                        value: $temperature,
                        range: 0...2,
                        step: 0.05,
                        hint: nil
                    )

                    HStack(spacing: KnockTokens.spacingM) {
                        Button {
                            save()
                        } label: {
                            HStack(spacing: KnockTokens.spacingS) {
                                Image(systemName: "checkmark.circle.fill")
                                    .font(.system(size: 14, weight: .heavy))
                                KnockText("保存", role: .rowTitle, color: KnockTokens.onElectric, lineLimit: 1)
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(KnockPrimaryButtonStyle())

                        Button {
                            runTest()
                        } label: {
                            HStack(spacing: 6) {
                                if testing {
                                    ProgressView().controlSize(.small)
                                } else {
                                    Image(systemName: "network")
                                        .font(.system(size: 13, weight: .heavy))
                                }
                                KnockText(testing ? "测试中…" : "连接测试", role: .rowTitle, lineLimit: 1)
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(KnockSecondaryButtonStyle())
                        .disabled(testing || model.trimmingCharacters(in: .whitespaces).isEmpty)
                    }

                    if testing {
                        SettingsKnockProgressBar()
                    }

                    if keyConfigured {
                        Button(role: .destructive) {
                            let ok = environment.bridge.clearProviderApiKey(providerId: editingId)
                            saveMessage = ok ? "已清除 Key" : "清除 Key 失败"
                            saveOK = ok
                            reload()
                        } label: {
                            HStack(spacing: KnockTokens.spacingS) {
                                Image(systemName: "trash")
                                    .font(.system(size: 12, weight: .heavy))
                                KnockText("清除已保存的 API Key", role: .captionStrong, color: KnockTokens.dangerBright, lineLimit: 1)
                                Spacer(minLength: 0)
                            }
                        }
                        .buttonStyle(.plain)
                    }

                    if !saveMessage.isEmpty {
                        SettingsKnockStatusBanner(
                            kind: saveOK ? .success : .failure,
                            title: saveMessage
                        )
                    }

                    if let testResult {
                        testResultCard(testResult)
                    }
                }
            }
        }
    }

    /// 连接测试结果：成功 = 黄描边、失败 = 红描边（计划书配色纪律）。
    private func testResultCard(_ result: ProviderTestResultItem) -> some View {
        var detail: [String] = []
        if result.latencyMs > 0 {
            detail.append("首 token \(result.latencyMs)ms")
        }
        if !result.replyPreview.isEmpty {
            detail.append("回复预览：\(result.replyPreview)")
        }
        if !result.message.isEmpty && result.message != "连接成功" {
            detail.append(result.message)
        }
        detail.append("\(result.providerName) · \(result.model)")
        return SettingsKnockStatusBanner(
            kind: result.ok ? .success : .failure,
            title: result.ok ? "连接成功" : "连接失败",
            detail: detail.joined(separator: "\n")
        )
    }

    // MARK: - 识图模型（T46：图片聊天真实识图）

    private var visionGroup: some View {
        SettingsKnockGroup("识图模型（图片聊天）", systemImage: "eye.circle") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    HStack(spacing: KnockTokens.spacingM) {
                        KnockRowGlyph(
                            systemImage: visionStatus?.engineConfigured == true ? "eye.circle.fill" : "eye.slash.circle",
                            tint: visionStatus?.engineConfigured == true ? KnockTokens.electric : KnockTokens.textSecondary,
                            size: 36
                        )
                        VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                            KnockText(
                                visionStatus?.engineConfigured == true ? "识图已就绪" : "识图未配置",
                                role: .rowTitle,
                                lineLimit: 1
                            )
                            if let visionStatus {
                                KnockText(visionStatus.summary, role: .caption, color: KnockTokens.textSecondary, lineSpacing: 2)
                            }
                        }
                        Spacer(minLength: KnockTokens.spacingS)
                        if let visionStatus {
                            KnockBadge(
                                text: visionStatus.mode == "independent" ? "独立配置" : "自动",
                                variant: visionStatus.engineConfigured ? .accent : .neutral
                            )
                        }
                    }

                    if let visionStatus {
                        HStack(spacing: KnockTokens.spacingS) {
                            Text("configured=\(visionStatus.configured ? "true" : "false")")
                            Text("engine=\(visionStatus.engineConfigured ? "true" : "false")")
                            Text("key=\(visionStatus.keyConfigured ? "已保存" : "无")")
                            Text("backend=\(visionStatus.keyStoreBackend)")
                        }
                        .font(.system(size: 10, design: .monospaced))
                        .foregroundStyle(KnockTokens.textTertiary)
                        .lineLimit(1)
                        .minimumScaleFactor(0.7)
                    }

                    KnockDivider()

                    VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                        KnockText("供应商", role: .captionStrong, color: KnockTokens.textSecondary, lineLimit: 1)
                        KnockDropdown(
                            items: providers.map { KnockSegmentItem(value: $0.id, title: $0.name, systemImage: nil) },
                            selection: $visionProvider
                        )
                        .onChange(of: visionProvider) { _, newValue in
                            guard let provider = providers.first(where: { $0.id == newValue }) else { return }
                            guard !provider.requiresCustomUrl else {
                                // 自定义端点：保留用户已填的端点/模型；「自填」只是聊天供应商的候选占位，不能当识图模型名。
                                if visionEndpoint.isEmpty {
                                    visionEndpoint = "https://your-host/v1/chat/completions"
                                }
                                return
                            }
                            visionEndpoint = provider.endpointHint
                            if visionModel.isEmpty {
                                visionModel = provider.defaultModel
                            }
                        }
                    }

                    SettingsKnockField(
                        "识图端点",
                        text: $visionEndpoint,
                        placeholder: "https://host/v1/chat/completions",
                        footnote: "OpenAI 兼容 chat/completions 端点；阿里云原生 dashscope 多模态端点亦可（不含 /compatible-mode/ 时走 Qwen-VL 协议）。",
                        keyboardType: .URL
                    )

                    SettingsKnockField(
                        "识图模型名",
                        text: $visionModel,
                        placeholder: "qwen3-vl-plus / gpt-4o-mini …"
                    )

                    SettingsKnockField(
                        "识图 API Key",
                        text: $visionApiKey,
                        placeholder: visionStatus?.keyConfigured == true
                            ? "已保存（留空保持不变，空串复用聊天 Key）"
                            : "粘贴识图 API Key（保存到 Keychain）",
                        isSecure: true,
                        footnote: "Key 只写 Keychain（模拟器未签名时回退沙盒私密文件，同供应商 Key 策略）；保存后图片聊天立即使用真实识图。"
                    )

                    HStack(spacing: KnockTokens.spacingM) {
                        Button(action: saveVision) {
                            HStack(spacing: KnockTokens.spacingS) {
                                Image(systemName: "checkmark.circle.fill")
                                    .font(.system(size: 14, weight: .heavy))
                                KnockText("保存识图配置", role: .rowTitle, color: KnockTokens.onElectric, lineLimit: 1)
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(KnockPrimaryButtonStyle())
                        .disabled(visionEndpoint.trimmingCharacters(in: .whitespaces).isEmpty || visionModel.trimmingCharacters(in: .whitespaces).isEmpty)

                        Button {
                            clearVision()
                        } label: {
                            HStack(spacing: KnockTokens.spacingS) {
                                Image(systemName: "trash")
                                    .font(.system(size: 13, weight: .heavy))
                                KnockText("清空（回到自动）", role: .rowTitle, lineLimit: 2)
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(KnockSecondaryButtonStyle())
                    }

                    if !visionSaveMessage.isEmpty {
                        SettingsKnockStatusBanner(
                            kind: visionSaveOK ? .success : .failure,
                            title: visionSaveMessage
                        )
                    }
                }
            }
        }
    }

    private func reloadVision() {
        let status = environment.bridge.visionStatus()
        visionStatus = status
        visionProvider = status.provider
        visionEndpoint = status.endpoint
        visionModel = status.model
        visionApiKey = ""
        SelfTestLog.add(
            "provider vision reload mode=\(status.mode) provider=\(status.provider) endpoint=\(status.endpoint) " +
            "model=\(status.model) keyConfigured=\(status.keyConfigured) configured=\(status.configured) " +
            "engineConfigured=\(status.engineConfigured) backend=\(status.keyStoreBackend)"
        )
    }

    private func saveVision() {
        let result = environment.bridge.saveVisionConfiguration(
            provider: visionProvider,
            endpoint: visionEndpoint,
            model: visionModel,
            apiKey: visionApiKey
        )
        visionApiKey = ""
        let status = environment.bridge.visionStatus()
        visionSaveOK = result.isEmpty && status.configured
        if result.isEmpty {
            visionSaveMessage = status.configured
                ? "已保存：图片聊天将使用真实识图（configured=true）"
                : "已保存，但 effectiveVisionConfiguration.configured=false（请填写 Key 或选择与聊天相同的供应商）"
        } else {
            visionSaveMessage = result
        }
        SelfTestLog.add("provider vision save ok=\(visionSaveOK) result='\(result)' configured=\(status.configured) engineConfigured=\(status.engineConfigured)")
        reloadVision()
    }

    private func clearVision() {
        let cleared = environment.bridge.clearVisionConfiguration()
        visionSaveOK = cleared
        visionSaveMessage = cleared ? "已清空识图配置（vision_mode=auto）" : "清空失败（Keychain 删除失败）"
        SelfTestLog.add("provider vision clear ok=\(cleared)")
        reloadVision()
    }

    // MARK: - 生图模型（0.4.0 / 决策 D1）

    /// 生图供应商四选一（万相 / OpenAI 兼容 / 硅基流动 / 自定义），端点与模型随预设带出。
    private static let imageGenProviders: [ImageGenProviderPreset] = [
        // 默认项：通义千问图像（同步多模态，3D 实机渲染质感最佳、约 0.02 元/张）。
        ImageGenProviderPreset(
            id: "qwen_image_3_0",
            name: "通义千问图像（推荐）",
            endpoint: "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation",
            model: "qwen-image-3.0"
        ),
        // 兜底：万相图生图（双参考图，画风更偏动漫；约 0.2 元/张）。
        ImageGenProviderPreset(
            id: "ali_wanx_i2i",
            name: "万相图生图（兜底）",
            endpoint: "https://dashscope.aliyuncs.com/api/v1/services/aigc/image2image/image-synthesis",
            model: "wan2.5-i2i-preview"
        ),
        ImageGenProviderPreset(
            id: "ali_wanx",
            name: "万相文生图（兜底）",
            endpoint: "https://dashscope.aliyuncs.com/api/v1/services/aigc/text2image/image-synthesis",
            model: "wanx2.1-t2i-turbo"
        ),
        ImageGenProviderPreset(
            id: "openai",
            name: "OpenAI 兼容",
            endpoint: "https://api.openai.com/v1/images/generations",
            model: "gpt-image-1"
        ),
        ImageGenProviderPreset(
            id: "siliconflow",
            name: "硅基流动",
            endpoint: "https://api.siliconflow.cn/v1/images/generations",
            model: "Kwai-Kolors/Kolors"
        ),
        ImageGenProviderPreset(
            id: "custom",
            name: "自定义端点",
            endpoint: "",
            model: ""
        ),
    ]

    private static let imageGenSizes: [String] = ["768x1024", "1024x1024", "1024x768"]

    private var imageGenSizeItems: [KnockSegmentItem<String>] {
        var sizes = Self.imageGenSizes
        if !imageGenSize.isEmpty && !sizes.contains(imageGenSize) {
            sizes.append(imageGenSize)
        }
        return sizes.map { KnockSegmentItem(value: $0, title: $0, systemImage: nil) }
    }

    private var imageGenGroup: some View {
        SettingsKnockGroup("生图模型（角色照片）", systemImage: "photo.circle") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingM) {
                    HStack(spacing: KnockTokens.spacingM) {
                        KnockRowGlyph(
                            systemImage: imageGenStatus?.configured == true ? "photo.circle.fill" : "photo.circle",
                            tint: imageGenStatus?.configured == true ? KnockTokens.electric : KnockTokens.textSecondary,
                            size: 36
                        )
                        VStack(alignment: .leading, spacing: KnockTokens.spacingXXS) {
                            KnockText(
                                imageGenStatus?.configured == true ? "生图已就绪" : "生图未配置",
                                role: .rowTitle,
                                lineLimit: 1
                            )
                            if let imageGenStatus {
                                KnockText(imageGenStatus.summary, role: .caption, color: KnockTokens.textSecondary, lineSpacing: 2)
                            }
                        }
                        Spacer(minLength: KnockTokens.spacingS)
                        if let imageGenStatus {
                            KnockBadge(
                                text: imageGenStatus.configured ? "已配置" : "未配置",
                                variant: imageGenStatus.configured ? .accent : .neutral
                            )
                        }
                    }

                    KnockDivider()

                    // 总开关：关闭时完全不调用供应商（零请求零花费）。缺了这个开关会导致
                    // 「配好 Key 但角色只回文字」，是真机上最常见的静默失败点。
                    SettingsKnockToggleRow(
                        title: "启用角色照片",
                        detail: "开启后，在私聊线上模式对角色说「发张照片看看」会真的生成照片；关闭则不触发、不产生任何费用。",
                        isOn: Binding(
                            get: { photoEnabled },
                            set: { newValue in
                                photoEnabled = newValue
                                SelfTestLog.add("settings photo_gen_enabled=\(photoEnabled)")
                                savePhotoEnabled()
                            }
                        )
                    )

                    if let imageGenStatus {
                        HStack(spacing: KnockTokens.spacingS) {
                            Text("configured=\(imageGenStatus.configured ? "true" : "false")")
                            Text("key=\(imageGenStatus.keyConfigured ? (imageGenStatus.keyPreview.isEmpty ? "已保存" : imageGenStatus.keyPreview) : "无")")
                            Text("backend=\(imageGenStatus.keyStoreBackend)")
                        }
                        .font(.system(size: 10, design: .monospaced))
                        .foregroundStyle(KnockTokens.textTertiary)
                        .lineLimit(1)
                        .minimumScaleFactor(0.7)
                    }

                    KnockDivider()

                    VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                        KnockText("供应商", role: .captionStrong, color: KnockTokens.textSecondary, lineLimit: 1)
                        KnockDropdown(
                            items: Self.imageGenProviders.map {
                                KnockSegmentItem(value: $0.id, title: $0.name, systemImage: nil)
                            },
                            selection: $imageGenProvider
                        )
                        .onChange(of: imageGenProvider) { _, newValue in
                            // 程序化回填（reloadImageGen）时以已保存状态为准，不覆盖用户配置。
                            if let status = imageGenStatus, status.provider == newValue {
                                imageGenEndpoint = status.endpoint
                                imageGenModel = status.model
                                imageGenSize = status.size
                                return
                            }
                            guard let preset = Self.imageGenProviders.first(where: { $0.id == newValue }) else { return }
                            imageGenEndpoint = preset.endpoint
                            imageGenModel = preset.model
                            imageGenTestNote = ""
                        }
                        if imageGenProvider == "qwen_image_3_0" {
                            KnockText("3D 实机渲染质感，约 0.02 元/张（推荐）", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
                        } else if imageGenProvider == "ali_wanx" {
                            KnockText("风格与身份不锁定，建议仅作兜底", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
                        } else if imageGenProvider == "ali_wanx_i2i" {
                            KnockText("锁定角色身份与画风，约 0.2 元/张（兜底）", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
                        }
                    }

                    SettingsKnockField(
                        "生图端点",
                        text: $imageGenEndpoint,
                        placeholder: "https://host/v1/images/generations",
                        footnote: "OpenAI 兼容填 /images/generations；万相为 DashScope 异步任务端点；通义千问图像为同步多模态端点。",
                        keyboardType: .URL
                    )

                    SettingsKnockField(
                        "生图模型名",
                        text: $imageGenModel,
                        placeholder: "wanx2.1-t2i-turbo / gpt-image-1 / Kwai-Kolors/Kolors …"
                    )

                    VStack(alignment: .leading, spacing: KnockTokens.spacingXS) {
                        KnockText("尺寸", role: .captionStrong, color: KnockTokens.textSecondary, lineLimit: 1)
                        KnockSegmentedBar(
                            items: imageGenSizeItems,
                            selection: $imageGenSize,
                            height: KnockTokens.segmentedSmallHeight,
                            showsIcons: false
                        )
                        .accessibilityLabel("生图尺寸")
                        KnockText("默认竖图 768x1024，更像手机拍的照片。", role: .caption, color: KnockTokens.textTertiary, lineSpacing: 2)
                    }

                    SettingsKnockField(
                        "生图 API Key",
                        text: $imageGenApiKey,
                        placeholder: imageGenStatus?.keyConfigured == true
                            ? "已保存 \(imageGenStatus?.keyPreview ?? "")，留空则保持不变"
                            : "粘贴生图 API Key（保存到系统 Keychain）",
                        isSecure: true,
                        footnote: "Key 只写 Keychain（account=imagegen_api_key_<provider>），不与聊天/识图 Key 混用。"
                    )

                    HStack(spacing: KnockTokens.spacingM) {
                        Button(action: saveImageGen) {
                            HStack(spacing: KnockTokens.spacingS) {
                                Image(systemName: "checkmark.circle.fill")
                                    .font(.system(size: 14, weight: .heavy))
                                KnockText("保存生图配置", role: .rowTitle, color: KnockTokens.onElectric, lineLimit: 1)
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(KnockPrimaryButtonStyle())
                        .disabled(
                            imageGenEndpoint.trimmingCharacters(in: .whitespaces).isEmpty ||
                            imageGenModel.trimmingCharacters(in: .whitespaces).isEmpty
                        )

                        Button {
                            imageGenTestNote = "测试连接将在集成阶段接入；当前保存后由「角色照片」自检/聊天链路验证出图。"
                            SelfTestLog.add("provider imagegen test placeholder provider=\(imageGenProvider)")
                        } label: {
                            HStack(spacing: KnockTokens.spacingS) {
                                Image(systemName: "network")
                                    .font(.system(size: 13, weight: .heavy))
                                KnockText("测试连接", role: .rowTitle, lineLimit: 1)
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(KnockSecondaryButtonStyle())
                    }

                    if !imageGenTestNote.isEmpty {
                        SettingsKnockStatusBanner(kind: .info, title: imageGenTestNote)
                    }

                    if imageGenStatus?.keyConfigured == true {
                        Button(role: .destructive) {
                            clearImageGen()
                        } label: {
                            HStack(spacing: KnockTokens.spacingS) {
                                Image(systemName: "trash")
                                    .font(.system(size: 12, weight: .heavy))
                                KnockText("清空生图配置（含 Key）", role: .captionStrong, color: KnockTokens.dangerBright, lineLimit: 1)
                                Spacer(minLength: 0)
                            }
                        }
                        .buttonStyle(.plain)
                    }

                    if !imageGenSaveMessage.isEmpty {
                        SettingsKnockStatusBanner(
                            kind: imageGenSaveOK ? .success : .failure,
                            title: imageGenSaveMessage
                        )
                    }

                    // 成本提示（一句话，不做技术面板）：全局日闸在配额层生效，超限不再调用供应商。
                    KnockText(
                        "每张约 0.02 元（万相兜底约 0.2 元）；超出配额不会继续生成",
                        role: .caption,
                        color: KnockTokens.textTertiary,
                        lineSpacing: 2
                    )
                    .id("imagegen-cost-note")
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
    }

    /// 读/写照片总开关（`photo_gen_enabled`）。
    private func loadPhotoEnabled() {
        photoEnabled = environment.bridge.photoStatus(sessionId: "").enabled
    }

    private func savePhotoEnabled() {
        environment.bridge.setPhotoEnabled(photoEnabled)
    }

    private func reloadImageGen() {
        loadPhotoEnabled()
        let status = environment.bridge.imageGenStatus()
        imageGenStatus = status
        imageGenProvider = status.provider
        imageGenEndpoint = status.endpoint
        imageGenModel = status.model
        imageGenSize = status.size
        imageGenApiKey = ""
        SelfTestLog.add(
            "provider imagegen reload mode=\(status.mode) provider=\(status.provider) endpoint=\(status.endpoint) " +
            "model=\(status.model) size=\(status.size) keyConfigured=\(status.keyConfigured) " +
            "configured=\(status.configured) backend=\(status.keyStoreBackend)"
        )
    }

    private func saveImageGen() {
        let result = environment.bridge.saveImageGenConfiguration(
            provider: imageGenProvider,
            endpoint: imageGenEndpoint,
            model: imageGenModel,
            size: imageGenSize,
            apiKey: imageGenApiKey
        )
        imageGenApiKey = ""
        imageGenTestNote = ""
        let status = environment.bridge.imageGenStatus()
        imageGenSaveOK = result.isEmpty && status.configured
        if result.isEmpty {
            imageGenSaveMessage = status.configured
                ? "已保存：角色照片将使用 \(status.providerName) · \(status.model)（\(status.size)）"
                : "配置已保存，但还缺 API Key / 端点 / 模型（configured=false）"
        } else {
            imageGenSaveMessage = result
        }
        SelfTestLog.add(
            "provider imagegen save ok=\(imageGenSaveOK) result='\(result)' configured=\(status.configured) " +
            "keyConfigured=\(status.keyConfigured)"
        )
        reloadImageGen()
    }

    private func clearImageGen() {
        let cleared = environment.bridge.clearImageGenConfiguration()
        imageGenSaveOK = cleared
        imageGenSaveMessage = cleared ? "已清空生图配置（imagegen_mode=off）" : "清空失败（Keychain 删除失败）"
        SelfTestLog.add("provider imagegen clear ok=\(cleared)")
        reloadImageGen()
    }

    private var helpGroup: some View {
        SettingsKnockGroup("说明", systemImage: "questionmark.circle") {
            KnockPanel {
                VStack(alignment: .leading, spacing: KnockTokens.spacingS) {
                    SettingsKnockBullet("保存后无需重启：下一次发送消息即使用新配置。")
                    SettingsKnockBullet("连接测试会发一条最小请求（1 次补全），用于验证 Key / 端点 / 模型名。")
                    SettingsKnockBullet("未配置或无 Key 时聊天回退「演示模式」，聊天页顶部会显示提示。")
                    SettingsKnockBullet("Google / Anthropic 使用官方 OpenAI 兼容端点；其余 9 家为原生 OpenAI 兼容。")
                }
            }
        }
    }

    // MARK: - 行为（逻辑零改动）

    private func reload() {
        providers = environment.bridge.loadProviders()
        status = environment.bridge.providerStatus()
        selection = environment.bridge.providerSelection()
        if editingId.isEmpty, let current = providers.first(where: { $0.selected }) {
            beginEditing(current)
        } else if let editing = providers.first(where: { $0.id == editingId }) {
            // 保留编辑态，仅刷新 Key 状态与状态卡
            keyConfigured = editing.configured
            if let selection, selection.providerId == editingId {
                keyPreview = selection.keyPreview
            }
        }
        SelfTestLog.add(
            "provider page reload providers=\(providers.count) selected=\(providers.first(where: { $0.selected })?.id ?? "-") " +
            "mode=\(status?.mode ?? "-") summary=\(status?.summary ?? "-")"
        )
    }

    private func beginEditing(_ provider: ProviderItem) {
        editingId = provider.id
        editingName = provider.name
        requiresCustomUrl = provider.requiresCustomUrl
        modelSuggestions = provider.models
        let selection = environment.bridge.providerSelection()
        if selection.providerId == provider.id {
            model = selection.model
            customUrl = selection.customUrl
            temperature = selection.temperature
            keyConfigured = selection.keyConfigured
            keyPreview = selection.keyPreview
        } else {
            model = provider.defaultModel
            customUrl = provider.requiresCustomUrl ? provider.endpointHint : ""
            temperature = 0.95
            keyConfigured = provider.configured
            keyPreview = ""
        }
        apiKey = ""
        saveMessage = ""
        saveOK = false
        testResult = nil
        SelfTestLog.add("provider edit id=\(provider.id) name=\(provider.name) model=\(model) keyConfigured=\(keyConfigured)")
    }

    private func save() {
        let result = environment.bridge.saveProviderConfig(
            providerId: editingId,
            model: model,
            customUrl: customUrl,
            apiKey: apiKey,
            temperature: temperature
        )
        saveOK = result.isEmpty
        saveMessage = result.isEmpty ? "已保存：\(editingName) · \(model)（下一轮发送生效）" : result
        apiKey = ""
        SelfTestLog.add("provider save id=\(editingId) model=\(model) ok=\(saveOK) message=\(saveMessage)")
        reload()
    }

    private func runTest() {
        testHandle?.cancel()
        testing = true
        testResult = nil
        SelfTestLog.add("provider test start id=\(editingId) model=\(model) url=\(customUrl)")
        testHandle = environment.bridge.testProviderConnection(
            providerId: editingId,
            model: model,
            customUrl: customUrl,
            apiKey: apiKey,
            temperature: temperature,
            onDone: { result in
                testing = false
                testResult = result
                SelfTestLog.add(
                    "provider test done ok=\(result.ok) latency=\(result.latencyMs)ms " +
                    "message=\(result.message) preview=\(result.replyPreview)"
                )
            }
        )
    }
}