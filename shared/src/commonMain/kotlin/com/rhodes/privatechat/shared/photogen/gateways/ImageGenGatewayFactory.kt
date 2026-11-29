package com.rhodes.privatechat.shared.photogen.gateways

import com.rhodes.privatechat.shared.network.createHttpClient
import com.rhodes.privatechat.shared.photogen.ImageGenConfig
import com.rhodes.privatechat.shared.photogen.ImageGenGateway
import com.rhodes.privatechat.shared.photogen.ImageGenProviders
import com.rhodes.privatechat.shared.photogen.ReferenceImageGenGateway
import io.ktor.client.HttpClient

/**
 * 供应商 → gateway 的工厂（「换一家」只改 [ImageGenConfig.provider] 一行）。
 *
 * 兼容性兜底：`provider` 写错/留空时归到 `custom`；若 `baseUrl` 里明显是 dashscope 域
 * （历史配置或用户手填），自动走万相异步协议，避免同步 POST 到 DashScope 报 404。
 *
 * 客户端注入沿用工程既有方式：默认 `network.createHttpClient()`（带 HttpTimeout/ContentNegotiation），
 * 集成方可传入共享实例（如聊天用的同一个 client）以复用连接池。
 */
object ImageGenGatewayFactory {

    fun create(config: ImageGenConfig, client: HttpClient = createHttpClient()): ImageGenGateway =
        create(resolveProvider(config), client)

    fun create(provider: String, client: HttpClient = createHttpClient()): ImageGenGateway =
        when (ImageGenProviders.normalize(provider)) {
            ImageGenProviders.ALI_WANX -> DashScopeImageGateway(client)
            ImageGenProviders.ALI_WANX_I2I -> Wan25I2IGateway(client)
            ImageGenProviders.QWEN_IMAGE_3_0 -> QwenImageGateway(client)
            // openai / siliconflow / custom 三家同协议，共用一个实现。
            else -> OpenAIImagesGateway(client)
        }

    /**
     * 取图生图网关（`ali_wanx_i2i`）；其他 provider 属于调用方配置错误，直接抛给开发期发现。
     * 运行时用户配置判空请用 [ImageGenProviders.supportsReferences]。
     */
    fun createReference(config: ImageGenConfig, client: HttpClient = createHttpClient()): ReferenceImageGenGateway =
        create(resolveProvider(config), client) as? ReferenceImageGenGateway
            ?: error("provider=${config.provider} 不支持参考图，请选择 ${ImageGenProviders.ALI_WANX_I2I}")

    /** 归一后的实际供应商（含 baseUrl 域名兜底）。 */
    fun resolveProvider(config: ImageGenConfig): String {
        val normalized = ImageGenProviders.normalize(config.provider)
        if (normalized == ImageGenProviders.CUSTOM) {
            if (config.baseUrl.contains("multimodal-generation", ignoreCase = true)) return ImageGenProviders.QWEN_IMAGE_3_0
            if (config.baseUrl.contains("image2image", ignoreCase = true)) return ImageGenProviders.ALI_WANX_I2I
            if (config.baseUrl.contains("dashscope", ignoreCase = true)) return ImageGenProviders.ALI_WANX
        }
        return normalized
    }
}