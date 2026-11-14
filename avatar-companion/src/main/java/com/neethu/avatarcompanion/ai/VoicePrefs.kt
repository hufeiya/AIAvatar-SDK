package com.neethu.avatarcompanion.ai

import android.content.SharedPreferences

/**
 * 语音识别（ASR）引擎：
 *  - [CLOUD]：OpenAI 兼容云端识别（跟随大模型服务商，key 共用大模型那份，
 *    见 orchestrator facade asrProviderFor；OpenRouter 音频端点要求账户
 *    ≥$0.50 余额）。
 *  - [SYSTEM]：系统内置 `SpeechRecognizer`（免费无 Key，宿主各自实现）
 *    ——GMS 设备走 Google 服务（海外用户主场景），国产 ROM 走厂商服务。
 *
 * **引擎是否真正可用由平台能力对象 [AsrCapability] 裁决**（docs/
 * xr-app-feature-port-plan.md §4.1）：共享层只表达「偏好存了哪个引擎」，
 * SYSTEM 在当前设备是否可用、不可用时 UI 如何提示，属宿主注入的实现。
 */
enum class AsrEngine {
    CLOUD,
    SYSTEM,
}

/**
 * 语音输入配置（任务 4）：ASR 引擎 + 模型 + 松手行为 + 说话方式。
 * 刻意不放进 [AiChatPrefs]——会话身份 = AiChatPrefs + 上下文，改 ASR 配置
 * 不该触发会话重建（正在播的回复会被杀掉）。
 */
data class VoicePrefs(
    /** ASR 模型名；留空 = 按端点自动推断（正本 orchestrator facade resolveAsrModel）。仅 [AsrEngine.CLOUD]。 */
    val asrModel: String = "",
    /** ASR 引擎（云端/系统内置，见 [AsrEngine]）。 */
    val asrEngine: AsrEngine = AsrEngine.CLOUD,
    /** 松手识别成功后直接发送；关闭则识别文本填入输入框，由用户确认后发送。 */
    val autoSend: Boolean = true,
    /**
     * 自由说话（连续聆听）：VAD 自动断句、说完即发（自由态下 [autoSend]
     * 不生效，发送就是自由说话的意义）；false = 按住说话。聊天条左侧
     * 「按住/自由」按钮切换。
     */
    val freeTalk: Boolean = false,
)

private const val KEY_AI_ASR_MODEL = "ai_asr_model"
private const val KEY_AI_ASR_ENGINE = "ai_asr_engine"
private const val KEY_AI_VOICE_AUTO_SEND = "ai_voice_auto_send"
private const val KEY_AI_VOICE_FREE_TALK = "ai_voice_free_talk"

/** 从 [sp] 读语音输入配置（键 ai_asr_model/ai_asr_engine/ai_voice_auto_send/ai_voice_free_talk）。 */
fun loadVoicePrefs(sp: SharedPreferences): VoicePrefs = VoicePrefs(
    asrModel = sp.getString(KEY_AI_ASR_MODEL, "").orEmpty(),
    asrEngine = prefsEnum<AsrEngine>(sp, KEY_AI_ASR_ENGINE) ?: AsrEngine.CLOUD,
    autoSend = sp.getBoolean(KEY_AI_VOICE_AUTO_SEND, true),
    freeTalk = sp.getBoolean(KEY_AI_VOICE_FREE_TALK, false),
)

/** 把语音输入配置写回 [sp]。 */
fun saveVoicePrefs(sp: SharedPreferences, prefs: VoicePrefs) {
    sp.edit()
        .putString(KEY_AI_ASR_MODEL, prefs.asrModel.trim())
        .putString(KEY_AI_ASR_ENGINE, prefs.asrEngine.name)
        .putBoolean(KEY_AI_VOICE_AUTO_SEND, prefs.autoSend)
        .putBoolean(KEY_AI_VOICE_FREE_TALK, prefs.freeTalk)
        .apply()
}
