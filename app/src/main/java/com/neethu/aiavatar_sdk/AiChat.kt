package com.neethu.aiavatar_sdk

import android.content.Context
import android.content.SharedPreferences
import com.neethu.aiadapter.api.EmbeddingConfig
import com.neethu.aiadapter.openai.OpenAiCompatibleEmbeddingAdapter
import com.neethu.avatarcompanion.ai.session.ContextHandover
import com.neethu.corelib.AvatarController
import com.neethu.corelib.Lang
import com.neethu.orchestrator.facade.AIAvatarSdk
import com.neethu.orchestrator.history.RoomConversationStore
import com.neethu.orchestrator.memory.MemoryStore
import com.neethu.orchestrator.memory.RoomMemoryStore
import com.neethu.orchestrator.session.AvatarSession
import com.neethu.orchestrator.skill.SkillHost
import kotlinx.coroutines.CoroutineScope

/**
 * AI 配置共享正本（docs/xr-app-feature-port-plan.md §4.1）：配置模型、校验规则、
 * prefs 编解码（键名/默认值/旧版迁移）与 provider/TTS 解析已迁 :avatar-companion
 * （com.neethu.avatarcompanion.ai），本文件以同名 typealias/包装保持 :app 调用点
 * 与测试零改动；键名与默认值契约不变。
 */
typealias AiChatPrefs = com.neethu.avatarcompanion.ai.AiChatPrefs
typealias VoicePrefs = com.neethu.avatarcompanion.ai.VoicePrefs
typealias AsrEngine = com.neethu.avatarcompanion.ai.AsrEngine

/**
 * 持久化配置 → SDK 门面装配输入（会话装配正本在 [AIAvatarSdk]，这里只做字段
 * 映射）。**留在 :app 的原因**：enableLlmCamera 叠加宿主红线开关
 * [FeatureFlags.CINEMATIC_CAMERA]（实时运镜 2026-11-05 下线，硬关后镜头主权
 * 归用户）——共享层不携带宿主策略，待讲台/辩论/圆桌等全部调用方语义确认后
 * 再评估上移。原为 AiChatPrefs 成员，随模型迁共享后改为扩展，调用点语法不变。
 */
fun AiChatPrefs.toChatConfig(contextId: String, characterId: String?, lang: Lang): AIAvatarSdk.ChatConfig =
    AIAvatarSdk.ChatConfig(
        provider = provider.sdk,
        // 自定义端点（P1-2）：非空 baseUrl = SDK 的自定义端点模式
        //（模型/音色透传不走目录校验，llmModel 手填）
        baseUrl = if (provider == AiProvider.CUSTOM) customBaseUrl.trim() else null,
        apiKey = apiKeyFor(provider),
        llmModel = llmModel,
        ttsEngine = ttsEngine,
        ttsProvider = if (ttsSameProvider) null else ttsProvider.sdk,
        ttsApiKey = when {
            // 火山「同服务商」也必须显式给豆包语音那把 key（两把钥匙互不通用）
            ttsSameProvider && provider == AiProvider.VOLCANO -> apiKeyVolcanoTts
            !ttsSameProvider -> apiKeyForTts()
            else -> null
        },
        ttsModel = ttsModel,
        voice = voice,
        historySummaryEnabled = historySummary,
        lang = lang,
        // 实时运镜暂下线（FeatureFlags.CINEMATIC_CAMERA，2026-11-05）：协议块
        // 不宣传镜头段，session 拒 `<cam:>` 标签，镜头主权归用户。手动视角
        // （拖动/视角 FAB/ai_cmd camera_shot）不走会话协议，不受影响。
        enableLlmCamera = llmCamera && FeatureFlags.CINEMATIC_CAMERA,
        enableLlmMove = llmMove,
        contextId = contextId,
        characterId = characterId,
    )

// ── prefs 编解码委托（键名/默认值/旧版迁移正本在 :avatar-companion）──────────

fun SharedPreferences.loadAiPrefs(): AiChatPrefs =
    com.neethu.avatarcompanion.ai.loadAiPrefs(this)

fun SharedPreferences.saveAiPrefs(p: AiChatPrefs) {
    com.neethu.avatarcompanion.ai.saveAiPrefs(this, p)
}

fun SharedPreferences.loadVoicePrefs(): VoicePrefs =
    com.neethu.avatarcompanion.ai.loadVoicePrefs(this)

fun SharedPreferences.saveVoicePrefs(p: VoicePrefs) {
    com.neethu.avatarcompanion.ai.saveVoicePrefs(this, p)
}

/** 大模型身份签名（正本 :avatar-companion；:app 保持原名直调）。 */
fun llmIdentitySignature(p: AiChatPrefs): String =
    com.neethu.avatarcompanion.ai.llmIdentitySignature(p)

/**
 * Demo 的会话装配器：把 [AiChatPrefs] + 上下文 id 变成一条 [AvatarSession]。
 * 装配正本在 SDK 门面 [AIAvatarSdk]（adapter 工厂/配置解析/身份重建全在那边），
 * 这个类只剩 prefs 映射 + demo 的就绪标志转发——配置或上下文变化时用
 * [rebuild] 语义（[ensure] 内部按 [AIAvatarSdk.ChatConfig] 全量相等判身份）。
 * 长期记忆（RoomMemoryStore + 向量化）是手机宿主装配能力，不随配置模型上移。
 */
class AiChatController(
    private val scope: CoroutineScope,
    private val avatarController: AvatarController,
    /** application context：Room 库单例的持有者。 */
    private val appContext: Context,
    /** 技能框架能力缝（docs/rps-skill-feasibility.md §4.3）；null = 无技能能力。 */
    private val skillHost: SkillHost? = null,
) {
    private val sdk = AIAvatarSdk(
        scope = scope,
        controller = avatarController,
        appContext = appContext,
        skillHost = skillHost,
        // 长期记忆（docs/memory-feasibility.md）：应用级 Room 库 + 硅基流动
        // 向量化（Key 每次现取，走「语音识别与向量化」同一位）。memoryStore
        // 跨会话/跨上下文共享；不配硅基流动 Key 时检索自动走关键词降级。
        memoryStore = RoomMemoryStore.from(appContext),
        embeddingAdapter = OpenAiCompatibleEmbeddingAdapter(),
    )

    /** 当前会话（[ensure] 装配成功后非空）；进阶定制直接操作它。 */
    val session: AvatarSession? get() = sdk.session

    /**
     * 长期记忆库直取缝（管理面板/ai_cmd 用）：与门面同一实例，会话未配置时
     * 管理面板照常可查/可删。
     */
    val memoryStore: MemoryStore = checkNotNull(sdk.memoryStore)

    /**
     * 向量化配置缝：由 demo 注入（每次现取当前硅基流动 Key——Key 变化立即
     * 生效，无需重建会话；Key 空 = 关键词降级检索）。
     */
    var embeddingConfigProvider: (() -> EmbeddingConfig?)?
        get() = sdk.embeddingConfigProvider
        set(value) {
            sdk.embeddingConfigProvider = value
        }

    /**
     * 确保存在一个与 [prefs]/[contextId]/[lang] 匹配、且在模型 [ready] 后启动
     * 了面部驱动的会话。身份未变且会话存活时是 no-op；配置不完整返回 null
     * 且不动现有会话。
     *
     * @param characterId 信息性字段，随 Room 会话行落库（上下文列表展示用）。
     */
    fun ensure(
        prefs: AiChatPrefs,
        ready: Boolean,
        contextId: String,
        characterId: String?,
        /** 提示词语言（多语言支持）：语言变化即重建会话，身份块自动按新语言重发。 */
        lang: Lang = Lang.ZH,
    ): AvatarSession? {
        if (!prefs.isConfigured) return null
        val config = prefs.toChatConfig(contextId, characterId, lang)
        // /models 实时目录注入：缓存里的模型 id 放行校验（静态清单外的实时
        // 模型可被选中并真实发请求）。缓存不进会话身份（ChatConfig 的 var 属性，
        // 不参与 equals）——进程存活期重新拉取/清空都不会重建会话。
        config.catalogLlmModels = ModelCatalogCache.idsFor(prefs.provider)
        return sdk.configure(config, modelReady = ready)
    }

    /**
     * 上下文切换的落库冲刷缝(docs/xr-app-feature-port-plan.md §4.3「切换需
     * 明确等待/停止顺序」+[ContextHandover] 契约):当前会话挂的是 Room store
     * 时,挂起等待其内存镜像的全部待落库写完成。宿主在重建会话(尤其换
     * contextId)前调用——store 的写是异步的而 [AIAvatarSdk.configure] 关旧
     * 会话不等 store,先 flush 可把「进程被杀丢最后一笔」的毫秒级窗口收口为
     * 零;无 Room store(纯内存)或无会话时是立即返回的 no-op。
     */
    suspend fun flushPendingHistory() {
        (sdk.session?.conversationStore as? RoomConversationStore)?.flush()
    }

    /** 长期记忆总开关（运行时切换，不重建会话）。 */
    fun setMemoryEnabled(enabled: Boolean) {
        sdk.session?.setMemoryEnabled(enabled)
    }

    /** 自动提炼子开关（运行时）。 */
    fun setMemoryAutoExtract(enabled: Boolean) {
        sdk.session?.setMemoryAutoExtract(enabled)
    }

    fun shutdown() {
        sdk.close()
    }
}
