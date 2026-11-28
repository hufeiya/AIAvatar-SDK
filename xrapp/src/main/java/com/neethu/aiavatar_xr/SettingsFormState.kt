package com.neethu.aiavatar_xr

import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.AiProvider
import com.neethu.avatarcompanion.ai.resolveLlmModel
import com.neethu.orchestrator.facade.EdgeTtsCatalog
import com.neethu.orchestrator.facade.TtsEngine
import com.neethu.orchestrator.facade.composeVoiceRef
import com.neethu.orchestrator.facade.voiceDisplayName

/**
 * XR 设置页 AI 表单的草稿状态(阶段2 分片3;docs/xr-app-feature-port-plan.md
 * §3「AI 配置」行,范围表只列五项——TTS 独立服务商/引擎等扩展字段不在本阶段
 * 表单):纯 JVM 零 Android 依赖,[SettingsFormStateTest] 锁定行为。
 *
 * 草稿五字段:
 * - provider:[AiProvider] 全目录 ‹ › 循环(标签取 [AiProvider.label]);
 * - llmModel:当前 provider 的 [AiProvider.llmModels] 循环+「留空=默认」项;
 *   CUSTOM=键盘自由输入(resolveLlmModel 对 CUSTOM 透传,语义不改);
 * - customBaseUrl:仅 provider=CUSTOM 显示与编辑([customBaseUrlVisible]);
 * - apiKey:按当前 provider 路由(标签/占位取 [AiProvider.llmKeyLabel]/
 *   [AiProvider.llmKeyHint]),编辑前值来自 loadAiPrefs 快照([base]);切
 *   服务商即按新商重载既有 Key,旧商未保存的输入不跟随(显式语义,见
 *   [cycleProvider]);
 * - voice:按**解析后 TTS 服务商**出清单循环(与手机正本同口径:EDGE 引擎=
 *   EdgeTtsCatalog,其余=[AiProvider.voices] 经 composeVoiceRef 拼存储引用)
 *   +「留空=默认」项;火山清单=官方 2.0 全量 91 音色,显示名走官方名称表
 *   (voiceDisplayName)。历史坑(阶段2 报告 §遗留):原按表单 LLM 服务商出
 *   清单,ttsSameProvider=false 时循环出的音色在 TTS 解析处全部落回默认——
 *   本版收敛清单来源,LLM=DeepSeek+TTS=火山这类组合不再「无可选音色」。
 *
 * 提交契约:[mergeInto] 把五字段覆盖到 base 产出整份 AiChatPrefs 交
 * UpdateAiSettings 全量落盘(其余 ~20 个工具开关等字段逐位保留 base);
 * [toLogSummary] 供日志/state 回显,Key 明文全程不进日志/状态([maskSecret])。
 *
 * **显式决策(评审意见9):本阶段表单不做前置校验**——CUSTOM 空 baseUrl、
 * Key 留空均允许保存;校验缺位的行为=装配失败走 FAILED 回显或纯 TTS 会话
 * 兜底(XrBrainHost 现行路径),与计划 §6.1「保存时先校验」的差距如实记录;
 * 不在实现时随手给字段加规则,避免与手机端行为分叉(手机 isConfigured 挡的
 * 是发对话,不是保存)。
 */
class SettingsFormState private constructor(
    /** 载入快照(loadAiPrefs 产物;apiKey 重载与 mergeInto 的 base,只读)。 */
    val base: AiChatPrefs,
    provider: AiProvider,
    llmModel: String,
    customBaseUrl: String,
    apiKey: String,
    voice: String,
) {

    var provider: AiProvider = provider
        private set

    /** 存储口径与 prefs 一致:目录商=清单内 id 或留空;CUSTOM=手填透传。 */
    var llmModel: String = llmModel
        private set

    var customBaseUrl: String = customBaseUrl
        private set

    /** 当前 provider 的 Key 草稿(写回槽位由 [mergeInto] 按 [provider] 路由)。 */
    var apiKey: String = apiKey
        private set

    /** 存储口径:完整引用或服务商短名(解析正本 orchestrator facade resolveVoice)。 */
    var voice: String = voice
        private set

    // ── 草稿写入(内置键盘编辑框经 UiPanelSettingsPage 回写;循环按钮走 cycle*)──

    fun setLlmModel(v: String) {
        llmModel = v
    }

    fun setCustomBaseUrl(v: String) {
        customBaseUrl = v
    }

    fun setApiKey(v: String) {
        apiKey = v
    }

    // ── 绝对值写入(分片5 XR_CMD panel 冒烟缝;键盘/循环按钮之外的新输入路径)──
    // provider/voice 的面板输入只有 ‹ › 循环(相对步进),冒烟命令给的是绝对值;
    // 经循环步数折算跳转对「现值不在清单」的跨商残留会落错位(pick 的 idx<0 分支),
    // 故与 setLlmModel 同款走直接写,切商的 Key 重载语义保持与 cycleProvider 一致。

    /** 绝对切服务商(Key 按新商从 [base] 重载,语义与 [cycleProvider] 一致)。 */
    fun setProvider(target: AiProvider) {
        provider = target
        apiKey = base.apiKeyFor(provider)
    }

    /** 绝对写音色(存储口径=完整引用或服务商短名,与 [voice] KDoc 一致;清单外值如实入稿)。 */
    fun setVoice(v: String) {
        voice = v
    }

    // ── 循环下拉(‹ › 按钮;分离视图无 Spinner 弹窗可靠路径,POC §3-3)────────

    /**
     * 服务商循环(越界回绕)。切商即按新商从 [base] 重载 Key 既有值——
     * 草稿的 apiKey 是「当前商的编辑框」,不是六商合集;旧商未保存的输入
     * 不跟随(保存链整份提交时也只有当前商的槽位被覆盖)。
     */
    fun cycleProvider(step: Int) {
        val entries = AiProvider.entries
        provider = entries[(entries.indexOf(provider) + step).mod(entries.size)]
        apiKey = base.apiKeyFor(provider)
    }

    /** 当前 provider 的模型循环选项(首项空串=留空默认;CUSTOM 键盘手输不用)。 */
    val llmModelOptions: List<String>
        get() = listOf("") + provider.llmModels

    /**
     * 模型循环(越界回绕)。CUSTOM 返回 false 不循环——模型名键盘自由输入,
     * resolveLlmModel 对 CUSTOM 透传不走目录校验,语义不改。
     */
    fun cycleLlmModel(step: Int): Boolean {
        if (provider == AiProvider.CUSTOM) return false
        llmModel = pick(llmModelOptions, llmModel, step)
        return true
    }

    /** 音色循环选项(首项空串=留空默认;存储引用经 composeVoiceRef 拼前缀)。 */
    val voiceOptions: List<String>
        get() = listOf("") + ttsVoiceCatalog.map { composeVoiceRef(ttsCatalogProvider.sdk, it) }

    /** 音色循环(越界回绕;现值不在清单时按方向落首/尾,不卡死)。 */
    fun cycleVoice(step: Int) {
        voice = pick(voiceOptions, voice, step)
    }

    /**
     * 循环步进(越界回绕):现值在清单内按 step 平移 mod 回绕;不在清单
     * (跨商残留)时正向落首项、反向落末项。
     */
    private fun pick(options: List<String>, current: String, step: Int): String {
        val idx = options.indexOf(current)
        val next = if (idx < 0) {
            if (step >= 0) 0 else options.size - 1
        } else {
            (idx + step).mod(options.size)
        }
        return options[next]
    }

    // ── 回显/标签(UI 页签行与日志共用;Key 一律经 [maskSecret])────────────────

    val providerDisplay: String get() = provider.label

    /**
     * 模型回显:目录商显示解析后模型(resolveLlmModel 口径,跨商残留/留空落
     * 服务商默认,与手机端下拉口径一致);CUSTOM 原样(留空显式标注)。
     */
    val llmModelDisplay: String
        get() = when (provider) {
            AiProvider.CUSTOM -> llmModel.ifBlank { "留空(透传)" }
            else -> if (llmModel.isBlank()) "留空=默认" else resolveLlmModel(provider, llmModel)
        }

    /** 音色回显(剥前缀短名/火山出官方名称;存储原值,清单外残留也如实显示)。 */
    val voiceDisplay: String
        get() = if (voice.isBlank()) "留空=默认" else ttsVoiceDisplay(voice)

    // ── 音色清单来源(构造期按 [base] 快照钉死;与手机正本 ttsProviderResolved 同口径)──

    /**
     * 音色清单来源服务商 = base 的解析后 TTS 服务商(不是表单大模型服务商):
     * 实际合成走的就是这个商(XrBrainHost buildTtsConfig 同源),清单照它出才能
     * 选一个「真能生效」的音色;火山 2.0 官方 91 音色即在此口径下循环可选。
     */
    private val ttsCatalogProvider: AiProvider = base.ttsProviderResolved

    /**
     * 音色清单本体:EDGE 引擎=Edge 免费目录(手机端同款),OpenAI 兼容=解析后
     * TTS 服务商的静态清单(火山=官方 2.0 全量 91 音色)。跨商残留的存储值
     * 不入清单但如实回显(见 [voiceDisplay]),合成处 resolveSessionVoice/
     * resolveEdgeVoice 会落回默认——与手机端存储单值跨引擎共享的语义一致。
     */
    private val ttsVoiceCatalog: List<String> =
        if (base.ttsEngineResolved == TtsEngine.EDGE) EdgeTtsCatalog.voices.map { it.first }
        else ttsCatalogProvider.voices

    /** 音色显示名:EDGE=Edge 目录名,其余=服务商口径(火山出官方名称)。 */
    private fun ttsVoiceDisplay(ref: String): String =
        if (base.ttsEngineResolved == TtsEngine.EDGE) {
            val id = ref.substringAfterLast(':')
            EdgeTtsCatalog.voices.firstOrNull { it.first == id }?.second ?: id
        } else {
            voiceDisplayName(ttsCatalogProvider.sdk, ref)
        }

    /** 音色行提示文案(清单来源随 base 快照;UI 页签 refresh 时上屏)。 */
    val voiceHint: String
        get() = if (base.ttsEngineResolved == TtsEngine.EDGE) {
            "‹ › 循环 Edge-TTS 免费音色;留空=默认音色"
        } else {
            "‹ › 循环${ttsCatalogProvider.label}TTS 音色清单;留空=默认音色"
        }

    /** Key 行字段标签(随服务商:火山双 Key 场景显式标注「大模型用」那把)。 */
    val keyLabel: String get() = provider.llmKeyLabel

    /** Key 行占位/说明(随服务商)。 */
    val keyHint: String get() = provider.llmKeyHint

    /** 自定义地址行仅 CUSTOM 显示。 */
    val customBaseUrlVisible: Boolean get() = provider == AiProvider.CUSTOM

    /** CUSTOM 的模型名走键盘自由输入(隐藏 ‹ › 循环行)。 */
    val llmModelKeyboardInput: Boolean get() = provider == AiProvider.CUSTOM

    /** 当前 Key 的遮罩回显(见 [maskSecret])。 */
    fun maskSecret(): String = maskSecret(apiKey)

    /**
     * 五字段覆盖合并:产出整份 AiChatPrefs 交 UpdateAiSettings 全量落盘
     * (saveAiPrefs 契约正本);其余字段(工具开关/记忆/TTS 独立商/其余 Key
     * 槽等)逐位保留 [base] 原值。apiKey 按 [provider] 写进对应槽位。
     */
    fun mergeInto(base: AiChatPrefs): AiChatPrefs {
        val keyed = when (provider) {
            AiProvider.SILICONFLOW -> base.copy(apiKeySiliconflow = apiKey)
            AiProvider.VOLCANO -> base.copy(apiKeyVolcano = apiKey)
            AiProvider.OPENROUTER -> base.copy(apiKeyOpenrouter = apiKey)
            AiProvider.DEEPSEEK -> base.copy(apiKeyDeepseek = apiKey)
            AiProvider.BAILIAN -> base.copy(apiKeyBailian = apiKey)
            AiProvider.CUSTOM -> base.copy(apiKeyCustom = apiKey)
        }
        return keyed.copy(
            provider = provider,
            llmModel = llmModel,
            customBaseUrl = customBaseUrl,
            voice = voice,
        )
    }

    /** 日志/state 摘要(无 Key 明文;customBaseUrl 只报有无,不落具体值)。 */
    fun toLogSummary(): String =
        "provider=${provider.name} llmModel=${llmModel.ifBlank { "留空" }} " +
            "customBaseUrl=" + when {
                provider != AiProvider.CUSTOM -> "-"
                customBaseUrl.isBlank() -> "空"
                else -> "已填"
            } +
            " key=${maskSecret()} voice=${voice.ifBlank { "留空" }}"

    companion object {
        /** 从 loadAiPrefs 快照建草稿(apiKey 按快照当前 provider 路由取编辑前值)。 */
        fun from(base: AiChatPrefs): SettingsFormState = SettingsFormState(
            base = base,
            provider = base.provider,
            llmModel = base.llmModel,
            customBaseUrl = base.customBaseUrl,
            apiKey = base.apiKeyFor(base.provider),
            voice = base.voice,
        )

        /**
         * Key 遮罩回显(纯函数,测试直打):仅示长度+尾 2 位,空=未配置;
         * 短串(<[MIN_TAIL_REVEAL_LEN])不示尾——真实 Key(sk-/ark- 前缀)远
         * 长于此,短密钥若示尾 2 位等于回显大半明文。Key 明文全程不进日志/
         * state 回显(计划 §6.3)。
         */
        const val MIN_TAIL_REVEAL_LEN = 8

        fun maskSecret(secret: String): String = when {
            secret.isBlank() -> "未配置"
            secret.length < MIN_TAIL_REVEAL_LEN -> "已配置(长度 ${secret.length})"
            else -> "已配置(长度 ${secret.length},尾 2 位:…${secret.takeLast(2)})"
        }
    }
}
