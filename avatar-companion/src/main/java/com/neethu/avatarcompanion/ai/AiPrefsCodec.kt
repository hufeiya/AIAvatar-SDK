package com.neethu.avatarcompanion.ai

import android.content.SharedPreferences
import com.neethu.orchestrator.facade.TtsEngine

/**
 * AI 配置 prefs 编解码正本（docs/xr-app-feature-port-plan.md §4.1「从 AiChat.kt
 * 拆出 prefs 编解码」）。**键名与默认值是跨端契约，改动前先对读 XR 侧
 * xrapp/…/XrAiPrefs.kt（同键只读）与 .agents/skills/push-api-keys 脚本**
 * （按包名+prefs 名向两端写同一套键）；prefs 文件两端同叫 `demo_settings`，
 * 但分属各自应用沙箱、永不自动共享。
 *
 * 旧版迁移（单 Key/baseUrl/火山双 Key 拆分）逐位保留原 :app AiChat.kt 语义：
 * 只在**读**时兜底，save 永不写遗留键（ai_baseUrl/ai_apiKey 是迁移遗留只读键）。
 */

private const val KEY_AI_PROVIDER = "ai_provider"
private const val KEY_AI_BASE_URL = "ai_baseUrl" // 旧版遗留：仅作迁移推断，不再写入
private const val KEY_AI_API_KEY = "ai_apiKey" // 旧版遗留：等价于硅基流动 key，仅作迁移
private const val KEY_AI_API_KEY_SILICONFLOW = "ai_api_key_siliconflow"
private const val KEY_AI_API_KEY_VOLCANO = "ai_api_key_volcano" // 火山方舟（大模型）
private const val KEY_AI_API_KEY_VOLCANO_TTS = "ai_api_key_volcano_tts" // 豆包语音（合成）
private const val KEY_AI_API_KEY_OPENROUTER = "ai_api_key_openrouter"
private const val KEY_AI_API_KEY_DEEPSEEK = "ai_api_key_deepseek"
private const val KEY_AI_API_KEY_BAILIAN = "ai_api_key_bailian"
private const val KEY_AI_CUSTOM_BASE_URL = "ai_custom_base_url"
private const val KEY_AI_API_KEY_CUSTOM = "ai_api_key_custom"
private const val KEY_AI_LLM_MODEL = "ai_llmModel"
private const val KEY_AI_TTS_SAME_PROVIDER = "ai_tts_same_provider"
private const val KEY_AI_TTS_PROVIDER = "ai_tts_provider"
private const val KEY_AI_TTS_MODEL = "ai_ttsModel"
private const val KEY_AI_TTS_ENGINE = "ai_tts_engine"
private const val KEY_AI_VOICE = "ai_voice"
private const val KEY_AI_LLM_CAMERA = "ai_llm_camera"
private const val KEY_AI_AGENT_TOOLS = "ai_agent_tools"
private const val KEY_AI_OBSERVE_CAMERA = "ai_observe_camera"
private const val KEY_AI_READ_CLIPBOARD = "ai_read_clipboard"
private const val KEY_AI_LLM_MOVE = "ai_llm_move"
private const val KEY_AI_MEMORY = "ai_agent_memory"
private const val KEY_AI_MEMORY_AUTO_EXTRACT = "ai_memory_auto_extract"
private const val KEY_AI_ACCESSORY_TOOLS = "ai_accessory_tools"
private const val KEY_AI_FX_TOOLS = "ai_fx_tools"
private const val KEY_AI_ACTIVITY_TOOLS = "ai_activity_tools"
private const val KEY_AI_AUTONOMY = "ai_autonomy"
private const val KEY_AI_GREETINGS = "ai_greetings"
private const val KEY_AI_THOUGHT_BUBBLE = "ai_thought_bubble"
private const val KEY_AI_HISTORY_SUMMARY = "ai_history_summary"

/** 读枚举偏好；名字失效（改过枚举名）或未存过返回 null。 */
internal inline fun <reified T : Enum<T>> prefsEnum(sp: SharedPreferences, key: String): T? =
    sp.getString(key, null)?.let { name -> runCatching { enumValueOf<T>(name) }.getOrNull() }

/** 从 [sp] 读 AI 配置（键名/默认值/旧版迁移正本；宿主保持扩展函数包装原名）。 */
fun loadAiPrefs(sp: SharedPreferences): AiChatPrefs {
    // 旧版（单服务商时代）只有一份 key + baseUrl：迁移时它就是硅基流动 key，
    // 服务商按旧端点推断（volces.com→火山，其余→硅基流动）
    val legacyKey = sp.getString(KEY_AI_API_KEY, "").orEmpty()
    val legacyBaseUrl = sp.getString(KEY_AI_BASE_URL, "").orEmpty()
    val sfKey = sp.getString(KEY_AI_API_KEY_SILICONFLOW, null) ?: legacyKey
    // 火山单字段时代的遗留值按形态归位：ark- 前缀=方舟 key，否则视作豆包语音 key；
    // 新的豆包语音字段一旦存在就优先（saveAiPrefs 起两字段各存各的）
    val (volcArkKey, volcTtsKey) = splitLegacyVolcanoKey(
        sp.getString(KEY_AI_API_KEY_VOLCANO, "").orEmpty(),
    )
    return AiChatPrefs(
        provider = prefsEnum<AiProvider>(sp, KEY_AI_PROVIDER)
            ?: inferProviderFromBaseUrl(legacyBaseUrl),
        llmModel = sp.getString(KEY_AI_LLM_MODEL, "").orEmpty(),
        apiKeySiliconflow = sfKey,
        apiKeyVolcano = volcArkKey,
        apiKeyVolcanoTts = sp.getString(KEY_AI_API_KEY_VOLCANO_TTS, null) ?: volcTtsKey,
        apiKeyOpenrouter = sp.getString(KEY_AI_API_KEY_OPENROUTER, "").orEmpty(),
        apiKeyDeepseek = sp.getString(KEY_AI_API_KEY_DEEPSEEK, "").orEmpty(),
        apiKeyBailian = sp.getString(KEY_AI_API_KEY_BAILIAN, "").orEmpty(),
        customBaseUrl = sp.getString(KEY_AI_CUSTOM_BASE_URL, "").orEmpty(),
        apiKeyCustom = sp.getString(KEY_AI_API_KEY_CUSTOM, "").orEmpty(),
        ttsSameProvider = sp.getBoolean(KEY_AI_TTS_SAME_PROVIDER, true),
        ttsProvider = prefsEnum<AiProvider>(sp, KEY_AI_TTS_PROVIDER) ?: AiProvider.SILICONFLOW,
        ttsModel = sp.getString(KEY_AI_TTS_MODEL, "").orEmpty(),
        ttsEngine = prefsEnum<TtsEngine>(sp, KEY_AI_TTS_ENGINE) ?: TtsEngine.OPENAI_COMPATIBLE,
        voice = sp.getString(KEY_AI_VOICE, "").orEmpty(),
        llmCamera = sp.getBoolean(KEY_AI_LLM_CAMERA, true),
        agentTools = sp.getBoolean(KEY_AI_AGENT_TOOLS, true),
        observeCamera = sp.getBoolean(KEY_AI_OBSERVE_CAMERA, false),
        readClipboard = sp.getBoolean(KEY_AI_READ_CLIPBOARD, false),
        llmMove = sp.getBoolean(KEY_AI_LLM_MOVE, true),
        memory = sp.getBoolean(KEY_AI_MEMORY, true),
        memoryAutoExtract = sp.getBoolean(KEY_AI_MEMORY_AUTO_EXTRACT, true),
        accessoryTools = sp.getBoolean(KEY_AI_ACCESSORY_TOOLS, true),
        fxTools = sp.getBoolean(KEY_AI_FX_TOOLS, false),
        activityTools = sp.getBoolean(KEY_AI_ACTIVITY_TOOLS, true),
        autonomy = sp.getBoolean(KEY_AI_AUTONOMY, true),
        greetings = sp.getBoolean(KEY_AI_GREETINGS, true),
        thoughtBubble = sp.getBoolean(KEY_AI_THOUGHT_BUBBLE, true),
        historySummary = sp.getBoolean(KEY_AI_HISTORY_SUMMARY, true),
    )
}

/** 把 [prefs] 全量写回 [sp]（与 load 同键集；遗留键 ai_baseUrl/ai_apiKey 不写）。 */
fun saveAiPrefs(sp: SharedPreferences, prefs: AiChatPrefs) {
    sp.edit()
        .putString(KEY_AI_PROVIDER, prefs.provider.name)
        .putString(KEY_AI_LLM_MODEL, prefs.llmModel.trim())
        .putString(KEY_AI_API_KEY_SILICONFLOW, prefs.apiKeySiliconflow.trim())
        .putString(KEY_AI_API_KEY_VOLCANO, prefs.apiKeyVolcano.trim())
        .putString(KEY_AI_API_KEY_VOLCANO_TTS, prefs.apiKeyVolcanoTts.trim())
        .putString(KEY_AI_API_KEY_OPENROUTER, prefs.apiKeyOpenrouter.trim())
        .putString(KEY_AI_API_KEY_DEEPSEEK, prefs.apiKeyDeepseek.trim())
        .putString(KEY_AI_API_KEY_BAILIAN, prefs.apiKeyBailian.trim())
        .putString(KEY_AI_CUSTOM_BASE_URL, prefs.customBaseUrl.trim())
        .putString(KEY_AI_API_KEY_CUSTOM, prefs.apiKeyCustom.trim())
        .putBoolean(KEY_AI_TTS_SAME_PROVIDER, prefs.ttsSameProvider)
        .putString(KEY_AI_TTS_PROVIDER, prefs.ttsProvider.name)
        .putString(KEY_AI_TTS_MODEL, prefs.ttsModel.trim())
        .putString(KEY_AI_TTS_ENGINE, prefs.ttsEngine.name)
        .putString(KEY_AI_VOICE, prefs.voice.trim())
        .putBoolean(KEY_AI_LLM_CAMERA, prefs.llmCamera)
        .putBoolean(KEY_AI_AGENT_TOOLS, prefs.agentTools)
        .putBoolean(KEY_AI_OBSERVE_CAMERA, prefs.observeCamera)
        .putBoolean(KEY_AI_READ_CLIPBOARD, prefs.readClipboard)
        .putBoolean(KEY_AI_LLM_MOVE, prefs.llmMove)
        .putBoolean(KEY_AI_MEMORY, prefs.memory)
        .putBoolean(KEY_AI_MEMORY_AUTO_EXTRACT, prefs.memoryAutoExtract)
        .putBoolean(KEY_AI_ACCESSORY_TOOLS, prefs.accessoryTools)
        .putBoolean(KEY_AI_FX_TOOLS, prefs.fxTools)
        .putBoolean(KEY_AI_ACTIVITY_TOOLS, prefs.activityTools)
        .putBoolean(KEY_AI_AUTONOMY, prefs.autonomy)
        .putBoolean(KEY_AI_GREETINGS, prefs.greetings)
        .putBoolean(KEY_AI_THOUGHT_BUBBLE, prefs.thoughtBubble)
        .putBoolean(KEY_AI_HISTORY_SUMMARY, prefs.historySummary)
        .apply()
}
