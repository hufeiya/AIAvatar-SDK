package com.neethu.avatarcompanion.ai.session

import com.neethu.aiadapter.model.LlmConfig
import com.neethu.aiadapter.openai.OpenAiCompatibleLlmAdapter
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine
import com.neethu.orchestrator.facade.llmExtraBody
import com.neethu.orchestrator.facade.resolveLlmModel
import com.neethu.orchestrator.facade.resolveVoice

/** LLM 会话装配产物:适配器 + 请求参数(必须都装到会话上才算可用)。 */
data class LlmAssembly(
    val adapter: com.neethu.aiadapter.api.LlmAdapter,
    val config: LlmConfig,
)

/**
 * LLM 会话装配(跨端共享工厂,docs/xr-app-feature-port-plan.md §4.3「把 :app
 * 与 XrBrainHost 重复的装配映射抽成共享工厂」):LLM 适配器创建 + [LlmConfig]
 * 组装的单份正本,收拢此前两端的映射(模型/温度/端点逐位同构;extraBody
 * 一项两端原实现不同,本工厂按手机端行为补齐,见下方规则条目的 ⚠ 声明)——
 * - 手机端:AIAvatarSdk.configure 的 LLM 段(avatar-orchestrator facade
 *   AIAvatarSdk.kt,OpenAiCompatibleLlmAdapter(config.llmBaseUrl, apiKey) +
 *   LlmConfig(resolvedLlmModel, temperature=0.6, extraBody=llmExtraBody));
 * - XR 端:XrBrainHost.buildSession 的 LLM 段(原手写映射,现委托本工厂;
 *   原映射只组装 baseUrl/apiKey/model/temperature,并不含 extraBody)。
 *
 * 规则(与 ChatConfig 解析逐位同源):
 * - 端点:CUSTOM 用 [customBaseUrl](trim),其余 [ChatProvider.baseUrl];
 * - 模型:CUSTOM 透传(trim;为空且给了 [blankModelFallback] 时用占位值——
 *   XR 的 llmConfigured 不校验模型名,空名也可装配出会话;手机端 isConfigured
 *   挡住该形态,不走 fallback);其余 facade resolveLlmModel(目录校验+默认);
 * - extraBody:自定义端点不带(不做服务商假设);其余 [llmExtraBody] 关深度
 *   思考(火山 doubao-seed/硅基流动 Qwen3/OpenRouter qwen/百炼 qwen 系,首句
 *   延迟治理)。⚠ 行为差异声明:XR 原手写映射从不发送该字段,收拢到本工厂
 *   后改按手机端行为组装——对上述已知服务商组合,XR 请求体会带上此前从不
 *   存在的关思考键。这是有意的行为对齐(方向 = 降低首句延迟,非原样等价),
 *   由 LlmAssemblyTest "disables deep thinking for known providers" 钉住
 *   (CUSTOM 臂仍 assertNull)。
 *
 * TTS 的适配器工厂分支在 [createTtsAdapter](同包,已有);TtsConfig 的组装
 * 刻意不在共享层(手机/XR 在响应格式声明上存在真实平台差异,两端保持各自
 * 正本,见 createTtsAdapter KDoc);平台专有工具注册(XR 的 come_to_user/
 * move_to、手机的锚点目录等)同理不搬。
 *
 * @param provider 大模型服务商目录。
 * @param customBaseUrl 自定义端点 baseUrl(仅 provider=CUSTOM 用)。
 * @param apiKey 大模型服务的 API Key(调用方负责路由,规则在配置层)。
 * @param llmModel 配置的模型名(留空 = 服务商默认,CUSTOM 透传)。
 * @param temperature 采样温度(默认 0.6 = ChatConfig 默认,行内标签协议敏感)。
 * @param blankModelFallback CUSTOM 空模型名时的占位值;null = 返回 null
 *   (模型名不可用,调用方决定是否降级为纯 TTS 会话)。
 * @return null = CUSTOM 且模型名为空且未给 fallback(无法装配 LLM)。
 */
fun buildLlmAssembly(
    provider: ChatProvider,
    customBaseUrl: String,
    apiKey: String,
    llmModel: String,
    temperature: Float = 0.6f,
    blankModelFallback: String? = null,
): LlmAssembly? {
    val custom = provider == ChatProvider.CUSTOM
    val baseUrl = if (custom) customBaseUrl.trim() else provider.baseUrl
    val model = if (custom) {
        llmModel.trim().ifBlank { blankModelFallback ?: return null }
    } else {
        resolveLlmModel(provider, llmModel)
    }
    return LlmAssembly(
        adapter = OpenAiCompatibleLlmAdapter(baseUrl, apiKey),
        config = LlmConfig(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            temperature = temperature,
            extraBody = if (custom) null else llmExtraBody(provider, model),
        ),
    )
}

/**
 * TTS 引擎解析(共享规则正本):DeepSeek 官方无语音合成端点(/audio/speech
 * 实测 404)、自定义端点同商跟随且未填 TTS 模型名时,整体回落 Edge-TTS
 * (免费无 Key,模型/音色/Key 全按 Edge 解析)。此前的三份同构实现——
 * AIAvatarSdk.ChatConfig.ttsEngineResolved、AiChatPrefs.ttsEngineResolved、
 * XrAiPrefs.ttsEngineResolved——收拢到本函数,兼容基线(两端解析结果逐位
 * 相同)有了单一核对对象。
 *
 * @param engine 用户选择的引擎(存储值)。
 * @param ttsProviderResolved TTS 实际生效服务商(同商跟随规则在配置层)。
 * @param customEndpointSameProvider 自定义端点同商跟随(无显式 TTS 服务商)。
 * @param ttsModelBlank TTS 模型名是否为空(空 = 没打算用自端点合成)。
 */
fun resolveTtsEngineResolved(
    engine: TtsEngine,
    ttsProviderResolved: ChatProvider,
    customEndpointSameProvider: Boolean,
    ttsModelBlank: Boolean,
): TtsEngine =
    if (engine == TtsEngine.OPENAI_COMPATIBLE &&
        (ttsProviderResolved == ChatProvider.DEEPSEEK || customEndpointSameProvider && ttsModelBlank)
    ) {
        TtsEngine.EDGE
    } else {
        engine
    }

/**
 * TTS 音色解析(共享规则正本):CUSTOM 透传(目录不存在),其余 facade
 * resolveVoice(目录校验 + 默认)。ChatConfig.resolvedVoice 的非 Edge 臂与
 * XrBrainHost.resolveVoiceFor 的单份实现。
 */
fun resolveSessionVoice(provider: ChatProvider, configured: String): String =
    if (provider == ChatProvider.CUSTOM) configured.trim() else resolveVoice(provider, configured)
