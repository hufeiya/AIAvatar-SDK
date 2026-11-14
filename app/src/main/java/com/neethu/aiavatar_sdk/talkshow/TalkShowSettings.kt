package com.neethu.aiavatar_sdk.talkshow

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.neethu.aiavatar_sdk.AiChatPrefs
import com.neethu.aiavatar_sdk.AiProvider
import com.neethu.aiavatar_sdk.toChatConfig
import com.neethu.corelib.Lang
import com.neethu.orchestrator.facade.AIAvatarSdk
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine
import com.neethu.orchestrator.talkshow.TalkShowConfigDto
import com.neethu.orchestrator.talkshow.TalkShowIds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * 脱口秀设置存储与配置装配（docs/talkshow-feasibility.md §10.1/§10.3）。仿
 * multiavatar/StageChat.kt 的槽位 prefs 模式：逐主持人的只有「身份与声音」
 * （显示名/形象模型/LLM 服务商与模型/音色/人设/开场语境），API Key 与全局
 * 开关沿用主界面 [AiChatPrefs]（一份钱共享）。持久化在 demo_settings（与
 * 辩论赛/舞台聊天同库不同前缀，互不踩键）：`talkshow_host_{a,b}_*`、
 * `talkshow_live_*`、`talkshow_camera_max_closeup_ms`（§10.1 键表）。
 *
 * 默认值（§10.3）：A=豆包（Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm + 女声
 * zh_female_vv_uranus_bigtts），B=大肥鱼（正式模型暂缺，FreeTestCharacterAsuna_1024.vrm
 * 代打 + 男声 zh_male_m191_uranus_bigtts）；正式模型到位后只改
 * [TalkShowHostSlot.defaults] 一行。
 *
 * 装配两个出口：[TalkShowSettings.buildConfig] 把 prefs + assets/talkshow 下的 *.json
 * 拼成 orchestrator 的 [TalkShowConfigDto]（话题池/礼物规则解析容错——缺文件或
 * 坏规则跳过并记日志，不抛异常；礼物规则 DTO 用 orchestrator.talkshow 的
 * [TalkShowConfigDto.GiftRule]，字段名与资产 gift_map.json 严格同名，§9）；
 * [toChatConfig] 逐主持人装配会话（火山 seed-tts-2.0、禁 LLM 相机/走动、TTS
 * 并发 2，仿 debate/DebateSpeech.kt 先例，§14 风险 5 的双会话防 429）。
 */

/**
 * 逐主持人「身份与声音」槽位（§10.1 键表 `talkshow_host_{a,b}_*`）。
 * provider/llmModel 只进各自的会话配置（[toChatConfig]），不进
 * [TalkShowConfigDto.HostDto]——orchestrator DTO 只认台词事实，服务商装配是
 * app 层的事（§7 双 LLM 独立生成）。
 */
data class TalkShowHostSlot(
    val name: String,
    /** 形象模型（asset:/file: 前缀，上台时按资产实况校验，§10.3）。 */
    val model: String,
    val provider: AiProvider,
    /** 留空 = 服务商默认模型（resolveLlmModel 同全局语义）。 */
    val llmModel: String,
    /** 火山音色 id（VOLCANO_VOICES 可选集内的引用原样发送）。 */
    val voice: String,
    /** 人设（system prompt 直填，进逐轮恒带的身份前言，§7 人格）。 */
    val persona: String,
    /** 开场语境（直播间主题/今天聊什么/开场白素材），OPENING 首轮 LEAD 的 user 上下文注入（§10.1）。 */
    val context: String,
) {
    /** → orchestrator DTO（provider/llmModel 不进 DTO，见类注释）。 */
    internal fun toDto(): TalkShowConfigDto.HostDto = TalkShowConfigDto.HostDto(
        name = name,
        model = model,
        voice = voice,
        persona = persona,
        context = context,
    )

    companion object {
        private const val PERSONA_A =
            "你叫豆包，双人脱口秀直播间的主播 A（开场主讲）。人设：元气满满的接梗王——" +
                "语速快、笑点密、爱用网络热梗和夸张比喻，擅长把观众弹幕当场编成段子；" +
                "偶尔自称「全直播间最好看」，被搭档吐槽会立刻皮回来，从不真生气。" +
                "说话纪律：全程口语短句，一次最多 48 字；只输出台词本身，不使用任何标签、工具或舞台指示。"
        private const val PERSONA_B =
            "你叫大肥鱼，双人脱口秀直播间的主播 B。人设：懒洋洋的冷面吐槽役——" +
                "慢半拍、惜字如金，专拆搭档豆包的梗，金句是一针见血的短吐槽；" +
                "表面嫌观众话多，实际心软，被夸会嘴硬「一般一般」但明显开心。" +
                "说话纪律：全程口语短句，一次最多 48 字；只输出台词本身，不使用任何标签、工具或舞台指示。"
        private const val CONTEXT_A =
            "直播间今晚主题：「和观众唠嗑解压」。开场素材：先跟刚进来的家人打招呼，" +
                "介绍搭档大肥鱼，再抛一个轻松话题（如「周末都在怎么摆烂」）引导弹幕互动。" +
                "可聊：日常解压、美食、弹幕里的趣事。别聊：敏感争议话题。"
        private const val CONTEXT_B =
            "直播间今晚主题：「和观众唠嗑解压」。开场素材：等豆包开完场，" +
                "用一句冷面吐槽自我介绍（如「我是大肥鱼，负责泼冷水」），" +
                "再补一个和开场话题反差的观点。可聊：日常解压、美食、弹幕里的趣事。别聊：敏感争议话题。"

        /** 默认槽位（§10.3）：A=豆包（火山 LLM），B=大肥鱼（硅基流动 LLM，§13 验收 7 两人不同 provider）。 */
        fun defaults(slotId: String): TalkShowHostSlot = when (slotId.uppercase()) {
            TalkShowIds.A -> TalkShowHostSlot(
                name = "豆包",
                model = "asset:vrms/Doubao_SideSweptBob_BlackHair_ARKit52_v4.vrm",
                provider = AiProvider.VOLCANO,
                llmModel = "",
                voice = "zh_female_vv_uranus_bigtts",
                persona = PERSONA_A,
                context = CONTEXT_A,
            )
            else -> TalkShowHostSlot(
                name = "大肥鱼",
                model = "asset:vrms/FreeTestCharacterAsuna_1024.vrm",
                provider = AiProvider.SILICONFLOW,
                llmModel = "",
                voice = "zh_male_m191_uranus_bigtts",
                persona = PERSONA_B,
                context = CONTEXT_B,
            )
        }

        private fun key(slotId: String, field: String) = "talkshow_host_${slotId.lowercase()}_$field"

        fun load(sp: SharedPreferences, slotId: String): TalkShowHostSlot {
            val defaults = defaults(slotId)
            return TalkShowHostSlot(
                name = sp.getString(key(slotId, "name"), null) ?: defaults.name,
                model = sp.getString(key(slotId, "model"), null) ?: defaults.model,
                provider = sp.getString(key(slotId, "provider"), null)
                    ?.let { runCatching { AiProvider.valueOf(it) }.getOrNull() }
                    ?: defaults.provider,
                llmModel = sp.getString(key(slotId, "llm_model"), null) ?: defaults.llmModel,
                voice = sp.getString(key(slotId, "voice"), null) ?: defaults.voice,
                persona = sp.getString(key(slotId, "persona"), null) ?: defaults.persona,
                context = sp.getString(key(slotId, "context"), null) ?: defaults.context,
            )
        }

        fun save(sp: SharedPreferences, slotId: String, p: TalkShowHostSlot) {
            sp.edit()
                .putString(key(slotId, "name"), p.name)
                .putString(key(slotId, "model"), p.model)
                .putString(key(slotId, "provider"), p.provider.name)
                .putString(key(slotId, "llm_model"), p.llmModel)
                .putString(key(slotId, "voice"), p.voice)
                .putString(key(slotId, "persona"), p.persona)
                .putString(key(slotId, "context"), p.context)
                .apply()
        }
    }
}

/** 直播间弹幕源路线（§6）：mock（无网演示）、watcher（路线 A 直嵌）、sidecar（路线 B PC 推流）。 */
enum class TalkShowLiveMode(val stored: String) {
    MOCK("mock"),
    WATCHER("watcher"),
    SIDECAR("sidecar"),
    ;

    companion object {
        /** 容错解析：空/未知值返回 null（调用方落默认 MOCK，§10.1）。 */
        fun fromStored(value: String?): TalkShowLiveMode? =
            values().firstOrNull { it.stored == value?.trim()?.lowercase() }
    }
}

/**
 * 直播间连接参数（§10.1 键表 `talkshow_live_*`）：弹幕源接线（§6）消费，
 * 不进 orchestrator DTO（orchestrator 只认台词/镜头事实）。
 */
data class TalkShowLivePrefs(
    val mode: TalkShowLiveMode = TalkShowLiveMode.MOCK,
    /** 直播间房间地址（watcher 路线的直播间 URL）。 */
    val roomUrl: String = "",
    /** 抓包 cookie（watcher 风控敏感项，§14 风险 2，只进本进程内存+demo_settings）。 */
    val cookie: String = "",
    /** watcher WebSocket 端点（如需覆盖默认）。 */
    val wsUrl: String = "",
    /** PC sidecar 推事件的 HTTP 端点（路线 B）。 */
    val sidecarUrl: String = "",
) {
    companion object {
        private fun key(field: String) = "talkshow_live_$field"

        fun load(sp: SharedPreferences): TalkShowLivePrefs = TalkShowLivePrefs(
            mode = TalkShowLiveMode.fromStored(sp.getString(key("mode"), null)) ?: TalkShowLiveMode.MOCK,
            roomUrl = sp.getString(key("room_url"), null).orEmpty(),
            cookie = sp.getString(key("cookie"), null).orEmpty(),
            wsUrl = sp.getString(key("ws_url"), null).orEmpty(),
            sidecarUrl = sp.getString(key("sidecar_url"), null).orEmpty(),
        )

        fun save(sp: SharedPreferences, p: TalkShowLivePrefs) {
            sp.edit()
                .putString(key("mode"), p.mode.stored)
                .putString(key("room_url"), p.roomUrl)
                .putString(key("cookie"), p.cookie)
                .putString(key("ws_url"), p.wsUrl)
                .putString(key("sidecar_url"), p.sidecarUrl)
                .apply()
        }
    }
}

/** 脱口秀设置存储与装配正本（§10.1/§10.3）。 */
object TalkShowSettings {
    private const val TAG = "TalkShowSettings"
    private const val STORE_NAME = "demo_settings"
    private const val TOPIC_POOL_ASSET = "talkshow/topic_pool.json"
    private const val GIFT_MAP_ASSET = "talkshow/gift_map.json"

    /** buildConfig 兜底 showId（orchestrator 校验要求非空；改配置重启生效 = 换 show，§10.2）。 */
    const val DEFAULT_SHOW_ID = "default_show"

    /** 单次特写最长时长默认（§8 防特写粘连；与 LiveParamsDto.maxCloseupMs 缺省一致）。 */
    const val DEFAULT_MAX_CLOSEUP_MS = 8_000L

    /**
     * 火山可用音色清单（设置面板下拉的可选集，§10.1）：镜像 avatar-orchestrator
     * ChatProviders.kt 的 VOLCANO 目录中 9 个 `_uranus_bigtts` 音色（单一事实源，
     * 改清单只动 ChatProviders 一处）。目录外音色会被 SDK 静默换默认
     * （resolveVoice），下拉只准从这个清单里选。
     */
    val VOLCANO_VOICES: List<String> = ChatProvider.VOLCANO.voices.filter { it.endsWith("_uranus_bigtts") }

    /** demo_settings 全局库（辩论赛/舞台聊天同库不同前缀，不另开库）。 */
    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(STORE_NAME, Context.MODE_PRIVATE)

    /** 内置资产解析：宽松容错（资产由 P2 任务⑧/⑩ 落地，缺席不致命）。 */
    private val assetJson = Json { ignoreUnknownKeys = true }

    /**
     * 设置存储 + 内置资产 → 舞台装配输入（§10.1/§9/§8）。本函数不抛异常：
     * prefs 全部带默认回落；话题池/礼物规则缺文件或坏条目跳过记日志
     * （坏规则至多影响该条礼物映射，其余规则照常生效）。
     *
     * `talkshow_live_*` 连接参数不进 [TalkShowConfigDto]——由弹幕源接线（§6）
     * 直接读 [TalkShowLivePrefs]；特写上限进 [TalkShowConfigDto.LiveParamsDto.maxCloseupMs]。
     */
    fun buildConfig(context: Context): TalkShowConfigDto {
        val sp = prefs(context)
        val hostA = TalkShowHostSlot.load(sp, TalkShowIds.A)
        val hostB = TalkShowHostSlot.load(sp, TalkShowIds.B)
        return TalkShowConfigDto(
            showId = DEFAULT_SHOW_ID,
            hosts = listOf(hostA.toDto(), hostB.toDto()),
            live = TalkShowConfigDto.LiveParamsDto(maxCloseupMs = loadMaxCloseupMs(sp)),
            topicPool = readTopicPool(context),
            giftRules = readGiftRules(context),
        )
    }

    /** 特写上限（镜头导演消费，§8）：存值非正按默认兜底（校验要求正整数毫秒）。 */
    fun loadMaxCloseupMs(sp: SharedPreferences): Long =
        sp.getLong("talkshow_camera_max_closeup_ms", DEFAULT_MAX_CLOSEUP_MS).takeIf { it > 0 }
            ?: DEFAULT_MAX_CLOSEUP_MS

    fun saveMaxCloseupMs(sp: SharedPreferences, ms: Long) {
        sp.edit().putLong("talkshow_camera_max_closeup_ms", ms).apply()
    }

    /** 兜底话题池（assets/talkshow/topic_pool.json，schema `{"topics":["…"]}`，§10.1）。 */
    private fun readTopicPool(context: Context): List<String> = runCatching {
        val text = context.assets.open(TOPIC_POOL_ASSET).bufferedReader().use { it.readText() }
        assetJson.decodeFromString<TalkShowTopicPoolDto>(text).topics.filter { it.isNotBlank() }
    }.onFailure {
        Log.w(
            TAG,
            "兜底话题池缺席/解析失败（assets/$TOPIC_POOL_ASSET，schema {\"topics\":[…]}），用空池兜底: ${it.message}",
        )
    }.getOrDefault(emptyList())

    /**
     * 礼物规则（assets/talkshow/gift_map.json，§9）：顶层只取 rules 数组，逐条
     * 宽松解析——坏规则跳过并记日志（解析容错，不抛异常），字段名与
     * [TalkShowConfigDto.GiftRule] 严格同名。
     */
    private fun readGiftRules(context: Context): List<TalkShowConfigDto.GiftRule> = runCatching {
        val text = context.assets.open(GIFT_MAP_ASSET).bufferedReader().use { it.readText() }
        val rules = assetJson.parseToJsonElement(text).jsonObject["rules"]?.jsonArray
        if (rules == null) {
            Log.w(TAG, "gift_map 无 rules 数组，礼物走无映射兜底")
            return@runCatching emptyList()
        }
        rules.mapIndexedNotNull { index, element ->
            runCatching { assetJson.decodeFromString<TalkShowConfigDto.GiftRule>(element.toString()) }
                .onFailure { Log.w(TAG, "gift_map 规则[$index] 非法已跳过: ${it.message}") }
                .getOrNull()
        }
    }.onFailure {
        Log.w(TAG, "礼物映射缺席/解析失败（assets/$GIFT_MAP_ASSET），礼物走无映射兜底: ${it.message}")
    }.getOrDefault(emptyList())
}

/** assets/talkshow/topic_pool.json 顶层 schema：`{"topics":["…"]}`（§10.1）。 */
@Serializable
internal data class TalkShowTopicPoolDto(val topics: List<String> = emptyList())

/**
 * 槽位身份 + 全局 prefs → 单主持人会话配置（仿 debate/DebateSpeech.kt）：
 * TTS 固定火山 seed-tts-2.0（豆包语音那把 Key，与方舟大模型 Key 互不通用）、
 * 逐主持人音色、禁 LLM 相机/走动（镜头主权归镜头导演 §8；走动同辩论纪律在
 * 配置层禁用）、TTS 并发 2（§14 风险 5 双会话防 429）、persona 进逐轮恒带的
 * 身份前言（§10.1）。
 *
 * LLM 走逐主持人 provider（默认 A=火山 B=硅基流动，§13 验收 7）；host 选到
 * CUSTOM 时 baseUrl 缝沿用全局 customBaseUrl（StageChat.withSlot 同语义），
 * 全局没配自定义端点则请求直接失败可见（ChatProvider.CUSTOM 防误用约定）。
 */
fun AiChatPrefs.toChatConfig(
    host: TalkShowHostSlot,
    slotId: String,
    showId: String,
): AIAvatarSdk.ChatConfig = toChatConfig(
    contextId = "talkshow_${showId}_${slotId.lowercase()}",
    characterId = host.name,
    lang = Lang.ZH,
).copy(
    provider = host.provider.sdk,
    llmModel = host.llmModel,
    apiKey = apiKeyFor(host.provider),
    ttsEngine = TtsEngine.OPENAI_COMPATIBLE,
    ttsProvider = ChatProvider.VOLCANO,
    ttsApiKey = apiKeyVolcanoTts,
    ttsModel = "seed-tts-2.0",
    voice = host.voice,
    enableLlmCamera = false,
    enableLlmMove = false,
    persona = host.persona,
    ttsMaxConcurrent = 2,
)
