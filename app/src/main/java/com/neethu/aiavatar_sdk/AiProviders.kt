package com.neethu.aiavatar_sdk

import com.neethu.corelib.Lang
import com.neethu.orchestrator.facade.ChatProvider

/**
 * 服务商目录：UI 层壳包着 SDK 的 [ChatProvider] 目录。枚举正本已迁
 * :avatar-companion（com.neethu.avatarcompanion.ai.AiProvider，docs/
 * xr-app-feature-port-plan.md §4.1——prefs 以枚举名落盘，属跨端契约），
 * :app 以 typealias 保持原名原项，调用点/测试零改动。
 */
typealias AiProvider = com.neethu.avatarcompanion.ai.AiProvider

/** TTS 引擎枚举本体在 SDK 目录（门面同源）；demo 只补 UI 展示名。 */
typealias TtsEngine = com.neethu.orchestrator.facade.TtsEngine

/** TTS 引擎的中文展示名（设置页下拉框；i18n 版本见 [Strings.ttsEngine]）。 */
val TtsEngine.label: String
    get() = when (this) {
        TtsEngine.OPENAI_COMPATIBLE -> "OpenAI 兼容"
        TtsEngine.EDGE -> "Edge-TTS（免费无 Key）"
    }

/** Edge-TTS 音色目录本体在 SDK 目录（门面同源）。 */
typealias EdgeTtsCatalog = com.neethu.orchestrator.facade.EdgeTtsCatalog

/** ASR 模型按端点自动推断——正本在 SDK 目录（Qwen3-ASR/whisper 按 baseUrl 分发）。 */
fun resolveAsrModel(baseUrl: String, configured: String): String =
    com.neethu.orchestrator.facade.resolveAsrModel(baseUrl, configured)

/** Edge-TTS 音色解析 = 校验 + 默认（跨引擎残留值落默认，默认音色随语言）。 */
fun resolveEdgeVoice(configured: String, lang: Lang = Lang.ZH): String =
    com.neethu.orchestrator.facade.resolveEdgeVoice(configured, lang)

/** 旧版迁移纯函数正本在 :avatar-companion（逐位保留），:app 保持原名直调。 */
fun inferProviderFromBaseUrl(baseUrl: String): AiProvider =
    com.neethu.avatarcompanion.ai.inferProviderFromBaseUrl(baseUrl)

/** 旧版火山单 Key 拆分正本在 :avatar-companion（逐位保留），:app 保持原名直调。 */
fun splitLegacyVolcanoKey(legacy: String): Pair<String, String> =
    com.neethu.avatarcompanion.ai.splitLegacyVolcanoKey(legacy)

// ── SDK 目录解析函数的 demo 包装（签名里的 AiProvider → sdk 目录，逻辑正本
//    在 com.neethu.orchestrator.facade，app 内调用点/测试保持原名直调）────

/**
 * 把存储的音色值拼成请求用完整引用：已含 `:`（完整引用/自定义音色 URI）原样，
 * 短名补前缀，火山原样。空串返回空串（由 [resolveVoice] 落到默认值）。
 */
fun composeVoiceRef(provider: AiProvider, voice: String): String =
    com.neethu.orchestrator.facade.composeVoiceRef(provider.sdk, voice)

/** LLM 模型解析 = 校验 + 默认（CUSTOM 透传分支正本在 :avatar-companion）。 */
fun resolveLlmModel(provider: AiProvider, configured: String): String =
    com.neethu.avatarcompanion.ai.resolveLlmModel(provider, configured)

/** TTS 模型解析 = 校验 + 默认（同 [resolveLlmModel] 的跨服务商防泄漏语义）。 */
fun resolveTtsModel(provider: AiProvider, configured: String): String =
    com.neethu.orchestrator.facade.resolveTtsModel(provider.sdk, configured)

/** 音色解析 = 校验 + 默认；自定义克隆 URI（speech:…）原样放行。 */
fun resolveVoice(provider: AiProvider, configured: String): String =
    com.neethu.orchestrator.facade.resolveVoice(provider.sdk, configured)

/** 音色显示名（火山 2.0 官方名称，其余服务商 id 本身可读；见 SDK 目录 KDoc）。 */
fun voiceDisplayName(provider: AiProvider, voiceRef: String): String =
    com.neethu.orchestrator.facade.voiceDisplayName(provider.sdk, voiceRef)

/** LLM 请求体的服务商专属参数（各家「关思考」方言，见 SDK 目录 KDoc）。 */
fun llmExtraBody(provider: AiProvider, model: String) =
    com.neethu.orchestrator.facade.llmExtraBody(provider.sdk, model)

/** ASR 实际生效的服务商：火山/DeepSeek 缺云端 ASR 端点，回落硅基流动；百炼走自家 chat 形态直连。 */
fun asrProviderFor(llmProvider: AiProvider): AiProvider =
    when (com.neethu.orchestrator.facade.asrProviderFor(llmProvider.sdk)) {
        ChatProvider.SILICONFLOW -> AiProvider.SILICONFLOW
        ChatProvider.VOLCANO -> AiProvider.VOLCANO
        ChatProvider.OPENROUTER -> AiProvider.OPENROUTER
        ChatProvider.DEEPSEEK -> AiProvider.DEEPSEEK
        ChatProvider.BAILIAN -> AiProvider.BAILIAN
        ChatProvider.CUSTOM -> AiProvider.CUSTOM
    }

/** ASR 模型下拉的显式候选（「自动」之外）；留空时按端点推断见 [resolveAsrModel]。 */
fun asrExplicitAsrModels(provider: AiProvider): List<String> =
    com.neethu.orchestrator.facade.asrExplicitAsrModels(provider.sdk)

/** 模型是否支持图片输入（视频模式准入门控；先经 [resolveLlmModel] 归位）。 */
fun isVisionLlm(provider: AiProvider, configured: String): Boolean =
    if (provider == AiProvider.CUSTOM) {
        // 自定义端点无静态视觉清单：走命名启发式（vl/vision/omni 词元；
        // 误标宁缺——把图发给纯文本模型比漏标伤）
        com.neethu.orchestrator.facade.looksLikeVisionModel(provider.sdk, configured.trim())
    } else {
        com.neethu.orchestrator.facade.isVisionLlm(provider.sdk, configured)
    }
