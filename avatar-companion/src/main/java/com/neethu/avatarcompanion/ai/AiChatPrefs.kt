package com.neethu.avatarcompanion.ai

import com.neethu.avatarcompanion.ai.session.resolveTtsEngineResolved
import com.neethu.orchestrator.facade.TtsEngine

/**
 * AI 对话配置（多服务商版：硅基流动/火山引擎/OpenRouter/DeepSeek 官方）。除
 * API Key 外全部下拉框选择，模型/音色留空即用服务商默认（解析正本在
 * avatar-orchestrator facade 的 ChatProvider 目录，模型解析经 [resolveLlmModel]）。
 *
 * 从 :app 的 AiChat.kt 迁入（docs/xr-app-feature-port-plan.md §4.1）：字段集、
 * 默认值与派生规则（ttsProviderResolved/ttsEngineResolved/Key 路由/就绪判定）
 * 逐位保持——prefs 编解码（AiPrefsCodec.kt）与 XR 侧 XrAiPrefs 以本模型为
 * 同键同默认值的对照正本。持久化配置 → SDK 门面 ChatConfig 的字段映射
 * （原 AiChatPrefs.toChatConfig）仍留在宿主 :app——它叠加了宿主红线开关
 * （FeatureFlags.CINEMATIC_CAMERA 的实时运镜下线），属平台装配策略。
 *
 * Key 按服务分存（硅基流动与 OpenRouter 一把通用；**火山的语音与大模型是两把
 * key**：[apiKeyVolcano]=方舟 Ark 大模型，[apiKeyVolcanoTts]=豆包语音合成，实测
 * 互不通用；DeepSeek 只有 chat 一把 key，TTS 自动回落 Edge 见
 * [AiChatPrefs.ttsEngineResolved]）；TTS 可独立选服务商（[ttsSameProvider]=false
 * 时用 [ttsProvider]）。
 */
data class AiChatPrefs(
    val provider: AiProvider = AiProvider.SILICONFLOW,
    val llmModel: String = "",
    val apiKeySiliconflow: String = "",
    /** 火山方舟（Ark）API Key——火山大模型链路。 */
    val apiKeyVolcano: String = "",
    /** 豆包语音控制台 API Key——火山语音合成（seed-tts-2.0 WebSocket）链路。 */
    val apiKeyVolcanoTts: String = "",
    /** OpenRouter API Key——大模型/TTS/ASR 一把通用（面向海外用户）。 */
    val apiKeyOpenrouter: String = "",
    /** DeepSeek 官方 API Key——只有 chat（TTS/ASR 官方无端点，见上）。 */
    val apiKeyDeepseek: String = "",
    /** 阿里云百炼 API Key——一把通吃大模型/TTS/ASR（chat 专属端点三端通用）。 */
    val apiKeyBailian: String = "",
    /**
     * 自定义端点 baseUrl（酒馆 P1-2，OpenAI 兼容，如中转站/本地 ollama）。
     * 非空 = SDK ChatConfig 的自定义端点模式（模型/音色透传不走目录校验）。
     */
    val customBaseUrl: String = "",
    /** 自定义端点的 API Key（中转站需要；本地模型随意填占位）。 */
    val apiKeyCustom: String = "",
    /** TTS 与大模型同服务商（默认勾选）。 */
    val ttsSameProvider: Boolean = true,
    /** [ttsSameProvider]=false 时生效的 TTS 服务商。 */
    val ttsProvider: AiProvider = AiProvider.SILICONFLOW,
    val ttsModel: String = "",
    /**
     * TTS 引擎（任务 6）：默认 OpenAI 兼容（走上面的服务商配置）；选 Edge-TTS
     * 时免费、无需 Key，模型/服务商/Key 三行配置全部旁路。
     */
    val ttsEngine: TtsEngine = TtsEngine.OPENAI_COMPATIBLE,
    /** 存储值为完整引用或服务商短名（解析正本 orchestrator facade resolveVoice），留空=默认音色。 */
    val voice: String = "",
    /** 允许模型用 <cam:…> 标签切换视角；关闭后镜头主权归用户。 */
    val llmCamera: Boolean = true,
    /**
     * 智能体工具调用总开关（P0，docs/agent-feasibility.md §4.11）：默认开。
     * 关闭后请求不带 tools 键，模型只能靠行内标签协议表达。
     */
    val agentTools: Boolean = true,
    /**
     * 摄像头观察工具（observe_camera）：默认**关**（隐私面：模型可主动看画面）。
     * 生效还需视频模式与相机权限（注册时机由宿主接线）。
     */
    val observeCamera: Boolean = false,
    /**
     * 允许读取剪贴板（read_clipboard，P0.5 设备工具）：六个里唯一「读取用户
     * 数据」类，独立开关**默认关**——隐私分级先例：无隐私面跟 agentTools 总
     * 开关，读数据独立定价（docs/agent-tools-expansion.md §2.4）。身份签名
     * 刻意不含本开关（与其他工具开关同列：不改变模型能力面，不轮换上下文）。
     */
    val readClipboard: Boolean = false,
    /**
     * AI 自由走动（P1，docs/locomotion-feasibility.md §7.3）：允许模型用
     * `<move:锚点>` 标签走向房间锚点（move_to/stop_moving 工具同步可用）。
     * 默认开（锚点表随 APK 内置，协议块只在锚点非空时才宣传移动段）。
     * 身份签名刻意不含（与 llmCamera 同列：协议块变化走重钉+重发，不轮换
     * 上下文）。
     */
    val llmMove: Boolean = true,
    /**
     * 长期记忆总开关（docs/memory-feasibility.md）：默认开。关闭 = 三记忆工具
     * 退场 + 检索注入消失 + 待提炼窗口清空（运行时切换，不重建会话）。
     * 身份签名刻意不含（与 agentTools/observeCamera 同列：不改变模型能力面，
     * 不轮换上下文）。
     */
    val memory: Boolean = true,
    /**
     * 自动提炼子开关（通道 B 攒批提炼）：默认开。关 = 只保留 remember 工具
     * 显式写入与检索注入，对话不再自动进记忆。
     */
    val memoryAutoExtract: Boolean = true,
    /**
     * 配饰穿戴工具（P2，docs/accessory-feasibility.md §5.6）：wear_accessory/
     * remove_accessory 两工具（跟随 agentTools 总开关）。默认开（无隐私面）。
     * 身份签名刻意不含（与其他工具开关同列）。
     */
    val accessoryTools: Boolean = true,
    /**
     * 特效工具（P2，docs/vfx-feasibility.md §六 P2）：play_effect/stop_effect
     * 两工具（跟随 agentTools 总开关）。**默认关**——特效是观感面，模型滥调
     * 会刷屏，且部分特效带真灯有帧预算，用户显式开启。身份签名刻意不含。
     */
    val fxTools: Boolean = false,
    /**
     * 活动工具（P0 道具系统，docs/prop-system-feasibility.md §2.3）：
     * start_activity/stop_activity 两工具（跟随 agentTools 总开关）。默认开
     * ——「做一件事」（去看书/去打字/唱一个）是对话的自然延伸，无隐私面。
     * 身份签名刻意不含（与其他工具开关同列）。FSM 作息活动走 autonomy 开关。
     */
    val activityTools: Boolean = true,
    /**
     * 自主生命体总开关（docs/autonomy-feasibility.md）：FSM 在没人理的时候
     * 自己走动/坐躺/看窗外（决策零 LLM，确定性作息表+加权随机）。默认开。
     * 身份签名刻意不含（不改对话能力面，不轮换上下文）。
     */
    val autonomy: Boolean = true,
    /**
     * 自主问候子开关（§5）：不定时主动开口（25min 最小间隔+泊松随机、
     * 23:00-08:00 安静时段硬门、每日上限 3 次、phase≠IDLE 推迟）。默认开。
     */
    val greetings: Boolean = true,
    /**
     * 思考气泡子开关（§6）：头顶云朵内心独白（状态转移/长停留尾段/问候
     * 前奏），≤20 字、不出声。默认开。
     */
    val thoughtBubble: Boolean = true,
    /**
     * 历史摘要压缩（酒馆 P2-4，docs/tavern-companion-feasibility.md §5）：
     * 超出上下文窗口的早期对话滚动摘要进请求——记忆管「事实」，摘要管
     * 「剧情」。默认开（每 20 条新溢出消息才多一次后台 LLM 调用）。
     */
    val historySummary: Boolean = true,
) {
    /** TTS 实际生效的服务商。 */
    val ttsProviderResolved: AiProvider
        get() = if (ttsSameProvider) provider else ttsProvider

    /**
     * TTS 实际生效的引擎（与 SDK ChatConfig.ttsEngineResolved 同一规则，设置页
     * 显示/分支判定认这个值，实际装配由 SDK 同款规则兜底）：DeepSeek 官方无
     * 语音合成端点（/audio/speech 实测 404），OpenAI 兼容引擎选到它（同商跟随
     * 或显式指定）时整体回落 Edge-TTS——免费无 Key，模型/音色/Key 全按 Edge 解析。
     * 自定义端点同商跟随且未填 TTS 模型名时同样回落 Edge（第三方中转多数不
     * 代理 /audio/speech，留空=没打算用自端点合成）。规则正本在共享层
     * [resolveTtsEngineResolved]（XR 侧 XrAiPrefs 同款规则同源）。
     */
    val ttsEngineResolved: TtsEngine
        get() = resolveTtsEngineResolved(
            engine = ttsEngine,
            ttsProviderResolved = ttsProviderResolved.sdk,
            customEndpointSameProvider = provider == AiProvider.CUSTOM && ttsSameProvider,
            ttsModelBlank = ttsModel.isBlank(),
        )

    /** 大模型服务的 API Key（硅基流动 / 火山方舟 / OpenRouter / DeepSeek / 百炼 / 自定义端点）。 */
    fun apiKeyFor(p: AiProvider): String = when (p) {
        AiProvider.SILICONFLOW -> apiKeySiliconflow
        AiProvider.VOLCANO -> apiKeyVolcano
        AiProvider.OPENROUTER -> apiKeyOpenrouter
        AiProvider.DEEPSEEK -> apiKeyDeepseek
        AiProvider.BAILIAN -> apiKeyBailian
        AiProvider.CUSTOM -> apiKeyCustom
    }

    /** 语音合成服务的 API Key（硅基流动/OpenRouter/百炼/自定义共用一份；火山语音用豆包语音那把；DeepSeek 无 TTS 走 Edge 不读 Key）。 */
    fun apiKeyForTts(): String = when (ttsProviderResolved) {
        AiProvider.SILICONFLOW -> apiKeySiliconflow
        AiProvider.VOLCANO -> apiKeyVolcanoTts
        AiProvider.OPENROUTER -> apiKeyOpenrouter
        AiProvider.DEEPSEEK -> apiKeyDeepseek
        AiProvider.BAILIAN -> apiKeyBailian
        AiProvider.CUSTOM -> apiKeyCustom
    }

    /** TTS 侧的就绪条件：Edge 免费（无 Key 也算就绪），OpenAI 兼容需 Key。 */
    val ttsReady: Boolean
        get() = when (ttsEngine) {
            TtsEngine.EDGE -> true
            TtsEngine.OPENAI_COMPATIBLE -> apiKeyForTts().isNotBlank()
        }

    val isConfigured: Boolean
        get() = apiKeyFor(provider).isNotBlank() && ttsReady &&
            resolveLlmModel(provider, llmModel).isNotBlank()
}
