package com.neethu.avatarcompanion.ai

/**
 * LLM 模型解析 = 校验 + 默认（清单外/留空/跨服务商残留一律落服务商默认）。
 * 自定义端点模型名透传不走目录校验（手填任意 id）；「没填模型名」由
 * [AiChatPrefs.isConfigured] 的 isNotBlank 兜住。事实正本（端点/清单/默认值）
 * 在 orchestrator facade 的 resolveLlmModel，这里只补 AiProvider 壳的 CUSTOM 分支。
 */
fun resolveLlmModel(provider: AiProvider, configured: String): String =
    if (provider == AiProvider.CUSTOM) {
        configured.trim()
    } else {
        com.neethu.orchestrator.facade.resolveLlmModel(provider.sdk, configured)
    }

/**
 * 大模型身份签名：只含影响对话能力的字段（服务商 + 解析后的模型名）。
 * 协议里的表情/动作目录由所配模型实现决定，切换签名即同步轮换对话上下文
 * （历史清空、新上下文首请求带新目录，见宿主 updateAiPrefs 的接线）。
 * 语音/镜头开关与 API Key 不在此列——它们不改变模型能力，历史可以延续。
 * 自定义端点的 baseUrl 同列（换中转/换本地模型 = 换模型能力面）。
 */
fun llmIdentitySignature(p: AiChatPrefs): String =
    if (p.provider == AiProvider.CUSTOM) {
        "CUSTOM|${p.customBaseUrl.trim()}|${resolveLlmModel(p.provider, p.llmModel)}"
    } else {
        "${p.provider.name}|${resolveLlmModel(p.provider, p.llmModel)}"
    }
