package com.neethu.avatarcompanion.ai.session

import com.neethu.aiadapter.bailian.BailianTtsAdapter
import com.neethu.aiadapter.edge.EdgeTtsAdapter
import com.neethu.aiadapter.api.TtsAdapter
import com.neethu.aiadapter.openai.OpenAiCompatibleTtsAdapter
import com.neethu.aiadapter.volcengine.VolcanoEngineTtsAdapter
import com.neethu.corelib.Lang
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine
import com.neethu.orchestrator.facade.edgeTtsTexts
import com.neethu.orchestrator.facade.volcanoTtsTexts

/**
 * TTS 适配器工厂（跨端会话装配的公共分支表，docs/xr-app-feature-port-plan.md
 * §4.1「逐步抽取手机会话工厂与 XrBrainHost 重复映射」）：分支表与 orchestrator
 * facade AIAvatarSdk.configure 的工厂同源（AIAvatarSdk.kt TTS 适配器段），
 * xrapp XrBrainHost.buildTtsAdapter 原先照抄的那份由本函数收拢，XR 侧改委托
 * 调用（传 Lang.ZH 与原实现一致）。:app 的装配走 AIAvatarSdk.configure，
 * 其内部分支与本表逐位相同。
 *
 * 调用方传入**已解析**的引擎/服务商/端点/Key——引擎解析（ttsEngineResolved：
 * DeepSeek 与「自定义端点同商跟随未填 TTS 模型」改道 Edge）、Key 路由
 * （apiKeyForTts：火山语音必须豆包那把）属配置层规则（[com.neethu.avatarcompanion.ai.AiChatPrefs]
 * / 宿主 XrAiPrefs），不在本工厂重复。
 *
 * TtsConfig 的组装**刻意不在**共享层：手机端（OpenAI 兼容默认 wav+16k，
 * wLipSync 口型标定输入率）与 XR 端（硅基流动实测恒回 mp3，声明 mp3 走
 * MP3→MediaCodec 路）在该层存在真实平台差异，两端保持各自正本；平台专有
 * 工具注册（XR 的 come_to_user/move_to、手机的锚点目录等）同理不搬。
 *
 * @param engine 已解析引擎（EDGE = 免费无 Key，端点/Key 参数被忽略）。
 * @param provider TTS 实际生效服务商（DeepSeek 臂运行期不可达，编译期兜底）。
 * @param baseUrl OpenAI 兼容引擎的实际请求端点（显式 TTS 服务商用其端点，
 *   同商跟随用大模型端点——解析规则在 ChatConfig.ttsBaseUrl / XrAiPrefs.ttsBaseUrl）。
 * @param apiKey 实际生效的 TTS Key（EDGE 忽略；火山必须豆包语音那把）。
 * @param lang 适配器内用户可读错误文案语言（手机=ChatConfig.lang；XR 现状恒 ZH）。
 */
fun createTtsAdapter(
    engine: TtsEngine,
    provider: ChatProvider,
    baseUrl: String,
    apiKey: String,
    lang: Lang = Lang.ZH,
): TtsAdapter = when (engine) {
    // Edge-TTS：微软朗读接口免费无 Key；输出恒 MP3 24kHz，orchestrator 的
    // PcmDecoder MediaCodec 路径直接可解
    TtsEngine.EDGE -> EdgeTtsAdapter(texts = edgeTtsTexts(lang))
    TtsEngine.OPENAI_COMPATIBLE -> when (provider) {
        // 硅基流动走 OpenAI 兼容 /audio/speech（wav 16k，两 TTS 模型实测可用）
        ChatProvider.SILICONFLOW -> OpenAiCompatibleTtsAdapter(baseUrl, apiKey)
        // 火山 seed-tts-2.0 只提供 V3 双向流式 WebSocket；适配器对外仍是
        // 句级整段语义，输出恒为 PCM 16k（口型管线免解码直喂）
        ChatProvider.VOLCANO -> VolcanoEngineTtsAdapter(apiKey, texts = volcanoTtsTexts(lang))
        // OpenRouter 同一 OpenAI 兼容 schema，适配器直接复用
        ChatProvider.OPENROUTER -> OpenAiCompatibleTtsAdapter(baseUrl, apiKey)
        // 百炼 qwen3-tts 走 DashScope 原生协议（compatible-mode 的
        // /audio/speech 实测 404）：适配器内部 POST 原生端点 → OSS 下载
        // → 重采样 16k PCM 直喂口型管线（详见适配器 KDoc）
        ChatProvider.BAILIAN -> BailianTtsAdapter(apiKey)
        // DeepSeek 无 TTS 端点，ttsEngineResolved 已把选它的请求归入上方
        // EDGE 分支；此臂编译期兜底（枚举穷尽所需），运行期不可达
        ChatProvider.DEEPSEEK -> EdgeTtsAdapter(texts = edgeTtsTexts(lang))
        // 自定义端点的语音合成 = 同端点 OpenAI 兼容 /audio/speech（one-api 系
        // 中转通常代理）；不支持时引擎已被 ttsEngineResolved 改道 Edge
        //（同商跟随且未填 TTS 模型名的情形）
        ChatProvider.CUSTOM -> OpenAiCompatibleTtsAdapter(baseUrl, apiKey)
    }
}
