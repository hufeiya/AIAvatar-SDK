package com.neethu.avatarcompanion.ai

import com.neethu.orchestrator.facade.ChatProvider

/**
 * 服务商目录：UI 层壳（标签/Key 输入框提示）包着 SDK 的 [ChatProvider] 目录
 * ——端点、模型/音色清单与默认值等**事实数据**的单一事实源在 avatar-orchestrator
 * 的 facade 包（[ChatProvider] 同源），这里只委托转发，改清单不需要动这个文件。
 *
 * 从 :app 的 AiProviders.kt 迁入（docs/xr-app-feature-port-plan.md §4.1）：
 * prefs 以 [AiProvider.name] 落盘（键 ai_provider/ai_tts_provider），枚举项名
 * 即编解码契约，两端（手机 demo / XR）必须一致。
 *
 * 设置页除 API Key 外的所有 AI 配置都是下拉框选择，杜绝手输模型名
 * （2026-10 多厂商：硅基流动 + 火山引擎 + OpenRouter〔面向海外用户，一把
 * key 通吃大模型/TTS/ASR〕+ DeepSeek 官方〔只有 chat，TTS 自动回落 Edge、
 * ASR 回落硅基流动〕+ 阿里云百炼〔一把 key 通吃，chat 专属端点；TTS 走
 * DashScope 原生协议、ASR 走 chat+input_audio 定制形态〕）。模型下拉支持
 * /models 实时拉取（内存缓存，重启失效，宿主各管各的缓存）。
 */
enum class AiProvider(
    val label: String,
    /** 事实数据源（SDK 目录）：baseUrl/模型清单/音色清单全部从这里读。 */
    val sdk: ChatProvider,
    /** 大模型服务的 API Key 字段标签/占位（火山的语音与大模型是两把 key，见下）。 */
    val llmKeyLabel: String,
    val llmKeyHint: String,
    /** 语音合成服务的 API Key 字段标签/占位。 */
    val ttsKeyLabel: String,
    val ttsKeyHint: String,
) {
    SILICONFLOW(
        label = "硅基流动",
        sdk = ChatProvider.SILICONFLOW,
        // 硅基流动一家一把 key，LLM/TTS/ASR 共用
        llmKeyLabel = "硅基流动 API Key",
        llmKeyHint = "sk-...",
        ttsKeyLabel = "硅基流动 API Key（语音合成用）",
        ttsKeyHint = "sk-...",
    ),
    VOLCANO(
        label = "火山引擎",
        sdk = ChatProvider.VOLCANO,
        // 火山是两把钥匙（2026-10-03 实测互不通用）：大模型走方舟 Ark 控制台，
        // 语音合成走豆包语音控制台——同选火山也必须各填各的
        llmKeyLabel = "火山方舟 API Key（大模型用）",
        llmKeyHint = "ark-...",
        ttsKeyLabel = "豆包语音 API Key（语音合成用）",
        ttsKeyHint = "粘贴豆包语音控制台 Key",
    ),
    OPENROUTER(
        label = "OpenRouter",
        sdk = ChatProvider.OPENROUTER,
        // 一把 key 通吃 大模型/TTS/ASR（同硅基流动模式）
        llmKeyLabel = "OpenRouter API Key",
        llmKeyHint = "sk-or-v1-...",
        ttsKeyLabel = "OpenRouter API Key（语音合成用）",
        ttsKeyHint = "sk-or-v1-...",
    ),
    DEEPSEEK(
        label = "DeepSeek",
        sdk = ChatProvider.DEEPSEEK,
        // 官方只有 chat（TTS/ASR 端点实测 404）：语音合成自动回落 Edge-TTS
        // （免费无 Key，见 AiChatPrefs.ttsEngineResolved），云端识别回落硅基
        // 流动（见 orchestrator facade asrProviderFor）——TTS 侧标签实际用不到，
        // 占位同大模型
        llmKeyLabel = "DeepSeek API Key",
        llmKeyHint = "sk-...",
        ttsKeyLabel = "DeepSeek API Key",
        ttsKeyHint = "sk-...",
    ),
    BAILIAN(
        label = "阿里云百炼",
        sdk = ChatProvider.BAILIAN,
        // 一把 key 通吃 大模型/TTS/ASR（chat 专属端点 + DashScope 原生 TTS +
        // chat 形态 ASR 三端通用，同硅基流动模式）
        llmKeyLabel = "阿里云百炼 API Key",
        llmKeyHint = "sk-...",
        ttsKeyLabel = "阿里云百炼 API Key（语音合成用）",
        ttsKeyHint = "sk-...",
    ),
    CUSTOM(
        label = "自定义端点（OpenAI 兼容）",
        sdk = ChatProvider.CUSTOM,
        // 酒馆 P1-2（docs/tavern-companion-feasibility.md）：中转/本地模型的
        // BYOK 入场券。baseUrl/模型名手填（设置页表单+连通性测试）；TTS 跟随
        // 同端点（未填 TTS 模型名自动回落 Edge-TTS，见 AiChatPrefs）
        llmKeyLabel = "API Key",
        llmKeyHint = "sk-...（本地模型可留空占位任意字符）",
        ttsKeyLabel = "API Key（语音合成用）",
        ttsKeyHint = "sk-...",
    ),
    ;

    /** OpenAI 兼容端点（火山即方舟 Ark v3，chat/completions 同构）。 */
    val baseUrl: String get() = sdk.baseUrl
    val llmModels: List<String> get() = sdk.llmModels
    /** 清单里支持图片输入（多模态）的子集——视频模式准入门控的实测清单。 */
    val visionLlmModels: List<String> get() = sdk.visionLlmModels
    val ttsModels: List<String> get() = sdk.ttsModels
    val defaultTtsModel: String get() = sdk.defaultTtsModel
    val voicePrefix: String? get() = sdk.voicePrefix
    val voices: List<String> get() = sdk.voices
    val defaultVoice: String get() = sdk.defaultVoice

    /** 大模型默认模型（清单首位）。 */
    val defaultLlmModel: String get() = sdk.defaultLlmModel

    /** TTS 模型展示名：剥掉组织前缀（fnlp/MOSS-TTSD-v0.5 → MOSS-TTSD-v0.5）。 */
    fun ttsModelLabel(id: String): String = id.substringAfterLast('/')

    /** 音色显示名：剥掉引用前缀（…:anna → anna）；火山 id 本身就是显示名。 */
    fun voiceLabel(value: String): String = value.substringAfterLast(':')
}
