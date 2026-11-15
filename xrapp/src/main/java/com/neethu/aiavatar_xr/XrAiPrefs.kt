package com.neethu.aiavatar_xr

import android.content.Context
import android.content.SharedPreferences
import com.neethu.avatarcompanion.ai.session.resolveTtsEngineResolved
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine

/**
 * XR 宿主的 AI 配置读取:与手机 demo **同一个 SharedPreferences 名与同一套
 * 键名**(`demo_settings`,push-api-keys 脚本写入,键名/默认值正本
 * :avatar-companion 的 com.neethu.avatarcompanion.ai.AiPrefsCodec)。
 *
 * 读写现状(阶段2 遗留 low #2 修正,原「XR 侧只读不写」的契约注释已被阶段2
 * 证伪):XR 设置页的保存生效链经 UpdateAiSettings→saveAiPrefs **全量写回**
 * AI 配置键(头显有自己的设置页);本类是 XR 侧的读模型与构造期快照源,写路径
 * 不经本类(saveAiPrefs 契约正本直写 SP)。卡/书/绑定/上下文等其余键仍由
 * 各自用例正本管理,与本类无写交集。
 *
 * 例外:XR 命名锚点是 XR 侧自有运行期数据([XrAnchorBook] 持久化,键
 * `xr_anchor_book_v1`),本类提供读写口——不属于 push-api-keys 的 AI 配置键,
 * 手机端不读这个键。
 *
 * 解析规则委托 SDK 目录正本 `com.neethu.orchestrator.facade`(ChatProvider 的
 * 端点/模型清单/默认值单一事实源),这里只做「prefs 键 → ChatProvider/TtsEngine」
 * 的字段映射——与 AiChatPrefs.toChatConfig 的映射同构,但不引入 app 模块。
 */
class XrAiPrefs private constructor(
    private val sp: SharedPreferences,
) {

    /** 服务商(prefs `ai_provider`,枚举名失效/未存=默认硅基流动,同手机端)。 */
    val provider: ChatProvider =
        sp.getString(KEY_AI_PROVIDER, null)
            ?.let { name -> runCatching { ChatProvider.valueOf(name) }.getOrNull() }
            ?: ChatProvider.SILICONFLOW

    /** 大模型名(留空 = 服务商默认,resolveLlmModel 解析)。 */
    val llmModel: String get() = sp.getString(KEY_AI_LLM_MODEL, "").orEmpty()

    /** 自定义端点 baseUrl(仅 provider=CUSTOM 用)。 */
    val customBaseUrl: String get() = sp.getString(KEY_AI_CUSTOM_BASE_URL, "").orEmpty()

    val ttsSameProvider: Boolean get() = sp.getBoolean(KEY_AI_TTS_SAME_PROVIDER, true)

    val ttsProvider: ChatProvider =
        sp.getString(KEY_AI_TTS_PROVIDER, null)
            ?.let { name -> runCatching { ChatProvider.valueOf(name) }.getOrNull() }
            ?: ChatProvider.SILICONFLOW

    val ttsModel: String get() = sp.getString(KEY_AI_TTS_MODEL, "").orEmpty()

    val ttsEngine: TtsEngine =
        sp.getString(KEY_AI_TTS_ENGINE, null)
            ?.let { name -> runCatching { TtsEngine.valueOf(name) }.getOrNull() }
            ?: TtsEngine.OPENAI_COMPATIBLE

    /** 音色(留空 = 服务商默认)。 */
    val voice: String get() = sp.getString(KEY_AI_VOICE, "").orEmpty()

    /** ASR 模型(留空 = resolveAsrModel 按端点推断)。 */
    val asrModel: String get() = sp.getString(KEY_AI_ASR_MODEL, "").orEmpty()

    /**
     * ASR 引擎偏好原值(仅观测用):任务 1 定案铁定云端(AiChat 的
     * AsrEngine.CLOUD,Pico 无 GMS,系统识别靠不住),XrBrainHost 读云端链路
     * 时无视本值;prefs 里存过 SYSTEM(手机端偏好)时由装配方打一条日志说明。
     */
    val storedAsrEngineName: String? get() = sp.getString(KEY_AI_ASR_ENGINE, null)

    // ── 键位映射(与 AiChatPrefs.apiKeyFor / apiKeyForTts 同构)──────────────

    /** 大模型服务的 API Key。 */
    fun apiKeyFor(p: ChatProvider): String = when (p) {
        ChatProvider.SILICONFLOW -> sp.getString(KEY_AI_API_KEY_SILICONFLOW, "").orEmpty()
        ChatProvider.VOLCANO -> sp.getString(KEY_AI_API_KEY_VOLCANO, "").orEmpty()
        ChatProvider.OPENROUTER -> sp.getString(KEY_AI_API_KEY_OPENROUTER, "").orEmpty()
        ChatProvider.DEEPSEEK -> sp.getString(KEY_AI_API_KEY_DEEPSEEK, "").orEmpty()
        ChatProvider.BAILIAN -> sp.getString(KEY_AI_API_KEY_BAILIAN, "").orEmpty()
        ChatProvider.CUSTOM -> sp.getString(KEY_AI_API_KEY_CUSTOM, "").orEmpty()
    }

    /** TTS 实际生效的服务商(null=同商跟随)。 */
    val ttsProviderResolved: ChatProvider
        get() = if (ttsSameProvider) provider else ttsProvider

    /** 语音合成服务的 API Key(火山必须用豆包语音那把,两把互不通用)。 */
    fun apiKeyForTts(): String = when (ttsProviderResolved) {
        ChatProvider.SILICONFLOW -> sp.getString(KEY_AI_API_KEY_SILICONFLOW, "").orEmpty()
        ChatProvider.VOLCANO -> sp.getString(KEY_AI_API_KEY_VOLCANO_TTS, "").orEmpty()
        ChatProvider.OPENROUTER -> sp.getString(KEY_AI_API_KEY_OPENROUTER, "").orEmpty()
        ChatProvider.DEEPSEEK -> sp.getString(KEY_AI_API_KEY_DEEPSEEK, "").orEmpty()
        ChatProvider.BAILIAN -> sp.getString(KEY_AI_API_KEY_BAILIAN, "").orEmpty()
        ChatProvider.CUSTOM -> sp.getString(KEY_AI_API_KEY_CUSTOM, "").orEmpty()
    }

    /**
     * TTS 引擎解析(与 AIAvatarSdk.ChatConfig.ttsEngineResolved 同一规则):
     * DeepSeek 官方无 /audio/speech 端点、自定义端点同商跟随且未填 TTS 模型名
     * 时,整体回落 Edge-TTS(免费无 Key)。规则正本收拢到 :avatar-companion
     * 的 resolveTtsEngineResolved(与手机 AiChatPrefs 同源,§4.3 共享工厂)。
     */
    val ttsEngineResolved: TtsEngine
        get() = resolveTtsEngineResolved(
            engine = ttsEngine,
            ttsProviderResolved = ttsProviderResolved,
            customEndpointSameProvider = provider == ChatProvider.CUSTOM && ttsSameProvider,
            ttsModelBlank = ttsModel.isBlank(),
        )

    /** 大模型实际请求端点(CUSTOM 用自定义 baseUrl,其余走目录)。 */
    val llmBaseUrl: String
        get() = if (provider == ChatProvider.CUSTOM) customBaseUrl.trim() else provider.baseUrl

    /** TTS 实际请求端点(显式 TTS 服务商用其端点,否则跟随大模型端点)。 */
    val ttsBaseUrl: String
        get() = if (ttsSameProvider) llmBaseUrl else ttsProvider.baseUrl

    /** 大模型 Key 是否已配(对话可用性前提;TTS-only 会话不需要)。 */
    val llmConfigured: Boolean
        get() = apiKeyFor(provider).isNotBlank() &&
            (provider != ChatProvider.CUSTOM || customBaseUrl.isNotBlank())

    /** TTS 侧就绪:Edge 免费;OpenAI 兼容需要 Key。 */
    val ttsReady: Boolean
        get() = when (ttsEngineResolved) {
            TtsEngine.EDGE -> true
            TtsEngine.OPENAI_COMPATIBLE -> apiKeyForTts().isNotBlank()
        }

    /** state 快照一行摘要(Key 不外显)。 */
    fun describe(): String =
        "provider=$provider llmKey=${apiKeyFor(provider).isNotBlank()} " +
            "llmModel=$llmModel ttsEngine=$ttsEngineResolved " +
            "ttsProvider=$ttsProviderResolved ttsKey=${apiKeyForTts().isNotBlank()} " +
            "voice=$voice asrModel=$asrModel"

    // ── XR 命名锚点持久化(批次二 P2;XR 侧运行期数据,手机端不读这个键)──────

    /** 锚点书 JSON 快照(null=从未存过;编码正本 [XrAnchorBook.encode])。 */
    fun loadAnchorBookJson(): String? = sp.getString(KEY_XR_ANCHOR_BOOK, null)

    /** 锚点书全量回写(每次存/删覆盖整份;apply 异步落盘,主线程安全)。 */
    fun saveAnchorBookJson(json: String) {
        sp.edit().putString(KEY_XR_ANCHOR_BOOK, json).apply()
    }

    companion object {
        /** prefs 名:与手机 demo 同名(push_api_keys.sh 第二参数的默认值)。 */
        const val PREFS_NAME = "demo_settings"

        // 键名正本:avatar-companion/src/main/java/com/neethu/avatarcompanion/ai/AiPrefsCodec.kt
        private const val KEY_AI_PROVIDER = "ai_provider"
        private const val KEY_AI_API_KEY_SILICONFLOW = "ai_api_key_siliconflow"
        private const val KEY_AI_API_KEY_VOLCANO = "ai_api_key_volcano"
        private const val KEY_AI_API_KEY_VOLCANO_TTS = "ai_api_key_volcano_tts"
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
        private const val KEY_AI_ASR_MODEL = "ai_asr_model"
        private const val KEY_AI_ASR_ENGINE = "ai_asr_engine"

        /** XR 命名锚点书键(XR 侧自有,见类 KDoc 例外段)。 */
        private const val KEY_XR_ANCHOR_BOOK = "xr_anchor_book_v1"

        fun load(context: Context): XrAiPrefs =
            XrAiPrefs(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}
